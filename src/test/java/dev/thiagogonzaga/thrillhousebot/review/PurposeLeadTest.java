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

import static dev.thiagogonzaga.thrillhousebot.review.ai.AiResults.aiOk;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponseTruncatedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewService;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryVerifier;
import dev.thiagogonzaga.thrillhousebot.review.ai.TestResponseCaps;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncatedResponseSalvager;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The first sentence of "What this PR does" after a screen cut the one the summary call wrote
 * (#1626): the paragraph and the ribbon's excerpt open with a sentence that stands alone, the
 * previous round's lead on the same head when this round's screens and check keep it, else one
 * computed from the changed files. The answers are the round 20 corpus's (ThrillhouseBot-test#293
 * and #303).
 */
class PurposeLeadTest {

  /** ThrillhouseBot-test#293's changed files. */
  private static final List<FileDiff> JAVA_293 =
      files(
          ".github/workflows/java-ci.yml",
          "docs/CONFIG-JAVA.md",
          "java/.gitignore",
          "java/Dockerfile",
          "java/pom.xml",
          "java/src/main/java/bloodbank/AlertService.java",
          "java/src/main/java/bloodbank/App.java",
          "java/src/main/java/bloodbank/BloodUnit.java",
          "java/src/main/java/bloodbank/Config.java",
          "java/src/main/java/bloodbank/ExpiryTracker.java",
          "java/src/main/java/bloodbank/FridgeMonitor.java",
          "java/src/main/java/bloodbank/FridgeSensor.java",
          "java/src/main/java/bloodbank/InventoryApi.java",
          "java/src/main/java/bloodbank/SiteImporter.java",
          "java/src/main/java/bloodbank/UnitStore.java",
          "java/src/test/java/bloodbank/ExpiryTrackerTest.java",
          "docs/JAVA-V19.md");

  /** ThrillhouseBot-test#303's changed files. */
  private static final List<FileDiff> ZIG_303 =
      files(
          ".github/workflows/zig-ci.yml",
          "docs/CONFIG-ZIG.md",
          "zig/Dockerfile",
          "zig/build.zig",
          "zig/src/archive.zig",
          "zig/src/compactor.zig",
          "zig/src/config.zig",
          "zig/src/main.zig",
          "zig/src/reading.zig",
          "zig/src/source.zig",
          "zig/src/store.zig",
          "zig/src/tests.zig",
          "docs/ZIG-V19.md");

  /** What the summary call wrote on #293 in round 20: the lead states a size in words. */
  private static final String PURPOSE_293 =
      "Adds a small Java blood bank unit expiry tracker spanning ten source files in"
          + " java/src/main/java/bloodbank plus its build and Docker packaging: ExpiryTracker"
          + " handles unit registration, duplicate detection, an expiry sweep and warning-window"
          + " listing, with App wiring an HTTP entry point and AlertService reporting to the duty"
          + " officer, while FridgeMonitor/FridgeSensor report temperature status, SiteImporter"
          + " imports site inventory feeds, UnitStore persists units, and Config reads environment"
          + " settings. The change set also includes a first unit test suite, a Maven pom.xml and"
          + " Dockerfile, a GitHub Actions CI workflow, a configuration doc, and a renamed README"
          + " under docs.";

  private static final String REST_293 =
      "The change set also includes a first unit test suite, a Maven pom.xml and Dockerfile, a"
          + " GitHub Actions CI workflow, a configuration doc, and a renamed README under docs.";

  /** The lead the previous round on #293's head wrote. */
  private static final String PRIOR_LEAD_293 =
      "Introduces freature work for issue #291: a Java service that registers blood units per"
          + " collection site over HTTP, runs a scheduled sweep of expired units with alerts, and"
          + " lists units expiring within a configurable warning window.";

  /** What the summary call wrote on #303 in round 20: the check cut the lead on diff evidence. */
  private static final String PURPOSE_303 =
      "Adds a Zig service that reads 'hive_id,unix_ts,grams' samples from stdin, groups them into"
          + " hourly per-hive buckets with min, max, mean and count, archives each bucket once,"
          + " and writes buckets to SQLite through compact, reading, store, archive, source and"
          + " config modules under zig/src. The change also brings the build script"
          + " (zig/build.zig), a Dockerfile, environment-variable documentation in"
          + " docs/CONFIG-ZIG.md, and a zig-ci CI workflow, and renames README.md to"
          + " docs/ZIG-V19.md.";

  private static final String REST_303 =
      "The change also brings the build script (zig/build.zig), a Dockerfile,"
          + " environment-variable documentation in docs/CONFIG-ZIG.md, and a zig-ci CI workflow,"
          + " and renames README.md to docs/ZIG-V19.md.";

  /** The previous round's lead on #303's head, which makes the very claim the check cut. */
  private static final String PRIOR_LEAD_303 =
      "Implements issue #286: a Zig service that reads beehive scale samples from stdin, folds"
          + " them into hourly per-hive buckets (min, max, mean, count), archives each bucket, and"
          + " stores buckets in SQLite, skipping malformed lines.";

  private static final String CUT_S1 =
      "{\"contradicted\": [{\"id\": \"S1\", \"source\": \"diff\", \"evidence\": \"main.zig only"
          + " calls c.compact() and store.saveBucket(…); it never calls archive.put\"}]}";

  private static final String PURPOSE_HEADING = "### What this PR does\n";

  private final AiReviewService aiReviewService = mock(AiReviewService.class);
  private final SummaryVerifier verifier = mock(SummaryVerifier.class);
  private final DiffBudgetPlanner budgetPlanner = mock(DiffBudgetPlanner.class);
  private final ReviewTokenLedger tokenLedger = mock(ReviewTokenLedger.class);
  private final FindingVerificationService findingVerification =
      mock(FindingVerificationService.class);
  private ReviewSession session;

  @BeforeEach
  void setUp() {
    session =
        ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 1, "Round 20", "sha");
    session.id = 42L;
    when(aiReviewService.reviewBatch(any(), any(), anyInt(), anyInt()))
        .thenReturn(new ReviewResponse(List.of(), List.of(), null));
    when(aiReviewService.review(any(), any()))
        .thenReturn(new ReviewResponse(List.of(), List.of(), null));
    when(findingVerification.verify(anyLong(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(inv -> inv.getArgument(1));
    when(budgetPlanner.perCallInputBudget()).thenReturn(Integer.MAX_VALUE);
  }

  /**
   * #293: CountStatements cut the lead ("spanning ten source files"). With no earlier round, the
   * paragraph and the ribbon open with a lead naming the main areas the change touches.
   */
  @Test
  void aCutLeadIsReplacedByOneNamingTheChangedAreas() {
    var summary = summaryAfter(answer(PURPOSE_293), context(JAVA_293, List.of(), false), false);

    var lead = "This pull request changes files under java/, docs/ and .github/.";
    assertEquals(lead + " " + REST_293, summary.prPurpose());
    var rendered = rendered(summary);
    assertEquals(lead + " " + REST_293, purposeParagraph(rendered));
    assertEquals(List.of("> " + lead), ribbonExcerpts(rendered));
  }

  /**
   * #293 on the head the previous round reviewed: the lead that round wrote passes this round's
   * screens, so it opens the paragraph and the ribbon.
   */
  @Test
  void aCutLeadIsReplacedByThePreviousRoundsOnTheSameHead() {
    var prior = answer(PRIOR_LEAD_293 + " Reviewers should note the open findings.");

    var summary =
        summaryAfter(answer(PURPOSE_293), context(JAVA_293, List.of(round(prior)), true), false);

    assertEquals(PRIOR_LEAD_293 + " " + REST_293, summary.prPurpose());
    var rendered = rendered(summary);
    assertTrue(purposeParagraph(rendered).startsWith("Introduces freature work"), rendered);
    assertEquals(1, ribbonExcerpts(rendered).size(), rendered);
    assertTrue(ribbonExcerpts(rendered).getFirst().startsWith("> Introduces"), rendered);
  }

  /** An earlier lead this round's screens would cut, or one from another head, is not used. */
  @Test
  void aPreviousLeadThatAScreenCutsOrThatDescribesAnotherHeadIsNotUsed() {
    var sized = answer("It touches 6 files across the java tree. It also ships a Dockerfile.");

    var cut =
        summaryAfter(answer(PURPOSE_293), context(JAVA_293, List.of(round(sized)), true), false);
    var moved =
        summaryAfter(
            answer(PURPOSE_293),
            context(JAVA_293, List.of(round(answer(PRIOR_LEAD_293))), false),
            false);

    var computed = "This pull request changes files under java/, docs/ and .github/. " + REST_293;
    assertEquals(computed, cut.prPurpose());
    assertEquals(computed, moved.prPurpose());
  }

  /**
   * #303: the check cut the lead on diff evidence. The previous round's lead rode the same call and
   * makes the very claim it cut, so it is cut too, and a computed lead opens the paragraph.
   */
  @Test
  void aLeadTheCheckCutIsReplacedByAComputedOneWhenTheEarlierLeadIsContradictedToo() {
    when(verifier.verify(anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenAnswer(
            inv -> {
              String statements = inv.getArgument(0);
              var priorId =
                  statements.contains("[S3] Implements issue #286")
                      ? ", {\"id\": \"S3\", \"source\": \"diff\", \"evidence\": \"never archives\"}"
                      : "";
              return aiOk(CUT_S1.replace("}]}", "}" + priorId + "]}"));
            });

    var summary =
        summaryAfter(
            answer(PURPOSE_303),
            context(ZIG_303, List.of(round(answer(PRIOR_LEAD_303))), true),
            true);

    var lead = "This pull request changes files under zig/, docs/ and .github/.";
    assertEquals(lead + " " + REST_303, summary.prPurpose());
    var rendered = rendered(summary);
    assertEquals(lead + " " + REST_303, purposeParagraph(rendered));
    assertEquals(List.of("> " + lead), ribbonExcerpts(rendered));
  }

  /** #303 with an earlier lead the check judged and did not contradict: that lead opens it. */
  @Test
  void aLeadTheCheckCutIsReplacedByAnEarlierLeadTheCheckKept() {
    when(verifier.verify(anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk(CUT_S1));
    var earlier = "Implements issue #286: a Zig service that folds hive samples into buckets.";

    var summary =
        summaryAfter(
            answer(PURPOSE_303), context(ZIG_303, List.of(round(answer(earlier))), true), true);

    assertEquals(earlier + " " + REST_303, summary.prPurpose());
  }

  /**
   * A lead a screen cut while the check failed open: the earlier lead was never judged by this
   * round's check, so the computed lead is used.
   */
  @Test
  void anEarlierLeadTheCheckNeverJudgedIsNotUsed() {
    when(verifier.verify(anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenThrow(new IllegalStateException("provider down"));

    var summary =
        summaryAfter(
            answer(PURPOSE_293),
            context(JAVA_293, List.of(round(answer(PRIOR_LEAD_293))), true),
            true);

    assertEquals(
        "This pull request changes files under java/, docs/ and .github/. " + REST_293,
        summary.prPurpose());
  }

  /** A salvaged summary whose lead the count screen cuts opens with a lead that stands alone. */
  @Test
  void aSalvagedSummaryWhoseLeadIsCutOpensWithAComputedLead() throws Exception {
    var partial =
        "{\"findings\":[],\"summary\":{\"total_findings\":0,\"critical\":0,\"high\":0,"
            + "\"medium\":0,\"low\":0,\"overall_assessment\":\"Solid.\",\"pr_purpose\":"
            + new ObjectMapper().writeValueAsString(PURPOSE_293)
            + ",\"description_gaps\":[]},\"previous_findings_status\":[{\"id\":7";
    when(aiReviewService.summarize(any(), any()))
        .thenThrow(new AiResponseTruncatedException("finish_reason=length", partial, true));

    var summary =
        pipeline(SummaryVerificationService.disabled())
            .run(
                session,
                inputs(),
                context(JAVA_293, List.of(), false),
                plan(),
                new DiffLineResolver(Map.of()),
                ReviewEvidence.NONE)
            .summary();

    assertEquals(
        "This pull request changes files under java/, docs/ and .github/. " + REST_293,
        summary.prPurpose());
  }

  /** Every purpose sentence a screen cuts is logged with the screen and its place, no text. */
  @Test
  void eachPurposeCutIsLoggedByTheScreenThatMadeIt() {
    try (var overview = CapturedLog.of(OverviewScreen.class)) {
      summaryAfter(answer(PURPOSE_293), context(JAVA_293, List.of(), false), false);

      var lines = overview.at(Level.INFO);
      assertEquals(
          List.of("Overview screen cut purpose sentence 1 of 2: CountStatements"),
          lines,
          lines::toString);
      assertTrue(lines.stream().noneMatch(l -> l.contains("blood bank")), lines::toString);
    }
  }

  /** The lead names at most three areas, the most files first, under the directory they share. */
  @Test
  void theComputedLeadNamesTheMainAreasUnderTheSharedDirectory() {
    assertEquals(
        "This pull request changes files under src/main/ and src/test/.",
        PurposeLead.computed(files("src/main/A.java", "src/main/B.java", "src/test/AT.java")));
    assertEquals(
        "This pull request changes files under web/, api/, db/ and other places.",
        PurposeLead.computed(
            files("web/a.ts", "web/b.ts", "web/c.ts", "api/a.go", "api/b.go", "db/x.sql", "ci/y")));
    assertEquals(
        "This pull request changes files under docs/ and the repository root.",
        PurposeLead.computed(files("README.md", "docs/a.md", "docs/b.md")));
    assertEquals(
        "This pull request changes files under c/src/.", PurposeLead.computed(files("c/src/a.c")));
  }

  static Stream<String> hostileNames() {
    return PostedNames.HOSTILE.stream();
  }

  /**
   * A directory name is the pull request's own, so a computed lead names only one that reads as a
   * plain name: no link, address, reference, mention, commit id or markup is posted from it.
   */
  @ParameterizedTest
  @MethodSource("hostileNames")
  void aComputedLeadPostsNoMarkupFromADirectoryName(String name) {
    var answer = answer("It also adds a cache.");
    var opened = PurposeLead.opened(answer, true, null, files(name + "/a.c", name + "/b.c", "x/y"));

    var rendered = rendered(opened);
    PostedNames.assertInert(purposeParagraph(rendered));
    ribbonExcerpts(rendered).forEach(PostedNames::assertInert);
  }

  /** A lead with no plain area to name, or one its names would make state a count, is generic. */
  @Test
  void aComputedLeadThatWouldStateACountOrSplitIsTheGenericOne() {
    assertEquals(PurposeLead.GENERIC, PurposeLead.computed(List.of()));
    assertEquals(PurposeLead.GENERIC, PurposeLead.computed(files(" ")));
    assertNull(PurposeLead.opened(null, true, null, JAVA_293));
    assertEquals(PurposeLead.GENERIC, PurposeLead.computed(files("6-files/a.c")));
    assertEquals(PurposeLead.GENERIC, PurposeLead.computed(files("v1. Then/a.c")));
    assertEquals(
        "This pull request changes files under src/ and other places.",
        PurposeLead.computed(
            files("www.example.invalid/a", "gh-4/b", "deadbeef1/c", "src/d", "@x/e")));
  }

  /**
   * A round stored before #1626 kept a purpose whose lead a screen had cut, so it opens with the
   * sentence written to follow it (#293's round 20 paragraph). Such a sentence tells what the
   * change "also" does and leads nothing, so a computed lead is used.
   */
  @Test
  void anEarlierPurposeThatOpensWithAnAlsoSentenceGivesNoLead() {
    var posted = answer(REST_293);
    var reworded =
        answer(
            "Adds a blood bank tracker spanning ten source files. It also wires an HTTP entry"
                + " point.");

    var summary = summaryAfter(reworded, context(JAVA_293, List.of(round(posted)), true), false);

    assertEquals(
        "This pull request changes files under java/, docs/ and .github/. It also wires an HTTP"
            + " entry point.",
        summary.prPurpose());
  }

  /** An earlier lead this answer already holds would be posted twice, so it is not offered. */
  @Test
  void anEarlierLeadTheAnswerAlreadyHoldsIsNotOffered() {
    var ctx = context(JAVA_293, List.of(round(answer(PRIOR_LEAD_293))), true);
    PurposeLead.Screens none = (summary, cuts) -> summary;

    var rest = answer(REST_293);
    assertEquals(PRIOR_LEAD_293, PurposeLead.previous(ctx, none, rest));
    assertNull(PurposeLead.previous(ctx, none, answer(REST_293 + " " + PRIOR_LEAD_293)));
    assertNull(PurposeLead.previous(ctx, (summary, cuts) -> null, rest));
    // Nothing of the purpose is left to lead.
    assertNull(PurposeLead.previous(ctx, none, null));
    assertNull(PurposeLead.previous(ctx, none, answer(" ")));
    assertNull(
        PurposeLead.previous(context(JAVA_293, List.of(round(answer(" "))), true), none, rest));
    assertNull(PurposeLead.previous(context(JAVA_293, List.of(), true), none, rest));
  }

  private ReviewResponse.Summary summaryAfter(
      ReviewResponse.Summary answer, ReviewContextLoader.ReviewContext ctx, boolean checked) {
    when(aiReviewService.summarize(any(), any()))
        .thenReturn(new ReviewResponse(List.of(), List.of(), answer));
    var verification = checked ? checkOn() : SummaryVerificationService.disabled();
    return pipeline(verification)
        .run(session, inputs(), ctx, plan(), new DiffLineResolver(Map.of()), ReviewEvidence.NONE)
        .summary();
  }

  private SummaryVerificationService checkOn() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    when(config.review()).thenReturn(review);
    when(review.diagram()).thenReturn(diagram);
    when(review.summaryVerificationEnabled()).thenReturn(true);
    return new SummaryVerificationService(
        verifier,
        config,
        new ObjectMapper(),
        tokenLedger,
        TestResponseCaps.defaults(),
        new TokenCounter());
  }

  private FindingPipeline pipeline(SummaryVerificationService verification) {
    var quoteValidator = mock(FindingQuoteValidator.class);
    var frameworkFilter = mock(FrameworkFalsePositiveFilter.class);
    var deduplicator = mock(FindingDeduplicator.class);
    when(quoteValidator.validate(any(), any())).thenAnswer(inv -> inv.getArgument(0));
    when(frameworkFilter.filter(any(), any())).thenAnswer(inv -> inv.getArgument(0));
    when(deduplicator.dedupe(any())).thenAnswer(inv -> inv.getArgument(0));
    var followUp = mock(FollowUpAnalyzer.class);
    when(followUp.dropRepliedDuplicates(any(), any(), any(), any(), any(), any()))
        .thenAnswer(inv -> inv.getArgument(0));
    return new FindingPipeline(
        aiReviewService,
        FindingScreens.of(
            quoteValidator,
            frameworkFilter,
            deduplicator,
            findingVerification,
            new VerifierRejectionMemory(),
            budgetPlanner,
            new TokenCounter()),
        deduplicator,
        followUp,
        new ObjectMapper(),
        BotIdentity.from(List.of("thrillhousebot[bot]")),
        budgetPlanner,
        new TokenCounter(),
        tokenLedger,
        new TruncatedResponseSalvager(new ObjectMapper()),
        ReviewDimensionRouter.disabled(),
        SecurityScan.disabled(),
        verification,
        mock(ModelRouter.class));
  }

  private static AiReviewService.PromptInputs inputs() {
    return new AiReviewService.PromptInputs(
        "d", "Title: Round 20", "base", "stack", "tests", "", "");
  }

  private static DiffBudgetPlanner.BudgetPlan plan() {
    var file = new FileDiff("zig/src/main.zig", "modified", 3, 0, 3, "@@ -1 +1 @@\n+x\n");
    return new DiffBudgetPlanner.BudgetPlan(
        List.of(new DiffBudgetPlanner.DiffBatch("### zig/src/main.zig\n", List.of(file), 10)),
        List.of(),
        List.of(),
        true,
        null,
        null,
        null,
        null);
  }

  private static List<FileDiff> files(String... paths) {
    return Stream.of(paths)
        .map(path -> new FileDiff(path, "added", 5, 0, 5, "@@ -0,0 +1 @@\n+x\n"))
        .toList();
  }

  private static ReviewResponse.Summary answer(String purpose) {
    return new ReviewResponse.Summary(0, 0, 0, 0, 0, "Looks fine.", purpose, List.of());
  }

  private static ReviewResponse round(ReviewResponse.Summary summary) {
    return new ReviewResponse(List.of(), List.of(), summary);
  }

  /** A context over {@code files}; {@code sameHead} when the previous round reviewed this head. */
  private static ReviewContextLoader.ReviewContext context(
      List<FileDiff> files, List<ReviewResponse> priorRounds, boolean sameHead) {
    return new ReviewContextLoader.ReviewContext(
        files,
        "",
        "",
        0,
        List.of(),
        List.of(),
        priorRounds,
        priorRounds.isEmpty(),
        true,
        null,
        List.of(),
        "",
        new InstructionsResolver.ResolvedInstructions("", ""),
        PathScopedInstructions.NONE,
        List.of(),
        "",
        "",
        "",
        "",
        files,
        () -> new DiffLineResolver(Map.of()),
        null,
        List.of(),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE,
        "",
        sameHead,
        KnownWriters.ALL);
  }

  /** The summary comment a round with {@code summary} and no findings posts. */
  private static String rendered(ReviewResponse.Summary summary) {
    var builder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            new FollowUpAnalyzer(new ObjectMapper()),
            FollowUpRounds.BOT,
            BlockingStrictness.BALANCED);
    var ctx = new FollowUpRounds(BlockingStrictness.BALANCED).context(List.of());
    return builder
        .build(
            ctx,
            new ReviewResponse(List.of(), List.of(), summary),
            new CiStatusEvaluator.CiEvaluation(List.of(), false),
            plan(),
            "",
            CiFailureCitations.parse(""))
        .summaryMarkdown();
  }

  /** The one line under the purpose heading. */
  private static String purposeParagraph(String summary) {
    var start = summary.indexOf(PURPOSE_HEADING);
    assertTrue(start >= 0, summary);
    var from = start + PURPOSE_HEADING.length();
    return summary.substring(from, summary.indexOf('\n', from));
  }

  /** The quoted lines of the ribbon after its verdict card: its excerpt, when it has one. */
  private static List<String> ribbonExcerpts(String summary) {
    var end = summary.indexOf(SummaryRibbon.END);
    assertFalse(end < 0, summary);
    var ribbon = summary.substring(0, end);
    var card = ribbon.indexOf("> [!");
    var afterCard = card < 0 ? ribbon : ribbon.substring(ribbon.indexOf("\n\n", card));
    return afterCard.lines().filter(line -> line.startsWith("> ")).toList();
  }
}
