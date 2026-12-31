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
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubApiError;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubWriteBudget;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import io.quarkus.logging.Log;
import jakarta.ws.rs.WebApplicationException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Opens a round's findings as review threads on the diff ({@link
 * ReviewPublisher#postInlineComments}): each finding on its line, on the removed lines it quotes,
 * or on its file, either as its own review comment or on the round's pending review (#1434). What
 * could not be threaded comes back with its cause, for the review body to list.
 */
final class InlineFindingThreads {

  /** Prints no basis (#1435). */
  static final Function<Finding, String> NO_BASIS = finding -> "";

  /** Prints no provenance footer (#1586). */
  static final Function<Finding, String> NO_PROVENANCE = finding -> "";

  private static final String ACCEPT = "application/vnd.github+json";

  private final GitHubReviewClient reviewClient;
  private final ReviewThreadService reviewThreadService;
  private final SuggestionFormatter suggestionFormatter;
  private final ThrillhouseConfig config;
  private final BotIdentity botIdentity;

  InlineFindingThreads(
      GitHubReviewClient reviewClient,
      ReviewThreadService reviewThreadService,
      SuggestionFormatter suggestionFormatter,
      ThrillhouseConfig config,
      BotIdentity botIdentity) {
    this.reviewClient = reviewClient;
    this.reviewThreadService = reviewThreadService;
    this.suggestionFormatter = suggestionFormatter;
    this.config = config;
    this.botIdentity = botIdentity;
  }

  /**
   * The id a comment posted on its own stands under when its post answered without one: GitHub
   * accepted it, so it is on the pull request, but no delete can name it (#1767). GitHub's comment
   * ids start at 1.
   */
  static final long UNKNOWN_COMMENT = 0L;

  /**
   * The findings that opened a review thread, the ones GitHub took no thread for at all, the ones
   * skipped because {@code maxReviewComments} was reached (never tried for anchoring), and the ones
   * withheld because confidence is low (routed to the summary instead).
   *
   * <p>{@code posted} counts threads, not line anchors: since #712 a finding whose line-anchored
   * comment cannot land is retried on the file, and a thread on the file is still a thread — the
   * decline path, the status notes and the attribution all reach it. Only a finding that neither
   * route could give a thread lands in {@code unanchored}.
   *
   * <p>{@code throttled} is how many of the {@code unanchored} findings GitHub's rate limit refused
   * — until the retries ran out, or on the only attempt once the review's write-retry budget was
   * spent — as opposed to refusing their line and their file (#919). Those are the ones a re-run
   * can post, so the review body says so.
   *
   * <p>{@code refusals} is the rest of {@code unanchored} by what GitHub said when it refused the
   * finding's last route — {@code path could not be resolved} — with how many findings it refused
   * that way, in the order they were met (#1022).
   *
   * <p>{@code outsidePullRequest} is how many of the {@code unanchored} findings name a file the
   * pull request does not change, so no route was tried for them (#925).
   *
   * <p>{@code separateComments} are the ids of the comments posted on their own over REST, outside
   * a pending review, which GitHub keeps whatever happens to the review post after them (#1767). A
   * comment whose post answered without an id is there as {@link #UNKNOWN_COMMENT}: it is on the
   * pull request, but cannot be taken back. Empty when every thread went onto the round's pending
   * review.
   */
  record InlineCommentResult(
      List<Finding> threaded,
      List<Finding> unanchored,
      List<Finding> capSkipped,
      List<Finding> confidenceSkipped,
      int throttled,
      Map<String, Integer> refusals,
      int outsidePullRequest,
      List<Long> separateComments) {

    /** How many findings opened a thread. */
    int posted() {
      return threaded.size();
    }
  }

