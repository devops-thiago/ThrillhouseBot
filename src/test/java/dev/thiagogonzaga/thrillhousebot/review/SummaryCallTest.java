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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewService;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncatedResponseSalvager;
import java.util.List;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link SummaryCall} on its own (#1787). The summary step as a review reaches it,
 * with its degradations, clamps and carryovers, is driven through {@link FindingPipeline#run} in
 * {@code FindingPipelineTest}.
 */
class SummaryCallTest {

  private final AiReviewService aiReviewService = mock(AiReviewService.class);
  private final DiffBudgetPlanner budgetPlanner = mock(DiffBudgetPlanner.class);
  private final ReviewTokenLedger tokenLedger = mock(ReviewTokenLedger.class);

  private SummaryCall summaryCall(SummaryVerificationService verification, ObjectMapper mapper) {
    return new SummaryCall(
        aiReviewService,
        verification,
        mapper,
        BotIdentity.from(List.of("thrillhousebot[bot]")),
        budgetPlanner,
        new TokenCounter(),
        tokenLedger,
        new TruncatedResponseSalvager(TestMappers.strict()));
  }

  private SummaryCall summaryCall() {
    return summaryCall(SummaryVerificationService.disabled(), TestMappers.strict());
  }

  private static ReviewSession session() {
    var session =
        ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 1, "PR", "sha");
    session.id = 42L;
    return session;
  }

  private static PromptInputs inputs() {
    return PromptInputs.builder().prContext("ctx").projectStack("stack").build();
  }

  private static DiffBudgetPlanner.BudgetPlan plan() {
    return DiffBudgetPlanner.BudgetPlan.builder(
            List.of(new DiffBudgetPlanner.DiffBatch("### a.java\n", List.of(), 10)), true)
        .build();
  }

  private static ReviewResponse oneFinding() {
    return ReviewResponse.builder()
        .findings(
            List.of(
                ReviewResponse.Finding.builder()
                    .risk("medium")
                    .confidence("high")
                    .file("a.java")
                    .line(1)
                    .title("A")
                    .description("desc")
                    .suggestionOld("old line")
                    .suggestionNew("new line")
                    .build()))
        .build();
  }

  /**
   * The lines this class logs moved out of {@link FindingPipeline} with it and keep that class's
   * category, the one operators filter on: the constant is its name, and a line is logged there.
   */
  @Test
  void itsLinesAreLoggedUnderThePipelinesCategory() {
    var category = SummaryCall.LOG_CATEGORY;
    assertEquals(FindingPipeline.class.getName(), category);
    var plan = plan();

    List<String> warnings;
    try (var log = CapturedLog.of(FindingPipeline.class)) {
      summaryCall()
          .summarySkippedAtCallCap(
              session(), oneFinding(), plan, ReviewContexts.empty("en"), inputs());
      warnings = log.at(Level.WARNING);
    }

    assertEquals(1, warnings.size(), warnings.toString());
    assertTrue(warnings.get(0).contains("skips its summary call"), warnings.toString());
  }

  /**
   * #1846: a carried gap on an issue the pull request still links but whose read failed this round
   * reaches the stored summary; one on an issue it no longer links does not.
   */
  @Test
  void aCarriedGapStaysWhileItsIssueIsLinkedButUnreadAndLeavesOnceUnlinked() {
    var gap =
        "Linked issue #122: refuse archives larger than 64 MiB when unpacking — no changed file"
            + " checks the archive size.";
    var previous =
        IssueComments.of(
            PrSummaryGenerator.SUMMARY_MARKER
                + "\n"
                + PrSummaryGenerator.GAPS_HEADING
                + "\nIntro:\n- "
                + gap
                + "\n\n### Changes Overview\n",
            new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"));
    var ctx =
        ReviewContexts.empty("en").toBuilder().conversationComments(List.of(previous)).build();
    var section =
        """
        Issues this pull request is linked to: #120

        ### Issue #120: Upload limits
        Linked by: a closing keyword in the PR body
        Acceptance criteria (from the issue):
        - [ ] reject request bodies over the limit with 413
        """;
    var unread =
        inputs().toBuilder()
            .linkedIssues(section)
            .linkedIssueSet(new IssueTrackerProvider.LinkedSet(List.of("#120", "#122"), true));
    var unlinked =
        inputs().toBuilder()
            .linkedIssues(section)
            .linkedIssueSet(new IssueTrackerProvider.LinkedSet(List.of("#120"), true));

    var kept =
        summaryCall().summarySkippedAtCallCap(session(), oneFinding(), plan(), ctx, unread.build());
    var dropped =
        summaryCall()
            .summarySkippedAtCallCap(session(), oneFinding(), plan(), ctx, unlinked.build());

    assertEquals(List.of(gap), gapsOf(kept));
    assertEquals(List.of(), gapsOf(dropped));
  }

  /** The description gaps of {@code response}'s summary; none with no summary. */
  private static List<String> gapsOf(ReviewResponse response) {
    return response.summary() == null ? List.of() : response.summary().descriptionGaps();
  }

  /** #664: the call the cap left no room for is not made; the findings are kept and stored. */
  @Test
  void aSummarySkippedAtTheCallCapKeepsAndStoresTheFindingsWithoutACall() {
    var session = session();
    var plan = plan();
    var refined = oneFinding();

    var result =
        summaryCall()
            .summarySkippedAtCallCap(session, refined, plan, ReviewContexts.empty("en"), inputs());

    assertEquals(SummaryDegradation.SKIPPED_AT_CALL_CAP, plan.summaryDegradation());
    assertEquals(refined.findings(), result.findings());
    assertTrue(session.getAiResponseJson().contains("\"title\":\"A\""));
    verify(aiReviewService, never()).summarize(any(), any());
  }

  /**
   * At the spend ceiling the summary call is not made, the notice is not built, and the plan says
   * why.
   */
  @Test
  void atTheSpendCeilingTheSummaryCallIsNotMade() {
    var session = session();
    var plan = plan();
    when(tokenLedger.ceilingReached(42L)).thenReturn(true);

    var result =
        summaryCall()
            .withSummary(
                session,
                oneFinding(),
                inputs(),
                ReviewContexts.empty("en"),
                plan,
                PathMentions.NONE,
                SummaryCallTest::notBuilt);

    assertEquals(SummaryDegradation.SKIPPED_AT_CEILING, plan.summaryDegradation());
    assertEquals(1, result.findings().size());
    verify(aiReviewService, never()).summarize(any(), any());
  }

  /** The notice is the summary check's material: with the check off it is never built. */
  @Test
  void withTheSummaryCheckOffTheWithheldNoticeIsNotBuilt() {
    var session = session();
    var written =
        ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose("Adds a cache.").build();
    when(aiReviewService.summarize(eq(session), any()))
        .thenReturn(ReviewResponse.builder().summary(written).build());
    when(budgetPlanner.perCallInputBudget()).thenReturn(90_000);

    var result =
        summaryCall()
            .withSummary(
                session,
                oneFinding(),
                inputs(),
                ReviewContexts.empty("en"),
                plan(),
                PathMentions.NONE,
                SummaryCallTest::notBuilt);

    assertEquals(1, result.findings().size());
    verify(aiReviewService).summarize(eq(session), any());
  }

  /** A withheld notice for a path that must not read it. */
  private static String notBuilt() {
    throw new AssertionError("the withheld-material notice was built");
  }

  /**
   * #1206: the opt-in check reads the notice of withheld files it is handed, after the PR's scope
   * and ahead of the batches, so it reads the disclosure the review calls carried.
   */
  @Test
  void theSummaryCheckReadsTheWithheldNoticeAheadOfTheBatches() {
    var verification = mock(SummaryVerificationService.class);
    when(verification.enabled()).thenReturn(true);
    when(verification.verify(anyLong(), any(), anyList(), any()))
        .thenAnswer(
            inv ->
                new SummaryVerificationService.Verified(inv.getArgument(1), List.of(), List.of()));
    var session = session();
    var written =
        ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose("Adds a cache.").build();
    when(aiReviewService.summarize(eq(session), any()))
        .thenReturn(ReviewResponse.builder().summary(written).build());
    when(budgetPlanner.perCallInputBudget()).thenReturn(90_000);

    summaryCall(verification, TestMappers.strict())
        .withSummary(
            session,
            oneFinding(),
            inputs(),
            ReviewContexts.empty("en"),
            plan(),
            PathMentions.NONE,
            () -> "## Changed files omitted from AI review\n- big.bin\n\n");

    var material = ArgumentCaptor.forClass(SummaryVerificationService.Material.class);
    verify(verification).verify(eq(42L), any(), anyList(), material.capture());
    assertEquals(
        List.of("## Changed files omitted from AI review\n- big.bin\n\n", "### a.java\n"),
        material.getValue().diffParts());
  }

  @Test
  void aRoundsResultIsStoredOnItsSession() {
    var session = session();

    summaryCall().persistAiResponse(session, oneFinding());

    assertTrue(session.getAiResponseJson().contains("\"title\":\"A\""));
  }

  /** A result that cannot be written is stored as lost, not left as an earlier step's draft. */
  @Test
  void aResultThatCannotBeWrittenIsStoredAsLost() throws Exception {
    var throwingMapper = mock(ObjectMapper.class);
    when(throwingMapper.writeValueAsString(any())).thenThrow(new JacksonException("boom") {});
    var session = session();
    session.setAiResponseJson("{\"draft\":true}");

    List<String> warnings;
    try (var log = CapturedLog.of(FindingPipeline.class)) {
      summaryCall(SummaryVerificationService.disabled(), throwingMapper)
          .persistAiResponse(session, oneFinding());
      warnings = log.at(Level.WARNING);
    }

    assertEquals(SummaryCall.RESULT_NOT_STORED, session.getAiResponseJson());
    assertEquals(1, warnings.size(), warnings.toString());
  }

  /** The note counts every finding by severity, a missing risk as low. */
  @Test
  void theTrueTotalsNoteCountsEveryFindingBySeverity() {
    var findings =
        List.of(
            withRisk("critical"),
            withRisk("high"),
            withRisk("medium"),
            withRisk(null),
            withRisk("low"));

    assertEquals(
        "(+3 more findings not shown — base the summary counts on the true totals:"
            + " 5 total, 1 critical, 1 high, 1 medium, 2 low)",
        SummaryCall.trueTotalsNote(findings, 3));
  }

  private static ReviewResponse.Finding withRisk(String risk) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence("high")
        .file("a.java")
        .line(1)
        .title("A")
        .description("desc")
        .suggestionOld("old")
        .suggestionNew("new")
        .build();
  }

  @Test
  void withoutRefilledKeepsEveryCutAndChangesNothingWhenNothingWasCut() {
    var checked =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .medium(1)
            .overallAssessment("ok")
            .prPurpose("Sorts the rows.")
            .fileSummaries(
                List.of(
                    new ReviewResponse.FileSummary("a.java", "sorts rows"),
                    new ReviewResponse.FileSummary("c.java", "reads rows")))
            .walkthroughDiagram("flowchart TD\n  A --> B")
            .build();
    var verified =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .medium(1)
            .overallAssessment("ok")
            .fileSummaries(List.of(new ReviewResponse.FileSummary("c.java", "reads rows")))
            .build();
    var filled =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .medium(1)
            .overallAssessment("ok")
            .prPurpose("Adds a row cache.")
            .descriptionGaps(List.of("gap"))
            .suggestedLabels(List.of("cache"))
            .fileSummaries(
                List.of(
                    new ReviewResponse.FileSummary("c.java", "reads rows"),
                    new ReviewResponse.FileSummary("a.java", "caches rows"),
                    new ReviewResponse.FileSummary("b.java", "evicts")))
            .walkthroughDiagram("flowchart TD\n  P --> Q")
            .addressedGaps(List.of("G1"))
            .build();

    var kept = SummaryCall.withoutRefilled(checked, verified, filled);

    assertNull(kept.prPurpose());
    assertNull(kept.walkthroughDiagram());
    // Rows are screened before the carryover takes them (standingEarlierRows), not here.
    assertEquals(filled.fileSummaries(), kept.fileSummaries());
    assertEquals(List.of("gap"), kept.descriptionGaps());
    assertEquals(List.of("cache"), kept.suggestedLabels());
    assertEquals(List.of("G1"), kept.addressedGaps());
    assertSame(filled, SummaryCall.withoutRefilled(checked, checked, filled));
    assertSame(filled, SummaryCall.withoutRefilled(null, verified, filled));
    assertSame(filled, SummaryCall.withoutRefilled(checked, null, filled));
    assertNull(SummaryCall.withoutRefilled(checked, verified, null));
    // A purpose and a diagram the check kept are not touched.
    var partly =
        SummaryCall.withoutRefilled(
            checked,
            ReviewResponse.Summary.builder()
                .totalFindings(1)
                .medium(1)
                .overallAssessment("ok")
                .prPurpose("Sorts.")
                .walkthroughDiagram("flowchart TD\n  A --> B")
                .build(),
            filled);
    assertEquals("Adds a row cache.", partly.prPurpose());
    assertEquals("flowchart TD\n  P --> Q", partly.walkthroughDiagram());
    // Nothing to cut when the answer had no purpose or diagram to begin with.
    var bare = ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose(" ").build();
    var none =
        SummaryCall.withoutRefilled(
            bare,
            ReviewResponse.Summary.builder()
                .overallAssessment("ok")
                .walkthroughDiagram(" ")
                .build(),
            filled);
    assertEquals("Adds a row cache.", none.prPurpose());
    assertEquals("flowchart TD\n  P --> Q", none.walkthroughDiagram());
  }

  private static ReviewResponse.Summary rowsOnly(ReviewResponse.FileSummary... rows) {
    return ReviewResponse.Summary.builder()
        .totalFindings(1)
        .medium(1)
        .overallAssessment("ok")
        .prPurpose("p")
        .fileSummaries(List.of(rows))
        .build();
  }

  /**
   * #1627: an earlier row the check contradicts never stands; one it read and left fills the row it
   * cut; one it did not read (past the statement cap) does not fill a cut row, under any spelling
   * of the path, but still fills a file the answer had no row for.
   */
  @Test
  void anEarlierRowStandsUnlessTheCheckNamedItOrCutItsFileWithoutReadingIt() {
    var cutRow = new ReviewResponse.FileSummary("src/a/Cut.java", "sorts rows");
    var keptRow = new ReviewResponse.FileSummary("src/a/Kept.java", "reads rows");
    var checked = rowsOnly(cutRow, keptRow);
    var earlierJudged = new ReviewResponse.FileSummary("src/a/Cut.java", "caches rows");
    var earlierUnread = new ReviewResponse.FileSummary("a/Cut.java", "caches rows, unread");
    var earlierNamed = new ReviewResponse.FileSummary("src/a/Other.java", "writes a summary row");
    var earlierElsewhere = new ReviewResponse.FileSummary("src/a/Other.java", "evicts rows");
    var verified =
        new SummaryVerificationService.Verified(
            rowsOnly(keptRow), List.of(earlierJudged, earlierNamed), List.of(earlierNamed));

    var standing = SummaryCall.standingEarlierRows(checked, verified);

    assertTrue(standing.test(earlierJudged));
    assertFalse(standing.test(earlierUnread));
    assertFalse(standing.test(earlierNamed));
    assertTrue(standing.test(earlierElsewhere));
    // Nothing checked or nothing left: only a named row is held back.
    var nothing = new SummaryVerificationService.Verified(null, List.of(), List.of(earlierNamed));
    assertTrue(SummaryCall.standingEarlierRows(null, nothing).test(earlierUnread));
    assertFalse(SummaryCall.standingEarlierRows(null, nothing).test(earlierNamed));
    assertFalse(SummaryCall.standingEarlierRows(checked, nothing).test(earlierUnread));
  }
}
