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

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;

/** #944: a follow-up round on an unchanged head keeps the previous round's overview. */
class PriorOverviewCarryoverTest {

  private static final List<ReviewResponse.FileSummary> FILES =
      List.of(new ReviewResponse.FileSummary("src/lib.rs", "adds the cache layer"));

  private static final ReviewResponse.Summary PRIOR =
      ReviewResponse.Summary.builder()
          .totalFindings(1)
          .high(1)
          .overallAssessment("ok")
          .prPurpose("Adds a cache layer in front of the store.")
          .descriptionGaps(List.of("an old gap"))
          .suggestedLabels(List.of("enhancement"))
          .fileSummaries(FILES)
          .walkthroughDiagram("flowchart TD\n  A --> B")
          .build();

  private static ReviewResponse.Finding finding() {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file("src/lib.rs")
        .line(3)
        .title("Unbounded cache")
        .description("d")
        .suggestionOld("old")
        .suggestionNew("new")
        .build();
  }

  private static ReviewContextLoader.ReviewContext context(
      List<ReviewResponse> priorRounds, boolean headUnchanged) {
    var file =
        FileDiff.builder("src/lib.rs").status("modified").additions(1).changes(1).patch("").build();
    return ReviewContextLoader.ReviewContext.builder(
            List.of(file), () -> new DiffLineResolver(Map.of()))
        .priorAiResponses(priorRounds)
        .firstVisibleReview(false)
        .hasContext(!priorRounds.isEmpty())
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .previousRoundHeadUnchanged(headUnchanged)
        .verifiedWriters(KnownWriters.ALL)
        .build();
  }

  private static ReviewResponse round(ReviewResponse.Summary summary) {
    return ReviewResponse.builder().findings(List.of(finding())).summary(summary).build();
  }

  /**
   * #1626: a carried purpose whose lead the count screen cuts opens with a lead computed from the
   * changed files, and the banner still reads it as carried.
   */
  @Test
  void aCarriedPurposeWhoseLeadIsCutOpensWithAComputedLead() {
    var sized =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .high(1)
            .overallAssessment("ok")
            .prPurpose("It touches 6 files across the tree. It also adds a cache layer.")
            .fileSummaries(FILES)
            .build();
    var ctx = context(List.of(round(sized)), true);

    try (var log = CapturedLog.of(PriorOverviewCarryover.class)) {
      var kept = PriorOverviewCarryover.fill(null, ctx);

      assertEquals(
          "This pull request changes files under src/. It also adds a cache layer.",
          kept.prPurpose());
      assertTrue(PriorOverviewCarryover.carried(kept, ctx));
      // The replaced lead is logged once, by where it happened and never by its text; judging
      // whether the overview is carried logs nothing.
      var lines = log.at(Level.INFO);
      assertEquals(
          1,
          lines.stream().filter(line -> line.contains("lost its first sentence")).count(),
          lines::toString);
      assertTrue(lines.stream().noneMatch(line -> line.contains("6 files")), lines::toString);
    }
  }

  /** A carried purpose whose lead stands logs no replaced lead. */
  @Test
  void aCarriedPurposeWhoseLeadStandsLogsNoReplacedLead() {
    try (var log = CapturedLog.of(PriorOverviewCarryover.class)) {
      PriorOverviewCarryover.fill(null, context(List.of(round(PRIOR)), true));

      assertTrue(
          log.at(Level.INFO).stream().noneMatch(line -> line.contains("lost its first sentence")));
    }
  }

  /** #1653: the carried purpose is screened in the review's language, read from the context. */
  @Test
  void aCarriedPortugueseCountIsCutOnlyInAPortugueseReview() {
    var portuguese =
        ReviewResponse.Summary.builder()
            .prPurpose("Adiciona um cache. Um achado médio permanece.")
            .fileSummaries(FILES)
            .build();
    var ctx = context(List.of(round(portuguese)), true);

    assertEquals(
        "Adiciona um cache.",
        PriorOverviewCarryover.fill(null, ReviewContexts.inLanguage(ctx, "pt-BR")).prPurpose());
    assertEquals(portuguese.prPurpose(), PriorOverviewCarryover.fill(null, ctx).prPurpose());
  }

