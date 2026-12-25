/*
 * Copyright 2026 Thiago Gonzaga
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.thiagogonzaga.thrillhousebot.review;

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.PullRequestClosure;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Hands the verified findings of a run that stood down for {@link ReviewSkipReason#HEAD_MOVED} to
 * the next review of the pull request (#806).
 *
 * <p>#704 made a run whose head moved abandon its post, because the dispatcher's coalesced run for
 * the new head re-reviews and posts in its place. That is right for the review body, but the
 * standing-down run's findings — generated, verified and paid for — were dropped with it, and
 * nothing about a fresh pass guarantees it finds them again. On a pull request pushed to while
 * under review, every run that found something was discarded and the only outcome that reached
 * GitHub was an approval from the one run that found nothing. The superseded run's findings are
 * stashed here instead, and the next review adds those whose code the new diff still holds to its
 * own findings: one whose code a review call got is screened, verified and posted like any finding
 * that call raised ({@link #received}), and one whose code no call got is posted as the superseded
 * run left it while its file is the file that run reviewed, and at low confidence otherwise ({@link
 * #joinedUnscreened}). No reader has seen them, so they are never listed to the model, or counted,
 * as previous findings (#1411).
 *
 * <p>The hand-off is keyed by pull request, by the installation and repository ids of the signed
 * webhook payload and not by name, so a renamed repository keeps its entries and a repository made
 * later under an old name gets none of them. It holds one entry per pull request, so it can neither
 * leak across pull requests nor accumulate across pushes: a later abandon replaces the entry, and
 * never adds to it. The entry goes to the next review of the pull request, whichever head that
 * review is of: the run queued for the superseding head may never start (a newer request replaced
 * it while it waited, a limit held it back, a filter skipped it). No head is compared, because what
 * a carried finding may still claim is decided for each finding against the code this review has:
 * {@link #stillInDiff}, {@link #received} and the file's blob SHA ({@link Placed#unchanged}). A run
 * that takes the entry does not use it up, and gets a copy of its own ({@link #take}). The entry
 * stays until a review of the pull request has been posted ({@link #posted}). A run that stands
 * down for a moved head replaces it with what that run hands on ({@link #stash}). Any other run
 * that posts nothing changes it only by the doubts it casts: a doubt on a carried finding is
 * written to the entry when it is cast ({@link NotGot#doubted}), and the record then loses the file
 * SHA it was verified against and nothing else. So a run that ends without posting and was not
 * superseded, by a label gate or by a failure whenever it comes, leaves the entry as it found it
 * but for those doubts. A doubt is kept by pull request and record, not by head: it stays through a
 * replaced head until a superseded run hands the record on as a call of its got and screened it, or
 * does not hand it on, or a review is posted. The entry goes when the pull request is closed. The
 * entry itself is capped in findings, and the store in pull requests, so a burst of abandoned runs
 * cannot grow it without bound: past the cap the pull request least recently stashed loses its
 * entry. State is per replica and lost on restart, which is the same bound the dispatcher's own
 * coalescing state has; the review of the new head reads the whole diff again either way.
 */
@ApplicationScoped
public class SupersededFindingsCarryover {

  /**
   * Findings kept per superseded run. A longer set keeps the first ones the run's response lists
   * and drops the rest, whatever their grade.
   */
  static final int MAX_FINDINGS = 50;

  /** Pull requests held at once; the entry least recently stashed is evicted past this. */
  static final int MAX_PULL_REQUESTS = 256;

  private static final String LOW_CONFIDENCE = "low";

  /**
   * A finding as the run that verified it left it, with what it was verified against.
   *
   * @param finding the finding at the grade and with the suggestion that run gave it
   * @param fileSha the blob SHA its file had at {@code head}; empty when GitHub gave none
   * @param head the head the run that verified it reviewed
   * @param id what tells this record from every other for as long as it is handed on: a digest of
   *     the file, line, title and quote the finding had when it was verified ({@link #idOf})
   */
  public record Verified(ReviewResponse.Finding finding, String fileSha, String head, String id) {

    /**
     * This record with no file SHA: what it was verified against no longer vouches for it, so no
     * file reads as unchanged for it ({@link Placed#unchanged}).
     */
    Verified doubted() {
      return new Verified(finding, "", head, id);
    }
  }

