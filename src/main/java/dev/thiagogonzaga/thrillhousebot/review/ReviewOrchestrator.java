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

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSessionPersistence;
import dev.thiagogonzaga.thrillhousebot.dashboard.SessionEventBroadcaster;
import dev.thiagogonzaga.thrillhousebot.github.*;
import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import dev.thiagogonzaga.thrillhousebot.notification.ReviewNotifier;
import dev.thiagogonzaga.thrillhousebot.observability.ReviewOutcomeMetrics;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiApiKeyRejectedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiContextWindowExceededException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponseTruncatedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewDimension;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.Throwables;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@ApplicationScoped
public class ReviewOrchestrator {

  private static final String CHECK_STATUS_COMPLETED = "completed";

  private static final String CONCLUSION_FAILURE = "failure";

  private final ThrillhouseConfig config;
  private final GitHubAuthClient authClient;

  private final SessionEventBroadcaster broadcaster;

  private final ReviewSessionPersistence sessionPersistence;

  private final ReviewCiReadings ciReadings;
  private final TicketContextResolver ticketContext;
  private final ReviewLearnings learnings;

  private final CheckRunManager checkRunManager;

  private final ReviewContextLoader contextLoader;

  private final ReviewPromptAssembler promptAssembler;

  private final DiffBudgetPlanner budgetPlanner;

  private final ReviewPublisher reviewPublisher;

  private final VerdictBuilder verdictBuilder;

  private final FindingPipeline findingPipeline;
  private final CitedLocationResolver citedLocationResolver;

  private final ReviewOutcomeMetrics outcomeMetrics;

  private final FindingFeedbackCaptureService findingFeedbackCapture;

  private final ReviewStandDown standDown;

  private final CiHoldRegistry ciHoldRegistry;

  private final ReviewNotifier notifier;

  private final FindingStates findingStates;
  private final OutdatedOutputHider outdatedOutput;

  /**
   * Parameter object for the {@link #review(ReviewRequest)} method.
   *
   * @param owner repository owner login
   * @param repo repository name
   * @param prNumber pull request number
   * @param commitSha HEAD commit SHA
   * @param prTitle PR title
   * @param prDescription PR body as written by the author (may be empty); {@code null} when the
   *     request does not carry it, as for a review a limit held back ({@link DeferredReviews}), and
   *     {@link ReviewContextLoader#resolveMissingPrDetails} then reads it
   * @param baseSha base branch SHA (for comparison)
   * @param defaultBranch repo default branch name
   * @param installationId GitHub App installation ID
   * @param repositoryId GitHub's numeric repository id from the webhook payload; with {@code
   *     installationId} it scopes every stored row of the review (#1220)
   * @param isManualTrigger {@code true} when triggered by a /review command
   * @param baseRef PR base/target branch name, used to resolve required CI checks without an extra
   *     PR fetch; may be empty until {@link ReviewContextLoader#resolveMissingPrDetails} fills it
   * @param forceSummary {@code true} when the PR summary comment must be (re)posted even on a
   *     follow-up review — set by {@code /summary} to regenerate a summary that was deleted from
   *     the PR. Off by every other path, which posts the summary only on the first user-visible
   *     review
   * @param rerunOf public id of the session a restart interrupted that this review runs again
   *     (#1879); {@code null} for every other review
   */
  public record ReviewRequest(
      String owner,
      String repo,
      int prNumber,
      String commitSha,
      String prTitle,
      String prDescription,
      String baseSha,
      String defaultBranch,
      long installationId,
      long repositoryId,
      boolean isManualTrigger,
      String baseRef,
      boolean forceSummary,
      String rerunOf) {

    /**
     * The title and the description are held with their runs of combining marks bounded ({@link
     * CombiningMarks}). Every screen that matches them with a word boundary reads them from here,
     * so none of them has to bound its own copy. Neither is posted back to the pull request; the
     * title shown in a notification and on the dashboard is this one.
     */
    public ReviewRequest {
      prTitle = prTitle == null ? null : CombiningMarks.bounded(prTitle);
      prDescription = prDescription == null ? null : CombiningMarks.bounded(prDescription);
    }

    /** The installation and repository every row this review stores is scoped to. */
    public RepoScope scope() {
      return new RepoScope(installationId, repositoryId);
    }

    /**
     * Starts a request for one pull request, named as GitHub names it: owner, repository, number.
     * Three more components have no default: the installation id, the repository id and the default
     * branch. Each is set by name, so the two ids have no order to get wrong, and {@link
     * Builder#build} refuses a request that leaves one out. Every stored row of the review is
     * scoped by the two ids (#1220), and nothing reads the default branch later for a request that
     * came without it; a caller that does not know it says so with an empty one.
     *
     * <p>Every other component starts as "not known yet": an empty head, title and base, which
     * {@link ReviewContextLoader#resolveMissingPrDetails} fills, a description the request does not
     * carry ({@code null}), an automatic trigger, no forced summary and no interrupted review it
     * runs again.
     */
    public static Builder builder(String owner, String repo, int prNumber) {
      return new Builder(owner, repo, prNumber);
    }

    /**
     * A builder holding every component of this request, for a copy that changes some of them. A
     * component added to the record must be added here too, or a copy carries its default.
     */
    public Builder toBuilder() {
      return new Builder(owner, repo, prNumber)
          .commitSha(commitSha)
          .prTitle(prTitle)
          .prDescription(prDescription)
          .baseSha(baseSha)
          .defaultBranch(defaultBranch)
          .installationId(installationId)
          .repositoryId(repositoryId)
          .manualTrigger(isManualTrigger)
          .baseRef(baseRef)
          .forceSummary(forceSummary)
          .rerunOf(rerunOf);
    }

    /** Builds a {@link ReviewRequest} by component name; see {@link ReviewRequest#builder}. */
    public static final class Builder {
      private final String owner;
      private final String repo;
      private final int prNumber;
      private String commitSha = "";
      private String prTitle = "";
      private String prDescription;
      private String baseSha = "";
      private String defaultBranch;
      private boolean defaultBranchSet;
      private Long installationId;
      private Long repositoryId;
      private boolean manualTrigger;
      private String baseRef = "";
      private boolean forceSummary;
      private String rerunOf;

      private Builder(String owner, String repo, int prNumber) {
        this.owner = owner;
        this.repo = repo;
        this.prNumber = prNumber;
      }

      public Builder commitSha(String commitSha) {
        this.commitSha = commitSha;
        return this;
      }

      public Builder prTitle(String prTitle) {
        this.prTitle = prTitle;
        return this;
      }

      /** Null, the default, when the request does not carry the description. */
      public Builder prDescription(String prDescription) {
        this.prDescription = prDescription;
        return this;
      }

      public Builder baseSha(String baseSha) {
        this.baseSha = baseSha;
        return this;
      }

      public Builder defaultBranch(String defaultBranch) {
        this.defaultBranch = defaultBranch;
        this.defaultBranchSet = true;
        return this;
      }

      public Builder installationId(long installationId) {
        this.installationId = installationId;
        return this;
      }

      public Builder repositoryId(long repositoryId) {
        this.repositoryId = repositoryId;
        return this;
      }

      public Builder manualTrigger(boolean manualTrigger) {
        this.manualTrigger = manualTrigger;
        return this;
      }

      public Builder baseRef(String baseRef) {
        this.baseRef = baseRef;
        return this;
      }

      public Builder forceSummary(boolean forceSummary) {
        this.forceSummary = forceSummary;
        return this;
      }

      /** Null, the default, unless the review runs an interrupted one again. */
      public Builder rerunOf(String rerunOf) {
        this.rerunOf = rerunOf;
        return this;
      }

      /**
       * @throws IllegalStateException when the installation id, the repository id or the default
       *     branch was never set
       */
      public ReviewRequest build() {
        if (installationId == null || repositoryId == null || !defaultBranchSet) {
          throw new IllegalStateException(
              "a review request needs its installation id, its repository id and its default"
                  + " branch");
        }
        return new ReviewRequest(
            owner,
            repo,
            prNumber,
            commitSha,
            prTitle,
            prDescription,
            baseSha,
            defaultBranch,
            installationId,
            repositoryId,
            manualTrigger,
            baseRef,
            forceSummary,
            rerunOf);
      }
    }
  }