  @Test
  void aRoundWithNoSummaryOnAnUnchangedHeadKeepsThePreviousOverview() {
    var kept = PriorOverviewCarryover.fill(null, context(List.of(round(PRIOR)), true));

    assertEquals(PRIOR.prPurpose(), kept.prPurpose());
    assertEquals(FILES, kept.fileSummaries());
    assertEquals(PRIOR.walkthroughDiagram(), kept.walkthroughDiagram());
    // Only the overview is taken: the gaps ride their own carry-over, and labels are not
    // re-applied.
    assertTrue(kept.descriptionGaps().isEmpty());
    assertTrue(kept.suggestedLabels().isEmpty());
    assertNull(kept.overallAssessment());
  }

  @Test
  void aSummaryWithoutOverviewKeepsItsOwnGapsLabelsAndCounts() {
    var bare =
        ReviewResponse.Summary.builder()
            .totalFindings(2)
            .medium(2)
            .overallAssessment("fine")
            .prPurpose(" ")
            .descriptionGaps(List.of("a fresh gap"))
            .suggestedLabels(List.of("bug"))
            .addressedGaps(List.of("G1"))
            .build();

    var kept = PriorOverviewCarryover.fill(bare, context(List.of(round(PRIOR)), true));

    assertEquals(PRIOR.prPurpose(), kept.prPurpose());
    assertEquals(FILES, kept.fileSummaries());
    assertEquals(PRIOR.walkthroughDiagram(), kept.walkthroughDiagram());
    assertEquals(List.of("a fresh gap"), kept.descriptionGaps());
    assertEquals(List.of("bug"), kept.suggestedLabels());
    assertEquals(List.of("G1"), kept.addressedGaps());
    assertEquals("fine", kept.overallAssessment());
    assertEquals(2, kept.totalFindings());
    assertEquals(2, kept.medium());
  }

  @Test
  void aSummaryWithItsOwnOverviewAndDiagramIsLeftAlone() {
    var complete =
        ReviewResponse.Summary.builder()
            .prPurpose("Its own purpose.")
            .fileSummaries(List.of(new ReviewResponse.FileSummary("src/lib.rs", "its own line")))
            .walkthroughDiagram("flowchart TD\n  X --> Y")
            .build();
    var ctx = context(List.of(round(PRIOR)), true);

    assertSame(complete, PriorOverviewCarryover.fill(complete, ctx));
    assertSame(complete, PriorOverviewCarryover.fill(complete, context(List.of(), true)));
  }

  @Test
  void aSummaryWithItsOwnOverviewTakesTheEarlierSummaryForEachFileItLacksAndTheDiagram() {
    // #964 (Round 15 group B): kotlin #204 round 2 kept its purpose paragraph but lost nine
    // file summaries and the Control-Flow Diagram that round 1 had, on the same head.
    var earlier =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .high(1)
            .overallAssessment("ok")
            .prPurpose("Adds a cache layer.")
            .fileSummaries(
                List.of(
                    new ReviewResponse.FileSummary("src/lib.rs", "adds the cache layer"),
                    new ReviewResponse.FileSummary("src/http.rs", "routes cache reads"),
                    new ReviewResponse.FileSummary("src/blank.rs", " "),
                    new ReviewResponse.FileSummary(" ", "a line with no path")))
            .walkthroughDiagram("flowchart TD\n  A --> B")
            .build();
    var current =
        ReviewResponse.Summary.builder()
            .totalFindings(2)
            .medium(2)
            .overallAssessment("fine")
            .prPurpose("Its own purpose.")
            .descriptionGaps(List.of("a gap"))
            .fileSummaries(
                List.of(
                    new ReviewResponse.FileSummary("src/lib.rs", "its own line"),
                    new ReviewResponse.FileSummary("src/http.rs", "")))
            .walkthroughDiagram("")
            .build();

    var kept = PriorOverviewCarryover.fill(current, context(List.of(round(earlier)), true));

    assertEquals("Its own purpose.", kept.prPurpose());
    assertEquals(
        List.of(
            new ReviewResponse.FileSummary("src/lib.rs", "its own line"),
            new ReviewResponse.FileSummary("src/http.rs", "routes cache reads")),
        kept.fileSummaries());
    assertEquals("flowchart TD\n  A --> B", kept.walkthroughDiagram());
    assertEquals(List.of("a gap"), kept.descriptionGaps());
    assertEquals(2, kept.medium());
    // On a moved head nothing is taken.
    assertSame(
        current, PriorOverviewCarryover.fill(current, context(List.of(round(earlier)), false)));
  }