  /**
   * What one run did with the entry it took, by the identity of each record ({@link Verified#id}):
   * which records its diff still held the code of, and which of those it posted although no review
   * call of its got their code ({@link #joinedUnscreened}). A carried finding has its record's id
   * on it for the whole run ({@code ReviewResponse.Finding#carriedId}), so what became of a record
   * is read off the findings the run ended with, whatever a later step changed of a finding's
   * title, line or grade. The notes tell which of those findings are still the earlier run's to
   * answer for: they are handed on as they were verified, and every other as this run left it
   * ({@link #stash}).
   */
  public static final class NotGot {
    private final Set<String> placed = ConcurrentHashMap.newKeySet();
    private final Map<String, Unscreened> unscreened = new ConcurrentHashMap<>();

    /**
     * Where a doubt cast on records of this run is written to what is kept for the pull request.
     */
    private final Consumer<Set<String>> kept;

    /** The notes of a run whose records are kept nowhere. */
    public NotGot() {
      this(ids -> {});
    }

    private NotGot(Consumer<Set<String>> kept) {
      this.kept = kept;
    }

    /**
     * Notes that the records {@code ids} were doubted by this run, on the entry they were taken
     * from, at once: a run can end in ways that write nothing back (its post fails, a label gate
     * stops it), and the doubt must not end with it.
     */
    void doubted(Set<String> ids) {
      if (!ids.isEmpty()) {
        kept.accept(ids);
      }
    }

    /** A record posted without a call that got its code, and the grade it was posted at. */
    private record Unscreened(
        Verified verified, boolean unchanged, String risk, String confidence) {}

    /** Notes the records whose code the run's diff still holds. */
    void placed(List<Placed> carried) {
      carried.forEach(one -> placed.add(one.verified().id()));
    }

    /**
     * Notes that {@code carried} is posted as {@code as}, with no call of the run having got it.
     */
    void postedUnscreened(Placed carried, ReviewResponse.Finding as) {
      unscreened.put(
          carried.verified().id(),
          new Unscreened(carried.verified(), carried.unchanged(), as.risk(), as.confidence()));
    }

    /**
     * {@code response} with every finding this run listed as not confirmed still at low confidence.
     * A later step that raises a finding's confidence for what it says (an unmet criterion of the
     * linked issue) does so for a finding a call verified; one no call got and nothing confirmed is
     * not confirmed by its own words.
     */
    ReviewResponse unconfirmedKeptLow(ReviewResponse response) {
      if (response.findings().stream().noneMatch(this::liftedThoughUnconfirmed)) {
        return response;
      }
      return response.withFindings(
          response.findings().stream()
              .map(
                  finding ->
                      liftedThoughUnconfirmed(finding)
                          ? finding.with(
                              finding.risk(),
                              LOW_CONFIDENCE,
                              finding.file(),
                              finding.line(),
                              finding.title(),
                              finding.description(),
                              finding.suggestionOld(),
                              finding.suggestionNew())
                          : finding)
              .toList());
    }

    private boolean liftedThoughUnconfirmed(ReviewResponse.Finding finding) {
      var posted = finding.carriedId() == null ? null : unscreened.get(finding.carriedId());
      return posted != null
          && !posted.unchanged()
          && !LOW_CONFIDENCE.equalsIgnoreCase(finding.confidence());
    }

    /** The record {@code ended} is still the earlier run's finding of: one no call got. */
    Optional<Verified> recordOf(ReviewResponse.Finding ended) {
      return Optional.ofNullable(ended.carriedId()).map(unscreened::get).map(Unscreened::verified);
    }

    /**
     * What became of {@code verified} in the run this belongs to, decided by what the run ended
     * with.
     *
     * @param ended the finding the run ended with for this record, or {@code null} for none
     */
    Outcome outcomeOf(Verified verified, ReviewResponse.Finding ended) {
      if (!placed.contains(verified.id())) {
        return Outcome.NOT_IN_DIFF;
      }
      if (ended == null) {
        return Outcome.LEFT_OUT;
      }
      var posted = unscreened.get(verified.id());
      if (posted == null) {
        return Outcome.CHECKED_AGAIN;
      }
      if (!sameGrade(posted.risk(), ended.risk())
          || !sameGrade(posted.confidence(), ended.confidence())) {
        return Outcome.REGRADED;
      }
      return posted.unchanged() ? Outcome.STANDS : Outcome.UNCONFIRMED;
    }

    private static boolean sameGrade(String one, String other) {
      return one == null ? other == null : one.equalsIgnoreCase(other);
    }
  }

