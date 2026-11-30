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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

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
 * own findings: one on a file a review call saw is screened, verified and posted like any finding
 * that call raised, and one on a file no call saw is posted as the superseded run verified it. No
 * reader has seen them, so they are never listed to the model, or counted, as previous findings
 * (#1411).
 *
 * <p>The hand-off is keyed by pull request, by the installation and repository ids of the signed
 * webhook payload and not by name, so a renamed repository keeps its entries and a repository made
 * later under an old name gets none of them. It holds one entry per pull request, so it can neither
 * leak across pull requests nor accumulate across pushes: a later abandon replaces the entry. The
 * entry goes to the next review of the pull request, whichever head that review is of: the run
 * queued for the superseding head may never start (a newer request replaced it while it waited, a
 * limit held it back, a filter skipped it), and {@link #stillInDiff} keeps only the findings whose
 * code the reviewed diff still holds anyway. A run that takes the entry does not use it up. It
 * stays until a review of the pull request has been posted ({@link #posted}), so a run that fails
 * or stands down after taking it leaves it for the next one; a run that stands down for a moved
 * head replaces it with what that run verified, the carried findings it kept included. The entry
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

  /**
   * What one superseded run hands to the next review of its pull request: the head it reviewed, the
   * head that displaced it, and the findings it had verified by the time it stood down.
   *
   * @param ofAnotherHead whether the review that took this is of another head than the one that
   *     displaced the run. The findings were verified against the superseded head, and only the
   *     review of the head that displaced it follows that run directly. A review of any other head
   *     uses a carried finding where one of its own calls screens it, and nowhere else: see {@link
   *     #standUnjudged}
   */
  public record Carried(
      String supersededSha,
      String supersedingSha,
      List<ReviewResponse.Finding> findings,
      boolean ofAnotherHead) {

    /** No superseded run to carry from — the shape every ordinary review sees. */
    public static final Carried NONE = new Carried("", "", List.of());

    public Carried {
      findings = List.copyOf(findings);
    }

    /** What a run leaves, before any review has taken it. */
    public Carried(
        String supersededSha, String supersedingSha, List<ReviewResponse.Finding> findings) {
      this(supersededSha, supersedingSha, findings, false);
    }

    public boolean isEmpty() {
      return findings.isEmpty();
    }

    /**
     * Whether the findings may be posted as the superseded run verified them where no call of this
     * review screens them (a file no call saw, a review that makes no call): only in the review of
     * the head that displaced that run. In a review of another head they are left out there, and
     * the review reads the diff itself.
     */
    public boolean standUnjudged() {
      return !ofAnotherHead;
    }

    private Carried forAnotherHead() {
      return new Carried(supersededSha, supersedingSha, findings, true);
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
   * {@code supersededSha} while it reviewed, in place of whatever waited for the pull request: the
   * run took that, and its findings hold what it kept of it. A run that verified nothing leaves
   * nothing behind. The count carried is logged at WARN: a replacement that then posts a quiet
   * review must be readable as "carried N and cleared them", never mistaken for a clean pass over a
   * clean head.
   */
  public void stash(
      RepoScope scope,
      String owner,
      String repo,
      int prNumber,
      String supersededSha,
      String supersedingSha,
      List<ReviewResponse.Finding> findings) {
    var key = PrKey.of(scope, prNumber);
    if (findings.isEmpty()) {
      // The run took whatever waited for the pull request and kept none of it.
      synchronized (lock) {
        entries.remove(key);
      }
      return;
    }
    var kept = findings.size() > MAX_FINDINGS ? findings.subList(0, MAX_FINDINGS) : findings;
    synchronized (lock) {
      // Re-inserted so the entry counts as the newest for eviction purposes.
      entries.remove(key);
      entries.put(key, new Carried(supersededSha, supersedingSha, kept));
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
   * What the superseded run of this pull request left, for the review of {@code headSha}, which
   * need not be the head that superseded it: the run for that head may never have started. The
   * entry stays until {@link #posted}, so a run that ends without posting leaves it to the next.
   * What is returned says whether {@code headSha} is the head that superseded the run ({@link
   * Carried#ofAnotherHead}).
   */
  public Carried take(RepoScope scope, String owner, String repo, int prNumber, String headSha) {
    Carried kept;
    synchronized (lock) {
      kept = entries.get(PrKey.of(scope, prNumber));
    }
    if (kept == null) {
      return Carried.NONE;
    }
    var carried = kept.supersedingSha().equalsIgnoreCase(headSha) ? kept : kept.forAnotherHead();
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
   * Records that a review of the pull request was posted: the findings the run took are on the pull
   * request, or were screened out by a run that got that far, and nothing is carried further.
   */
  public void posted(RepoScope scope, int prNumber) {
    synchronized (lock) {
      entries.remove(PrKey.of(scope, prNumber));
    }
  }

  /** A closed or merged pull request gets no further review. In memory only. */
  void onClosure(@Observes PullRequestClosure closure) {
    if (closure.closed()) {
      posted(closure.scope(), closure.prNumber());
    }
  }

  /**
   * The carried findings whose flagged code the current diff still holds, among the lines the head
   * has or the ones the pull request removes, each on the path the diff has it at. One whose code
   * the diff holds in neither place is left behind. A finding on a line of the base that the
   * superseding push went on to remove is therefore kept, as a finding about removed code.
   */
  static List<ReviewResponse.Finding> stillInDiff(
      Carried carried, DiffLineResolver lineResolver, Map<String, String> renameTargets) {
    return carried.findings().stream()
        .map(finding -> onCurrentPath(finding, renameTargets))
        .filter(
            finding ->
                lineResolver.isFindingPresent(finding.file(), finding.suggestionOld())
                    || lineResolver
                        .locateRemovedQuote(finding.file(), finding.suggestionOld(), finding.line())
                        .isPresent())
        .toList();
  }

  /**
   * {@code response} with the {@code carried} findings on one of {@code files} ahead of its own, so
   * the call that saw the file screens them like the findings it raised. A carried finding the
   * response raises again itself is left out: the fresh one was written against the current head.
   */
  static ReviewResponse joined(
      ReviewResponse response,
      List<ReviewResponse.Finding> carried,
      List<GitHubPullRequestClient.FileDiff> files) {
    if (carried.isEmpty()) {
      return response;
    }
    var names = namesOf(files);
    return ahead(
        response,
        carried.stream()
            .filter(f -> names.contains(f.file()) && !raisedAgain(response, f))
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
   * {@code response} with the {@code carried} findings on none of {@code screened}, the files a
   * review call saw: no call can screen them, so they stand as the superseded run verified them.
   */
  static ReviewResponse joinedUnscreened(
      ReviewResponse response,
      List<ReviewResponse.Finding> carried,
      List<GitHubPullRequestClient.FileDiff> screened) {
    if (carried.isEmpty()) {
      return response;
    }
    var names = namesOf(screened);
    return ahead(response, carried.stream().filter(f -> !names.contains(f.file())).toList());
  }

  private static Set<String> namesOf(List<GitHubPullRequestClient.FileDiff> files) {
    return files.stream()
        .map(GitHubPullRequestClient.FileDiff::filename)
        .collect(Collectors.toSet());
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