  /**
   * Posts each finding as its own pull request review comment on the diff. Individual comments
   * survive 422s that would reject an entire batched review. A finding whose line falls outside the
   * diff, or whose line-anchored comment GitHub rejects, falls back to a thread on the file (#712);
   * only when that fails too is it returned as {@code unanchored} so the caller can still report it
   * in the review body rather than dropping it. Low-confidence medium/low findings are skipped here
   * and surfaced in the PR summary's "Things to double-check" section instead.
   */
  InlineCommentResult post(
      CommentTarget target, ReviewResult result, DiffLineResolver lineResolver) {
    var threaded = new ArrayList<Finding>();
    var unanchored = new ArrayList<Finding>();
    var capSkipped = new ArrayList<Finding>();
    var confidenceSkipped = new ArrayList<Finding>();
    var outside = 0;
    var throttled = 0;
    var budgetSpent = 0;
    var refusals = new LinkedHashMap<String, Integer>();
    var separate = new ArrayList<Long>();
    var maxComments = config.review().maxReviewComments();
    for (var i = 0; i < result.findings().size(); i++) {
      // The 1-based index doubles as the finding's id in the persisted response and the hidden
      // comment marker, keeping thread matching deterministic on follow-up reviews.
      var finding = result.findings().get(i);
      if (!finding.postsInline()) {
        confidenceSkipped.add(finding);
      } else if (threaded.size() >= maxComments) {
        capSkipped.add(finding);
      } else {
        var delivery = postFindingComment(target, finding, i + 1, lineResolver, separate);
        if (delivery.outcome() == Outcome.THREADED) {
          threaded.add(finding);
          continue;
        }
        unanchored.add(finding);
        switch (delivery.outcome()) {
          case REFUSED -> refusals.merge(delivery.refusal(), 1, Integer::sum);
          case OUTSIDE_PULL_REQUEST -> outside++;
          case THROTTLED -> throttled++;
          default -> budgetSpent++;
        }
      }
    }
    logFindingsWithoutThread(
        target,
        threaded.size() + unanchored.size(),
        unanchored.size(),
        outside,
        throttled,
        budgetSpent,
        refusals);
    return new InlineCommentResult(
        List.copyOf(threaded),
        List.copyOf(unanchored),
        List.copyOf(capSkipped),
        List.copyOf(confidenceSkipped),
        throttled + budgetSpent,
        Collections.unmodifiableMap(refusals),
        outside,
        List.copyOf(separate));
  }

  /**
   * The one line per review that says how many findings ended without a thread (#919). The
   * per-route warnings name each refusal as it happens, but twelve reviews interleave them in the
   * log, and the round-9 count — 42 findings with no thread across twelve pull requests — had to be
   * reassembled from them by hand.
   *
   * <p>The line names each cause that occurred and only those (#1022). It used to append the
   * rate-limit clause, retry budget and all, to every count, so a single 422 path refusal on a
   * one-line pull request read "0 refused by GitHub's rate limit, after their retries ran out or
   * unretried once the write-retry budget was spent" — a budget that was never touched, standing in
   * for a refusal stated only on the line before.
   */
  private static void logFindingsWithoutThread(
      CommentTarget target,
      int attempted,
      int withoutThread,
      int outside,
      int throttled,
      int budgetSpent,
      Map<String, Integer> refusals) {
    if (withoutThread == 0) {
      return;
    }
    var causes = new ArrayList<String>();
    if (outside > 0) {
      causes.add(outside + " name a file this pull request does not change");
    }
    refusals.forEach(
        (refusal, count) -> causes.add(count + " refused by GitHub: " + LogSafe.oneLine(refusal)));
    if (throttled > 0) {
      causes.add(throttled + " rate-limited by GitHub after their retries ran out");
    }
    if (budgetSpent > 0) {
      causes.add(
          budgetSpent
              + " rate-limited by GitHub once the review's write-retry budget was spent, so not"
              + " retried further");
    }
    Log.warnf(
        "%d of %d finding(s) on %s/%s #%d ended without a review thread (%s) — the review body"
            + " lists them",
        withoutThread,
        attempted,
        target.owner(),
        target.repo(),
        target.prNumber(),
        String.join("; ", causes));
  }

  /** How one finding's routes ended. */
  private enum Outcome {
    /** A thread opened, on the finding's line or on its file. */
    THREADED,
    /** GitHub refused the line and the file for the payload or the anchor. */
    REFUSED,
    /**
     * The finding names a path the pull request does not change and no changed file matched, so no
     * route was tried (#925).
     */
    OUTSIDE_PULL_REQUEST,
    /** GitHub's rate limit refused it after its retries ran out; a re-run can post it (#919). */
    THROTTLED,
    /**
     * GitHub's rate limit refused it once the review's write-retry budget was spent, so it was not
     * retried further (#734); a re-run can post it.
     */
    BUDGET_SPENT
  }