  /** What one review did with a carried finding; the summary's note counts each. */
  enum Outcome {
    /** A review call got its code; it passed that call's screens and verifier and is posted. */
    CHECKED_AGAIN,
    /** No call got its code and its file is unchanged: posted as the earlier run left it. */
    STANDS,
    /**
     * No call got its code, and it cannot stand as it was left, for one of three reasons: its file
     * changed; its file could not be compared, because the SHA it was verified against or the one
     * it has now is not known; or a claim with its title or its description was rejected since it
     * was verified, on this commit or on one an earlier run reviewed. Posted at low confidence,
     * without its suggestion.
     */
    UNCONFIRMED,
    /** No call got its code, and a later step of the review gave it another risk or confidence. */
    REGRADED,
    /** Not posted: raised again by this review, turned down by a check, or answered already. */
    LEFT_OUT,
    /** Not posted: the diff no longer holds the code it flagged. */
    NOT_IN_DIFF
  }

  /**
   * What superseded runs hand to the next review of the pull request: the findings verified by the
   * time the last of them stood down, each with what it was verified against, and room for the
   * review that takes it to note what it did with each. One instance serves one run: the notes are
   * that run's, so {@link #take} hands every run a copy of its own.
   */
  public record Carried(List<Verified> verified, NotGot notGot) {

    /** No superseded run to carry from — the shape every ordinary review sees. */
    public static final Carried NONE = new Carried(List.of());

    public Carried {
      verified = List.copyOf(verified);
    }

    public Carried(List<Verified> verified) {
      this(verified, new NotGot());
    }

    public boolean isEmpty() {
      return verified.isEmpty();
    }
  }

  /**
   * A carried finding on the current head.
   *
   * @param finding the finding, on the path the diff has its file at
   * @param unchanged whether the finding may stand as the run that verified it left it: its file is
   *     byte for byte the file that run reviewed, the same blob SHA ({@link Verified#fileSha}), and
   *     no rejection since casts a doubt on it, on this commit ({@link #unconfirmedWhere}) or on an
   *     earlier one, whose record then comes without a SHA ({@link Verified#doubted})
   * @param verified the record it was carried as
   */
  record Placed(ReviewResponse.Finding finding, boolean unchanged, Verified verified) {}

  /**
   * What one review call got: the files it was given and the diff text written for them, which may
   * hold a file in part or not at all. The part of a file's patch the text carries is the same for
   * every carried finding asked about the call, so it is read once a call ({@link #part}).
   */
  static final class Sent {

    private final List<GitHubPullRequestClient.FileDiff> files;
    private final String text;
    private final Map<GitHubPullRequestClient.FileDiff, SentPart> parts = new ConcurrentHashMap<>();

    Sent(List<GitHubPullRequestClient.FileDiff> files, String text) {
      this.files = List.copyOf(files);
      this.text = text;
    }

    List<GitHubPullRequestClient.FileDiff> files() {
      return files;
    }

    String text() {
      return text;
    }

    /**
     * The part of {@code file}'s patch this call's text carries, read the first time it is asked.
     */
    SentPart part(GitHubPullRequestClient.FileDiff file) {
      return parts.computeIfAbsent(file, one -> SentPart.of(one, text));
    }
  }

  /**
   * The part of a file's patch a call's text carries ({@link ReviewDiffFormatter#sentPatch}), as
   * {@link #received} reads it.
   *
   * @param whole whether the call got the whole patch
   * @param headLines the head-side line numbers of the lines it got
   * @param removedLines the base-side line numbers of the removed lines it got
   */
  record SentPart(boolean whole, Set<Integer> headLines, Set<Integer> removedLines) {

    static SentPart of(GitHubPullRequestClient.FileDiff file, String text) {
      var sent = ReviewDiffFormatter.sentPatch(file, text);
      var lines = PatchIndex.parse(sent).lines();
      return new SentPart(
          sent.equals(file.patch()),
          numbersOf(lines, PatchIndex.Line::onRight, PatchIndex.Line::rightLine),
          numbersOf(lines, PatchIndex.Line::deleted, PatchIndex.Line::leftLine));
    }

    private static Set<Integer> numbersOf(
        List<PatchIndex.Line> lines,
        Predicate<PatchIndex.Line> side,
        ToIntFunction<PatchIndex.Line> number) {
      return lines.stream().filter(side).map(number::applyAsInt).collect(Collectors.toSet());
    }
  }

  /**
   * The findings a superseded run carried, placed on this head once for the run, and the review
   * calls that answered: what the last step needs to add the ones no call got.
   *
   * @param findings the carried findings whose code the diff still holds, as {@link #stillInDiff}
   *     placed them
   * @param answered what each review call that answered got
   * @param session the review's session, whose head the verifier's earlier rejections are kept for
   */
  record Carry(List<Placed> findings, List<Sent> answered, ReviewSession session) {}

