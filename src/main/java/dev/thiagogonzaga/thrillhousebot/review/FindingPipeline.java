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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ReviewExecutorProducer;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponseTruncatedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewService;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrReviewPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenSpendCeilingExceededException;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncatedResponseSalvager;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * The post-AI finding chain: validate quotes, dedupe, verify against the diff, calibrate the graded
 * fields, drop already-replied duplicates, backfill missing content anchors, and persist the
 * response. Extracted from {@code ReviewOrchestrator}; the ordering is preserved verbatim — quote
 * validation runs before dedupe so a merged finding cannot inherit a phantom quote while a verbatim
 * sibling is discarded. The checks against the call's own material, up to and including the
 * verifier, are {@link FindingScreen}'s; this class runs the calls and everything after them.
 */
@ApplicationScoped
public class FindingPipeline {

  /**
   * The empty-batch warning of {@link BatchPrompts}. It lives here so it keeps the category
   * operators already filter on: the build-time {@code Log} facade binds its category to the class
   * holding the call, which for the nested type would silently relabel the WARN to {@code
   * FindingPipeline$BatchPrompts}.
   */
  static void warnBatchWithoutDiff(int files) {
    Log.warnf(
        "Review batch covering %d file(s) carries no diff text, so the heuristic failure-mode"
            + " review dimension has no material to evaluate and is omitted from that call —"
            + " this is a planning defect, not a pull request that introduces no heuristic code",
        files);
  }

  /** Directory rows listed in the scope header before the remainder is rolled up by count. */
  private static final int MAX_SCOPE_DIRECTORIES = 10;

  /** Withheld paths named in the review call's notice before the rest is rolled up by count. */
  private static final int MAX_WITHHELD_PATHS = 20;

  /**
   * Per-file summary-overview note for a file GitHub returned no patch text for (#628): the honest
   * reason, so the summary model never blames the review budget for it.
   */
  private static final String PATCHLESS_OVERVIEW_NOTE =
      " (not analyzed — GitHub provided no diff content: binary, or too large to display)\n";

  private record BatchOutcome(
      int index,
      List<ReviewResponse.Finding> findings,
      List<ReviewResponse.PreviousFindingStatus> statuses) {}

  /**
   * Everything one multi-call review's batch lane needs beyond the index of the batch being worked
   * on: the planned batches, the session the calls are billed to, the shared prompt template, the
   * plan the coverage disclosures are recorded on, the previous-finding file index the statuses are
   * scoped against, the review context and diff each batch's statuses are screened against first
   * ({@link #screenStatuses}, #1322), and the evidence round whose budget and caches the batches
   * share. One value because they are fixed for the whole lane and travel together through every
   * step of it — the parallel pass, the join, the sequential retry and the truncation salvage — so
   * the step a batch is in is the only thing its signature has to say.
   */
  private record BatchRun(
      List<DiffBudgetPlanner.DiffBatch> batches,
      ReviewSession session,
      BatchPrompts prompts,
      DiffBudgetPlanner.BudgetPlan plan,
      Map<Integer, String> previousFilesById,
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver,
      ReviewEvidence evidence,
      List<SupersededFindingsCarryover.Placed> carried) {}

  /** The rendered file-section header {@link ReviewDiffFormatter#formatFileSection} emits. */
  private static final String SECTION_HEADER_PREFIX = "### ";

  /**
   * The shared prompt template for a review call plus the PR-level {@linkplain
   * #withheldMaterialNotice withheld-material notice}, so every call this class assembles material
   * for carries the same disclosure and the prefixing lives in one place. The notice rides inside
   * the diff slot's untrusted fence — the paths in it come from the pull request — while the rule
   * that acts on it is in the trusted system prompt.
   *
   * <p>The trailing guidance is extended per batch with the {@linkplain
   * #heuristicFailureModesFor(DiffBudgetPlanner.DiffBatch) heuristic failure-mode dimension}, whose
   * trigger is the diff — so it can only be decided once the batch's own text is known. The system
   * prompt is picked per batch the same way, by the {@linkplain ReviewDimensionRouter router} over
   * the batch's own files (#665): the template carries the whole pull request's, which the planner
   * sized the overhead from, and a batch's is never larger than that.
   */
  private record BatchPrompts(
      AiReviewService.PromptInputs template, String withheldNotice, ReviewDimensionRouter router) {

    AiReviewService.PromptInputs forBatch(
        DiffBudgetPlanner.DiffBatch batch, String baseComparison) {
      return withDiff(
          template,
          PromptTemplateEscaper.fence(withheldNotice + batch.text()),
          baseComparison,
          ReviewPromptAssembler.combineSections(
              template.repoInstructions(), heuristicFailureModesFor(batch)),
          router.systemPromptFor(batch.files()));
    }

    /**
     * The heuristic failure-mode review dimension (#123 / #420) for one batch, appended to that
     * batch's trailing guidance.
     *
     * <p>{@link ReviewPromptAssembler} decides this section from {@code ctx.diff()}, which {@link
     * ReviewContextLoader} leaves empty whenever token budgeting is on — the shipped default — so
     * the whole dimension was silently absent from every default-configuration review (#486 P3). It
     * is decided here instead because this is the first point that holds the material the call
     * actually receives: the plan's batch text. Only the batches whose own slice introduces a
     * decision rule pay for it, which is stricter than the whole-diff gate it replaces. The two
     * cannot both emit the section: this runs only on a budgeted plan, and the assembler's gate
     * only has material when budgeting is off — the loader keys the empty {@code ctx.diff()} on the
     * setting the planner keys {@code budgeted} on.
     *
     * <p>Sizing: the section is a single fixed constant, and the planner sized the shared overhead
     * before it existed. That mirrors the {@linkplain #withheldMaterialNotice withheld-material
     * notice} this class already adds after planning, and it is what the token safety margin (10%
     * of the input cap by default, ~4800 tokens against this section's ~700) is held back for.
     *
     * <p>Warns through {@link #warnBatchWithoutDiff}, in the enclosing class, so the
     * operator-facing category is unchanged by this method living in {@link BatchPrompts}.
     */
    private static String heuristicFailureModesFor(DiffBudgetPlanner.DiffBatch batch) {
      var scanned = heuristicScanSource(batch.text());
      if (scanned.isBlank()) {
        // Loud on purpose: an empty input is exactly what made this dimension die unnoticed, and a
        // detector fed nothing reports "no heuristic code" in the same voice as a detector that
        // read
        // the diff and found none.
        warnBatchWithoutDiff(batch.files().size());
        return "";
      }
      return ReviewPromptAssembler.heuristicFailureModesSection(scanned);
    }

    /**
     * Copies the shared prompt context, swapping the diff, base-comparison and trailing-guidance
     * slots and the system prompt.
     */
    private static AiReviewService.PromptInputs withDiff(
        AiReviewService.PromptInputs base,
        String diff,
        String baseComparison,
        String repoInstructions,
        String reviewSystemPrompt) {
      return new AiReviewService.PromptInputs(
          diff,
          base.prContext(),
          baseComparison,
          base.projectStack(),
          base.relatedTests(),
          base.previousFindings(),
          repoInstructions,
          base.summaryInstructions(),
          reviewSystemPrompt,
          base.linkedIssues());
    }
  }

  private final AiReviewService aiReviewService;
  private final FindingScreen findingScreen;
  private final FindingDeduplicator deduplicator;
  private final FollowUpAnalyzer followUpAnalyzer;
  private final ObjectMapper mapper;
  private final BotIdentity botIdentity;
  private final DiffBudgetPlanner budgetPlanner;
  private final TokenCounter tokenCounter;
  private final ReviewTokenLedger tokenLedger;
  private final TruncatedResponseSalvager salvager;
  private final ReviewDimensionRouter dimensionRouter;
  private final SecurityScan securityScan;
  private final SummaryVerificationService summaryVerification;
  private final ModelRouter modelRouter;

  @Inject
  public FindingPipeline(
      AiReviewService aiReviewService,
      FindingScreen findingScreen,
      FindingDeduplicator deduplicator,
      FollowUpAnalyzer followUpAnalyzer,
      ObjectMapper mapper,
      BotIdentity botIdentity,
      DiffBudgetPlanner budgetPlanner,
      TokenCounter tokenCounter,
      ReviewTokenLedger tokenLedger,
      TruncatedResponseSalvager salvager,
      ReviewDimensionRouter dimensionRouter,
      SecurityScan securityScan,
      SummaryVerificationService summaryVerification,
      ModelRouter modelRouter) {
    this.aiReviewService = aiReviewService;
    this.findingScreen = findingScreen;
    this.deduplicator = deduplicator;
    this.followUpAnalyzer = followUpAnalyzer;
    this.mapper = mapper;
    this.botIdentity = botIdentity;
    this.budgetPlanner = budgetPlanner;
    this.tokenCounter = tokenCounter;
    this.tokenLedger = tokenLedger;
    this.salvager = salvager;
    this.dimensionRouter = dimensionRouter;
    this.securityScan = securityScan;
    this.summaryVerification = summaryVerification;
    this.modelRouter = modelRouter;
  }

  /**
   * Calls the model on the assembled prompt, runs the raw response through the full post-AI chain
   * ({@link #refine}), then makes the summary call on the refined findings ({@link #withSummary}) —
   * the same review → refine → summary shape the multi-call lane has (#664). The {@code
   * lineResolver} is shared with the verdict backstop, so the caller builds it once and passes it
   * in. A budgeted plan is authoritative for what the model sees: even a single batch sends the
   * planned (possibly hunk-clipped) text, never the uncapped raw diff — otherwise the budget would
   * be bypassed in exactly the oversized-file case that motivated clipping. The legacy uncapped
   * {@code ctx.diff()} is only sent when budgeting is explicitly disabled.
   */
  ReviewResponse run(
      ReviewSession session,
      AiReviewService.PromptInputs promptInputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan,
      DiffLineResolver lineResolver,
      ReviewEvidence evidence) {
    // Open/clear the spend ledger around everything that can make an AI call, so a review's
    // entry exists exactly while its provider callbacks may land and never outlives the review.
    tokenLedger.open(ledgerSessionId(session));
    try {
      // Decided once for the whole review (#43), so every batch goes to the same model.
      modelRouter
          .route(ctx.reviewableFiles())
          .ifPresent(model -> tokenLedger.routeTo(ledgerSessionId(session), model));
      var response = runWithLedger(session, promptInputs, ctx, plan, lineResolver, evidence);
      // A call that had to run with reasoning disabled (#839), or whose repeat was stopped because
      // the model wrote its deliberation into the response (#893), is noted on the ledger entry
      // while the calls are in flight; the verdict reads the plan after that entry is cleared, so
      // the note is copied over here, before the entry goes.
      plan.recordReasoningStepDown(tokenLedger.reasoningStepDown(ledgerSessionId(session)));
      return response;
    } finally {
      tokenLedger.clear(ledgerSessionId(session));
    }
  }