  /**
   * One finding's delivery: how its routes ended and, for a refusal, what GitHub said about the
   * last one ({@link GitHubApiError#refusal()}), which the review's closing warning and its body
   * name (#1022).
   */
  private record Delivery(Outcome outcome, String refusal) {

    static final Delivery THREADED = new Delivery(Outcome.THREADED, null);

    static final Delivery OUTSIDE_PULL_REQUEST = new Delivery(Outcome.OUTSIDE_PULL_REQUEST, null);

    static Delivery refused(Rejection rejection) {
      return new Delivery(Outcome.REFUSED, rejection.refusal());
    }

    /** A throttle, told apart by whether the review's write-retry budget was spent by then. */
    static Delivery throttled() {
      return new Delivery(
          GitHubWriteBudget.exhausted().isPresent() ? Outcome.BUDGET_SPENT : Outcome.THROTTLED,
          null);
    }
  }

  /** PR coordinates shared by every inline comment of one review. */
  record CommentTarget(
      String auth,
      String owner,
      String repo,
      int prNumber,
      String commitSha,
      Optional<PendingReview> pendingReview,
      Function<Finding, String> basis,
      Function<Finding, String> provenance) {

    CommentTarget {
      basis = Objects.requireNonNullElse(basis, NO_BASIS);
      provenance = Objects.requireNonNullElse(provenance, NO_PROVENANCE);
    }

    CommentTarget(
        String auth,
        String owner,
        String repo,
        int prNumber,
        String commitSha,
        Optional<PendingReview> pendingReview,
        Function<Finding, String> basis) {
      this(auth, owner, repo, prNumber, commitSha, pendingReview, basis, NO_PROVENANCE);
    }

    CommentTarget(
        String auth,
        String owner,
        String repo,
        int prNumber,
        String commitSha,
        Optional<PendingReview> pendingReview) {
      this(auth, owner, repo, prNumber, commitSha, pendingReview, NO_BASIS, NO_PROVENANCE);
    }
  }

  /**
   * The pending review a batched round attaches its threads to (#1434): the REST id that submits or
   * deletes it, and the GraphQL node id {@code addPullRequestReviewThread} takes.
   */
  record PendingReview(long id, String nodeId) {}

  /**
   * Opens one finding's review thread, preferring the diff line it cites and falling back to a
   * thread on the file as a whole when no line-anchored comment lands (#712).
   *
   * <p>The fallback exists because a failure here used to end the finding's life as a review
   * thread: it was reported in the review body as "could not be anchored to the current diff" and
   * lost its code context, its suggestion block <em>and</em> — the expensive part — the thread
   * every follow-up feature reaches it through. {@code FollowUpAnalyzer.recheckDeclines} is handed
   * the inline comment list, so a finding with no thread cannot be declined at all (#709); a status
   * note has nowhere to land; and a maintainer who clears one reads "Previous findings resolved: 1"
   * with no way to tell which.
   *
   * <p>The round-7 dogfood corpus is what forced this: on twelve all-added-file pull requests, 12
   * of 13 findings on the java PR and 11 of 13 on the node PR were published as bare bullets, and
   * every line they cited was inside an added hunk. The line arithmetic was never wrong — {@code
   * c/src/rollup.c:47} opened a thread in the same run in which {@code :45} was reported
   * unanchored, and {@code src/allocator.js:12} posted forty minutes after {@code :31} and {@code
   * :33} had been declared un-anchorable in the same file. What actually happened is that GitHub
   * refused the POST: across the whole corpus, comment creation stopped dead for 72 seconds and
   * again for 16, and every finding whose turn fell inside one of those windows was recorded as a
   * line-number failure. A file-level thread is a second, independent chance at the one thing the
   * finding cannot afford to lose, and it is also the honest answer for a line that genuinely is
   * outside the diff.
   *
   * <p>All of a finding's routes are one delivery ({@link GitHubReviewClient#asOneComment}). The
   * dropped-post notice counts content the pull request never received, and a finding rescued here
   * was received — announcing it as lost told the maintainer to re-run a command whose output was
   * sitting on the pull request already, and said it twice when a suggestion block earned the
   * line-anchored route a second attempt (#729).
   *
   * <p>A throttle ends the routes rather than taking the next one (#919). The suggestion-less
   * comment and the file-level thread answer a refusal of the payload or the anchor — a suggestion
   * block GitHub will not take, a line it cannot resolve — and neither changes anything about a
   * refusal of the moment. Spent on a throttle they were two more requests into the same window, so
   * a throttled finding lost its line, its suggestion and then its thread within milliseconds: in
   * the round-9 corpus, 42 findings across twelve pull requests. A throttle is instead retried on
   * the same payload and anchor by {@code GitHubWriteRetry}, which waits it out before the
   * rejection ever reaches here; one that reaches here has outlasted every retry — or was not
   * retried at all because the review's write-retry budget was spent (#734) — and the next route
   * would only be refused the same way.
   */
  private Delivery postFindingComment(
      CommentTarget target,
      Finding finding,
      int findingId,
      DiffLineResolver lineResolver,
      List<Long> separate) {
    if (!lineResolver.isChangedFile(finding.file())) {
      // #925: no changed file matched the path (FindingPipeline already mapped every one that
      // did), and GitHub opens no thread, on a line or on the file, outside the pull request's own
      // files; two requests it would refuse are not sent, and the review body says why instead.
      Log.infof(
          "Finding at %s:%d names no file this pull request changes — listing it in the review"
              + " body without a thread",
          LogSafe.oneLine(finding.file()), finding.line());
      return Delivery.OUTSIDE_PULL_REQUEST;
    }
    return GitHubReviewClient.asOneComment(
        target.owner(),
        target.repo(),
        target.prNumber(),
        () -> postFindingCommentRoutes(target, finding, findingId, lineResolver, separate));
  }