  /** A pull request as the signed webhook payload names it, so a rename changes nothing. */
  private record PrKey(long installationId, long repositoryId, int prNumber) {

    static PrKey of(RepoScope scope, int prNumber) {
      return new PrKey(scope.installationId(), scope.repositoryId(), prNumber);
    }
  }

  private final Object lock = new Object();

  /** Insertion-ordered so eviction past the cap drops the least recently stashed pull request. */
  private final Map<PrKey, Carried> entries = new LinkedHashMap<>();

  /**
   * Records the verified findings of a run that stood down because {@code supersedingSha} displaced
   * {@code supersededSha} while it reviewed, in place of whatever was kept for the pull request and
   * never added to it: the run took that ({@code previous}), and what it hands on says what became
   * of it. A run that verified nothing leaves nothing behind. The count carried is logged at WARN:
   * a replacement that then posts a quiet review must be readable as "carried N and cleared them",
   * never mistaken for a clean pass over a clean head.
   *
   * <p>What is handed on, said once. A finding this run posted without a review call that got its
   * code ({@code previous}'s {@link NotGot}) is still the earlier run's: it is handed on as that
   * run verified it, with its grade, suggestion, file SHA and head, whatever this run posted it as.
   * Every other finding is handed on as this run left it: its own findings, and a carried one a
   * call of its got and screened, at the grade its screens and verifier gave it, with this head and
   * this head's file SHA. A carried finding this run's verifier turned down, or whose code left the
   * diff, is not among the findings and is not handed on. The entry replaces any other for the pull
   * request.
   *
   * @param run the run that stood down and the head that displaced it
   * @param files the pull request's files at the head the run reviewed
   * @param previous what the run was itself carrying
   */
  public void stash(
      Supersession run,
      List<ReviewResponse.Finding> findings,
      List<GitHubPullRequestClient.FileDiff> files,
      Carried previous) {
    var verified = handedOn(findings, files, run.supersededSha(), previous);
    replace(PrKey.of(run.scope(), run.prNumber()), verified);
    if (verified.isEmpty()) {
      // The run took whatever was kept for the pull request and hands none of it on.
      return;
    }
    Log.warnf(
        "Review of %s/%s #%d on head %s was superseded by %s — carrying %d of its %d verified"
            + " findings into the replacement run",
        run.owner(),
        run.repo(),
        run.prNumber(),
        shortSha(run.supersededSha()),
        shortSha(run.supersedingSha()),
        verified.size(),
        findings.size());
  }

  /**
   * A run that stood down: the pull request it reviewed, the head it reviewed ({@code
   * supersededSha}) and the head that displaced it ({@code supersedingSha}).
   */
  public record Supersession(
      RepoScope scope,
      String owner,
      String repo,
      int prNumber,
      String supersededSha,
      String supersedingSha) {}

  /**
   * The records {@code findings}, what a run ended with on {@code head}, are handed on as: the
   * first {@link #MAX_FINDINGS} of them, each record once. Of two that are one in file, line, title
   * and quote, the one of the higher risk is kept, then of the higher confidence, then the first.
   */
  private static List<Verified> handedOn(
      List<ReviewResponse.Finding> findings,
      List<GitHubPullRequestClient.FileDiff> files,
      String head,
      Carried previous) {
    var kept = findings.size() > MAX_FINDINGS ? findings.subList(0, MAX_FINDINGS) : findings;
    var byId = new LinkedHashMap<String, Verified>();
    for (var finding : kept) {
      var verified =
          previous
              .notGot()
              .recordOf(finding)
              // One record is one finding, however many were posted alike.
              .filter(earlier -> !byId.containsKey(earlier.id()))
              .orElseGet(
                  () ->
                      new Verified(
                          finding.carriedAs(null),
                          shaOf(files, finding.file()),
                          head,
                          idOf(finding)));
      byId.merge(
          verified.id(),
          verified,
          (first, later) -> STRONGER_FIRST.compare(later, first) < 0 ? later : first);
    }
    return List.copyOf(byId.values());
  }

  /** Records by the grade of their findings: the higher risk first, then the higher confidence. */
  private static final Comparator<Verified> STRONGER_FIRST =
      Comparator.comparing((Verified one) -> RiskLevel.fromString(one.finding().risk()))
          .thenComparing(one -> Confidence.fromString(one.finding().confidence()));