  @Test
  void onlyTheDiagramIsTakenWhenEveryFileIsCovered() {
    var current =
        ReviewResponse.Summary.builder().prPurpose("Its own purpose.").fileSummaries(FILES).build();

    var kept = PriorOverviewCarryover.fill(current, context(List.of(round(PRIOR)), true));

    assertEquals(FILES, kept.fileSummaries());
    assertEquals(PRIOR.walkthroughDiagram(), kept.walkthroughDiagram());
  }

  @Test
  void withNoEarlierDiagramOnlyTheMissingFileIsTaken() {
    var earlier =
        ReviewResponse.Summary.builder()
            .prPurpose("Adds a cache layer.")
            .fileSummaries(
                List.of(new ReviewResponse.FileSummary("src/http.rs", "routes cache reads")))
            .build();
    var current =
        ReviewResponse.Summary.builder().prPurpose("Its own purpose.").fileSummaries(FILES).build();

    var kept = PriorOverviewCarryover.fill(current, context(List.of(round(earlier)), true));

    assertEquals(
        List.of(
            FILES.getFirst(), new ReviewResponse.FileSummary("src/http.rs", "routes cache reads")),
        kept.fileSummaries());
    assertNull(kept.walkthroughDiagram());
  }

  @Test
  void anOverviewWithTheEarlierPurposeButOtherFilesIsNotCarried() {
    var ctx = context(List.of(round(PRIOR)), true);
    var samePurpose =
        ReviewResponse.Summary.builder()
            .prPurpose(PRIOR.prPurpose())
            .fileSummaries(List.of(new ReviewResponse.FileSummary("src/other.rs", "x")))
            .build();

    assertFalse(PriorOverviewCarryover.carried(samePurpose, ctx));
  }

  @Test
  void anEarlierSummaryForTheSameFileUnderAnotherSpellingIsNotTakenTwice() {
    // The answer and the earlier round can spell one file with and without a leading directory;
    // FilePaths.same holds them for one file, as the rest of the pipeline does.
    var earlier =
        ReviewResponse.Summary.builder()
            .prPurpose("Adds a cache layer.")
            .fileSummaries(
                List.of(
                    new ReviewResponse.FileSummary("repo/src/lib.rs", "the earlier line"),
                    new ReviewResponse.FileSummary("other/lib.rs", "a different lib.rs")))
            .build();
    var current =
        ReviewResponse.Summary.builder().prPurpose("Its own purpose.").fileSummaries(FILES).build();

    var kept = PriorOverviewCarryover.fill(current, context(List.of(round(earlier)), true));

    assertEquals(
        List.of(
            FILES.getFirst(), new ReviewResponse.FileSummary("other/lib.rs", "a different lib.rs")),
        kept.fileSummaries());
  }

  @Test
  void aDegradedRoundCarriesTheOverviewUnderItsOwnFindingCounts() {
    var findings =
        List.of(
            finding(),
            ReviewResponse.Finding.builder()
                .risk("critical")
                .confidence("high")
                .file("src/lib.rs")
                .line(9)
                .title("t")
                .description("d")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/lib.rs")
                .line(12)
                .title("t2")
                .description("d")
                .build());

    var kept = PriorOverviewCarryover.fillDegraded(context(List.of(round(PRIOR)), true), findings);

    assertEquals(PRIOR.prPurpose(), kept.prPurpose());
    assertEquals(FILES, kept.fileSummaries());
    assertEquals(3, kept.totalFindings());
    assertEquals(1, kept.critical());
    assertEquals(1, kept.high());
    assertEquals(0, kept.medium());
    assertEquals(1, kept.low());
    // No overview to carry: the counts-only shape, a null summary, as before.
    assertNull(
        PriorOverviewCarryover.fillDegraded(context(List.of(round(PRIOR)), false), findings));
  }

  @Test
  void aCarriedOverviewIsToldApartFromTheRoundsOwn() {
    var ctx = context(List.of(round(PRIOR)), true);
    var carried = PriorOverviewCarryover.fill(null, ctx);
    var own = ReviewResponse.Summary.builder().prPurpose("Its own purpose.").build();

    assertTrue(PriorOverviewCarryover.carried(carried, ctx));
    assertFalse(PriorOverviewCarryover.carried(own, ctx));
    assertFalse(PriorOverviewCarryover.carried(null, ctx));
    assertFalse(PriorOverviewCarryover.carried(carried, context(List.of(round(PRIOR)), false)));
    assertFalse(PriorOverviewCarryover.carried(carried, context(List.of(), true)));
  }