  /** The routes themselves, in preference order. See {@link #postFindingComment}. */
  private Delivery postFindingCommentRoutes(
      CommentTarget target,
      Finding finding,
      int findingId,
      DiffLineResolver lineResolver,
      List<Long> separate) {
    var removed = removedCodeLocation(lineResolver, finding);
    if (removed.isPresent()) {
      return postOnRemovedLines(target, finding, findingId, removed.get(), separate);
    }
    var line = lineResolver.resolveRightSideLine(finding.file(), finding.line());
    if (line.isEmpty()) {
      Log.debugf(
          "Line for %s:%d is outside the PR diff — filing the finding on the file instead",
          LogSafe.oneLine(finding.file()), finding.line());
      return postFileLevelComment(target, finding, findingId, separate);
    }

    var resolvedLine = line.getAsInt();
    if (resolvedLine != finding.line()) {
      Log.debugf(
          "Adjusted inline comment line for %s from %d to %d",
          LogSafe.oneLine(finding.file()), finding.line(), resolvedLine);
    }

    // A GitHub suggestion overwrites the whole commented range, so multi-line old code needs a
    // multi-line anchor; an unresolvable anchor leaves the range empty and the comment single-line.
    var range =
        finding.hasSuggestion()
            ? lineResolver.resolveSuggestionRange(finding.file(), finding.suggestionOld())
            : Optional.<DiffLineResolver.LineRange>empty();

    var includeSuggestion = suggestionFits(lineResolver, finding, resolvedLine, range.isPresent());

    var rejection =
        tryPostInlineComment(
            target,
            finding,
            findingId,
            new InlineAnchor(DiffLineResolver.Side.RIGHT, resolvedLine, range),
            includeSuggestion,
            separate);
    if (rejection.isEmpty()) {
      return Delivery.THREADED;
    }
    var first = rejection.get();
    if (first.throttled()) {
      return throttledOut(finding, first.diagnostics());
    }
    var reason = first.diagnostics();
    if (includeSuggestion) {
      var withoutSuggestion =
          tryPostInlineComment(
              target,
              finding,
              findingId,
              new InlineAnchor(DiffLineResolver.Side.RIGHT, resolvedLine, Optional.empty()),
              false,
              separate);
      if (withoutSuggestion.isEmpty()) {
        return Delivery.THREADED;
      }
      // Both reasons, when they differ. The two attempts fail for different causes often enough to
      // matter: a suggestion block GitHub will not take is a refusal of the payload, while a
      // content-creation limit is a refusal of the moment — a 403, a 429, or a 422 saying "was
      // submitted too quickly" (#919). The status alone does not tell them apart; only the
      // throttle classification does. Reporting only the second would name the throttle for a
      // finding whose payload was refused first, or the other way round, which is the class of
      // wrong diagnosis #722 exists to stop.
      var second = withoutSuggestion.get();
      reason =
          reason.equals(second.diagnostics())
              ? second.diagnostics()
              : "with suggestion: " + reason + "; without: " + second.diagnostics();
      if (second.throttled()) {
        return throttledOut(finding, reason);
      }
    }
    Log.warnf(
        "GitHub rejected inline comment for %s:%d (%s) — filing it on the file instead",
        LogSafe.oneLine(finding.file()), finding.line(), reason);
    return postFileLevelComment(target, finding, findingId, separate);
  }