  private ReviewResponse runWithLedger(
      ReviewSession session,
      AiReviewService.PromptInputs promptInputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan,
      DiffLineResolver lineResolver,
      ReviewEvidence evidence) {
    if (plan.multiCall()) {
      return runMultiCall(session, promptInputs, ctx, plan, lineResolver, evidence);
    }
    if (plan.budgeted()
        && plan.batches().isEmpty()
        && (!plan.omittedFiles().isEmpty() || !plan.patchlessFiles().isEmpty())) {
      return summarizeWithoutReview(session, promptInputs, ctx, plan, evidence);
    }
    var singleInputs = promptInputs;
    var quoteSource = ctx.diff();
    DiffBudgetPlanner.DiffBatch budgetedBatch = null;
    if (plan.budgeted() && !plan.batches().isEmpty()) {
      budgetedBatch = plan.batches().get(0);
      logDimensionRouting(session, "single review call", budgetedBatch.files());
      // The base comparison stays: the planner counted it in the shared overhead.
      singleInputs =
          new BatchPrompts(promptInputs, withheldMaterialNotice(ctx, plan), dimensionRouter)
              .forBatch(budgetedBatch, promptInputs.baseComparison());
      quoteSource = budgetedBatch.text();
    } else {
      // Budgeting off: the call reviews the whole pull request, whose routing the assembler set.
      logDimensionRouting(session, "single review call", ctx.reviewableFiles());
    }
    var callFiles = budgetedBatch == null ? ctx.reviewableFiles() : budgetedBatch.files();
    // What this call got: it screens the carried findings whose code is in there.
    var call = new SupersededFindingsCarryover.Sent(callFiles, quoteSource);
    var carried = carriedStillInDiff(ctx, lineResolver);
    ReviewResponse aiResponse;
    try {
      aiResponse = aiReviewService.review(session, singleInputs);
      // #1200: taken here, before any step rebuilds the response without them.
      evidence.criterionVerdicts().collect(aiResponse.linkedIssueCriteria());
    } catch (AiResponseTruncatedException e) {
      // #580: the call was made and billed, and its body is well-formed up to the cut. Losing the
      // whole review to it would discard exactly the paid work the multi-call lane already keeps.
      aiResponse = salvageTruncatedSingleCall(session, e, budgetedBatch, plan);
    }
    // #1322: every status names its finding by key and a "resolved" is held to the code, before
    // anything stores or reads the statuses.
    aiResponse =
        FollowUpAnalyzer.screenModelStatuses(
            aiResponse, ctx, lineResolver, botIdentity, prText(promptInputs));
    if (budgetedBatch != null && !aiResponse.previousFindingsStatus().isEmpty()) {
      // Same scoping as the multi-call path: the single budgeted batch may carry clipped files
      // (and, at maxBatches=1, omit others entirely), so a "resolved" claim is only trusted for a
      // prior finding whose file the call provably saw in full.
      var scoped =
          scopeStatusesToBatch(
              aiResponse.previousFindingsStatus(),
              budgetedBatch,
              plan,
              followUpAnalyzer.previousFindingFilesById(
                  FollowUpAnalyzer.listedPreviousFindings(
                      ctx, lineResolver, botIdentity, prText(promptInputs))));
      aiResponse = new ReviewResponse(aiResponse.findings(), scoped, aiResponse.summary());
    }
    // #60: the deterministic scan's findings join after verification, so no model grades them.
    var mentions = pathMentions(ctx, promptInputs, evidence);
    aiResponse = SupersededFindingsCarryover.joined(aiResponse, carried, call, lineResolver);
    var refined =
        finish(
            refine(
                session, aiResponse, quoteSource, singleInputs, ctx, lineResolver, plan, evidence),
            new SupersededFindingsCarryover.Carry(carried, List.of(call), session),
            ctx,
            lineResolver,
            promptInputs.linkedIssues(),
            evidence,
            mentions);
    if (budgetPlanner.callCapLeavesNoSummaryCall()) {
      return summarySkippedAtCallCap(session, refined, plan, ctx, carryFor(ctx, promptInputs));
    }
    return withSummary(session, refined, promptInputs, ctx, plan, mentions);
  }

  /**
   * The summary degradation for a single-call review whose {@code max-ai-calls} allowance of one
   * was spent by the review call (#664): the refined findings are kept and persisted with the
   * counts-only summary, and the skip is recorded on the plan so the posted review names the knob,
   * instead of making a call the operator capped away.
   */
  private ReviewResponse summarySkippedAtCallCap(
      ReviewSession session,
      ReviewResponse refined,
      DiffBudgetPlanner.BudgetPlan plan,
      ReviewContextLoader.ReviewContext ctx,
      DescriptionGapCarryover.Carry carry) {
    plan.recordSummaryDegradation(SummaryDegradation.SKIPPED_AT_CALL_CAP);
    Log.warnf(
        "Review session %d skips its summary call: REVIEW_MAX_AI_CALLS=1 was spent by the review"
            + " call; keeping the %d findings without a new summary",
        ledgerSessionId(session), refined.findings().size());
    return persistWithSummary(
        session, refined, PriorOverviewCarryover.fillDegraded(ctx, refined.findings()), carry);
  }

  /**
   * The disclose step for a single-call review the model cut at its length cap (#580): the same
   * salvage the multi-call lane's {@link #salvageTruncatedBatch} runs, applied to the lane that had
   * none. The complete leading findings and statuses are recovered from the buffered partial body
   * and returned as an ordinary response, so the caller's status scoping, {@link #refine} chain and
   * summary call treat them exactly like parsed ones — a salvaged finding faces every check a
   * parsed finding does. Nothing else is taken from the cut body: the review call's contract is
   * findings and statuses only (#664), and the summary comes from the summary call that follows,
   * which is made from the salvaged findings like any others — so a cut review response no longer
   * costs the review its summary.
   *
   * <p>A salvaged review covers the diff only up to the cut, so the files it was given are recorded
   * as {@linkplain DiffBudgetPlanner.BudgetPlan#recordResponseCutFiles response-cut} — the existing
   * partially-reviewed class, which holds APPROVE and makes the posted review say why. This makes
   * no AI call of its own and never re-enters the retry lane: the truncation was already refused a
   * retry (#495) because an identical call would cut identically.
   *
   * <p>When nothing salvages — the cut landed before the first element closed — the truncation is
   * rethrown, keeping today's behaviour. Unlike a batch, whose siblings still carry the review,
   * this lane's failed call is the whole review: there would be no finding and no status to post,
   * so failing loudly (the orchestrator's notice names the cap and the knob to raise) beats posting
   * a review whose only content is a disclosure and a summary of nothing.
   */
  private ReviewResponse salvageTruncatedSingleCall(
      ReviewSession session,
      AiResponseTruncatedException truncation,
      DiffBudgetPlanner.DiffBatch budgetedBatch,
      DiffBudgetPlanner.BudgetPlan plan) {
    var salvaged = salvager.salvage(truncation.partialBody());
    if (!salvaged.hasFindingsOrStatuses()) {
      Log.warnf(
          "The review call for session %d hit the model's response-length cap and nothing could be"
              + " salvaged from the partial response; failing the review rather than posting one"
              + " with neither findings nor coverage",
          ledgerSessionId(session));
      throw truncation;
    }
    discloseSingleCallResponseCut(session, budgetedBatch, plan, salvaged);
    return new ReviewResponse(salvaged.findings(), salvaged.previousFindingsStatus(), null);
  }

  /**
   * Records what a salvaged single call could not cover. A budgeted plan's single batch is the
   * natural unit — it is exactly the material the call was given — so its files are disclosed as
   * partially reviewed. With no batch to name (budgeting disabled by {@code max-input-tokens <= 0},
   * or a plan that produced none) there is no per-file unit to record and {@link VerdictBuilder}
   * ignores the plan's file classes on that path anyway, so the cut is stated here in the log
   * instead of being disclosed silently as nothing at all.
   */
  private void discloseSingleCallResponseCut(
      ReviewSession session,
      DiffBudgetPlanner.DiffBatch budgetedBatch,
      DiffBudgetPlanner.BudgetPlan plan,
      TruncatedResponseSalvager.Salvaged salvaged) {
    if (budgetedBatch == null) {
      Log.warnf(
          "The review call for session %d hit the model's response-length cap; not retrying —"
              + " salvaged %d complete finding(s) and %d status(es) from the partial response."
              + " The plan carries no batch (budgeting disabled, or no reviewable file), so the"
              + " covered files cannot be named and the posted review cannot mark the diff beyond"
              + " the cut as unreviewed; enable budgeting (REVIEW_MAX_INPUT_TOKENS) for that"
              + " disclosure",
          ledgerSessionId(session),
          salvaged.findings().size(),
          salvaged.previousFindingsStatus().size());
      return;
    }
    Log.warnf(
        "The review call for session %d hit the model's response-length cap; not retrying —"
            + " salvaged %d complete finding(s) and %d status(es) from the partial response and"
            + " disclosing its %d file(s) as partially reviewed",
        ledgerSessionId(session),
        salvaged.findings().size(),
        salvaged.previousFindingsStatus().size(),
        budgetedBatch.files().size());
    plan.recordResponseCutFiles(filenamesOf(budgetedBatch.files()));
  }

  /**
   * Map-reduce review for a large PR: review each token-budgeted batch in parallel (blocking AI
   * calls on virtual threads), quote-validating and verifying each batch's findings against that
   * batch's own in-budget text (the combined diff would exceed the very budget the batches exist to
   * respect), union the results through the finishing chain, then a single summary call rolls them
   * up into the PR-level summary. A batch that fails after {@link AiReviewService}'s internal
   * retries is retried once more synchronously after the parallel pass; if it still fails it is
   * soft-failed — its files are recorded as uncovered on the shared plan (so the verdict holds
   * APPROVE and the summary discloses the gap) and every batch that succeeded keeps its findings,
   * rather than the whole review being discarded. Previous-findings statuses are aggregated from
   * the batch calls — they saw the diff; the code-blind summary call must not decide what was
   * resolved. The passed {@code promptInputs} is reused as the shared-context template — only the
   * diff slot changes per batch, and the base comparison is dropped (it is a near-duplicate of the
   * diff that would otherwise be re-sent in every call).
   */
  private ReviewResponse runMultiCall(
      ReviewSession session,
      AiReviewService.PromptInputs promptInputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan,
      DiffLineResolver lineResolver,
      ReviewEvidence evidence) {
    var batches = plan.batches();
    // The id space of previous_findings_status entries maps 1-based onto the prior response's
    // findings; a batch may only close a prior finding whose file its own diff slice contained.
    // #1319: the ids run on past that round over the older rounds' findings the prompt numbered.
    var previousFilesById =
        followUpAnalyzer.previousFindingFilesById(
            FollowUpAnalyzer.listedPreviousFindings(
                ctx, lineResolver, botIdentity, prText(promptInputs)));

    var run =
        new BatchRun(
            batches,
            session,
            new BatchPrompts(promptInputs, withheldMaterialNotice(ctx, plan), dimensionRouter),
            plan,
            previousFilesById,
            ctx,
            lineResolver,
            evidence,
            carriedStillInDiff(ctx, lineResolver));
    for (int i = 0; i < batches.size(); i++) {
      logDimensionRouting(
          session, "batch " + (i + 1) + "/" + batches.size(), batches.get(i).files());
    }
    var outcomesByIndex = new BatchOutcome[batches.size()];
    var failedIndices = new ArrayList<Integer>();
    // The batches run with this thread's OpenTelemetry context, so their model-call spans stay in
    // the review's trace (#1263).
    try (ExecutorService executor = ReviewExecutorProducer.tracedVirtualThreads()) {
      var futures =
          IntStream.range(0, batches.size())
              .mapToObj(i -> CompletableFuture.supplyAsync(() -> processBatch(i, run), executor))
              .toList();
      joinBatchOutcomes(futures, run, outcomesByIndex, failedIndices);
    }

    for (int index : failedIndices) {
      if (tokenLedger.ceilingReached(ledgerSessionId(session))) {
        // The sequential retry is a fresh billed call; once the ceiling is reached it is not made.
        Log.warnf(
            "Batch %d/%d retry skipped at the review's token spend ceiling (%d tokens spent,"
                + " ceiling %d — REVIEW_MAX_TOKENS_PER_REVIEW); disclosing its files as not"
                + " reviewed",
            index + 1,
            batches.size(),
            tokenLedger.tokensSpent(ledgerSessionId(session)),
            tokenLedger.ceiling());
        plan.recordSpendCeilingSkippedFiles(filenamesOf(batches.get(index).files()));
        continue;
      }
      retryBatch(index, run, outcomesByIndex);
    }

    var outcomes =
        IntStream.range(0, batches.size())
            .mapToObj(i -> outcomesByIndex[i])
            .filter(Objects::nonNull)
            .sorted(Comparator.comparingInt(BatchOutcome::index))
            .toList();

    var allFindings = new ArrayList<ReviewResponse.Finding>();
    var batchStatuses = new ArrayList<List<ReviewResponse.PreviousFindingStatus>>();
    for (var outcome : outcomes) {
      allFindings.addAll(outcome.findings());
      batchStatuses.add(outcome.statuses());
    }

    var aggregated = new ReviewResponse(allFindings, mergeBatchStatuses(batchStatuses), null);
    var refined = deduplicator.dedupe(aggregated);
    // #1320: placed before any later stage reads a finding's line, so calibration, the replied and
    // litigated checks, the persisted round and the thread all use the line it is posted on.
    refined = populateMissingAnchors(refined, lineResolver);
    // #1077: the same last word on the graded fields as the single-call lane, so an anchored
    // infrastructure class is placed inline or under "Things to double-check" by the same grade
    // whichever lane reviewed it (FindingPlacement).
    refined =
        SeverityCalibrator.calibrate(
            refined,
            (file, line) -> lineResolver.getLineText(lineResolver.diffPathFor(file), line));
    refined = withoutAnsweredOnThePullRequest(refined, ctx, lineResolver);
    // #60: as in the single-call lane, after every model stage and before the summary call.
    var mentions = pathMentions(ctx, promptInputs, evidence);
    var answered =
        outcomes.stream()
            .map(o -> batches.get(o.index()))
            .map(batch -> new SupersededFindingsCarryover.Sent(batch.files(), batch.text()))
            .toList();
    refined =
        finish(
            refined,
            new SupersededFindingsCarryover.Carry(run.carried(), answered, session),
            ctx,
            lineResolver,
            promptInputs.linkedIssues(),
            evidence,
            mentions);
    return withSummary(session, refined, promptInputs, ctx, plan, mentions);
  }

