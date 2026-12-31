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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponseTruncatedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewService;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrReviewPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenSpendCeilingExceededException;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncatedResponseSalvager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * The summary call every review ends with, on every lane (#664), and what becomes of the review
 * when that call is skipped, refused, cut or fails: the changed-files overview and the findings it
 * is given, sized to the per-call input budget, the opt-in summary check (#1078), the description
 * gaps and the overview carried from the previous round, and the one write of the round's result to
 * its session. Extracted from {@link FindingPipeline} (#1787), which runs the review calls and the
 * finding chain and hands the refined findings over; nothing here decides a finding or a status.
 */
@ApplicationScoped
public class SummaryCall {

  /**
   * The category of every line this class logs: {@link FindingPipeline}'s, which these lines
   * carried before the class was split out (#1787) and operators already filter on. Named by its
   * text because the pipeline holds this class, and a reference back would make the two a cycle;
   * {@code SummaryCallTest} holds it to the class's name.
   */
  static final String LOG_CATEGORY = "dev.thiagogonzaga.thrillhousebot.review.FindingPipeline";

  /** Directory rows listed in the scope header before the remainder is rolled up by count. */
  private static final int MAX_SCOPE_DIRECTORIES = 10;

  /**
   * Per-file summary-overview note for a file GitHub returned no patch text for (#628): the honest
   * reason, so the summary model never blames the review budget for it.
   */
  /** Marks an overview row whose file was sent without its content (#1959). */
  private static final String WITHHELD_OVERVIEW_MARKER =
      "; content not included in this review by configuration, so describe it by its path only";

  private static final String PATCHLESS_OVERVIEW_NOTE =
      " (not analyzed — GitHub provided no diff content: binary, or too large to display)\n";

  /**
   * What is stored for a round whose result could not be written: valid JSON that reads as no
   * response at all. The round is then in the history as one that could not be read, so the next
   * clean round is held for it ({@link ReviewContextLoader.ReviewContext#priorRoundsUnreadable()}).
   * A review that never reached a result does not come here: it ends as failed, and only completed
   * sessions are in that history. The orchestrator stores the result right before it marks the
   * session completed, so a completed session always has one or this.
   */
  static final String RESULT_NOT_STORED = "null";

  /**
   * Not the {@code Log} facade, which binds its category to the class holding the call. Spelled
   * {@code log} so {@code LogSafeInvariantTest} reads these calls like any other.
   */
  private final Logger log = Logger.getLogger(LOG_CATEGORY);

  private final AiReviewService aiReviewService;
  private final SummaryVerificationService summaryVerification;
  private final ObjectMapper mapper;
  private final BotIdentity botIdentity;
  private final DiffBudgetPlanner budgetPlanner;
  private final TokenCounter tokenCounter;
  private final ReviewTokenLedger tokenLedger;
  private final TruncatedResponseSalvager salvager;

  @Inject
  public SummaryCall(
      AiReviewService aiReviewService,
      SummaryVerificationService summaryVerification,
      ObjectMapper mapper,
      BotIdentity botIdentity,
      DiffBudgetPlanner budgetPlanner,
      TokenCounter tokenCounter,
      ReviewTokenLedger tokenLedger,
      TruncatedResponseSalvager salvager) {
    this.aiReviewService = aiReviewService;
    this.summaryVerification = summaryVerification;
    this.mapper = mapper;
    this.botIdentity = botIdentity;
    this.budgetPlanner = budgetPlanner;
    this.tokenCounter = tokenCounter;
    this.tokenLedger = tokenLedger;
    this.salvager = salvager;
  }

  /**
   * The summary degradation for a single-call review whose {@code max-ai-calls} allowance of one
   * was spent by the review call (#664): the refined findings are kept and persisted with the
   * counts-only summary, and the skip is recorded on the plan so the posted review names the knob,
   * instead of making a call the operator capped away.
   */
  ReviewResponse summarySkippedAtCallCap(
      ReviewSession session,
      ReviewResponse refined,
      DiffBudgetPlanner.BudgetPlan plan,
      ReviewContextLoader.ReviewContext ctx,
      PromptInputs promptInputs) {
    var carry = carryFor(ctx, promptInputs);
    plan.recordSummaryDegradation(SummaryDegradation.SKIPPED_AT_CALL_CAP);
    log.warnf(
        "Review session %d skips its summary call: REVIEW_MAX_AI_CALLS=1 was spent by the review"
            + " call; keeping the %d findings without a new summary",
        ledgerSessionId(session), refined.findings().size());
    return persistWithSummary(
        session, refined, PriorOverviewCarryover.fillDegraded(ctx, refined.findings()), carry);
  }

  /** What the overview says of a pull request no model was given anything of (#1959). */
  static final String ONLY_WITHHELD_PURPOSE =
      "This pull request changes only files whose content is withheld from AI review by"
          + " configuration.";

  /**
   * The summary of a review that made no model call because every file it could have read is one
   * whose content is withheld (#1959): the findings the fixed rules raised, under a fixed sentence
   * in place of the overview a summary call would have written. Nothing is degraded, so nothing is
   * recorded on the plan.
   */
  ReviewResponse withoutCall(
      ReviewSession session,
      ReviewResponse refined,
      ReviewContextLoader.ReviewContext ctx,
      PromptInputs promptInputs) {
    return persistWithSummary(
        session,
        refined,
        ReviewResponse.Summary.builder().prPurpose(ONLY_WITHHELD_PURPOSE).build(),
        carryFor(ctx, promptInputs));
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
  ReviewResponse withSummary(
      ReviewSession session,
      ReviewResponse refined,
      PromptInputs promptInputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan,
      PathMentions mentions,
      Supplier<String> withheldNotice) {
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
                      summaryVerificationMaterial(refined, inputs, ctx, plan, withheldNotice));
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
    return filled.toBuilder()
        .prPurpose(purposeCut ? null : filled.prPurpose())
        .walkthroughDiagram(diagramCut ? null : filled.walkthroughDiagram())
        .build();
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
      PromptInputs inputs,
      ReviewContextLoader.ReviewContext ctx,
      DiffBudgetPlanner.BudgetPlan plan,
      Supplier<String> withheldNotice) {
    var budget = budgetPlanner.perCallInputBudget();
    var diff =
        plan.budgeted()
            ? Stream.concat(
                    Stream.of(changeScopeSummary(ctx) + withheldNotice.get()),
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
  private static PromptInputs withCarriedGaps(
      PromptInputs promptInputs, DescriptionGapCarryover.Carry carry) {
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
   * listed, checked against the issues this round's prompt links, read or not (#923, #1846),
   * screened against the PR title and description the summary call reads (#946), and held on an
   * unchanged head (#964).
   */
  private DescriptionGapCarryover.Carry carryFor(
      ReviewContextLoader.ReviewContext ctx, PromptInputs promptInputs) {
    return DescriptionGapCarryover.of(
            ctx.conversationComments(),
            botIdentity,
            new TicketContextResolver.LinkedIssues(
                promptInputs.linkedIssues(), promptInputs.linkedIssueSet()),
            PromptTemplateEscaper.unfence(promptInputs.prContext()),
            ctx.previousRoundHeadUnchanged(),
            ctx.priorAiResponses())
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
    log.warnf(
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
      log.warnf(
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
    log.warnf(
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
    log.warnf(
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
            ReviewResponse.builder()
                .findings(refined.findings())
                .previousFindingsStatus(refined.previousFindingsStatus())
                .summary(
                    FindingVerificationService.recount(carry.apply(summary), refined.findings()))
                .build());
    persistAiResponse(session, merged);
    return merged;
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
  private String clampOverview(String header, String fileRows, PromptInputs promptInputs) {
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
      PromptInputs promptInputs,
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
      log.warnf(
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

  private String findingsJson(List<ReviewResponse.Finding> findings) {
    try {
      return mapper.writeValueAsString(findings);
    } catch (JacksonException e) {
      log.warn("Failed to serialize aggregated findings for the summary call", e);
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
          .append(file.withheld() ? WITHHELD_OVERVIEW_MARKER : "")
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

  void persistAiResponse(ReviewSession session, ReviewResponse aiResponse) {
    try {
      session.setAiResponseJson(mapper.writeValueAsString(aiResponse));
    } catch (JacksonException e) {
      // Not left as it was: an earlier step's draft would be replayed as this round's result.
      session.setAiResponseJson(RESULT_NOT_STORED);
      log.warn(
          "Failed to serialize AI response for session persistence; the round is stored as one"
              + " whose result was lost, and the next clean round is held for it",
          e);
    }
  }

  /** The ledger key for a session, as {@link FindingPipeline} keys it. */
  private static long ledgerSessionId(ReviewSession session) {
    return ReviewTokenLedger.keyFor(session);
  }
}