  /** #1323: a round stored before the count screen ran wrote "One medium finding remains". */
  private static final ReviewResponse.Summary PRIOR_WITH_COUNT =
      ReviewResponse.Summary.builder()
          .totalFindings(1)
          .medium(1)
          .overallAssessment("ok")
          .prPurpose("Adds a cache layer in front of the store. One medium finding remains.")
          .fileSummaries(FILES)
          .build();

  @Test
  void aCarriedPurposeLosesItsCountSentences() {
    var ctx = context(List.of(round(PRIOR_WITH_COUNT)), true);

    var whole = PriorOverviewCarryover.fill(null, ctx);
    var bare = ReviewResponse.Summary.builder().build();
    var filled = PriorOverviewCarryover.fill(bare, ctx);

    assertEquals("Adds a cache layer in front of the store.", whole.prPurpose());
    assertEquals("Adds a cache layer in front of the store.", filled.prPurpose());
    // The banner still reads the screened purpose as the previous round's.
    assertTrue(PriorOverviewCarryover.carried(whole, ctx));
  }

  /** #1703: a round stored before that screen ran wrote "is unconfirmed by the files listed". */
  @Test
  void aCarriedPurposeLosesWhatItSaysOfUnconfirmedClaims() {
    var prior =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose(
                "The described retry is unconfirmed by the files listed. Adds a cache layer.")
            .fileSummaries(FILES)
            .build();
    var ctx = context(List.of(round(prior)), true);

    try (var log = CapturedLog.of(PriorOverviewCarryover.class)) {
      var kept = PriorOverviewCarryover.fill(null, ctx);

      assertEquals(
          "This pull request changes files under src/. Adds a cache layer.", kept.prPurpose());
      assertTrue(PriorOverviewCarryover.carried(kept, ctx));
      assertTrue(
          log.at(Level.INFO).stream()
              .anyMatch(line -> line.contains("lost its first sentence to a screen;")));
    }
  }

  /** #1703: a carried purpose of hedges alone gives way to the lead that stands alone. */
  @Test
  void aCarriedPurposeOfUnconfirmedClaimsAloneIsTheComputedLead() {
    var prior =
        ReviewResponse.Summary.builder()
            .prPurpose("The described retry is unconfirmed by the files listed.")
            .fileSummaries(FILES)
            .build();
    var ctx = context(List.of(round(prior)), true);

    var kept = PriorOverviewCarryover.fill(null, ctx);

    assertEquals("This pull request changes files under src/.", kept.prPurpose());
    assertTrue(PriorOverviewCarryover.carried(kept, ctx));
  }

  @Test
  void aCarriedPurposeOfCountsAloneIsNotTakenOverAnEmptiedOne() {
    var prior =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .medium(1)
            .overallAssessment("ok")
            .prPurpose("17 findings remain open.")
            .build();
    var current = ReviewResponse.Summary.builder().prPurpose("").fileSummaries(FILES).build();

    var kept = PriorOverviewCarryover.fill(current, context(List.of(round(prior)), true));

    assertSame(current, kept);
  }

  /**
   * #1627: the earlier file summaries the summary check offers to judge are the ones the carryover
   * can take, on the head the previous round reviewed only; and a summary the caller turns down is
   * not taken, in the whole overview as row by row.
   */
  @Test
  void onlyTheEarlierFileSummariesTheCallerAcceptsAreTaken() {
    var blank = new ReviewResponse.FileSummary("src/blank.rs", " ");
    var withBlank =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .high(1)
            .overallAssessment("ok")
            .prPurpose(PRIOR.prPurpose())
            .fileSummaries(List.of(FILES.getFirst(), blank))
            .build();
    var ctx = context(List.of(round(withBlank)), true);

    assertEquals(FILES, PriorOverviewCarryover.earlierFileSummaries(ctx));
    assertEquals(
        List.of(),
        PriorOverviewCarryover.earlierFileSummaries(context(List.of(round(PRIOR)), false)));
    assertEquals(
        List.of(),
        PriorOverviewCarryover.earlierFileSummaries(
            context(List.of(round(ReviewResponse.Summary.builder().build())), true)));

    var whole = PriorOverviewCarryover.fill(null, ctx, f -> !f.equals(FILES.getFirst()));
    assertEquals(List.of(blank), whole.fileSummaries());
    var current =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .high(1)
            .overallAssessment("ok")
            .prPurpose("Adds a cache.")
            .build();
    assertSame(current, PriorOverviewCarryover.fill(current, ctx, f -> false));
    assertEquals(FILES, PriorOverviewCarryover.fill(current, ctx, f -> true).fileSummaries());
  }

