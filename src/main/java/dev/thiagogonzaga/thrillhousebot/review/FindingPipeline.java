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
import dev.thiagogonzaga.thrillhousebot.config.ReviewExecutorProducer;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubWriteBudget;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponseTruncatedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewService;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The post-AI finding chain: validate quotes, dedupe, verify against the diff, calibrate the graded
 * fields, drop already-replied duplicates, backfill missing content anchors, and persist the
 * response. Extracted from {@code ReviewOrchestrator}; the ordering is preserved verbatim — quote
 * validation runs before dedupe so a merged finding cannot inherit a phantom quote while a verbatim
 * sibling is discarded. The checks against the call's own material, up to and including the
 * verifier, are {@link FindingScreen}'s; the summary call every lane ends with, its degradations
 * and the write of the round's result are {@link SummaryCall}'s; this class runs the review calls
 * and the finding chain between the two.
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

  /** Withheld paths named in the review call's notice before the rest is rolled up by count. */
  private static final int MAX_WITHHELD_PATHS = 20;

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
      PromptInputs template, String withheldNotice, ReviewDimensionRouter router) {

    PromptInputs forBatch(DiffBudgetPlanner.DiffBatch batch, String baseComparison) {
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
    private static PromptInputs withDiff(
        PromptInputs base,
        String diff,
        String baseComparison,
        String repoInstructions,
        String reviewSystemPrompt) {
      return base.toBuilder()
          .diff(diff)
          .baseComparison(baseComparison)
          .repoInstructions(repoInstructions)
          .reviewSystemPrompt(reviewSystemPrompt)
          .build();
    }
  }

  private final AiReviewService aiReviewService;
  private final FindingScreen findingScreen;
  private final FindingDeduplicator deduplicator;
  private final FollowUpAnalyzer followUpAnalyzer;
  private final BotIdentity botIdentity;
  private final DiffBudgetPlanner budgetPlanner;
  private final ReviewTokenLedger tokenLedger;
  private final TruncatedResponseSalvager salvager;
  private final ReviewDimensionRouter dimensionRouter;
  private final SecurityScan securityScan;
  private final SummaryCall summaryCall;
  private final ModelRouter modelRouter;

  @Inject
  public FindingPipeline(
      AiReviewService aiReviewService,
      FindingScreen findingScreen,
      FindingDeduplicator deduplicator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      DiffBudgetPlanner budgetPlanner,
      ReviewTokenLedger tokenLedger,
      TruncatedResponseSalvager salvager,
      ReviewDimensionRouter dimensionRouter,
      SecurityScan securityScan,
      SummaryCall summaryCall,
      ModelRouter modelRouter) {
    this.aiReviewService = aiReviewService;
    this.findingScreen = findingScreen;
    this.deduplicator = deduplicator;
    this.followUpAnalyzer = followUpAnalyzer;
    this.botIdentity = botIdentity;
    this.budgetPlanner = budgetPlanner;
    this.tokenLedger = tokenLedger;
    this.salvager = salvager;
    this.dimensionRouter = dimensionRouter;
    this.securityScan = securityScan;
    this.summaryCall = summaryCall;
    this.modelRouter = modelRouter;
  }

  /**
   * Calls the model on the assembled prompt, runs the raw response through the full post-AI chain
   * ({@link FindingScreen#screenSingleCall}, then {@link #refine}), then makes the summary call on
   * the refined findings ({@link #withSummary}) — the same review → refine → summary shape the
   * multi-call lane has (#664). The {@code lineResolver} is shared with the verdict backstop, so
   * the caller builds it once and passes it in. A budgeted plan is authoritative for what the model
   * sees: even a single batch sends the planned (possibly hunk-clipped) text, never the uncapped
   * raw diff — otherwise the budget would be bypassed in exactly the oversized-file case that
   * motivated clipping. The legacy uncapped {@code ctx.diff()} is only sent when budgeting is
   * explicitly disabled.
   */
  ReviewResponse run(
      ReviewSession session,
      PromptInputs promptInputs,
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
      PromptInputs promptInputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan,
      DiffLineResolver lineResolver,
      ReviewEvidence evidence) {
    if (plan.multiCall()) {
      return runMultiCall(session, promptInputs, ctx, plan, lineResolver, evidence);
    }
    if (ctx.onlyWithheldFiles()) {
      return checkedWithoutModel(session, promptInputs, ctx, evidence);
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
      evidence
          .criterionVerdicts()
          .collect(securityScan.scrubbed(aiResponse.linkedIssueCriteria(), ctx.scanFiles()));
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
      aiResponse =
          ReviewResponse.builder()
              .findings(aiResponse.findings())
              .previousFindingsStatus(scoped)
              .summary(aiResponse.summary())
              .build();
    }
    // #60: the deterministic scan's findings join after verification, so no model grades them.
    var mentions = pathMentions(ctx, promptInputs, evidence);
    aiResponse = SupersededFindingsCarryover.joined(aiResponse, carried, call, lineResolver);
    // Evidence, quote validation, framework filter, dedupe, rejection memory, then the verifier.
    aiResponse =
        findingScreen.screenSingleCall(
            session, aiResponse, quoteSource, singleInputs, plan, evidence);
    var refined =
        finish(
            refine(aiResponse, ctx, lineResolver),
            new SupersededFindingsCarryover.Carry(carried, List.of(call), session),
            ctx,
            lineResolver,
            promptInputs.linkedIssues(),
            evidence,
            mentions);
    if (budgetPlanner.callCapLeavesNoSummaryCall()) {
      return summaryCall.summarySkippedAtCallCap(session, refined, plan, ctx, promptInputs);
    }
    return withSummary(session, refined, promptInputs, ctx, plan, mentions);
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
    return ReviewResponse.builder()
        .findings(salvaged.findings())
        .previousFindingsStatus(salvaged.previousFindingsStatus())
        .build();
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
      PromptInputs promptInputs,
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
              .mapToObj(
                  i ->
                      CompletableFuture.supplyAsync(
                          GitHubWriteBudget.carrying(() -> processBatch(i, run)), executor))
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

    var aggregated =
        ReviewResponse.builder()
            .findings(allFindings)
            .previousFindingsStatus(mergeBatchStatuses(batchStatuses))
            .build();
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
            ctx,
            lineResolver,
            VerdictBuilder.renameTargets(ctx.files()),
            botIdentity,
            (finding, round) ->
                securityScan.reportsCarriedStandInSecret(finding, round, lineResolver)));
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
    // Placing keeps each finding and their order, so the two lists go side by side. Their text and
    // line are of the head they were raised on, whose diff is not kept, so what this head holds at
    // that line is not read as what a mention of it names (#1706).
    var placed =
        populateMissingAnchors(
                ReviewResponse.builder()
                    .findings(
                        present.stream().map(SupersededFindingsCarryover.Placed::finding).toList())
                    .build(),
                lineResolver,
                new DiffLineResolver(Map.of()))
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
      ReviewContextLoader.ReviewContext ctx, PromptInputs promptInputs, ReviewEvidence evidence) {
    return PathMentions.of(
        ctx.files(),
        Objects.requireNonNullElse(promptInputs.prContext(), "")
            + "\n"
            + Objects.requireNonNullElse(promptInputs.linkedIssues(), ""),
        evidence.citedLocations()::repositoryPaths);
  }

  /**
   * The summary step every lane ends with: {@link SummaryCall#withSummary}, given the {@linkplain
   * #withheldMaterialNotice withheld-material notice} the review calls carried so the opt-in
   * summary check reads the same disclosure they did. Handed over unbuilt: it is built where the
   * check reads it, as it was when the check was here, and not at all with the check off.
   */
  private ReviewResponse withSummary(
      ReviewSession session,
      ReviewResponse refined,
      PromptInputs promptInputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan,
      PathMentions mentions) {
    var summarized =
        summaryCall.withSummary(
            session,
            refined,
            promptInputs,
            ctx,
            plan,
            mentions,
            () -> withheldMaterialNotice(ctx, plan));
    var scrubbed = securityScan.withScrubbedSummary(summarized, ctx.scanFiles());
    if (scrubbed != summarized) {
      persistAiResponse(session, scrubbed);
    }
    return scrubbed;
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
    run.evidence()
        .criterionVerdicts()
        .collect(securityScan.scrubbed(batchResponse.linkedIssueCriteria(), run.ctx().scanFiles()));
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
      PromptInputs batchInputs,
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
  private static String prText(PromptInputs inputs) {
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
        ReviewResponse.builder()
            .findings(salvaged.findings())
            .previousFindingsStatus(salvaged.previousFindingsStatus())
            .build();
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
      PromptInputs promptInputs,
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
            ReviewResponse.builder().build(),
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
   * The review of a pull request that changes only files whose content is withheld from the model
   * (#1959): no call is made, the review call and the summary call included, since a call would be
   * given the files' names and nothing to read. The fixed rules and the scan still read the files
   * in {@link #finish}, and their findings face the same open-thread guard as on the other lanes.
   */
  private ReviewResponse checkedWithoutModel(
      ReviewSession session,
      PromptInputs promptInputs,
      ReviewContextLoader.ReviewContext ctx,
      ReviewEvidence evidence) {
    Log.infof(
        "Every reviewable file (%d) has its content withheld from the model; making no model call",
        ctx.reviewableFiles().size());
    var mentions = pathMentions(ctx, promptInputs, evidence);
    return summaryCall.withoutCall(
        session,
        finish(
            ReviewResponse.builder().build(),
            new SupersededFindingsCarryover.Carry(
                carriedStillInDiff(ctx, ctx.lineResolver()), List.of(), session),
            ctx,
            ctx.lineResolver(),
            promptInputs.linkedIssues(),
            evidence,
            mentions),
        ctx,
        promptInputs);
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

  /**
   * Runs the screened single-call response ({@link FindingScreen#screenSingleCall}, which the
   * caller runs first) through the rest of the post-AI chain. Persisting is left to the summary
   * step that follows ({@link #withSummary}), which stores the response once, with its summary. The
   * {@code lineResolver} is shared with the caller's verdict backstop, so it is passed in rather
   * than built here.
   */
  private ReviewResponse refine(
      ReviewResponse aiResponse,
      ReviewContextLoader.ReviewContext ctx,
      DiffLineResolver lineResolver) {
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
    var conversation = ConversationComments.of(ctx, botIdentity);
    kept =
        FollowUpAnalyzer.withoutConversationCleared(
            kept,
            ctx.priorAiResponses(),
            conversation,
            lineResolver,
            botIdentity,
            ctx.verifiedWriters());
    return FollowUpAnalyzer.withoutPreviouslyLitigated(
        kept,
        ctx.priorAiResponses(),
        ctx.inlineComments(),
        conversation,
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
        ReviewResponse.builder()
            .findings(noCallGot.stream().map(SupersededFindingsCarryover.Placed::finding).toList())
            .build();
    var kept =
        findingScreen.withoutCarriedRejectedOnThisHead(
            carry.session(), withoutAnsweredOnThePullRequest(candidates, ctx, lineResolver));
    var doubted = findingScreen.carriedDoubtedOnThisHead(carry.session(), kept);
    return SupersededFindingsCarryover.unconfirmedWhere(
        SupersededFindingsCarryover.among(noCallGot, kept), doubted, ctx.carried().notGot());
  }

  /** Stores {@code aiResponse} as the session's result for this round ({@link SummaryCall}). */
  void persistAiResponse(ReviewSession session, ReviewResponse aiResponse) {
    summaryCall.persistAiResponse(session, aiResponse);
  }

  /**
   * {@code response} with each finding on the line its thread is posted on, its mentions of the
   * line it was cited at in step, and a missing content anchor filled in.
   */
  ReviewResponse populateMissingAnchors(ReviewResponse response, DiffLineResolver lineResolver) {
    return populateMissingAnchors(response, lineResolver, lineResolver);
  }

  /**
   * @param citedLines the diff whose lines the findings' descriptions cite
   */
  private static ReviewResponse populateMissingAnchors(
      ReviewResponse response, DiffLineResolver lineResolver, DiffLineResolver citedLines) {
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
      finding =
          withLineMentionsMoved(
              finding,
              cited.line(),
              citedLines.getLineText(finding.file(), cited.line()),
              lineResolver);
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
        ? ReviewResponse.builder()
            .findings(adjusted)
            .previousFindingsStatus(response.previousFindingsStatus())
            .summary(response.summary())
            .build()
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

  /**
   * {@code finding} with its own {@code file:line} mentions following a move from {@code from}. A
   * mention beside a quote of {@code oldLine}, the text of that line, stays (#1706); when that is
   * null, nothing tells what is on the line and every mention follows.
   */
  private static ReviewResponse.Finding withLineMentionsMoved(
      ReviewResponse.Finding finding, int from, String oldLine, DiffLineResolver lineResolver) {
    var description =
        LineMentions.moved(
            finding.description(),
            finding.file(),
            from,
            finding.line(),
            oldLine,
            placedCode(finding, lineResolver));
    return Objects.equals(description, finding.description())
        ? finding
        : atLine(finding, finding.line(), description);
  }

  /** The code {@code finding} sits on: the line it is placed on and the lines it quotes. */
  private static String placedCode(ReviewResponse.Finding finding, DiffLineResolver lineResolver) {
    return Objects.toString(finding.suggestionOld(), "")
        + "\n"
        + Objects.toString(lineResolver.getLineText(finding.file(), finding.line()), "");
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