  /**
   * The last steps before a review's findings are summarized, persisted and published, on every
   * lane (the model-less one too): the narrow Dockerfile decline-policy check over the exact
   * recalled learning selection (#1070), then the findings held to the linked issue they cite
   * (#1073: its number named, an acceptance criterion it does not hold taken out, an unmet one it
   * does hold raised to medium risk and medium confidence, except that a carried finding listed as
   * not confirmed keeps its low confidence), the drop of model secret findings on a line that
   * assigns only an interpolation or a placeholder (#926), the deterministic scan's merge (#60),
   * then the guard that drops a finding restating one still open on its own thread from any earlier
   * round (#939). The guard runs here, on the one response every path converges on — a retried
   * call, a salvaged cut, the batches, the scan — so no way of producing the findings can post a
   * second thread for an open one, and the summary counts and the persisted round agree with what
   * is posted.
   */
  private ReviewResponse finish(
      ReviewResponse refined,
      SupersededFindingsCarryover.Carry carry,
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver,
      String linkedIssues,
      ReviewEvidence evidence,
      PathMentions mentions) {
    refined =
        SupersededFindingsCarryover.joinedUnscreened(
            refined,
            carry.findings(),
            carriedNoCallGot(carry, ctx, lineResolver),
            ctx.carried().notGot());
    refined =
        DeclineLearningGuard.apply(
            refined,
            evidence.selectedLearnings(),
            lineResolver::getLineText,
            evidence.contextEvidence(),
            ctx.instructions().content(),
            evidence.basis());
    // A carried finding listed as not confirmed stays at low confidence, whatever the linked
    // issue's rule would give a finding a call verified.
    var cited =
        ctx.carried()
            .notGot()
            .unconfirmedKeptLow(
                LinkedIssueCitations.apply(refined, linkedIssues, ctx.reviewLanguage()));
    // #1076: a path no file resolves leaves the description; the finding stays.
    return mentions.screen(
        FollowUpAnalyzer.withoutOpenThreadDuplicates(
            securityScan.merge(
                securityScan.withoutStandInSecrets(cited, lineResolver), ctx, botIdentity),
            ctx.priorAiResponses(),
            ctx.inlineComments(),
            lineResolver,
            VerdictBuilder.renameTargets(ctx.files()),
            botIdentity));
  }

  /**
   * The findings a superseded run carried whose code this review's diff still holds (#1411), each
   * placed on the line the current head has that code at, with whether that code is as the
   * superseded run reviewed it.
   */
  private List<SupersededFindingsCarryover.Placed> carriedStillInDiff(
      ReviewContextLoader.ReviewContext ctx, DiffLineResolver lineResolver) {
    if (ctx.carried().isEmpty()) {
      return List.of();
    }
    var present =
        SupersededFindingsCarryover.stillInDiff(
            ctx.carried(), lineResolver, VerdictBuilder.renameTargets(ctx.files()), ctx.files());
    // Placing keeps each finding and their order, so the two lists go side by side.
    var placed =
        populateMissingAnchors(
                new ReviewResponse(
                    present.stream().map(SupersededFindingsCarryover.Placed::finding).toList(),
                    List.of(),
                    null),
                lineResolver)
            .findings();
    return IntStream.range(0, present.size())
        .mapToObj(
            at ->
                new SupersededFindingsCarryover.Placed(
                    placed.get(at), present.get(at).unchanged(), present.get(at).verified()))
        .toList();
  }

  /**
   * The path mentions of one review (#1076), resolved against its changed files, the PR text and
   * linked issues it was given, and the repository listing its evidence round reads on first use.
   */
  private static PathMentions pathMentions(
      ReviewContextLoader.ReviewContext ctx,
      AiReviewService.PromptInputs promptInputs,
      ReviewEvidence evidence) {
    return PathMentions.of(
        ctx.files(),
        Objects.requireNonNullElse(promptInputs.prContext(), "")
            + "\n"
            + Objects.requireNonNullElse(promptInputs.linkedIssues(), ""),
        evidence.citedLocations()::repositoryPaths);
  }

  /**
   * The summary call every review ends with, on both lanes (#664), and its degradations: the
   * refined findings and statuses are kept whatever happens to it, and the summary object comes
   * from this call alone. Its input is the findings after verification — the counts it reports
   * describe what is posted, not what the review call first proposed — plus the changed-files
   * overview and the summary-call guidance ({@code summaryInstructions}: labels, diagram, project
   * instructions). The overview and the findings are clamped to what the per-call input budget
   * leaves once the prompt templates, PR context, previous findings and that guidance are counted;
   * the guidance itself is sent whole, as the review call's trailing guidance is. Persists and
   * returns the merged response on every path that does not rethrow.
   *
   * <p>The description gaps the previous round listed ride that guidance too (#923), so the call
   * can say which of them are now resolved; every path, degraded ones included, then carries the
   * rest into the summary it persists ({@link DescriptionGapCarryover}).
   *
   * <p>On the head the previous round reviewed, every path also keeps that round's overview where
   * this one has none ({@link PriorOverviewCarryover}): the degraded paths whole (#965), whose
   * banner then says the overview is carried, and an answer file by file and for the diagram.
   */
  private ReviewResponse withSummary(
      ReviewSession session,
      ReviewResponse refined,
      AiReviewService.PromptInputs promptInputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan,
      PathMentions mentions) {
    var carry = carryFor(ctx, promptInputs);
    if (tokenLedger.ceilingReached(ledgerSessionId(session))) {
      return countsOnlySummary(session, refined, plan, ctx, "skipping the summary call", carry);
    }
    // Added before the clamps below, so the overview and findings are sized around it.
    var inputs = withCarriedGaps(promptInputs, carry);
    var overview = clampOverview(overviewHeader(ctx), overviewRows(ctx, plan), inputs);
    var summaryInputs =
        new AiReviewService.SummaryInputs(
            inputs.prContext(),
            PromptTemplateEscaper.escape(
                budgetedFindingsJson(refined.findings(), inputs, overview)),
            PromptTemplateEscaper.escape(overview),
            inputs.previousFindings(),
            inputs.summaryInstructions());
    ReviewResponse summaryResponse;
    try {
      summaryResponse = aiReviewService.summarize(session, summaryInputs);
    } catch (TokenSpendCeilingExceededException _) {
      // The gate above passed but a late usage callback (e.g. a timed-out review attempt's
      // response) crossed the ceiling first, or a summary retry was refused mid-loop.
      return countsOnlySummary(session, refined, plan, ctx, "summary call refused", carry);
    } catch (AiResponseTruncatedException e) {
      // #500 scope A: every review call succeeded and was billed. Losing the whole review to a
      // truncated summary would discard exactly the paid work #495 preserved on the review lane —
      // salvage the summary object if it closed before the cut, else degrade to the same
      // counts-only shape as the ceiling-tripped path above. Never re-enters the retry lane.
      return salvagedOrCountsOnlySummary(session, refined, plan, ctx, e, carry);
    } catch (AiReviewException e) {
      // #851: the same reasoning holds for every other way the summary call can fail its retries
      // (a response the parser refused, a timeout, a connection reset): the review calls are paid
      // for, so the review keeps their findings under the counts-only summary instead of failing.
      return failedSummary(session, refined, plan, ctx, e, carry);
    }
    var known =
        Objects.requireNonNullElse(inputs.prContext(), "")
            + "\n"
            + Objects.requireNonNullElse(inputs.linkedIssues(), "")
            + "\n"
            + findingsText(refined);
    // #964: file summaries mapped onto the changed files and checked against them first, so an
    // answer the screen empties still takes the previous round's overview below.
    // #1076: then every sentence naming a path no file resolves is cut.
    // #1090: and every sentence introducing an artifact the change does not hold.
    // #944: an answer with no overview on the head the previous round reviewed keeps that round's.
    // #1078 (opt-in): the statements of this answer that the diff or an open finding contradicts
    // leave it. #1627: the previous round's file summaries the carryover can bring in are judged
    // in the same call. One the call contradicts, or one it left unread for a cut row, is dropped.
    // #1626: a lead a screen or the check cut gives way to one computed from the changed files.
    var id = ledgerSessionId(session);
    var verified = new AtomicReference<SummaryVerificationService.Verified>();
    UnaryOperator<ReviewResponse.Summary> check =
        summaryVerification.enabled()
            ? screened -> {
              var answer =
                  summaryVerification.verify(
                      id,
                      screened,
                      PriorOverviewCarryover.earlierFileSummaries(ctx),
                      summaryVerificationMaterial(refined, inputs, ctx, plan));
              verified.set(answer);
              return answer.summary();
            }
            : UnaryOperator.identity();
    return persistWithSummary(
        session,
        refined,
        PurposeLead.screenedAndOpened(
            id,
            summaryResponse.summary(),
            ctx,
            known,
            mentions,
            check,
            (screened, opened) ->
                withoutRefilled(
                    screened,
                    opened,
                    verified.get() == null
                        ? PriorOverviewCarryover.fill(opened, ctx)
                        : PriorOverviewCarryover.fill(
                            opened, ctx, standingEarlierRows(screened, verified.get())))),
        carry);
  }

