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
import dev.thiagogonzaga.thrillhousebot.github.CommentBodyLimit;
import dev.thiagogonzaga.thrillhousebot.github.GitHubApiError;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubUrls;
import dev.thiagogonzaga.thrillhousebot.github.GitHubWriteBudget;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncationReport;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/**
 * Posts a review's outcome to GitHub — inline finding comments, the review verdict (or no-issues
 * body), dismissal of the bot's stale pending review, withdrawal of the bot's earlier approvals
 * when a round does not approve, and resolution of addressed finding threads. The write side of the
 * pipeline.
 */
@ApplicationScoped
public class ReviewPublisher {

  /** Prints no basis (#1435). */
  private static final Function<Finding, String> NO_BASIS = finding -> "";

  /** Prints no provenance footer (#1586). */
  private static final Function<Finding, String> NO_PROVENANCE = finding -> "";

  private static final String FOUND_PREFIX = "ThrillhouseBot found ";
  private static final String REVIEW_CHANGES_REQUESTED = "CHANGES_REQUESTED";
  private static final String ACCEPT = "application/vnd.github+json";
  private static final String EVENT_REQUEST_CHANGES = "REQUEST_CHANGES";
  private static final String EVENT_APPROVE = "APPROVE";
  private static final String EVENT_COMMENT = "COMMENT";
  private static final String REVIEW_PENDING = "PENDING";
  private static final String REVIEW_APPROVED = "APPROVED";
  private static final String REVIEW_DISMISSED = "DISMISSED";

  /**
   * Room the still-open list leaves under {@link CommentBodyLimit#MAX_LENGTH} for what the write
   * path puts ahead of a review body, such as {@link #REVIEW_REFUSED_NOTE}.
   */
  private static final int BODY_RESERVE = 2_000;

  private final GitHubReviewClient reviewClient;
  private final GitHubCommentClient commentClient;
  private final ReviewThreadService reviewThreadService;
  private final SuggestionFormatter suggestionFormatter;
  private final FollowUpAnalyzer followUpAnalyzer;
  private final PrLabeler labeler;
  private final ThrillhouseConfig config;
  private final BotIdentity botIdentity;
  private final PendingReviewGuard pendingReviewGuard;
  private final ApprovalWithdrawals approvalWithdrawals;

  /**
   * The summary comment the running round wrote, or found already holding its summary, by pull
   * request: the one comment {@link #correctManifest} may edit. {@link #publishSummary} drops the
   * entry before it writes and {@link #postReview} drops it once the review has posted, so a round
   * whose summary was not written holds none. A round that ends between the two, whatever ended it,
   * drops the entry through {@link #roundEnded}, so none outlives its round. A pull request's
   * reviews run one at a time, so an entry is always the running round's.
   */
  private final Map<String, Long> summaryOfRound =
      Collections.synchronizedMap(new LinkedHashMap<>());

  @Inject
  public ReviewPublisher(
      @RestClient GitHubReviewClient reviewClient,
      @RestClient GitHubCommentClient commentClient,
      ReviewThreadService reviewThreadService,
      SuggestionFormatter suggestionFormatter,
      FollowUpAnalyzer followUpAnalyzer,
      PrLabeler labeler,
      ThrillhouseConfig config,
      BotIdentity botIdentity,
      PendingReviewGuard pendingReviewGuard) {
    this.reviewClient = reviewClient;
    this.commentClient = commentClient;
    this.reviewThreadService = reviewThreadService;
    this.suggestionFormatter = suggestionFormatter;
    this.followUpAnalyzer = followUpAnalyzer;
    this.labeler = labeler;
    this.config = config;
    this.botIdentity = botIdentity;
    this.pendingReviewGuard = pendingReviewGuard;
    this.approvalWithdrawals = new ApprovalWithdrawals(reviewClient, config, botIdentity);
  }

  /**
   * Keeps one summary comment per pull request, carrying the current round's summary (#868). The
   * first user-visible review posts it, and so does the {@code /summary} command ({@code
   * forceSummary}), which runs only after it found no summary on the pull request: both already
   * know there is nothing to edit, so they post without listing the conversation, unless Agent next
   * steps is on and reads the prior head from it (#1442). Every later round finds the bot's summary
   * comment by its marker and edits it in place, posting a new one only when none is left (a
   * maintainer deleted it) — see {@link #upsertSummaryComment}.
   *
   * <p>The edit replaces the whole body, so nothing from an earlier round survives it: the
   * disclosures (coverage and scope note, degradation and truncation banners, confidence hold,
   * walkthrough) are the ones this round's render produced, and a banner the current round no
   * longer earns is gone rather than left stale. That is why the render itself carries the earlier
   * rounds' findings still open, not only the round's own (#917): a render of the round alone would
   * erase every open finding from the counts and lists. The comment keeps no history of its own:
   * the round-to-round story lives in the per-round surfaces, which stay append-only — each round's
   * review, including its inline findings and opt-in delta section — and GitHub keeps the edit
   * history of the comment itself. Keeping none also keeps the comment inside the same size budget
   * the summary was always bounded by.
   *
   * @return {@code true} when this round's summary comment stands in for the round's outcome: it
   *     was created (first review, {@code /summary}), or it was regenerated because a prior finding
   *     was superseded ({@link ReviewResult#hasSupersededPrevious}) — its targeted code left the
   *     diff, which is the round the summary used to be re-rendered for. {@code false} when this
   *     review has no summary to post, and for the in-place edit of an ordinary follow-up round: an
   *     edit notifies nobody, so the review stays that round's visible outcome. {@code postReview}
   *     suppresses a redundant no-issues review (summary-only re-run, or a first review held back
   *     solely by pending/failed CI) only when this returned {@code true} — a failed or skipped
   *     summary must leave the review as the run's visible outcome.
   */
  boolean publishSummary(
      String auth,
      String owner,
      String repo,
      int prNumber,
      ReviewResult result,
      boolean forceSummary) {
    return publishSummary(auth, owner, repo, prNumber, result, forceSummary, null);
  }

  /**
   * {@link #publishSummary(String, String, String, int, ReviewResult, boolean)}, with the PR text
   * the round judged its description gaps against fingerprinted in a hidden line under the marker
   * ({@link DescriptionGapCarryover#prTextMarker}), so the next round on the same head can tell an
   * edited description from a re-read (#1064). A {@code null} {@code prText} adds no line.
   */
  boolean publishSummary(
      String auth,
      String owner,
      String repo,
      int prNumber,
      ReviewResult result,
      boolean forceSummary,
      String prText) {
    return publishSummary(
            new SummaryRequest(
                auth, owner, repo, prNumber, result, forceSummary, prText, null, null))
        .standsIn();
  }

  /**
   * {@link #publishSummary(SummaryRequest)} for a review request and its diff. {@code lineResolver}
   * is the round's diff, from which the manifest decides which findings {@link #postReview} will
   * open a thread for (#1433); {@code null} falls back to {@link Finding#postsInline}.
   */
  SummaryOutcome publishSummary(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      ReviewResult result,
      DiffLineResolver lineResolver) {
    return publishSummary(auth, req, result, lineResolver, List.of(), List.of());
  }

  /**
   * {@link #publishSummary(String, ReviewOrchestrator.ReviewRequest, ReviewResult,
   * DiffLineResolver)}, with the previous round's findings the closed list names (#1449) and the
   * pull request's inline comments as the round loaded them, where the thread of a finding carried
   * from an earlier round is looked for ({@link ManifestThreads#onThePullRequest}).
   */
  SummaryOutcome publishSummary(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      ReviewResult result,
      DiffLineResolver lineResolver,
      List<ReviewResponse.Finding> previousFindings,
      List<GitHubReviewClient.PullRequestComment> inlineComments) {
    return publishSummary(
        new SummaryRequest(
            auth,
            req.owner(),
            req.repo(),
            req.prNumber(),
            result,
            req.forceSummary(),
            PromptSections.prContext(req.prTitle(), req.prDescription()),
            lineResolver,
            req.commitSha(),
            previousFindings,
            inlineComments));
  }

  /**
   * One summary to publish. {@code commitSha} is the reviewed head, named in the findings manifest
   * and in the opt-in Agent next steps subsection (#1442). {@code inlineComments} are the pull
   * request's inline comments as the round loaded them: a finding carried from an earlier round has
   * a thread when the bot's comment for it is among them.
   */
  record SummaryRequest(
      String auth,
      String owner,
      String repo,
      int prNumber,
      ReviewResult result,
      boolean forceSummary,
      String prText,
      DiffLineResolver lineResolver,
      String commitSha,
      List<ReviewResponse.Finding> previousFindings,
      List<GitHubReviewClient.PullRequestComment> inlineComments) {

    SummaryRequest {
      inlineComments = List.copyOf(inlineComments);
    }

    SummaryRequest(
        String auth,
        String owner,
        String repo,
        int prNumber,
        ReviewResult result,
        boolean forceSummary,
        String prText,
        DiffLineResolver lineResolver,
        String commitSha) {
      this(
          auth,
          owner,
          repo,
          prNumber,
          result,
          forceSummary,
          prText,
          lineResolver,
          commitSha,
          List.of(),
          List.of());
    }
  }

  /**
   * What a round's summary write left on the pull request.
   *
   * @param standsIn whether the summary comment stands in for the round's outcome, the value the
   *     {@code boolean} overloads of {@code publishSummary} return
   * @param listsDoubleCheck whether the comment now carries this round's render with every finding
   *     of the round that is routed to "Things to double-check" listed there. An edit in place sets
   *     it too, although it does not stand in for the outcome. It is unset when an earlier finding
   *     raised again at a lower severity is listed at its earlier one instead
   */
  record SummaryOutcome(boolean standsIn, boolean listsDoubleCheck) {

    /** No summary comment was written for the round. */
    static final SummaryOutcome NONE = new SummaryOutcome(false, false);
  }

  /**
   * Forgets the summary comment kept for the pull request's round ({@link #summaryOfRound}). The
   * orchestrator calls it however the part of a round between the summary and the review ends, an
   * {@code Error} included: without it a round that wrote its summary and never reached {@link
   * #postReview} left its entry behind for good.
   */
  void roundEnded(String owner, String repo, int prNumber) {
    summaryOfRound.remove(summaryKey(owner, repo, prNumber));
  }

  /** See {@link #publishSummary(String, String, String, int, ReviewResult, boolean, String)}. */
  SummaryOutcome publishSummary(SummaryRequest summary) {
    var auth = summary.auth();
    var owner = summary.owner();
    var repo = summary.repo();
    var prNumber = summary.prNumber();
    var result = summary.result();
    var prText = summary.prText();
    var commitSha = summary.commitSha();
    summaryOfRound.remove(summaryKey(owner, repo, prNumber));
    if (result.summaryMarkdown().isBlank()) {
      return SummaryOutcome.NONE;
    }
    var scrubbed = PromptLabelScrubber.scrub(result);
    var state = PrSummaryGenerator.currentState(scrubbed, blockingStrictness());
    var announced =
        announcedThreads(scrubbed, summary.lineResolver(), carriedThread(summary.inlineComments()));
    var manifestLine = FindingsManifest.render(state, announced, commitSha);
    var agentEnabled = agentNextStepsEnabled();
    var prTextLine = prText == null ? "" : DescriptionGapCarryover.prTextMarker(prText) + "\n";
    var headLine = agentEnabled ? AgentNextSteps.headMarker(commitSha) : "";
    var headPrefix = headLine.isBlank() ? "" : headLine + "\n";
    var postingNew = result.isFirstReview() || summary.forceSummary();
    var existing =
        agentEnabled || !postingNew
            ? latestBotSummaryComment(auth, owner, repo, prNumber)
            : Optional.<GitHubCommentClient.IssueComment>empty();
    var priorHead = agentEnabled ? priorHeadSha(existing) : null;
    var prose =
        withClosedList(
            summaryProse(result, state, manifestLine, commitSha, priorHead, agentEnabled), summary);
    var request =
        new GitHubCommentClient.CreateCommentRequest(
            PrSummaryGenerator.SUMMARY_MARKER
                + "\n"
                + prTextLine
                + headPrefix
                + manifestLine
                + "\n"
                + instructingOnUnthreaded(prose, state, announced));
    var listsDoubleCheck =
        state.result().doubleCheckFindings().containsAll(scrubbed.doubleCheckFindings());
    if (postingNew) {
      createSummaryComment(auth, owner, repo, prNumber, request);
      return new SummaryOutcome(true, listsDoubleCheck);
    }
    upsertSummaryComment(auth, owner, repo, prNumber, request, existing);
    return new SummaryOutcome(result.hasSupersededPrevious(), listsDoubleCheck);
  }