  @Inject
  public ReviewOrchestrator(
      ThrillhouseConfig config,
      GitHubAuthClient authClient,
      SessionEventBroadcaster broadcaster,
      ReviewSessionPersistence sessionPersistence,
      ReviewCiReadings ciReadings,
      CheckRunManager checkRunManager,
      ReviewContextLoader contextLoader,
      ReviewPromptAssembler promptAssembler,
      DiffBudgetPlanner budgetPlanner,
      ReviewPublisher reviewPublisher,
      VerdictBuilder verdictBuilder,
      FindingPipeline findingPipeline,
      CitedLocationResolver citedLocationResolver,
      ReviewOutcomeMetrics outcomeMetrics,
      FindingFeedbackCaptureService findingFeedbackCapture,
      ReviewStandDown standDown,
      CiHoldRegistry ciHoldRegistry,
      ReviewNotifier notifier,
      TicketContextResolver ticketContext,
      ReviewLearnings learnings,
      FindingStates findingStates,
      OutdatedOutputHider outdatedOutput) {
    this.outdatedOutput = outdatedOutput;
    this.config = config;
    this.authClient = authClient;
    this.broadcaster = broadcaster;
    this.sessionPersistence = sessionPersistence;
    this.ciReadings = ciReadings;
    this.ticketContext = ticketContext;
    this.learnings = learnings;
    this.checkRunManager = checkRunManager;
    this.contextLoader = contextLoader;
    this.promptAssembler = promptAssembler;
    this.budgetPlanner = budgetPlanner;
    this.reviewPublisher = reviewPublisher;
    this.verdictBuilder = verdictBuilder;
    this.findingPipeline = findingPipeline;
    this.citedLocationResolver = citedLocationResolver;
    this.outcomeMetrics = outcomeMetrics;
    this.findingFeedbackCapture = findingFeedbackCapture;
    this.standDown = standDown;
    this.ciHoldRegistry = ciHoldRegistry;
    this.notifier = notifier;
    this.findingStates = findingStates;
  }

  /**
   * Whether the summary just written stands in for the review: only on a round that moved a
   * finding, or when {@code /summary} asked for it (#1319).
   */
  private static boolean summaryStandsIn(
      ReviewPublisher.SummaryOutcome summary, ReviewRequest req, boolean moved) {
    return summary.standsIn() && (moved || req.forceSummary());
  }

  /** The follow-up delta, or {@code ""} on a round that moved no finding (#1319). */
  private String movedDelta(
      boolean moved,
      ReviewResult result,
      boolean summaryPosted,
      ReviewRequest req,
      ReviewContextLoader.ReviewContext ctx) {
    return moved ? followUpDeltaBestEffort(result, summaryPosted && req.forceSummary(), ctx) : "";
  }

  /** Whether {@code sha} names a commit: a head GitHub or a request left out is null or blank. */
  private static boolean namesCommit(String sha) {
    return sha != null && !sha.isBlank();
  }

  /**
   * Main entry point for reviewing a PR. Called from WebhookEvents for pull_request (opened,
   * synchronize) and /review triggers.
   *
   * @return the head the review was of, when its result was surfaced to GitHub (post-result steps
   *     may still have failed): the commit the request named, or the one read for a request that
   *     named none, such as a manual {@code /review}; blank if none was read. Empty when the review
   *     failed or stood down before posting, so callers must not treat it as a completed review
   *     (e.g. for rate-limit accounting).
   */
  @ActivateRequestContext
  public Optional<String> review(ReviewRequest request) {
    // #1799: one ledger for the whole round. The reads that repeat a server error, the summary
    // write and the review's publication all wait on it, so a round GitHub keeps failing gives up
    // once the budget is spent instead of holding the pull request's slot for every call's backoff.
    return GitHubWriteBudget.within(
        request.owner() + "/" + request.repo() + " #" + request.prNumber(),
        config.github().writeRetryBudget(),
        () -> reviewRound(request));
  }