  /**
   * Which of the previous round's file summaries may fill a row after the summary check (#1627):
   * not one the check contradicts on this head, whichever row it would fill; and, for a file whose
   * row the check cut from {@code checked}, only one the check read. Any other earlier summary is
   * taken as the carryover takes it with the check off. ThrillhouseBot-test#297 lost a true earlier
   * row ("Detects excursions: rollingAverage, detect and severity classification over readings.")
   * when every earlier row on a cut file was dropped; on #305 the earlier row repeated the cut
   * claim, and the check names it.
   */
  static Predicate<ReviewResponse.FileSummary> standingEarlierRows(
      ReviewResponse.Summary checked, SummaryVerificationService.Verified verified) {
    var kept =
        verified.summary() == null
            ? Set.<String>of()
            : verified.summary().fileSummaries().stream()
                .map(ReviewResponse.FileSummary::path)
                .collect(Collectors.toSet());
    var cutPaths =
        checked == null
            ? List.<String>of()
            : checked.fileSummaries().stream()
                .map(ReviewResponse.FileSummary::path)
                .filter(path -> !kept.contains(path))
                .toList();
    var judged = Set.copyOf(verified.earlierJudged());
    var contradicted = Set.copyOf(verified.earlierContradicted());
    return earlier ->
        !contradicted.contains(earlier)
            && (judged.contains(earlier)
                || cutPaths.stream().noneMatch(path -> FilePaths.same(path, earlier.path())));
  }

  /**
   * {@code filled} less what the summary check removed from {@code checked} and the carryover put
   * back (#1078): the previous round's purpose where every sentence of this one was cut, and its
   * diagram where this one was dropped. Earlier file summaries are screened before the carryover
   * takes them ({@link #standingEarlierRows}).
   */
  static ReviewResponse.Summary withoutRefilled(
      ReviewResponse.Summary checked,
      ReviewResponse.Summary verified,
      ReviewResponse.Summary filled) {
    if (checked == null || verified == null || filled == null || checked == verified) {
      return filled;
    }
    boolean purposeCut = !isBlank(checked.prPurpose()) && isBlank(verified.prPurpose());
    boolean diagramCut =
        !isBlank(checked.walkthroughDiagram()) && isBlank(verified.walkthroughDiagram());
    return new ReviewResponse.Summary(
        filled.totalFindings(),
        filled.critical(),
        filled.high(),
        filled.medium(),
        filled.low(),
        filled.overallAssessment(),
        purposeCut ? null : filled.prPurpose(),
        filled.descriptionGaps(),
        filled.suggestedLabels(),
        filled.fileSummaries(),
        diagramCut ? null : filled.walkthroughDiagram(),
        filled.addressedGaps());
  }

  private static boolean isBlank(String text) {
    return text == null || text.isBlank();
  }

  /**
   * What the summary verification call checks the summary against (#1078): the material the finding
   * verifier reads, at the PR level. The diff is the text the review calls read, one part per
   * batch, or the whole diff when budgeting is off; the PR text is bounded as on the finding
   * verifier (#736); the findings are the ones this round posts.
   *
   * <p>A batch's text is file sections only, so a part ahead of the batches carries what the whole
   * diff's header carries when budgeting is off: the PR's file and line totals and the files
   * withheld from review. Without them the call counted the reviewed files alone and cut a true "17
   * files" and a rename the review never read (#1206).
   */
  private SummaryVerificationService.Material summaryVerificationMaterial(
      ReviewResponse refined,
      AiReviewService.PromptInputs inputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan) {
    var budget = budgetPlanner.perCallInputBudget();
    var diff =
        plan.budgeted()
            ? Stream.concat(
                    Stream.of(changeScopeSummary(ctx) + withheldMaterialNotice(ctx, plan)),
                    plan.batches().stream().map(DiffBudgetPlanner.DiffBatch::text))
                .toList()
            : List.of(Objects.requireNonNullElse(ctx.diff(), ""));
    return new SummaryVerificationService.Material(
        PrContextBudget.bound(inputs.prContext(), budget, tokenCounter),
        diff,
        inputs.projectStack(),
        refined.findings(),
        budget);
  }

  /** The titles and descriptions of {@code response}'s findings, one per line. */
  private static String findingsText(ReviewResponse response) {
    return response.findings().stream()
        .map(
            f ->
                Objects.requireNonNullElse(f.title(), "")
                    + " "
                    + Objects.requireNonNullElse(f.description(), ""))
        .collect(Collectors.joining("\n"));
  }

  /** The inputs with the carried gaps' request appended to the summary call's guidance. */
  private static AiReviewService.PromptInputs withCarriedGaps(
      AiReviewService.PromptInputs promptInputs, DescriptionGapCarryover.Carry carry) {
    var section = carry.promptSection();
    if (section.isEmpty()) {
      return promptInputs;
    }
    return promptInputs.withSummaryInstructions(
        ReviewPromptAssembler.combineSections(
            Objects.requireNonNullElse(promptInputs.summaryInstructions(), ""), section));
  }

  /**
   * The description gaps carried into this round: the ones the bot's previous summary comment
   * listed, checked against the issues this round's prompt links (#923), screened against the PR
   * title and description the summary call reads (#946), and held on an unchanged head (#964).
   */
  private DescriptionGapCarryover.Carry carryFor(
      ReviewContextLoader.ReviewContext ctx, AiReviewService.PromptInputs promptInputs) {
    return DescriptionGapCarryover.of(
            ctx.conversationComments(),
            botIdentity,
            promptInputs.linkedIssues(),
            PromptTemplateEscaper.unfence(promptInputs.prContext()),
            ctx.previousRoundHeadUnchanged())
        .inLanguage(ctx.reviewLanguage());
  }

  /**
   * The summary degradation for a review whose token spend ceiling tripped after the review calls:
   * the findings are already paid for, so they are kept and persisted with a {@code null} model
   * summary — the renderer's counts-only shape, the same one a summary call that returns no summary
   * object produces — rather than spending past the ceiling or discarding the review. Recorded on
   * the plan so the posted review names the ceiling (#518), like the truncation flavor of the same
   * lane ({@link #salvagedOrCountsOnlySummary}) — a log-only warning would let a bare counts-only
   * review post with no stated reason when no batch was also skipped.
   */
  private ReviewResponse countsOnlySummary(
      ReviewSession session,
      ReviewResponse refined,
      DiffBudgetPlanner.BudgetPlan plan,
      ReviewContextLoader.ReviewContext ctx,
      String what,
      DescriptionGapCarryover.Carry carry) {
    plan.recordSummaryDegradation(SummaryDegradation.SKIPPED_AT_CEILING);
    Log.warnf(
        "Review session %d reached its token spend ceiling before the summary call (%d tokens"
            + " spent, ceiling %d — REVIEW_MAX_TOKENS_PER_REVIEW); %s and keeping the %d paid"
            + " findings without a new summary",
        ledgerSessionId(session),
        tokenLedger.tokensSpent(ledgerSessionId(session)),
        tokenLedger.ceiling(),
        what,
        refined.findings().size());
    return persistWithSummary(
        session, refined, PriorOverviewCarryover.fillDegraded(ctx, refined.findings()), carry);
  }

  /**
   * The summary degradation for a summary response the model cut at its length cap (#500 scope A):
   * if the summary object closed before the cut it is salvaged and used as-is; otherwise the review
   * keeps its paid findings with the {@link #countsOnlySummary counts-only} shape. Either way the
   * truncation is disclosed in the log with the caps that apply — the summary call runs on the
   * concise model, so both knobs are named — and recorded on the plan so the posted review carries
   * the same disclosure instead of leaving it log-only, exactly like the sibling spend-ceiling
   * degradation of this lane records its own flavor in {@link #countsOnlySummary} (#518). Statuses
   * are never taken from the salvage: the code-blind summary call must not decide what was resolved
   * (same rule as the parsed path).
   */
  private ReviewResponse salvagedOrCountsOnlySummary(
      ReviewSession session,
      ReviewResponse refined,
      DiffBudgetPlanner.BudgetPlan plan,
      ReviewContextLoader.ReviewContext ctx,
      AiResponseTruncatedException truncation,
      DescriptionGapCarryover.Carry carry) {
    plan.recordSummaryDegradation(SummaryDegradation.RESPONSE_CUT);
    var salvagedSummary = salvager.salvageSummary(truncation.partialBody());
    if (salvagedSummary != null) {
      Log.warnf(
          "Summary response for session %d was cut at the model's response-length cap"
              + " (max-output-tokens / REVIEW_CONCISE_MAX_OUTPUT_TOKENS); the summary object"
              + " closed before the cut and was salvaged — keeping the %d paid findings",
          ledgerSessionId(session), refined.findings().size());
      // #1323: the salvaged prose skipped the overview screen, so its counts and sizes go here.
      // #1626: and a lead that stands alone takes the place of a lead they cut.
      return persistWithSummary(
          session,
          refined,
          PriorOverviewCarryover.fill(
              PurposeLead.salvagedAndOpened(
                  ledgerSessionId(session), salvagedSummary, ctx.files(), ctx.reviewLanguage()),
              ctx),
          carry);
    }
    Log.warnf(
        "Summary response for session %d was cut at the model's response-length cap"
            + " (max-output-tokens / REVIEW_CONCISE_MAX_OUTPUT_TOKENS) and no complete summary"
            + " object could be salvaged; keeping the %d paid findings without a new summary",
        ledgerSessionId(session), refined.findings().size());
    return persistWithSummary(
        session, refined, PriorOverviewCarryover.fillDegraded(ctx, refined.findings()), carry);
  }

  /**
   * The summary degradation for a summary call that failed all its retries for a reason neither
   * sibling handles (#851) — a response the parser refused on every attempt, a timeout, a
   * connection reset: the review keeps its paid findings with the {@link #countsOnlySummary
   * counts-only} shape and records its own flavor on the plan, so the posted review says why the
   * summary is counts-only. An interruption is not a failure of the summary: it reaches here
   * wrapped as the same exception type, and degrading it would post a review from a worker that was
   * told to stop, so it is rethrown untouched. Only counts are logged — the failure's message can
   * carry provider text.
   */
  private ReviewResponse failedSummary(
      ReviewSession session,
      ReviewResponse refined,
      DiffBudgetPlanner.BudgetPlan plan,
      ReviewContextLoader.ReviewContext ctx,
      AiReviewException failure,
      DescriptionGapCarryover.Carry carry) {
    if (AiFailures.isInterruption(failure)) {
      throw failure;
    }
    plan.recordSummaryDegradation(SummaryDegradation.SUMMARY_FAILED);
    Log.warnf(
        "Summary call for session %d failed after %d attempt(s); keeping the %d paid findings"
            + " without a new summary",
        ledgerSessionId(session), failure.attempts(), refined.findings().size());
    return persistWithSummary(
        session, refined, PriorOverviewCarryover.fillDegraded(ctx, refined.findings()), carry);
  }

