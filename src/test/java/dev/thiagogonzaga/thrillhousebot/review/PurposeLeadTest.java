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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponseTruncatedException;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewService;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryVerifier;
import dev.thiagogonzaga.thrillhousebot.review.ai.TestResponseCaps;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncatedResponseSalvager;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The first sentence of "What this PR does" after a screen or the summary check cut the one the
 * summary call wrote (#1626): the paragraph and the ribbon's excerpt open with a lead computed from
 * the changed files, on the same head as on a new one. The previous round's lead is never reused.
 * The answers are the round 20 corpus's (ThrillhouseBot-test#293 and #303).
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

  private static final String CUT_S1 =
      "{\"contradicted\": [{\"id\": \"S1\", \"source\": \"diff\", \"evidence\": \"main.zig only"
          + " calls c.compact() and store.saveBucket(…); it never calls archive.put\"}]}";

  /** #303 in round 21: the one sentence the summary call wrote. */
  private static final String ONLY_303 =
      "Implements the beehive weight reading compactor: reads 'hive_id,unix_ts,grams' samples from"
          + " stdin, folds them into hourly per-hive buckets with min, max, mean and count,"
          + " archives each bucket, and saves them to SQLite.";

  private static final String DIAGRAM_303 =
      """
      flowchart TD
          F[Read samples] --> G[Fold into buckets]
          G --> H["archiveBuckets (archive.zig)"]
      """;

  private static final String LEAD_303 =
      "This pull request changes files under zig/, docs/ and .github/.";

  /** The sentence #293 posted in round 21 (#1703). */
  private static final String UNSHOWN_293 =
      "The description's claim that the fridge monitor retries a failed probe read three times is"
          + " not shown by the changed files' declared names; treat it as the author's stated"
          + " intent only.";

  /** The first sentence of ThrillhouseBot-test#302's purpose in round 21. */
  private static final String FIRST_302 =
      "The description says the change adds a small C service that issues one-time numeric unlock"
          + " codes for occupied, unreserved docks at configured stations, limits the codes a rider"
          + " can hold, sweeps expired codes, loads dock inventory from the fleet API, and provides"
          + " audit lookups, plus a Dockerfile, config docs, unit tests and a CI workflow.";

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
        .thenReturn(ReviewResponse.builder().build());
    when(aiReviewService.review(any(), any())).thenReturn(ReviewResponse.builder().build());
    when(findingVerification.verify(anyLong(), any(), any(), any()))
        .thenAnswer(inv -> inv.getArgument(1));
    when(budgetPlanner.perCallInputBudget()).thenReturn(Integer.MAX_VALUE);
    pipelineLog = CapturedLog.of(PurposeLead.class);
  }

  /**
   * #293: CountStatements cut the lead ("spanning ten source files"). With no earlier round, the
   * paragraph and the ribbon open with a lead naming the main areas the change touches.
   */
  @Test
  void aCutLeadIsReplacedByOneNamingTheChangedAreas() {
    var summary = summaryAfter(answer(PURPOSE_293), context(JAVA_293, List.of(), false), false);

    assertTrue(
        pipelineLog.at(Level.INFO).stream()
            .anyMatch(l -> l.contains("first sentence to a screen;")),
        () -> pipelineLog.at(Level.INFO).toString());
    var lead = "This pull request changes files under java/, docs/ and .github/.";
    assertEquals(lead + " " + REST_293, summary.prPurpose());
    var rendered = rendered(summary);
    assertEquals(lead + " " + REST_293, purposeParagraph(rendered));
    assertEquals(List.of("> " + lead), ribbonExcerpts(rendered));
  }

  /**
   * #293 on the head the previous round reviewed: the lead is still computed from the changed
   * files. A sentence an earlier round wrote is never reused, so nothing this round's screens and
   * check did not see reaches the paragraph.
   */
  @Test
  void aCutLeadIsComputedEvenOnTheSameHead() {
    var prior = answer(PRIOR_LEAD_293 + " Reviewers should note the open findings.");

    var same =
        summaryAfter(answer(PURPOSE_293), context(JAVA_293, List.of(round(prior)), true), false);
    var moved =
        summaryAfter(answer(PURPOSE_293), context(JAVA_293, List.of(round(prior)), false), false);

    var computed = "This pull request changes files under java/, docs/ and .github/. " + REST_293;
    assertEquals(computed, same.prPurpose());
    assertEquals(computed, moved.prPurpose());
    var rendered = rendered(same);
    assertEquals(computed, purposeParagraph(rendered));
    assertEquals(
        List.of("> This pull request changes files under java/, docs/ and .github/."),
        ribbonExcerpts(rendered));
  }

  /**
   * #303: the check cut the lead on diff evidence. Even with an earlier round's lead on the same
   * head, a lead computed from the changed files opens the paragraph and the ribbon.
   */
  @Test
  void aLeadTheCheckCutIsReplacedByAComputedOne() {
    when(verifier.verify(anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk(CUT_S1));
    var earlier = "Implements issue #286: a Zig service that folds hive samples into buckets.";

    var summary =
        summaryAfter(
            answer(PURPOSE_303), context(ZIG_303, List.of(round(answer(earlier))), true), true);

    var lead = "This pull request changes files under zig/, docs/ and .github/.";
    assertEquals(lead + " " + REST_303, summary.prPurpose());
    assertTrue(
        pipelineLog.at(Level.INFO).stream()
            .anyMatch(l -> l.contains("first sentence to the summary check;")),
        () -> pipelineLog.at(Level.INFO).toString());
    var rendered = rendered(summary);
    assertEquals(lead + " " + REST_303, purposeParagraph(rendered));
    assertEquals(List.of("> " + lead), ribbonExcerpts(rendered));
  }

  /**
   * The check takes whole sentences out and keeps the rest as written, so its lead is cut exactly
   * when the purpose no longer opens with its first sentence, however a line or a sentence ends.
   */
  @Test
  void theCheckCutTheLeadOnlyWhenThePurposeNoLongerOpensWithIt() {
    var before = answer("Adds a job. It writes rows.\nIt retries.");

    assertFalse(PurposeLead.cutLead(before, before));
    assertFalse(PurposeLead.cutLead(null, before));
    assertFalse(PurposeLead.cutLead(before, null));
    assertFalse(PurposeLead.cutLead(before, answer("Adds a job.\nIt retries.")));
    assertTrue(PurposeLead.cutLead(before, answer("It writes rows.\nIt retries.")));
    // #1704: a purpose the check emptied lost its first sentence too.
    assertTrue(PurposeLead.cutLead(before, answer(" ")));
    assertTrue(PurposeLead.cutLead(before, answer(null)));
    assertFalse(PurposeLead.cutLead(answer(" "), before));
    assertFalse(PurposeLead.cutLead(answer(" "), answer(null)));
    assertTrue(PurposeLead.cutLead(answer("Line one\nLine two."), answer("Line two.")));
    assertTrue(PurposeLead.cutLead(answer("No end"), answer("Another")));
    assertFalse(PurposeLead.cutLead(answer(null), before));
    // A first sentence the check reads past an abbreviation: "v. 2" and "e.g. caching" end none.
    var versioned = answer("Adds v. 2 caching for tokens. Adds validation for keys.");
    assertTrue(PurposeLead.cutLead(versioned, answer("Adds validation for keys.")));
    assertFalse(PurposeLead.cutLead(versioned, answer("Adds v. 2 caching for tokens.")));
    // The check's own cut of the first sentence, whatever the rest opens with.
    var bullets = answer("- Fixes the cache eviction\n- Fixes the cache");
    assertTrue(PurposeLead.cutLead(bullets, answer("- Fixes the cache")));
    assertTrue(PurposeLead.cutLead(answer("Fix it. Fix"), answer("Fix")));
    assertFalse(
        PurposeLead.cutLead(answer("Line one\rLine two. Three."), answer("Line one\rThree.")));
    var example = answer("Uses e.g. caching for tokens. Adds validation for keys.");
    assertTrue(PurposeLead.cutLead(example, answer("Adds validation for keys.")));
    assertFalse(PurposeLead.cutLead(example, answer("Uses e.g. caching for tokens.")));
  }

  /**
   * #1704, #303 in round 21: the check refutes the only sentence, and the diagram line that draws
   * the same claim, on diff evidence. The computed lead is the whole paragraph, stored as posted,
   * and an earlier round's purpose on the same head does not come back.
   */
  @Test
  void anOnlySentenceTheCheckRefutesIsReplacedByTheComputedLead() {
    checkAnswers(contradicted("diff", "S1", "D2"));
    var answer = answer(ONLY_303).toBuilder().walkthroughDiagram(DIAGRAM_303).build();
    var earlier =
        answer("Implements issue #286: a Zig service that folds hive samples into buckets.");

    for (var ctx :
        List.of(
            context(ZIG_303, List.of(), false), context(ZIG_303, List.of(round(earlier)), true))) {
      var summary = summaryAfter(answer, ctx, true);

      assertEquals(LEAD_303, summary.prPurpose());
      assertNull(summary.walkthroughDiagram());
      assertEquals(LEAD_303, storedPurpose());
      var rendered = rendered(summary);
      assertEquals(LEAD_303, purposeParagraph(rendered));
      // The ribbon does not repeat a paragraph of one sentence.
      assertEquals(List.of(), ribbonExcerpts(rendered));
      assertFalse(rendered.contains("archives each bucket"), rendered);
    }
    assertEquals(
        2,
        pipelineLog.at(Level.INFO).stream()
            .filter(l -> l.contains("lost its whole purpose to the summary check;"))
            .count(),
        () -> pipelineLog.at(Level.INFO).toString());
  }

  /** The lead is the bot's own text, so it is English in a pt-BR review as in any other. */
  @Test
  void theLeadThatStandsAloneIsEnglishInAPortugueseReview() {
    checkAnswers(contradicted("diff", "S1"));

    var summary =
        summaryAfter(
            answer("Agrupa as leituras por hora, arquiva cada grupo e grava tudo no SQLite."),
            context(ZIG_303, "pt-BR"),
            true);

    assertEquals(LEAD_303, summary.prPurpose());
  }

  /** A later round on the same head with no summary of its own carries the lead, not the claim. */
  @Test
  void aLaterRoundOnTheSameHeadCarriesTheComputedLead() {
    checkAnswers(contradicted("diff", "S1"));
    var posted = summaryAfter(answer(ONLY_303), context(ZIG_303, List.of(), false), true);
    checkAnswers("{\"contradicted\": []}");

    var later = summaryAfter(answer(" "), context(ZIG_303, List.of(round(posted)), true), true);

    assertEquals(LEAD_303, later.prPurpose());
  }

  /** Every sentence refuted on the diff goes; one named only by a finding stays (rc8). */
  @Test
  void onlyTheSentencesTheDiffRefutesGo() {
    var ctx = context(ZIG_303, List.of(), false);

    checkAnswers(contradicted("diff", "S1", "S2"));
    assertEquals(LEAD_303, summaryAfter(answer(PURPOSE_303), ctx, true).prPurpose());

    checkAnswers(
        """
        {"contradicted": [{"id": "S1", "source": "diff", "evidence": "never archived"},
          {"id": "S2", "source": "finding", "evidence": "the CI workflow is broken"}]}
        """);
    assertEquals(
        LEAD_303 + " " + REST_303, summaryAfter(answer(PURPOSE_303), ctx, true).prPurpose());

    checkAnswers(contradicted("finding", "S1"));
    assertEquals(ONLY_303, summaryAfter(answer(ONLY_303), ctx, true).prPurpose());
  }

  /** A screen cut the first sentence and the check the rest: the lead still stands alone. */
  @Test
  void aPurposeAScreenAndTheCheckEmptyTogetherIsTheComputedLead() {
    checkAnswers(contradicted("diff", "S1"));

    var summary = summaryAfter(answer(PURPOSE_293), context(JAVA_293, List.of(), false), true);

    assertEquals(
        "This pull request changes files under java/, docs/ and .github/.", summary.prPurpose());
    assertEquals(
        1,
        pipelineLog.at(Level.INFO).stream()
            .filter(l -> l.contains("lost its whole purpose to a screen and the summary check;"))
            .count(),
        pipelineLog.at(Level.INFO).toString());
  }

  /** A purpose a screen empties gets no lead: only one the check emptied does. */
  @Test
  void aPurposeAScreenEmptiesGetsNoLead() {
    var summary =
        summaryAfter(
            answer("Adds an expiry tracker spanning ten source files."),
            context(JAVA_293, List.of(), false),
            true);

    assertEquals("", summary.prPurpose());
    assertEquals(List.of(), pipelineLog.at(Level.INFO));
  }

  /**
   * With no area to name the lead is the generic one. With no changed file there is no change to
   * describe: no paragraph is posted, neither the refuted sentence nor an earlier round's.
   */
  @Test
  void aRefutedPurposeWithNoAreaToNameIsNeverPosted() {
    checkAnswers(contradicted("diff", "S1"));
    var earlier = List.of(round(answer("Folds hive samples into buckets.")));

    assertEquals(
        PurposeLead.GENERIC,
        summaryAfter(answer(ONLY_303), context(files("6-files/a.c"), earlier, true), true)
            .prPurpose());

    var none = summaryAfter(answer(ONLY_303), context(List.of(), earlier, true), true);
    assertNull(none.prPurpose());
    assertFalse(rendered(none).contains(PURPOSE_HEADING), rendered(none));
  }

  /** The computed sentence on a failing CI check follows a lead that stands alone. */
  @Test
  void theCiSentenceFollowsALeadThatStandsAlone() {
    checkAnswers(contradicted("diff", "S1"));

    var summary = summaryAfter(answer(ONLY_303), context(ZIG_303, List.of(), false), true);

    var paragraph =
        purposeParagraph(
            rendered(summary, CiFailureCitations.parse("### zig-ci (conclusion: failure)\n")));
    assertTrue(
        paragraph.startsWith(LEAD_303 + " " + CiFailureCitations.SENTENCE_OPENING), paragraph);
    assertTrue(paragraph.contains("`zig-ci`"), paragraph);
  }

  /** With the check on and nothing contradicted, a lead a screen cut is still replaced. */
  @Test
  void aLeadAScreenCutIsReplacedWhenTheCheckCutsNothing() {
    when(verifier.verify(anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk("{\"contradicted\": []}"));

    var summary = summaryAfter(answer(PURPOSE_293), context(JAVA_293, List.of(), false), true);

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
            + TestMappers.strict().writeValueAsString(PURPOSE_293)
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
    return Stream.concat(
        PostedNames.HOSTILE.stream(),
        Stream.of("__tests__", "_build", "dist_", "x-_a", "b_-c", "x._a", "b_.c", "a-_b_-c"));
  }

  /** An underscore GitHub could read as emphasis: one not inside a word. */
  private static final java.util.regex.Pattern EMPHASIS =
      java.util.regex.Pattern.compile("(?<![A-Za-z0-9])_|_(?![A-Za-z0-9])");

  /**
   * A directory name is the pull request's own, so a computed lead names only one that reads as a
   * plain name: no link, address, reference, mention, commit id or markup is posted from it.
   */
  @ParameterizedTest
  @MethodSource("hostileNames")
  void aComputedLeadPostsNoMarkupFromADirectoryName(String name) {
    var answer = answer("It also adds a cache.");
    var opened = PurposeLead.opened(answer, true, files(name + "/a.c", name + "/b.c", "x/y"));

    var rendered = rendered(opened);
    PostedNames.assertInert(purposeParagraph(rendered));
    ribbonExcerpts(rendered).forEach(PostedNames::assertInert);
    assertFalse(EMPHASIS.matcher(purposeParagraph(rendered)).find(), rendered);
    ribbonExcerpts(rendered).forEach(line -> assertFalse(EMPHASIS.matcher(line).find(), rendered));
  }

  /**
   * What is left of the purpose may open with a block: a fence, a list, a heading, a quote or a
   * table. The lead is its own paragraph then, so the block still opens a line.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "```java\nint a;\n```\nIt also adds a cache.",
        "~~~\nint a;\n~~~",
        "- It adds a cache.\n- It drops a flag.",
        "1. It adds a cache.",
        "## Cache\nIt adds a cache.",
        "> It adds a cache.",
        "| a | b |\n| - | - |"
      })
  void aLeadBeforeABlockIsItsOwnParagraph(String rest) {
    var opened = PurposeLead.opened(answer(rest), true, files("src/a.c"));

    assertEquals("This pull request changes files under src/.\n\n" + rest, opened.prPurpose());
  }

  /** A purpose left opening with a sentence takes the lead on the same line. */
  @Test
  void aLeadBeforeASentenceSharesItsLine() {
    var opened =
        PurposeLead.opened(answer("It adds a cache. #1 is fixed."), true, files("src/a.c"));

    assertEquals(
        "This pull request changes files under src/. It adds a cache. #1 is fixed.",
        opened.prPurpose());
  }

  /** A lead with no plain area to name, or one its names would make state a count, is generic. */
  @Test
  void aComputedLeadThatWouldStateACountOrSplitIsTheGenericOne() {
    assertEquals(PurposeLead.GENERIC, PurposeLead.computed(List.of()));
    assertEquals(PurposeLead.GENERIC, PurposeLead.computed(files(" ")));
    assertNull(PurposeLead.opened(null, true, JAVA_293));
    assertEquals(PurposeLead.GENERIC, PurposeLead.computed(files("6-files/a.c")));
    assertEquals(PurposeLead.GENERIC, PurposeLead.computed(files("v1. Then/a.c")));
    assertEquals(
        "This pull request changes files under src/ and other places.",
        PurposeLead.computed(
            files("www.example.invalid/a", "gh-4/b", "deadbeef1/c", "src/d", "@x/e")));
    // A commit-like run is skipped in either case.
    assertEquals(
        "This pull request changes files under src/ and other places.",
        PurposeLead.computed(files("DEADBEEF1/c", "src/d")));
    // A name GitHub would set in emphasis, or one too long to read, is no plain name either.
    assertEquals(
        "This pull request changes files under lib/ and other places.",
        PurposeLead.computed(files("__tests__/a.js", "__tests__/b.js", "lib/c.js")));
    var longName = "a".repeat(4000);
    var lead =
        PurposeLead.computed(files(longName + "1/a", longName + "2/a", longName + "3/a", "src/b"));
    assertEquals("This pull request changes files under src/ and other places.", lead);
  }

  /**
   * #1653: the review's language reaches the count screen through the context. A pt-BR review cuts
   * a Portuguese count; an English review leaves the same sentence, as before #1653.
   */
  @Test
  void thePortugueseCountIsCutOnlyInAPortugueseReview() {
    var purpose = "Adiciona um rastreador de validade. Um achado médio permanece.";

    var portuguese = summaryAfter(answer(purpose), context(JAVA_293, "pt-BR"), false);
    var english = summaryAfter(answer(purpose), context(JAVA_293, ""), false);

    assertEquals("Adiciona um rastreador de validade.", portuguese.prPurpose());
    assertEquals(purpose, english.prPurpose());
  }

  /**
   * The renderer screens the purpose it renders and holds the changed files as paths, so the lead
   * is computed from those (#1629).
   */
  @Test
  void aLeadCanBeComputedFromTheChangedFilesPaths() {
    var answer = answer("It adds a cache.");

    assertEquals(
        "This pull request changes files under src/. It adds a cache.",
        PurposeLead.openedFromPaths(answer, true, List.of("src/a.c")).prPurpose());
    assertEquals(
        "This pull request changes files under src/.\n\n- It drops a flag.",
        PurposeLead.openedFromPaths(answer("- It drops a flag."), true, List.of("src/a.c"))
            .prPurpose());
    assertEquals(
        PurposeLead.GENERIC + " It adds a cache.",
        PurposeLead.openedFromPaths(answer, true, List.of()).prPurpose());
    assertSame(answer, PurposeLead.openedFromPaths(answer, false, List.of("src/a.c")));
    assertNull(PurposeLead.openedFromPaths(null, true, List.of("src/a.c")));
    var blank = answer(" ");
    assertSame(blank, PurposeLead.openedFromPaths(blank, true, List.of("src/a.c")));
  }

  /**
   * #1703, ThrillhouseBot-test#293 in round 21: the sentence saying a described behaviour is not
   * shown goes, and the one that says what the change does stays.
   */
  @Test
  void aSentenceCallingADescribedBehaviourUnshownIsCut() {
    var purpose = "Adds a fridge monitor that reports the temperature status. " + UNSHOWN_293;

    var summary = summaryAfter(answer(purpose), context(JAVA_293, List.of(), false), false);

    assertEquals("Adds a fridge monitor that reports the temperature status.", summary.prPurpose());
  }

  /** #1703: when that sentence opened the paragraph, a computed lead takes its place (#1626). */
  @Test
  void aLeadCallingADescribedBehaviourUnshownGivesWayToTheComputedLead() {
    var summary =
        summaryAfter(
            answer(UNSHOWN_293 + " It also adds a Dockerfile."),
            context(JAVA_293, List.of(), false),
            false);

    assertEquals(
        "This pull request changes files under java/, docs/ and .github/. It also adds a"
            + " Dockerfile.",
        summary.prPurpose());
    assertTrue(
        pipelineLog.at(Level.INFO).stream()
            .anyMatch(l -> l.contains("first sentence to a screen;")),
        () -> pipelineLog.at(Level.INFO).toString());
  }

  /** #1703, ThrillhouseBot-test#302: the closing clause goes, the clause with the facts stays. */
  @Test
  void aClosingClauseCallingAFlagUnconfirmedIsCut() {
    var facts =
        FIRST_302
            + " The description says the service sends codes to riders by SMS and supports a"
            + " --dry-run flag; the changed code shows a notification module and a command-line"
            + " entry point";

    var summary =
        summaryAfter(
            answer(facts + ", but the flag itself is unconfirmed by the files listed."),
            context(JAVA_293, List.of(), false),
            false);

    assertEquals(facts + ".", summary.prPurpose());
  }

  /** #1703, ThrillhouseBot-test#296 in round 20. */
  @Test
  void aNoteThatAClaimIsUnconfirmedIsCut() {
    var facts = "The pull request introduces a small Rust service that sends alerts to a webhook.";

    var summary =
        summaryAfter(
            answer(
                facts
                    + " Note that the description's claimed retry with exponential backoff is"
                    + " unconfirmed by the declared code, which only declares a send path on the"
                    + " sink."),
            context(JAVA_293, List.of(), false),
            false);

    assertEquals(facts, summary.prPurpose());
  }

  /** #1703: a salvaged summary skips the other screens, and is read for hedges too. */
  @Test
  void aSalvagedPurposeLosesWhatItSaysOfUnconfirmedClaims() {
    var opened =
        PurposeLead.salvagedAndOpened(
            1L,
            answer(UNSHOWN_293 + " It also adds a Dockerfile."),
            JAVA_293,
            ReviewLanguage.ENGLISH);

    assertEquals(
        "This pull request changes files under java/, docs/ and .github/. It also adds a"
            + " Dockerfile.",
        opened.prPurpose());
  }

  /** #1703: a purpose of hedges alone is the computed lead, posted, salvaged or checked alike. */
  @Test
  void aPurposeOfUnconfirmedClaimsAloneIsTheComputedLead() {
    var lead = "This pull request changes files under java/, docs/ and .github/.";

    for (var checked : List.of(false, true)) {
      checkAnswers("{\"contradicted\": []}");
      var ctx = context(JAVA_293, List.of(round(answer("Adds an earlier queue."))), true);
      assertEquals(lead, summaryAfter(answer(UNSHOWN_293), ctx, checked).prPurpose());
      assertEquals(lead, storedPurpose());
    }
    assertEquals(
        lead,
        PurposeLead.salvagedAndOpened(1L, answer(UNSHOWN_293), JAVA_293, ReviewLanguage.ENGLISH)
            .prPurpose());
    assertEquals(
        3,
        pipelineLog.at(Level.INFO).stream()
            .filter(l -> l.contains("lost its whole purpose to a screen;"))
            .count(),
        () -> pipelineLog.at(Level.INFO).toString());
    assertEquals(
        "",
        PurposeLead.salvagedAndOpened(1L, answer(UNSHOWN_293), List.of(), ReviewLanguage.ENGLISH)
            .prPurpose());
  }

  /** #1703: the Portuguese sentences are cut in a pt-BR review only, as #1653 sets out. */
  @Test
  void aPortugueseHedgeIsCutOnlyInAPortugueseReview() {
    var purpose =
        "Adiciona um notificador por SMS, mas a flag em si não é confirmada pelos arquivos"
            + " listados.";

    var portuguese = summaryAfter(answer(purpose), context(JAVA_293, "pt-BR"), false);
    var english = summaryAfter(answer(purpose), context(JAVA_293, ""), false);

    assertEquals("Adiciona um notificador por SMS.", portuguese.prPurpose());
    assertEquals(purpose, english.prPurpose());
  }

  /** #1703: what the change does, a claim reported without a hedge, and every gap stay. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Adds an SMS notifier and a command-line entry point.",
        "Marks unconfirmed bookings as expired after 15 minutes.",
        "The description says send now retries."
      })
  void aPurposeThatHedgesNoClaimAndItsGapsAreKept(String purpose) {
    var gap =
        "The description says reminder e-mails are sent 15 minutes before a booking; no changed"
            + " file declares anything that sends them";
    var answer = answer(purpose).toBuilder().descriptionGaps(List.of(gap)).build();
    var ctx =
        ReviewContextLoader.ReviewContext.builder(JAVA_293, () -> new DiffLineResolver(Map.of()))
            .hasContext(true)
            .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
            .verifiedWriters(KnownWriters.ALL)
            .build();

    var opened =
        PurposeLead.screenedAndOpened(
            1L,
            answer,
            ctx,
            "",
            PathMentions.NONE,
            UnaryOperator.identity(),
            (screened, checked) -> checked);

    assertEquals(purpose, opened.prPurpose());
    assertEquals(List.of(gap), opened.descriptionGaps());
  }

  /** The lines {@link PurposeLead} logs during a test. */
  private CapturedLog pipelineLog;

  @org.junit.jupiter.api.AfterEach
  void closeLog() {
    pipelineLog.close();
  }

  private ReviewResponse.Summary summaryAfter(
      ReviewResponse.Summary answer, ReviewContextLoader.ReviewContext ctx, boolean checked) {
    when(aiReviewService.summarize(any(), any()))
        .thenReturn(ReviewResponse.builder().summary(answer).build());
    var verification = checked ? checkOn() : SummaryVerificationService.disabled();
    return pipeline(verification)
        .run(session, inputs(), ctx, plan(), new DiffLineResolver(Map.of()), ReviewEvidence.NONE)
        .summary();
  }

  /** Has the summary check answer {@code json} from here on. */
  private void checkAnswers(String json) {
    when(verifier.verify(anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(aiOk(json));
  }

  /** A check answer naming {@code ids}, each with evidence from {@code source}. */
  private static String contradicted(String source, String... ids) {
    return Stream.of(ids)
        .map(
            id ->
                "{\"id\": \"%s\", \"source\": \"%s\", \"evidence\": \"main.zig never archives\"}"
                    .formatted(id, source))
        .collect(Collectors.joining(", ", "{\"contradicted\": [", "]}"));
  }

  /** The purpose of the round as the session stores it. */
  private String storedPurpose() {
    return TestMappers.strict()
        .readTree(session.getAiResponseJson())
        .at("/summary/pr_purpose")
        .asString();
  }

  private SummaryVerificationService checkOn() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    when(config.review()).thenReturn(review);
    when(review.diagram()).thenReturn(diagram);
    when(diagram.enabled()).thenReturn(true);
    when(review.summaryVerificationEnabled()).thenReturn(true);
    return new SummaryVerificationService(
        verifier,
        config,
        TestMappers.strict(),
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
    return FindingPipelines.of(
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
        TestMappers.strict(),
        BotIdentity.from(List.of("thrillhousebot[bot]")),
        budgetPlanner,
        new TokenCounter(),
        tokenLedger,
        new TruncatedResponseSalvager(TestMappers.strict()),
        ReviewDimensionRouter.disabled(),
        SecurityScan.disabled(),
        verification,
        mock(ModelRouter.class));
  }

  private static PromptInputs inputs() {
    return PromptInputs.builder()
        .diff("d")
        .prContext("Title: Round 20")
        .baseComparison("base")
        .projectStack("stack")
        .relatedTests("tests")
        .build();
  }

  private static DiffBudgetPlanner.BudgetPlan plan() {
    var file =
        FileDiff.builder("zig/src/main.zig")
            .status("modified")
            .additions(3)
            .changes(3)
            .patch("@@ -1 +1 @@\n+x\n")
            .build();
    return DiffBudgetPlanner.BudgetPlan.builder(
            List.of(new DiffBudgetPlanner.DiffBatch("### zig/src/main.zig\n", List.of(file), 10)),
            true)
        .build();
  }

  private static List<FileDiff> files(String... paths) {
    return Stream.of(paths)
        .map(
            path ->
                FileDiff.builder(path)
                    .status("added")
                    .additions(5)
                    .changes(5)
                    .patch("@@ -0,0 +1 @@\n+x\n")
                    .build())
        .toList();
  }

  private static ReviewResponse.Summary answer(String purpose) {
    return ReviewResponse.Summary.builder()
        .overallAssessment("Looks fine.")
        .prPurpose(purpose)
        .build();
  }

  private static ReviewResponse round(ReviewResponse.Summary summary) {
    return ReviewResponse.builder().summary(summary).build();
  }

  /** A context over {@code files}; {@code sameHead} when the previous round reviewed this head. */
  private static ReviewContextLoader.ReviewContext context(
      List<FileDiff> files, List<ReviewResponse> priorRounds, boolean sameHead) {
    return ReviewContextLoader.ReviewContext.builder(files, () -> new DiffLineResolver(Map.of()))
        .priorAiResponses(priorRounds)
        .firstVisibleReview(priorRounds.isEmpty())
        .hasContext(true)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .previousRoundHeadUnchanged(sameHead)
        .verifiedWriters(KnownWriters.ALL)
        .build();
  }

  /** A first-round context over {@code files} for a review in {@code language}. */
  private static ReviewContextLoader.ReviewContext context(List<FileDiff> files, String language) {
    return ReviewContextLoader.ReviewContext.builder(files, () -> new DiffLineResolver(Map.of()))
        .hasContext(true)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .verifiedWriters(KnownWriters.ALL)
        .repoSettings(new RepoSettings(List.of(), List.of(), "", null, "none", language))
        .build();
  }

  /** The summary comment a round with {@code summary} and no findings posts. */
  private static String rendered(ReviewResponse.Summary summary) {
    return rendered(summary, CiFailureCitations.NONE);
  }

  /** As {@link #rendered(ReviewResponse.Summary)}, for a round that read {@code ci}. */
  private static String rendered(ReviewResponse.Summary summary, CiFailureCitations ci) {
    var builder =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            new FollowUpAnalyzer(TestMappers.strict()),
            FollowUpRounds.BOT,
            BlockingStrictness.BALANCED);
    var ctx = new FollowUpRounds(BlockingStrictness.BALANCED).context(List.of());
    return builder
        .build(
            ctx,
            ReviewResponse.builder().summary(summary).build(),
            new CiStatusEvaluator.CiEvaluation(List.of(), false),
            plan(),
            "",
            ci)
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

  /**
   * #1667: the count screen reads a period inside a code span as no sentence end, so it cuts the
   * lead with its span whole, and the computed lead opens what is left.
   */
  @Test
  void aLeadCutAtAPeriodInsideACodeSpanGoesWithTheWholeSpan() {
    var files = files("src/main/A.java");
    var salvaged =
        answer("Adds `retry(3 files changed. Then` backoff to `Client`. It retries reads.");

    var opened = PurposeLead.salvagedAndOpened(1L, salvaged, files, ReviewLanguage.ENGLISH);

    assertEquals(PurposeLead.computed(files) + " It retries reads.", opened.prPurpose());
    assertFalse(MarkdownSafe.proseLine(opened.prPurpose()).contains("`"), opened.prPurpose());
  }
}
