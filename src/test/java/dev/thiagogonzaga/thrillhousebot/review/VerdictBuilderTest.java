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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReasoningStepDown;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

/**
 * Unit tests for {@link VerdictBuilder#build}'s truncation accounting: the disclosed omitted count
 * must reflect what was actually sent — plan omissions when budgeting is on, the legacy line-cap
 * count when it is off — never the sum of both.
 */
class VerdictBuilderTest {

  private final FollowUpAnalyzer followUpAnalyzer = mock(FollowUpAnalyzer.class);
  private final PrSummaryGenerator summaryGenerator = mock(PrSummaryGenerator.class);

  private final VerdictBuilder builder =
      new VerdictBuilder(
          summaryGenerator,
          followUpAnalyzer,
          BotIdentity.from(List.of("thrillhousebot[bot]")),
          BlockingStrictness.BALANCED);

  {
    lenient()
        .when(
            followUpAnalyzer.unresolvedFindings(
                org.mockito.ArgumentMatchers
                    .<java.util.List<
                            dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.Finding>>
                        any(),
                any()))
        .thenReturn(List.of());
    lenient()
        .when(followUpAnalyzer.supersedeVanished(any(), any(), any(), any()))
        .thenAnswer(
            inv -> {
              List<?> statuses = inv.getArgument(1);
              return statuses == null ? List.of() : statuses;
            });
    lenient()
        .when(followUpAnalyzer.addUnreportedVanished(any(), any(), any(), any()))
        .thenAnswer(
            inv -> {
              List<?> statuses = inv.getArgument(1);
              return statuses == null ? List.of() : statuses;
            });
    lenient()
        .when(
            followUpAnalyzer.recheckDeclines(
                any(FollowUpAnalyzer.PreviousRound.class),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()))
        .thenAnswer(
            inv -> {
              List<?> statuses = inv.getArgument(1);
              return statuses == null ? List.of() : statuses;
            });
    lenient()
        .when(followUpAnalyzer.clearNamedInConversation(any(), any(), any(), any(), any()))
        .thenAnswer(
            inv -> {
              List<?> statuses = inv.getArgument(1);
              return statuses == null ? List.of() : statuses;
            });
    lenient()
        .when(summaryGenerator.generate(any(PrSummaryGenerator.SummaryRequest.class), any()))
        .thenReturn("");
  }

  /** A context whose legacy diff render dropped {@code lineCapOmitted} files. */
  private static ReviewContextLoader.ReviewContext contextWithLineCapOmissions(int lineCapOmitted) {
    return contextWithLineCapOmissions(
        lineCapOmitted,
        List.of(
            FileDiff.builder("a.java")
                .status("modified")
                .additions(1)
                .changes(1)
                .patch("")
                .build()));
  }

  /** Same context with a caller-supplied reviewable-file list. */
  private static ReviewContextLoader.ReviewContext contextWithLineCapOmissions(
      int lineCapOmitted, List<FileDiff> reviewableFiles) {
    return contextWithLineCapOmissions(lineCapOmitted, List.of(), reviewableFiles);
  }

  /** Same context with caller-supplied pull-request and reviewable-file lists. */
  private static ReviewContextLoader.ReviewContext contextWithLineCapOmissions(
      int lineCapOmitted, List<FileDiff> files, List<FileDiff> reviewableFiles) {
    return ReviewContextLoader.ReviewContext.builder(files, () -> new DiffLineResolver(Map.of()))
        .diff("diff")
        .omittedFiles(lineCapOmitted)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .reviewableFiles(reviewableFiles)
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  private static final ReviewResponse CLEAN_RESPONSE = ReviewResponse.builder().build();

  /**
   * A response posting {@code posted} low-risk model findings of which {@code verified} carry a
   * verdict: the rest are marked unverified, as the verifier's fail-open path marks them (#885).
   */
  private static ReviewResponse postedFindings(int posted, int verified) {
    var findings = new ArrayList<ReviewResponse.Finding>();
    for (var i = 0; i < posted; i++) {
      var finding =
          ReviewResponse.Finding.builder()
              .risk("low")
              .confidence("medium")
              .file("a.java")
              .line(i + 1)
              .title("Finding " + i)
              .description("d")
              .build();
      findings.add(i < verified ? finding : FindingVerificationService.markUnscreened(finding));
    }
    return ReviewResponse.builder().findings(findings).build();
  }

  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);

  @Test
  void summaryPurposeInputsKeepPathsForFilesOmittedFromTheWalkthrough() {
    var visible =
        FileDiff.builder("src/main/Fee.java")
            .status("modified")
            .additions(1)
            .changes(1)
            .patch("")
            .build();
    var omitted = FileDiff.builder("src/test/FeeTest.java").status("modified").patch("").build();
    var ctx = contextWithLineCapOmissions(0, List.of(visible, omitted), List.of(visible, omitted));
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("src/test/FeeTest.java"))
            .build();

    builder.build(
        ctx,
        CLEAN_RESPONSE,
        CI_CLEAR,
        plan,
        "claims",
        CiFailureCitations.NONE,
        new VerdictBuilder.LinkedIssueContext("", BaseCodeCitations.NONE, List.of(), ""));

