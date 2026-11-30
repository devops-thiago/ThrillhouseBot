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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * run verified it while that code is as the run reviewed it, and unable to block otherwise ({@link
 * #joinedUnscreened}). No reader has seen them, so they are never listed to the model, or counted,
 * as previous findings (#1411).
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

  /**
   * What one superseded run hands to its replacement: the head it reviewed, the head that displaced
   * it, the findings it had verified by the time it stood down, and beside each a mark of the code
   * it was verified against ({@link #around}; empty when none could be taken).
   */
  public record Carried(
      String supersededSha,
      String supersedingSha,
      List<ReviewResponse.Finding> findings,
      List<String> around) {

    /** No superseded run to carry from — the shape every ordinary review sees. */
    public static final Carried NONE = new Carried("", "", List.of());

    public Carried {
      findings = List.copyOf(findings);
      around = List.copyOf(around);
    }

    /** Findings carried with no mark of the code they were verified against. */
    public Carried(
        String supersededSha, String supersedingSha, List<ReviewResponse.Finding> findings) {
      this(supersededSha, supersedingSha, findings, Collections.nCopies(findings.size(), ""));
    }

    public boolean isEmpty() {
      return findings.isEmpty();
    }
  }

  /**
   * A carried finding on the current head.
   *
   * @param finding the finding, on the path the diff has its file at
   * @param unchanged whether the hunk its quote is in holds the lines of the head file the
   *     superseded run reviewed ({@link #around})
   */
  record Placed(ReviewResponse.Finding finding, boolean unchanged) {}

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
   * @param reviewed the diff the superseded run reviewed, which each finding's code is marked from
   */
  public void stash(
      String owner,
      String repo,
      int prNumber,
      String supersededSha,
      String supersedingSha,
      List<ReviewResponse.Finding> findings,
      DiffLineResolver reviewed) {
    if (findings.isEmpty()) {
      return;
    }
    var kept = findings.size() > MAX_FINDINGS ? findings.subList(0, MAX_FINDINGS) : findings;
    var around = kept.stream().map(finding -> around(reviewed, finding)).toList();
    var key = new PrKey(owner, repo, prNumber);
    synchronized (lock) {
      // Re-inserted so the entry counts as the newest for eviction purposes.
      entries.remove(key);
      entries.put(key, new Carried(supersededSha, supersedingSha, kept, around));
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
      entries.put(
          key, new Carried(carried.supersededSha(), newHead, carried.findings(), carried.around()));
    }
    Log.warnf(
        "Review of %s/%s #%d on head %s was superseded by %s before it took the %d findings carried"
            + " from the superseded review of %s — carrying them into the review of %s instead",
        owner,
        repo,
        prNumber,
        shortSha(stoppedHead),
        shortSha(newHead),
        carried.findings().size(),
        shortSha(carried.supersededSha()),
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
          carried.findings().size(),
          owner,
          repo,
          prNumber,
          shortSha(carried.supersededSha()),
          shortSha(headSha),
          shortSha(carried.supersedingSha()));
      return Carried.NONE;
    }
    Log.infof(
        "Carrying %d findings from the superseded review of %s/%s #%d on head %s into the review"
            + " of %s",
        carried.findings().size(),
        owner,
        repo,
        prNumber,
        shortSha(carried.supersededSha()),
        shortSha(headSha));
    return carried;
  }

  /**
   * The carried findings whose flagged code the current diff still holds, among the lines the head
   * has or the ones the pull request removes, each on the path the diff has it at and with whether
   * its code is as the superseded run reviewed it ({@link Placed#unchanged}). One whose code the
   * diff holds in neither place is left behind. A finding on a line of the base that the
   * superseding push went on to remove is therefore kept, as a finding about removed code.
   */
  static List<Placed> stillInDiff(
      Carried carried, DiffLineResolver lineResolver, Map<String, String> renameTargets) {
    var placed = new ArrayList<Placed>();
    for (int at = 0; at < carried.findings().size(); at++) {
      var finding = onCurrentPath(carried.findings().get(at), renameTargets);
      if (lineResolver.isFindingPresent(finding.file(), finding.suggestionOld())
          || lineResolver
              .locateRemovedQuote(finding.file(), finding.suggestionOld(), finding.line())
              .isPresent()) {
        var reviewed = carried.around().get(at);
        placed.add(
            new Placed(
                finding, !reviewed.isEmpty() && reviewed.equals(around(lineResolver, finding))));
      }
    }
    return placed;
  }

  /**
   * A mark of the code a finding was verified against: every line of the head file that the diff
   * shows in one stretch with the lines its quote sits on, which is the hunk the quote is in, as a
   * digest, so no line of the diff is kept. Empty when the quote is not on lines of the head file
   * (it is gone, or sits only among the lines the pull request removes) or fits several places. The
   * same mark from a later head says no line of that hunk was added, rewritten or removed, wherever
   * in the file the hunk now is. A push that touches the hunk anywhere changes the mark, also far
   * from the quote: what the finding was verified against is then not what is there.
   */
  static String around(DiffLineResolver lineResolver, ReviewResponse.Finding finding) {
    return lineResolver
        .locateQuote(finding.file(), finding.suggestionOld(), finding.line())
        .map(at -> hunkMark(lineResolver, finding.file(), at))
        .orElse("");
  }

  private static String hunkMark(
      DiffLineResolver lineResolver, String file, DiffLineResolver.LineRange quote) {
    int first = quote.startLine();
    while (lineResolver.getLineText(file, first - 1) != null) {
      first--;
    }
    int last = quote.endLine();
    while (lineResolver.getLineText(file, last + 1) != null) {
      last++;
    }
    return SuggestionFormatter.findingKey(
        "",
        last - first,
        IntStream.rangeClosed(first, last)
            .mapToObj(line -> lineResolver.getLineText(file, line))
            .collect(Collectors.joining("\n")));
  }

  /**
   * Whether the review call that got {@code call} got the code {@code finding} flags: every line
   * its quote sits on, in the head file or among the removed lines, is in the part of the file's
   * patch the call's text carries ({@link ReviewDiffFormatter#sentPatch}). A finding with no quote,
   * or one whose quote fits no single place, is only got with the whole patch.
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
    return sent.equals(file.patch());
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
   * calls that answered, got: no call can screen them. The superseded run verified each against an
   * older head, so one stands as verified only while its code is as that run reviewed it ({@link
   * Placed#unchanged}). Any other is posted unable to block and without its suggestion ({@link
   * #unverified}): the lines around it changed, the push removed it, or what it was verified
   * against is not known.
   *
   * <p>The split is made on {@link #received} alone, the same answer {@link #joined} acted on, and
   * never on what the screens left: a finding a call screened and the verifier turned down is not
   * brought back here. A finding that quotes no code cannot be told from one a call raised on the
   * part of the file it got, so it gives way to one of the same defect there.
   */
  static ReviewResponse joinedUnscreened(
      ReviewResponse response, List<Placed> carried, List<Sent> calls, DiffLineResolver resolver) {
    return ahead(
        response,
        carried.stream()
            .filter(
                placed -> calls.stream().noneMatch(c -> received(placed.finding(), c, resolver)))
            .filter(
                placed -> quotesCode(placed.finding()) || !raisedAgain(response, placed.finding()))
            .map(placed -> placed.unchanged() ? placed.finding() : unverified(placed.finding()))
            .toList());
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
        "low",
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
    var count = carried.findings().size();
    return count
        + (count == 1 ? " finding" : " findings")
        + " from the review of superseded head `"
        + shortSha(carried.supersededSha())
        + "`, abandoned when the pull request head moved, "
        + (count == 1 ? "was" : "were")
        + " carried into this review and checked against the current head. What still holds is"
        + " posted with this review's findings";
  }

  private static String shortSha(String sha) {
    return sha != null && sha.length() > 7 ? sha.substring(0, 7) : sha;
  }
}