  /**
   * Where {@code finding}'s quote sits among the lines the pull request removes, when it quotes no
   * right-side code anywhere in the file and its line selects removed lines ({@link
   * DiffLineResolver#locateRemovedQuote}, #1321); empty otherwise.
   */
  private static Optional<DiffLineResolver.RemovedRange> removedCodeLocation(
      DiffLineResolver lineResolver, Finding finding) {
    String quote = finding.suggestionOld();
    if (quote == null
        || quote.isBlank()
        || lineResolver.locateQuote(finding.file(), quote, finding.line()).isPresent()) {
      return Optional.empty();
    }
    return lineResolver.locateRemovedQuote(finding.file(), quote, finding.line());
  }

  /**
   * Posts a finding about removed code on the removed lines themselves, on the diff's base side
   * ({@code side: LEFT}, #1321), where the lines it quotes are shown. It carries no suggestion
   * block: GitHub applies a suggestion to head-side lines only. A refusal other than a throttle
   * files the finding on the file, as on the right side.
   */
  private Delivery postOnRemovedLines(
      CommentTarget target,
      Finding finding,
      int findingId,
      DiffLineResolver.RemovedRange removed,
      List<Long> separate) {
    var range =
        removed.startLine() == removed.endLine()
            ? Optional.<DiffLineResolver.LineRange>empty()
            : Optional.of(new DiffLineResolver.LineRange(removed.startLine(), removed.endLine()));
    var rejection =
        tryPostInlineComment(
            target,
            finding,
            findingId,
            new InlineAnchor(DiffLineResolver.Side.LEFT, removed.endLine(), range),
            false,
            separate);
    if (rejection.isEmpty()) {
      return Delivery.THREADED;
    }
    if (rejection.get().throttled()) {
      return throttledOut(finding, rejection.get().diagnostics());
    }
    Log.warnf(
        "GitHub rejected the comment on removed lines %d-%d of %s (%s) — filing it on the file"
            + " instead",
        removed.startLine(),
        removed.endLine(),
        LogSafe.oneLine(finding.file()),
        rejection.get().diagnostics());
    return postFileLevelComment(target, finding, findingId, separate);
  }

  /**
   * Whether {@code finding}'s suggestion block can be posted on {@code line}, or on the range
   * resolved for it.
   *
   * <p>A multi-line suggestion posted against a single line corrupts code when applied (only the
   * anchor line is overwritten), so with no resolvable range the suggestion block is dropped. A
   * single-line suggestion replaces the line it is posted on, so it is posted only on the line its
   * {@code suggestion_old} quotes (#924): {@code FindingPipeline} has moved the finding there
   * already, and this keeps any finding that reaches here otherwise from deleting a line nobody
   * flagged.
   */
  private static boolean suggestionFits(
      DiffLineResolver lineResolver, Finding finding, int line, boolean rangeResolved) {
    if (!finding.hasSuggestion()) {
      return false;
    }
    // hasSuggestion() guarantees a non-blank suggestionOld, so the newline check is safe.
    if (finding.suggestionOld().strip().contains("\n")) {
      return rangeResolved;
    }
    return lineResolver
        .locateQuote(finding.file(), finding.suggestionOld(), line)
        .filter(quoted -> quoted.startLine() == line)
        .isPresent();
  }

  /**
   * Ends a finding's routes on a throttle that outlasted its retries, or was not retried because
   * the review's write-retry budget was spent — without the suggestion-less or file-level route,
   * which answer a different failure (#919). See {@link #postFindingComment}.
   */
  private static Delivery throttledOut(Finding finding, String reason) {
    Log.warnf(
        "GitHub throttled the inline comment for %s:%d and it was not retried further (%s) — its"
            + " retries ran out or the review's write-retry budget was spent; not falling back to"
            + " another route, which the same limit would refuse, so the finding keeps no thread",
        LogSafe.oneLine(finding.file()), finding.line(), reason);
    return Delivery.throttled();
  }