  /**
   * Persists and returns the refined findings/statuses under the given (possibly null) summary —
   * the one exit every lane and every degradation takes, so it is where the prompt's own labels are
   * removed from what the model wrote (#918): the stored round then matches what is posted, and the
   * next round's previous findings are read back clean. It is also where the description gaps
   * carried from the previous round join the summary (#923), on every lane and degradation alike.
   * The summary's counts are taken from the findings here too (#1323): the summary call is not
   * asked for them, and the stored session reads them.
   */
  private ReviewResponse persistWithSummary(
      ReviewSession session,
      ReviewResponse refined,
      ReviewResponse.Summary summary,
      DescriptionGapCarryover.Carry carry) {
    var merged =
        PromptLabelScrubber.scrub(
            new ReviewResponse(
                refined.findings(),
                refined.previousFindingsStatus(),
                FindingVerificationService.recount(carry.apply(summary), refined.findings())));
    persistAiResponse(session, merged);
    return merged;
  }

  /**
   * The ledger key for a session. Production sessions are persisted (and so have an id) before the
   * pipeline runs; the sentinel only exists so an unpersisted session (unit tests) does not NPE on
   * unboxing.
   */
  private static long ledgerSessionId(ReviewSession session) {
    return ReviewTokenLedger.keyFor(session);
  }

  /**
   * Logs, at INFO, which review dimension blocks one review call carries and why (#665): each
   * routed dimension with the file that brought it in, and the ones left out. A dimension missing
   * from a call is a recall loss nothing else records, so this line is what makes one diagnosable
   * from production logs. Logged once per planned call, before it is made; nothing is logged with
   * routing off, when every call carries every dimension.
   */
  private void logDimensionRouting(
      ReviewSession session, String call, List<GitHubPullRequestClient.FileDiff> files) {
    if (!dimensionRouter.enabled()) {
      return;
    }
    Log.infof(
        "Review session %d %s over %d file(s): dimension routing %s",
        ledgerSessionId(session),
        call,
        files.size(),
        ReviewDimensionRouter.routeFiles(files).describe());
  }

  /**
   * One batch's sequential retry: a fresh billed attempt whose failure classifications mirror the
   * parallel pass — a mid-retry ceiling refusal or a truncation goes to disclosure (the truncation
   * salvaging first), a rejected API key fails the review (#1329), anything else soft-fails the
   * batch as not reviewed.
   */
  private void retryBatch(int index, BatchRun run, BatchOutcome[] outcomesByIndex) {
    var batches = run.batches();
    var plan = run.plan();
    try {
      outcomesByIndex[index] = processBatch(index, run);
      Log.infof("Batch %d/%d succeeded on retry", index + 1, batches.size());
    } catch (TokenSpendCeilingExceededException e) {
      // The gate above passed but a concurrent late callback (e.g. a timed-out attempt's usage)
      // pushed the ledger over before the attempt started, or a mid-retry attempt was refused.
      Log.warnf(
          "Batch %d/%d retry refused at the review's token spend ceiling; disclosing its files"
              + " as not reviewed. %s",
          index + 1, batches.size(), e.getMessage());
      plan.recordSpendCeilingSkippedFiles(filenamesOf(batches.get(index).files()));
    } catch (RuntimeException e) {
      AiFailures.throwIfApiKeyRejected(e);
      var truncation = AiResponseTruncatedException.findIn(e);
      if (truncation.isPresent()) {
        // The parallel attempt failed transiently and the retry hit the length cap: same
        // salvage-or-disclose step as a parallel-pass truncation, and no further retry (#495).
        outcomesByIndex[index] = salvageTruncatedBatch(index, run, truncation.get());
        return;
      }
      // Soft-fail like the on-request generators (DocGenerationService / PrImprovementService):
      // one batch that never succeeds must not discard the batches that did. Keep their
      // findings, record this batch's files as uncovered on the shared plan so the verdict holds
      // APPROVE and the summary discloses the gap, and let the review proceed (outcome stays
      // null and is skipped below).
      Log.warnf(
          e,
          "Batch %d/%d failed after its retry; keeping the successful batches and disclosing its"
              + " files as not reviewed rather than failing the whole review",
          index + 1,
          batches.size());
      plan.recordUncoveredFiles(
          filenamesOf(batches.get(index).files()), CallFailureCause.describe(e));
    }
  }

  /**
   * Joins the parallel batch futures, classifying each failure: a truncation is disclosed at once
   * (its retry would cut identically), a ceiling refusal is disclosed with the ceiling as the
   * reason, a rejected API key fails the review at once (#1329), and anything else queues for the
   * sequential retry pass. A genuine ceiling refusal always follows billed spend — the ledger opens
   * fresh per review and only refuses once spent reaches a positive ceiling — so an all-refused
   * review still falls through to the disclosure and counts-only summary paths; there is no
   * reachable zero-call state to special-case.
   */
  private void joinBatchOutcomes(
      List<CompletableFuture<BatchOutcome>> futures,
      BatchRun run,
      BatchOutcome[] outcomesByIndex,
      List<Integer> failedIndices) {
    var batches = run.batches();
    var plan = run.plan();
    var session = run.session();
    for (int i = 0; i < futures.size(); i++) {
      try {
        outcomesByIndex[i] = futures.get(i).join();
      } catch (CompletionException e) {
        AiFailures.throwIfApiKeyRejected(e);
        var truncation = AiResponseTruncatedException.findIn(e);
        if (truncation.isPresent()) {
          // The batch's own retry below would re-send the identical prompt against the identical
          // cap (#495), so the failure goes straight to the disclose step — which now salvages
          // the complete leading findings out of the buffered partial body first (#500).
          outcomesByIndex[i] = salvageTruncatedBatch(i, run, truncation.get());
        } else if (AiFailures.isContextWindowRejection(e)) {
          // Deterministic like a truncation: the provider rejected the batch's request for
          // exceeding the model's context window, and the sequential retry below would re-send
          // the identical prompt against the identical window (#622). Straight to disclosure.
          Log.warnf(
              "Batch %d/%d was rejected for exceeding the model's context window; not retrying"
                  + " (an identical request would be rejected identically) and disclosing its"
                  + " files as not reviewed",
              i + 1, batches.size());
          plan.recordUncoveredFiles(
              filenamesOf(batches.get(i).files()), CallFailureCause.CONTEXT_WINDOW);
        } else if (AiFailures.isSpendCeilingBlocked(e)) {
          // Deterministic like a truncation: the ledger is monotonic within a review, so a retry
          // would be refused identically. Degrade like the budgeter — disclose, with the ceiling
          // as the reason — instead of paying nothing and losing the batches that succeeded.
          Log.warnf(
              "Batch %d/%d skipped at the review's token spend ceiling (%d tokens spent, ceiling"
                  + " %d — REVIEW_MAX_TOKENS_PER_REVIEW); disclosing its files as not reviewed",
              i + 1,
              batches.size(),
              tokenLedger.tokensSpent(ledgerSessionId(session)),
              tokenLedger.ceiling());
          plan.recordSpendCeilingSkippedFiles(filenamesOf(batches.get(i).files()));
        } else {
          failedIndices.add(i);
          Log.warnf(
              e,
              "Batch %d/%d failed in the parallel pass; will retry after the other batches finish",
              i + 1,
              batches.size());
        }
      }
    }
  }

  private BatchOutcome processBatch(int index, BatchRun run) {
    var batches = run.batches();
    var batch = batches.get(index);
    var batchInputs = run.prompts().forBatch(batch, "");
    var batchResponse =
        aiReviewService.reviewBatch(run.session(), batchInputs, index + 1, batches.size());
    // #1200: each batch judges the criteria from its own files; LinkedIssueCriteria combines them.
    run.evidence().criterionVerdicts().collect(batchResponse.linkedIssueCriteria());
    return refineBatchOutcome(index, batch, batchInputs, batchResponse, run);
  }

  /**
   * Runs one batch's raw response through the per-batch chain — the {@linkplain
   * FindingScreen#screenBatch screen} against the batch's own in-budget text, then status scoping.
   * Shared by the parsed path and the salvage path, so salvaged findings face exactly the checks a
   * normally parsed batch's findings do.
   */
  private BatchOutcome refineBatchOutcome(
      int index,
      DiffBudgetPlanner.DiffBatch batch,
      AiReviewService.PromptInputs batchInputs,
      ReviewResponse batchResponse,
      BatchRun run) {
    var withCarried =
        SupersededFindingsCarryover.joined(
            batchResponse,
            run.carried(),
            new SupersededFindingsCarryover.Sent(batch.files(), batch.text()),
            run.lineResolver());
    var verified =
        findingScreen.screenBatch(
            run.session(), withCarried, batch.text(), batchInputs, run.plan(), run.evidence());
    return new BatchOutcome(
        index,
        verified.findings(),
        scopeStatusesToBatch(
            screenStatuses(batchResponse.previousFindingsStatus(), run),
            batch,
            run.plan(),
            run.previousFilesById()));
  }

  /**
   * The screen a review call's statuses pass as soon as it returns (#1322): against the prior
   * findings the prompt listed by number, the current diff and the PR text the call was given.
   */
  private List<ReviewResponse.PreviousFindingStatus> screenStatuses(
      List<ReviewResponse.PreviousFindingStatus> statuses, BatchRun run) {
    return FollowUpAnalyzer.screenModelStatuses(
        statuses, run.ctx(), run.lineResolver(), botIdentity, prText(run.prompts().template()));
  }

  /**
   * The PR title and description a review call was given, unfenced: what a model status on a
   * finding about the PR description is held to (#1701), the same text on every lane.
   */
  private static String prText(AiReviewService.PromptInputs inputs) {
    return PromptTemplateEscaper.unfence(inputs.prContext());
  }

  /**
   * The disclose step for a batch whose response the model cut at its length cap (#500): salvages
   * the complete leading findings/statuses out of the buffered partial body and, when anything came
   * back, runs them through the normal per-batch chain and discloses the batch's files as
   * <em>partially reviewed</em> — the response was cut and the findings up to the cut were kept.
   * When nothing salvages (the cut landed before the first element closed, or the lane carried no
   * body), it falls back to the pre-#500 behaviour: the files are disclosed as not reviewed.
   * Replaces disclosure only — the truncation was already refused a retry (#495), and salvage makes
   * no AI call of its own; the verification call it funnels salvaged findings into is metered and
   * ceiling-gated like any other, so #509's ceiling accounting is untouched.
   */
  private BatchOutcome salvageTruncatedBatch(
      int index, BatchRun run, AiResponseTruncatedException truncation) {
    var batches = run.batches();
    var plan = run.plan();
    var batch = batches.get(index);
    var salvaged = salvager.salvage(truncation.partialBody());
    if (!salvaged.hasFindingsOrStatuses()) {
      Log.warnf(
          "Batch %d/%d hit the model's response-length cap and nothing could be salvaged from the"
              + " partial response; not retrying and disclosing its files as not reviewed",
          index + 1, batches.size());
      plan.recordUncoveredFiles(filenamesOf(batch.files()), CallFailureCause.RESPONSE_CUT);
      return null;
    }
    Log.warnf(
        "Batch %d/%d hit the model's response-length cap; not retrying — salvaged %d complete"
            + " finding(s) and %d status(es) from the partial response and disclosing its files as"
            + " partially reviewed",
        index + 1,
        batches.size(),
        salvaged.findings().size(),
        salvaged.previousFindingsStatus().size());
    plan.recordResponseCutFiles(filenamesOf(batch.files()));
    var batchInputs = run.prompts().forBatch(batch, "");
    var partialResponse =
        new ReviewResponse(salvaged.findings(), salvaged.previousFindingsStatus(), null);
    return refineBatchOutcome(index, batch, batchInputs, partialResponse, run);
  }

  private static List<String> filenamesOf(List<GitHubPullRequestClient.FileDiff> files) {
    return files.stream().map(GitHubPullRequestClient.FileDiff::filename).toList();
  }