  /** Puts {@code verified} in place of the pull request's entry; nothing to keep removes it. */
  private void replace(PrKey key, List<Verified> verified) {
    synchronized (lock) {
      // Re-inserted so the entry counts as the newest for eviction purposes.
      entries.remove(key);
      if (verified.isEmpty()) {
        return;
      }
      entries.put(key, new Carried(verified));
      while (entries.size() > MAX_PULL_REQUESTS) {
        entries.remove(entries.keySet().iterator().next());
      }
    }
  }

  /**
   * Marks the records {@code ids} of the pull request's entry as doubted ({@link Verified#doubted})
   * and changes nothing else of it: no record is added, dropped or regraded, since the run that
   * casts the doubt has posted nothing and what it ended with is not what is kept. An entry that is
   * gone, or was replaced by one without those records, is left as it is.
   */
  private void doubt(PrKey key, Set<String> ids) {
    synchronized (lock) {
      // Replaced in place, so the entry keeps its turn for eviction.
      entries.computeIfPresent(
          key,
          (unused, entry) ->
              new Carried(
                  entry.verified().stream()
                      .map(one -> ids.contains(one.id()) ? one.doubted() : one)
                      .toList()));
    }
  }

  /** A record's identity: a digest of the file, line, title and quote of the finding verified. */
  static String idOf(ReviewResponse.Finding finding) {
    return SuggestionFormatter.findingKey(
        finding.file(), finding.line(), finding.title() + '\0' + finding.suggestionOld());
  }

  /** The blob SHA of the file a finding is on, or empty when the listing gives none. */
  private static String shaOf(List<GitHubPullRequestClient.FileDiff> files, String file) {
    return files.stream()
        .filter(listed -> Objects.equals(listed.filename(), file))
        .map(GitHubPullRequestClient.FileDiff::sha)
        .filter(Objects::nonNull)
        .findFirst()
        .orElse("");
  }

  /**
   * What superseded runs of this pull request left, for the review of {@code headSha}, whichever
   * head that is. The entry stays until {@link #posted}, so a run that ends without posting leaves
   * it to the next. Each call hands out a copy with notes of its own ({@link NotGot}): a run that
   * took the entry and failed must not leave its notes to the run that takes it next.
   */
  public Carried take(RepoScope scope, String owner, String repo, int prNumber, String headSha) {
    Carried kept;
    synchronized (lock) {
      kept = entries.get(PrKey.of(scope, prNumber));
    }
    if (kept == null) {
      return Carried.NONE;
    }
    var key = PrKey.of(scope, prNumber);
    var carried = new Carried(kept.verified(), new NotGot(ids -> doubt(key, ids)));
    Log.infof(
        "Carrying %d findings from the superseded review of %s/%s #%d on head %s into the review"
            + " of %s",
        carried.verified().size(),
        owner,
        repo,
        prNumber,
        LogSafe.oneLine(verifiedOn(carried)),
        shortSha(headSha));
    return carried;
  }

  /**
   * Records that a review of the pull request was posted: every carried finding was posted, left
   * out or dropped by that review, as its summary says, and nothing is carried further.
   */
  public void posted(RepoScope scope, int prNumber) {
    synchronized (lock) {
      entries.remove(PrKey.of(scope, prNumber));
    }
  }

  /**
   * A closed or merged pull request gets no further review, and a reopening does not bring the
   * entry back. In memory only.
   */
  void onClosure(@Observes PullRequestClosure closure) {
    if (closure.closed()) {
      posted(closure.scope(), closure.prNumber());
    }
  }

  /**
   * The carried findings whose flagged code the current diff still holds, among the lines the head
   * has or the ones the pull request removes, each on the path the diff has it at and with whether
   * its file is the file it was verified against ({@link Placed#unchanged}). One whose code the
   * diff holds in neither place is left behind. A finding on a line of the base that the
   * superseding push went on to remove is therefore kept, as a finding about removed code. So is
   * one on a file listed without a patch whose text at the head could not be read: nothing else
   * holds it yet, so left behind it would be lost, and it is posted at low confidence unless its
   * file is the one it was verified against.
   *
   * @param files the pull request's files at the current head
   */
  static List<Placed> stillInDiff(
      Carried carried,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      List<GitHubPullRequestClient.FileDiff> files) {
    var placed = new ArrayList<Placed>();
    var headListing = HeadListing.of(files);
    for (var verified : carried.verified()) {
      var finding = onCurrentPath(verified, headListing, renameTargets).carriedAs(verified.id());
      if (lineResolver.mayHoldCode(finding.file(), finding.suggestionOld())
          || lineResolver
              .locateRemovedQuote(finding.file(), finding.suggestionOld(), finding.line())
              .isPresent()) {
        placed.add(
            new Placed(
                finding,
                !verified.fileSha().isEmpty()
                    && verified.fileSha().equals(shaOf(files, finding.file())),
                verified));
      }
    }
    return placed;
  }