    var sources = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryInputs.class);
    verify(summaryGenerator)
        .generate(any(PrSummaryGenerator.SummaryRequest.class), sources.capture());
    assertEquals(
        List.of("src/main/Fee.java", "src/test/FeeTest.java"), sources.getValue().purposePaths());
  }

  @Test
  void theSummaryGetsTheCriteriaTheStoredRoundsAndThisOneLeaveUnmet() {
    var small = "Batches larger than 500 rows are rejected with HTTP 413";
    var large = "Batches larger than 5000 rows are rejected with HTTP 400";
    var section =
        "Issues this pull request is linked to: #12\n\n### Issue #12: Batch import\nLinked by: a"
            + " closing keyword in the PR body\nAcceptance criteria (from the issue):\n- [ ] "
            + small
            + "\n- [ ] "
            + large
            + "\n";
    var earlier = new ReviewResponse.CriterionVerdict(large, "unmet", "no cap at all", "#12", "h");
    var thisRound = new ReviewResponse.CriterionVerdict(small, "unmet", "no row check", "#12", "h");
    var ctx = contextAfterAnOverviewOnTheSameHead(true, List.of(earlier));
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

    // The response carries this round's verdicts as the orchestrator stores them, and the
    // context names the head under review, which is the head both were given on.
    builder.build(
        ctx,
        CLEAN_RESPONSE.withLinkedIssueCriteria(List.of(thisRound)),
        CI_CLEAR,
        plan,
        "claims",
        CiFailureCitations.NONE,
        new VerdictBuilder.LinkedIssueContext(section, BaseCodeCitations.NONE, List.of(), "H"));

    var sources = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryInputs.class);
    verify(summaryGenerator)
        .generate(any(PrSummaryGenerator.SummaryRequest.class), sources.capture());
    assertEquals(List.of(thisRound, earlier), sources.getValue().descriptionSources().records());

    // On another head the stored round does not speak; this round's verdict is its own.
    builder.build(
        ctx,
        CLEAN_RESPONSE.withLinkedIssueCriteria(List.of(thisRound)),
        CI_CLEAR,
        plan,
        "claims",
        CiFailureCitations.NONE,
        new VerdictBuilder.LinkedIssueContext(section, BaseCodeCitations.NONE, List.of(), "other"));
    verify(summaryGenerator, times(2))
        .generate(any(PrSummaryGenerator.SummaryRequest.class), sources.capture());
    assertEquals(List.of(thisRound), sources.getValue().descriptionSources().records());
  }

  @Test
  void theLinkedIssueSectionReachesTheSummaryOnItsOwn() {
    // #1093: the section's criteria are read from the linked-issue text alone, never from the
    // claim text, which the PR body is part of.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    var linked = "Issues this pull request is linked to: #7\n";

    builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan, "claims", CiFailureCitations.NONE, linked);

    var sources = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryInputs.class);
    verify(summaryGenerator)
        .generate(any(PrSummaryGenerator.SummaryRequest.class), sources.capture());
    assertEquals(linked, sources.getValue().descriptionSources().linkedIssues());
    assertEquals("claims", sources.getValue().descriptionSources().claimText());
  }

  @Test
  void budgetedReviewDisclosesOnlyThePlanOmissions() {
    var ctx = contextWithLineCapOmissions(3);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .build();

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(1, result.omittedFiles());
    assertTrue(result.truncated());
  }

  @Test
  void budgetedReviewWithFullCoverageIsNotTruncated() {
    var ctx = contextWithLineCapOmissions(3);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(0, result.omittedFiles());
    assertFalse(result.truncated());
    assertEquals(ReviewState.APPROVE, result.reviewState());
  }

  @Test
  void aPatchlessFileHoldsApprovalAndIsDisclosedAsMissingContentNotAsOverBudget() {
    // #628: a file GitHub returned no patch for was never a candidate for the budget. It must
    // still hold APPROVE and be disclosed by name, but under its own reason — telling the reader
    // the review ran out of room points them at raising a budget that would change nothing.
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .patchlessFiles(List.of("assets/logo.png"))
            .build();

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(1, result.omittedFiles());
    assertTrue(result.truncated());
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertEquals(List.of(), result.truncation().omittedFileNames());
    assertEquals(List.of("assets/logo.png"), result.truncation().patchlessFileNames());
    var summary = result.summaryMarkdown();
    assertTrue(
        summary.contains(
            "1 file(s) could not be reviewed because GitHub provided no diff content for them"
                + " — binary files, or text diffs too large to display (`assets/logo.png`)"),
        summary);
    assertFalse(summary.contains("review budget"), summary);
    var checkSummary = CheckSummaries.of(result);
    assertTrue(checkSummary.contains("1 file(s) without diff content from GitHub"), checkSummary);
  }

  @Test
  void aBudgetOmissionAndAPatchlessFileAreDisclosedUnderTheirOwnReasons() {
    // The two classes coexist in one review: the true budget omission keeps the budget wording,
    // the patchless file gets its own clause, and neither claims the other's file.
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .patchlessFiles(List.of("assets/logo.png"))
            .build();

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(2, result.omittedFiles());
    var summary = result.summaryMarkdown();
    assertTrue(
        summary.contains(
            "1 file(s) were omitted entirely (`big.java`) because the diff exceeded the review"
                + " budget"),
        summary);
    assertTrue(summary.contains("no diff content for them"), summary);
    assertTrue(summary.contains("(`assets/logo.png`)"), summary);
  }

  @Test
  void aLongListOfFailedFilesNamesTheCauseAndListsEveryFileUnderTheBanner() {
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    var failed = IntStream.rangeClosed(1, 12).mapToObj(i -> "failed" + i + ".java").toList();
    plan.recordUncoveredFiles(failed, CallFailureCause.TIMED_OUT);

    var summary = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan).summaryMarkdown();

    assertTrue(
        summary.contains(
            "12 file(s) were not reviewed because the review call for them did not complete: the"
                + " call timed out (`failed1.java`"),
        summary);
    assertTrue(summary.contains("+2 more"), summary);
    assertTrue(summary.contains("<summary>All 12 files not fully reviewed</summary>"), summary);
    assertTrue(summary.contains("- `failed12.java`: not reviewed, the call timed out"), summary);
  }

  @Test
  void aFailedBatchsRuntimeUncoveredFilesHoldApprovalAndAreDisclosedAsCallFailures() {
    // Lead#3 + #655: a batch that failed all its retries records its files on the shared plan. The
    // verdict reads that same instance and must gate approval on them exactly like a planned
    // omission — but the disclosure must say the review call did not complete, not blame the diff
    // budget, so the banner agrees with the summary overview's per-file note.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordUncoveredFiles(List.of("failed.java"));

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(1, result.omittedFiles());
    assertTrue(result.truncated());
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertEquals(List.of(), result.truncation().omittedFileNames());
    assertEquals(List.of("failed.java"), result.truncation().callFailedFileNames());
    assertTrue(
        result
            .summaryMarkdown()
            .contains(
                "1 file(s) were not reviewed because the review call for them did not complete"
                    + " (`failed.java`)"),
        result.summaryMarkdown());
    assertFalse(result.summaryMarkdown().contains("review budget"), result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("1 file(s) not reviewed (review call did not complete)"),
        checkSummary);
  }

  @Test
  void aRuntimeUncoveredFileThatWasAlsoClippedIsCountedOnceAsACallFailure() {
    // No double-count: a clipped file whose batch then failed is reported as not reviewed, not
    // also as partially analyzed.
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .clippedFiles(List.of("f.java"))
            .build();
    plan.recordUncoveredFiles(List.of("f.java"));

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(1, result.omittedFiles());
    assertTrue(
        result
            .summaryMarkdown()
            .contains("not reviewed because the review call for them did not complete (`f.java`)"),
        result.summaryMarkdown());
    assertFalse(result.summaryMarkdown().contains("partially analyzed"), result.summaryMarkdown());
  }

  @Test
  void aPlannedOmissionAndACallFailureAreDisclosedUnderTheirOwnReasons() {
    // #655: the two classes coexist in one review — the planned omission keeps the budget wording,
    // the failed call gets its own clause, and neither file is listed twice.
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .build();
    plan.recordUncoveredFiles(List.of("failed.java"));

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(2, result.omittedFiles());
    assertEquals(List.of("big.java"), result.truncation().omittedFileNames());
    assertEquals(List.of("failed.java"), result.truncation().callFailedFileNames());
    var summary = result.summaryMarkdown();
    assertTrue(summary.contains("omitted entirely (`big.java`)"), summary);
    assertTrue(
        summary.contains(
            "1 file(s) were not reviewed because the review call for them did not complete"
                + " (`failed.java`)"),
        summary);
  }

  @Test
  void aSpendCeilingSkipIsNotAlsoDisclosedAsACallFailure() {
    // Ceiling skips flow through recordUncoveredFiles too, but their cause is a deliberate stop —
    // the call-failed clause must not claim them.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordSpendCeilingSkippedFiles(List.of("skipped.java"));

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(List.of("skipped.java"), result.truncation().spendCeilingSkippedFileNames());
    assertEquals(List.of(), result.truncation().callFailedFileNames());
    assertFalse(result.summaryMarkdown().contains("did not complete"), result.summaryMarkdown());
  }

  @Test
  void spendCeilingSkippedFilesAreDisclosedWithTheCeilingAsTheReason() {
    // #499: a batch skipped at the token spend ceiling withholds coverage like any runtime gap —
    // holds approval, counts as omitted — but the rendered disclosure must name the ceiling (a
    // spend limit with its own knob), not the diff budget, as the reason.
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .build();
    plan.recordSpendCeilingSkippedFiles(List.of("skipped.java"));

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(2, result.omittedFiles());
    assertTrue(result.truncated());
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertEquals(List.of("big.java"), result.truncation().omittedFileNames());
    assertEquals(List.of("skipped.java"), result.truncation().spendCeilingSkippedFileNames());
    assertTrue(
        result.summaryMarkdown().contains("omitted entirely (`big.java`)"),
        result.summaryMarkdown());
    assertTrue(
        result
            .summaryMarkdown()
            .contains(
                "1 file(s) were not reviewed because the review's token spend ceiling"
                    + " (REVIEW_MAX_TOKENS_PER_REVIEW) was reached (`skipped.java`)"),
        result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(checkSummary.contains("1 file(s) skipped at the token spend ceiling"), checkSummary);
  }

  @Test
  void responseCutFilesAreDisclosedAsPartiallyReviewedAndHoldApproval() {
    // #500: a batch whose response was cut but salvaged is a third kind of partial coverage — the
    // files were reviewed up to the cut and the findings kept, so the disclosure must say the
    // response was cut (naming the cap), hold approval, and NOT list the files as "not reviewed".
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordResponseCutFiles(List.of("cut.java"));

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(1, result.omittedFiles());
    assertTrue(result.truncated());
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertEquals(List.of("cut.java"), result.truncation().responseCutFileNames());
    assertTrue(
        result
            .summaryMarkdown()
            .contains(
                "1 file(s) were only partially reviewed because the model's response was cut at"
                    + " its length cap (max-output-tokens) — findings up to the cut were kept"
                    + " (`cut.java`)"),
        result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("1 file(s) partially reviewed (response cut at the length cap)"),
        checkSummary);
  }

  @Test
  void aResponseCutFileThatWasAlsoClippedIsDisclosedOnceAsPartiallyReviewed() {
    // A clipped file's batch can also have its response cut. One file, one disclosure: the
    // stronger (output-side) statement wins, and the file is never counted twice.
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .clippedFiles(List.of("c.java"))
            .build();
    plan.recordResponseCutFiles(List.of("c.java"));

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(1, result.omittedFiles());
    assertEquals(List.of(), result.truncation().clippedFileNames());
    assertEquals(List.of("c.java"), result.truncation().responseCutFileNames());
    assertFalse(result.summaryMarkdown().contains("partially analyzed"), result.summaryMarkdown());
  }

  @Test
  void aSummaryOnlyCutIsDisclosedWithoutHoldingApproval() {
    // #500 scope A: the summary call's response was cut but every batch succeeded — the findings
    // are complete, so approval must not be held, but the posted review must say the summary was
    // shortened (naming both knobs) instead of leaving the cut log-only.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordSummaryDegradation(SummaryDegradation.RESPONSE_CUT);

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(0, result.omittedFiles());
    assertFalse(result.truncated());
    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertEquals(SummaryDegradation.RESPONSE_CUT, result.truncation().summaryDegradation());
    assertTrue(
        result.summaryMarkdown().contains("**Summary shortened.**"), result.summaryMarkdown());
    assertTrue(
        result.summaryMarkdown().contains("REVIEW_CONCISE_MAX_OUTPUT_TOKENS"),
        result.summaryMarkdown());
    // The partial-review banner's framing (findings cover only part of the diff) would overstate
    // a summary-only cut.
    assertFalse(result.summaryMarkdown().contains("partial review"), result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("The summary was shortened (response cut at the length cap)."),
        checkSummary);
  }

  @Test
  void aCeilingSkippedSummaryIsDisclosedWithoutHoldingApproval() {
    // #518: the ceiling flavor of the summary degradation — every batch succeeded, the summary
    // call was skipped at the token spend ceiling. Like the summary-only cut, the findings are
    // complete: approval must not be held, but the posted review must name the ceiling instead of
    // leaving the degradation log-only.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordSummaryDegradation(SummaryDegradation.SKIPPED_AT_CEILING);

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(0, result.omittedFiles());
    assertFalse(result.truncated());
    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertEquals(SummaryDegradation.SKIPPED_AT_CEILING, result.truncation().summaryDegradation());
    assertTrue(result.summaryMarkdown().contains("**Summary skipped.**"), result.summaryMarkdown());
    assertTrue(
        result.summaryMarkdown().contains("REVIEW_MAX_TOKENS_PER_REVIEW"),
        result.summaryMarkdown());
    // The partial-review banner's framing (findings cover only part of the diff) would overstate
    // a summary-only degradation.
    assertFalse(result.summaryMarkdown().contains("partial review"), result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("The summary was skipped (token spend ceiling reached)."),
        checkSummary);
  }

  @Test
  void aFailedSummaryIsDisclosedWithoutHoldingApproval() {
    // #851: every batch succeeded and the summary call failed its retries. The findings are
    // complete, so approval is not held, but the counts-only summary must say why it is one.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordSummaryDegradation(SummaryDegradation.SUMMARY_FAILED);

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertFalse(result.truncated());
    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertEquals(SummaryDegradation.SUMMARY_FAILED, result.truncation().summaryDegradation());
    assertTrue(
        result
            .summaryMarkdown()
            .contains(
                "> ⚠️ **Summary unavailable.** The summary call failed after its retries, so"
                    + " only the finding counts are shown — the findings themselves are"
                    + " complete."),
        result.summaryMarkdown());
    assertFalse(result.summaryMarkdown().contains("partial review"), result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains(
            "The summary was not generated (summary call failed after its retries)."),
        checkSummary);
  }

  @Test
  void aFailedSummaryIsDisclosedOnTheNonBudgetedLaneToo() {
    // #1372: the legacy line-cap (non-budgeted) lane runs the summary call too, so its failure
    // must surface in truncation, degraded reasons, markdown summary, and check-run brief.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();
    plan.recordSummaryDegradation(SummaryDegradation.SUMMARY_FAILED);

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(SummaryDegradation.SUMMARY_FAILED, result.truncation().summaryDegradation());
    assertEquals(List.of(DegradationReason.SUMMARY_DEGRADED), result.degradedReasons());
    assertTrue(
        result
            .summaryMarkdown()
            .contains(
                "> ⚠️ **Summary unavailable.** The summary call failed after its retries, so"
                    + " only the finding counts are shown — the findings themselves are"
                    + " complete."),
        result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains(
            "The summary was not generated (summary call failed after its retries)."),
        checkSummary);
  }

  /** #965: the previous round, on the head this one reviews, whose overview is carried. */
  private static ReviewContextLoader.ReviewContext contextAfterAnOverviewOnTheSameHead(
      boolean headUnchanged) {
    return contextAfterAnOverviewOnTheSameHead(headUnchanged, List.of());
  }

  /** The same, the previous round stored with {@code verdicts} on the linked issue's criteria. */
  private static ReviewContextLoader.ReviewContext contextAfterAnOverviewOnTheSameHead(
      boolean headUnchanged, List<ReviewResponse.CriterionVerdict> verdicts) {
    var file =
        FileDiff.builder("a.java").status("modified").additions(1).changes(1).patch("").build();
    var prior =
        ReviewResponse.builder()
            .summary(
                ReviewResponse.Summary.builder()
                    .prPurpose("Adds a cache layer.")
                    .fileSummaries(
                        List.of(new ReviewResponse.FileSummary("a.java", "adds the cache")))
                    .build())
            .build()
            .withLinkedIssueCriteria(verdicts);
    return ReviewContextLoader.ReviewContext.builder(
            List.of(file), () -> new DiffLineResolver(Map.of()))
        .diff("diff")
        .priorAiResponses(List.of(prior))
        .firstVisibleReview(false)
        .hasContext(true)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .previousRoundHeadUnchanged(headUnchanged)
        .verifiedWriters(KnownWriters.ALL)
        .build();
  }

  /**
   * #1074: the previous round's summary named {@code bullet} under Description vs. Implementation;
   * this round's head is or is not the one it reviewed.
   */
  private static ReviewContextLoader.ReviewContext contextAfterNaming(
      String bullet, boolean headUnchanged) {
    var file =
        FileDiff.builder("a.java").status("modified").additions(1).changes(1).patch("").build();
    var summary =
        IssueComments.of(
            PrSummaryGenerator.SUMMARY_MARKER
                + "\n"
                + PrSummaryGenerator.SUMMARY_HEADING
                + "\n\n"
                + PrSummaryGenerator.GAPS_HEADING
                + "\nThe PR description does not fully match the change:\n- "
                + bullet
                + "\n\n### Changes Overview\n",
            new dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.User(
                "thrillhousebot[bot]"));
    return ReviewContextLoader.ReviewContext.builder(
            List.of(file), () -> new DiffLineResolver(Map.of()))
        .diff("diff")
        .firstVisibleReview(false)
        .hasContext(true)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .conversationComments(List.of(summary))
        .previousRoundHeadUnchanged(headUnchanged)
        .verifiedWriters(KnownWriters.ALL)
        .build();
  }

  @Test
  void theFindingsThePreviousRoundNamedAreHandedOnOnlyOnTheSameHead() {
    var reference = "Board never refreshes (`a.java:3`)";
    var bullet = PrSummaryGenerator.GAP_FINDING_PREFIX + reference;
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    var sources = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryInputs.class);

    builder.build(contextAfterNaming(bullet, true), CLEAN_RESPONSE, CI_CLEAR, plan, "PR text");
    builder.build(contextAfterNaming(bullet, false), CLEAN_RESPONSE, CI_CLEAR, plan, "PR text");

    verify(summaryGenerator, times(2))
        .generate(any(PrSummaryGenerator.SummaryRequest.class), sources.capture());
    var unchanged = sources.getAllValues().get(0).descriptionSources();
    var moved = sources.getAllValues().get(1).descriptionSources();
    assertEquals("PR text", unchanged.claimText());
    assertEquals(java.util.Set.of(reference), unchanged.previouslyNamed());
    assertEquals(java.util.Set.of(), moved.previouslyNamed());
  }

  /** The degraded round's response: the previous round's overview, carried whole. */
  private static ReviewResponse carriedOverviewResponse(ReviewContextLoader.ReviewContext ctx) {
    return ReviewResponse.builder().summary(PriorOverviewCarryover.fill(null, ctx)).build();
  }

  @Test
  void aFailedSummaryOnTheSameHeadSaysTheOverviewIsCarried() {
    // #965: the summary call failed on the head the previous round reviewed, and that round's
    // overview is shown; the banner must not say only the counts are shown.
    var ctx = contextAfterAnOverviewOnTheSameHead(true);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordSummaryDegradation(SummaryDegradation.SUMMARY_FAILED);

    var result = builder.build(ctx, carriedOverviewResponse(ctx), CI_CLEAR, plan);

    var markdown = result.summaryMarkdown();
    assertTrue(
        markdown.startsWith(
            """
            > ⚠️ **Summary carried over.** The summary call failed after its retries, so the \
            overview below is carried from the previous review of this same commit and only the \
            finding counts are new.

            """),
        markdown);
    assertFalse(markdown.contains("**Summary unavailable.**"), markdown);
  }

  @Test
  void aCarriedOverviewWithNoDegradationGetsNoBanner() {
    // The call answered with no overview and the previous one was filled in (#944): nothing was
    // degraded, so nothing is disclosed.
    var ctx = contextAfterAnOverviewOnTheSameHead(true);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

    var result = builder.build(ctx, carriedOverviewResponse(ctx), CI_CLEAR, plan);

    assertFalse(
        result.summaryMarkdown().contains("Summary carried over"), result.summaryMarkdown());
  }

  @Test
  void aMovedHeadKeepsTheCountsOnlyBanner() {
    var ctx = contextAfterAnOverviewOnTheSameHead(false);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordSummaryDegradation(SummaryDegradation.SKIPPED_AT_CEILING);

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertTrue(result.summaryMarkdown().contains("**Summary skipped.**"), result.summaryMarkdown());
    assertFalse(result.summaryMarkdown().contains("carried"), result.summaryMarkdown());
  }

  @Test
  void aCarriedOverviewUnderFileGapsAddsTheCarriedLineToTheCoverageBanner() {
    var ctx = contextAfterAnOverviewOnTheSameHead(true);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .build();
    plan.recordSummaryDegradation(SummaryDegradation.SKIPPED_AT_CEILING);

    var result = builder.build(ctx, carriedOverviewResponse(ctx), CI_CLEAR, plan);

    assertTrue(result.truncated());
    assertTrue(
        result.summaryMarkdown().contains(ReviewResult.OVERVIEW_CARRIED_LINE),
        result.summaryMarkdown());
  }

  @ParameterizedTest
  @EnumSource(SummaryDegradation.class)
  void everyDegradationNamesItsCauseWhenTheOverviewIsCarried(SummaryDegradation degradation) {
    var notice = ReviewResult.overviewCarriedNotice(degradation);

    assertTrue(notice.startsWith("> ⚠️ **Summary carried over.** "), notice);
    assertTrue(notice.contains("only the finding counts are new"), notice);
  }

  @Test
  void aFailedSummaryAlongsideFileGapsFoldsIntoTheCoverageClause() {
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .build();
    plan.recordSummaryDegradation(SummaryDegradation.SUMMARY_FAILED);

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertTrue(result.truncated());
    assertTrue(
        result
            .summaryMarkdown()
            .contains(
                "the summary was not generated because the summary call failed after its"
                    + " retries — the findings themselves are complete"),
        result.summaryMarkdown());
    assertFalse(
        result.summaryMarkdown().contains("**Summary unavailable.**"), result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("summary not generated (summary call failed after its retries)"),
        checkSummary);
  }

  @Test
  void aSummarySkippedAtTheCallCapIsDisclosedWithoutHoldingApproval() {
    // #664: REVIEW_MAX_AI_CALLS=1 is spent by the review call, so the summary call is not made.
    // Only the prose is affected, so approval is not held, but the counts-only summary must say why
    // it is one and name the knob — without claiming the findings complete, since this lane's one
    // review call may itself have been cut.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordSummaryDegradation(SummaryDegradation.SKIPPED_AT_CALL_CAP);

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertFalse(result.truncated());
    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertTrue(
        result.summaryMarkdown().startsWith(ReviewResult.SUMMARY_CALL_CAP_NOTICE),
        result.summaryMarkdown());
    assertTrue(
        result.summaryMarkdown().contains("Raise REVIEW_MAX_AI_CALLS to 2 or more"),
        result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains(
            "The summary was skipped (REVIEW_MAX_AI_CALLS=1 leaves no call for it)."),
        checkSummary);
  }

  @Test
  void aSummarySkippedAtTheCallCapAlongsideFileGapsFoldsIntoTheCoverageClause() {
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .build();
    plan.recordSummaryDegradation(SummaryDegradation.SKIPPED_AT_CALL_CAP);

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertTrue(result.truncated());
    assertTrue(
        result
            .summaryMarkdown()
            .contains(
                "the summary was skipped because REVIEW_MAX_AI_CALLS=1 leaves no call for it after"
                    + " the review call"),
        result.summaryMarkdown());
    assertFalse(
        result.summaryMarkdown().contains(ReviewResult.SUMMARY_CALL_CAP_NOTICE),
        result.summaryMarkdown());
    // The file gap may be the cut of this lane's one review call, so the skip must not vouch for
    // the findings' completeness beside it.
    assertFalse(
        result
            .summaryMarkdown()
            .contains("after the review call — the findings themselves are complete"),
        result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("summary skipped (no call left under max-ai-calls)"), checkSummary);
  }

  @Test
  void anUnverifiedFindingSetIsDisclosedWithoutHoldingApproval() {
    // #623: verification failed open (empty body or cut response) and the findings posted anyway
    // — correct — but nothing on any surface said no second stage had screened them. The posted
    // review and the check run must both state it, and the verdict must not move: fail-open stays.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordVerificationCoverage(new VerificationCoverage(3, 0));

    var result = builder.build(ctx, postedFindings(3, 0), CI_CLEAR, plan);

    assertFalse(result.truncated());
    // Low findings comment, verified or not: the disclosure moves nothing (#623).
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertEquals(new VerificationCoverage(3, 0), result.truncation().verification());
    assertTrue(
        result.summaryMarkdown().contains("**Findings not fully verified.**"),
        result.summaryMarkdown());
    assertTrue(
        result.summaryMarkdown().contains("The 3 finding(s) were NOT verified"),
        result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("The 3 finding(s) were not verified (no verdicts were returned)."),
        checkSummary);
  }

  @Test
  void partialVerificationCoverageDisclosesTheHonestXOfY() {
    // #554/#617 salvage partial verdicts: some findings were verified, others not, and the
    // disclosure must represent that state rather than collapsing it either way.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordVerificationCoverage(new VerificationCoverage(4, 3));

    var result = builder.build(ctx, postedFindings(4, 3), CI_CLEAR, plan);

    // Low findings comment, verified or not: the disclosure moves nothing (#623).
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(
        result.summaryMarkdown().contains("only covered 3 of the 4 finding(s)"),
        result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains(
            "Verification covered 3 of 4 finding(s); the rest posted unverified."),
        checkSummary);
  }

  @Test
  void fullVerificationCoverageRendersNoDisclosure() {
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordVerificationCoverage(new VerificationCoverage(2, 2));
    plan.recordVerificationCoverage(new VerificationCoverage(3, 3));

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    // The two batches accumulate to a fully covered set — the common case adds nothing anywhere.
    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertFalse(
        result.summaryMarkdown().contains("**Findings not fully verified.**"),
        result.summaryMarkdown());
    assertFalse(CheckSummaries.of(result).contains("verification"), CheckSummaries.of(result));
  }

  @Test
  void anUnverifiedFindingSetAlongsideFileGapsFoldsIntoTheCoverageClause() {
    // With a real file gap the partial-review banner renders anyway, so the verification gap
    // becomes one more clause there — the dedicated banner must not stack on top.
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .build();
    plan.recordVerificationCoverage(new VerificationCoverage(2, 0));

    var result = builder.build(ctx, postedFindings(2, 0), CI_CLEAR, plan);

    assertTrue(result.truncated());
    assertTrue(
        result
            .summaryMarkdown()
            .contains("the 2 finding(s) were NOT verified by the second-pass audit"),
        result.summaryMarkdown());
    assertFalse(
        result.summaryMarkdown().contains("**Findings not fully verified.**"),
        result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("2 finding(s) unverified (no verdicts returned)"), checkSummary);
  }

  @Test
  void anUnverifiedFindingSetIsDisclosedOnTheLegacyUnbudgetedLane() {
    // The legacy uncapped single call (max-input-tokens=0) verifies its findings too; the
    // disclosure must not silently depend on the plan being budgeted.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();
    plan.recordVerificationCoverage(new VerificationCoverage(1, 0));

    var result = builder.build(ctx, postedFindings(1, 0), CI_CLEAR, plan);

    assertTrue(
        result.summaryMarkdown().contains("**Findings not fully verified.**"),
        result.summaryMarkdown());
  }

  @Test
  void aCeilingSkippedSummaryAlongsideFileGapsFoldsIntoTheCoverageClause() {
    // With a real file gap the partial-review banner renders anyway, so the ceiling skip becomes
    // one more clause there — the dedicated summary-only banner must not stack on top.
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .build();
    plan.recordSummaryDegradation(SummaryDegradation.SKIPPED_AT_CEILING);

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertTrue(result.truncated());
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(
        result
            .summaryMarkdown()
            .contains("the summary was skipped because the review's token spend ceiling"),
        result.summaryMarkdown());
    assertFalse(
        result.summaryMarkdown().contains("**Summary skipped.**"), result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("summary skipped (token spend ceiling reached)"), checkSummary);
  }

  @Test
  void aSummaryCutAlongsideFileGapsFoldsIntoTheCoverageClause() {
    // With a real file gap present the partial-review banner renders anyway, so the summary cut
    // becomes one more clause there — the dedicated summary-only banner must not stack on top.
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .build();
    plan.recordSummaryDegradation(SummaryDegradation.RESPONSE_CUT);

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertTrue(result.truncated());
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(
        result
            .summaryMarkdown()
            .contains("the summary was shortened because the model's response was cut"),
        result.summaryMarkdown());
    assertFalse(
        result.summaryMarkdown().contains("**Summary shortened.**"), result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("summary shortened (response cut at the length cap)"), checkSummary);
  }

  @Test
  void checkSummaryKeepsTheSummaryCutMarkerWhenFindingsArePresent() {
    // The findings-present branch shares the same suffix as the no-issues branches: a review with
    // findings whose summary response was cut must still carry the marker in the check run.
    var result =
        ReviewResult.builder(
                List.of(new Finding(RiskLevel.LOW, "f.java", 1, "T", "d", null, null)),
                ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .highestRisk(RiskLevel.LOW)
            .firstReview(true)
            .truncation(
                ReviewResult.TruncationDetail.builder()
                    .summaryDegradation(SummaryDegradation.RESPONSE_CUT)
                    .build())
            .build();

    var checkSummary = CheckSummaries.of(result);

    assertTrue(checkSummary.contains("1 findings"), checkSummary);
    assertTrue(
        checkSummary.contains("The summary was shortened (response cut at the length cap)."),
        checkSummary);
  }

  /**
   * #952 item 2: ThrillhouseBot-test#158's check run said "1 findings" while 20 were open, and #149
   * said "6 findings: 0 critical, 0 high…" while 21 were. The line now leads with the open total
   * and keeps the new count and its grades separate.
   */
  @Test
  void checkRunCountsLineLeadsWithTheOpenTotalWhenEarlierFindingsAreStillOpen() {
    var newFinding = new Finding(RiskLevel.MEDIUM, "a.java", 3, "New", "desc", null, null);
    var statuses =
        List.of(
            new ReviewResult.PreviousFindingStatus(1, "unresolved", "still there"),
            new ReviewResult.PreviousFindingStatus(2, "UNRESOLVED", "still there"),
            new ReviewResult.PreviousFindingStatus(3, "resolved", "fixed"));
    var followUp =
        ReviewResult.builder(List.of(newFinding), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .mediumCount(1)
            .highestRisk(RiskLevel.MEDIUM)
            .previousStatuses(statuses)
            .build();
    var firstRound =
        ReviewResult.builder(List.of(newFinding), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .mediumCount(1)
            .highestRisk(RiskLevel.MEDIUM)
            .firstReview(true)
            .build();

    assertEquals(
        "3 open findings: 1 new (0 critical, 0 high, 1 medium, 0 low), 2 still open from earlier"
            + " rounds",
        CheckSummaries.of(followUp));
    assertEquals("1 findings: 0 critical, 0 high, 1 medium, 0 low", CheckSummaries.of(firstRound));
  }

  @Test
  void clippedOnlyReviewIsDisclosedAsPartialAndHoldsApproval() {
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .clippedFiles(List.of("huge.java"))
            .build();

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(1, result.omittedFiles());
    assertTrue(result.truncated());
  }

  @Test
  void uncoveredFilesAreNamedOnTheDisclosureSurfaces() {
    var ctx = contextWithLineCapOmissions(0);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .clippedFiles(List.of("huge.java"))
            .build();

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertTrue(
        result.summaryMarkdown().contains("omitted entirely (`big.java`)"),
        result.summaryMarkdown());
    assertTrue(
        result.summaryMarkdown().contains("partially analyzed (`huge.java`)"),
        result.summaryMarkdown());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("1 file(s) omitted, 1 file(s) partially analyzed"), checkSummary);
  }

  @Test
  void budgetOmittedFilesAreDroppedFromTheWalkthroughRows() {
    var ctx = contextWithLineCapOmissions(0); // reviewable: a.java
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("a.java"))
            .build();
    var rowsCaptor = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryRequest.class);

    builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    verify(summaryGenerator).generate(rowsCaptor.capture(), any());
    assertTrue(
        rowsCaptor.getValue().changedFiles().isEmpty(),
        rowsCaptor.getValue().changedFiles().toString());
  }

  @Test
  void ceilingSkippedFilesAreDroppedFromTheWalkthroughRowsLikeOtherNotReviewedFiles() {
    // #515 — a file skipped at the token spend ceiling was never reviewed at all: the banner says
    // so and the model-facing overview lists it as not reviewed, so its walkthrough row must be
    // dropped like every other not-reviewed class — only partially reviewed files (clipped,
    // response-cut) keep their rows.
    var ctx =
        contextWithLineCapOmissions(
            0,
            List.of(
                FileDiff.builder("reviewed.java")
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("")
                    .build(),
                FileDiff.builder("skipped.java")
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("")
                    .build()));
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordSpendCeilingSkippedFiles(List.of("skipped.java"));
    var rowsCaptor = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryRequest.class);

    builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    verify(summaryGenerator).generate(rowsCaptor.capture(), any());
    assertEquals(
        List.of(new PrSummaryGenerator.ChangedFile("reviewed.java", "modified")),
        rowsCaptor.getValue().changedFiles(),
        "a ceiling-skipped (never reviewed) file must not keep its walkthrough row");
  }

  /**
   * #471 — the walkthrough filter is the third site that asks an immutable name set whether it
   * holds a {@code FileDiff.filename()} that Jackson never validated. {@code contains(null)} throws
   * there instead of answering false, so one unnamed file would fail the whole verdict on the async
   * review thread. An unnamed file is simply not in the omitted set and keeps its row.
   */
  @Test
  void anUnnamedFileIsNotTreatedAsOmittedFromTheWalkthroughRows() {
    var ctx =
        contextWithLineCapOmissions(
            0,
            List.of(
                FileDiff.builder(null).status("modified").additions(1).changes(1).patch("").build(),
                FileDiff.builder("a.java")
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("")
                    .build()));
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("a.java"))
            .build();
    var rowsCaptor = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryRequest.class);

    builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    verify(summaryGenerator).generate(rowsCaptor.capture(), any());
    assertEquals(
        List.of(new PrSummaryGenerator.ChangedFile(null, "modified")),
        rowsCaptor.getValue().changedFiles(),
        "only the named omitted file is dropped; the unnamed one keeps its row");
  }

  @Test
  void diffStatsNormalizesANullTruncationDetail() {
    var stats = new VerdictBuilder.DiffStats(1, 2, 3, 4, null);
    assertEquals(ReviewResult.TruncationDetail.EMPTY, stats.truncation());
  }

  @Test
  void roundSourcesRouteTheContextSourcesToTheSummary() {
    when(summaryGenerator.generate(any(PrSummaryGenerator.SummaryRequest.class), any()))
        .thenReturn("summary");
    var sources =
        new ContextSourcesFooter.ContextSources(
            true, false, 10, 10, "gpt-4o", 1, List.of("#42"), 1, builder.ciGatingMode());

    builder.build(
        contextWithLineCapOmissions(0),
        CLEAN_RESPONSE,
        CI_CLEAR,
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build(),
        new VerdictBuilder.RoundSources(
            "claim",
            CiFailureCitations.NONE,
            new VerdictBuilder.LinkedIssueContext("", BaseCodeCitations.NONE),
            VerdictBuilder.CheckedInputs.EMPTY,
            null,
            null,
            "",
            sources));

    var inputs = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryInputs.class);
    verify(summaryGenerator)
        .generate(any(PrSummaryGenerator.SummaryRequest.class), inputs.capture());
    assertEquals(sources, inputs.getValue().contextSources());
  }

  @Test
  void roundSourcesRouteSessionUrlAndCommitShaToTheSummary() {
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    when(summaryGenerator.generate(any(PrSummaryGenerator.SummaryRequest.class), any()))
        .thenReturn("summary with deep links");

    var result =
        builder.build(
            ctx,
            CLEAN_RESPONSE,
            CI_CLEAR,
            plan,
            new VerdictBuilder.RoundSources(
                "claim",
                CiFailureCitations.NONE,
                new VerdictBuilder.LinkedIssueContext("", BaseCodeCitations.NONE),
                "https://bot.example/session/abc",
                "1234567890"));

    assertEquals("summary with deep links", result.summaryMarkdown());
    var inputsCaptor = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryInputs.class);
    verify(summaryGenerator)
        .generate(any(PrSummaryGenerator.SummaryRequest.class), inputsCaptor.capture());
    assertEquals("https://bot.example/session/abc", inputsCaptor.getValue().sessionUrl());
    assertEquals("1234567890", inputsCaptor.getValue().commitSha());

    // With neither a session URL nor a commit SHA the same call is made, with both absent: the
    // generator leaves the footer without deep links.
    var withoutLinks =
        builder.build(
            ctx,
            CLEAN_RESPONSE,
            CI_CLEAR,
            plan,
            new VerdictBuilder.RoundSources(
                "claim",
                CiFailureCitations.NONE,
                new VerdictBuilder.LinkedIssueContext("", BaseCodeCitations.NONE),
                null,
                null));
    assertEquals("summary with deep links", withoutLinks.summaryMarkdown());
    verify(summaryGenerator, times(2))
        .generate(any(PrSummaryGenerator.SummaryRequest.class), inputsCaptor.capture());
    assertNull(inputsCaptor.getValue().sessionUrl());
    assertNull(inputsCaptor.getValue().commitSha());

    // When only commitSha is present (sessionUrl is null), it still reaches the summary.
    var commitOnly =
        builder.build(
            ctx,
            CLEAN_RESPONSE,
            CI_CLEAR,
            plan,
            new VerdictBuilder.RoundSources(
                "claim",
                CiFailureCitations.NONE,
                new VerdictBuilder.LinkedIssueContext("", BaseCodeCitations.NONE),
                null,
                "abcdef1234"));
    assertEquals("summary with deep links", commitOnly.summaryMarkdown());
  }

  /** The previous round's persisted response: one finding anchored in src/Gone.java. */
  private static final String PRIOR_JSON =
      """
      {"findings": [{"risk": "high", "file": "src/Gone.java", "line": 10,
        "title": "Unsafe regex", "description": "d", "suggestion_old": "quote(label)"}]}
      """;

  private static final ReviewResponse PRIOR_RESPONSE =
      ReviewResponse.builder()
          .findings(
              List.of(
                  ReviewResponse.Finding.builder()
                      .risk("high")
                      .file("src/Gone.java")
                      .line(10)
                      .title("Unsafe regex")
                      .description("d")
                      .suggestionOld("quote(label)")
                      .build()))
          .build();

  /** A follow-up context whose current diff contains only {@code file}. */
  private static ReviewContextLoader.ReviewContext followUpContext(String file) {
    return followUpContext(file, PRIOR_JSON, PRIOR_RESPONSE);
  }

  /** The same context with a caller-supplied prior round. */
  private static ReviewContextLoader.ReviewContext followUpContext(
      String file, String priorJson, ReviewResponse priorResponse) {
    return ReviewContextLoader.ReviewContext.builder(
            List.of(), () -> new DiffLineResolver(Map.of(file, "@@ -10,1 +10,1 @@\n-old\n+new")))
        .diff("diff")
        .priorAiResponseJsons(List.of(priorJson))
        .priorAiResponses(List.of(priorResponse))
        .firstVisibleReview(false)
        .hasContext(true)
        .previousAiResponseJson(priorJson)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .reviewableFiles(
            List.of(
                FileDiff.builder(file)
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("")
                    .build()))
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  private static final ReviewResponse UNRESOLVED_PRIOR_RESPONSE =
      ReviewResponse.builder()
          .previousFindingsStatus(
              List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
          .build();

  @Test
  void unresolvedPriorFindingWhoseCodeLeftTheDiffIsSupersededAndDoesNotHoldApprove() {
    var realBuilder =
        new VerdictBuilder(
            summaryGenerator,
            new FollowUpAnalyzer(TestMappers.strict()),
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

    var result =
        realBuilder.build(
            followUpContext("src/Other.java"), UNRESOLVED_PRIOR_RESPONSE, CI_CLEAR, plan);

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertTrue(result.hasSupersededPrevious());
    assertEquals(0, result.unresolvedPreviousCount());
  }

  @Test
  void unresolvedPriorFindingStillInTheDiffKeepsHoldingApprove() {
    var realBuilder =
        new VerdictBuilder(
            summaryGenerator,
            new FollowUpAnalyzer(TestMappers.strict()),
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    var ctx =
        ReviewContextLoader.ReviewContext.builder(
                List.of(),
                () ->
                    new DiffLineResolver(
                        Map.of("src/Gone.java", "@@ -10,1 +10,1 @@\n-old\n+quote(label)")))
            .diff("diff")
            .priorAiResponseJsons(List.of(PRIOR_JSON))
            .priorAiResponses(List.of(PRIOR_RESPONSE))
            .firstVisibleReview(false)
            .hasContext(true)
            .previousAiResponseJson(PRIOR_JSON)
            .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
            .reviewableFiles(
                List.of(
                    FileDiff.builder("src/Gone.java")
                        .status("modified")
                        .additions(1)
                        .changes(1)
                        .patch("")
                        .build()))
            .build()
            .withVerifiedWriters(KnownWriters.ALL);

    var result = realBuilder.build(ctx, UNRESOLVED_PRIOR_RESPONSE, CI_CLEAR, plan);

    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
    assertFalse(result.hasSupersededPrevious());
  }

  /** The model reported the prior round's one finding unresolved twice. */
  private static final ReviewResponse UNRESOLVED_TWICE_RESPONSE =
      ReviewResponse.builder()
          .previousFindingsStatus(
              List.of(
                  new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                  new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
          .build();

  private static final dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse
          .User
      MAINTAINER =
          new dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.User(
              "maintainer");

  /**
   * The prior round's finding, still in the diff, with {@code inlineComments} on the pull request
   * and {@code conversation} on its conversation.
   */
  private static ReviewContextLoader.ReviewContext unsafeRegexStillPresent(
      List<dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment>
          inlineComments,
      List<dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient.IssueComment> conversation) {
    return ReviewContextLoader.ReviewContext.builder(
            List.of(),
            () ->
                new DiffLineResolver(
                    Map.of("src/Gone.java", "@@ -10,1 +10,1 @@\n-old\n+quote(label)")))
        .diff("diff")
        .priorAiResponseJsons(List.of(PRIOR_JSON))
        .priorAiResponses(List.of(PRIOR_RESPONSE))
        .firstVisibleReview(false)
        .hasContext(true)
        .previousAiResponseJson(PRIOR_JSON)
        .inlineComments(inlineComments)
        .reviewableFiles(
            List.of(
                FileDiff.builder("src/Gone.java")
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("")
                    .build()))
        .conversationComments(Conversations.timed(conversation))
        .priorRoundStarts(Conversations.starts())
        .verifiedWriters(KnownWriters.ALL)
        .build();
  }

  /** The verdict over a round that reported the cleared finding unresolved twice. */
  private ReviewResult buildOverUnresolvedTwice(ReviewContextLoader.ReviewContext ctx) {
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    return builderWithRealAnalyzer(summaryGenerator)
        .build(ctx, UNRESOLVED_TWICE_RESPONSE, CI_CLEAR, plan);
  }

  @Test
  void aFindingClearedFromTheConversationIsCountedResolvedOnceWhenTheModelReportedItTwice() {
    var clear =
        IssueComments.of(
            900L,
            "@thrillhousebot resolved `src/Gone.java:10` — Unsafe regex",
            MAINTAINER,
            "MEMBER");

    var result = buildOverUnresolvedTwice(unsafeRegexStillPresent(List.of(), List.of(clear)));

    assertEquals(1, result.resolvedPreviousCount());
    assertEquals(0, result.unresolvedPreviousCount());
  }

  @Test
  void aFindingClearedOnItsOwnThreadIsCountedResolvedOnceWhenTheModelReportedItTwice() {
    var threads =
        List.of(
            dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment.builder(
                    300L)
                .path("src/Gone.java")
                .body("**🟠 HIGH — Unsafe regex**\n\nd\n\n" + SuggestionFormatter.findingMarker(1))
                .user(
                    new dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse
                        .User("thrillhousebot[bot]"))
                .authorAssociation("NONE")
                .build(),
            dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment.builder(
                    400L)
                .inReplyToId(300L)
                .path("src/Gone.java")
                .body("@thrillhousebot resolved")
                .user(MAINTAINER)
                .authorAssociation("MEMBER")
                .build());

    var result = buildOverUnresolvedTwice(unsafeRegexStillPresent(threads, List.of()));

    assertEquals(1, result.resolvedPreviousCount());
    assertEquals(0, result.unresolvedPreviousCount());
  }

  /** Prior round from the dogfood PR: the pause() race the maintainer went on to decline. */
  private static final String RACE_FILE = "src/main/java/.../webhook/PrPauseService.java";

  private static final String RACE_TITLE =
      "Race condition in pause() can cause a UniqueConstraint violation under concurrent webhooks";

  private static final ReviewResponse RACE_PRIOR_RESPONSE =
      ReviewResponse.builder()
          .findings(
              List.of(
                  ReviewResponse.Finding.builder()
                      .risk("medium")
                      .confidence("low")
                      .file(RACE_FILE)
                      .line(60)
                      .title(RACE_TITLE)
                      .description(
                          "pause() checks for an existing PausedPr and then inserts one; two deliveries"
                              + " can both pass the check before either inserts.")
                      .suggestionOld("if (repository.find(pr) == null) {")
                      .build()))
          .build();

  /** The dogfood PR's command path: each command is handed to the shared review executor. */
  private static final String DISPATCHING_DIFF =
      """
      diff --git a/src/main/java/.../webhook/CommentCommandService.java
      @@ -130,7 +130,9 @@ public class CommentCommandService {
      +  private void dispatch(CommandContext ctx) {
      +    executor.execute(() -> execute(ctx));
      +  }
      """;

  /** The bot's finding thread plus the maintainer's single decline on it. */
  private static final List<
          dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment>
      DECLINE_THREAD =
          List.of(
              dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment.builder(
                      700L)
                  .path(RACE_FILE)
                  .body("**MEDIUM — " + RACE_TITLE + "**")
                  .user(
                      new dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse
                          .User("thrillhousebot[bot]"))
                  .build(),
              dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment.builder(
                      701L)
                  .inReplyToId(700L)
                  .path(RACE_FILE)
                  .body(
                      "Not changed — pause() is only ever called from the /pause command path, which"
                          + " runs asynchronously on the review executor after the webhook has"
                          + " returned 200.")
                  .user(
                      new dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse
                          .User("maintainer"))
                  .authorAssociation("MEMBER")
                  .build());

  private static final ReviewResponse DECLINED_PRIOR_RESPONSE =
      ReviewResponse.builder()
          .previousFindingsStatus(
              List.of(
                  new ReviewResponse.PreviousFindingStatus(
                      1, "justified", "maintainer says the path cannot run concurrently")))
          .build();

  private static VerdictBuilder builderWithRealAnalyzer(PrSummaryGenerator summaryGenerator) {
    return new VerdictBuilder(
        summaryGenerator,
        new FollowUpAnalyzer(TestMappers.strict()),
        BotIdentity.from(List.of("thrillhousebot[bot]")),
        BlockingStrictness.BALANCED);
  }

  /**
   * A follow-up context carrying the declined race finding, with {@code diff} as the legacy diff.
   */
  private static ReviewContextLoader.ReviewContext declinedRaceContext(String diff) {
    return ReviewContextLoader.ReviewContext.builder(
            List.of(),
            () ->
                new DiffLineResolver(
                    Map.of(
                        RACE_FILE, "@@ -60,1 +60,1 @@\n-old\n+if (repository.find(pr) == null) {")))
        .diff(diff)
        .priorAiResponseJsons(List.of("{}"))
        .priorAiResponses(List.of(RACE_PRIOR_RESPONSE))
        .firstVisibleReview(false)
        .hasContext(true)
        .previousAiResponseJson("{}")
        .inlineComments(DECLINE_THREAD)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .reviewableFiles(
            List.of(
                FileDiff.builder(RACE_FILE)
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("")
                    .build()))
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  @Test
  void declinedPriorFindingTheReviewedCodeContradictsStaysOpenAndHoldsApprove() {
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(
                List.of(new DiffBudgetPlanner.DiffBatch(DISPATCHING_DIFF, List.of(), 10)), true)
            .build();

    var result =
        builderWithRealAnalyzer(summaryGenerator)
            .build(declinedRaceContext(""), DECLINED_PRIOR_RESPONSE, CI_CLEAR, plan);

    assertEquals(1, result.unresolvedPreviousCount());
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(
        result.previousStatuses().get(0).note().contains("executor.execute(() -> execute(ctx));"),
        "the re-opened status must name the contradiction, was: "
            + result.previousStatuses().get(0).note());
  }

  @Test
  void declineRecheckReadsTheLegacyDiffWhenBudgetingIsDisabled() {
    // budgeted=false: the planner holds no batches, so the legacy uncapped ctx.diff() is the only
    // record of what the model saw and must still be the material the decline is checked against.
    var legacyPlan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();

    var result =
        builderWithRealAnalyzer(summaryGenerator)
            .build(
                declinedRaceContext(DISPATCHING_DIFF),
                DECLINED_PRIOR_RESPONSE,
                CI_CLEAR,
                legacyPlan);

    assertEquals(1, result.unresolvedPreviousCount());
    assertTrue(
        result.previousStatuses().get(0).note().contains("executor.execute(() -> execute(ctx));"));
  }

  @Test
  void declineRecheckFallsBackToTheLegacyDiffWhenABudgetedPlanHasNoBatches() {
    // budgeted=true but every file overflowed the budget, so batches is empty and the concatenation
    // would yield nothing; ctx.diff() is the fallback the re-check must use.
    var emptyBudgetedPlan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), true)
            .omittedFiles(List.of("big.java"))
            .build();

    var result =
        builderWithRealAnalyzer(summaryGenerator)
            .build(
                declinedRaceContext(DISPATCHING_DIFF),
                DECLINED_PRIOR_RESPONSE,
                CI_CLEAR,
                emptyBudgetedPlan);

    assertEquals(1, result.unresolvedPreviousCount());
  }

  @Test
  void disabledBudgetingDisclosesTheLegacyLineCapCount() {
    var ctx = contextWithLineCapOmissions(2);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(2, result.omittedFiles());
    assertTrue(result.truncated());
  }

  @Test
  void disabledBudgetingKeepsTheLineCapCountAlongsideAPatchlessFile() {
    // The legacy lane knows its line-cap omissions only as a count. A patchless file named on the
    // same review must neither make that count vanish from the disclosure (the #659 shape) nor be
    // folded into the budget sentence: two causes, two clauses, one held verdict.
    var ctx = contextWithLineCapOmissions(2);
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(List.of(), false)
            .patchlessFiles(List.of("assets/logo.png"))
            .build();

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(3, result.omittedFiles());
    assertEquals(ReviewState.COMMENT, result.reviewState());
    var summary = result.summaryMarkdown();
    assertTrue(
        summary.contains("2 file(s) were omitted because the diff exceeded the size budget"),
        summary);
    assertTrue(summary.contains("no diff content for them"), summary);
    assertTrue(summary.contains("(`assets/logo.png`)"), summary);
    var checkSummary = CheckSummaries.of(result);
    assertTrue(checkSummary.contains("2 file(s) omitted"), checkSummary);
    assertTrue(checkSummary.contains("1 file(s) without diff content from GitHub"), checkSummary);
  }

  /**
   * A real planner with budgeting switched off ({@code max-input-tokens=0}), so the plan under test
   * is the one the disabled-budgeting path actually builds rather than a hand-assembled stand-in.
   */
  private static DiffBudgetPlanner unbudgetedPlanner() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(review);
    when(review.maxInputTokens()).thenReturn(0);
    return new DiffBudgetPlanner(
        new ReviewDiffFormatter(List.of(), 0),
        new TokenCounter(),
        config,
        new ActiveModelSettings(config, "test-model"));
  }

  @Test
  void aPatchlessFileHoldsApprovalAndIsDisclosedWhenBudgetingIsDisabled() {
    // #785: with budgeting off the planner packed a patchless file as reviewed, and the legacy
    // verdict lane read no file class from the plan at all, so a binary the model never saw was
    // neither named nor holding APPROVE — the bot could approve a PR it had not fully read. Planned
    // through the real planner so the whole chain is covered, not only this lane in isolation.
    var patchless =
        FileDiff.builder("assets/logo.png").status("modified").additions(40).changes(40).build();
    var real =
        FileDiff.builder("a.java")
            .status("modified")
            .additions(1)
            .changes(1)
            .patch("@@ -1,0 +1 @@\n+x")
            .build();
    var inputs =
        PromptInputs.builder()
            .diff("d")
            .prContext("ctx")
            .baseComparison("base")
            .projectStack("s")
            .relatedTests("t")
            .build();
    var plan = unbudgetedPlanner().plan(List.of(patchless, real), inputs);
    var ctx = contextWithLineCapOmissions(0, List.of(patchless, real));

    var result = builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertFalse(plan.budgeted());
    assertEquals(List.of("assets/logo.png"), plan.patchlessFiles());
    assertEquals(List.of(real), plan.batches().get(0).files(), "never packed");
    assertEquals(1, result.omittedFiles());
    assertTrue(result.truncated());
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertEquals(List.of("assets/logo.png"), result.truncation().patchlessFileNames());
    var summary = result.summaryMarkdown();
    assertTrue(
        summary.contains(
            "1 file(s) could not be reviewed because GitHub provided no diff content for them"
                + " — binary files, or text diffs too large to display (`assets/logo.png`)"),
        summary);
    assertFalse(summary.contains("size budget"), summary);
    var checkSummary = CheckSummaries.of(result);
    assertTrue(checkSummary.contains("1 file(s) without diff content from GitHub"), checkSummary);
  }

  private static ReviewResult cleanRoundWithChecks(
      ReviewState state, boolean requiredKnown, int failed, int pending) {
    var checks = new ArrayList<ReviewResult.CiCheck>();
    for (int i = 0; i < failed; i++) {
      checks.add(new ReviewResult.CiCheck("failed-" + i, "check-run", "failing", "failure"));
    }
    for (int i = 0; i < pending; i++) {
      checks.add(new ReviewResult.CiCheck("pending-" + i, "check-run", "pending", null));
    }
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(state))
        .firstReview(true)
        .offendingCiChecks(checks)
        .requiredContextsKnown(requiredKnown)
        .build();
  }

  /**
   * The check-run summary says what each check did: a failed check is not "pending or failing", and
   * a round with both gives each count.
   */
  @ParameterizedTest(name = "{0} failed, {1} pending")
  @CsvSource(
      delimiter = '|',
      value = {
        "1 | 0 | 1 required CI check(s) failed.",
        "3 | 0 | 3 required CI check(s) failed.",
        "0 | 2 | 2 required CI check(s) are still pending.",
        "1 | 2 | 1 required CI check(s) failed and 2 are still pending.",
      })
  void theCheckSummarySaysWhichChecksFailedAndWhichArePending(
      int failed, int pending, String clause) {
    assertEquals(
        "No new issues found, but " + clause,
        CheckSummaries.of(cleanRoundWithChecks(ReviewState.COMMENT, true, failed, pending)));
    assertEquals(
        "No new issues found. Note: " + clause,
        CheckSummaries.of(cleanRoundWithChecks(ReviewState.APPROVE, true, failed, pending)));
    assertEquals(
        "No new issues found, but " + clause.replace("required CI", "CI"),
        CheckSummaries.of(cleanRoundWithChecks(ReviewState.COMMENT, false, failed, pending)));
  }

  private static final List<ReviewResult.CiCheck> TEST_FAILED =
      List.of(new ReviewResult.CiCheck("test", "check-run", "failing", "failure"));

  private static List<ReviewResult.PreviousFindingStatus> unresolved(int count) {
    return IntStream.rangeClosed(1, count)
        .mapToObj(id -> new ReviewResult.PreviousFindingStatus(id, "unresolved", ""))
        .toList();
  }

  /** A round with {@code findings}, read while {@code checks} had not passed. */
  private static ReviewResult roundWithFindings(
      List<Finding> findings,
      List<Finding> openPrevious,
      int stillOpen,
      List<ReviewResult.CiCheck> checks,
      boolean ciUnreadable,
      int omittedFiles) {
    return ReviewResult.builder(
            findings,
            new ReviewResult.Verdict(
                ReviewState.REQUEST_CHANGES, false, ReviewResult.CheckRunSettings.DEFAULT))
        .mediumCount(findings.size())
        .highestRisk(RiskLevel.MEDIUM)
        .firstReview(stillOpen == 0)
        .previousStatuses(unresolved(stillOpen))
        .offendingCiChecks(checks)
        .omittedFiles(omittedFiles)
        .ciUnreadable(ciUnreadable)
        .openPreviousFindings(openPrevious)
        .build();
  }

  private static final Finding RIDER_LIMIT_BYPASS =
      new Finding(
          RiskLevel.MEDIUM,
          "c/src/dock.c",
          72,
          "Rider limit is bypassed for riders whose name fills or exceeds the 24-byte field",
          "d",
          null,
          null);

  /**
   * c ThrillhouseBot-test#302: the round raised one finding over 25 open ones while the check
   * `test` had failed, and the check run said "26 open findings: 1 new (…), 25 still open from
   * earlier rounds" and nothing of CI.
   */
  @Test
  void aRoundThatRaisedAFindingStillCountsTheFailedCheckInTheCheckSummary() {
    var round =
        roundWithFindings(List.of(RIDER_LIMIT_BYPASS), List.of(), 25, TEST_FAILED, false, 0);

    assertEquals(
        "26 open findings: 1 new (0 critical, 0 high, 1 medium, 0 low), 25 still open from"
            + " earlier rounds. 1 required CI check(s) failed.",
        CheckSummaries.of(round));
  }

  /**
   * go ThrillhouseBot-test#304: nothing new, but a double-check item promoted to a thread is a
   * finding of the round, so the counts line is the one that speaks: "27 open findings: 0 new (…),
   * 27 still open from earlier rounds".
   */
  @Test
  void aRoundThatOnlyPromotedAnItemStillCountsTheFailedCheckInTheCheckSummary() {
    var promoted =
        new Finding(RiskLevel.MEDIUM, "go/handler.go", 44, "Audit log missing", "d", null, null);
    var round = roundWithFindings(List.of(promoted), List.of(promoted), 27, TEST_FAILED, false, 0);

    assertEquals(
        "27 open findings: 0 new (0 critical, 0 high, 0 medium, 0 low), 27 still open from"
            + " earlier rounds. 1 required CI check(s) failed.",
        CheckSummaries.of(round));
  }

  /** A first review with findings, unreadable CI, and both beside a partial review. */
  @Test
  void theCountsLineIsFollowedByWhateverCiDidNotConfirm() {
    var findings = List.of(RIDER_LIMIT_BYPASS);

    assertEquals(
        "1 findings: 0 critical, 0 high, 1 medium, 0 low. 1 required CI check(s) failed.",
        CheckSummaries.of(roundWithFindings(findings, List.of(), 0, TEST_FAILED, false, 0)));
    assertEquals(
        "1 findings: 0 critical, 0 high, 1 medium, 0 low. The CI status could not be read.",
        CheckSummaries.of(roundWithFindings(findings, List.of(), 0, List.of(), true, 0)));
    var everything =
        CheckSummaries.of(roundWithFindings(findings, List.of(), 0, TEST_FAILED, true, 2));
    assertTrue(
        everything.startsWith(
            "1 findings: 0 critical, 0 high, 1 medium, 0 low. 1 required CI check(s) failed. The"
                + " CI status for some checks could not be read. The diff was also too large"),
        everything);
    assertEquals(
        "1 findings: 0 critical, 0 high, 1 medium, 0 low",
        CheckSummaries.of(roundWithFindings(findings, List.of(), 0, List.of(), false, 0)),
        "green CI adds nothing");
  }

  /**
   * The invariant: while a check has not passed, the check-run summary says so whatever else the
   * round holds: findings or none, earlier ones open or not, a partial review, any verdict, a
   * verdict confidence decided, earlier rounds that could not be read.
   */
  @ParameterizedTest
  @EnumSource(ReviewState.class)
  void everyCheckSummaryCountsACheckThatHasNotPassed(ReviewState state) {
    for (var findings : List.of(List.<Finding>of(), List.of(RIDER_LIMIT_BYPASS))) {
      for (int stillOpen : List.of(0, 3)) {
        for (int omitted : List.of(0, 2)) {
          for (int withheld : List.of(0, 1)) {
            for (boolean unreadableRounds : List.of(false, true)) {
              if (unreadableRounds && state == ReviewState.APPROVE) {
                // Earlier rounds that could not be read hold the approval: the two never meet.
                continue;
              }
              var summary =
                  CheckSummaries.of(
                      ReviewResult.builder(
                              findings,
                              new ReviewResult.Verdict(
                                  state, unreadableRounds, ReviewResult.CheckRunSettings.DEFAULT))
                          .mediumCount(findings.size())
                          .previousStatuses(unresolved(stillOpen))
                          .offendingCiChecks(TEST_FAILED)
                          .omittedFiles(omitted)
                          .ciUnreadable(true)
                          .blockingWithheldByConfidence(withheld)
                          .build());
              assertTrue(summary.contains("1 required CI check(s) failed"), summary);
              assertTrue(summary.contains("CI status for some checks could not be read"), summary);
            }
          }
        }
      }
    }
  }

  private static final CiStatusEvaluator.CiEvaluation CI_OFFENDING =
      new CiStatusEvaluator.CiEvaluation(
          List.of(new ReviewResult.CiCheck("build", "check-run", "failing", "failure")), false);

  private static final CiStatusEvaluator.CiEvaluation CI_UNREADABLE =
      new CiStatusEvaluator.CiEvaluation(List.of(), true);

  private static final DiffBudgetPlanner.BudgetPlan FULL_COVERAGE =
      DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

  private VerdictBuilder builderWith(CiGatingMode mode) {
    return new VerdictBuilder(
        summaryGenerator, followUpAnalyzer, BotIdentity.from(List.of("thrillhousebot[bot]")), mode);
  }

  @Test
  void strictModeHoldsApproveWhenRequiredCiFails() {
    var result =
        builderWith(CiGatingMode.STRICT)
            .build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_OFFENDING, FULL_COVERAGE);

    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(result.ciHoldsApproval());
    assertFalse(result.offendingCiChecks().isEmpty());
    var summary = CheckSummaries.of(result);
    assertTrue(summary.contains("1 required CI check(s) failed"), summary);
    assertFalse(summary.contains("Note:"), summary);
  }

  private static ReviewResult titled(
      ReviewState state,
      List<Finding> findings,
      List<ReviewResult.CiCheck> checks,
      int omitted,
      boolean ciUnreadable,
      boolean contextsKnown) {
    return ReviewResult.builder(findings, ReviewResult.Verdict.of(state))
        .offendingCiChecks(checks)
        .omittedFiles(omitted)
        .ciUnreadable(ciUnreadable)
        .requiredContextsKnown(contextsKnown)
        .build();
  }

  private static String title(ReviewResult result) {
    return VerdictBuilder.checkTitleForResult(result, BlockingStrictness.BALANCED);
  }

  @Test
  void checkTitleCountsTheBlockingFindings() {
    var high = new Finding(RiskLevel.HIGH, "a.java", 1, "A", "d", null, null);
    var other = new Finding(RiskLevel.CRITICAL, "a.java", 2, "B", "d", null, null);
    var low = new Finding(RiskLevel.LOW, "a.java", 3, "C", "d", null, null);

    assertEquals(
        "Changes requested: 1 blocking finding",
        title(titled(ReviewState.REQUEST_CHANGES, List.of(high, low), List.of(), 0, false, true)));
    assertEquals(
        "Changes requested: 2 blocking findings",
        title(
            titled(ReviewState.REQUEST_CHANGES, List.of(high, other), List.of(), 0, false, true)));
    assertEquals(
        "Changes requested",
        title(titled(ReviewState.REQUEST_CHANGES, List.of(), List.of(), 0, false, true)));
    assertEquals(
        "1 finding, none blocking",
        title(titled(ReviewState.COMMENT, List.of(low), List.of(), 0, false, true)));
    assertEquals(
        "2 findings, none blocking",
        title(titled(ReviewState.COMMENT, List.of(low, high), List.of(), 0, false, true)));
  }

  @Test
  void checkTitleCountsAReRaisedOpenFindingOnce() {
    var again = new Finding(RiskLevel.HIGH, "a.java", 1, "A", "reworded", null, null);
    var earlier = new Finding(RiskLevel.HIGH, "a.java", 1, "A", "d", null, null);
    var round = titled(ReviewState.REQUEST_CHANGES, List.of(again), List.of(), 0, false, true);

    assertEquals(
        "Changes requested: 1 blocking finding", title(withOpenPrevious(round, List.of(earlier))));
  }

  @Test
  void checkTitleTakesTheStatusCountWhenTheListHoldsFewer() {
    var unlisted = new ReviewResult.PreviousFindingStatus(1, "unresolved", "still there");
    var round =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .previousStatuses(List.of(unlisted))
            .build();

    assertEquals("1 finding, none blocking", title(round));
  }

  @Test
  void checkTitleDoesNotBlameCiWhenSomethingElseHoldsToo() {
    var failing = List.of(new ReviewResult.CiCheck("build", "check_run", "completed", "failure"));

    assertEquals(
        "Held: partial review",
        title(titled(ReviewState.COMMENT, List.of(), failing, 2, false, true)));
  }

  private static ReviewResult withOpenPrevious(ReviewResult round, List<Finding> open) {
    return ReviewResult.builder(
            round.findings(),
            new ReviewResult.Verdict(
                round.reviewState(), round.priorRoundsUnreadable(), round.checkRunSettings()))
        .criticalCount(round.criticalCount())
        .highCount(round.highCount())
        .mediumCount(round.mediumCount())
        .lowCount(round.lowCount())
        .highestRisk(round.highestRisk())
        .firstReview(round.isFirstReview())
        .summaryMarkdown(round.summaryMarkdown())
        .previousStatuses(round.previousStatuses())
        .offendingCiChecks(round.offendingCiChecks())
        .omittedFiles(round.omittedFiles())
        .ciUnreadable(round.ciUnreadable())
        .requiredContextsKnown(round.requiredContextsKnown())
        .truncation(round.truncation())
        .blockingWithheldByConfidence(round.blockingWithheldByConfidence())
        .openPreviousFindings(open)
        .build();
  }

  @Test
  void checkTitleSaysWhatHeldAFindingsFreeComment() {
    var failing = List.of(new ReviewResult.CiCheck("build", "check_run", "completed", "failure"));

    assertEquals(
        "Held: required checks not green",
        title(titled(ReviewState.COMMENT, List.of(), failing, 0, false, true)));
    assertEquals(
        "Held: checks not green",
        title(titled(ReviewState.COMMENT, List.of(), failing, 0, false, false)));
    assertEquals(
        "Held: CI could not be read",
        title(titled(ReviewState.COMMENT, List.of(), List.of(), 0, true, true)));
    assertEquals(
        "Held: partial review",
        title(titled(ReviewState.COMMENT, List.of(), List.of(), 2, false, true)));
    assertEquals(
        "No new findings",
        title(titled(ReviewState.COMMENT, List.of(), List.of(), 0, false, true)));
    var held = titled(ReviewState.COMMENT, List.of(), List.of(), 0, false, true);
    assertEquals(
        "Held: earlier rounds could not be read",
        title(
            ReviewResult.builder(
                    held.findings(),
                    new ReviewResult.Verdict(held.reviewState(), true, held.checkRunSettings()))
                .criticalCount(held.criticalCount())
                .highCount(held.highCount())
                .mediumCount(held.mediumCount())
                .lowCount(held.lowCount())
                .highestRisk(held.highestRisk())
                .firstReview(held.isFirstReview())
                .summaryMarkdown(held.summaryMarkdown())
                .previousStatuses(held.previousStatuses())
                .offendingCiChecks(held.offendingCiChecks())
                .omittedFiles(held.omittedFiles())
                .ciUnreadable(held.ciUnreadable())
                .requiredContextsKnown(held.requiredContextsKnown())
                .truncation(held.truncation())
                .blockingWithheldByConfidence(held.blockingWithheldByConfidence())
                .openPreviousFindings(held.openPreviousFindings())
                .build()));
  }

  @Test
  void warnModeAllowsApproveButNotesOffendingCi() {
    var result =
        builderWith(CiGatingMode.WARN)
            .build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_OFFENDING, FULL_COVERAGE);

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertFalse(result.ciHoldsApproval());
    assertFalse(result.offendingCiChecks().isEmpty());
    var summary = CheckSummaries.of(result);
    assertTrue(summary.contains("Note:"), summary);
    assertTrue(summary.contains("1 required CI check(s) failed"), summary);
    assertTrue(
        VerdictBuilder.checkTitleForResult(result, BlockingStrictness.BALANCED).contains("✅"));
    assertEquals("success", result.checkRunConclusion());
  }

  @Test
  void warnModeAllowsApproveButNotesUnreadableCi() {
    var result =
        builderWith(CiGatingMode.WARN)
            .build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_UNREADABLE, FULL_COVERAGE);

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertFalse(result.ciHoldsApproval());
    assertTrue(result.ciUnreadable());
    var summary = CheckSummaries.of(result);
    assertTrue(summary.contains("Note: the CI status could not be read"), summary);
    assertFalse(summary.contains("holding approval"), summary);
  }

  @Test
  void warnModeNotesUnreadableAlongsideOffendingChecks() {
    var both =
        new CiStatusEvaluator.CiEvaluation(
            List.of(new ReviewResult.CiCheck("build", "check-run", "failing", "failure")), true);
    var result =
        builderWith(CiGatingMode.WARN)
            .build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, both, FULL_COVERAGE);

    assertEquals(ReviewState.APPROVE, result.reviewState());
    var summary = CheckSummaries.of(result);
    assertTrue(summary.contains("Note:"), summary);
    assertTrue(summary.contains("1 required CI check(s) failed"), summary);
    assertTrue(summary.contains("could not be read"), summary);
    assertFalse(summary.contains("holding approval"), summary);
  }

  @Test
  void configConstructorParsesCiGatingMode() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(review);
    when(review.ciGating()).thenReturn("warn");
    when(review.blockingStrictness()).thenReturn("balanced");

    var fromConfig =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            config);
    var result =
        fromConfig.build(
            contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_OFFENDING, FULL_COVERAGE);

    assertEquals(ReviewState.APPROVE, result.reviewState());
  }

  @Test
  void nullModeFallsBackToStrict() {
    var result =
        new VerdictBuilder(
                summaryGenerator,
                followUpAnalyzer,
                BotIdentity.from(List.of("thrillhousebot[bot]")),
                (CiGatingMode) null)
            .build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_OFFENDING, FULL_COVERAGE);

    assertEquals(ReviewState.COMMENT, result.reviewState());
  }

  @Test
  void offModeIgnoresOffendingCiForApprove() {
    // OFF still receives an evaluation when tests inject one; production skips the fetch. The
    // verdict must not hold APPROVE on CI in this mode.
    var result =
        builderWith(CiGatingMode.OFF)
            .build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_OFFENDING, FULL_COVERAGE);

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertFalse(result.ciHoldsApproval());
  }

  @Test
  void strictModeHoldsApproveWhenCiIsUnreadable() {
    var result =
        builderWith(CiGatingMode.STRICT)
            .build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_UNREADABLE, FULL_COVERAGE);

    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(result.ciHoldsApproval());
    assertTrue(CheckSummaries.of(result).contains("holding approval"));
  }

  @Test
  void mergePreviousStatusesReusesModelListWhenBackstopIsEmpty() {
    var model = List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "done"));
    assertSame(model, VerdictBuilder.mergePreviousStatuses(model, List.of()));
    assertSame(model, VerdictBuilder.mergePreviousStatuses(model, null));
  }

  @Test
  void mergePreviousStatusesAppendsBackstopWithoutMutatingModelList() {
    var model = List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "done"));
    var backstop = List.of(new ReviewResult.PreviousFindingStatus(2, "unresolved", "held"));

    var merged = VerdictBuilder.mergePreviousStatuses(model, backstop);

    assertEquals(2, merged.size());
    assertEquals(1, model.size());
    assertEquals("unresolved", merged.get(1).status());
  }

  @Test
  void noContextPathDoesNotTouchLineResolverSupplier() {
    var touched = new boolean[] {false};
    var ctx =
        ReviewContextLoader.ReviewContext.builder(
                List.of(),
                () -> {
                  touched[0] = true;
                  return new DiffLineResolver(Map.of());
                })
            .diff("diff")
            .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
            .reviewableFiles(
                List.of(
                    FileDiff.builder("a.java")
                        .status("modified")
                        .additions(1)
                        .changes(1)
                        .patch("")
                        .build()))
            .build()
            .withVerifiedWriters(KnownWriters.ALL);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();

    builder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertFalse(touched[0]);
  }

  @Test
  void configConstructorHonorsStrictBlockingMode() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(review);
    when(review.ciGating()).thenReturn("strict");
    when(review.blockingStrictness()).thenReturn("strict");

    var strictBuilder =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            config);
    var hedged =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("low")
            .file("a.java")
            .line(1)
            .title("title")
            .description("desc")
            .build();
    var response = ReviewResponse.builder().findings(List.of(hedged)).build();

    var result =
        strictBuilder.build(
            contextWithLineCapOmissions(0),
            response,
            CI_CLEAR,
            DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build());

    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
  }

  @Test
  void configConstructorFallsBackToBalancedOnUnrecognizedMode() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(review);
    when(review.ciGating()).thenReturn("strict");
    when(review.blockingStrictness()).thenReturn("aggressive");

    var fallbackBuilder =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            config);
    var hedged =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("medium")
            .file("a.java")
            .line(1)
            .title("title")
            .description("desc")
            .build();
    var response = ReviewResponse.builder().findings(List.of(hedged)).build();

    var result =
        fallbackBuilder.build(
            contextWithLineCapOmissions(0),
            response,
            CI_CLEAR,
            DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build());

    assertEquals(ReviewState.COMMENT, result.reviewState());
  }

  @Test
  void threeArgConstructorDefaultsToStrictCiAndBalancedBlocking() {
    var defaults =
        new VerdictBuilder(
            summaryGenerator, followUpAnalyzer, BotIdentity.from(List.of("thrillhousebot[bot]")));

    var held =
        defaults.build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_OFFENDING, FULL_COVERAGE);
    assertEquals(ReviewState.COMMENT, held.reviewState());

    var hedged =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("low")
            .file("a.java")
            .line(1)
            .title("title")
            .description("desc")
            .build();
    var nonBlocking =
        defaults.build(
            contextWithLineCapOmissions(0),
            ReviewResponse.builder().findings(List.of(hedged)).build(),
            CI_CLEAR,
            FULL_COVERAGE);
    assertEquals(ReviewState.COMMENT, nonBlocking.reviewState());
  }

  @Test
  void renameTargetsFiltersMixedInputsAndDistinguishesPureFromContentRenames() {
    var targets =
        VerdictBuilder.renameTargets(
            java.util.Arrays.asList(
                null,
                FileDiff.builder("src/Modified.java")
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("+change")
                    .previousFilename("old.java")
                    .build(),
                FileDiff.builder("src/NoPrevious.java").status("renamed").build(),
                FileDiff.builder("src/BlankPrevious.java")
                    .status("renamed")
                    .patch("")
                    .previousFilename("  ")
                    .build(),
                FileDiff.builder("new/Pure.java")
                    .status("RENAMED")
                    .patch("  ")
                    .previousFilename("old/Pure.java")
                    .build(),
                FileDiff.builder("new/Edited.java")
                    .status("renamed")
                    .additions(1)
                    .changes(1)
                    .patch("@@ -1 +1 @@\n-old\n+new")
                    .previousFilename("old/Edited.java")
                    .build()));

    assertEquals(Map.of("old/Pure.java", "", "old/Edited.java", "new/Edited.java"), targets);
  }

  @Test
  void everyFileTheIgnoreListWithheldIsNamedInTheScopeNote() {
    // #935: java #124's scope note said only "1 pure rename omitted" while pom.xml, the file the
    // finding needed, was withheld and showed only as "…and 1 more file(s)".
    var lock =
        FileDiff.builder("go/go.sum")
            .status("modified")
            .additions(30)
            .deletions(2)
            .changes(32)
            .patch("@@ x")
            .build();
    var source =
        FileDiff.builder("go/main.go")
            .status("modified")
            .additions(3)
            .deletions(1)
            .changes(4)
            .patch("@@ -1 +1 @@\n-a\n+b")
            .build();
    var ctx =
        ReviewContextLoader.ReviewContext.builder(
                List.of(lock, source), () -> new DiffLineResolver(Map.of()))
            .diff("diff")
            .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
            .reviewableFiles(List.of(source))
            .build()
            .withVerifiedWriters(KnownWriters.ALL);
    var realSummaryBuilder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);

    var result = realSummaryBuilder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, FULL_COVERAGE);

    assertTrue(
        belowRibbon(result.summaryMarkdown())
            .startsWith(
                PrSummaryGenerator.SUMMARY_HEADING
                    + "\n\n> **AI review scope:** 1 file excluded from AI review by the ignore"
                    + " list (go/go.sum)\n\n"),
        result.summaryMarkdown());
  }

  @Test
  void pureRenameRollupIsInsertedIntoPositiveSummaryAsAiReviewScope() {
    var pureRename =
        FileDiff.builder("new/Pure.java")
            .status("renamed")
            .previousFilename("old/Pure.java")
            .build();
    var ctx =
        ReviewContextLoader.ReviewContext.builder(
                List.of(pureRename), () -> new DiffLineResolver(Map.of()))
            .diff("diff")
            .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
            .reviewableFiles(List.of())
            .build()
            .withVerifiedWriters(KnownWriters.ALL);
    var realSummaryBuilder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);

    var result = realSummaryBuilder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, FULL_COVERAGE);

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertTrue(
        belowRibbon(result.summaryMarkdown())
            .startsWith(
                PrSummaryGenerator.SUMMARY_HEADING
                    + "\n\n> **AI review scope:** 1 pure rename omitted from AI review "
                    + "(`old/Pure.java` → `new/Pure.java`)\n\n"),
        result.summaryMarkdown());
  }

  /**
   * #481 — a declared ignore glob that matches nothing is disclosed to the maintainer instead of
   * being silently applied to no file. It shares the review-scope blockquote with the pure-rename
   * rollup, since both answer what the review did not look at.
   */
  @Test
  void unmatchedIgnoreGlobsAreDisclosedInTheReviewScopeNote() {
    var ctx = contextWithUnmatchedGlobs(List.of("payments/", "fixtrues/**"));
    var realSummaryBuilder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);

    var result = realSummaryBuilder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, FULL_COVERAGE);

    assertTrue(
        belowRibbon(result.summaryMarkdown())
            .startsWith(
                PrSummaryGenerator.SUMMARY_HEADING
                    + "\n\n> **AI review scope:** 2 ignore globs declared in this repository's"
                    + " ThrillhouseBot config matched no file in this repository (`payments/`,"
                    + " `fixtrues/**`)\n\n"),
        result.summaryMarkdown());
  }

  /**
   * A line the security scan matched and an allow marker exempted is named in the review-scope
   * note, so the exemption is visible where the review is read. The line's content is not shown.
   */
  @Test
  void linesAnAllowMarkerExemptedFromTheSecurityScanAreDisclosedInTheReviewScopeNote() {
    var key = new FakeCredentials(4242).googleApiKey();
    var patch = "@@ -0,0 +1,2 @@\n+A=1\n+KEY=" + key + " # thrillhousebot:allow-secret\n";
    var ctx =
        contextWithLineCapOmissions(
            0,
            List.of(
                FileDiff.builder("deploy/prod.env")
                    .status("added")
                    .additions(2)
                    .changes(2)
                    .patch(patch)
                    .build()));
    var scanning =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            CiGatingMode.STRICT,
            BlockingStrictness.BALANCED,
            new SecurityScan(true, true, 3.5, List.of()));

    var result = scanning.build(ctx, CLEAN_RESPONSE, CI_CLEAR, FULL_COVERAGE);

    assertTrue(
        belowRibbon(result.summaryMarkdown())
            .startsWith(
                PrSummaryGenerator.SUMMARY_HEADING
                    + "\n\n> **AI review scope:** 1 line the security scan matched was not"
                    + " reported because of an allow marker; check that each is a deliberate"
                    + " exemption (`deploy/prod.env:2` by `thrillhousebot:allow-secret`)\n\n"),
        result.summaryMarkdown());
    assertFalse(result.summaryMarkdown().contains(key.substring(0, 8)), result.summaryMarkdown());
    assertEquals(ReviewState.APPROVE, result.reviewState(), "a disclosed waiver holds nothing");
  }

  /**
   * #806 — findings carried from a run that stood down for HEAD_MOVED are disclosed in the same
   * review-scope blockquote, so a quiet replacement after a loud discard reads as "carried N and
   * cleared them", never as a clean pass over a clean head.
   */
  @Test
  void findingsCarriedFromASupersededRunAreDisclosedInTheReviewScopeNote() {
    var carried =
        new SupersededFindingsCarryover.Carried(
            Stream.of(
                    ReviewResponse.Finding.builder()
                        .risk("high")
                        .confidence("high")
                        .file("a.java")
                        .line(1)
                        .title("t")
                        .description("d")
                        .build(),
                    ReviewResponse.Finding.builder()
                        .risk("low")
                        .confidence("low")
                        .file("b.java")
                        .line(2)
                        .title("u")
                        .description("d")
                        .build())
                .map(VerdictBuilderTest::verifiedEarlier)
                .toList());
    // What the round did with them: a call got the first and its verifier turned it down; the
    // diff no longer holds the code of the second. The response the round ended with is clean.
    var first = carried.verified().getFirst();
    carried
        .notGot()
        .placed(List.of(new SupersededFindingsCarryover.Placed(first.finding(), true, first)));
    var ctx = contextCarrying(List.of("payments/"), carried);
    var realSummaryBuilder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);

    var result = realSummaryBuilder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, FULL_COVERAGE);

    assertTrue(
        belowRibbon(result.summaryMarkdown())
            .startsWith(
                PrSummaryGenerator.SUMMARY_HEADING
                    + "\n\n> **AI review scope:** 1 ignore glob declared in this repository's"
                    + " ThrillhouseBot config matched no file in this repository (`payments/`)"
                    + "\n>\n> 2 findings from the review of superseded head `23e2771`, abandoned"
                    + " when the pull request head moved, were carried into this review: 1 left"
                    + " out, because this review raised the same defect itself, its checks"
                    + " rejected it or it was already answered on the pull request; 1 dropped,"
                    + " because the diff no longer holds the code it flagged\n\n"),
        result.summaryMarkdown());
  }

  /**
   * #813 — a coverage artifact the reader refused is disclosed in the same review-scope blockquote
   * as an ignore glob that matched nothing: the maintainer configured it, and the review did not
   * read it. Without this the only trace was a log line.
   */
  @Test
  void aRefusedCoverageArtifactIsDisclosedInTheReviewScopeNote() {
    var ctx = contextWithCoverageRefusal("it holds more than 512 `.xml` entries");
    var realSummaryBuilder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);

    var result = realSummaryBuilder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, FULL_COVERAGE);

    assertTrue(
        belowRibbon(result.summaryMarkdown())
            .startsWith(
                PrSummaryGenerator.SUMMARY_HEADING
                    + "\n\n> **AI review scope:** the configured coverage artifact was not read:"
                    + " it holds more than 512 `.xml` entries\n\n"),
        result.summaryMarkdown());
  }

  /**
   * #839 — a review whose model call had to be repeated with reasoning disabled says so in the
   * review-scope blockquote: it ran at less than the configured effort, and a maintainer weighing
   * its findings should know.
   */
  @Test
  void aReasoningStepDownIsDisclosedInTheReviewScopeNote() {
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordReasoningStepDown(new ReasoningStepDown(true, false));
    var realSummaryBuilder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);

    var result =
        realSummaryBuilder.build(
            contextWithUnmatchedGlobs(List.of()), CLEAN_RESPONSE, CI_CLEAR, plan);

    assertTrue(
        belowRibbon(result.summaryMarkdown())
            .startsWith(
                PrSummaryGenerator.SUMMARY_HEADING
                    + "\n\n> **AI review scope:** this review ran at a lower reasoning effort after"
                    + " the model spent its whole output allowance reasoning and produced no answer"
                    + " on its first attempt\n\n"),
        result.summaryMarkdown());
    assertEquals(ReviewState.APPROVE, result.reviewState(), "a step-down never holds approval");
  }

  /**
   * #893 — a step-down repeat stopped because the model wrote its deliberation into the response is
   * disclosed as such, never as a review that ran with reasoning disabled; when the review's calls
   * went both ways, both are stated as separate paragraphs of the one blockquote.
   */
  @Test
  void aStoppedStepDownRepeatIsDisclosedInTheReviewScopeNote() {
    var realSummaryBuilder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);
    var stoppedOnly = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    stoppedOnly.recordReasoningStepDown(new ReasoningStepDown(false, true));

    var result =
        realSummaryBuilder.build(
            contextWithUnmatchedGlobs(List.of()), CLEAN_RESPONSE, CI_CLEAR, stoppedOnly);

    assertTrue(
        belowRibbon(result.summaryMarkdown())
            .startsWith(
                PrSummaryGenerator.SUMMARY_HEADING
                    + "\n\n> **AI review scope:** a model call spent its whole output allowance"
                    + " reasoning and produced no answer, and its repeat with reasoning disabled"
                    + " was stopped because the model wrote its deliberation into the response"
                    + " instead; that call delivered nothing, and it was not billed the output cap"
                    + " a second time\n\n"),
        result.summaryMarkdown());

    assertEquals(
        ReasoningStepDown.REASONING_STEP_DOWN_NOTE
            + "\n>\n> "
            + ReasoningStepDown.REASONING_REPEAT_STOPPED_NOTE,
        new ReasoningStepDown(true, true).scopeNote());
    assertEquals("", ReasoningStepDown.NONE.scopeNote());
  }

  /** The config-shaped notes are separate paragraphs of one blockquote, in a fixed order. */
  @Test
  void everyScopeNoteSharesOneBlockquoteInAFixedOrder() {
    var carried =
        new SupersededFindingsCarryover.Carried(
            Stream.of(
                    ReviewResponse.Finding.builder()
                        .risk("high")
                        .confidence("high")
                        .file("a.java")
                        .line(1)
                        .title("t")
                        .description("d")
                        .build())
                .map(VerdictBuilderTest::verifiedEarlier)
                .toList());
    var ctx = scopedContext(List.of("payments/"), carried, "it could not be read as a zip archive");
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordReasoningStepDown(new ReasoningStepDown(true, false));
    var realSummaryBuilder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);

    var result = realSummaryBuilder.build(ctx, CLEAN_RESPONSE, CI_CLEAR, plan);

    assertTrue(
        belowRibbon(result.summaryMarkdown())
            .startsWith(
                PrSummaryGenerator.SUMMARY_HEADING
                    + "\n\n> **AI review scope:** 1 ignore glob declared in this repository's"
                    + " ThrillhouseBot config matched no file in this repository (`payments/`)"
                    + "\n>\n> the configured coverage artifact was not read: it could not be read"
                    + " as a zip archive"
                    + "\n>\n> 1 finding from the review of superseded head `23e2771`, abandoned"
                    + " when the pull request head moved, was carried into this review: 1"
                    + " dropped, because the diff no longer holds the code it flagged"
                    + "\n>\n> this review ran at a lower reasoning effort after the model spent its"
                    + " whole output allowance reasoning and produced no answer on its first"
                    + " attempt\n\n"),
        result.summaryMarkdown());
  }

  @Test
  void aReviewWhoseDeclaredGlobsAllMatchedCarriesNoScopeNote() {
    var realSummaryBuilder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            BlockingStrictness.BALANCED);

    var result =
        realSummaryBuilder.build(
            contextWithUnmatchedGlobs(List.of()), CLEAN_RESPONSE, CI_CLEAR, FULL_COVERAGE);

    assertFalse(result.summaryMarkdown().contains("AI review scope"), result.summaryMarkdown());
  }

  /** A one-file context carrying {@code unmatched} as the repository's dead ignore globs. */
  private static ReviewContextLoader.ReviewContext contextWithUnmatchedGlobs(
      List<String> unmatched) {
    return contextCarrying(unmatched, SupersededFindingsCarryover.Carried.NONE);
  }

  /** The same one-file context, also carrying a superseded run's findings (#806). */
  private static ReviewContextLoader.ReviewContext contextCarrying(
      List<String> unmatched, SupersededFindingsCarryover.Carried carried) {
    return scopedContext(unmatched, carried, "");
  }

  /**
   * The summary with its ribbon cut out, after asserting that the ribbon opens it: the review-scope
   * note follows the ribbon.
   */
  private static String belowRibbon(String summary) {
    var heading = PrSummaryGenerator.SUMMARY_HEADING + "\n\n";
    var end = SummaryRibbon.END + "\n\n";
    var ribbonEnd = summary.indexOf(end);
    assertTrue(summary.startsWith(heading + "> [!") && ribbonEnd > 0, summary);
    return heading + summary.substring(ribbonEnd + end.length());
  }

  /** The same one-file context, carrying only a refused coverage artifact's reason (#813). */
  private static ReviewContextLoader.ReviewContext contextWithCoverageRefusal(String refusal) {
    return scopedContext(List.of(), SupersededFindingsCarryover.Carried.NONE, refusal);
  }

  /** A one-file context carrying every input the review-scope blockquote is built from. */
  private static ReviewContextLoader.ReviewContext scopedContext(
      List<String> unmatched,
      SupersededFindingsCarryover.Carried carried,
      String coverageArtifactRefusal) {
    var changed =
        FileDiff.builder("src/Main.java")
            .status("modified")
            .additions(1)
            .changes(1)
            .patch("@@ -1 +1 @@\n+x")
            .build();
    return ReviewContextLoader.ReviewContext.builder(
            List.of(changed), () -> new DiffLineResolver(Map.of()))
        .diff("diff")
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .unmatchedIgnoreGlobs(unmatched)
        .carried(carried)
        .coverageArtifactRefusal(coverageArtifactRefusal)
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  @Test
  void nullPureRenameRollupIsIgnored() {
    try (var formatter = mockStatic(ReviewDiffFormatter.class, CALLS_REAL_METHODS)) {
      formatter.when(() -> ReviewDiffFormatter.formatPureRenameRollup(List.of())).thenReturn(null);

      var result =
          builder.build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_CLEAR, FULL_COVERAGE);

      assertEquals("", result.summaryMarkdown());
    }
  }

  @Test
  void nullStrictnessInTestConstructorFallsBackToBalanced() {
    var nullModeBuilder =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            (BlockingStrictness) null);
    var hedged =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("low")
            .file("a.java")
            .line(1)
            .title("title")
            .description("desc")
            .build();
    var response = ReviewResponse.builder().findings(List.of(hedged)).build();

    var result =
        nullModeBuilder.build(
            contextWithLineCapOmissions(0),
            response,
            CI_CLEAR,
            DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build());

    assertEquals(ReviewState.COMMENT, result.reviewState());
  }

  // ---- #455: a zero-finding round must neither evict, double-count, nor phantom-hold ----

  private static final String CARRIED_FILE = "src/Carried.java";
  private static final String CARRIED_ANCHOR = "var name = decode(content);";

  private static final String CARRIED_ROUND_JSON =
      "{\"findings\":[{\"risk\":\"medium\",\"file\":\""
          + CARRIED_FILE
          + "\",\"line\":166,\"title\":\"Undecodable content\",\"description\":\"d\","
          + "\"suggestion_old\":\""
          + CARRIED_ANCHOR
          + "\"}],\"previous_findings_status\":[],\"summary\":null}";

  /** Round 1: the one MEDIUM finding this PR ever raised. */
  private static final ReviewResponse CARRIED_ROUND =
      ReviewResponse.builder()
          .findings(
              List.of(
                  ReviewResponse.Finding.builder()
                      .risk("medium")
                      .file(CARRIED_FILE)
                      .line(166)
                      .title("Undecodable content")
                      .description("d")
                      .suggestionOld(CARRIED_ANCHOR)
                      .build()))
          .build();

  /**
   * Round 3 of the PR #449 sequence, with round 2 having found nothing and reported round 1's
   * finding {@code carriedStatus}. The anchor is still in the diff, so nothing is superseded and
   * only the status bookkeeping decides the verdict.
   */
  private static ReviewContextLoader.ReviewContext afterZeroFindingRound(String carriedStatus) {
    var zeroFindingRound =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, carriedStatus, "n")))
            .build();
    return ReviewContextLoader.ReviewContext.builder(
            List.of(),
            () ->
                new DiffLineResolver(
                    Map.of(CARRIED_FILE, "@@ -166,1 +166,1 @@\n-old\n+" + CARRIED_ANCHOR)))
        .diff("diff")
        .priorAiResponseJsons(List.of("{\"findings\":[]}", CARRIED_ROUND_JSON))
        .priorAiResponses(List.of(zeroFindingRound, CARRIED_ROUND))
        .firstVisibleReview(false)
        .hasContext(true)
        .previousAiResponseJson(CARRIED_ROUND_JSON)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .reviewableFiles(
            List.of(
                FileDiff.builder(CARRIED_FILE)
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("")
                    .build()))
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  /**
   * #455 — one finding was ever raised on the PR, so exactly one may be reported unresolved. The
   * model's own status and the deterministic backstop each held it once, because the backstop
   * mapped the current round's ids over the zero-finding round instead of the round they name.
   */
  @Test
  void unresolvedCountAcrossAZeroFindingRoundStaysAtTheOneRealFinding() {
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    var stillUnresolved =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
            .build();

    var result =
        builderWithRealAnalyzer(summaryGenerator)
            .build(afterZeroFindingRound("unresolved"), stillUnresolved, CI_CLEAR, plan);

    assertEquals(
        1,
        result.unresolvedPreviousCount(),
        "the unresolved count must equal the number of distinct real findings still open");
  }

  /**
   * #455 — the PR's only prior finding is reported resolved this round, so nothing genuine is
   * outstanding and approval must return. Before the fix the backstop could not see that report
   * (its ids did not map through the zero-finding round) and a phantom held APPROVE open forever.
   */
  @Test
  void resolvedPriorFindingNoLongerPhantomHoldsApproveAfterAZeroFindingRound() {
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    var resolvedNow =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed")))
            .build();

    var result =
        builderWithRealAnalyzer(summaryGenerator)
            .build(afterZeroFindingRound("unresolved"), resolvedNow, CI_CLEAR, plan);

    assertEquals(0, result.unresolvedPreviousCount());
    assertEquals(
        ReviewState.APPROVE,
        result.reviewState(),
        "a PR with no genuine outstanding findings must be approvable again");
  }

  // ---------------------------------------------------------------------------------------------
  // #645 — a confidence hedge silently removes blocking eligibility. The gate is unchanged; what
  // the review must no longer do is stay silent about which gate produced the verdict.
  // ---------------------------------------------------------------------------------------------

  private static final String CONFIDENCE_HOLD_HEADLINE = "Severity did not decide this verdict";

  private static final String CONFIDENCE_HOLD_CLAUSE =
      "1 finding(s) were severe enough to block on their own, but the review hedged its confidence"
          + " in them";

  private static final VerdictBuilder.DiffStats ONE_FILE = new VerdictBuilder.DiffStats(1, 1, 0);

  private static ReviewResponse.Finding aiFinding(String risk, String confidence) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file("a.java")
        .line(1)
        .title("sink")
        .description("reaches a sink")
        .build();
  }

  private static ReviewResponse responseWithFindings(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder().findings(List.of(findings)).build();
  }

  private ReviewResult verdictFor(VerdictBuilder verdictBuilder, ReviewResponse response) {
    return verdictBuilder.buildResult(
        response, true, ONE_FILE, List.of(), List.of(), CI_CLEAR, List.of());
  }

  private VerdictBuilder builderWith(BlockingStrictness strictness) {
    return new VerdictBuilder(
        summaryGenerator,
        followUpAnalyzer,
        BotIdentity.from(List.of("thrillhousebot[bot]")),
        strictness);
  }

  /**
   * The round-6 React case: a HIGH finding the model hedged to medium confidence is removed from
   * blocking consideration entirely, so the PR gets a comment instead of a request for changes. The
   * verdict may stand, but both surfaces that explain it must say the hedge is what produced it.
   */
  @Test
  void aHedgedHighFindingSaysWhyItDidNotBlock() {
    var result = verdictFor(builder, responseWithFindings(aiFinding("high", "medium")));

    assertEquals(ReviewState.COMMENT, result.reviewState());
    var markdown = result.summaryMarkdown();
    assertTrue(markdown.contains(CONFIDENCE_HOLD_HEADLINE), markdown);
    assertTrue(
        markdown.contains(
            CONFIDENCE_HOLD_CLAUSE + ", so this review comments instead of requesting changes"),
        markdown);
    assertTrue(markdown.contains("`REVIEW_BLOCKING_STRICTNESS=strict`"), markdown);
    var checkSummary = CheckSummaries.of(result);
    assertTrue(
        checkSummary.contains("Not blocking: " + CONFIDENCE_HOLD_CLAUSE + "."), checkSummary);
  }

  /**
   * The Angular counter-case: another finding already carries the verdict, so the hedge changed
   * nothing. Disclosing it there would put a paragraph on every blocking review explaining an
   * outcome the review did not have — the noise a check run cannot afford.
   */
  @Test
  void aReviewThatAlreadyRequestsChangesDoesNotDiscloseAHold() {
    var result =
        verdictFor(
            builder, responseWithFindings(aiFinding("high", "medium"), aiFinding("high", "high")));

    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
    assertEquals(0, result.blockingWithheldByConfidence());
    assertFalse(result.summaryMarkdown().contains(CONFIDENCE_HOLD_HEADLINE));
    assertFalse(CheckSummaries.of(result).contains("Not blocking:"));
  }

  /** Severity, not confidence, is why a hedged medium does not block — nothing to disclose. */
  @Test
  void aHedgedMediumFindingIsNotAConfidenceHold() {
    var result = verdictFor(builder, responseWithFindings(aiFinding("medium", "medium")));

    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertEquals(0, result.blockingWithheldByConfidence());
    assertFalse(result.summaryMarkdown().contains(CONFIDENCE_HOLD_HEADLINE));
  }

  /** Each mode discloses the hold for exactly the severities its own severity gate would block. */
  @Test
  void theHoldIsReportedPerModeAgainstThatModesSeverityBar() {
    var lenient = builderWith(BlockingStrictness.LENIENT);
    var hedgedHigh = verdictFor(lenient, responseWithFindings(aiFinding("high", "medium")));
    assertEquals(0, hedgedHigh.blockingWithheldByConfidence());
    assertFalse(hedgedHigh.summaryMarkdown().contains(CONFIDENCE_HOLD_HEADLINE));

    var hedgedCritical = verdictFor(lenient, responseWithFindings(aiFinding("critical", "medium")));
    assertEquals(1, hedgedCritical.blockingWithheldByConfidence());
    assertTrue(hedgedCritical.summaryMarkdown().contains(CONFIDENCE_HOLD_HEADLINE));

    // STRICT has no confidence gate, so the same finding blocks and nothing is withheld.
    var strict =
        verdictFor(
            builderWith(BlockingStrictness.STRICT),
            responseWithFindings(aiFinding("high", "medium")));
    assertEquals(ReviewState.REQUEST_CHANGES, strict.reviewState());
    assertEquals(0, strict.blockingWithheldByConfidence());
  }

  /**
   * The hedge is equally decisive on a previous finding still open, which reaches the gate through
   * {@code outstanding} but produces no new-finding counts — so the disclosure must survive the
   * check-run summary's no-new-findings branch too.
   */
  @Test
  void anUnresolvedPreviousHedgedHighIsDisclosedWithNoNewFindings() {
    when(followUpAnalyzer.toStatuses(any()))
        .thenReturn(List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still open")));
    var previous =
        new Finding(RiskLevel.HIGH, Confidence.MEDIUM, "a.java", 7, "sink", "d", null, null);

    var result =
        builder.buildResult(
            CLEAN_RESPONSE, false, ONE_FILE, List.of(), List.of(previous), CI_CLEAR, List.of());

    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertEquals(1, result.blockingWithheldByConfidence());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(checkSummary.contains("previous finding(s) remain unresolved"), checkSummary);
    assertTrue(
        checkSummary.contains("Not blocking: " + CONFIDENCE_HOLD_CLAUSE + "."), checkSummary);
  }

  /** A diff the review never saw in full is the larger caveat and keeps the top of the summary. */
  @Test
  void theCoverageBannerStaysAboveTheConfidenceHold() {
    var truncated =
        new VerdictBuilder.DiffStats(
            1,
            1,
            0,
            1,
            ReviewResult.TruncationDetail.builder().omittedFileNames(List.of("f.java")).build());

    var result =
        builder.buildResult(
            responseWithFindings(aiFinding("high", "medium")),
            true,
            truncated,
            List.of(),
            List.of(),
            CI_CLEAR,
            List.of());

    var markdown = result.summaryMarkdown();
    assertTrue(markdown.startsWith(ReviewResult.TRUNCATION_NOTICE_LEAD_IN), markdown);
    assertTrue(
        markdown.indexOf(ReviewResult.TRUNCATION_NOTICE_LEAD_IN)
            < markdown.indexOf(CONFIDENCE_HOLD_HEADLINE),
        markdown);
  }

  private static final CiStatusEvaluator.CiEvaluation CI_PENDING =
      new CiStatusEvaluator.CiEvaluation(
          List.of(new ReviewResult.CiCheck("build", "check-run", "pending", null)), false);

  /**
   * #825 review: a revisit may only post the approval a review held on CI alone. VerdictBuilder
   * turns a findings-free verdict into anything but APPROVE in exactly three ways — an unresolved
   * previous finding, the CI gate, a truncated diff — and {@code heldOnCiOnly} excludes the other
   * two. A confidence hold is not a fourth: it counts outstanding findings, so the verdict it
   * shapes carries one and is never held on CI alone.
   */
  @Test
  void aConfidenceHoldWithPendingCiIsNotHeldOnCiAlone() {
    var clean =
        builder.buildResult(
            CLEAN_RESPONSE, true, ONE_FILE, List.of(), List.of(), CI_PENDING, List.of());
    var hedged =
        builder.buildResult(
            responseWithFindings(aiFinding("high", "medium")),
            true,
            ONE_FILE,
            List.of(),
            List.of(),
            CI_PENDING,
            List.of());

    assertTrue(clean.heldOnCiOnly(), "a clean verdict held by pending CI is held on CI alone");
    assertEquals(ReviewState.COMMENT, hedged.reviewState());
    assertTrue(
        hedged.blockingWithheldByConfidence() > 0, "the finding's confidence withheld its block");
    assertFalse(
        hedged.heldOnCiOnly(),
        "a verdict the confidence hold shaped is not held on CI alone, so no revisit approves it");
  }

  @Test
  void strictGateHoldsApprovalOnPendingOrUnreadableCiOnly() {
    assertTrue(builder.ciHoldsApproval(CI_PENDING));
    assertTrue(builder.ciHoldsApproval(CI_UNREADABLE));
    assertFalse(builder.ciHoldsApproval(CI_CLEAR));
  }

  @Test
  void warnGateNeverHoldsApproval() {
    var warn =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            CiGatingMode.WARN);

    assertFalse(warn.ciHoldsApproval(CI_PENDING));
    assertFalse(warn.ciHoldsApproval(CI_UNREADABLE));
  }

  @Test
  void theVerificationDisclosureCountsThePostedFindings() {
    // angular #191, react #201: "covered 15 of the 16 finding(s)" over 15 posted findings; the
    // verifier had counted a candidate it rejected.
    var ctx = contextWithLineCapOmissions(0);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordVerificationCoverage(new VerificationCoverage(16, 15));

    var result = builder.build(ctx, postedFindings(15, 14), CI_CLEAR, plan);

    assertEquals(new VerificationCoverage(15, 14), result.truncation().verification());
    assertTrue(
        result.summaryMarkdown().contains("only covered 14 of the 15 finding(s)"),
        result.summaryMarkdown());
  }

  @Test
  void aDisclosureWhoseUnverifiedFindingsAllLeftDisclosesNothing() {
    var secret =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("Config.java")
            .line(3)
            .title(SecurityRule.GITHUB_TOKEN.secretTitleHead() + " (ghp_…, 40 chars)")
            .description("d\n\n" + SecurityScan.PROVENANCE)
            .build();
    var posted = new ArrayList<>(postedFindings(1, 1).findings());
    posted.add(
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("medium")
            .file("a.java")
            .line(9)
            .title("No description")
            .build());
    posted.add(secret);

    var coverage =
        VerdictBuilder.postedCoverage(new VerificationCoverage(3, 2), List.copyOf(posted));

    assertEquals(new VerificationCoverage(2, 2), coverage);
    assertFalse(coverage.disclosed());
    assertEquals(
        new VerificationCoverage(4, 4),
        VerdictBuilder.postedCoverage(new VerificationCoverage(4, 4), List.of()));
  }

  @Test
  void aFindingTheVerifierLeftUnscreenedCountsAsUncoveredThoughItHadNoDescription() {
    // The fail-open path gives a finding with no description the note itself, so a null
    // description on a posted finding never hides an unverified one.
    var bare =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("a.java")
            .line(4)
            .title("Bare")
            .build();

    var coverage =
        VerdictBuilder.postedCoverage(
            new VerificationCoverage(2, 1),
            List.of(bare, FindingVerificationService.markUnscreened(bare)));

    assertEquals(new VerificationCoverage(2, 1), coverage);
  }

  @Test
  void aModelFindingWithAScanLikeTitleIsCountedAsTheModels() {
    // Only the scan's provenance line makes a finding the scan's; a model title that starts like
    // one is still a model finding the verifier screened.
    var lookalike =
        FindingVerificationService.markUnscreened(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("Config.java")
                .line(3)
                .title(SecurityRule.GITHUB_TOKEN.secretTitleHead() + " (from the model)")
                .description("The model's own words.")
                .build());

    assertEquals(
        new VerificationCoverage(1, 0),
        VerdictBuilder.postedCoverage(new VerificationCoverage(2, 1), List.of(lookalike)));
  }

  private static SupersededFindingsCarryover.Verified verifiedEarlier(
      ReviewResponse.Finding finding) {
    return new SupersededFindingsCarryover.Verified(
        finding, "", "23e277100000000", SupersededFindingsCarryover.idOf(finding));
  }

  private static final BotIdentity ACME = BotIdentity.of("acme-reviewer[bot]");

  private static final String ACME_INSTRUCTION =
      "To clear an item that has no review thread, comment `@acme-reviewer resolved"
          + " <path>:<line> — <title>` on this pull request once it is fixed, or"
          + " `@acme-reviewer declined <path>:<line> — <title>` with the reason on the next"
          + " line, using the item's own path, line and title. Both need write access to the"
          + " repository.";

  /** What else holds a round that raised nothing new. */
  private enum Hold {
    NONE,
    CI_FAILING,
    CI_UNREADABLE,
    TRUNCATED,
    CONFIDENCE
  }

  /** A round with nothing new and {@code open} still open, held by {@code hold} as well. */
  private static ReviewResult nothingNewOver(List<Finding> open, Hold hold) {
    var statuses = new ArrayList<ReviewResult.PreviousFindingStatus>();
    for (var id = 1; id <= Math.max(open.size(), 1); id++) {
      statuses.add(new ReviewResult.PreviousFindingStatus(id, "unresolved", "still there"));
    }
    var checks =
        hold == Hold.CI_FAILING
            ? List.of(new ReviewResult.CiCheck("build", "check-run", "failing", "failure"))
            : List.<ReviewResult.CiCheck>of();
    return ReviewResult.builder(
            List.of(),
            new ReviewResult.Verdict(
                ReviewState.COMMENT, false, ReviewResult.CheckRunSettings.DEFAULT))
        .previousStatuses(statuses)
        .offendingCiChecks(checks)
        .omittedFiles(hold == Hold.TRUNCATED ? 2 : 0)
        .ciUnreadable(hold == Hold.CI_UNREADABLE)
        .blockingWithheldByConfidence(hold == Hold.CONFIDENCE ? 1 : 0)
        .openPreviousFindings(open)
        .build();
  }

  private static long instructionsIn(String summary) {
    return summary.split(Pattern.quote("To clear an item"), -1).length - 1L;
  }

  /** The thread the bot opened for {@code finding}, as the pull request carries it. */
  private static GitHubReviewClient.PullRequestComment threadOf(long id, Finding finding) {
    return GitHubReviewClient.PullRequestComment.builder(id)
        .path(finding.file())
        .body("**" + finding.risk() + " — " + finding.title() + "**\n\n" + finding.description())
        .user(new GitHubReviewClient.ReviewResponse.User("acme-reviewer[bot]"))
        .build();
  }

  /** The check-run summary of {@code result} on a pull request that carries {@code threads}. */
  private static String checkSummaryOver(
      ReviewResult result, GitHubReviewClient.PullRequestComment... threads) {
    return VerdictBuilder.checkSummaryForResult(
        result,
        ACME,
        ManifestThreads.onThePullRequest(new InlineComments(List.of(threads), true), ACME));
  }

  // The check run is read without the review body. Whatever else holds the round, a summary that
  // says findings remain unresolved ends with the one instruction when one of them has no thread,
  // under the deployment's login, and nothing follows it.
  @ParameterizedTest
  @EnumSource(Hold.class)
  void aCheckSummarySayingFindingsRemainEndsWithTheInstructionWhenOneHasNoThread(Hold hold) {
    var threaded = new Finding(RiskLevel.MEDIUM, "src/A.java", 3, "Leak", "d", null, null);
    var doubleCheck =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/A.java", 9, "Maybe", "d", null, null);

    var summary =
        checkSummaryOver(
            nothingNewOver(List.of(threaded, doubleCheck), hold), threadOf(11L, threaded));

    assertTrue(summary.contains("2 previous finding(s) remain unresolved"), summary);
    assertEquals(1, instructionsIn(summary), summary);
    assertTrue(summary.endsWith(" " + ACME_INSTRUCTION), summary);
    assertFalse(summary.contains("@thrillhousebot"), summary);
  }

  // The other direction: every open finding has a thread to reply on, so nothing is added.
  @ParameterizedTest
  @EnumSource(Hold.class)
  void aCheckSummaryOverFindingsThatAllHaveThreadsCarriesNoInstruction(Hold hold) {
    var threaded = new Finding(RiskLevel.MEDIUM, "src/A.java", 3, "Leak", "d", null, null);
    var other = new Finding(RiskLevel.LOW, "src/A.java", 9, "Nit", "d", null, null);

    var summary =
        checkSummaryOver(
            nothingNewOver(List.of(threaded, other), hold),
            threadOf(11L, threaded),
            threadOf(12L, other));

    assertTrue(summary.contains("2 previous finding(s) remain unresolved"), summary);
    assertEquals(0, instructionsIn(summary), summary);
  }

  // A finding rated for a thread has one only when the pull request carries it: past the comment
  // cap, or refused by GitHub, it has nothing to reply on, whatever its grade.
  @ParameterizedTest
  @EnumSource(Hold.class)
  void aCheckSummaryOverAFindingRatedForAThreadThatHasNoneGivesTheInstruction(Hold hold) {
    var threaded = new Finding(RiskLevel.MEDIUM, "src/A.java", 3, "Leak", "d", null, null);
    var neverPosted = new Finding(RiskLevel.HIGH, "src/Main.java", 20, "Overflow", "d", null, null);
    assertTrue(neverPosted.postsInline());

    var summary =
        checkSummaryOver(
            nothingNewOver(List.of(threaded, neverPosted), hold), threadOf(11L, threaded));

    assertTrue(summary.contains("2 previous finding(s) remain unresolved"), summary);
    assertEquals(1, instructionsIn(summary), summary);
    assertTrue(summary.endsWith(" " + ACME_INSTRUCTION), summary);
  }

  // A status still unresolved with no finding to list: nothing says which has a thread, so the
  // instruction is given, as the review body gives it in the list's place.
  @Test
  void aCheckSummaryOverOpenFindingsItCannotListGivesTheInstruction() {
    var summary = checkSummaryOver(nothingNewOver(List.of(), Hold.NONE));

    assertEquals(ReviewResult.unresolvedPreviousMessage(1) + " " + ACME_INSTRUCTION, summary);
  }

  @Test
  void aCheckSummaryWithNothingOpenOrWithNewFindingsCarriesNoInstruction() {
    var acmeBuilder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            mock(FollowUpAnalyzer.class),
            ACME,
            BlockingStrictness.BALANCED);
    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE)).build();
    var doubleCheck =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/A.java", 9, "Maybe", "d", null, null);
    var withNew =
        ReviewResult.builder(
                List.of(doubleCheck),
                new ReviewResult.Verdict(
                    ReviewState.COMMENT, false, ReviewResult.CheckRunSettings.DEFAULT))
            .lowCount(1)
            .previousStatuses(
                List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still there")))
            .openPreviousFindings(List.of(doubleCheck))
            .build();

    assertEquals(0, instructionsIn(acmeBuilder.checkSummary(clean, InlineComments.NONE)));
    assertEquals(
        0,
        instructionsIn(acmeBuilder.checkSummary(withNew, InlineComments.NONE)),
        acmeBuilder.checkSummary(withNew, InlineComments.NONE));
  }

  @Test
  void buildPopulatesCheckedScopeFromDeterministicPipelineStateOnly() {
    var summaryCapture = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryInputs.class);
    var strictBuilder =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            CiGatingMode.STRICT,
            BlockingStrictness.BALANCED,
            new SecurityScan(true, true, 3.5, List.of()));
    var files =
        List.of(
            FileDiff.builder("src/Main.java")
                .status("modified")
                .additions(2)
                .changes(2)
                .patch("@@ -1 +1 @@\n+int x = 1;")
                .build(),
            FileDiff.builder("src/Moved.java")
                .status("renamed")
                .patch("")
                .previousFilename("src/Old.java")
                .build(),
            FileDiff.builder("package-lock.json")
                .status("modified")
                .additions(10)
                .changes(10)
                .patch("")
                .build());
    var reviewable = List.of(files.getFirst());
    var ctx =
        ReviewContextLoader.ReviewContext.builder(files, () -> new DiffLineResolver(Map.of()))
            .instructions(
                new InstructionsResolver.ResolvedInstructions("Follow style.", ".github/bot.md"))
            .pathInstructions(
                new PathScopedInstructions(
                    List.of(
                        new PathScopedInstructions.AppliedScope(
                            "src/**", "Check nulls.", List.of("src/Main.java"))),
                    ".github/thrillhousebot.yml"))
            .configKeyContext("Key docs")
            .patchCoverage("Line 1 uncovered")
            .reviewableFiles(reviewable)
            .verifiedWriters(KnownWriters.ALL)
            .build();
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(
                List.of(new DiffBudgetPlanner.DiffBatch("diff", reviewable, 10)), true)
            .build();
    plan.recordVerificationCoverage(new VerificationCoverage(2, 2));

    strictBuilder.build(
        ctx,
        CLEAN_RESPONSE,
        CI_CLEAR,
        plan,
        new VerdictBuilder.RoundSources(
            "",
            CiFailureCitations.NONE,
            new VerdictBuilder.LinkedIssueContext(
                "Issues this pull request is linked to: #42\n\n### Issue #42: Limit",
                BaseCodeCitations.NONE),
            new VerdictBuilder.CheckedInputs(true, true, 3, true, true),
            null,
            null));

    verify(summaryGenerator)
        .generate(any(PrSummaryGenerator.SummaryRequest.class), summaryCapture.capture());
    var checked = summaryCapture.getValue().descriptionSources().checked();
    assertEquals(1, checked.filesReviewed());
    assertEquals(1, checked.pureRenames());
    assertEquals(1, checked.ignoredFiles());
    assertTrue(checked.dimensionRouted());
    assertEquals(
        List.of(
            "functional-correctness",
            "security",
            "regressions",
            "comment-contradicts-code",
            "code-quality-and-complexity",
            "producer-consumer"),
        checked.dimensions());
    assertTrue(checked.verifierRan());
    assertEquals(2, checked.verifierCandidates());
    assertTrue(checked.secretScanRan());
    assertTrue(checked.iacScanRan());
    assertEquals("strict", checked.ciGatingStatus());
    assertTrue(checked.staticAnalysisUsed());
    assertTrue(checked.ciFailureContextUsed());
    assertEquals(1, checked.linkedIssuesCount());
    assertTrue(checked.patchCoverageUsed());
    assertEquals(3, checked.learningsCount());
    assertEquals(1, checked.pathRulesCount());
    assertEquals(".github/bot.md", checked.instructionsSource());
    assertTrue(checked.configKeyContextUsed());
  }

  @Test
  void buildNeverClaimsDisabledOrFailOpenChecksInCheckedScope() {
    var summaryCapture = ArgumentCaptor.forClass(PrSummaryGenerator.SummaryInputs.class);
    var offBuilder =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            CiGatingMode.OFF,
            BlockingStrictness.BALANCED,
            SecurityScan.disabled());
    var ctx = contextWithLineCapOmissions(0, List.of());
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();
    plan.recordVerificationCoverage(new VerificationCoverage(1, 0));

    offBuilder.build(
        ctx,
        CLEAN_RESPONSE,
        CI_UNREADABLE,
        plan,
        new VerdictBuilder.RoundSources(
            "",
            CiFailureCitations.NONE,
            new VerdictBuilder.LinkedIssueContext("", BaseCodeCitations.NONE),
            new VerdictBuilder.CheckedInputs(true, false, 0, false, false),
            null,
            null));

    verify(summaryGenerator)
        .generate(any(PrSummaryGenerator.SummaryRequest.class), summaryCapture.capture());
    var checked = summaryCapture.getValue().descriptionSources().checked();
    assertEquals(0, checked.filesReviewed());
    assertTrue(checked.dimensions().isEmpty());
    assertFalse(checked.verifierRan());
    assertFalse(checked.secretScanRan());
    assertFalse(checked.iacScanRan());
    assertEquals("", checked.ciGatingStatus());
    assertFalse(checked.patchCoverageUsed());
    assertEquals(0, checked.linkedIssuesCount());
    assertEquals(0, checked.pathRulesCount());
    assertEquals("", checked.instructionsSource());
    assertFalse(checked.configKeyContextUsed());
  }

  @Test
  void checkFailOnModesControlConclusionWithoutChangingReviewState() {
    var medium =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("a.java")
            .line(1)
            .title("Med")
            .description("desc")
            .build();
    var low =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("a.java")
            .line(2)
            .title("Low")
            .description("desc")
            .build();
    var highLowConf =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("low")
            .file("a.java")
            .line(3)
            .title("Hedged")
            .description("desc")
            .build();
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();

    var mediumResult =
        builderForFailOn(CheckFailOn.MEDIUM)
            .build(
                contextWithLineCapOmissions(0),
                ReviewResponse.builder().findings(List.of(medium)).build(),
                CI_CLEAR,
                plan);
    assertEquals(ReviewState.COMMENT, mediumResult.reviewState());
    assertEquals("failure", mediumResult.checkRunConclusion());

    var lowUnderMedium =
        builderForFailOn(CheckFailOn.MEDIUM)
            .build(
                contextWithLineCapOmissions(0),
                ReviewResponse.builder().findings(List.of(low)).build(),
                CI_CLEAR,
                plan);
    assertEquals(ReviewState.COMMENT, lowUnderMedium.reviewState());
    assertEquals("neutral", lowUnderMedium.checkRunConclusion());

    var hedgedHighUnderMedium =
        builderForFailOn(CheckFailOn.MEDIUM)
            .build(
                contextWithLineCapOmissions(0),
                ReviewResponse.builder().findings(List.of(highLowConf)).build(),
                CI_CLEAR,
                plan);
    assertEquals(ReviewState.COMMENT, hedgedHighUnderMedium.reviewState());
    assertEquals("failure", hedgedHighUnderMedium.checkRunConclusion());

    var lowUnderAny =
        builderForFailOn(CheckFailOn.ANY)
            .build(
                contextWithLineCapOmissions(0),
                ReviewResponse.builder().findings(List.of(low)).build(),
                CI_CLEAR,
                plan);
    assertEquals(ReviewState.COMMENT, lowUnderAny.reviewState());
    assertEquals("failure", lowUnderAny.checkRunConclusion());

    var ciHeldUnderAny =
        builderForFailOn(CheckFailOn.ANY)
            .build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_OFFENDING, plan);
    assertTrue(ciHeldUnderAny.heldOnCiOnly());
    assertEquals(ReviewState.COMMENT, ciHeldUnderAny.reviewState());
    assertEquals("neutral", ciHeldUnderAny.checkRunConclusion());

    assertEquals(CheckFailOn.ANY, lowUnderAny.checkFailOn());
  }

  @Test
  void checkFailOnCountsCarriedOpenFindingsFromEarlierRoundsAndHonorsRepoOverride() {
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();
    var earlierMedium = new Finding(RiskLevel.MEDIUM, "a.java", 1, "Old med", "desc", null, null);
    var roundResult =
        builderForFailOn(CheckFailOn.BLOCKING)
            .build(contextWithRepoCheckFailOn(CheckFailOn.MEDIUM), CLEAN_RESPONSE, CI_CLEAR, plan);
    // Direct buildResult test with openPreviousFindings under deployment CheckFailOn.MEDIUM:
    var carriedResult =
        builderForFailOn(CheckFailOn.MEDIUM)
            .buildResult(
                CLEAN_RESPONSE,
                false,
                new VerdictBuilder.DiffStats(1, 1, 0),
                List.of(),
                List.of(earlierMedium),
                CI_CLEAR,
                List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still open")));
    assertEquals(ReviewState.COMMENT, carriedResult.reviewState());
    assertEquals("failure", carriedResult.checkRunConclusion());
    assertEquals(ReviewState.APPROVE, roundResult.reviewState());
    assertEquals("success", roundResult.checkRunConclusion());

    var repoOverrideOnLow =
        builderForFailOn(CheckFailOn.BLOCKING)
            .build(
                contextWithRepoCheckFailOn(CheckFailOn.ANY),
                ReviewResponse.builder()
                    .findings(
                        List.of(
                            ReviewResponse.Finding.builder()
                                .risk("low")
                                .confidence("high")
                                .file("a.java")
                                .line(2)
                                .title("Low")
                                .description("d")
                                .build()))
                    .build(),
                CI_CLEAR,
                plan);
    assertEquals(ReviewState.COMMENT, repoOverrideOnLow.reviewState());
    assertEquals("failure", repoOverrideOnLow.checkRunConclusion());

    var repoLoosensOnDefaultBranch =
        builderForFailOn(CheckFailOn.ANY)
            .build(
                contextWithRepoCheckFailOn(CheckFailOn.BLOCKING),
                ReviewResponse.builder()
                    .findings(
                        List.of(
                            ReviewResponse.Finding.builder()
                                .risk("low")
                                .confidence("high")
                                .file("a.java")
                                .line(2)
                                .title("Low")
                                .description("d")
                                .build()))
                    .build(),
                CI_CLEAR,
                plan);
    assertEquals(ReviewState.COMMENT, repoLoosensOnDefaultBranch.reviewState());
    assertEquals("neutral", repoLoosensOnDefaultBranch.checkRunConclusion());
  }

  @Test
  void configConstructorParsesCheckFailOnAndFallsBackOnUnknown() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(review);
    when(review.ciGating()).thenReturn("strict");
    when(review.blockingStrictness()).thenReturn("balanced");
    when(review.checkFailOn()).thenReturn("medium");
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();
    var med =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("a.java")
            .line(1)
            .title("Med")
            .description("d")
            .build();

    var mediumBuilder =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            config);
    var res =
        mediumBuilder.build(
            contextWithLineCapOmissions(0),
            ReviewResponse.builder().findings(List.of(med)).build(),
            CI_CLEAR,
            plan);
    assertEquals(ReviewState.COMMENT, res.reviewState());
    assertEquals("failure", res.checkRunConclusion());

    when(review.checkFailOn()).thenReturn("bogus");
    var fallbackBuilder =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            config);
    var fallbackRes =
        fallbackBuilder.build(
            contextWithLineCapOmissions(0),
            ReviewResponse.builder().findings(List.of(med)).build(),
            CI_CLEAR,
            plan);
    assertEquals("neutral", fallbackRes.checkRunConclusion());
  }

  @Test
  void nullCheckFailOnDefaultsToBlockingInTheResult() {
    var nullBuilder =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            (CheckFailOn) null);
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();
    var med =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("a.java")
            .line(1)
            .title("Med")
            .description("d")
            .build();
    var res =
        nullBuilder.build(
            contextWithRepoCheckFailOn(null),
            ReviewResponse.builder().findings(List.of(med)).build(),
            CI_CLEAR,
            plan);
    assertEquals("neutral", res.checkRunConclusion());
    assertEquals(CheckFailOn.BLOCKING, res.checkFailOn());
  }

  @Test
  void nullCheckRunSettingsDefaultToBlockingAndBalanced() {
    var nullSettingsBuilder =
        new VerdictBuilder(
            summaryGenerator,
            followUpAnalyzer,
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            CiGatingMode.STRICT,
            (ReviewResult.CheckRunSettings) null,
            SecurityScan.disabled());
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();

    var result =
        nullSettingsBuilder.build(contextWithLineCapOmissions(0), CLEAN_RESPONSE, CI_CLEAR, plan);

    assertEquals(CheckFailOn.BLOCKING, result.checkFailOn());
    assertEquals(BlockingStrictness.BALANCED, result.checkRunSettings().blockingStrictness());
  }

  @Test
  void aCheckFailOnConstructorWithoutAnExplicitCapLeavesEveryInlineFindingThreaded() {
    var priorJson =
        """
        {"findings": [{"risk": "medium", "confidence": "low", "file": "src/Gone.java", "line": 10,
          "title": "Unsafe regex", "description": "d"}]}
        """;
    var prior =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("low")
                        .file("src/Gone.java")
                        .line(10)
                        .title("Unsafe regex")
                        .description("d")
                        .build()))
            .build();
    var current =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("high")
                        .confidence("high")
                        .file("src/Gone.java")
                        .line(10)
                        .title("Unsafe regex")
                        .description("d")
                        .build()))
            .build();
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();

    var result =
        builderForFailOn(CheckFailOn.ANY)
            .build(followUpContext("src/Gone.java", priorJson, prior), current, CI_CLEAR, plan);

    assertEquals(1, result.findings().size());
    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
  }

  private VerdictBuilder builderForFailOn(CheckFailOn checkFailOn) {
    return new VerdictBuilder(
        summaryGenerator,
        followUpAnalyzer,
        BotIdentity.from(List.of("thrillhousebot[bot]")),
        checkFailOn);
  }

  private static ReviewContextLoader.ReviewContext contextWithRepoCheckFailOn(
      CheckFailOn repoCheckFailOn) {
    return ReviewContextLoader.ReviewContext.builder(
            List.of(), () -> new DiffLineResolver(Map.of()))
        .diff("diff")
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .reviewableFiles(
            List.of(
                FileDiff.builder("a.java")
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("")
                    .build()))
        .verifiedWriters(KnownWriters.ALL)
        .repoSettings(
            new RepoSettings(
                List.of(),
                List.of(),
                "",
                repoCheckFailOn == null ? null : repoCheckFailOn.name().toLowerCase(Locale.ROOT),
                ".github/thrillhousebot.yml",
                ""))
        .build();
  }

  @Test
  void delegatingConstructorsDefaultCheckFailOnToBlocking() {
    var bot = BotIdentity.from(List.of("thrillhousebot[bot]"));
    var plan = DiffBudgetPlanner.BudgetPlan.builder(List.of(), false).build();
    var low =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("low")
                        .confidence("high")
                        .file("a.java")
                        .line(1)
                        .title("Low")
                        .description("d")
                        .build()))
            .build();

    var warnStrict =
        new VerdictBuilder(
            summaryGenerator, followUpAnalyzer, bot, CiGatingMode.WARN, BlockingStrictness.STRICT);
    new VerdictBuilder(
        summaryGenerator,
        followUpAnalyzer,
        bot,
        CiGatingMode.WARN,
        BlockingStrictness.STRICT,
        SecurityScan.disabled());
    new VerdictBuilder(
        summaryGenerator,
        followUpAnalyzer,
        bot,
        CiGatingMode.WARN,
        BlockingStrictness.STRICT,
        SecurityScan.disabled(),
        () -> 3);
    new VerdictBuilder(
        summaryGenerator,
        followUpAnalyzer,
        bot,
        CiGatingMode.WARN,
        new ReviewResult.CheckRunSettings(CheckFailOn.ANY, BlockingStrictness.STRICT),
        SecurityScan.disabled());

    var res = warnStrict.build(contextWithLineCapOmissions(0), low, CI_CLEAR, plan);
    assertEquals("neutral", res.checkRunConclusion());
  }
}