  @Test
  void aMovedHeadKeepsTheDegradedShape() {
    assertNull(PriorOverviewCarryover.fill(null, context(List.of(round(PRIOR)), false)));
  }

  @Test
  void nothingToKeepWhenThePreviousRoundHadNoOverview() {
    var noOverview = ReviewResponse.Summary.builder().descriptionGaps(List.of("gap")).build();

    assertNull(PriorOverviewCarryover.fill(null, context(List.of(round(noOverview)), true)));
    assertNull(PriorOverviewCarryover.fill(null, context(List.of(round(null)), true)));
    assertNull(PriorOverviewCarryover.fill(null, context(List.of(), true)));
  }

  @Test
  void theOverviewComesFromTheRoundTheHeadWasComparedAgainst() {
    // The newest round raised nothing, so the round the head check names is the one before it.
    var newestClean =
        ReviewResponse.builder()
            .summary(ReviewResponse.Summary.builder().prPurpose("A newer, other purpose.").build())
            .build();

    var kept = PriorOverviewCarryover.fill(null, context(List.of(newestClean, round(PRIOR)), true));

    assertEquals(PRIOR.prPurpose(), kept.prPurpose());
  }

  @Test
  void noPreviousRoundListMeansNoPreviousSummary() {
    assertNull(PriorOverviewCarryover.previousRoundSummary(null));
    assertNull(PriorOverviewCarryover.previousRoundSummary(List.of()));
  }

  @Test
  void hasOverviewNeedsAPurposeOrAFileSummary() {
    assertFalse(PriorOverviewCarryover.hasOverview(null));
    assertFalse(PriorOverviewCarryover.hasOverview(ReviewResponse.Summary.builder().build()));
    assertTrue(PriorOverviewCarryover.hasOverview(PRIOR));
  }

  private static ReviewResponse.Summary overview(String purpose, String diagram) {
    return ReviewResponse.Summary.builder()
        .totalFindings(1)
        .high(1)
        .overallAssessment("ok")
        .prPurpose(purpose)
        .fileSummaries(FILES)
        .walkthroughDiagram(diagram)
        .build();
  }

  @Test
  void aBlankPurposeAloneTakesThePreviousPurpose() {
    // The overview screen took every sentence out of the purpose; files and diagram are there.
    var current = overview("", "flowchart TD\n  X --> Y");

    var kept = PriorOverviewCarryover.fill(current, context(List.of(round(PRIOR)), true));

    assertEquals(PRIOR.prPurpose(), kept.prPurpose());
    assertEquals(FILES, kept.fileSummaries());
    assertEquals(current.walkthroughDiagram(), kept.walkthroughDiagram());
  }

  @Test
  void aBlankPurposeStaysBlankWhenThePreviousRoundHadNone() {
    var current = overview("", "flowchart TD\n  X --> Y");
    var priorWithoutPurpose = overview(" ", "flowchart TD\n  A --> B");

    assertSame(
        current,
        PriorOverviewCarryover.fill(current, context(List.of(round(priorWithoutPurpose)), true)));
  }

  @Test
  void manySameNamedFilesKeepEveryDistinctPathAndPreferCurrentSummaries() {
    var priorFiles = new java.util.ArrayList<ReviewResponse.FileSummary>();
    var currentFiles = new java.util.ArrayList<ReviewResponse.FileSummary>();
    for (int i = 0; i < 2000; i++) {
      priorFiles.add(
          new ReviewResponse.FileSummary("repo/service" + i + "/Main.java", "prior " + i));
      if (i % 2 == 0) {
        currentFiles.add(
            new ReviewResponse.FileSummary("service" + i + "/Main.java", "current " + i));
      }
    }
    var prior =
        ReviewResponse.Summary.builder().prPurpose("Prior").fileSummaries(priorFiles).build();
    var current =
        ReviewResponse.Summary.builder().prPurpose("Current").fileSummaries(currentFiles).build();
    var kept = PriorOverviewCarryover.fill(current, context(List.of(round(prior)), true));
    var expected = new java.util.ArrayList<>(currentFiles);
    for (int i = 1; i < 2000; i += 2) {
      expected.add(priorFiles.get(i));
    }
    assertEquals(expected, kept.fileSummaries());
  }