  /**
   * Whether the review call that got {@code call} got the code {@code finding} flags: every line
   * its quote sits on, in the head file or among the removed lines, is in the part of the file's
   * patch the call's text carries ({@link ReviewDiffFormatter#sentPatch}). A finding with no quote
   * is only got with the whole patch. One whose quote is not placed, because it fits several places
   * or the search for it gave a line up, is not got: nothing says which lines it is about.
   *
   * <p>This decides who answers for a carried finding. The screen and the verifier read a finding
   * against the text of the call alone: with the code there they judge it like any finding the call
   * raised, and without it they would read a missing quote and a file without the flagged code. It
   * is asked of each finding, not of its file: a file sent in part still has findings whose code
   * was sent.
   */
  static boolean received(
      ReviewResponse.Finding finding, Sent call, DiffLineResolver lineResolver) {
    return call.files().stream()
        .filter(file -> Objects.equals(file.filename(), finding.file()))
        .anyMatch(file -> received(finding, call.part(file), lineResolver));
  }

  private static boolean received(
      ReviewResponse.Finding finding, SentPart sent, DiffLineResolver lineResolver) {
    var inHead = lineResolver.locateQuote(finding.file(), finding.suggestionOld(), finding.line());
    if (inHead.isPresent()) {
      return IntStream.rangeClosed(inHead.get().startLine(), inHead.get().endLine())
          .allMatch(sent.headLines()::contains);
    }
    var removed =
        lineResolver.locateRemovedQuote(finding.file(), finding.suggestionOld(), finding.line());
    if (removed.isPresent()) {
      return IntStream.rangeClosed(removed.get().startLine(), removed.get().endLine())
          .allMatch(sent.removedLines()::contains);
    }
    return !quotesCode(finding) && sent.whole();
  }

  /**
   * {@code response} with the {@code carried} findings whose code {@code call} got ({@link
   * #received}) ahead of its own, so that call screens and verifies them like the findings it
   * raised. A carried finding the response raises again itself is left out: the fresh one was
   * written against the current head.
   */
  static ReviewResponse joined(
      ReviewResponse response, List<Placed> carried, Sent call, DiffLineResolver lineResolver) {
    return ahead(
        response,
        carried.stream()
            .map(Placed::finding)
            .filter(f -> received(f, call, lineResolver) && !raisedAgain(response, f))
            .toList());
  }

  private static boolean raisedAgain(ReviewResponse response, ReviewResponse.Finding carried) {
    return response.findings().stream()
        .anyMatch(
            own ->
                FilePaths.same(own.file(), carried.file())
                    && DefectIdentity.sameDefect(own, carried));
  }

  /**
   * The {@code carried} findings whose code none of {@code calls}, the review calls that answered,
   * got, each as it was verified: no call can screen them. What the pull request or the verifier
   * has already said of a finding is asked of it at this grade, before {@link #joinedUnscreened}
   * lowers the ones it cannot let stand.
   *
   * <p>The split is made on {@link #received} alone, the same answer {@link #joined} acted on, and
   * never on what the screens left: a finding a call screened and the verifier turned down is not
   * brought back here.
   */
  static List<Placed> gotByNoCall(
      List<Placed> carried, List<Sent> calls, DiffLineResolver resolver) {
    return carried.stream()
        .filter(one -> calls.stream().noneMatch(call -> received(one.finding(), call, resolver)))
        .toList();
  }