  /**
   * One refused route: what GitHub said, for the log, and whether it was GitHub's rate limit rather
   * than a refusal of the payload or the anchor — the one thing that decides whether the next route
   * is worth trying (#919).
   */
  private record Rejection(String diagnostics, boolean throttled, String refusal) {

    static Rejection of(RuntimeException e) {
      if (e instanceof GitHubGraphQLException graphQL) {
        return new Rejection(
            "graphql errors=" + graphQL.refusal(), graphQL.isThrottled(), graphQL.refusal());
      }
      var apiError = apiError(e);
      return new Rejection(
          rejectionReason(e),
          apiError.filter(GitHubApiError::isThrottled).isPresent(),
          apiError
              .map(GitHubApiError::refusal)
              .orElseGet(() -> "no response (" + e.getClass().getSimpleName() + ")"));
    }

    /**
     * What GitHub said, for the log line an operator reads when a finding loses its line thread.
     *
     * <p>Every rejection reason used to be discarded at debug level, which is off in production, so
     * the only record a run left was that a comment "could not be anchored to the current diff" — a
     * claim about line numbers the code was in no position to make. That wording sent two scorers
     * and then #712 hunting an off-by-N that did not exist, and the twenty-nine rejections behind
     * it are now permanently undiagnosable: the status that separates a throttle from a rejected
     * position was never written down (#722).
     *
     * <p>Falls back to the exception's own text for a connection-level failure, which carries no
     * response to read a status off.
     */
    private static String rejectionReason(RuntimeException e) {
      return apiError(e)
          .map(GitHubApiError::diagnostics)
          .orElseGet(() -> LogSafe.oneLine(e.toString()));
    }

    /** What GitHub said, when the failure carries a response to read it off. */
    private static Optional<GitHubApiError> apiError(RuntimeException e) {
      return e instanceof WebApplicationException w ? GitHubApiError.of(w) : Optional.empty();
    }
  }

  /**
   * Lead-in of a finding filed on the file rather than on its line. It names the line the finding
   * cites so the reader can still navigate to it, and says the suggestion was dropped rather than
   * leaving its absence to be read as "there was no fix" — GitHub can only apply a {@code
   * suggestion} block inside a line-anchored thread, so carrying one here would render an Apply
   * button that cannot work.
   */
  private String fileLevelLeadIn(Finding finding) {
    return "_Filed on the file: "
        + BrandChrome.proseName(botIdentity)
        + " could not open a thread on "
        + MarkdownSafe.codeSpan(finding.file() + ":" + finding.line())
        + ", so this finding has no line anchor and no applicable suggestion. Replies on this"
        + " thread still count._";
  }

  /**
   * Posts one finding as a thread on the file as a whole. Carries the same hidden finding marker as
   * a line-anchored comment, which is what {@code FollowUpAnalyzer} binds a thread to a finding
   * with, so the decline path, the status notes and the resolved-finding attribution all keep
   * working on a finding that never reached its line.
   */
  private Delivery postFileLevelComment(
      CommentTarget target, Finding finding, int findingId, List<Long> separate) {
    var body =
        fileLevelLeadIn(finding)
            + "\n\n"
            + suggestionFormatter.formatReviewComment(
                withBasis(finding, target.basis().apply(finding)), false, findingId);
    body = SuggestionFormatter.withProvenance(body, target.provenance().apply(finding));
    try {
      createThread(
          target,
          GitHubReviewClient.CreatePullRequestCommentRequest.onFile(
              target.commitSha(), body, finding.file()),
          separate);
      return Delivery.THREADED;
    } catch (RuntimeException e) {
      var rejection = Rejection.of(e);
      Log.warnf(
          "GitHub rejected the file-level thread for %s (%s) — the finding keeps no thread at all",
          LogSafe.oneLine(finding.file()), rejection.diagnostics());
      return rejection.throttled() ? Delivery.throttled() : Delivery.refused(rejection);
    }
  }

  /**
   * Where an inline comment goes: the diff side, the line (the range's last line) and, for a
   * multi-line comment, the range, whose lines are all on that side.
   */
  private record InlineAnchor(
      DiffLineResolver.Side side, int line, Optional<DiffLineResolver.LineRange> range) {}