  private String summaryProse(
      ReviewResult result,
      PrSummaryGenerator.CurrentState state,
      String manifestLine,
      String commitSha,
      String priorHead,
      boolean agentEnabled) {
    var prose = PromptLabelScrubber.scrubMarkdown(result.summaryMarkdown(), result.findings());
    if (!agentEnabled) {
      return prose;
    }
    // The block gives the resolved and declined comments, so the double-check list's sentence on
    // them would say it a second time in one comment.
    prose = prose.replace("\n" + OpenFindingNames.clearingInstruction(botIdentity) + "\n", "");
    var section =
        AgentNextSteps.render(result, commitSha, priorHead, state, manifestLine, botIdentity);
    var scrubbedSection = PromptLabelScrubber.scrubMarkdown(section, result.findings());
    return AgentNextSteps.embedAfterHeading(prose, scrubbedSection);
  }

  /**
   * {@code summary} saying how to clear a finding with no thread when it lists one, by {@code
   * thread}, and does not say it yet: a key finding the round opens no thread for (past the comment
   * cap, off the diff, refused by GitHub) in a summary with no double-check list. The Agent next
   * steps block, when there, has said it. The sentence goes above the footer.
   */
  private String instructingOnUnthreaded(
      String summary, PrSummaryGenerator.CurrentState state, Predicate<Finding> thread) {
    var instruction = OpenFindingNames.clearingInstruction(botIdentity);
    if (state.result().findings().stream().allMatch(thread)
        || summary.contains(instruction)
        || summary.contains(AgentNextSteps.SECTION_HEADING)) {
      return summary;
    }
    // Found by its marker: the footer's own text follows the branding settings.
    var footer = footerLineAt(summary);
    var at = footer < 0 ? summary.length() : footer;
    var above = summary.substring(0, at).stripTrailing() + "\n\n" + instruction;
    return footer < 0 ? above + "\n" : above + "\n\n" + summary.substring(at);
  }

  /**
   * Where the last line of {@code summary} that is the footer's {@linkplain ReadBackMarkers#FOOTER
   * marker} starts, outside fenced blocks only ({@link PostedFences}): a block can hold the
   * marker's line as text. -1 when there is none, and then the sentence ends the summary.
   */
  private static int footerLineAt(String summary) {
    var lines = Arrays.asList(summary.split("\n", -1));
    var code = PostedFences.inCode(lines);
    var footer = -1;
    var at = 0;
    for (int i = 0; i < lines.size(); i++) {
      if (!code.get(i) && lines.get(i).strip().equals(ReadBackMarkers.FOOTER)) {
        footer = at;
      }
      at += lines.get(i).length() + 1;
    }
    return footer;
  }

  /**
   * {@code prose} with the closed list in its place, or with the place taken out (#1449). The place
   * is the one the summary marked ({@link #closedListPlace}); the same line in a block of quoted
   * code stays as it was posted.
   */
  private String withClosedList(String prose, SummaryRequest summary) {
    int place = closedListPlace(prose);
    if (place < 0) {
      return prose;
    }
    var list =
        closedListEnabled()
            ? PromptLabelScrubber.scrubMarkdown(
                ClosedThisRound.render(
                    summary.result(), summary.previousFindings(), summary.commitSha(), botIdentity),
                summary.result().findings())
            : "";
    return prose.substring(0, place)
        + list
        + prose.substring(place + ClosedThisRound.ANCHOR.length());
  }

  /**
   * Where {@link ClosedThisRound#ANCHOR} stands in {@code prose} as the summary wrote it: the first
   * time it opens a line outside a fenced block ({@link PostedFences}), or -1 when it never does.
   */
  private static int closedListPlace(String prose) {
    if (!prose.contains(ClosedThisRound.ANCHOR)) {
      return -1;
    }
    // Split at line feeds alone, so that a line's number and its offset stay in step.
    var lines = List.of(prose.split("\n", -1));
    var code = PostedFences.inCode(lines);
    int at = 0;
    for (int i = 0; i < lines.size(); i++) {
      if (!code.get(i) && prose.startsWith(ClosedThisRound.ANCHOR, at)) {
        return at;
      }
      at += lines.get(i).length() + 1;
    }
    return -1;
  }

  /** Partial config mocks in unit tests leave the setting unset, which reads as off. */
  private boolean closedListEnabled() {
    var review = config.review();
    return review != null
        && review.summaryClosedList() != null
        && review.summaryClosedList().enabled();
  }

  /**
   * Whether the opt-in Agent next steps subsection is on ({@link
   * ThrillhouseConfig.AgentNextStepsConfig#enabled()}). Partial config mocks in unit tests may
   * leave {@code review()} or {@code agentNextSteps()} unset; that reads as off, matching the
   * default.
   */
  private boolean agentNextStepsEnabled() {
    var review = config.review();
    if (review == null) {
      return false;
    }
    var agentNextSteps = review.agentNextSteps();
    return agentNextSteps != null && agentNextSteps.enabled();
  }

  private static String priorHeadSha(Optional<GitHubCommentClient.IssueComment> existingSummary) {
    return existingSummary.map(c -> AgentNextSteps.parsePriorHead(c.body())).orElse(null);
  }

  /**
   * The bot's newest summary comment on the pull request, if any. Uses {@link
   * GitHubCommentClient#listComments}, which walks comment pages (not a single 30-item page).
   */
  private Optional<GitHubCommentClient.IssueComment> latestBotSummaryComment(
      String auth, String owner, String repo, int prNumber) {
    return commentClient.listComments(auth, ACCEPT, owner, repo, prNumber).stream()
        .filter(c -> c.user() != null && botIdentity.matches(c.user().login()))
        .filter(c -> ReviewContextLoader.isBotSummaryComment(c.body()))
        .reduce((first, second) -> second);
  }

  /** {@link ManifestThreads#announced} under this deployment's inline comment cap. */
  private Predicate<Finding> announcedThreads(
      ReviewResult round, DiffLineResolver lineResolver, Predicate<Finding> carriedThread) {
    return ManifestThreads.announced(
        round, lineResolver, () -> config.review().maxReviewComments(), carriedThread);
  }

  /** {@link ManifestThreads#onThePullRequest} for the bot this deployment answers as. */
  private Predicate<Finding> carriedThread(
      List<GitHubReviewClient.PullRequestComment> inlineComments) {
    return ManifestThreads.onThePullRequest(inlineComments, botIdentity);
  }