  private static ReviewResponse.Summary withPurpose(String purpose) {
    return ReviewResponse.Summary.builder()
        .totalFindings(1)
        .high(1)
        .overallAssessment("ok")
        .prPurpose(purpose)
        .fileSummaries(FILES)
        .walkthroughDiagram("flowchart TD\n  A --> B")
        .build();
  }

  /**
   * #1095, node ThrillhouseBot-test#278 round 2: the purpose paragraph came back holding only the
   * change's size, so the previous round's account of what the change does is kept.
   */
  @Test
  void aPurposeThatOnlyStatesTheSizeGivesWayToThePreviousOne() {
    // The paragraph node #278 posted, its computed CI sentence included.
    var sizeOnly =
        withPurpose(
            "It is a feature-sized change (+555 lines across 6 directories) that also ships the"
                + " container image and CI pipeline described in issue #262. CI on this commit"
                + " fails the check \"test\" (failing tests \"accepts a team of exactly maxTeamSize"
                + " members\"), which the finding \"Team of exactly MAX_TEAM_SIZE members is"
                + " rejected (off-by-one)\" explains.");

    var kept = PriorOverviewCarryover.fill(sizeOnly, context(List.of(round(PRIOR)), true));

    assertEquals(PRIOR.prPurpose(), kept.prPurpose());
    assertSame(
        sizeOnly, PriorOverviewCarryover.fill(sizeOnly, context(List.of(round(PRIOR)), false)));
  }

  /** A purpose that says what the change does, even with its size, is the round's own. */
  @Test
  void aPurposeThatSaysWhatTheChangeDoesIsKept() {
    var own = withPurpose("Adds a carrier poller (+555 lines across 6 directories).");

    assertSame(own, PriorOverviewCarryover.fill(own, context(List.of(round(PRIOR)), true)));
    var priorSizeOnly = withPurpose("A large change touching 12 files.");
    var current = withPurpose("It is a small change of 40 lines.");
    assertSame(
        current,
        PriorOverviewCarryover.fill(current, context(List.of(round(priorSizeOnly)), true)));
  }

  @Test
  void aSizeStatementIsReadSentenceBySentence() {
    assertTrue(
        PriorOverviewCarryover.sizeOnly(
            "It is a feature-sized change (+555 lines across 6 directories)."));
    assertTrue(PriorOverviewCarryover.sizeOnly("A 1,204-line PR. It's 9 files across 3 modules."));
    assertTrue(PriorOverviewCarryover.sizeOnly("Medium-sized diff."));
    assertFalse(PriorOverviewCarryover.sizeOnly("A large PR. It adds a poller."));
    assertFalse(PriorOverviewCarryover.sizeOnly("It is a large change."));
    assertFalse(PriorOverviewCarryover.sizeOnly("Bumps 3 dependencies."));
    assertFalse(PriorOverviewCarryover.sizeOnly(" "));
    assertFalse(PriorOverviewCarryover.sizeOnly(null));
    // A size statement may lead the first sentence with a side note after it, an addition or
    // something the change also does; a clause saying what it does makes the purpose its own.
    assertTrue(
        PriorOverviewCarryover.sizeOnly(
            "This is a large change (12 files; 900 lines), with a new CI job."));
    assertTrue(
        PriorOverviewCarryover.sizeOnly(
            "It is a 900-line change, and it also bumps the base image."));
    assertFalse(
        PriorOverviewCarryover.sizeOnly(
            "It is a feature-sized change that adds a team signup service."));
    assertFalse(PriorOverviewCarryover.sizeOnly("It is a 900-line change, and it adds a poller."));
    assertFalse(
        PriorOverviewCarryover.sizeOnly(
            "It is a feature-sized change (+555 lines). It adds a team signup service."));
    // A paragraph that held only the CI sentence has no size statement.
    assertFalse(
        PriorOverviewCarryover.sizeOnly(
            CiFailureCitations.SENTENCE_OPENING + "\"test\", which no finding explains."));
  }
}