  /**
   * A request queued without a head, such as a /review, names none until it is read (#1768): the
   * line says so, as ReviewDispatcher's does, instead of ending in an empty sha.
   */
  private static void logStart(ReviewRequest request, boolean namesHead) {
    Log.infof(
        "Starting review for %s/%s #%d (sha: %s)",
        request.owner(),
        request.repo(),
        request.prNumber(),
        namesHead ? request.commitSha() : "(manual)");
  }

  private Optional<String> reviewRound(ReviewRequest request) {
    var startedAt = Instant.now();
    var namesHead = namesCommit(request.commitSha());
    logStart(request, namesHead);
    var repository = request.owner() + "/" + request.repo();
    var auth = authClient.getAuthHeader(request.installationId(), request.repo());

    ReviewSession session =
        ReviewSession.create(
            request.scope(),
            repository,
            request.prNumber(),
            request.prTitle(),
            request.commitSha());
    if (!standDown.mayStart(session, request)) {
      return Optional.empty();
    }
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.started(session));

    var req = request;
    var checkRunId = -1L;
    var resultSurfaced = false;
    var interruptedAfterResult = false;
    var tracked = false;
    var heldOnCi = false;
    try {
      req = contextLoader.resolveMissingPrDetails(auth, request);
      // Assigned first: a session write that fails below still reports the head and title read.
      recordResolved(session, request, req, namesHead);
      // Tracked before the CI gate is read (#825): CI that completes during the model call
      // completes after that read, and its event must still find this pull request so a recheck
      // can be queued behind this run.
      ciHoldRegistry.track(req.owner(), req.repo(), req.prNumber(), req.commitSha());
      tracked = true;

      checkRunId =
          checkRunManager.createCheckRun(
              auth, req.owner(), req.repo(), req.commitSha(), sessionUrl(session));
      // #1879: what a review a restart interrupted had posted, before the earlier rounds are read.
      standDown.settleInterrupted(auth, req);
      final var ciReq = req;
      // With the CI-failure context (#59) or the static-analysis context (#34) on, the early CI
      // reading feeds the prompt, so it starts alongside the context load and is joined before the
      // prompt is assembled; its checks are the ones the gate reads, not a second fetch. With both
      // off, the reading keeps its place beside the model call, so the gate reads CI as late as it
      // did before.
      var ciFuture = ciReadings.readsEarly() ? ciReadings.start(auth, ciReq) : null;
      broadcastPhase(session, SessionEventBroadcaster.SessionEvent.Phase.CONTEXT);
      var ctx = contextLoader.load(auth, req, session);
      var priorReviews = ctx.priorReviews();
      var previousFindings = ctx.previousFindingsList();
      var inlineComments = ctx.inlineComments();
      var inlineCommentsRead = ctx.inlineCommentsRead();
      var lineResolver = ctx.lineResolver();
      var earlyReading = ciFuture == null ? null : ciFuture.join();
      var ciFailures = ciReadings.failuresIn(auth, req, earlyReading);
      var staticFindings = ciReadings.staticFindingsIn(auth, req, earlyReading, ctx);
      // #58: the linked issues' text, read-only and best-effort; "" when the feature is off.
      var linked =
          ticketContext.resolve(
              auth,
              req.owner(),
              req.repo(),
              req.prNumber(),
              req.prDescription(),
              req.installationId());
      var linkedIssues = linked.section();

      // #38: what maintainers taught the review on earlier pull requests, bounded and relevant to
      // the files this one changes; blank when the feature is off.
      var learned = recallLearnings(req, ctx);
      // Bound the one prompt section that grows every round before anything is sized or sent, so
      // the plan's overhead estimate and the text the calls actually carry are the same (#583).
      var promptInputs =
          budgetPlanner.boundPreviousFindings(
              promptAssembler.assemble(
                  ctx,
                  req,
                  new ReviewPromptAssembler.TrailingContext(
                      ciFailures, staticFindings, linked, learned.section())));
      var plan = budgetPlanner.plan(ctx.reviewableFiles(), promptInputs);

      if (ciFuture == null) {
        ciFuture = ciReadings.start(auth, ciReq);
      }

      // #650/#475: one evidence round for the whole review, so the batches share its fetch budget,
      // its file cache, and the single character budget every attached note is charged to. The
      // findings' evidence reads only files this pull request changes; the summary reads at most a
      // few more, the ones the description cites as already meeting a linked-issue criterion.
      var evidence =
          ReviewEvidence.forReview(
                  citedLocationResolver,
                  auth,
                  req.owner(),
                  req.repo(),
                  req.commitSha(),
                  ctx,
                  ciFailures)
              .withLearnings(learned.selected());
      broadcastPhase(session, SessionEventBroadcaster.SessionEvent.Phase.REVIEW);
      var reviewed = findingPipeline.run(session, promptInputs, ctx, plan, lineResolver, evidence);

      var earlyCi = ciFuture.join();
      CiStatusEvaluator.CiEvaluation ciEvaluation = ciReadings.rereadIfHeld(auth, ciReq, earlyCi);
      var renderedCiFailures =
          ciReadings.refreshFailures(auth, ciReq, ciFailures, earlyCi, ciEvaluation);
      // The round is stored with what its calls judged of each criterion of the one linked issue,
      // under the issue's key, the criterion's text as the issue lists it now and this head: the
      // record the rounds on this head build the criteria lines from (LinkedIssueRecords).
      var aiResponse =
          floorOnRefreshedCi(
                  session, reviewed, ciFailures, renderedCiFailures, ctx.reviewableFiles())
              .withLinkedIssueCriteria(
                  LinkedIssueRecords.ofRound(
                      evidence.criterionVerdicts().all(), linkedIssues, req.commitSha()));

      var ciCitations = CiFailureCitations.parse(renderedCiFailures, ctx.reviewableFiles());
      // #1701: the PR text the loader listed the older findings from, which the verdict lists
      // them from again.
      var prText = PromptSections.prContext(req.prTitle(), req.prDescription());
      // #1074: the description findings the summary names must quote or paraphrase this text.
      var result =
          verdictBuilder.build(
              ctx,
              aiResponse,
              ciEvaluation,
              plan,
              new VerdictBuilder.RoundSources(
                  prText + "\n" + linkedIssues,
                  ciCitations,
                  // #1148: the description alone, never the issue text, is read for citations.
                  new VerdictBuilder.LinkedIssueContext(
                      linkedIssues,
                      BaseCodeCitations.of(
                          req.prDescription(), ctx.files(), evidence.citedLocations()),
                      // #1200: the calls are done, so every batch's verdicts are in.
                      evidence.criterionVerdicts().all(),
                      req.commitSha()),
                  new VerdictBuilder.CheckedInputs(
                      config.review().verifierEnabled(),
                      config.review().dimensionRoutingEnabled(),
                      learned.selected().size(),
                      !staticFindings.isBlank(),
                      !ciFailures.isBlank()),
                  // #1452: the summary footer's dashboard session link and reviewed commit.
                  sessionUrl(session),
                  req.commitSha(),
                  prText,
                  contextSources(req, ctx, plan, linkedIssues, learned)));

      String conclusion = result.checkRunConclusion();
      String checkTitle = verdictBuilder.checkTitle(result);
      String checkSummary = verdictBuilder.checkSummary(result, inlineCommentsRead);
      // #704/#1021: the model call can run for minutes. A push landing in that window supersedes
      // this run (the dispatcher already queued a coalesced run for the new head), and a label
      // added meanwhile — Dependabot labels a pull request a second or two after opening it — can
      // make a label gate reject it. Both are honoured just before the first write, instead of
      // posting a review — and resolving inline comments — that no longer applies.
      var stoodDown =
          standDown.beforeFirstWrite(
              new PrePublishGuard.Review(
                  auth, req, checkRunId, sessionUrl(session), ctx, aiResponse, result));
      if (stoodDown.isPresent()) {
        closeStoodDownSession(session, stoodDown.get());
        return Optional.empty();
      }

      broadcastPhase(session, SessionEventBroadcaster.SessionEvent.Phase.PUBLISH);
      // #1879: stored before anything of it is posted, for the next review should this one stop.
      findingPipeline.persistAiResponse(session, result.recordedResponse(aiResponse));
      standDown.keepResult(session);
      // #1319: a round that raised nothing new and moved no stored status re-posts neither the
      // summary nor the delta; the summary may still be edited in place, which notifies nobody.
      var findingRound = findingStates.prepare(req, ctx, result);
      var moved = findingRound.moved(result);
      ManifestThreads.PostedThreads postedThreads;
      try {
        var summary = publishSummaryBestEffort(auth, req, result, ctx);
        boolean summaryPosted = summaryStandsIn(summary, req, moved);
        // The optional delta enriches the review, never a second notification beside it.
        var followUpDelta = movedDelta(moved, result, summaryPosted, req, ctx);
        reviewPublisher.dismissPendingBotReviews(
            auth, req.owner(), req.repo(), req.prNumber(), priorReviews);
        // summaryPosted gates the redundant-review skips: a failed summary post leaves review
        // posting enabled.
        var showEvidence = config.review().showEvidence();
        postedThreads =
            reviewPublisher.postReview(
                ReviewPublisher.PostReviewRequest.builder(req.owner(), req.repo(), req.prNumber())
                    .auth(auth)
                    .commitSha(req.commitSha())
                    .result(result)
                    .lineResolver(lineResolver)
                    .summaryPosted(summaryPosted)
                    .previousFindings(previousFindings)
                    .followUpDeltaSection(followUpDelta)
                    .priorReviews(priorReviews)
                    .basis(
                        showEvidence
                            ? finding ->
                                evidence
                                    .basis()
                                    .render(finding, ctx.pathInstructions(), ciCitations)
                            : finding -> "")
                    .summaryListsDoubleCheck(summary.listsDoubleCheck())
                    .inlineComments(inlineCommentsRead)
                    // The cue is the Basis block's companion: off with it, and only what it lacks.
                    .provenance(
                        showEvidence
                            ? finding ->
                                evidence
                                    .basis()
                                    .provenance(finding, linkedIssues, ctx.reviewLanguage())
                            : finding -> "")
                    .priorReviewsRead(ctx.priorReviewsRead())
                    .summaryNotUpdated(summary.writeFailed())
                    .build());
      } finally {
        // The summary comment the publisher kept for this round is the round's own until the
        // review has posted. However this part ends, an Error included, nothing keeps it after.
        reviewPublisher.roundEnded(req.owner(), req.repo(), req.prNumber());
      }

      resultSurfaced = true;
      interruptedAfterResult = Thread.interrupted();
      final var doneReq = req;
      standDown.published(doneReq);
      final var concludedCheckRunId = checkRunId;
      heldOnCi = holdVerdictOnCi(doneReq, session, concludedCheckRunId, result);
      runPostResultStep(
          doneReq,
          "conclude the check run",
          () ->
              checkRunManager.updateCheckRun(
                  new CheckRunManager.CheckRunUpdate(
                      auth,
                      doneReq.owner(),
                      doneReq.repo(),
                      concludedCheckRunId,
                      CHECK_STATUS_COMPLETED,
                      conclusion,
                      checkTitle,
                      checkSummary,
                      sessionUrl(session))));
      // A step that fails whole settles nothing about the threads, so nothing is held back.
      var threads = new AtomicReference<>(AddressedThreads.Outcome.NONE);
      runPostResultStep(
          doneReq,
          "resolve addressed threads",
          () ->
              threads.set(
                  reviewPublisher.resolveAddressedThreads(
                      auth,
                      doneReq,
                      new AddressedThreads.Closes(
                          previousFindings,
                          inlineCommentsRead,
                          result.previousStatuses(),
                          findingRound.update().threads(),
                          AddressedThreads.withoutDiff(ctx.files())))));
      runPostResultStep(
          doneReq,
          "hide outdated bot output",
          () ->
              outdatedOutput.hide(
                  auth,
                  doneReq,
                  startedAt,
                  threads.get().refusedRoots(),
                  result.openPreviousFindings()));
      runPostResultStep(
          doneReq,
          "capture finding feedback",
          () ->
              findingFeedbackCapture.captureOnPriorFindings(
                  auth,
                  doneReq.scope(),
                  doneReq.owner(),
                  doneReq.repo(),
                  doneReq.prNumber(),
                  inlineComments));
      if (learnings.enabled()) {
        runPostResultStep(
            doneReq,
            "capture review learnings",
            () ->
                learnings.captureSurvivingDeclines(
                    new ReviewLearnings.DeclineCapture(
                        auth,
                        doneReq.scope(),
                        doneReq.owner(),
                        doneReq.repo(),
                        doneReq.prNumber(),
                        previousFindings,
                        result.previousStatuses(),
                        inlineComments,
                        ctx.conversationComments(),
                        ctx.verifiedWriters(),
                        () -> VerdictBuilder.reviewedCode(ctx, plan))));
      }
      runPostResultStep(
          doneReq,
          "apply labels",
          () -> reviewPublisher.applyLabels(auth, doneReq, result, aiResponse, ctx));
      runPostResultStep(
          doneReq,
          "record the findings' states",
          () -> findingStates.save(findingRound.afterThreads(threads.get().unresolvedKeys())));
      runPostResultStep(
          doneReq,
          "complete the session",
          () -> {
            // #1066, #1409: the round is stored with its final statuses and the earlier rounds'
            // findings it closed, so the next round's replay no longer carries a finding the code
            // closed here and does not close or name it again.
            findingPipeline.persistAiResponse(session, result.recordedResponse(aiResponse));
            // Persist first: a failed write must skip the broadcast so persisted and live
            // dashboard state stay consistent.
            applyReviewResult(session, result);
            broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.completed(session));
          });
      // #73: the verdict is final for this run once it is on the pull request. A superseded run
      // returned above without reaching here, and a verdict held on CI is announced now, not again
      // when CiHoldRevisit posts the approval.
      var openFindings =
          ManifestThreads.openFindingsWhenAsked(
              result,
              postedThreads,
              BlockingStrictness.orBalanced(config.review().blockingStrictness()),
              verdictBuilder.carriedThread(inlineCommentsRead));
      runPostResultStep(
          doneReq,
          "send the outcome notification",
          () -> notifier.reviewCompleted(doneReq, sessionUrl(session), result, openFindings));

