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
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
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
 * the coalesced run that replaces it (#806).
 *
 * <p>#704 made a run whose head moved abandon its post, because the dispatcher's coalesced run for
 * the new head re-reviews and posts in its place. That is right for the review body, but the
 * standing-down run's findings — generated, verified and paid for — were dropped with it, and
 * nothing about a fresh pass guarantees it finds them again. On a pull request pushed to while
 * under review, every run that found something was discarded and the only outcome that reached
 * GitHub was an approval from the one run that found nothing. The superseded run's findings are
 * stashed here instead, and the replacement adds those whose code the new diff still holds to its
 * own findings: one whose code a review call got is screened, verified and posted like any finding
 * that call raised ({@link #received}), and one whose code no call got is posted as the superseded
 * run verified it while its file is the file that run reviewed, and unable to block otherwise
 * ({@link #joinedUnscreened}). No reader has seen them, so they are never listed to the model, or
 * counted, as previous findings (#1411).
 *
 * <p>The hand-off is keyed by pull request and holds one entry per pull request, so it can neither
 * leak across pull requests nor accumulate across pushes: a later abandon replaces the entry, and
 * the replacement run takes it exactly once. It is released only to the review of the head that
 * superseded the run — any other next review of the pull request drops it, because that review is
 * not the one that displaced it. The entry itself is capped in findings, and the store in pull
 * requests, so a burst of abandoned runs cannot grow it without bound. State is per replica and
 * lost on restart, which is the same bound the dispatcher's own coalescing state has.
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

  /**
   * What one superseded run hands to its replacement: the head it reviewed, the head that displaced
   * it, and the findings verified by the time it stood down, each with what it was verified
   * against, and room for the replacement to note which of them it could not screen.
   */
  public record Carried(
      String supersededSha, String supersedingSha, List<Verified> verified, NotGot notGot) {

    /** No superseded run to carry from — the shape every ordinary review sees. */
    public static final Carried NONE = new Carried("", "", List.of());

    public Carried {
      verified = List.copyOf(verified);
    }

    public Carried(String supersededSha, String supersedingSha, List<Verified> verified) {
      this(supersededSha, supersedingSha, verified, new NotGot());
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

  private record PrKey(String owner, String repo, int prNumber) {}

  private final Object lock = new Object();

  /** Insertion-ordered so eviction past the cap drops the least recently stashed pull request. */
  private final Map<PrKey, Carried> entries = new LinkedHashMap<>();

  /**
   * Records the verified findings of a run that stood down because {@code supersedingSha} displaced
   * {@code supersededSha} while it reviewed. A run that verified nothing leaves nothing behind. The
   * count carried is logged at WARN: a replacement that then posts a quiet review must be readable
   * as "carried N and cleared them", never mistaken for a clean pass over a clean head.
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
      String owner,
      String repo,
      int prNumber,
      String supersededSha,
      String supersedingSha,
      List<ReviewResponse.Finding> findings,
      List<GitHubPullRequestClient.FileDiff> files,
      Carried previous) {
    if (findings.isEmpty()) {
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
    var key = new PrKey(owner, repo, prNumber);
    synchronized (lock) {
      // Re-inserted so the entry counts as the newest for eviction purposes.
      entries.remove(key);
      entries.put(key, new Carried(supersededSha, supersedingSha, verified));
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
   * Points the entry waiting for the review of {@code stoppedHead} at {@code newHead}, for a
   * replacement that was itself superseded before it took the entry (#1576). The run that ended
   * reviewed nothing, so the entry keeps its superseded head and its findings; only the head whose
   * review receives them changes. An entry waiting for any other head is left as it is.
   */
  public void retarget(
      String owner, String repo, int prNumber, String stoppedHead, String newHead) {
    if (stoppedHead == null || newHead == null || newHead.isBlank()) {
      return;
    }
    var key = new PrKey(owner, repo, prNumber);
    Carried carried;
    synchronized (lock) {
      carried = entries.get(key);
      if (carried == null || !carried.supersedingSha().equalsIgnoreCase(stoppedHead)) {
        return;
      }
      entries.put(key, new Carried(carried.supersededSha(), newHead, carried.verified()));
    }
    Log.warnf(
        "Review of %s/%s #%d on head %s was superseded by %s before it took the %d findings carried"
            + " from the superseded review of %s — carrying them into the review of %s instead",
        owner,
        repo,
        prNumber,
        shortSha(stoppedHead),
        shortSha(newHead),
        carried.verified().size(),
        verifiedOn(carried),
        shortSha(newHead));
  }

  /**
   * Removes and returns what the superseded run of this pull request left for the review of {@code
   * headSha}. The entry is dropped whether or not it is released: a review of any other head is not
   * the run that displaced the superseded one, and holding the findings for a review that may never
   * come would leak them into an unrelated later run.
   */
  public Carried take(String owner, String repo, int prNumber, String headSha) {
    Carried carried;
    synchronized (lock) {
      carried = entries.remove(new PrKey(owner, repo, prNumber));
    }
    if (carried == null) {
      return Carried.NONE;
    }
    if (!carried.supersedingSha().equalsIgnoreCase(headSha)) {
      Log.warnf(
          "Dropping %d findings carried from the superseded review of %s/%s #%d on head %s: this"
              + " review is of %s, not the head that superseded it (%s)",
          carried.verified().size(),
          owner,
          repo,
          prNumber,
          verifiedOn(carried),
          shortSha(headSha),
          shortSha(carried.supersedingSha()));
      return Carried.NONE;
    }
    Log.infof(
        "Carrying %d findings from the superseded review of %s/%s #%d on head %s into the review"
            + " of %s",
        carried.verified().size(), owner, repo, prNumber, verifiedOn(carried), shortSha(headSha));
    return carried;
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
      if (calls.stream().anyMatch(call -> received(finding, call, resolver))
          || (!quotesCode(finding) && raisedAgain(response, finding))) {
        continue;
      }
      var again = response.findings().stream().filter(own -> restates(own, finding)).toList();
      boolean carriedIsStronger =
          placed.unchanged() && again.stream().allMatch(SupersededFindingsCarryover::weak);
      if (again.isEmpty() || carriedIsStronger) {
        var as = placed.unchanged() ? finding : unverified(finding);
        posted.add(as);
        leftOut.addAll(again);
        notGot.posted(as, placed.record());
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
   * this review looked at that a fresh pass over the head would not have. Empty when nothing was
   * carried.
   */
  static String formatScopeNote(Carried carried) {
    if (carried.isEmpty()) {
      return "";
    }
    var count = carried.verified().size();
    var heads = headsOf(carried);
    return count
        + (count == 1 ? " finding" : " findings")
        + (heads.size() == 1
            ? " from the review of superseded head `"
            : " from the reviews of superseded heads `")
        + String.join("`, `", heads)
        + "`, abandoned when the pull request head moved, "
        + (count == 1 ? "was" : "were")
        + " carried into this review and checked against the current head. What still holds is"
        + " posted with this review's findings";
  }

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