  /** The findings of {@code candidates} that {@code kept}, what a filter left of them, holds. */
  static List<Placed> among(List<Placed> candidates, ReviewResponse kept) {
    var ids =
        kept.findings().stream()
            .map(ReviewResponse.Finding::carriedId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    return candidates.stream().filter(one -> ids.contains(one.verified().id())).toList();
  }

  /**
   * {@code candidates} with each one of {@code doubted} no longer standing as the earlier run left
   * it, whatever its file: it is posted as a finding this review could not confirm ({@link
   * Outcome#UNCONFIRMED}), at low confidence and without its suggestion. The doubt stays with the
   * record: it loses the file SHA it was verified against ({@link Verified#doubted}), in this run's
   * copy and, at once, in what is kept for the pull request ({@link NotGot#doubted}). So however
   * this run ends (superseded, failed, stopped by a gate), no later head can take the record's file
   * for unchanged and post it as verified. A later run screens it if a call gets its code, and
   * lists it unconfirmed if none does.
   */
  static List<Placed> unconfirmedWhere(
      List<Placed> candidates, List<ReviewResponse.Finding> doubted, NotGot notGot) {
    var ids =
        doubted.stream()
            .map(ReviewResponse.Finding::carriedId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    notGot.doubted(ids);
    return candidates.stream()
        .map(
            one ->
                ids.contains(one.verified().id())
                    ? new Placed(one.finding(), false, one.verified().doubted())
                    : one)
        .toList();
  }

  /**
   * {@code response} with the {@code unscreened} carried findings ahead of its own: the ones no
   * review call got ({@link #gotByNoCall}) that nothing else has ruled out. Each was verified
   * against an older head, so one is posted as it was left only while its file is byte for byte the
   * file that was reviewed then ({@link Placed#unchanged}). Any other is posted at low confidence
   * and without its suggestion ({@link #unverified}): the file changed, what it was is not known,
   * or a claim with the finding's title or description was rejected since it was verified ({@link
   * #unconfirmedWhere}). A change in another file, a caller's say, does not show here: that is the
   * limit of a finding this run could not read.
   *
   * <p>Every finding of {@code response} has passed this run's screens and verifier, so it always
   * stays, with one exception. Where one of them is the same defect on the same lines as a carried
   * finding no call got ({@link #restates}), one of the two is posted, never both: the carried one
   * is left out, as {@link #joined} leaves out one a call raised again, unless every such finding
   * of this run is at low confidence and the carried one stands on an unchanged file. Then the
   * carried one is posted and those are left out. A carried finding that could only be posted at
   * low confidence never takes the place of a finding this run verified. A carried finding that
   * quotes no code gives way to the same defect raised anywhere in its file, as it does when a call
   * screens it.
   *
   * @param placed every carried finding the diff still holds the code of, noted for the summary
   * @param notGot where each carried finding posted here is noted, for {@link #stash}
   */
  static ReviewResponse joinedUnscreened(
      ReviewResponse response, List<Placed> placed, List<Placed> unscreened, NotGot notGot) {
    notGot.placed(placed);
    var posted = new ArrayList<ReviewResponse.Finding>();
    var givingWay = new ArrayList<ReviewResponse.Finding>();
    for (var carried : unscreened) {
      var again =
          response.findings().stream().filter(own -> restates(own, carried.finding())).toList();
      if (takesThePlaceOf(again, carried, response)) {
        var as = carried.unchanged() ? carried.finding() : unverified(carried.finding());
        posted.add(as);
        givingWay.addAll(again);
        notGot.postedUnscreened(carried, as);
      }
    }
    return ahead(
        givingWay.isEmpty()
            ? response
            : response.withFindings(
                response.findings().stream().filter(own -> !givingWay.contains(own)).toList()),
        posted);
  }

  /**
   * Whether {@code carried}, which no call got, is posted where this run's {@code again} state the
   * same defect on its lines: only over findings at low confidence, and only while it stands.
   */
  private static boolean takesThePlaceOf(
      List<ReviewResponse.Finding> again, Placed carried, ReviewResponse response) {
    if (!quotesCode(carried.finding()) && raisedAgain(response, carried.finding())) {
      return false;
    }
    return again.isEmpty()
        || carried.unchanged()
            && again.stream().allMatch(own -> LOW_CONFIDENCE.equalsIgnoreCase(own.confidence()));
  }

  /**
   * Whether {@code own}, a finding of this run, is {@code carried} over again: the same defect in
   * the same file within the lines the deduplicator takes as one place.
   */
  private static boolean restates(ReviewResponse.Finding own, ReviewResponse.Finding carried) {
    return Objects.equals(own.file(), carried.file())
        && Math.abs(own.line() - carried.line()) <= FindingDeduplicator.LINE_TOLERANCE
        && DefectIdentity.sameDefect(own, carried);
  }

  private static boolean quotesCode(ReviewResponse.Finding finding) {
    return finding.suggestionOld() != null && !finding.suggestionOld().isBlank();
  }

  /**
   * {@code finding} as the quote screen leaves a finding whose code it cannot vouch for: confidence
   * capped at low, so it cannot block, and the proposed fix taken away. Its quote stays, as the
   * anchor later rounds find it by.
   */
  private static ReviewResponse.Finding unverified(ReviewResponse.Finding finding) {
    return finding.with(
        finding.risk(),
        LOW_CONFIDENCE,
        finding.file(),
        finding.line(),
        finding.title(),
        finding.description(),
        finding.suggestionOld(),
        null);
  }

  private static ReviewResponse ahead(
      ReviewResponse response, List<ReviewResponse.Finding> carried) {
    if (carried.isEmpty()) {
      return response;
    }
    var findings = new ArrayList<>(carried);
    findings.addAll(response.findings());
    return response.withFindings(findings);
  }

  /**
   * The finding on the name its file has now: the one its content stands at, else the pull
   * request's own rename of it. {@link DiffLineResolver#placeNow} is not asked: it goes by the
   * stored rounds, and the run that verified the finding is none of them, so there is no comparison
   * with its head.
   */
  private static ReviewResponse.Finding onCurrentPath(
      Verified verified, HeadListing headListing, Map<String, String> renameTargets) {
    var finding = verified.finding();
    var path =
        headListing
            .standing(verified.fileSha(), finding.file())
            .map(HeadListing.Standing::path)
            .orElseGet(() -> renameTargets.getOrDefault(finding.file(), finding.file()));
    return FollowUpAnalyzer.onPath(finding, path);
  }

  /**
   * The summary's review-scope note for a carry-over, in the voice of the other scope notes: what
   * became, in this review, of each finding an earlier run carried into it. Every count is taken
   * from the finding the review ended with for that record ({@link NotGot#outcomeOf}), so each
   * record is counted once and the note claims no check that was not made. Empty when nothing was
   * carried.
   *
   * @param endedWith the findings the review ended with
   */
  static String formatScopeNote(Carried carried, List<ReviewResponse.Finding> endedWith) {
    if (carried.isEmpty()) {
      return "";
    }
    var count = carried.verified().size();
    var heads = headsOf(carried);
    var ended = new HashMap<String, ReviewResponse.Finding>();
    endedWith.stream()
        .filter(finding -> finding.carriedId() != null)
        .forEach(finding -> ended.putIfAbsent(finding.carriedId(), finding));
    var byOutcome =
        carried.verified().stream()
            .collect(
                Collectors.groupingBy(
                    one -> carried.notGot().outcomeOf(one, ended.get(one.id())),
                    Collectors.counting()));
    var parts = new ArrayList<String>();
    for (var outcome : Outcome.values()) {
      var of = byOutcome.getOrDefault(outcome, 0L);
      if (of > 0) {
        parts.add(of + " " + SAID.get(outcome));
      }
    }
    return count
        + (count == 1 ? " finding" : " findings")
        + (heads.size() == 1
            ? " from the review of superseded head `"
            : " from the reviews of superseded heads `")
        + String.join("`, `", heads)
        + "`, abandoned when the pull request head moved, "
        + (count == 1 ? "was" : "were")
        + " carried into this review: "
        + String.join("; ", parts);
  }

  /** How the note says each outcome, after its count; the wording fits one finding or several. */
  private static final Map<Outcome, String> SAID =
      Map.of(
          Outcome.CHECKED_AGAIN,
          "put through the checks this review makes of its own findings, and posted",
          Outcome.STANDS,
          "posted as the earlier review left it, its file being unchanged since",
          Outcome.UNCONFIRMED,
          "listed at low confidence and without a suggested fix: no review call read its code, and"
              + " its file changed or could not be compared, or a claim like it was rejected since"
              + " it was verified",
          Outcome.REGRADED,
          "posted with a grade a later step of this review set, no review call having read its"
              + " code",
          Outcome.LEFT_OUT,
          "left out, because this review raised the same defect itself, its checks rejected it or"
              + " it was already answered on the pull request",
          Outcome.NOT_IN_DIFF,
          "dropped, because the diff no longer holds the code it flagged");

  /** The heads the carried findings were verified on, shortened, each once, in their order. */
  private static List<String> headsOf(Carried carried) {
    return carried.verified().stream()
        .map(Verified::head)
        .map(SupersededFindingsCarryover::shortSha)
        .distinct()
        .toList();
  }

  private static String verifiedOn(Carried carried) {
    return String.join(", ", headsOf(carried));
  }

  private static String shortSha(String sha) {
    return sha != null && sha.length() > 7 ? sha.substring(0, 7) : sha;
  }
}