      Log.infof(
          "Review complete for %s/%s #%d: %d findings, state=%s",
          req.owner(), req.repo(), req.prNumber(), result.totalFindings(), result.reviewState());
    } catch (RuntimeException e) {
      if (resultSurfaced) {
        Log.warnf(
            e,
            "Review for %s/%s #%d was posted, but a post-result step failed",
            req.owner(),
            req.repo(),
            req.prNumber());
      } else {
        endUnpublishedRun(auth, req, session, checkRunId, e);
      }
    } finally {
      if (interruptedAfterResult) {
        Thread.currentThread().interrupt();
      }
      // Every outcome but a CI hold — a verdict with findings, a failure, a superseded run — is
      // final for this head, so a CI completion for it has nothing to revisit. A run that failed
      // before it tracked its head leaves whatever the pull request held alone.
      if (tracked && !heldOnCi) {
        ciHoldRegistry.release(req.owner(), req.repo(), req.prNumber());
      }
    }
    return headReviewed(resultSurfaced, req);
  }

  /**
   * Keeps on the session the title and head a request that named none was given ({@link
   * ReviewContextLoader#resolveMissingPrDetails}), and logs a head read for a request that named
   * none.
   */
  private void recordResolved(
      ReviewSession session, ReviewRequest request, ReviewRequest resolved, boolean namesHead) {
    if (resolved != request) {
      applySessionState(
          session,
          s -> {
            s.setPrTitle(resolved.prTitle());
            s.setCommitSha(resolved.commitSha());
          });
    }
    if (!namesHead && namesCommit(resolved.commitSha())) {
      Log.infof(
          "Reviewing %s/%s #%d at its head %s",
          resolved.owner(), resolved.repo(), resolved.prNumber(), resolved.commitSha());
    }
  }

  /**
   * The head a posted review was of. A request that names no head has had one read by the time its
   * review is posted, blank at worst, so the head is never null.
   */
  private static Optional<String> headReviewed(boolean resultSurfaced, ReviewRequest req) {
    return resultSurfaced ? Optional.of(req.commitSha()) : Optional.empty();
  }

  /** Tells the dashboard's live activity page which step the review is on (#66). */
  private void broadcastPhase(
      ReviewSession session, SessionEventBroadcaster.SessionEvent.Phase phase) {
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.phase(session, phase));
  }

  /** The exact bounded recall used by both the prompt and the deterministic decline check. */
  private ReviewLearnings.Recall recallLearnings(
      ReviewRequest req, ReviewContextLoader.ReviewContext ctx) {
    return learnings.enabled()
        ? learnings.recall(
            req.scope(),
            req.owner(),
            req.repo(),
            ctx.reviewableFiles().stream().map(GitHubPullRequestClient.FileDiff::filename).toList())
        : ReviewLearnings.Recall.EMPTY;
  }

  /**
   * Records the verdict when the strict CI gate was all that kept it from APPROVE (#825), so the CI
   * completion for this head can post the approval without another review.
   *
   * @return whether the verdict was held
   */
  private boolean holdVerdictOnCi(
      ReviewRequest req, ReviewSession session, long checkRunId, ReviewResult result) {
    if (!result.heldOnCiOnly()) {
      return false;
    }
    ciHoldRegistry.hold(
        req.owner(),
        req.repo(),
        req.prNumber(),
        new CiHoldRegistry.HeldVerdict(
            req.commitSha(),
            req.baseRef(),
            checkRunId,
            sessionUrl(session),
            req.isManualTrigger(),
            ReviewConfidence.apartFromCi(
                result,
                PrSummaryGenerator.currentState(
                        result, BlockingStrictness.orBalanced(config.review().blockingStrictness()))
                    .result()),
            result.checkRunSettings()));
    Log.infof(
        "Holding the approval of %s/%s #%d on CI for %s — re-evaluated when its checks complete",
        req.owner(), req.repo(), req.prNumber(), req.commitSha());
    return true;
  }

  /**
   * Closes out the session of a run that stood down before its first write ({@link
   * ReviewStandDown}). Nothing is posted for it, and the stand-down already handed a superseded
   * run's findings to its replacement. Records {@code superseded} or {@code skipped} rather than a
   * failure (#1372). Visible for tests.
   */
  void closeStoodDownSession(ReviewSession session, PrePublishGuard.StandDown stoodDown) {
    var superseded = stoodDown.reason() == ReviewSkipReason.HEAD_MOVED;
    var elapsedMs = session.elapsedMs();
    try {
      applySessionState(
          session,
          s -> {
            s.setStatus(
                superseded ? ReviewSession.STATUS_SUPERSEDED : ReviewSession.STATUS_SKIPPED);
            s.setFailureCategory(superseded ? FailureCategory.SUPERSEDED : null);
            s.setDegradedReasons(List.of());
            s.setErrorMessage(stoodDown.sessionError());
            s.setDurationMs(elapsedMs);
            if (session.getAiResponseJson() != null) {
              s.setAiResponseJson(session.getAiResponseJson());
            }
          });
    } catch (RuntimeException persistenceError) {
      Log.warnf(
          persistenceError, "Failed to persist %s review session %d", stoodDown.kind(), session.id);
    }
    if (superseded) {
      outcomeMetrics.recordSuperseded();
      broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.superseded(session));
    } else {
      outcomeMetrics.recordSkipped(null);
      broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.skipped(session));
    }
  }

  /**
   * Ends a run that stopped before its result reached the pull request: a head that moved while the
   * context loaded supersedes it quietly (#1412), anything else is a failure. Either way the
   * interrupt flag is cleared while the end is recorded. A review the shutdown drain interrupts
   * still has the flag set, and the GitHub calls that record its end would fail on it, leaving the
   * check run in progress. The flag is set again afterwards so the worker sees it.
   */
  private void endUnpublishedRun(
      String auth, ReviewRequest req, ReviewSession session, long checkRunId, RuntimeException e) {
    var interrupted = Thread.interrupted();
    try {
      var moved = ReviewContextLoader.headMovedException(e);
      if (moved.isPresent()) {
        closeSupersededWhileLoading(auth, req, session, checkRunId, moved.get().currentHead());
      } else {
        handleReviewFailure(auth, req, session, checkRunId, interrupted ? stoppedByShutdown(e) : e);
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * The failure of a run the shutdown drain interrupted, saying so (#1879). A call that was cut off
   * or gave up its next attempt can end the run with its own error, a refused GitHub call for one,
   * and the session would then not be one the next start runs again. {@code e} stays in the chain,
   * so a cause {@link FailureCategory#of} ranks higher still names the failure.
   */
  private static RuntimeException stoppedByShutdown(RuntimeException e) {
    var stopped = new InterruptedException("Review interrupted by the bot's shutdown");
    stopped.initCause(e);
    return new IllegalStateException(stopped.getMessage(), stopped);
  }

  /**
   * Closes out a run whose head moved while its context loaded (#1412, #1372). A push superseded it
   * and the dispatcher already queued the review of the new head, so this is not a failure: nothing
   * is posted, the outcome is recorded as {@code superseded}, and the check run is concluded as
   * skipped. The session row carries its elapsed time as {@code durationMs} (#1417). Visible for
   * tests.
   */
  void closeSupersededWhileLoading(
      String auth, ReviewRequest req, ReviewSession session, long checkRunId, String freshHead) {
    var stoodDown =
        standDown.supersededWhileLoading(auth, req, checkRunId, sessionUrl(session), freshHead);
    var elapsedMs = session.elapsedMs();
    try {
      applySessionState(
          session,
          s -> {
            s.setStatus(ReviewSession.STATUS_SUPERSEDED);
            s.setFailureCategory(FailureCategory.SUPERSEDED);
            s.setDegradedReasons(List.of());
            s.setErrorMessage(stoodDown.sessionError());
            s.setDurationMs(elapsedMs);
          });
    } catch (RuntimeException persistenceError) {
      Log.warnf(
          persistenceError, "Failed to persist %s review session %d", stoodDown.kind(), session.id);
    }
    outcomeMetrics.recordSuperseded();
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.superseded(session));
  }

  /**
   * Posts or edits the PR summary comment, swallowing any failure: it is enrichment, not the review
   * itself, so a transient failure here must not abort before {@code postReview} and surface a hard
   * FAILED check for a review that would otherwise post.
   *
   * @return what the write left on the pull request (see {@link ReviewPublisher.SummaryOutcome});
   *     {@link ReviewPublisher.SummaryOutcome#FAILED} on a swallowed failure, so neither the
   *     summary-only review skip nor the review body relies on a summary that is not on the PR, and
   *     the review says the summary comment could not be updated for this head (#1799)
   */
  private ReviewPublisher.SummaryOutcome publishSummaryBestEffort(
      String auth, ReviewRequest req, ReviewResult result, ReviewContextLoader.ReviewContext ctx) {
    try {
      return reviewPublisher.publishSummary(
          auth,
          req,
          result,
          ctx.lineResolver(),
          ctx.previousFindingsList(),
          ctx.inlineCommentsRead());
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Failed to post the PR summary comment for %s/%s #%d — continuing to post the review",
          req.owner(),
          req.repo(),
          req.prNumber());
      return ReviewPublisher.SummaryOutcome.FAILED;
    }
  }

  /** Optional delta rendering cannot suppress the review if enrichment fails. */
  private String followUpDeltaBestEffort(
      ReviewResult result, boolean summaryCommandPosted, ReviewContextLoader.ReviewContext ctx) {
    try {
      return reviewPublisher.followUpDeltaSection(
          result, summaryCommandPosted, ctx.previousFindingsList(), ctx.lineResolver());
    } catch (RuntimeException e) {
      Log.warn("Failed to render the follow-up delta — continuing with the review outcome", e);
      return "";
    }
  }

  /**
   * {@code reviewed} with the established-evidence confidence floor applied once more, over the CI
   * section refreshed after the model call (#1092, #952). The verifier floored the findings that
   * cite a check the review-start reading saw failing; a finding citing a check that failed while
   * the review ran is lifted from low to medium confidence here, and the round is persisted again,
   * since later rounds read it from the stored response. A failing test is cited by name or by an
   * assertion of its body in {@code files} the finding quotes. Unchanged when the section was not
   * refreshed or no finding cites what it added.
   */
  private ReviewResponse floorOnRefreshedCi(
      ReviewSession session,
      ReviewResponse reviewed,
      String section,
      String refreshed,
      List<GitHubPullRequestClient.FileDiff> files) {
    if (refreshed.equals(section)) {
      return reviewed;
    }
    var floored =
        FindingVerificationService.floorCiCitedConfidence(
            reviewed, CiFailureCitations.parse(refreshed, files));
    if (floored != reviewed) {
      findingPipeline.persistAiResponse(session, floored);
    }
    return floored;
  }

  /**
   * Runs one post-result step in isolation. Once the review and its comments are on the PR the
   * remaining work — check-run conclusion, thread resolution, labels, session completion,
   * completion broadcast — is best-effort: a failure in one step is logged and the others still
   * run, so a hiccup can't leave the session stuck IN_PROGRESS or swallow the completion broadcast.
   * The review is already surfaced, so none of these failures should flip it to FAILED. The
   * interrupt flag a shutdown drain may have set is cleared while the step runs, so the GitHub
   * calls that record the review's end do not fail on it, and set again when the step ends. A drain
   * that interrupts while a step is in flight fails that step's call; the step then runs once more
   * with the flag cleared, so the check run is still concluded, and the flag is set again after it.
   */
  private void runPostResultStep(ReviewRequest req, String step, Runnable action) {
    var interrupted = Thread.interrupted();
    try {
      var failure = attempt(action);
      if (failure != null && interruptedDuring(failure)) {
        interrupted = true;
        failure = attempt(action);
      }
      if (failure != null) {
        Log.warnf(
            failure,
            "Review for %s/%s #%d was posted, but post-result step '%s' failed",
            req.owner(),
            req.repo(),
            req.prNumber(),
            step);
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static RuntimeException attempt(Runnable action) {
    try {
      action.run();
      return null;
    } catch (RuntimeException e) {
      return e;
    }
  }

  /**
   * True when the shutdown drain's interrupt reached a step while it ran: the flag is set, or a
   * blocking call that saw it cleared the flag and threw {@link InterruptedException}, which the
   * failure carries as its cause. Reading the flag clears it, so the step can run once more.
   */
  static boolean interruptedDuring(Throwable failure) {
    var flagged = Thread.interrupted();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof InterruptedException) {
        return true;
      }
    }
    return flagged;
  }

  /**
   * Public dashboard deep-link for a review session, used in check runs, the summary footer and the
   * outcome notifications. Built from the session's random public id — never the guessable
   * sequential id. Sessions without one (pre-migration rows) link to the sessions list instead.
   *
   * <p>{@code null}, so that no link is posted, while {@code DASHBOARD_URL} names no host or a
   * loopback or unspecified one ({@link DashboardHost}): the built-in default {@code
   * http://localhost:8080} is reachable by no reader of the pull request (#1666).
   */
  String sessionUrl(ReviewSession session) {
    if (config.dashboard() == null) {
      return null;
    }
    var base = config.dashboard().url();
    if (base == null || base.isBlank() || !DashboardHost.isReachable(base.strip())) {
      return null;
    }
    base = base.strip();
    if (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    var publicId = session.getPublicId();
    if (publicId == null || publicId.isBlank()) {
      return base + "/dashboard/sessions/";
    }
    return base + "/session/" + publicId;
  }

  /** What the summary's context-sources footer lists of this round (#1451). */
  private ContextSourcesFooter.ContextSources contextSources(
      ReviewRequest req,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan,
      String linkedIssues,
      ReviewLearnings.Recall learned) {
    var routingEnabled = config.review().dimensionRoutingEnabled();
    var totalDimensions = ReviewDimension.ALL.size();
    var activeDimensions =
        routingEnabled
            ? ReviewDimensionRouter.routeFiles(ctx.reviewableFiles()).dimensions().size()
            : totalDimensions;
    var modelName = plan.modelName().orElse(budgetPlanner.activeModelName());
    return new ContextSourcesFooter.ContextSources(
        req.isManualTrigger(),
        routingEnabled,
        activeDimensions,
        totalDimensions,
        modelName,
        plan.batches().size(),
        TicketContextResolver.linkedKeys(linkedIssues),
        learned.selected().size(),
        verdictBuilder.ciGatingMode());
  }

  /**
   * Handles a review failure: updates the check run, posts an error comment, and updates the
   * session. A failure caused by the model's response-length cap (anywhere in the cause chain) gets
   * truncation-specific copy on both surfaces (#500 scope B): the cap is named and the {@code
   * max-output-tokens} knob pointed at, because the generic notice's bare {@code /review} retry
   * advice is knowably futile for a deterministic truncation — and the FAILED check run carries the
   * same explanation instead of a bare conclusion.
   */
  void handleReviewFailure(
      String auth, ReviewRequest req, ReviewSession session, long checkRunId, RuntimeException e) {
    Log.errorf(e, "Review failed for %s/%s #%d", req.owner(), req.repo(), req.prNumber());
    var category = FailureCategory.of(e);
    var truncation = AiResponseTruncatedException.findIn(e);
    var contextWindow = AiContextWindowExceededException.findIn(e);

    String checkTitle = null;
    String checkSummary = null;
    if (truncation.isPresent()) {
      checkTitle = CheckRunManager.TRUNCATION_CHECK_TITLE;
      checkSummary = CheckRunManager.truncationCheckSummary(truncation.get().report());
    } else if (contextWindow.isPresent()) {
      checkTitle = CheckRunManager.CONTEXT_WINDOW_CHECK_TITLE;
      checkSummary = CheckRunManager.contextWindowCheckSummary();
    } else if (isGitHubThrottle(e)) {
      checkTitle = CheckRunManager.GITHUB_RATE_LIMIT_CHECK_TITLE;
      checkSummary = CheckRunManager.githubRateLimitCheckSummary();
    }

    if (checkRunId > 0) {
      try {
        checkRunManager.updateCheckRun(
            new CheckRunManager.CheckRunUpdate(
                auth,
                req.owner(),
                req.repo(),
                checkRunId,
                CHECK_STATUS_COMPLETED,
                CONCLUSION_FAILURE,
                checkTitle,
                checkSummary,
                sessionUrl(session)));
      } catch (RuntimeException checkRunError) {
        Log.warnf(checkRunError, "Failed to mark check run %d as failed", checkRunId);
      }
    }

    if (truncation.isPresent()) {
      reviewPublisher.postTruncationFailureNotice(
          auth,
          req.owner(),
          req.repo(),
          req.prNumber(),
          truncation.get().report().failureExplanation());
    } else if (contextWindow.isPresent()) {
      reviewPublisher.postContextWindowFailureNotice(auth, req.owner(), req.repo(), req.prNumber());
    } else {
      // #1879: the next review reads what an interrupted one posted, so none of it is left by hand.
      var threadsLeft =
          category == FailureCategory.INTERRUPTED_SHUTDOWN
              ? 0
              : ReviewPostException.threadsLeftIn(e);
      reviewPublisher.postFailureNotice(auth, req.owner(), req.repo(), req.prNumber(), threadsLeft);
    }

    try {
      applyReviewFailure(session, category, failureReason(e));
    } catch (RuntimeException persistenceError) {
      Log.warnf(persistenceError, "Failed to persist failed review session %d", session.id);
    }
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.failed(session));
    notifier.reviewFailed(req, sessionUrl(session), e);
  }

  /**
   * The session's failure reason: the failure's message, cut at 200 characters. A rejected API key
   * is named however deep the review wrapped it (#1329).
   */
  static String failureReason(RuntimeException e) {
    var rejection = AiApiKeyRejectedException.findIn(e);
    var reason = rejection.isPresent() ? rejection.get().getMessage() : e.getMessage();
    return reason != null ? reason.substring(0, Math.min(reason.length(), 200)) : "Unknown error";
  }

  /**
   * Whether GitHub's rate limit is what ended the review: a throttled call that its retries could
   * not get past, anywhere in the failure's cause chain (#25).
   */
  static boolean isGitHubThrottle(RuntimeException e) {
    return Throwables.findCause(e, WebApplicationException.class)
        .flatMap(GitHubApiError::of)
        .filter(GitHubApiError::isThrottled)
        .isPresent();
  }

  /** Applies review completion fields to the in-memory session and persisted entity together. */
  void applyReviewResult(ReviewSession session, ReviewResult result) {
    var elapsedMs = session.elapsedMs();
    var degradedReasons = result.degradedReasons();
    var status = result.terminalOutcome().wireName();
    applySessionState(
        session,
        s -> {
          s.setStatus(status);
          s.setFailureCategory((String) null);
          s.setDegradedReasons(degradedReasons);
          // #1417: a model call that failed and was retried is counted on the row, not left as its
          // error on a review that completed.
          s.setErrorMessage(null);
          s.setDurationMs(elapsedMs);
          s.setCriticalFindings(result.criticalCount());
          s.setHighFindings(result.highCount());
          s.setMediumFindings(result.mediumCount());
          s.setLowFindings(result.lowCount());
          if (session.getAiResponseJson() != null) {
            s.setAiResponseJson(session.getAiResponseJson());
          }
        });
    if (degradedReasons.isEmpty()) {
      outcomeMetrics.recordCompleted();
    } else {
      outcomeMetrics.recordCompletedDegraded(degradedReasons);
    }
  }

  /**
   * Applies failure fields to the in-memory session and persisted entity together, carrying the
   * model's response with them when the run got far enough to have one.
   *
   * <p>#624: a review that dies while publishing has already paid for every model call it made, and
   * the response was written to the database only on the success path — so the one failure mode
   * where the findings are still worth something was the one that discarded them. Persisting it
   * here leaves the finished work on the session and on its dashboard page instead of only in a log
   * line. It stays out of the follow-up history either way: {@code findPreviousAiResponseJson} and
   * {@code findAllPriorAiResponseJsons} both select on completed statuses only, so a failed round
   * cannot make the next one treat findings it never posted as already raised.
   */
  void applyReviewFailure(ReviewSession session, FailureCategory category, String errorMessage) {
    var resolvedCategory = category == null ? FailureCategory.INTERNAL : category;
    var elapsedMs = session.elapsedMs();
    applySessionState(
        session,
        s -> {
          s.setStatus(ReviewSession.STATUS_FAILED);
          s.setFailureCategory(resolvedCategory);
          s.setDegradedReasons(List.of());
          s.setErrorMessage(errorMessage);
          s.setDurationMs(elapsedMs);
          if (session.getAiResponseJson() != null) {
            s.setAiResponseJson(session.getAiResponseJson());
          }
        });
    outcomeMetrics.recordFailed(resolvedCategory);
  }

  private void applySessionState(ReviewSession session, Consumer<ReviewSession> mutator) {
    mutator.accept(session);
    sessionPersistence.update(session.id, mutator);
  }
}