  /**
   * Degenerate budgeted plan: every reviewable file overflowed the budget, so no review call can
   * carry any diff within it. Sending the uncapped raw diff instead would bypass the budget on
   * exactly the PR it was meant to bound — skip the review call, keep the summary call (it never
   * carries the diff) so the PR still gets its overview, and leave the previous-findings statuses
   * empty: no call saw the diff, so nothing may be marked resolved. The plan's omissions hold
   * APPROVE and disclose the partial review.
   */
  private ReviewResponse summarizeWithoutReview(
      ReviewSession session,
      AiReviewService.PromptInputs promptInputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan,
      ReviewEvidence evidence) {
    Log.warnf(
        "No reviewable file could be sent (%d over the per-call token budget, %d with no patch"
            + " text); skipping the review call",
        plan.omittedFiles().size(), plan.patchlessFiles().size());
    // The same summary step every review ends with, so its degradations apply unchanged: this
    // lane's only AI call is the summary, and whatever becomes of it the review still posts with
    // its omission disclosures. It is the one call made here, so max-ai-calls=1 still affords it.
    // #60: the deterministic scan reads patches, not the budgeted batches, so it still runs, and
    // #939: its findings face the same open-thread guard as the other lanes.
    var mentions = pathMentions(ctx, promptInputs, evidence);
    return withSummary(
        session,
        finish(
            new ReviewResponse(List.of(), List.of(), null),
            new SupersededFindingsCarryover.Carry(
                carriedStillInDiff(ctx, ctx.lineResolver()), List.of(), session),
            ctx,
            ctx.lineResolver(),
            promptInputs.linkedIssues(),
            evidence,
            mentions),
        promptInputs,
        ctx,
        plan,
        mentions);
  }

  /**
   * Keeps a batch's "resolved"/"justified" claims only for prior findings whose file was provably
   * in that batch's diff slice <em>in full</em> — a batch that never saw the fix has no evidence to
   * close the finding, and its claim must not outrank an informed "unresolved". Hunk-clipped files
   * are excluded from the provably-seen set: the batch carried only their leading hunks, and the
   * fix could live in the unseen tail. A status whose prior finding cannot be mapped to a file is
   * demoted too: with no mapping, no batch can prove it saw the finding, and letting the claim
   * through would bypass the scoping entirely (e.g. when the prior context came from the
   * unstructured review-body fallback). "unresolved" always passes — it is the no-evidence default.
   */
  private static List<ReviewResponse.PreviousFindingStatus> scopeStatusesToBatch(
      List<ReviewResponse.PreviousFindingStatus> statuses,
      DiffBudgetPlanner.DiffBatch batch,
      DiffBudgetPlanner.BudgetPlan plan,
      Map<Integer, String> previousFilesById) {
    if (statuses.isEmpty()) {
      return statuses;
    }
    var batchFiles =
        batch.files().stream()
            .map(GitHubPullRequestClient.FileDiff::filename)
            .collect(Collectors.toCollection(HashSet::new));
    plan.clippedFiles().forEach(batchFiles::remove);
    var scoped = new ArrayList<ReviewResponse.PreviousFindingStatus>(statuses.size());
    for (var status : statuses) {
      var closing = statusRank(status.status()) > 0;
      var file = previousFilesById.get(status.id());
      if (closing && (file == null || !batchFiles.contains(file))) {
        scoped.add(
            new ReviewResponse.PreviousFindingStatus(
                status.id(), "unresolved", "finding's file not fully in this batch's diff slice"));
        continue;
      }
      scoped.add(status);
    }
    return scoped;
  }

  /**
   * Bounds the changed-files overview so the summary prompt's fixed sections can never alone exceed
   * the per-call budget — a thousands-of-files PR would otherwise blow it on file names before a
   * single finding is serialized. The overview gets at most half of what remains after the
   * templates and inherited sections (which fit every batch call by construction), leaving the
   * other half for the findings JSON; dropped rows are rolled up by count.
   *
   * <p>The clamp keeps a prefix, so what it drops is the tail — a row the walkthrough renders could
   * in principle be one the summary prompt never saw, leaving it ungrounded (#547). Measured
   * against the largest PR on record (devops-thiago/ThrillhouseBot#532, 170 changed files) at the
   * shipped defaults, that gap does not open: the per-call budget is {@code 48000 * 0.9 - 8192 =
   * 35008} tokens and the summary prompt's fixed sections cost ~1208, so the overview's half share
   * is ~16900 — while all 170 rows cost 5188, under a third of it. Nothing is clamped, and the
   * walkthrough renders at most {@link PrReviewPrompts#MAX_FILE_SUMMARIES} rows, so every rendered
   * row is grounded with a wide margin. Pinned by {@code
   * FindingPipelineTest#aPr532SizedOverviewKeepsFarMoreRowsThanTheWalkthroughRenders}.
   *
   * <p>Only the per-file rows are clampable. The {@linkplain #overviewHeader header block} — the
   * pure-rename rollup and the PR-scope totals — is rendered first precisely so clamping can only
   * take the tail, so a budget too small to hold it withholds the overview outright rather than
   * emitting a rollup note in the header's place (#486 P4). That also keeps the note's count
   * honest: everything it can drop is a file.
   */
  private String clampOverview(
      String header, String fileRows, AiReviewService.PromptInputs promptInputs) {
    var budget = budgetPlanner.perCallInputBudget();
    if (budget == Integer.MAX_VALUE) {
      return header + fileRows;
    }
    var inherited =
        PrReviewPrompts.SUMMARY_SYSTEM
            + PrReviewPrompts.SUMMARY_USER
            + PromptTemplateEscaper.forBudgeting(promptInputs.prContext())
            + PromptTemplateEscaper.forBudgeting(promptInputs.previousFindings())
            + PromptTemplateEscaper.forBudgeting(promptInputs.summaryInstructions());
    // The PR text and previous findings arrive fenced with a fresh draw each review; each section
    // is sized on its own with its fences at the fixed width, so one input clamps the same way
    // every time (#1627).
    var overviewBudget = (budget - tokenCounter.estimateTokens(inherited)) / 2;
    // The per-file rows as lines, empty when there are none — never a single blank row.
    var rows = fileRows.isEmpty() ? new String[0] : fileRows.split("\n");
    // Rollup-note tokens are reserved up front so post-truncation append cannot exceed the share.
    var noteReserve = tokenCounter.estimateTokens(overviewRollupNote(rows.length));
    var headerTokens = tokenCounter.estimateTokens(header);
    if (overviewBudget - noteReserve < headerTokens) {
      return "(list of changed files not included — summary input budget exhausted)\n";
    }
    var sb = new StringBuilder(header);
    var used = headerTokens;
    var listed = 0;
    while (listed < rows.length) {
      var rowTokens = tokenCounter.estimateTokens(rows[listed] + "\n");
      if (used + rowTokens > overviewBudget - noteReserve) {
        break;
      }
      sb.append(rows[listed]).append('\n');
      used += rowTokens;
      listed++;
    }
    if (listed == rows.length) {
      return header + fileRows;
    }
    sb.append(overviewRollupNote(rows.length - listed));
    return sb.toString();
  }

  private static String overviewRollupNote(int notListed) {
    return "(+"
        + notListed
        + " more changed files — overview truncated to fit the summary"
        + " budget)\n";
  }

  /**
   * Serializes the findings for the summary call within the same per-call input budget the batch
   * calls respect — the aggregated JSON of a many-batch PR can otherwise exceed the model context
   * exactly when the expensive batch work already completed. Findings are kept most-severe-first;
   * dropped ones only shrink the summary prose (the verdict's counts derive from the full list).
   */
  private String budgetedFindingsJson(
      List<ReviewResponse.Finding> findings,
      AiReviewService.PromptInputs promptInputs,
      String changedFilesOverview) {
    var budget = budgetPlanner.perCallInputBudget();
    if (budget == Integer.MAX_VALUE) {
      return withTrueTotalsIfIncomplete(findingsJson(findings), findings, findings.size());
    }
    var fixedSections =
        PrReviewPrompts.SUMMARY_SYSTEM
            + PrReviewPrompts.SUMMARY_USER
            + PromptTemplateEscaper.forBudgeting(promptInputs.prContext())
            + changedFilesOverview
            + PromptTemplateEscaper.forBudgeting(promptInputs.previousFindings())
            + PromptTemplateEscaper.forBudgeting(promptInputs.summaryInstructions());
    // trueTotalsNote tokens are reserved up front so post-clamp append cannot exceed the budget.
    var noteReserve =
        findings.isEmpty()
            ? 0
            : tokenCounter.estimateTokens("\n" + trueTotalsNote(findings, findings.size()));
    // Fenced sections are sized at the fence's fixed width, as in clampOverview (#1627).
    var available = budget - tokenCounter.estimateTokens(fixedSections) - noteReserve;
    var kept = new ArrayList<>(findings);
    kept.sort(Comparator.comparingInt(f -> -statusRankForSeverity(f.risk())));
    var json = findingsJson(kept);
    while (!kept.isEmpty() && tokenCounter.estimateTokens(json) > available) {
      kept.remove(kept.size() - 1);
      json = findingsJson(kept);
    }
    if (kept.size() < findings.size()) {
      Log.warnf(
          "Summary call input over budget: serializing %d of %d findings (most severe kept)",
          kept.size(), findings.size());
    }
    return withTrueTotalsIfIncomplete(json, findings, kept.size());
  }

  /**
   * Appends the true-totals note whenever the serialized array shows fewer findings than exist —
   * whether the clamp dropped them or serialization degraded to "[]" ({@link #findingsJson}'s
   * failure fallback). The shown count is derived from the JSON itself, so a degraded "[]" after a
   * clamp still reports every finding as not shown rather than only the clamped ones. The summary
   * model then describes the full review; the verdict and posted findings always use the full list.
   */
  private static String withTrueTotalsIfIncomplete(
      String json, List<ReviewResponse.Finding> findings, int kept) {
    var shown = json.startsWith("[]") ? 0 : kept;
    if (shown >= findings.size()) {
      return json;
    }
    return json + "\n" + trueTotalsNote(findings, findings.size() - shown);
  }

  static String trueTotalsNote(List<ReviewResponse.Finding> findings, int notShown) {
    var critical = 0;
    var high = 0;
    var medium = 0;
    var low = 0;
    for (var finding : findings) {
      switch (statusRankForSeverity(finding.risk())) {
        case 3 -> critical++;
        case 2 -> high++;
        case 1 -> medium++;
        default -> low++;
      }
    }
    return String.format(
        "(+%d more findings not shown — base the summary counts on the true totals:"
            + " %d total, %d critical, %d high, %d medium, %d low)",
        notShown, findings.size(), critical, high, medium, low);
  }

  private static int statusRankForSeverity(String risk) {
    return switch (risk == null ? "" : risk) {
      case "critical" -> 3;
      case "high" -> 2;
      case "medium" -> 1;
      default -> 0;
    };
  }

  /**
   * Merges the per-batch previous-findings statuses into one verdict per prior finding id. A
   * "resolved"/"justified" claim outranks "unresolved": only the batch whose slice contains the
   * finding's file has the evidence to close it (enforced by {@link #scopeStatusesToBatch}), while
   * every other batch reports the finding unresolved simply because its fix is out of that slice.
   */
  static List<ReviewResponse.PreviousFindingStatus> mergeBatchStatuses(
      List<List<ReviewResponse.PreviousFindingStatus>> batchStatuses) {
    var merged = new LinkedHashMap<Integer, ReviewResponse.PreviousFindingStatus>();
    for (var statuses : batchStatuses) {
      for (var status : statuses) {
        var previous = merged.get(status.id());
        if (previous == null || statusRank(status.status()) > statusRank(previous.status())) {
          merged.put(status.id(), status);
        }
      }
    }
    return List.copyOf(merged.values());
  }