  /**
   * {@code finding} with its basis (#1435), when it has one, under the description and above the
   * hidden line a scan finding's description ends with.
   */
  private static Finding withBasis(Finding finding, String basis) {
    if (basis.isBlank()) {
      return finding;
    }
    return new Finding(
        finding.risk(),
        finding.confidence(),
        finding.file(),
        finding.line(),
        finding.title(),
        SecurityScan.withBlockAppended(finding.description(), basis),
        finding.suggestionOld(),
        finding.suggestionNew());
  }

  /** Inline finding comments only; file-level threads skip the agent prompt (#1432). */
  private String formatInlineFindingComment(
      Finding finding, boolean includeSuggestion, int findingId, String basis, String provenance) {
    var body =
        suggestionFormatter.formatReviewComment(
            withBasis(finding, basis), includeSuggestion, findingId);
    if (config.review().agentPromptEnabled()) {
      body = AgentPromptBlock.withAgentPrompt(body, finding, includeSuggestion);
    }
    return SuggestionFormatter.withProvenance(body, provenance);
  }

  /**
   * The inline comment's text. A thread on removed lines also carries the finding's head-side line
   * in its marker, since GitHub numbers that thread on the base side (#1360).
   */
  private String commentBody(
      Finding finding,
      int findingId,
      InlineAnchor anchor,
      boolean includeSuggestion,
      String basis,
      String provenance) {
    var body = formatInlineFindingComment(finding, includeSuggestion, findingId, basis, provenance);
    return anchor.side() == DiffLineResolver.Side.LEFT
        ? SuggestionFormatter.withMarkedLine(body, finding.line())
        : body;
  }

  /**
   * Posts one inline comment. When the anchor's range is present the comment spans {@code
   * start_line}..{@code line}, both on the anchor's side; otherwise it anchors to the single {@code
   * line}. On the right side the retry without a suggestion block always passes an empty range — a
   * multi-line span is only meaningful there with a suggestion to apply across it.
   *
   * <p>Returns empty when the comment landed, and otherwise what GitHub said, so the caller can put
   * the reason in the one line it logs rather than discarding it (#722). A first attempt that fails
   * is ordinary — it is how a rejected suggestion block is discovered — so it stays at debug; only
   * the attempt the caller gives up on is worth a warning.
   */
  private Optional<Rejection> tryPostInlineComment(
      CommentTarget target,
      Finding finding,
      int findingId,
      InlineAnchor anchor,
      boolean includeSuggestion,
      List<Long> separate) {
    int endLine = anchor.range().map(DiffLineResolver.LineRange::endLine).orElse(anchor.line());
    Integer startLine = anchor.range().map(DiffLineResolver.LineRange::startLine).orElse(null);
    String side = anchor.side().name();
    String startSide = startLine != null ? side : null;
    try {
      createThread(
          target,
          new GitHubReviewClient.CreatePullRequestCommentRequest(
              target.commitSha(),
              commentBody(
                  finding,
                  findingId,
                  anchor,
                  includeSuggestion,
                  target.basis().apply(finding),
                  target.provenance().apply(finding)),
              finding.file(),
              endLine,
              side,
              startLine,
              startSide),
          separate);
      return Optional.empty();
    } catch (RuntimeException e) {
      var rejection = Rejection.of(e);
      Log.debugf(
          e,
          "Inline comment rejected for %s:%d (suggestion=%s): %s",
          LogSafe.oneLine(finding.file()),
          endLine,
          includeSuggestion,
          rejection.diagnostics());
      return Optional.of(rejection);
    }
  }

  /**
   * Opens one thread: on the round's pending review through GraphQL {@code
   * addPullRequestReviewThread} when the round batches (#1434), otherwise as its own REST review
   * comment, whose id goes into {@code separate} so the round can take it back (#1767).
   */
  private void createThread(
      CommentTarget target,
      GitHubReviewClient.CreatePullRequestCommentRequest request,
      List<Long> separate) {
    if (target.pendingReview().isPresent()) {
      reviewThreadService.addPendingReviewThread(
          target.auth(),
          target.owner(),
          target.repo(),
          target.prNumber(),
          target.pendingReview().get().nodeId(),
          request);
      return;
    }
    var posted =
        reviewClient.createPullRequestComment(
            target.auth(), ACCEPT, target.owner(), target.repo(), target.prNumber(), request);
    separate.add(posted == null ? UNKNOWN_COMMENT : posted.id());
  }
}
