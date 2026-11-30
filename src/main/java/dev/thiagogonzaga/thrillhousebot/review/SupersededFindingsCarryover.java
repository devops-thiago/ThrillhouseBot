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

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.PullRequestClosure;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
 * run verified it while its file is the file that run reviewed, and unable to block otherwise
 * ({@link #joinedUnscreened}). No reader has seen them, so they are never listed to the model, or
 * counted, as previous findings (#1411).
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
 * stays until a review of the pull request has been posted ({@link #posted}), so a run that fails
 * or stands down after taking it leaves it for the next one; a run that stands down for a moved
 * head replaces it with what that run hands on. It goes when the pull request is closed. The entry
 * itself is capped in findings, and the store in pull requests, so a burst of abandoned runs cannot
 * grow it without bound: past the cap the pull request least recently stashed loses its entry.
 * State is per replica and lost on restart, which is the same bound the dispatcher's own coalescing
 * state has; the review of the new head reads the whole diff again either way.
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
  public record Verified(ReviewResponse.Finding finding, String fileSha, String head, String id) {}

  /**
   * The carried findings one run posted although no review call of its got their code, each under
   * the finding as it was posted ({@link #joinedUnscreened}). It is what tells, when that run is
   * superseded in turn, which of its findings are still the earlier run's to answer for: those are
   * handed on as they were verified, and everything else as this run left it ({@link #stash}).
   */
  public static final class NotGot {
    private final Map<String, Verified> byPosted = new ConcurrentHashMap<>();

    /** What this run did with each carried record, by {@link Verified#id}. */
    private final Map<String, Noted> outcomes = new ConcurrentHashMap<>();

    /** What became of a record in this run, and the finding it would be posted as. */
    private record Noted(Outcome outcome, String postedAs) {}

    /**
     * Notes what the run did with {@code record}. The latest note stands, so a call that is made
     * again after it failed says what its last attempt did.
     */
    void note(Verified record, Outcome outcome, ReviewResponse.Finding as) {
      outcomes.put(record.id(), new Noted(outcome, keyOf(as)));
    }

    /** Notes {@code outcome} for {@code record} unless the call that got its code already did. */
    void noteUnlessNoted(Verified record, Outcome outcome, ReviewResponse.Finding as) {
      outcomes.putIfAbsent(record.id(), new Noted(outcome, keyOf(as)));
    }

    /**
     * What became of {@code record} in the run this belongs to, given the findings the run ended
     * with. A record whose code the diff no longer held was never placed, so nothing was noted for
     * it. One that was to be posted and is not among the findings was turned down on the way: by
     * the screens or the verifier of the call that got it, or by a later guard.
     */
    Outcome outcomeOf(Verified record, Set<String> endedWith) {
      var noted = outcomes.get(record.id());
      if (noted == null) {
        return Outcome.NOT_IN_DIFF;
      }
      return noted.outcome() == Outcome.LEFT_OUT || endedWith.contains(noted.postedAs())
          ? noted.outcome()
          : Outcome.LEFT_OUT;
    }

    static Set<String> keysOf(List<ReviewResponse.Finding> findings) {
      return findings.stream().map(NotGot::keyOf).collect(Collectors.toSet());
    }

    void posted(ReviewResponse.Finding as, Verified record) {
      byPosted.put(keyOf(as), record);
    }

    Optional<Verified> recordOf(ReviewResponse.Finding posted) {
      return Optional.ofNullable(byPosted.get(keyOf(posted)));
    }

    /** A posted finding by what later steps of the run leave alone: its file, line and title. */
    private static String keyOf(ReviewResponse.Finding finding) {
      return SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
    }
  }

  /** What one review did with a carried finding; the summary's note counts each. */
  enum Outcome {
    /** A review call got its code; it passed that call's screens and verifier and is posted. */
    CHECKED_AGAIN,
    /** No call got its code and its file is unchanged: posted as the earlier run verified it. */
    STANDS,
    /** No call got its code and its file changed or is not known: posted unable to block. */
    UNCONFIRMED,
    /** Not posted: this review raised the same defect itself, or its checks turned it down. */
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
   * @param unchanged whether its file is byte for byte the file the run that verified it reviewed:
   *     the same blob SHA ({@link Verified#fileSha})
   * @param record the record it was carried as
   */
  record Placed(ReviewResponse.Finding finding, boolean unchanged, Verified record) {}

  /**
   * What one review call got: the files it was given and the diff text written for them, which may
   * hold a file in part or not at all.
   */
  record Sent(List<GitHubPullRequestClient.FileDiff> files, String text) {
    Sent {
      files = List.copyOf(files);
    }
  }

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
   * run verified it, with its grade, suggestion, file SHA and head, whether this run could show it
   * standing or only unable to block. Every other finding is handed on as this run left it: its own
   * findings, and a carried one a call of its got and screened, at the grade its screens and
   * verifier gave it, with this head and this head's file SHA. A carried finding this run's
   * verifier turned down, or whose code left the diff, is not among the findings and is not handed
   * on. The entry replaces any other for the pull request.
   *
   * @param files the pull request's files at the head the run reviewed
   * @param previous what the run was itself carrying
   */
  public void stash(
      RepoScope scope,
      String owner,
      String repo,
      int prNumber,
      String supersededSha,
      String supersedingSha,
      List<ReviewResponse.Finding> findings,
      List<GitHubPullRequestClient.FileDiff> files,
      Carried previous) {
    var key = PrKey.of(scope, prNumber);
    if (findings.isEmpty()) {
      // The run took whatever was kept for the pull request and hands none of it on.
      synchronized (lock) {
        entries.remove(key);
      }
      return;
    }
    var kept = findings.size() > MAX_FINDINGS ? findings.subList(0, MAX_FINDINGS) : findings;
    var handedOn = new HashSet<String>();
    var verified =
        kept.stream()
            .map(
                finding ->
                    previous
                        .notGot()
                        .recordOf(finding)
                        // One record is one finding, however many were posted alike.
                        .filter(record -> handedOn.add(record.id()))
                        .orElseGet(
                            () ->
                                new Verified(
                                    finding,
                                    shaOf(files, finding.file()),
                                    supersededSha,
                                    idOf(finding))))
            .toList();
    synchronized (lock) {
      // Re-inserted so the entry counts as the newest for eviction purposes.
      entries.remove(key);
      entries.put(key, new Carried(verified));
      while (entries.size() > MAX_PULL_REQUESTS) {
        entries.remove(entries.keySet().iterator().next());
      }
    }
    Log.warnf(
        "Review of %s/%s #%d on head %s was superseded by %s — carrying %d of its %d verified"
            + " findings into the replacement run",
        owner,
        repo,
        prNumber,
        shortSha(supersededSha),
        shortSha(supersedingSha),
        kept.size(),
        findings.size());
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
    var carried = new Carried(kept.verified());
    Log.infof(
        "Carrying %d findings from the superseded review of %s/%s #%d on head %s into the review"
            + " of %s",
        carried.verified().size(), owner, repo, prNumber, verifiedOn(carried), shortSha(headSha));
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
   * superseding push went on to remove is therefore kept, as a finding about removed code.
   *
   * @param files the pull request's files at the current head
   */
  static List<Placed> stillInDiff(
      Carried carried,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      List<GitHubPullRequestClient.FileDiff> files) {
    var placed = new ArrayList<Placed>();
    for (var verified : carried.verified()) {
      var finding = onCurrentPath(verified.finding(), renameTargets);
      if (lineResolver.isFindingPresent(finding.file(), finding.suggestionOld())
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
        .anyMatch(file -> received(finding, file, call.text(), lineResolver));
  }

  private static boolean received(
      ReviewResponse.Finding finding,
      GitHubPullRequestClient.FileDiff file,
      String text,
      DiffLineResolver lineResolver) {
    var sent = ReviewDiffFormatter.sentPatch(file, text);
    var lines = PatchIndex.parse(sent).lines();
    var inHead = lineResolver.locateQuote(finding.file(), finding.suggestionOld(), finding.line());
    if (inHead.isPresent()) {
      var numbers = numbersOf(lines, PatchIndex.Line::onRight, PatchIndex.Line::rightLine);
      return IntStream.rangeClosed(inHead.get().startLine(), inHead.get().endLine())
          .allMatch(numbers::contains);
    }
    var removed =
        lineResolver.locateRemovedQuote(finding.file(), finding.suggestionOld(), finding.line());
    if (removed.isPresent()) {
      var numbers = numbersOf(lines, PatchIndex.Line::deleted, PatchIndex.Line::leftLine);
      return IntStream.rangeClosed(removed.get().startLine(), removed.get().endLine())
          .allMatch(numbers::contains);
    }
    return !quotesCode(finding) && sent.equals(file.patch());
  }

  private static Set<Integer> numbersOf(
      List<PatchIndex.Line> lines,
      Predicate<PatchIndex.Line> side,
      ToIntFunction<PatchIndex.Line> number) {
    return lines.stream().filter(side).map(number::applyAsInt).collect(Collectors.toSet());
  }

  /**
   * {@code response} with the {@code carried} findings whose code {@code call} got ({@link
   * #received}) ahead of its own, so that call screens and verifies them like the findings it
   * raised. A carried finding the response raises again itself is left out: the fresh one was
   * written against the current head.
   *
   * @param notGot where a carried finding left out here is noted, for the summary's note
   */
  static ReviewResponse joined(
      ReviewResponse response,
      List<Placed> carried,
      Sent call,
      DiffLineResolver lineResolver,
      NotGot notGot) {
    var screened = new ArrayList<ReviewResponse.Finding>();
    for (var placed : carried) {
      var finding = placed.finding();
      if (!received(finding, call, lineResolver)) {
        continue;
      }
      if (raisedAgain(response, finding)) {
        notGot.note(placed.record(), Outcome.LEFT_OUT, finding);
      } else {
        notGot.note(placed.record(), Outcome.CHECKED_AGAIN, finding);
        screened.add(finding);
      }
    }
    return ahead(response, screened);
  }

  private static boolean raisedAgain(ReviewResponse response, ReviewResponse.Finding carried) {
    return response.findings().stream()
        .anyMatch(
            own ->
                FilePaths.same(own.file(), carried.file())
                    && DefectIdentity.sameDefect(own, carried));
  }

  /**
   * {@code response} with the {@code carried} findings whose code none of {@code calls}, the review
   * calls that answered, got: no call can screen them. Each was verified against an older head, so
   * one stands as verified only while its file is byte for byte the file that was reviewed then
   * ({@link Placed#unchanged}). Any other is posted unable to block and without its suggestion
   * ({@link #unverified}): the file changed, or what it was is not known. A change in another file,
   * a caller's say, does not show here: that is the limit of a finding this run could not read.
   *
   * <p>The split is made on {@link #received} alone, the same answer {@link #joined} acted on, and
   * never on what the screens left: a finding a call screened and the verifier turned down is not
   * brought back here.
   *
   * <p>Every finding of {@code response} has passed this run's screens and verifier, so it always
   * stays, with one exception. Where one of them is the same defect on the same lines as a carried
   * finding no call got ({@link #restates}), one of the two is posted, never both: the carried one
   * is left out, as {@link #joined} leaves out one a call raised again, unless every such finding
   * of this run is the weaker statement of it (unable to block, or quoting no code) and the carried
   * one stands as verified. Then the carried one is posted and those are left out. A carried
   * finding that could only be posted unable to block never takes the place of a finding this run
   * verified. A carried finding that quotes no code gives way to the same defect raised anywhere in
   * its file, as it does when a call screens it.
   *
   * @param notGot where each carried finding posted here is noted, for {@link #stash}
   */
  static ReviewResponse joinedUnscreened(
      ReviewResponse response,
      List<Placed> carried,
      List<Sent> calls,
      DiffLineResolver resolver,
      NotGot notGot) {
    var posted = new ArrayList<ReviewResponse.Finding>();
    var leftOut = new ArrayList<ReviewResponse.Finding>();
    for (var placed : carried) {
      var finding = placed.finding();
      if (calls.stream().anyMatch(call -> received(finding, call, resolver))) {
        // Its call screened it: it is among the findings when it passed, and not when it did not.
        notGot.noteUnlessNoted(placed.record(), Outcome.CHECKED_AGAIN, finding);
        continue;
      }
      var again = response.findings().stream().filter(own -> restates(own, finding)).toList();
      boolean carriedIsStronger =
          placed.unchanged() && again.stream().allMatch(SupersededFindingsCarryover::weak);
      boolean raisedHere = !quotesCode(finding) && raisedAgain(response, finding);
      if (!raisedHere && (again.isEmpty() || carriedIsStronger)) {
        var as = placed.unchanged() ? finding : unverified(finding);
        posted.add(as);
        leftOut.addAll(again);
        notGot.posted(as, placed.record());
        notGot.note(placed.record(), placed.unchanged() ? Outcome.STANDS : Outcome.UNCONFIRMED, as);
      } else {
        notGot.note(placed.record(), Outcome.LEFT_OUT, finding);
      }
    }
    return ahead(
        leftOut.isEmpty()
            ? response
            : response.withFindings(
                response.findings().stream().filter(own -> !leftOut.contains(own)).toList()),
        posted);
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

  /** A finding that cannot block, or that quotes no code to hold it to. */
  private static boolean weak(ReviewResponse.Finding finding) {
    return LOW_CONFIDENCE.equalsIgnoreCase(finding.confidence()) || !quotesCode(finding);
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
    return new ReviewResponse.Finding(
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

  private static ReviewResponse.Finding onCurrentPath(
      ReviewResponse.Finding finding, Map<String, String> renameTargets) {
    var path = renameTargets.getOrDefault(finding.file(), finding.file());
    if (path.equals(finding.file())) {
      return finding;
    }
    return new ReviewResponse.Finding(
        finding.risk(),
        finding.confidence(),
        path,
        finding.line(),
        finding.title(),
        finding.description(),
        finding.suggestionOld(),
        finding.suggestionNew());
  }

  /**
   * The summary's review-scope note for a carry-over, in the voice of the other scope notes: what
   * became, in this review, of each finding an earlier run carried into it. Every count is taken
   * from what the run did with that finding ({@link NotGot#outcomeOf}), so the note claims no check
   * that was not made. Empty when nothing was carried.
   *
   * @param endedWith the findings the review ended with
   */
  static String formatScopeNote(Carried carried, List<ReviewResponse.Finding> endedWith) {
    if (carried.isEmpty()) {
      return "";
    }
    var count = carried.verified().size();
    var heads = headsOf(carried);
    var posted = NotGot.keysOf(endedWith);
    var byOutcome =
        carried.verified().stream()
            .collect(
                Collectors.groupingBy(
                    record -> carried.notGot().outcomeOf(record, posted), Collectors.counting()));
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
          "posted as the earlier review verified it, its file being unchanged since",
          Outcome.UNCONFIRMED,
          "listed at low confidence and without a suggested fix, because this review could not"
              + " confirm it against the current code",
          Outcome.LEFT_OUT,
          "left out, because this review raised the same defect itself or its checks rejected it",
          Outcome.NOT_IN_DIFF,
          "dropped, because the diff no longer holds the code it flagged");

  /** The heads the carried findings were verified on, shortened, each once and oldest first. */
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