  /**
   * How far a status goes towards closing its finding. The status is free text from the model and
   * every later reader takes it in any letter case, so it is ranked that way here too: read
   * case-sensitively, a {@code Resolved} ranked as no close, passed {@link #scopeStatusesToBatch}
   * from a batch that never saw the finding's file, and was then read as a close.
   */
  private static int statusRank(String status) {
    return switch (status == null ? "" : status.toLowerCase(Locale.ROOT)) {
      case "resolved" -> 2;
      case "justified" -> 1;
      default -> 0;
    };
  }

  /**
   * The review call's disclosure of what this pull request changes that its diff deliberately does
   * NOT show: pure renames (excluded by #386), paths the ignore list took out of review scope, and
   * files the token budget could not fit. Without it the model reads absence from its material as
   * absence from the pull request and reports finished work as missing — the walkthrough lists the
   * renamed file while {@code description_gaps} claims the rename the PR body describes is not in
   * the diff (#569).
   *
   * <p>The budgeted path is where this bites, and it is why the disclosure has to be rebuilt here:
   * a batch's text is file sections only, so the rollup {@link
   * ReviewDiffFormatter#buildDiffStringWithStats} puts in the legacy raw diff's header never
   * reaches the call — and budgeting is on by default, so in practice no review call ever saw it.
   * The wording deliberately matches that rollup's ("omitted from AI review"), so the system
   * prompt's rule recognizes either form.
   *
   * <p>Returns empty when nothing was withheld, leaving an ordinary PR's prompt byte-identical.
   * Uses {@code ctx.files()} minus {@code ctx.reviewableFiles()}, which is exactly the material the
   * review call cannot see, so a path withheld for any reason is named rather than only the classes
   * enumerated here.
   */
  private static String withheldMaterialNotice(
      ReviewContextLoader.ReviewContext ctx, DiffBudgetPlanner.BudgetPlan plan) {
    var reviewable = ReviewDiffFormatter.namesOf(ctx.reviewableFiles());
    var rows = new ArrayList<String>();
    for (var file : ctx.files()) {
      if (reviewable.contains(file.filename())) {
        continue;
      }
      rows.add(
          ReviewDiffFormatter.isPureRename(file)
              ? renamePath(file) + " (pure rename — no content change)"
              : ReviewDiffFormatter.nameOnOneLine(file.filename())
                  + " (excluded from review scope by the ignore list)");
    }
    // Planned omissions are reviewable files that did not fit any batch: withheld for a third
    // reason, and just as invisible to this call as the two above.
    rows.addAll(
        plan.omittedFiles().stream()
            .map(ReviewDiffFormatter::nameOnOneLine)
            .map(name -> name + " (exceeded the review call budget)")
            .toList());
    // Patchless files are withheld for a fourth reason (#628): GitHub returned no patch text for
    // them, so there was never any content to send — not a budget problem.
    rows.addAll(
        plan.patchlessFiles().stream()
            .map(ReviewDiffFormatter::nameOnOneLine)
            .map(name -> name + " (no diff content from GitHub — binary, or too large to display)")
            .toList());
    if (rows.isEmpty()) {
      return "";
    }
    var sb =
        new StringBuilder(
            """
            ## Changed files omitted from AI review
            Each path below IS changed by this pull request. Its content is not included in \
            the diff below, so the diff shows nothing about it.
            """);
    for (var row : rows.subList(0, Math.min(rows.size(), MAX_WITHHELD_PATHS))) {
      sb.append("- ").append(row).append('\n');
    }
    if (rows.size() > MAX_WITHHELD_PATHS) {
      sb.append("- (+")
          .append(rows.size() - MAX_WITHHELD_PATHS)
          .append(" more changed files omitted from AI review)\n");
    }
    return sb.append('\n').toString();
  }

  /** "old → new" for a rename that carries its previous path, else the current path alone. */
  private static String renamePath(GitHubPullRequestClient.FileDiff file) {
    var previous = ReviewDiffFormatter.nameOnOneLine(file.previousFilename());
    var current = ReviewDiffFormatter.nameOnOneLine(file.filename());
    return previous == null || previous.isBlank() ? current : previous + " → " + current;
  }

  /**
   * The batch text with each rendered {@code ### path (status, +a -d)} header rewritten to the
   * unified-diff {@code +++ b/path} form {@link HeuristicCodeDetector} scopes files by. Without it
   * the detector sees one unattributed run of added lines: its test-file exclusion stops applying
   * (a fixture regex is not new production logic) and its JavaScript regex-literal signal, which is
   * only enabled for JS/TS paths, never fires. Everything else is passed through verbatim, so the
   * detector reads exactly the added lines the model was given — clipping included.
   */
  static String heuristicScanSource(String batchText) {
    if (batchText == null || batchText.isBlank()) {
      return "";
    }
    var lines = batchText.split("\n", -1);
    var sb = new StringBuilder(batchText.length());
    for (var i = 0; i < lines.length; i++) {
      if (i > 0) {
        sb.append('\n');
      }
      var line = lines[i];
      sb.append(line.startsWith(SECTION_HEADER_PREFIX) ? "+++ b/" + sectionFilename(line) : line);
    }
    return sb.toString();
  }

  /**
   * The path out of a rendered section header, dropping the {@code " (status, +a -d)"} suffix when
   * one is present — the same parse {@link FindingQuoteValidator} does on the same headers.
   */
  private static String sectionFilename(String headerLine) {
    var name = headerLine.substring(SECTION_HEADER_PREFIX.length());
    var suffix = name.lastIndexOf(" (");
    return (suffix > 0 ? name.substring(0, suffix) : name).strip();
  }

  private String findingsJson(List<ReviewResponse.Finding> findings) {
    try {
      return mapper.writeValueAsString(findings);
    } catch (JsonProcessingException e) {
      Log.warn("Failed to serialize aggregated findings for the summary call", e);
      return "[]";
    }
  }

  /**
   * The head of the summary call's changed-files overview, the block {@link #clampOverview} keeps
   * through any clamp: the pure-rename rollup, then the PR-scope totals.
   */
  private static String overviewHeader(ReviewContextLoader.ReviewContext ctx) {
    var header = new StringBuilder();
    // Pure-rename rollup first so clampOverview (keeps a prefix) never drops the disclosure on
    // large multi-call reviews (#386).
    var pureRenames = ReviewDiffFormatter.pureRenameFiles(ctx.files());
    if (!pureRenames.isEmpty()) {
      header.append(ReviewDiffFormatter.formatPureRenameRollup(pureRenames));
    }
    // Scope totals next, ahead of the per-file rows, for the same reason: clamping drops the tail.
    return header.append(changeScopeSummary(ctx)).toString();
  }

  /**
   * The overview's per-file rows, one line each, which {@link #clampOverview} may roll up by count
   * from the tail. Every changed file by name + change counts, so the summary covers files with no
   * findings too. Hunk-clipped files are marked partially analyzed — presenting them with bare
   * change counts would tell the summary they were fully covered when most of the patch was never
   * sent.
   */
  private static String overviewRows(
      ReviewContextLoader.ReviewContext ctx, DiffBudgetPlanner.BudgetPlan plan) {
    var sb = new StringBuilder();
    var omitted = Set.copyOf(plan.omittedFiles());
    var patchless = Set.copyOf(plan.patchlessFiles());
    var uncovered = Set.copyOf(plan.runtimeUncoveredFiles());
    // effectiveClippedFiles drops any clipped file a failed batch left wholly uncovered, so it is
    // disclosed once, as uncovered, not also marked "partially analyzed".
    var clipped = Set.copyOf(plan.effectiveClippedFiles());
    // Files whose batch response was cut but salvaged (#500): kept in the walkthrough with an
    // honest caveat — checked before the clipped marker so a file in both classes is disclosed
    // once, under the stronger (output-side) statement.
    var responseCut = Set.copyOf(plan.responseCutFiles());
    for (var file : ctx.reviewableFiles()) {
      if (ReviewDiffFormatter.namesContain(omitted, file.filename())
          || ReviewDiffFormatter.namesContain(patchless, file.filename())
          || ReviewDiffFormatter.namesContain(uncovered, file.filename())) {
        continue;
      }
      sb.append(ReviewDiffFormatter.nameOnOneLine(file.filename()))
          .append(" (")
          .append(file.status())
          .append(", +")
          .append(file.additions())
          .append(" -")
          .append(file.deletions())
          .append(fileCoverageMarker(file.filename(), responseCut, clipped))
          .append(")")
          // #920: what the file's added lines declare, the summary's evidence of what it does.
          .append(ChangeSymbols.overviewSuffix(file.filename(), file.patch()))
          .append("\n");
    }
    for (var name : plan.omittedFiles()) {
      sb.append(ReviewDiffFormatter.nameOnOneLine(name))
          .append(" (omitted — exceeded the review call budget; not analyzed)\n");
    }
    for (var name : plan.patchlessFiles()) {
      sb.append(ReviewDiffFormatter.nameOnOneLine(name)).append(PATCHLESS_OVERVIEW_NOTE);
    }
    // A file skipped at the spend ceiling is recorded as runtime-uncovered too (it holds approval
    // like any uncovered file), but its cause is a deliberate stop, not a call that failed. The
    // posted disclosure already names the ceiling (ReviewResult.coverageGapClause); labelling it a
    // transient failure here would leave the two surfaces disagreeing about the same files, and
    // this is the one the summary model reads.
    var ceilingSkipped = Set.copyOf(plan.spendCeilingSkippedFiles());
    for (var name : plan.runtimeUncoveredFiles()) {
      sb.append(name)
          .append(
              ReviewDiffFormatter.namesContain(ceilingSkipped, name)
                  ? " (not reviewed — skipped at the review's token spend ceiling"
                      + " (REVIEW_MAX_TOKENS_PER_REVIEW))\n"
                  : " (not reviewed — the review call for it did not complete; treated as"
                      + " uncovered)\n");
    }
    return sb.toString();
  }

  /** The per-file coverage caveat for the summary overview, or empty for full coverage. */
  private static String fileCoverageMarker(
      String filename, Set<String> responseCut, Set<String> clipped) {
    if (ReviewDiffFormatter.namesContain(responseCut, filename)) {
      return " — partially reviewed: the model's response was cut at its length cap; findings up"
          + " to the cut were kept";
    }
    if (ReviewDiffFormatter.namesContain(clipped, filename)) {
      return " — partially analyzed: clipped to fit the review call budget";
    }
    return "";
  }