  /**
   * Rewrites the summary's manifest line when the threads the review opened are not the ones the
   * summary announced (#1433): GitHub refused a thread, a refusal freed a cap slot, or a batched
   * review was never submitted. A round that posted as announced reads and writes nothing. The edit
   * goes only to the comment this round's {@link #publishSummary} wrote, by its id, and replaces
   * only the line it wrote there. A round whose summary was not written edits nothing, even when an
   * earlier run's summary carries the same line, and so does one whose comment is no longer the
   * newest summary or no longer carries the line. A failed read or edit is logged and costs the
   * review nothing.
   */
  private void correctManifest(
      PostReviewRequest post, ReviewResult result, ManifestThreads.PostedThreads posted) {
    var state = PrSummaryGenerator.currentState(result, blockingStrictness());
    var carriedThread = carriedThread(post.inlineComments());
    var announced =
        FindingsManifest.render(
            state, announcedThreads(result, post.lineResolver(), carriedThread), post.commitSha());
    var landed = ManifestThreads.posted(result, posted, carriedThread);
    var opened = FindingsManifest.render(state, landed, post.commitSha());
    if (announced.equals(opened)) {
      return;
    }
    var written = summaryOfRound.get(summaryKey(post.owner(), post.repo(), post.prNumber()));
    if (written == null) {
      return;
    }
    try {
      latestBotSummaryComment(post.auth(), post.owner(), post.repo(), post.prNumber())
          .filter(comment -> comment.id() == written)
          .filter(comment -> comment.rawBody().contains(announced))
          .ifPresent(
              comment ->
                  commentClient.updateComment(
                      post.auth(),
                      ACCEPT,
                      post.owner(),
                      post.repo(),
                      comment.id(),
                      new GitHubCommentClient.CreateCommentRequest(
                          instructingOnUnthreaded(
                              comment.rawBody().replace(announced, opened), state, landed))));
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Could not correct the findings manifest of the summary on %s/%s #%d (continuing)",
          post.owner(),
          post.repo(),
          post.prNumber());
    }
  }

  /**
   * Renders the opt-in follow-up counts for the review outcome, without a separate GitHub write.
   * First reviews, a successfully posted /summary command and rounds with no movement add none.
   */
  String followUpDeltaSection(
      ReviewResult result,
      boolean summaryCommandPosted,
      List<ReviewResponse.Finding> previousFindings,
      DiffLineResolver lineResolver) {
    if (!config.review().followUpSummary().enabled()
        || result.isFirstReview()
        || summaryCommandPosted) {
      return "";
    }
    // The delta asks only about the round's own findings, never about a carried one.
    return FollowUpDeltaSummary.render(
            result,
            previousFindings,
            announcedThreads(result, lineResolver, Finding::postsInline),
            BrandChrome.from(config))
        .map(body -> PromptLabelScrubber.scrubMarkdown(body, result.findings()))
        .orElse("");
  }

  /**
   * Edits the bot's summary comment in place with this round's summary, found by scanning the pull
   * request's comments for the marker rather than by an id held in memory, so a restart loses
   * nothing. When several carry the marker (a summary re-posted by an older version, or by the
   * fallback below), the newest is the one edited. An unchanged body is not rewritten, so a round
   * that renders the same summary spends no write. A new comment is posted when no summary is found
   * (a maintainer deleted it), or when the edit fails: a failed edit must not cost the pull request
   * its current summary, so the round posts it fresh and logs why. The edit goes through the same
   * paced, retried, budgeted write path as every other comment, so a failure reaching here is one
   * that path already gave up on.
   *
   * <p>Two rounds never edit the comment at once: the dispatcher runs a pull request's reviews one
   * at a time, and a run whose head moved while it ran stands down before its first write (#806),
   * so it cannot overwrite the summary of the run that replaces it. The caller supplies the comment
   * it already found for the prior-head fingerprint, so a publish reads the conversation once.
   */
  private void upsertSummaryComment(
      String auth,
      String owner,
      String repo,
      int prNumber,
      GitHubCommentClient.CreateCommentRequest request,
      Optional<GitHubCommentClient.IssueComment> existing) {
    if (existing.isEmpty()) {
      Log.infof("No summary comment found on %s/%s #%d — posting a new one", owner, repo, prNumber);
      createSummaryComment(auth, owner, repo, prNumber, request);
      return;
    }
    var comment = existing.get();
    summaryOfRound.put(summaryKey(owner, repo, prNumber), comment.id());
    if (request.body().equals(comment.rawBody())) {
      Log.debugf(
          "Summary comment %d on %s/%s #%d is already current — not editing it",
          comment.id(), owner, repo, prNumber);
      return;
    }
    try {
      commentClient.updateComment(auth, ACCEPT, owner, repo, comment.id(), request);
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Failed to edit summary comment %d on %s/%s #%d — posting the current summary as a new"
              + " comment instead",
          comment.id(),
          owner,
          repo,
          prNumber);
      summaryOfRound.remove(summaryKey(owner, repo, prNumber));
      createSummaryComment(auth, owner, repo, prNumber, request);
    }
  }

  /**
   * Posts the round's summary as a new comment and keeps its id for {@link #correctManifest}. A
   * post that reports no comment keeps none, and the manifest of that round is then not corrected.
   */
  private void createSummaryComment(
      String auth,
      String owner,
      String repo,
      int prNumber,
      GitHubCommentClient.CreateCommentRequest request) {
    var created = commentClient.createComment(auth, ACCEPT, owner, repo, prNumber, request);
    if (created != null) {
      summaryOfRound.put(summaryKey(owner, repo, prNumber), created.id());
    }
  }

  private static String summaryKey(String owner, String repo, int prNumber) {
    return owner + "/" + repo + " #" + prNumber;
  }

  /**
   * Rewrites the CI hold the summary comment still shows after a CI completion released or kept it
   * (#1462). A summary with nothing marked, or none at all, is left as it is.
   */
  void refreshCiState(
      String auth,
      String owner,
      String repo,
      int prNumber,
      ReviewResult ci,
      ReviewConfidence apartFromCi) {
    latestBotSummaryComment(auth, owner, repo, prNumber)
        .ifPresent(
            comment -> {
              // The text GitHub holds: what is written back is the comment but for its CI state.
              var body = CiSummarySections.refresh(comment.rawBody(), ci, apartFromCi);
              if (!body.equals(comment.rawBody())) {
                commentClient.updateComment(
                    auth,
                    ACCEPT,
                    owner,
                    repo,
                    comment.id(),
                    new GitHubCommentClient.CreateCommentRequest(body));
              }
            });
  }

  /**
   * Applies or suggests the model's labels (best-effort; never blocks the review). The suggested
   * labels come from the model summary and are reconciled against the repo's existing labels.
   */
  void applyLabels(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      ReviewResult result,
      ReviewResponse aiResponse,
      ReviewContextLoader.ReviewContext ctx) {
    labeler.applyOrSuggest(
        new PrLabeler.LabelRequest(
            auth,
            req.owner(),
            req.repo(),
            req.prNumber(),
            result.isFirstReview(),
            aiResponse.summary() != null ? aiResponse.summary().suggestedLabels() : List.of(),
            ctx.repoLabels()));
  }

  /**
   * Posts the "review could not be completed" notice when a review fails before its result was
   * surfaced. Best-effort: a failure to post it is logged, not propagated.
   */
  void postFailureNotice(String auth, String owner, String repo, int prNumber) {
    postFailureNoticeComment(
        auth,
        owner,
        repo,
        prNumber,
        OutdatedOutputHider.REVIEW_FAILED_OPENING
            + "\n\n"
            + """
            The review service encountered an error. \
            Please reply with `/review` or `@Thrillhousebot review` to retry.""");
  }

  /**
   * The failure notice for a review that failed because the model's response was cut on a length
   * limit (#500 scope B). The generic notice's bare {@code /review} advice is exactly the
   * knowably-futile retry #495 exists to prevent, so this variant states what happened instead: the
   * cap the request licensed and the setting that supplied it — the active model's {@code
   * max-output-tokens}, or {@code REVIEW_CONCISE_MAX_OUTPUT_TOKENS} on the concise lane — against
   * the completion and prompt tokens the provider billed. It advises raising the setting only when
   * the billed completion reached it; a stop short of the cap is a provider-side bound a higher
   * setting will not move, and the notice says so rather than sending the operator to it (#895).
   */
  void postTruncationFailureNotice(
      String auth, String owner, String repo, int prNumber, TruncationReport report) {
    postFailureNoticeComment(
        auth,
        owner,
        repo,
        prNumber,
        OutdatedOutputHider.REVIEW_FAILED_OPENING
            + "\n\n"
            + """
            The model's response was cut on a length limit (`finish_reason=length`), so the \
            review output was incomplete."""
            + " "
            + report.describe(TruncationReport.MARKDOWN)
            + (report.advisesASettingChange()
                ? " Retrying without that change would be cut the same way; make it, then run"
                    + " `/review` again."
                : ""));
  }

  /**
   * The failure notice for a review request the provider rejected for exceeding the model's context
   * window (#622). Deterministic like a truncation — the generic notice's bare {@code /review}
   * advice would repeat a request that is rejected identically every time — so this variant names
   * the cause and the knob that shrinks the request: {@code REVIEW_MAX_INPUT_TOKENS}, whose token
   * budgeting batches or clips the diff to fit.
   */
  void postContextWindowFailureNotice(String auth, String owner, String repo, int prNumber) {
    postFailureNoticeComment(
        auth,
        owner,
        repo,
        prNumber,
        OutdatedOutputHider.REVIEW_FAILED_OPENING
            + "\n\n"
            + """
            The provider rejected the review request because it exceeds the model's context \
            window — the diff and its context are too large for the model. This failure is \
            deterministic: retrying the identical request would be rejected identically. Lower \
            `REVIEW_MAX_INPUT_TOKENS` so the planned material fits the window (token budgeting \
            then batches or clips the diff), then run `/review` again.""");
  }

  private void postFailureNoticeComment(
      String auth, String owner, String repo, int prNumber, String body) {
    try {
      commentClient.createComment(
          auth, ACCEPT, owner, repo, prNumber, new GitHubCommentClient.CreateCommentRequest(body));
    } catch (RuntimeException commentError) {
      Log.warnf(
          commentError,
          "Failed to post review failure comment for %s/%s #%d",
          owner,
          repo,
          prNumber);
    }
  }

  /**
   * Parameter object for {@link #postReview(PostReviewRequest)}.
   *
   * @param summaryPosted {@code true} only when this run's PR summary comment was actually created
   *     ({@code publishSummary} returned {@code true}) — never assumed from {@code isFirstReview}
   *     or {@code forceSummary} alone, so a failed or skipped summary post can never suppress the
   *     review too and leave the run with no visible outcome at all.
   * @param previousFindings the previous round's findings, in prompt-id order, so the body can name
   *     the ones this round closed instead of leaving the closure unattributed (#737)
   * @param priorReviews the PR's reviews as this run's context load fetched them, oldest first; the
   *     summary-only skip reads the bot's latest one to tell whether this head is already approved
   *     (#1144). Empty when the fetch failed, which reads as "not approved", so the review posts.
   * @param summaryListsDoubleCheck {@link SummaryOutcome#listsDoubleCheck()} of this run's summary
   *     write; {@code false} when it failed or was skipped, so the review body does not send the
   *     reader to a summary that lacks the items
   * @param inlineComments the PR's inline comments as this run's context load fetched them, which
   *     the still-open list links its rows to (#1436)
   */
  record PostReviewRequest(
      String auth,
      String owner,
      String repo,
      int prNumber,
      String commitSha,
      ReviewResult result,
      DiffLineResolver lineResolver,
      boolean summaryPosted,
      List<ReviewResponse.Finding> previousFindings,
      String followUpDeltaSection,
      List<GitHubReviewClient.ReviewResponse> priorReviews,
      Function<Finding, String> basis,
      boolean summaryListsDoubleCheck,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      Function<Finding, String> provenance) {
    PostReviewRequest {
      followUpDeltaSection = java.util.Objects.requireNonNullElse(followUpDeltaSection, "");
      priorReviews = List.copyOf(java.util.Objects.requireNonNullElse(priorReviews, List.of()));
      inlineComments = List.copyOf(java.util.Objects.requireNonNullElse(inlineComments, List.of()));
      basis = java.util.Objects.requireNonNullElse(basis, NO_BASIS);
      provenance = java.util.Objects.requireNonNullElse(provenance, NO_PROVENANCE);
    }

    PostReviewRequest(
        String auth,
        String owner,
        String repo,
        int prNumber,
        String commitSha,
        ReviewResult result,
        DiffLineResolver lineResolver,
        boolean summaryPosted,
        List<ReviewResponse.Finding> previousFindings,
        String followUpDeltaSection,
        List<GitHubReviewClient.ReviewResponse> priorReviews,
        Function<Finding, String> basis,
        boolean summaryListsDoubleCheck,
        List<GitHubReviewClient.PullRequestComment> inlineComments) {
      this(
          auth,
          owner,
          repo,
          prNumber,
          commitSha,
          result,
          lineResolver,
          summaryPosted,
          previousFindings,
          followUpDeltaSection,
          priorReviews,
          basis,
          summaryListsDoubleCheck,
          inlineComments,
          NO_PROVENANCE);
    }

    PostReviewRequest(
        String auth,
        String owner,
        String repo,
        int prNumber,
        String commitSha,
        ReviewResult result,
        DiffLineResolver lineResolver,
        boolean summaryPosted,
        List<ReviewResponse.Finding> previousFindings,
        String followUpDeltaSection,
        List<GitHubReviewClient.ReviewResponse> priorReviews,
        Function<Finding, String> basis) {
      this(
          auth,
          owner,
          repo,
          prNumber,
          commitSha,
          result,
          lineResolver,
          summaryPosted,
          previousFindings,
          followUpDeltaSection,
          priorReviews,
          basis,
          false);
    }

    PostReviewRequest(
        String auth,
        String owner,
        String repo,
        int prNumber,
        String commitSha,
        ReviewResult result,
        DiffLineResolver lineResolver,
        boolean summaryPosted,
        List<ReviewResponse.Finding> previousFindings,
        String followUpDeltaSection,
        List<GitHubReviewClient.ReviewResponse> priorReviews,
        Function<Finding, String> basis,
        boolean summaryListsDoubleCheck) {
      this(
          auth,
          owner,
          repo,
          prNumber,
          commitSha,
          result,
          lineResolver,
          summaryPosted,
          previousFindings,
          followUpDeltaSection,
          priorReviews,
          basis,
          summaryListsDoubleCheck,
          List.of());
    }

    PostReviewRequest(
        String auth,
        String owner,
        String repo,
        int prNumber,
        String commitSha,
        ReviewResult result,
        DiffLineResolver lineResolver,
        boolean summaryPosted,
        List<ReviewResponse.Finding> previousFindings,
        String followUpDeltaSection,
        List<GitHubReviewClient.ReviewResponse> priorReviews) {
      this(
          auth,
          owner,
          repo,
          prNumber,
          commitSha,
          result,
          lineResolver,
          summaryPosted,
          previousFindings,
          followUpDeltaSection,
          priorReviews,
          NO_BASIS);
    }

    // Direct callers retain the default closed-finding report without opt-in enrichment. They
    // carry no prior reviews, so the summary-only skip never fires for them and the review posts
    // (#1144); the orchestrator, the one production caller, passes the reviews it fetched.
    PostReviewRequest(
        String auth,
        String owner,
        String repo,
        int prNumber,
        String commitSha,
        ReviewResult result,
        DiffLineResolver lineResolver,
        boolean summaryPosted,
        List<ReviewResponse.Finding> previousFindings) {
      this(
          auth,
          owner,
          repo,
          prNumber,
          commitSha,
          result,
          lineResolver,
          summaryPosted,
          previousFindings,
          "",
          List.of());
    }
  }

  /**
   * Back-compat convenience for tests and callers with no summary outcome to report. Defaults
   * {@code summaryPosted} to {@code false}, so no review-suppressing skip can fire, and carries no
   * previous round, so nothing is named as closed.
   */
  ManifestThreads.PostedThreads postReview(
      String auth,
      String owner,
      String repo,
      int prNumber,
      String commitSha,
      ReviewResult result,
      DiffLineResolver lineResolver) {
    return postReview(
        new PostReviewRequest(
            auth, owner, repo, prNumber, commitSha, result, lineResolver, false, List.of()));
  }

  /**
   * Publishes the review's outcome under the review's write-retry budget (#734): the inline
   * comments, their file-level fallbacks and the review body all run inside one ledger, so a review
   * GitHub refuses throughout stops waiting once the budget is spent rather than holding its pull
   * request's dispatcher slot for the sum of every route's backoff. A write refused after that
   * point takes the path a write GitHub outlasted already takes — straight to the review body,
   * since a throttle takes no fallback route (#919) — and {@link #unanchoredFindingsBody} says the
   * budget is why. The ceiling is {@code thrillhousebot.github.write-retry-budget}; zero turns it
   * off.
   */
  ManifestThreads.PostedThreads postReview(PostReviewRequest post) {
    var posted = new AtomicReference<>(ManifestThreads.PostedThreads.NONE);
    var pullRequest = summaryKey(post.owner(), post.repo(), post.prNumber());
    try {
      GitHubWriteBudget.within(
          pullRequest, config.github().writeRetryBudget(), () -> posted.set(publishReview(post)));
    } finally {
      summaryOfRound.remove(pullRequest);
    }
    return posted.get();
  }

  private ManifestThreads.PostedThreads publishReview(PostReviewRequest post) {
    var auth = post.auth();
    var owner = post.owner();
    var repo = post.repo();
    var prNumber = post.prNumber();
    var commitSha = post.commitSha();
    // #918: no finding is posted naming the prompt's own guidance blocks.
    var result = PromptLabelScrubber.scrub(post.result());
    var lineResolver = post.lineResolver();
    if (result.hasIssues() || result.reviewState() != ReviewState.APPROVE) {
      // Every round that will not end in an APPROVE review: one with findings posts COMMENT or
      // REQUEST_CHANGES whatever its verdict. Before the round's own post, so a review GitHub
      // refuses or loses cannot skip it.
      approvalWithdrawals.afterRound(auth, owner, repo, prNumber, commitSha, post.priorReviews());
    }
    if (!result.hasIssues()) {
      // Summary-only re-run: skip restating a clean verdict when the summary re-posted and the
      // bot's latest review already approved this head (#1144); first review, unresolved
      // previous, truncation, and a head the bot never approved still post.
      // resolvedPreviousCount is part of the skip test because this body is now the surface that
      // names what the round closed (#737): a re-posted summary states no closure at all, so
      // skipping the review here would leave the closure unattributed on every install again.
      if (post.summaryPosted()
          && !result.isFirstReview()
          && result.unresolvedPreviousCount() == 0
          && result.resolvedPreviousCount() == 0
          && result.supersededPreviousCount() == 0
          && !result.truncated()
          && result.reviewState() == ReviewState.APPROVE
          && latestBotReviewApproves(post.priorReviews(), commitSha)) {
        Log.infof(
            "Skipping the no-issues review for %s/%s #%d — summary-only re-run on a head the"
                + " bot already approved",
            owner, repo, prNumber);
        return ManifestThreads.PostedThreads.NONE;
      }
      postNoIssuesReview(post);
      return ManifestThreads.PostedThreads.NONE;
    }

    if (config.review().batchedInlineReviewEnabled()
        && hasInlinePostCandidates(result, lineResolver)) {
      // #1434: GitHub keeps one pending review per user, so a thread reply posted while this one
      // is open could land in it; MaintainerReplyService waits on this hold before replying.
      ManifestThreads.PostedThreads posted;
      try (var _ = pendingReviewGuard.hold(owner, repo, prNumber)) {
        posted =
            publishFindings(
                post, result, openPendingReview(auth, owner, repo, prNumber, commitSha));
      }
      correctManifest(post, result, posted);
      return posted;
    }
    var posted = publishFindings(post, result, Optional.empty());
    correctManifest(post, result, posted);
    return posted;
  }

  /**
   * Posts the round's findings: inline threads, on {@code pending} when the round batches them
   * (#1434), then the review body with the verdict. Returns the findings whose thread reached the
   * pull request: none when a batched review could not be submitted, since its threads went with
   * it.
   */
  private ManifestThreads.PostedThreads publishFindings(
      PostReviewRequest post, ReviewResult result, Optional<PendingReview> pending) {
    var auth = post.auth();
    var owner = post.owner();
    var repo = post.repo();
    var prNumber = post.prNumber();
    var commitSha = post.commitSha();
    var inline =
        postInlineComments(
            new CommentTarget(
                auth, owner, repo, prNumber, commitSha, pending, post.basis(), post.provenance()),
            result,
            post.lineResolver());
    var event =
        result.reviewState() == ReviewState.REQUEST_CHANGES ? EVENT_REQUEST_CHANGES : EVENT_COMMENT;

    if (inline.posted() == 0) {
      pending.ifPresent(p -> discardPendingReview(auth, owner, repo, prNumber, p.id()));
      // Nothing landed inline: either anchoring failed, the comment cap skipped everything, or
      // every finding was routed to the summary as lower-confidence. Surface them in the review
      // body so follow-ups (which do not re-post the summary) still carry the signal.
      if (!inline.unanchored().isEmpty() || !inline.capSkipped().isEmpty()) {
        Log.warnf(
            "No inline comments posted for %s/%s #%d — surfacing findings in the review body",
            owner, repo, prNumber);
      } else {
        Log.infof(
            "No inline comments for %s/%s #%d — lower-confidence findings routed to the summary",
            owner, repo, prNumber);
      }
      createReviewWithFallback(
          auth,
          owner,
          repo,
          prNumber,
          new GitHubReviewClient.CreateReviewRequest(
              commitSha,
              String.join("\n\n", listingBodyParts(List.of(), inline, result, post)),
              event,
              List.of()));
      return ManifestThreads.PostedThreads.NONE;
    }

    var bodyParts = new ArrayList<String>();
    bodyParts.add(findingsOpening(result, post, inline.threaded()));
    addUnderClearingInstruction(bodyParts, skippedFindingsBodyParts(inline, result, post));
    appendPreviousOutcome(bodyParts, result, post);
    bodyParts.addAll(reopenedDeclineNotes(result));
    appendReviewNotice(bodyParts, result, post);
    appendOpenList(bodyParts, result, post, inline.threaded());
    if (result.reviewState() != ReviewState.REQUEST_CHANGES
        && pending.isEmpty()
        && bodyParts.size() == 1) {
      bodyParts.clear();
    }
    if (pending.isPresent()) {
      // Inline threads landed ({@code inline.posted() > 0} — the branch above returned otherwise).
      // Ends publishReview; the orchestrator still runs check-run conclusion, thread resolution
      // and finding-state writes after postReview returns (#1434).
      var submitted =
          submitPendingReviewWithFallback(
              post,
              pending.get(),
              new BatchedSubmit(String.join("\n\n", bodyParts), event, inline, result));
      return submitted
          ? ManifestThreads.PostedThreads.of(inline.threaded())
          : ManifestThreads.PostedThreads.NONE;
    }
    if (!bodyParts.isEmpty()) {
      createReviewWithFallback(
          auth,
          owner,
          repo,
          prNumber,
          new GitHubReviewClient.CreateReviewRequest(
              commitSha, String.join("\n\n", bodyParts), event, List.of()));
    }
    return ManifestThreads.PostedThreads.of(inline.threaded());
  }

  /**
   * The review body that lists findings instead of pointing at inline threads: {@code unpublished}
   * (threads a batched review held that never reached the pull request, #1434) first, then every
   * finding the round did not thread, then the previous-round outcome, the reopened declines and
   * the coverage notice.
   */
  private List<String> listingBodyParts(
      List<Finding> unpublished,
      InlineCommentResult inline,
      ReviewResult result,
      PostReviewRequest post) {
    var parts = new ArrayList<String>();
    parts.add(findingsOpening(result, post, List.of()));
    var listings = new ArrayList<String>();
    if (!unpublished.isEmpty()) {
      listings.add(unpublishedFindingsBody(unpublished));
    }
    listings.addAll(skippedFindingsBodyParts(inline, result, post));
    addUnderClearingInstruction(parts, listings);
    appendPreviousOutcome(parts, result, post);
    parts.addAll(reopenedDeclineNotes(result));
    appendReviewNotice(parts, result, post);
    appendOpenList(parts, result, post, List.of());
    return parts;
  }

  /**
   * Adds {@code listings}, the sections naming findings this review opened no thread for, under the
   * sentence on clearing such a finding (#548), unless the body's opening has given it. The
   * sentence comes first, where GitHub's length limit cannot cut it: the listings have no bound.
   */
  private void addUnderClearingInstruction(List<String> bodyParts, List<String> listings) {
    if (!listings.isEmpty() && !instructed(bodyParts)) {
      bodyParts.add(OpenFindingNames.clearingInstruction(botIdentity));
    }
    bodyParts.addAll(listings);
  }

  /** Whether a part of the body already says how to clear an item with no thread. */
  private boolean instructed(List<String> bodyParts) {
    var instruction = OpenFindingNames.clearingInstruction(botIdentity);
    return bodyParts.stream().anyMatch(part -> part.contains(instruction));
  }

  /**
   * Names the still-open findings under a review that raised some, when its delta section states
   * how many there are (#1436). It goes last, so the length limit can only cut this list. The list
   * says how to clear a row with no thread unless the body has said it above.
   */
  private void appendOpenList(
      List<String> bodyParts,
      ReviewResult result,
      PostReviewRequest post,
      List<Finding> postedNow) {
    if (post.followUpDeltaSection().isBlank()) {
      return;
    }
    var used = String.join("\n\n", bodyParts).length();
    var section = openList(result, post, postedNow, new Room(used, instructed(bodyParts)));
    if (!section.isEmpty()) {
      bodyParts.add(section.strip());
    }
  }

  /**
   * What the body above the open list leaves it.
   *
   * @param used the characters the body already holds
   * @param instructed whether the body has already said how to clear an item with no thread
   */
  private record Room(int used, boolean instructed) {}

  /** {@link OpenFindingNames#section}, sized to what the body leaves. */
  private String openList(
      ReviewResult result, PostReviewRequest post, List<Finding> postedNow, Room room) {
    var open = PromptLabelScrubber.scrubFindings(result.openPreviousFindings());
    var threads = threads(post, postedNow);
    var maxLength = CommentBodyLimit.MAX_LENGTH - BODY_RESERVE - room.used();
    return room.instructed()
        ? OpenFindingNames.sectionUnderInstruction(open, threads, maxLength)
        : OpenFindingNames.section(open, threads, maxLength);
  }

  /**
   * Whether the bot's latest submitted review on the PR is an approval of {@code commitSha}. GitHub
   * lists reviews oldest first. A pending review is left out, since this run dismisses it; a
   * dismissed or commented latest review, or an approval of an older commit, is not one (#1144).
   */
  private boolean latestBotReviewApproves(
      List<GitHubReviewClient.ReviewResponse> priorReviews, String commitSha) {
    GitHubReviewClient.ReviewResponse latest = null;
    for (var review : priorReviews) {
      if (review.user() != null
          && botIdentity.matches(review.user().login())
          && !REVIEW_PENDING.equals(review.state())) {
        latest = review;
      }
    }
    return latest != null
        && REVIEW_APPROVED.equals(latest.state())
        && java.util.Objects.equals(commitSha, latest.commitId());
  }

  /** {@link ApprovalWithdrawals#afterPush}, for {@link ApprovalOnPush}. */
  ApprovalWithdrawals.Walk withdrawApprovalsAfterPush(
      String auth,
      String owner,
      String repo,
      int prNumber,
      String headSha,
      List<GitHubReviewClient.ReviewResponse> reviews) {
    return approvalWithdrawals.afterPush(auth, owner, repo, prNumber, headSha, reviews);
  }

  /** {@link ApprovalWithdrawals#isStandingBotApproval}. */
  boolean isStandingBotApproval(GitHubReviewClient.ReviewResponse review) {
    return approvalWithdrawals.isStandingBotApproval(review);
  }

  /** {@link ApprovalWithdrawals#isDismissedBotReview}. */
  boolean isDismissedBotReview(GitHubReviewClient.ReviewResponse review) {
    return approvalWithdrawals.isDismissedBotReview(review);
  }

  /** One coverage notice for the outcome, including verification-only delta disclosures. */
  private static void appendReviewNotice(
      List<String> bodyParts, ReviewResult result, PostReviewRequest post) {
    var notice = reviewNotice(result, post);
    if (!notice.isEmpty()) {
      bodyParts.add(notice.strip());
    }
  }

  private static String reviewNotice(ReviewResult result, PostReviewRequest post) {
    // The delta already includes its partial/verification disclosure; do not repeat it.
    var truncation =
        result.truncated() && post.followUpDeltaSection().isBlank()
            ? result.truncationNotice()
            : "";
    // A round held because an earlier stored round could not be read has nothing else to say why
    // it did not approve, and a follow-up posts no new summary comment to carry the banner.
    return ReadBackMarkers.status(
        result.priorRoundsUnreadable()
            ? truncation + ReviewResult.PRIOR_ROUNDS_UNREADABLE_NOTICE
            : truncation);
  }

  /**
   * Counts and closed names ride one section; default callers still name closures without a flag.
   */
  private static String previousOutcomeSection(ReviewResult result, PostReviewRequest post) {
    return post.followUpDeltaSection().isBlank()
        ? ClosedFindingNames.reviewBodySection(result, post.previousFindings())
        : post.followUpDeltaSection();
  }

  private static void appendPreviousOutcome(
      List<String> bodyParts, ReviewResult result, PostReviewRequest post) {
    var section = previousOutcomeSection(result, post);
    if (!section.isEmpty()) {
      bodyParts.add(section.strip());
    }
  }

  /**
   * Review-body sections for findings not posted inline — un-anchored, cap-skipped, and/or
   * confidence-routed to the summary's "Things to double-check" section.
   */
  private List<String> skippedFindingsBodyParts(
      InlineCommentResult inline, ReviewResult result, PostReviewRequest post) {
    var parts = new ArrayList<String>();
    if (!inline.unanchored().isEmpty()) {
      parts.add(skippedSection(unanchoredFindingsBody(inline), inline.unanchored(), result));
    }
    if (!inline.capSkipped().isEmpty()) {
      parts.add(
          skippedSection(capSkippedFindingsBody(inline.capSkipped()), inline.capSkipped(), result));
    }
    if (!inline.confidenceSkipped().isEmpty()) {
      parts.add(
          skippedSection(
              confidenceSkippedFindingsBody(
                  inline.confidenceSkipped(), post.summaryListsDoubleCheck()),
              inline.confidenceSkipped(),
              result));
    }
    return parts;
  }

  /** A change request folds the listings that hold nothing blocking (#1542). */
  private String skippedSection(String section, List<Finding> listed, ReviewResult result) {
    return result.reviewState() == ReviewState.REQUEST_CHANGES
        ? VerdictDigest.foldUnlessBlocking(
            section, listed, WeighedFindings.of(result, blockingStrictness()))
        : section;
  }

  /**
   * The {@link VerdictDigest} a review body opens with: what blocks on a change request, and on any
   * other verdict that nothing in the review does.
   */
  private String verdictOpening(
      ReviewResult result, PostReviewRequest post, List<Finding> postedNow) {
    if (result.reviewState() != ReviewState.REQUEST_CHANGES) {
      return VerdictDigest.nothingBlocks(
          result.reviewState() != ReviewState.APPROVE && changeRequestStands(post.priorReviews()));
    }
    var blocking =
        PromptLabelScrubber.scrubFindings(
            WeighedFindings.of(result, blockingStrictness()).blocking());
    return VerdictDigest.changesRequested(blocking, threads(post, postedNow));
  }

  /**
   * {@link #verdictOpening} for the body of a round with findings, with the checks that have not
   * passed named inside the block. Such a body used to say nothing of CI, since only {@link
   * #noIssuesBody} named the checks: a round that raised or promoted one finding lost the line a
   * round that raised none kept.
   */
  private String findingsOpening(
      ReviewResult result, PostReviewRequest post, List<Finding> postedNow) {
    var ci =
        ciSection(
            result,
            ReviewResult.CI_PENDING_ALSO_LEAD_IN,
            result.offendingCiChecks().isEmpty()
                ? ReviewResult.CI_UNREADABLE_BESIDE_FINDINGS
                : ReviewResult.CI_REST_UNREADABLE_BESIDE_FINDINGS);
    return VerdictDigest.with(verdictOpening(result, post, postedNow), ci);
  }

  private BlockingStrictness blockingStrictness() {
    var review = config.review();
    return review == null
        ? BlockingStrictness.BALANCED
        : BlockingStrictness.fromString(review.blockingStrictness())
            .orElse(BlockingStrictness.BALANCED);
  }

  /**
   * Whether the bot's last review that decided anything requested changes. A dismissed review
   * counts as a decision that leaves nothing standing, so the sentence is printed only when the
   * change request is certainly in force.
   */
  private boolean changeRequestStands(List<GitHubReviewClient.ReviewResponse> priorReviews) {
    for (int i = priorReviews.size() - 1; i >= 0; i--) {
      var review = priorReviews.get(i);
      var decides =
          REVIEW_APPROVED.equals(review.state())
              || REVIEW_CHANGES_REQUESTED.equals(review.state())
              || REVIEW_DISMISSED.equals(review.state());
      if (decides && review.user() != null && botIdentity.matches(review.user().login())) {
        return REVIEW_CHANGES_REQUESTED.equals(review.state());
      }
    }
    return false;
  }

  private OpenFindingNames.Threads threads(PostReviewRequest post, List<Finding> postedNow) {
    return new OpenFindingNames.Threads(
        post.inlineComments(),
        postedNow,
        botIdentity,
        GitHubUrls.pullRequest(post.owner(), post.repo(), post.prNumber()));
  }

  /**
   * The findings that reached the review body because GitHub took no thread for them at all —
   * neither on their line nor, since #712, on their file.
   *
   * <p>The wording no longer blames the diff. The old "could not be anchored to the current diff"
   * asserted a cause the code cannot know: the same sentence covered a line genuinely outside the
   * diff and a post GitHub simply refused, and on the round-7 corpus it was overwhelmingly the
   * second. Two independent scorers read it as a line-attribution defect and went looking for an
   * off-by-N that was not there, so the text now states only what happened.
   *
   * <p>Two causes are named, because they are the ones the maintainer can act on. When the review
   * spent its write-retry budget, the writes after that point were given up on without a repeat,
   * and a re-run posts what they carried. Stated once for the section rather than per finding — the
   * budget is the review's, and every finding below it that was refused after the crossing shares
   * the reason (#734). And a finding GitHub's rate limit refused is not a finding whose line or
   * file GitHub refused: it is the kind a re-run can post, so the section ends by saying how many
   * of its findings that was (#919).
   *
   * <p>A finding GitHub refused outright is named by what GitHub said, and the budget sentence is
   * left out when none of the findings was throttled (#1022): a 422 that could not resolve the path
   * is not something a re-run or the budget changes, and a body that blamed the budget for it sent
   * the reader the wrong way.
   *
   * <p>A finding that names a file the pull request does not change, with no changed file its path
   * could be mapped to, was never offered to GitHub, and the section says so (#925).
   */
  private static String unanchoredFindingsBody(InlineCommentResult inline) {
    var findings = inline.unanchored();
    var throttled = inline.throttled();
    var sb = new StringBuilder();
    sb.append(FOUND_PREFIX)
        .append(findings.size())
        .append(" issue(s) GitHub accepted no review thread for");
    GitHubWriteBudget.exhausted()
        .filter(_ -> throttled > 0)
        .ifPresent(
            budget ->
                // The list mixes causes: a finding can be here because GitHub refused its line and
                // file routes outright, before or regardless of any budget. The sentence says what
                // the budget did without claiming it for every finding below it (#827 review).
                sb.append(" — this review also spent its ")
                    .append(budget.toSeconds())
                    .append(
                        "s write-retry budget waiting on GitHub's rate limit, and a finding refused"
                            + " after that was not retried, so re-running `/review` may post it"));
    sb.append(":\n\n");
    appendFindingList(sb, findings);
    if (throttled > 0) {
      sb.append("\n_")
          .append(throttled == findings.size() ? "All of these" : throttled + " of these")
          .append(
              " were refused by GitHub's rate limit, not for their content or their line — "
                  // Only claim retries that happened: once the budget is spent a throttled write
                  // goes out once and is not repeated (#734), so that case is named instead.
                  + (GitHubWriteBudget.exhausted().isPresent()
                      ? "each either until its retries ran out or, once this review's write-retry"
                          + " budget was spent, on its only attempt"
                      : "each until its retries ran out")
                  + ". They have no thread to reply on; re-running `/review` once GitHub stops"
                  + " throttling may post them._\n");
    }
    var outside = inline.outsidePullRequest();
    if (outside > 0) {
      sb.append("\n_")
          .append(outside == findings.size() ? "All of these name" : outside + " of these name")
          .append(
              " a file this pull request does not change, and no changed file matches that path,"
                  + " so no thread was opened for them; the path is shown as the review gave"
                  + " it._\n");
    }
    inline
        .refusals()
        .forEach(
            (refusal, count) ->
                sb.append("\n_")
                    .append(
                        count == findings.size() ? "All of these were" : count + " of these were")
                    .append(" refused by GitHub: `")
                    .append(MarkdownSafe.inlineCode(refusal))
                    .append("`._\n"));
    return sb.toString();
  }

  /**
   * The findings whose threads sat on a batched review GitHub did not submit (#1434): the pending
   * review was discarded with them, so they are listed here rather than lost.
   */
  private static String unpublishedFindingsBody(List<Finding> findings) {
    var sb = new StringBuilder();
    sb.append(FOUND_PREFIX)
        .append(findings.size())
        .append(
            """
             issue(s) whose inline threads were not published, because GitHub did not accept \
            the review that held them:

            """);
    appendFindingList(sb, findings);
    return sb.toString();
  }

  private static String capSkippedFindingsBody(List<Finding> findings) {
    var sb = new StringBuilder();
    sb.append(FOUND_PREFIX)
        .append(findings.size())
        .append(
            """
             issue(s) not posted inline because the per-run comment cap was reached — re-run \
            `/review` or raise the comment cap:

            """);
    appendFindingList(sb, findings);
    return sb.toString();
  }

  /**
   * The findings routed away from inline threads. The header sends the reader to the PR summary
   * only when this round's summary comment lists them; otherwise this list is their record. The
   * count is of the list under the header, the round's own items, and the header says so: the
   * summary's section also lists every item still open from an earlier round, so a bare count
   * beside its name read as that section's total and disagreed with it (ThrillhouseBot-test#298: 1
   * here, 3 there).
   */
  private static String confidenceSkippedFindingsBody(
      List<Finding> findings, boolean summaryListsThem) {
    var sb = new StringBuilder();
    sb.append("ThrillhouseBot noted ")
        .append(findings.size())
        .append(" lower-confidence item(s)")
        .append(
            summaryListsThem
                ? " in this round, listed under **Things to double-check** in the PR summary (not"
                    + " posted as inline threads)"
                : ", listed here and not posted as inline threads")
        .append(":\n\n");
    appendFindingList(sb, findings);
    return sb.toString();
  }

  /**
   * One bullet per finding, with the title and path neutralised as the summary does them, the
   * confidence disclaimer, and the description nested under the bullet.
   */
  private static void appendFindingList(StringBuilder sb, List<Finding> findings) {
    for (Finding f : findings) {
      sb.append("- **")
          .append(f.risk().name())
          .append(":** ")
          .append(MarkdownSafe.inline(f.title()))
          .append(" (")
          .append(MarkdownSafe.codeSpan(location(f) + f.line()))
          .append(')');
      var disclaimer = SuggestionFormatter.confidenceDisclaimer(f.confidence());
      if (!disclaimer.isEmpty()) {
        sb.append(' ').append(disclaimer);
      }
      if (f.description() != null && !f.description().isBlank()) {
        // A blank line first: the description is the item's own blocks, never a line that goes on
        // with the bullet's paragraph and makes it a heading or a table's header.
        sb.append("\n\n  ").append(listItemDescription(f));
      }
      sb.append("\n");
    }
  }

  /**
   * The part of a listed bullet that names its finding whatever the line and risk are, which {@link
   * OutdatedOutputHider} looks for before hiding a body (#1441).
   */
  static String listingKey(Finding f) {
    return ":** " + MarkdownSafe.inline(f.title()) + " (" + MarkdownSafe.codeSpanStart(location(f));
  }

  /**
   * {@link #listingKey} and, for a path holding a {@code |}, the key such a bullet had while its
   * path was written between backticks: a body posted then is still the finding's.
   */
  static List<String> listingKeys(Finding f) {
    var earlier =
        ":** " + MarkdownSafe.inline(f.title()) + " (`" + MarkdownSafe.inlineCode(location(f));
    var key = listingKey(f);
    return key.equals(earlier) ? List.of(key) : List.of(key, earlier);
  }

  /** The finding's file and the colon its line follows; a finding without a file has the colon. */
  private static String location(Finding f) {
    return (f.file() == null ? "" : f.file()) + ":";
  }

  /**
   * A finding's description as the content of its bullet. Every kind of line break is made a plain
   * one first, so that each line gets the item's indentation and none can end the item.
   */
  private static String listItemDescription(Finding f) {
    var text = f.description().replaceAll("\\R", "\n");
    var fenced = MarkdownSafe.fenceIndentedCode(text).strip();
    return SecurityScan.postedDescription(f.title(), fenced).replace("\n", "\n  ");
  }

  /**
   * Posts the review when there are no new findings: a bare APPROVE, or a COMMENT explaining why. A
   * first-review COMMENT held back solely by CI is skipped only when the PR summary comment
   * actually posted — its Required CI Checks table already carries the same pending/failed list, so
   * a second surface with identical copy is pure noise (#334). When the summary post failed or was
   * skipped, the COMMENT review is the round's only visible signal and always posts.
   */
  private void postNoIssuesReview(PostReviewRequest post) {
    var auth = post.auth();
    var owner = post.owner();
    var repo = post.repo();
    var prNumber = post.prNumber();
    var commitSha = post.commitSha();
    var result = post.result();
    var summaryPosted = post.summaryPosted();
    if (result.reviewState() == ReviewState.APPROVE) {
      // The round that closes the last open finding approves, so this is the body a cleared
      // finding most often lands on — it has to name what it closed (#737).
      var approveParts = new ArrayList<String>();
      if (!result.isFirstReview()) {
        approveParts.add(ReadBackMarkers.status(PrSummaryGenerator.ZERO_ISSUES_MESSAGE));
      }
      appendPreviousOutcome(approveParts, result, post);
      appendReviewNotice(approveParts, result, post);
      var req =
          new GitHubReviewClient.CreateReviewRequest(
              commitSha, String.join("\n\n", approveParts), EVENT_APPROVE, List.of());
      createReviewWithFallback(auth, owner, repo, prNumber, req);
      return;
    }
    if (summaryPosted
        && result.reviewState() == ReviewState.COMMENT
        && result.isFirstReview()
        && result.unresolvedPreviousCount() == 0
        && !result.truncated()) {
      return;
    }
    var req =
        new GitHubReviewClient.CreateReviewRequest(
            commitSha,
            noIssuesBody(result, post),
            result.reviewState() == ReviewState.REQUEST_CHANGES
                ? EVENT_REQUEST_CHANGES
                : EVENT_COMMENT,
            List.of());
    createReviewWithFallback(auth, owner, repo, prNumber, req);
  }

  /**
   * Body for a no-new-findings COMMENT review: failing/pending CI checks, unresolved previous
   * findings, and/or a truncated diff — whichever held the verdict back from APPROVE. The
   * unresolved message is emitted only when there actually are unresolved findings (never a bogus
   * "0 … unresolved"), and truncation is disclosed here on follow-up reviews, which post no summary
   * comment to carry the first-review banner.
   *
   * <p>When anything is still open the body leads with that, names each open finding (#1436), and
   * the CI hold follows under a lead-in that makes no claim about the pull request as a whole
   * (#933). The CI lead-ins open with "found no issues in this PR", which is true only when nothing
   * earlier is open; a follow-up round posted it with state CHANGES_REQUESTED over sixteen open
   * threads. The open count is {@link ReviewResult#unresolvedPreviousCount()}, the same statuses
   * the delta section's "still open" line and the summary's carried list (#917) are built from.
   */
  private String noIssuesBody(ReviewResult result, PostReviewRequest post) {
    long unresolved = result.unresolvedPreviousCount();
    var rest = new StringBuilder();
    if (unresolved > 0) {
      appendReopenedDeclineNotes(rest, result);
    }
    appendSection(rest, ciHoldSection(result, unresolved > 0));
    appendSection(rest, previousOutcomeSection(result, post));
    appendSection(rest, reviewNotice(result, post));
    var opening =
        result.reviewState() == ReviewState.REQUEST_CHANGES
            ? verdictOpening(result, post, List.of())
            : "";
    var sb = new StringBuilder();
    if (unresolved > 0) {
      appendSection(sb, ReviewResult.unresolvedPreviousMessage(unresolved));
      var used = opening.length() + sb.length() + rest.length();
      var room = new Room(used, instructed(List.of(opening)));
      var list = openList(result, post, List.of(), room);
      // With no finding to list, nothing tells which of the open ones has a thread, so the
      // sentence on clearing one without stands in the list's place (#548).
      appendSection(sb, list.isEmpty() ? OpenFindingNames.clearingInstruction(botIdentity) : list);
    }
    appendSection(sb, rest.toString());
    var body = new StringBuilder(opening);
    appendSection(body, ReadBackMarkers.status(sb.toString()));
    return body.toString();
  }

  /**
   * The failing/pending checks and the unreadable-CI notice that held the verdict, or an empty
   * string when CI held nothing. {@code previousOpen} picks the lead-ins: the "found no issues in
   * this PR" ones only when no earlier finding is open, the neutral ones otherwise (#933).
   */
  private static String ciHoldSection(ReviewResult result, boolean previousOpen) {
    return ciSection(
        result,
        previousOpen
            ? ReviewResult.CI_PENDING_ALSO_LEAD_IN
            : ReviewResult.NO_ISSUES_CI_PENDING_LEAD_IN,
        previousOpen
            ? ReviewResult.CI_UNREADABLE_ALSO_LEAD_IN
            : ReviewResult.NO_ISSUES_CI_UNREADABLE_LEAD_IN);
  }

  /**
   * The checks that have not passed under {@code checksLeadIn}, each with what it did, then {@code
   * unreadable} when the CI status could not be read; an empty string when CI has nothing to say.
   * The checks are those of {@link ReviewResult#namedCiChecks()}, the rest counted, so the section
   * stays a bounded part of the body whatever the commit's checks are called.
   */
  private static String ciSection(ReviewResult result, String checksLeadIn, String unreadable) {
    var sb = new StringBuilder();
    if (!result.offendingCiChecks().isEmpty()) {
      sb.append(checksLeadIn).append("\n");
      // A check's name is whatever the workflow calls its job, so it is posted as a name.
      for (var check : result.namedCiChecks()) {
        sb.append("- Check ")
            .append(check.postedName())
            .append(" ")
            .append(check.outcome())
            .append("\n");
      }
      if (result.ciChecksNotNamed() > 0) {
        sb.append("- …and ").append(result.ciChecksNotNamed()).append(" more\n");
      }
    }
    if (result.ciUnreadable()) {
      sb.append(sb.isEmpty() ? "" : "\n").append(unreadable).append("\n");
    }
    return sb.toString();
  }

  /**
   * Appends {@code section} as its own paragraph, blank-line separated from whatever precedes it.
   */
  private static void appendSection(StringBuilder sb, String section) {
    if (section.isBlank()) {
      return;
    }
    if (!sb.isEmpty()) {
      sb.append("\n\n");
    }
    sb.append(section.strip());
  }

  /**
   * The explanatory note of each unresolved previous finding whose decline the re-check overturned
   * ({@link RebuttalContradiction}) — the reply's premise, the contradicting line, and the "reply
   * again to keep the decline" escape hatch. Without them the maintainer sees only the generic "N
   * previous finding(s) remain unresolved" line and no reason their decline was not honored (F6).
   * Only the reopened-decline note and the model's reason for keeping a replied-on finding open
   * ({@link RebuttalContradiction#explainsKeptFinding}) are surfaced; the backstop's generic
   * carry-over note and the model's other unresolved notes stay out of the review body.
   *
   * <p>Every review body must carry these, not just the no-new-findings one (#713). The note used
   * to render from {@link #noIssuesBody} alone, so a round that happened to raise a finding took
   * the with-findings path and dropped it silently — leaving "the model never read this as a
   * decline" and "the model accepted the decline and the deterministic re-check overturned it"
   * indistinguishable from outside, which is the same undisclosed-decision harm as #542/#598. Each
   * note is self-contained (it names the claim, the contradicting line and the way to keep the
   * decline), so it reads correctly as its own review-body section with no unresolved-count lead-in
   * above it — that sentence opens with "No new issues in this revision", which a round posting
   * findings must not claim.
   */
  private static List<String> reopenedDeclineNotes(ReviewResult result) {
    return result.previousStatuses().stream()
        .filter(
            status ->
                "unresolved".equalsIgnoreCase(status.status())
                    && RebuttalContradiction.explainsKeptFinding(status.note()))
        .map(status -> MarkdownSafe.prose(status.note().strip()))
        .toList();
  }

  /** {@link #reopenedDeclineNotes} appended to the no-new-findings body's unresolved line. */
  private static void appendReopenedDeclineNotes(StringBuilder sb, ReviewResult result) {
    for (var note : reopenedDeclineNotes(result)) {
      sb.append("\n\n").append(note);
    }
  }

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
   */
  record InlineCommentResult(
      List<Finding> threaded,
      List<Finding> unanchored,
      List<Finding> capSkipped,
      List<Finding> confidenceSkipped,
      int throttled,
      Map<String, Integer> refusals,
      int outsidePullRequest) {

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
  InlineCommentResult postInlineComments(
      String auth,
      String owner,
      String repo,
      int prNumber,
      String commitSha,
      ReviewResult result,
      DiffLineResolver lineResolver) {
    return postInlineComments(
        new CommentTarget(auth, owner, repo, prNumber, commitSha, Optional.empty()),
        result,
        lineResolver);
  }

  InlineCommentResult postInlineComments(
      CommentTarget target, ReviewResult result, DiffLineResolver lineResolver) {
    var threaded = new ArrayList<Finding>();
    var unanchored = new ArrayList<Finding>();
    var capSkipped = new ArrayList<Finding>();
    var confidenceSkipped = new ArrayList<Finding>();
    var outside = 0;
    var throttled = 0;
    var budgetSpent = 0;
    var refusals = new LinkedHashMap<String, Integer>();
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
        var delivery = postFindingComment(target, finding, i + 1, lineResolver);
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
        outside);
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
      basis = java.util.Objects.requireNonNullElse(basis, NO_BASIS);
      provenance = java.util.Objects.requireNonNullElse(provenance, NO_PROVENANCE);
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
      CommentTarget target, Finding finding, int findingId, DiffLineResolver lineResolver) {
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
        () -> postFindingCommentRoutes(target, finding, findingId, lineResolver));
  }

  /** The routes themselves, in preference order. See {@link #postFindingComment}. */
  private Delivery postFindingCommentRoutes(
      CommentTarget target, Finding finding, int findingId, DiffLineResolver lineResolver) {
    var removed = removedCodeLocation(lineResolver, finding);
    if (removed.isPresent()) {
      return postOnRemovedLines(target, finding, findingId, removed.get());
    }
    var line = lineResolver.resolveRightSideLine(finding.file(), finding.line());
    if (line.isEmpty()) {
      Log.debugf(
          "Line for %s:%d is outside the PR diff — filing the finding on the file instead",
          LogSafe.oneLine(finding.file()), finding.line());
      return postFileLevelComment(target, finding, findingId);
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
            includeSuggestion);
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
              false);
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
    return postFileLevelComment(target, finding, findingId);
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
      CommentTarget target, Finding finding, int findingId, DiffLineResolver.RemovedRange removed) {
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
            false);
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
    return postFileLevelComment(target, finding, findingId);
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
  private static String fileLevelLeadIn(Finding finding) {
    return "_Filed on the file: ThrillhouseBot could not open a thread on "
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
  private Delivery postFileLevelComment(CommentTarget target, Finding finding, int findingId) {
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
              target.commitSha(), body, finding.file()));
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
      boolean includeSuggestion) {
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
              startSide));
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
   * Deletes any pending review left by this bot, before the round opens its own: the code treats a
   * second one as something GitHub may turn down ({@link #openPendingReview} then falls back to
   * posting the inline comments one by one), and does not rely on it being turned down. Reuses the
   * reviews already fetched for this run instead of re-listing: no review is created between that
   * fetch and here, so a second {@code listReviews} would only spend extra rate-limit budget. A
   * delete is logged at info and one that fails at warn, each with the pull request and the review,
   * because a pending review that stays is why the round then posts its inline comments one by one.
   * A failure never stops the round or the delete of another pending review.
   */
  void dismissPendingBotReviews(
      String auth,
      String owner,
      String repo,
      int prNumber,
      List<GitHubReviewClient.ReviewResponse> priorReviews) {
    for (var review : priorReviews) {
      // A review from a since-deleted account serializes as user:null.
      if (REVIEW_PENDING.equals(review.state())
          && review.user() != null
          && botIdentity.matches(review.user().login())) {
        deleteStrandedPendingReview(auth, owner, repo, prNumber, review.id());
      }
    }
  }

  private void deleteStrandedPendingReview(
      String auth, String owner, String repo, int prNumber, long reviewId) {
    try {
      reviewClient.deletePendingReview(auth, ACCEPT, owner, repo, prNumber, reviewId);
      Log.infof(
          "Deleted pending review %d that an earlier round left on %s/%s #%d",
          reviewId, owner, repo, prNumber);
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Could not delete pending review %d that an earlier round left on %s/%s #%d — if"
              + " GitHub turns down this round's own pending review because of it, the inline"
              + " comments are posted one by one",
          reviewId,
          owner,
          repo,
          prNumber);
    }
  }

  /**
   * Whether this round will attempt at least one inline comment — the gate before opening a pending
   * review (#1434). Findings on a path the pull request does not change are skipped because {@link
   * #postFindingComment} attempts no route for them (#925).
   */
  private boolean hasInlinePostCandidates(ReviewResult result, DiffLineResolver lineResolver) {
    return config.review().maxReviewComments() > 0
        && result.findings().stream()
            .anyMatch(f -> f.postsInline() && lineResolver.isChangedFile(f.file()));
  }

  /**
   * Opens a pending review for this round, so inline threads can attach before one submit (#1434).
   * A stranded bot pending review was already deleted by {@link #dismissPendingBotReviews}, which
   * the orchestrator runs over the reviews it listed before {@code postReview}. Fails open to the
   * per-comment path when GitHub refuses the shell, or returns one with no node id to attach to.
   */
  private Optional<PendingReview> openPendingReview(
      String auth, String owner, String repo, int prNumber, String commitSha) {
    GitHubReviewClient.ReviewResponse pending;
    try {
      pending = reviewClient.createPendingReview(auth, ACCEPT, owner, repo, prNumber, commitSha);
    } catch (RuntimeException e) {
      Log.infof(
          e,
          "Could not open a pending review on %s/%s #%d — posting inline comments separately",
          owner,
          repo,
          prNumber);
      return Optional.empty();
    }
    if (pending.nodeId() == null || pending.nodeId().isBlank()) {
      Log.warnf(
          "Pending review %d on %s/%s #%d came back without a node id — discarding it and posting"
              + " inline comments separately",
          pending.id(), owner, repo, prNumber);
      discardPendingReview(auth, owner, repo, prNumber, pending.id());
      return Optional.empty();
    }
    return Optional.of(new PendingReview(pending.id(), pending.nodeId()));
  }

  private void discardPendingReview(
      String auth, String owner, String repo, int prNumber, long reviewId) {
    try {
      reviewClient.deletePendingReview(auth, ACCEPT, owner, repo, prNumber, reviewId);
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Could not delete pending review %d on %s/%s #%d — a stranded shell can block the next"
              + " batched round",
          reviewId,
          owner,
          repo,
          prNumber);
    }
  }

  /**
   * Opens one thread: on the round's pending review through GraphQL {@code
   * addPullRequestReviewThread} when the round batches (#1434), otherwise as its own REST review
   * comment.
   */
  private void createThread(
      CommentTarget target, GitHubReviewClient.CreatePullRequestCommentRequest request) {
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
    reviewClient.createPullRequestComment(
        target.auth(), ACCEPT, target.owner(), target.repo(), target.prNumber(), request);
  }

  /** What a batched round submits, and what its fallback lists when the submit fails (#1434). */
  private record BatchedSubmit(
      String body, String event, InlineCommentResult inline, ReviewResult result) {}

  /**
   * Submits the pending review that holds this round's inline threads (#1434).
   *
   * <p>When GitHub refuses the submit, or the submit fails ambiguously (a timeout, a 5xx) and a
   * read of the review shows it still pending, the pending review is discarded first, so a later
   * round is not blocked by GitHub's one-pending limit, and a separate review then lists every
   * finding whose thread went with it, as the no-inline path lists the findings it could not
   * thread. An ambiguous failure after which the review reads as submitted is a success. One whose
   * state cannot be read throws {@link ReviewPostException}, since listing the findings again could
   * duplicate a review that landed.
   *
   * @return whether the pending review, and so its threads, reached the pull request
   */
  private boolean submitPendingReviewWithFallback(
      PostReviewRequest post, PendingReview pending, BatchedSubmit submit) {
    var auth = post.auth();
    var owner = post.owner();
    var repo = post.repo();
    var prNumber = post.prNumber();
    try {
      reviewClient.submitReview(
          auth,
          ACCEPT,
          owner,
          repo,
          prNumber,
          pending.id(),
          new GitHubReviewClient.SubmitReviewRequest(submit.body(), submit.event()));
      return true;
    } catch (RuntimeException e) {
      logReviewRejection(e, owner, repo, prNumber);
      if (!isRefusal(e) && submittedDespite(post, pending, e)) {
        return true;
      }
    }
    Log.warnf(
        "Pending review %d on %s/%s #%d could not be submitted — discarding it and listing its"
            + " findings in a separate review",
        pending.id(), owner, repo, prNumber);
    discardPendingReview(auth, owner, repo, prNumber, pending.id());
    createReviewWithFallback(
        auth,
        owner,
        repo,
        prNumber,
        new GitHubReviewClient.CreateReviewRequest(
            post.commitSha(),
            String.join(
                "\n\n",
                listingBodyParts(
                    submit.inline().threaded(), submit.inline(), submit.result(), post)),
            submit.event(),
            List.of()));
    return false;
  }

  /**
   * After an ambiguous submit failure, whether the review was submitted anyway: GitHub reads it as
   * anything but {@code PENDING}. A read that fails too throws {@link ReviewPostException}.
   */
  private boolean submittedDespite(
      PostReviewRequest post, PendingReview pending, RuntimeException submitFailure) {
    GitHubReviewClient.ReviewResponse review;
    try {
      review =
          reviewClient.getReview(
              post.auth(), ACCEPT, post.owner(), post.repo(), post.prNumber(), pending.id());
    } catch (RuntimeException readFailure) {
      var failure =
          new ReviewPostException(
              "GitHub review submit failed for "
                  + post.owner()
                  + "/"
                  + post.repo()
                  + " #"
                  + post.prNumber()
                  + " and the review's state could not be read",
              submitFailure);
      failure.addSuppressed(readFailure);
      throw failure;
    }
    var landed = review != null && !REVIEW_PENDING.equals(review.state());
    if (landed) {
      Log.infof(
          "Pending review %d on %s/%s #%d reads as %s after the submit failed — treating it as"
              + " submitted",
          pending.id(), post.owner(), post.repo(), post.prNumber(), review.state());
    }
    return landed;
  }

  /** Lead-in for a review body preserved as an issue comment after GitHub refused it (#704). */
  static final String REVIEW_REFUSED_NOTE =
      "⚠️ GitHub refused the review post, so ThrillhouseBot is posting the review as a regular"
          + " comment instead.";

  /**
   * Submits a PR review, falling back to a summary-only review when inline comments are rejected
   * (e.g. stale line numbers after a force-push), and to an issue comment carrying the same body
   * when GitHub definitely refused the review post (#704) — a rejected summary-only review used to
   * discard the whole generation behind a "review could not be completed" notice. Only a
   * response-carrying 4xx counts as a refusal, and every attempt made here must have been one; an
   * ambiguous failure (timeout, connection reset, 5xx) on any attempt may have landed that
   * attempt's review, so it throws {@link ReviewPostException} instead of risking a duplicate — as
   * does a refusal whose comment fallback fails too.
   *
   * <p>Every route here is a route to the <em>same</em> review body, so they are one delivery
   * ({@link GitHubReviewClient#asOneComment}) for exactly the reason a finding's routes are (#729,
   * #741): the dropped-post notice counts content the pull request never received, and a body the
   * comment fallback rescued was received. Ungrouped, a content-creation block — a 403, so a
   * definite refusal — made {@code createReview} remember a loss that the fallback's own {@code
   * carrying} then read back, printing "an earlier reply on this pull request was never posted"
   * above the very comment delivering the body, and counting one lost body twice when neither route
   * landed (#748).
   */
  void createReviewWithFallback(
      String auth,
      String owner,
      String repo,
      int prNumber,
      GitHubReviewClient.CreateReviewRequest req) {
    GitHubReviewClient.asOneComment(
        owner,
        repo,
        prNumber,
        () -> {
          createReviewRoutes(auth, owner, repo, prNumber, req);
          // The routes report through their return or their exception, not through a value.
          return null;
        });
  }

  /** The routes themselves, in preference order. See {@link #createReviewWithFallback}. */
  private void createReviewRoutes(
      String auth,
      String owner,
      String repo,
      int prNumber,
      GitHubReviewClient.CreateReviewRequest req) {
    RuntimeException rejection;
    boolean anyAmbiguous;
    try {
      reviewClient.createReview(auth, ACCEPT, owner, repo, prNumber, req);
      return;
    } catch (RuntimeException e) {
      logReviewRejection(e, owner, repo, prNumber);
      rejection = e;
      anyAmbiguous = !isRefusal(e);
    }
    // CreateReviewRequest's compact constructor normalizes a null comments list to List.of().
    if (!req.comments().isEmpty()) {
      Log.warnf(
          rejection,
          "PR review with inline comments rejected for %s/%s #%d — retrying without comments",
          owner,
          repo,
          prNumber);
      var fallback =
          new GitHubReviewClient.CreateReviewRequest(
              req.commitId(), req.body(), req.event(), List.of());
      try {
        reviewClient.createReview(auth, ACCEPT, owner, repo, prNumber, fallback);
        return;
      } catch (RuntimeException retryFailure) {
        logReviewRejection(retryFailure, owner, repo, prNumber);
        rejection = retryFailure;
        anyAmbiguous |= !isRefusal(retryFailure);
      }
    }
    // The comment fallback fires only when EVERY attempt was a definite refusal — a
    // response-carrying 4xx, where GitHub rejected the request and the review provably does not
    // exist. An ambiguous failure (a timeout, a connection reset, a 5xx) on any attempt is one
    // where that attempt's review may well have landed, so posting the body again would duplicate
    // it while asserting a refusal the code cannot support; those propagate as before.
    if (anyAmbiguous) {
      throw new ReviewPostException(
          "GitHub review rejected for " + owner + "/" + repo + " #" + prNumber, rejection);
    }
    postReviewBodyAsComment(auth, owner, repo, prNumber, req.body(), rejection);
  }

  /**
   * Whether this failure is a definite refusal: it carries GitHub's response and that response is a
   * 4xx, so the request was rejected and the review was not created. False for anything ambiguous —
   * no response at all, or a 5xx — where the write may have landed.
   */
  private static boolean isRefusal(RuntimeException rejection) {
    return webApplicationFailure(rejection)
        .map(WebApplicationException::getResponse)
        .map(jakarta.ws.rs.core.Response::getStatus)
        .filter(status -> status >= 400 && status < 500)
        .isPresent();
  }

  /**
   * Preserves a refused review as an issue comment: the same body, prefixed with a note that GitHub
   * refused the review post. Goes through {@link GitHubCommentClient#createComment}, so the comment
   * gets the same body cap (#487) and paced/backed-off write path (#597/#568) as every other
   * conversation comment. A blank body (a bare first-review APPROVE) is replaced with the
   * clean-review message so the comment still states an outcome.
   */
  private void postReviewBodyAsComment(
      String auth, String owner, String repo, int prNumber, String body, RuntimeException cause) {
    var outcome = body == null || body.isBlank() ? PrSummaryGenerator.ZERO_ISSUES_MESSAGE : body;
    try {
      commentClient.createComment(
          auth,
          ACCEPT,
          owner,
          repo,
          prNumber,
          new GitHubCommentClient.CreateCommentRequest(REVIEW_REFUSED_NOTE + "\n\n" + outcome));
    } catch (RuntimeException commentFailure) {
      var failure =
          new ReviewPostException(
              "GitHub review rejected for "
                  + owner
                  + "/"
                  + repo
                  + " #"
                  + prNumber
                  + " and the comment fallback failed too",
              cause);
      failure.addSuppressed(commentFailure);
      throw failure;
    }
    Log.warnf(
        "GitHub review rejected for %s/%s #%d — the review body was preserved as an issue comment",
        owner, repo, prNumber);
  }

  /**
   * Logs what GitHub actually said when it rejected a review post (#704). The runtime's default
   * exception mapper surfaces the status and nothing else, so without this line a 422 here is
   * undiagnosable after the fact. The body is read through {@link GitHubApiError}, which redacts
   * anything credential-shaped and caps the length before it reaches the log.
   */
  private static void logReviewRejection(
      RuntimeException rejection, String owner, String repo, int prNumber) {
    var diagnostics =
        webApplicationFailure(rejection)
            .flatMap(GitHubApiError::of)
            .map(GitHubApiError::diagnostics)
            .orElse("no HTTP response to read (" + rejection + ")");
    Log.warnf(
        "GitHub rejected the review post for %s/%s #%d: %s", owner, repo, prNumber, diagnostics);
  }

  /** The HTTP-carrying failure in the cause chain, if any — the one whose response can be read. */
  static Optional<WebApplicationException> webApplicationFailure(Throwable rejection) {
    for (Throwable t = rejection; t != null; t = t.getCause()) {
      if (t instanceof WebApplicationException web) {
        return Optional.of(web);
      }
    }
    return Optional.empty();
  }

  /**
   * Resolves the GitHub threads of previous findings the model judged resolved (fix landed) or
   * justified (a reply explains the deferral), so addressed feedback stops cluttering the PR.
   * Best-effort: the review outcome is already posted when this runs.
   *
   * <p>Takes the <em>effective</em> statuses the verdict computed ({@link
   * ReviewResult#previousStatuses}), not the raw model statuses: a decline the re-check overturned
   * is {@code unresolved} here, so its thread is correctly left open rather than resolved on a
   * status the code already rejected (F7).
   *
   * <p>A finding a maintainer cleared with an {@code @thrillhousebot resolved} directive also gets
   * a reply on its thread before the thread closes (#714), so the record of the close sits at the
   * point of the discussion rather than only in a count on a separate comment.
   *
   * <p>An earlier round's finding whose code left the diff ({@code superseded} with the root of its
   * own thread) is resolved too (#1066). Resolving is idempotent: a resolved thread is skipped.
   *
   * @return the visible root comments of addressed threads GitHub would not resolve (#1441)
   */
  List<String> resolveAddressedThreads(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      List<ReviewResponse.Finding> previousFindings,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      List<ReviewResult.PreviousFindingStatus> statuses) {
    var refused = new ArrayList<String>();
    try {
      logEarlierRoundStatuses(req, statuses);
      List<ReviewResult.PreviousFindingStatus> addressed =
          statuses.stream()
              .filter(
                  s ->
                      "resolved".equalsIgnoreCase(s.status())
                          || "justified".equalsIgnoreCase(s.status())
                          || s.closesEarlierRound())
              .toList();
      if (addressed.isEmpty() || inlineComments.isEmpty()) {
        return refused;
      }
      var rootByFinding =
          followUpAnalyzer.matchFindingThreads(previousFindings, inlineComments, botIdentity);
      var threads =
          reviewThreadService.threadsByRootComment(auth, req.owner(), req.repo(), req.prNumber());
      var resolved = 0;
      for (var status : addressed) {
        var rootCommentId = threadRoot(status, rootByFinding);
        ReviewThreadService.ThreadRef thread =
            rootCommentId != null ? threads.get(rootCommentId) : null;
        if (thread == null || thread.resolved()) {
          continue;
        }
        if (clearedByDirective(status)) {
          replyOnClearedThread(auth, req, rootCommentId);
        }
        if (resolveUnlessRefused(auth, req, thread, refused)) {
          resolved++;
        }
      }
      if (resolved > 0) {
        Log.infof(
            "Resolved %d addressed review thread(s) on %s/%s #%d",
            resolved, req.owner(), req.repo(), req.prNumber());
      }
    } catch (RuntimeException e) {
      Log.warn("Failed to resolve addressed review threads (continuing)", e);
    }
    return refused;
  }

  /** Resolves one thread; a refusal is logged with GitHub's reason and costs only that thread. */
  private boolean resolveUnlessRefused(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      ReviewThreadService.ThreadRef thread,
      List<String> refused) {
    var threadId = thread.id();
    try {
      return reviewThreadService.resolve(auth, threadId);
    } catch (GitHubGraphQLException e) {
      if (thread.visibleRootId() != null) {
        refused.add(thread.visibleRootId());
      }
      Log.warnf(
          "GitHub refused to resolve review thread %s on %s/%s #%d: %s%s",
          threadId,
          req.owner(),
          req.repo(),
          req.prNumber(),
          e.refusal(),
          e.isNotPermitted()
              ? " (the App needs " + ReviewThreadService.RESOLVE_PERMISSION + ")"
              : "");
      return false;
    }
  }

  /**
   * Logs, at debug, each status the backstop gave an earlier round's finding and the thread root it
   * carries, ahead of every early return, so a thread left open can be traced to its status or to a
   * missing root (#1066).
   */
  private static void logEarlierRoundStatuses(
      ReviewOrchestrator.ReviewRequest req, List<ReviewResult.PreviousFindingStatus> statuses) {
    for (var status : statuses) {
      if (status.fromEarlierRound()) {
        var finding = status.earlierRound().finding();
        Log.debugf(
            "Earlier-round finding '%s' (%s:%d) on %s/%s #%d: status %s, thread root %s",
            LogSafe.oneLine(finding.title()),
            LogSafe.oneLine(finding.file()),
            finding.line(),
            req.owner(),
            req.repo(),
            req.prNumber(),
            LogSafe.oneLine(status.status()),
            status.earlierRound().threadRootId());
      }
    }
  }

  /**
   * The root comment of {@code status}'s thread, or {@code null}. An earlier round's status names
   * no finding by id: it has only the thread the backstop located by the finding's marker and own
   * content, when it carries one (#958).
   */
  private static Long threadRoot(
      ReviewResult.PreviousFindingStatus status, Map<Integer, Long> rootByFinding) {
    return status.fromEarlierRound()
        ? status.earlierRound().threadRootId()
        : rootByFinding.get(status.id());
  }

  /**
   * Whether this status was closed by a maintainer's clearing directive rather than by a landed fix
   * or a model verdict. Matched on the exact note {@link FollowUpAnalyzer#conversationClearedNote}
   * writes — that rewrite is the only producer of it — so a thread only ever gets the reply below
   * when the directive is what closed it.
   */
  private boolean clearedByDirective(ReviewResult.PreviousFindingStatus status) {
    return FollowUpAnalyzer.conversationClearedNote(botIdentity).equals(status.note());
  }

  /**
   * The reply left on a thread the clearing directive closed. Deterministic prose, not a generated
   * answer: it states exactly what happened, so it cannot overstate or contradict the decision the
   * review already took. The directive is rendered inside a code span, which is precisely the form
   * {@link FollowUpAnalyzer#isClearDirective} treats as documentation rather than a command — a bot
   * comment that reads as a fresh directive is not something a later round should act on.
   */
  static String clearedThreadReply(BotIdentity botIdentity) {
    return "✅ Closed by a maintainer's `@"
        + botIdentity.primaryMention()
        + " resolved` comment on the PR conversation — this finding is no longer tracked as open."
        + " Re-open this thread if that was not intended.";
  }

  /**
   * Posts {@link #clearedThreadReply} into the cleared finding's thread, ahead of resolving it, so
   * the record lands inside the thread rather than after it closes. Swallows its own failures: the
   * reply is disclosure, and losing it must not cost the thread resolution that follows.
   */
  private void replyOnClearedThread(
      String auth, ReviewOrchestrator.ReviewRequest req, long rootCommentId) {
    try {
      reviewClient.replyToReviewComment(
          auth,
          ACCEPT,
          req.owner(),
          req.repo(),
          req.prNumber(),
          rootCommentId,
          new GitHubReviewClient.ReplyToReviewCommentRequest(clearedThreadReply(botIdentity)));
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Failed to reply on cleared thread %d for %s/%s #%d (continuing)",
          rootCommentId,
          req.owner(),
          req.repo(),
          req.prNumber());
    }
  }
}