  /**
   * PR-level scope header for the summary call: the authoritative file/line totals (GitHub's, the
   * same numbers the rendered Changes Overview reports — #298) plus how the change is spread across
   * directories. The summary call never sees the diff, so without these the only cue for how big
   * the change is is a file list the input budget may have clamped — which is how a multi-file
   * decompose got described as one extracted class (#335). Rendered as data, ahead of the per-file
   * rows, so clamping can only take the tail.
   */
  private static String changeScopeSummary(ReviewContextLoader.ReviewContext ctx) {
    var files = VerdictBuilder.overviewFiles(ctx);
    var additions = 0;
    var deletions = 0;
    for (var file : files) {
      additions += file.additions();
      deletions += file.deletions();
    }
    var totals = ctx.prTotals();
    // A non-positive file count means the totals carry nothing usable: fall back to the
    // diff-derived counts rather than announcing a zero-file PR over a non-empty file list.
    var authoritative = totals != null && totals.filesChanged() > 0;
    var filesChanged = authoritative ? totals.filesChanged() : files.size();
    if (authoritative) {
      additions = totals.additions();
      deletions = totals.deletions();
    }
    if (filesChanged <= 0) {
      return "";
    }
    var sb = new StringBuilder();
    sb.append("PR scope (whole pull request): ")
        .append(filesChanged)
        .append(filesChanged == 1 ? " file changed, +" : " files changed, +")
        .append(additions)
        .append(" -")
        .append(deletions)
        .append("\n");
    appendDirectoryBreakdown(sb, files);
    return sb.toString();
  }

  /**
   * "directory: N files (+a -d)" rows, most files first, so a change spread over several packages
   * cannot read as a single-file edit. Bounded so a wide PR cannot crowd out the file list.
   */
  private static void appendDirectoryBreakdown(
      StringBuilder sb, List<GitHubPullRequestClient.FileDiff> files) {
    if (files.isEmpty()) {
      return;
    }
    var byDirectory = new LinkedHashMap<String, int[]>();
    for (var file : files) {
      var stats = byDirectory.computeIfAbsent(directoryOf(file.filename()), key -> new int[3]);
      stats[0]++;
      stats[1] += file.additions();
      stats[2] += file.deletions();
    }
    var rows = new ArrayList<>(byDirectory.entrySet());
    rows.sort(
        Comparator.<Map.Entry<String, int[]>>comparingInt(e -> -e.getValue()[0])
            .thenComparing(Map.Entry::getKey));
    sb.append("Directories touched: ").append(byDirectory.size()).append("\n");
    for (var row : rows.subList(0, Math.min(rows.size(), MAX_SCOPE_DIRECTORIES))) {
      sb.append("- ")
          .append(ReviewDiffFormatter.nameOnOneLine(row.getKey()))
          .append(": ")
          .append(row.getValue()[0])
          .append(row.getValue()[0] == 1 ? " file (+" : " files (+")
          .append(row.getValue()[1])
          .append(" -")
          .append(row.getValue()[2])
          .append(")\n");
    }
    if (rows.size() > MAX_SCOPE_DIRECTORIES) {
      sb.append("- (+").append(rows.size() - MAX_SCOPE_DIRECTORIES).append(" more directories)\n");
    }
  }

  /**
   * The file's parent directory, or a stable label for a path carrying no directory component —
   * which also covers a blank one, and a null one. The directory breakdown runs ahead of the
   * per-file rows, so this is the first place an unnamed file is dereferenced; a file with no path
   * carries no directory component either, so it lands in the same bucket rather than failing the
   * review.
   */
  private static String directoryOf(String path) {
    var slash = path == null ? -1 : path.lastIndexOf('/');
    return slash <= 0 ? "(repository root)" : path.substring(0, slash);
  }

  /**
   * Runs the raw model response through the full post-AI chain. Persisting is left to the summary
   * step that follows ({@link #withSummary}), which stores the response once, with its summary. The
   * {@code lineResolver} is shared with the caller's verdict backstop, so it is passed in rather
   * than built here.
   */
  @SuppressWarnings("java:S107") // One post-AI stage's input per parameter; see the chain below.
  private ReviewResponse refine(
      ReviewSession session,
      ReviewResponse aiResponse,
      String diff,
      AiReviewService.PromptInputs promptInputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver,
      DiffBudgetPlanner.BudgetPlan plan,
      ReviewEvidence evidence) {
    // Evidence, quote validation, framework filter, dedupe, rejection memory, then the verifier.
    aiResponse =
        findingScreen.screenSingleCall(session, aiResponse, diff, promptInputs, plan, evidence);
    // #1320: placed before any later stage reads a finding's line (see the batched lane).
    aiResponse = populateMissingAnchors(aiResponse, lineResolver);
    // #773: the last word on the two graded fields, so the anchored infrastructure classes cannot
    // be re-spread by the verifier's own lowering, and the grade the publisher routes on is the
    // one persisted below for the next round to compare against. The diff's lines let it recognize
    // an unpinned-reference finding anchored on a versioned COPY --from source (#926). Placement
    // above already put the path in the diff's spelling (#1022); diffPathFor keeps the read safe
    // for
    // a path it could not map.
    aiResponse =
        SeverityCalibrator.calibrate(
            aiResponse,
            (file, line) -> lineResolver.getLineText(lineResolver.diffPathFor(file), line));
    return withoutAnsweredOnThePullRequest(aiResponse, ctx, lineResolver);
  }

  /**
   * {@code response} without the findings the pull request has already answered: one that restates
   * a finding a reply settled, one a maintainer cleared from the conversation on an unchanged file,
   * and a lower-confidence new hypothesis on an anchor already dispositioned twice (#726).
   */
  private ReviewResponse withoutAnsweredOnThePullRequest(
      ReviewResponse response,
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver) {
    var kept =
        followUpAnalyzer.dropRepliedDuplicates(
            response,
            ctx.priorAiResponseJsons(),
            ctx.inlineComments(),
            botIdentity,
            ctx.verifiedWriters(),
            lineResolver);
    kept =
        FollowUpAnalyzer.withoutConversationCleared(
            kept,
            ctx.priorAiResponses(),
            ctx.priorRoundStarts(),
            ctx.conversationComments(),
            lineResolver,
            botIdentity,
            ctx.verifiedWriters());
    return FollowUpAnalyzer.withoutPreviouslyLitigated(
        kept,
        ctx.priorAiResponses(),
        ctx.inlineComments(),
        ctx.conversationComments(),
        botIdentity,
        ctx.verifiedWriters());
  }

  /**
   * The carried findings no review call got that may still be posted. No call screened them, so the
   * checks that hold whoever raised a finding are made of them here: one the pull request has
   * already answered is left out ({@link #withoutAnsweredOnThePullRequest}), and so is one whose
   * claim the verifier rejected on this commit, in this review or an earlier one (#711), which a
   * file that is unchanged since would otherwise bring back as verified. One that a rejection only
   * may be the own copy of is kept and no longer stands as verified: it is listed as not confirmed.
   */
  private List<SupersededFindingsCarryover.Placed> carriedNoCallGot(
      SupersededFindingsCarryover.Carry carry,
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver) {
    var noCallGot =
        SupersededFindingsCarryover.gotByNoCall(carry.findings(), carry.answered(), lineResolver);
    if (noCallGot.isEmpty()) {
      return noCallGot;
    }
    var candidates =
        new ReviewResponse(
            noCallGot.stream().map(SupersededFindingsCarryover.Placed::finding).toList(),
            List.of(),
            null);
    var kept =
        findingScreen.withoutCarriedRejectedOnThisHead(
            carry.session(), withoutAnsweredOnThePullRequest(candidates, ctx, lineResolver));
    var doubted = findingScreen.carriedDoubtedOnThisHead(carry.session(), kept);
    return SupersededFindingsCarryover.unconfirmedWhere(
        SupersededFindingsCarryover.among(noCallGot, kept), doubted, ctx.carried().notGot());
  }

  /**
   * What is stored for a round whose result could not be written: valid JSON that reads as no
   * response at all. The round is then in the history as one that could not be read, so the next
   * clean round is held for it ({@link ReviewContextLoader.ReviewContext#priorRoundsUnreadable()}).
   * A review that never reached a result does not come here: it ends as failed, and only completed
   * sessions are in that history. The orchestrator stores the result right before it marks the
   * session completed, so a completed session always has one or this.
   */
  static final String RESULT_NOT_STORED = "null";

  void persistAiResponse(ReviewSession session, ReviewResponse aiResponse) {
    try {
      session.setAiResponseJson(mapper.writeValueAsString(aiResponse));
    } catch (JsonProcessingException e) {
      // Not left as it was: an earlier step's draft would be replayed as this round's result.
      session.setAiResponseJson(RESULT_NOT_STORED);
      Log.warn(
          "Failed to serialize AI response for session persistence; the round is stored as one"
              + " whose result was lost, and the next clean round is held for it",
          e);
    }
  }

  ReviewResponse populateMissingAnchors(ReviewResponse response, DiffLineResolver lineResolver) {
    if (response.findings().isEmpty()) {
      return response;
    }
    var adjusted = new ArrayList<ReviewResponse.Finding>(response.findings().size());
    var changed = false;
    for (ReviewResponse.Finding cited : response.findings()) {
      // #1022: the diff's spelling of the path, persisted with the finding, so the thread GitHub
      // resolves case-sensitively opens and later rounds compare against the same path.
      // #924: then onto the lines its suggestion_old quotes, or without a suggestion block that
      // cannot be placed there.
      var finding =
          onCommentableLine(
              SuggestionAnchor.place(lineResolver.withDiffPath(cited), lineResolver), lineResolver);
      finding = withLineMentionsMoved(finding, cited.line());
      changed |= finding != cited;
      if (finding.suggestionOld() == null || finding.suggestionOld().isBlank()) {
        String fallback = lineResolver.getLineText(finding.file(), finding.line());
        if (fallback != null && !fallback.isBlank()) {
          Log.infof(
              "Populating missing content anchor for finding '%s' (%s:%d)",
              LogSafe.oneLine(finding.title()), LogSafe.oneLine(finding.file()), finding.line());
          adjusted.add(
              finding.with(
                  finding.risk(),
                  finding.confidence(),
                  finding.file(),
                  finding.line(),
                  finding.title(),
                  finding.description(),
                  fallback,
                  finding.suggestionNew()));
          changed = true;
          continue;
        }
      }
      adjusted.add(finding);
    }
    return changed
        ? new ReviewResponse(adjusted, response.previousFindingsStatus(), response.summary())
        : response;
  }

  /**
   * {@code finding} on the line its thread is posted on (#1320): the cited line when the diff can
   * take a comment there, else the nearest such line within {@link
   * DiffLineResolver#NEAR_CITED_LINE} lines. Written back here, before any later stage reads the
   * line, so the summary, the persisted round and the thread agree. A line further from every hunk
   * is kept: the publisher files that finding on the file rather than on code it does not describe.
   */
  private static ReviewResponse.Finding onCommentableLine(
      ReviewResponse.Finding finding, DiffLineResolver lineResolver) {
    var line = lineResolver.resolveRightSideLine(finding.file(), finding.line());
    if (line.isEmpty() || line.getAsInt() == finding.line()) {
      return finding;
    }
    Log.infof(
        "Finding '%s' cites %s:%d, which the diff cannot take a comment on; moving it to line %d",
        LogSafe.oneLine(finding.title()),
        LogSafe.oneLine(finding.file()),
        finding.line(),
        line.getAsInt());
    return atLine(finding, line.getAsInt(), finding.description());
  }

  /** {@code finding} with its own {@code file:line} mentions following a move from {@code from}. */
  private static ReviewResponse.Finding withLineMentionsMoved(
      ReviewResponse.Finding finding, int from) {
    var description =
        LineMentions.moved(finding.description(), finding.file(), from, finding.line());
    return Objects.equals(description, finding.description())
        ? finding
        : atLine(finding, finding.line(), description);
  }

  private static ReviewResponse.Finding atLine(
      ReviewResponse.Finding finding, int line, String description) {
    return finding.with(
        finding.risk(),
        finding.confidence(),
        finding.file(),
        line,
        finding.title(),
        description,
        finding.suggestionOld(),
        finding.suggestionNew());
  }
}
