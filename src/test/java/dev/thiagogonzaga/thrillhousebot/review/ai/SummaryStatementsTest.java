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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SummaryStatementsTest {

  /** The kotlin ThrillhouseBot-test#252 summary: its second sentence is the planted gap. */
  private static final String PURPOSE_252 =
      "Adds a nightly billing job that totals each tenant's usage. It writes a billing_runs summary"
          + " row for every run. Failed tenants are retried once.";

  private static final String DIAGRAM_252 =
      """
      flowchart TD
          A[Nightly trigger] --> B[Total tenant usage]
          B --> C[Record billing_runs summary]
          classDef warn fill:#f96
          C --> D[Retry failed tenants once]
      """;

  private static ReviewResponse.Summary summary(
      String purpose, List<ReviewResponse.FileSummary> files, String diagram) {
    return ReviewResponse.Summary.builder()
        .totalFindings(2)
        .high(1)
        .medium(1)
        .overallAssessment("assessment")
        .prPurpose(purpose)
        .descriptionGaps(List.of("a gap"))
        .suggestedLabels(List.of("billing"))
        .fileSummaries(files)
        .walkthroughDiagram(diagram)
        .addressedGaps(List.of("G1"))
        .build();
  }

  private static ReviewResponse.Summary summary252() {
    return summary(
        PURPOSE_252,
        List.of(
            new ReviewResponse.FileSummary("src/BillingJob.kt", "Totals usage per tenant"),
            new ReviewResponse.FileSummary("src/BillingRepo.kt", "Writes the billing_runs row"),
            new ReviewResponse.FileSummary("README.md", " ")),
        DIAGRAM_252);
  }

  /**
   * #1626: a cut keeps the widest break around it, counted the way sentences are split: a carriage
   * return, CRLF or a Unicode line separator is a line break, so the sentences around it are not
   * run together.
   */
  @ParameterizedTest
  @ValueSource(strings = {"\r", "\r\n", "\u2028", "\u2029"})
  void aCutKeepsALineBreakOfAnyKind(String lineBreak) {
    var purpose = "Line one" + lineBreak + "Line two. Three.";

    var cut = SummaryStatements.of(summary(purpose, List.of(), null), false).without(Set.of("S2"));

    assertEquals("Line one" + lineBreak + "Three.", cut.prPurpose());
  }

  /** #1626: the first sentence is the one the call reads as S1, past "v. 2" and "e.g. a". */
  @Test
  void theFirstSentenceIsReadAsTheCallReadsS1() {
    assertEquals(
        "Adds v. 2 caching for tokens.",
        SummaryStatements.firstSentence("\n Adds v. 2 caching for tokens. Adds validation."));
    assertEquals(
        SummaryStatements.of(summary252(), false).statements().getFirst().text(),
        SummaryStatements.firstSentence(PURPOSE_252));
    assertNull(SummaryStatements.firstSentence(" "));
    assertNull(SummaryStatements.firstSentence(null));
  }

  @Test
  void everyStatementGetsAnIdByKind() {
    var statements = SummaryStatements.of(summary252(), true);

    assertEquals(
        """
        [S1] Adds a nightly billing job that totals each tenant's usage.
        [S2] It writes a billing_runs summary row for every run.
        [S3] Failed tenants are retried once.
        [R1] src/BillingJob.kt: Totals usage per tenant
        [R2] src/BillingRepo.kt: Writes the billing_runs row
        [D1] A[Nightly trigger] --> B[Total tenant usage]
        [D2] B --> C[Record billing_runs summary]
        [D3] C --> D[Retry failed tenants once]
        """,
        statements.render());
  }

  @Test
  void aContradictedSentenceIsCutAndTheRestOfTheParagraphIsKept() {
    var statements = SummaryStatements.of(summary252(), true);

    var verified = statements.without(Set.of("S2"));

    assertEquals(
        "Adds a nightly billing job that totals each tenant's usage. Failed tenants are retried"
            + " once.",
        verified.prPurpose());
    assertEquals(summary252().fileSummaries(), verified.fileSummaries());
    assertEquals(DIAGRAM_252, verified.walkthroughDiagram());
  }

  @Test
  void theFirstOrLastSentenceIsCutWithItsBreak() {
    var statements = SummaryStatements.of(summary252(), false);

    assertEquals(
        "It writes a billing_runs summary row for every run. Failed tenants are retried once.",
        statements.without(Set.of("S1")).prPurpose());
    assertEquals(
        "Adds a nightly billing job that totals each tenant's usage. It writes a billing_runs"
            + " summary row for every run.",
        statements.without(Set.of("S3")).prPurpose());
    assertEquals(
        "Adds a nightly billing job that totals each tenant's usage.",
        statements.without(Set.of("S2", "S3")).prPurpose());
  }

  @Test
  void cuttingEverySentenceLeavesNoPurpose() {
    var statements = SummaryStatements.of(summary252(), false);

    assertNull(statements.without(Set.of("S1", "S2", "S3")).prPurpose());
  }

  @Test
  void lineAndParagraphBreaksAroundACutSentenceAreKept() {
    var purpose = "One. Two.\n\nThree. Four.\nFive.";
    var statements = SummaryStatements.of(summary(purpose, List.of(), null), false);

    assertEquals(
        List.of("One.", "Two.", "Three.", "Four.", "Five."),
        statements.statements().stream().map(SummaryStatements.Statement::text).toList());
    assertEquals("One.\n\nThree. Four.\nFive.", statements.without(Set.of("S2")).prPurpose());
    assertEquals("One. Two.\n\nFour.\nFive.", statements.without(Set.of("S3")).prPurpose());
    assertEquals("One. Two.\n\nThree.\nFive.", statements.without(Set.of("S4")).prPurpose());
    assertEquals("One. Two.\n\nThree. Four.", statements.without(Set.of("S5")).prPurpose());
    assertEquals("One. Two.\n\nFive.", statements.without(Set.of("S3", "S4")).prPurpose());
  }

  @Test
  void aCrlfLineBreakEndsASentenceToo() {
    var statements =
        SummaryStatements.of(summary("One.\r\nTwo.\r\nThree.", List.of(), null), false);

    assertEquals(3, statements.statements().size());
    assertEquals("One.\r\nThree.", statements.without(Set.of("S2")).prPurpose());
  }

  @Test
  void abbreviationsDecimalsAndLowerCaseContinuationsDoNotEndASentence() {
    var purpose =
        "Caches responses, e.g. the user list, for 1.5 minutes. Handles \"quoted.\" Next one (see"
            + " notes.) Last!";
    var statements = SummaryStatements.of(summary(purpose, List.of(), null), false);

    assertEquals(
        List.of(
            "Caches responses, e.g. the user list, for 1.5 minutes.",
            "Handles \"quoted.\"",
            "Next one (see notes.)",
            "Last!"),
        statements.statements().stream().map(SummaryStatements.Statement::text).toList());
  }

  @Test
  void aContradictedRowLosesItsFileSummaryAndTheOthersStay() {
    var statements = SummaryStatements.of(summary252(), true);

    var verified = statements.without(Set.of("R2"));

    assertEquals(
        List.of(
            new ReviewResponse.FileSummary("src/BillingJob.kt", "Totals usage per tenant"),
            new ReviewResponse.FileSummary("README.md", " ")),
        verified.fileSummaries());
    assertEquals(PURPOSE_252, verified.prPurpose());
  }

  @Test
  void anyContradictedDiagramLineDropsTheDiagram() {
    var statements = SummaryStatements.of(summary252(), true);

    var verified = statements.without(Set.of("D2"));

    assertNull(verified.walkthroughDiagram());
    assertEquals(PURPOSE_252, verified.prPurpose());
    assertEquals(summary252().fileSummaries(), verified.fileSummaries());
  }

  @Test
  void theDiagramIsNotJudgedWhenItIsNotRendered() {
    var statements = SummaryStatements.of(summary252(), false);

    assertTrue(statements.render().lines().noneMatch(l -> l.startsWith("[D")));
    assertEquals(DIAGRAM_252, statements.without(Set.of("D1")).walkthroughDiagram());
  }

  @Test
  void layoutAndStyleLinesAndFencesAreNotStatements() {
    var diagram =
        """
        ```mermaid
        sequenceDiagram
        %% a comment
        subgraph Billing
        direction LR
        style A fill:#fff
        linkStyle 0 stroke:#f00
        class A warn
        click A callback
        end
        Alice->>Bob: charge
        ```
        """;
    var statements = SummaryStatements.of(summary(null, List.of(), diagram), true);

    assertEquals("[D1] Alice->>Bob: charge\n", statements.render());
  }

  @Test
  void otherFieldsAreCarriedUnchanged() {
    var original = summary252();

    var verified = SummaryStatements.of(original, true).without(Set.of("S2", "R1", "D1"));

    assertEquals(original.totalFindings(), verified.totalFindings());
    assertEquals(original.high(), verified.high());
    assertEquals(original.medium(), verified.medium());
    assertEquals(original.overallAssessment(), verified.overallAssessment());
    assertEquals(original.descriptionGaps(), verified.descriptionGaps());
    assertEquals(original.suggestedLabels(), verified.suggestedLabels());
    assertEquals(original.addressedGaps(), verified.addressedGaps());
  }

  @Test
  void idsAreMatchedWithoutCaseAndUnknownIdsChangeNothing() {
    var original = summary252();
    var statements = SummaryStatements.of(original, true);

    assertSame(original, statements.without(Set.of()));
    assertSame(original, statements.without(Set.of("S9", "R7", "X1")));
    assertNull(statements.without(Set.of("D1")).walkthroughDiagram());
  }

  @Test
  void aSummaryWithNothingToJudgeHasNoStatements() {
    assertTrue(SummaryStatements.of(null, true).isEmpty());
    assertNull(SummaryStatements.of(null, true).without(Set.of("S1")));
    var empty =
        summary(
            "  ",
            List.of(
                new ReviewResponse.FileSummary("a", null),
                new ReviewResponse.FileSummary(null, "")),
            null);
    assertTrue(SummaryStatements.of(empty, true).isEmpty());
    assertTrue(SummaryStatements.of(summary(null, List.of(), "flowchart TD\n"), true).isEmpty());
    assertTrue(SummaryStatements.of(summary(null, List.of(), " \n "), true).isEmpty());
  }

  @Test
  void aRowWithNoPathIsStillJudged() {
    var statements =
        SummaryStatements.of(
            summary(null, List.of(new ReviewResponse.FileSummary(null, "Sorts the rows")), null),
            false);

    assertEquals("[R1] : Sorts the rows\n", statements.render());
    assertEquals(List.of(), statements.without(Set.of("R1")).fileSummaries());
  }

  @Test
  void statementsAreCappedInCountAndLength() {
    var files = new ArrayList<ReviewResponse.FileSummary>();
    for (int i = 0; i < SummaryStatements.MAX_STATEMENTS + 10; i++) {
      files.add(new ReviewResponse.FileSummary("f" + i, "x".repeat(700)));
    }
    var statements = SummaryStatements.of(summary(null, files, null), false);

    assertEquals(SummaryStatements.MAX_STATEMENTS, statements.statements().size());
    assertEquals(
        SummaryStatements.MAX_STATEMENT_CHARS, statements.statements().get(0).text().length());
    // A row past the cap is never judged, so it is never removed.
    var last = "R" + (SummaryStatements.MAX_STATEMENTS + 1);
    assertEquals(files.size(), statements.without(Set.of(last)).fileSummaries().size());
  }

  @Test
  void aStatementSpanningLinesIsSentOnOneLine() {
    var statements =
        SummaryStatements.of(
            summary(null, List.of(new ReviewResponse.FileSummary("a", "one\ntwo")), null), false);

    assertEquals("[R1] a: one two\n", statements.render());
  }

  @Test
  void sentencesPastTheCapAreKeptWhenAnEarlierOneIsCut() {
    var purpose = new StringBuilder();
    for (int i = 1; i <= SummaryStatements.MAX_STATEMENTS + 5; i++) {
      purpose.append("Sentence ").append(i).append(". ");
    }
    var statements = SummaryStatements.of(summary(purpose.toString(), List.of(), null), false);

    var verified = statements.without(Set.of("S1"));

    assertTrue(verified.prPurpose().startsWith("Sentence 2. "), verified.prPurpose());
    assertTrue(
        verified.prPurpose().endsWith("Sentence " + (SummaryStatements.MAX_STATEMENTS + 5) + "."),
        verified.prPurpose());
  }

  @Test
  void whitespaceAroundThePurposeIsNotPartOfASentence() {
    var statements = SummaryStatements.of(summary("  \n  One.  Two.  \n", List.of(), null), false);

    assertEquals("[S1] One.\n[S2] Two.\n", statements.render());
    assertEquals("Two.", statements.without(Set.of("S1")).prPurpose());
    assertEquals("One.", statements.without(Set.of("S2")).prPurpose());
  }

  @Test
  void blankDiagramLinesAndStateDiagramHeadersAreNotStatements() {
    var diagram = "stateDiagram-v2\n\n  [*] --> Billing\n\n  Billing --> [*]\n";
    var statements = SummaryStatements.of(summary(null, List.of(), diagram), true);

    assertEquals("[D1] [*] --> Billing\n[D2] Billing --> [*]\n", statements.render());
    assertTrue(
        SummaryStatements.of(summary("One.", List.of(), null), true).render().startsWith("[S1]"));
  }

  @Test
  void longRunsOfSpacesAndBreaksAreSplitInLinearTime() {
    var purpose = "One." + " ".repeat(200_000) + "two" + " \n".repeat(50_000) + "Three.";

    var statements =
        assertTimeoutPreemptively(
            Duration.ofSeconds(5),
            () -> SummaryStatements.of(summary(purpose, List.of(), null), false));

    // "two" starts in lower case, so the spaces do not end the first sentence.
    assertEquals(2, statements.statements().size());
    assertTrue(statements.statements().get(0).text().startsWith("One. "));
    assertEquals("Three.", statements.statements().get(1).text());
  }

  @Test
  void onlyDiffEvidenceCutsASentenceTheOnlyOnesIncluded() {
    var statements = SummaryStatements.of(summary252(), true);
    var diff = SummaryStatements.Source.DIFF;
    var finding = SummaryStatements.Source.FINDING;

    assertEquals(
        Set.of("S2", "R2", "D1"),
        statements.cuttable(Map.of("S1", finding, "S2", diff, "R2", finding, "D1", finding)));
    assertEquals(
        Set.of("S1", "S2", "S3", "R1"),
        statements.cuttable(Map.of("S1", diff, "S2", diff, "S3", diff, "R1", diff)));
    assertEquals(
        Set.of("S1", "S3"), statements.cuttable(Map.of("S1", diff, "S2", finding, "S3", diff)));
    assertEquals(
        Set.of(), statements.cuttable(Map.of("S1", finding, "S2", finding, "S3", finding)));
    assertEquals(Set.of(), statements.cuttable(Map.of("S9", diff, "X1", diff)));
  }

  /**
   * #1704: ThrillhouseBot-test#303 in round 21. The diagram went and the only sentence, which makes
   * the same claim, was posted as written.
   */
  @Test
  void anOnlySentenceTheDiffRefutesGoesWithTheDiagramThatDrawsIt() {
    var statements =
        SummaryStatements.of(
            summary(
                "Implements the beehive weight reading compactor: folds samples into hourly"
                    + " per-hive buckets, archives each bucket, and saves them to SQLite.",
                List.of(),
                "flowchart TD\n    G --> H[\"archiveBuckets (archive.zig)\"]\n"),
            true);
    var diff = SummaryStatements.Source.DIFF;

    var cuttable = statements.cuttable(Map.of("S1", diff, "D1", diff));

    assertEquals(Set.of("S1", "D1"), cuttable);
    assertNull(statements.without(cuttable).prPurpose());
    // rc8: a finding alone still never cuts it.
    assertEquals(
        Set.of("D1"),
        statements.cuttable(Map.of("S1", SummaryStatements.Source.FINDING, "D1", diff)));
  }

  @Test
  void aSentencePastTheCapIsNotJudgedAndStays() {
    var purpose = new StringBuilder();
    for (int i = 1; i <= SummaryStatements.MAX_STATEMENTS + 1; i++) {
      purpose.append("Sentence ").append(i).append(". ");
    }
    var statements = SummaryStatements.of(summary(purpose.toString(), List.of(), null), false);
    var all = new HashMap<String, SummaryStatements.Source>();
    for (var statement : statements.statements()) {
      all.put(statement.id(), SummaryStatements.Source.DIFF);
    }

    var cuttable = statements.cuttable(all);
    assertEquals(SummaryStatements.MAX_STATEMENTS, cuttable.size());
    assertEquals(
        "Sentence " + (SummaryStatements.MAX_STATEMENTS + 1) + ".",
        statements.without(cuttable).prPurpose());
  }

  @Test
  void theSourceOfAnAnswerIsDiffOnlyWhenItSaysSo() {
    assertEquals(SummaryStatements.Source.DIFF, SummaryStatements.Source.of("diff"));
    assertEquals(SummaryStatements.Source.DIFF, SummaryStatements.Source.of(" Diff "));
    assertEquals(SummaryStatements.Source.FINDING, SummaryStatements.Source.of("finding"));
    assertEquals(SummaryStatements.Source.FINDING, SummaryStatements.Source.of(null));
    assertEquals(SummaryStatements.Source.FINDING, SummaryStatements.Source.of("the diff"));
  }

  /**
   * #1627: the previous round's rows ride along after the diagram, numbered after this summary's
   * own rows; one this summary repeats word for word, or one that says nothing, is not sent again.
   */
  @Test
  void earlierRowsAreNumberedAfterTheOwnRowsAndSentLast() {
    var earlier =
        List.of(
            new ReviewResponse.FileSummary(
                "src/BillingRepo.kt", "Totals the runs without writing a row"),
            new ReviewResponse.FileSummary("src/BillingJob.kt", " Totals usage per tenant"),
            new ReviewResponse.FileSummary("README.md", ""),
            new ReviewResponse.FileSummary(null, "Documents the job"));
    var own = summary252();
    var statements = SummaryStatements.of(own, true, earlier);

    assertEquals(
        """
        [S1] Adds a nightly billing job that totals each tenant's usage.
        [S2] It writes a billing_runs summary row for every run.
        [S3] Failed tenants are retried once.
        [R1] src/BillingJob.kt: Totals usage per tenant
        [R2] src/BillingRepo.kt: Writes the billing_runs row
        [D1] A[Nightly trigger] --> B[Total tenant usage]
        [D2] B --> C[Record billing_runs summary]
        [D3] C --> D[Retry failed tenants once]
        [R3] src/BillingRepo.kt: Totals the runs without writing a row
        [R4] : Documents the job
        """,
        statements.render());
    assertEquals(List.of(earlier.get(0), earlier.get(3)), statements.earlierJudged());
    assertEquals(List.of(earlier.get(0)), statements.earlierNamed(Set.of("R3", "R1")));
    // Naming an earlier row removes nothing from this summary.
    assertSame(own, statements.without(Set.of("R3")));
    var both = statements.without(Set.of("R2", "R3"));
    assertEquals(List.of("src/BillingJob.kt", "README.md"), paths(both));
    // An earlier row goes on either source, as a row does.
    assertEquals(Set.of("R3"), statements.cuttable(Map.of("R3", SummaryStatements.Source.FINDING)));
  }

  private static List<String> paths(ReviewResponse.Summary summary) {
    return summary.fileSummaries().stream().map(ReviewResponse.FileSummary::path).toList();
  }

  /** #1627: earlier rows alone are nothing to check, so they never cause a call. */
  @Test
  void earlierRowsAloneAreNothingToCheck() {
    var earlier = List.of(new ReviewResponse.FileSummary("a.kt", "reads rows"));

    assertTrue(SummaryStatements.of(summary(null, List.of(), null), true, earlier).isEmpty());
    assertTrue(SummaryStatements.of(null, true, earlier).isEmpty());
    assertTrue(SummaryStatements.of(null, true, null).earlierJudged().isEmpty());
    assertFalse(SummaryStatements.of(summary("Reads.", List.of(), null), true, earlier).isEmpty());
  }

  /**
   * #1627: the cap counts this summary's statements first, so the earlier rows are the ones it
   * leaves out, and one left out is not judged.
   */
  @Test
  void theCapLeavesOutEarlierRowsFirst() {
    var files = new ArrayList<ReviewResponse.FileSummary>();
    for (int i = 0; i < SummaryStatements.MAX_STATEMENTS - 1; i++) {
      files.add(new ReviewResponse.FileSummary("f" + i, "reads " + i));
    }
    var earlier =
        List.of(
            new ReviewResponse.FileSummary("f0", "writes 0"),
            new ReviewResponse.FileSummary("f1", "writes 1"));
    var statements = SummaryStatements.of(summary(null, files, null), false, earlier);

    assertEquals(SummaryStatements.MAX_STATEMENTS, statements.statements().size());
    var last = statements.statements().getLast();
    assertEquals("R" + SummaryStatements.MAX_STATEMENTS, last.id());
    assertEquals("f0: writes 0", last.text());
    assertEquals(List.of(earlier.getFirst()), statements.earlierJudged());
    assertEquals(
        List.of(), statements.earlierNamed(Set.of("R" + (SummaryStatements.MAX_STATEMENTS + 1))));
  }

  /** #1627 review: earlier rows the budget leaves out go unsent; every id stays as it was. */
  @Test
  void withEarlierKeepsTheOwnStatementsAndTheFirstEarlierRowsUnderTheirIds() {
    var earlier =
        List.of(
            new ReviewResponse.FileSummary("src/A.kt", "reads"),
            new ReviewResponse.FileSummary("src/B.kt", "writes"));
    var all = SummaryStatements.of(summary("Reads.", List.of(), null), true, earlier);

    var one = all.withEarlier(1);

    assertEquals("[S1] Reads.\n[R1] src/A.kt: reads\n", one.render());
    assertEquals(List.of(earlier.getFirst()), one.earlierJudged());
    assertEquals("[S1] Reads.\n", all.withEarlier(0).render());
    assertEquals(2, all.earlierStatements().size());
    assertEquals("[R2] src/B.kt: writes\n", SummaryStatements.line(all.earlierStatements().get(1)));
  }

  /**
   * #1667: a sentence end inside a code span, a line break included, ends no sentence, so the check
   * cuts the sentence the span is in whole.
   */
  @Test
  void aSentenceEndInsideACodeSpanEndsNoSentence() {
    var purpose = "Adds `retry. Then` backoff to `Client`. It retries reads.\nUses `a.\nB` too.";
    var statements = SummaryStatements.of(summary(purpose, List.of(), null), false);

    assertEquals(
        List.of(
            "Adds `retry. Then` backoff to `Client`.", "It retries reads.", "Uses `a.\nB` too."),
        statements.statements().stream()
            .filter(s -> s.kind() == SummaryStatements.Kind.SENTENCE)
            .map(SummaryStatements.Statement::text)
            .toList());
    assertEquals(
        "Adds `retry. Then` backoff to `Client`.", SummaryStatements.firstSentence(purpose));
    assertEquals(
        "It retries reads.\nUses `a.\nB` too.", statements.without(Set.of("S1")).prPurpose());
  }

  /** #1667: a line break a sentence holds inside a code span is sent as a blank, of any kind. */
  @ParameterizedTest
  @ValueSource(strings = {"\n", "\r", "\r\n", "\u2028"})
  void aLineBreakInsideACodeSpanIsSentAsABlank(String lineBreak) {
    var purpose = "Uses `a." + lineBreak + "B` too. Done.";

    var statements = SummaryStatements.of(summary(purpose, List.of(), null), false).statements();

    assertEquals("[S1] Uses `a. B` too.\n", SummaryStatements.line(statements.getFirst()));
  }

  /**
   * #1667: whatever sentences the check cuts, the code spans of what is left are spans of the
   * purpose, whole and in their order: no cut leaves a backtick to pair with a later one.
   */
  @Test
  void noCutLeavesHalfACodeSpan() {
    var parts =
        List.of(
            "Adds `retry. Then` backoff. ",
            "It retries.\n",
            "Uses `a.\nB` too. ",
            "Uses `Client`. ",
            "``x. ` Y`` z. ",
            "A ` tick. ");
    var random = new Random(1667);
    for (var sample = 0; sample < 500; sample++) {
      var text = new StringBuilder();
      for (var n = 1 + random.nextInt(6); n > 0; n--) {
        text.append(parts.get(random.nextInt(parts.size())));
      }
      var purpose = text.toString().strip();
      var statements = SummaryStatements.of(summary(purpose, List.of(), null), false);
      var cut = new HashSet<String>();
      for (var statement : statements.statements()) {
        if (random.nextBoolean()) {
          cut.add(statement.id());
        }
      }
      var kept = statements.without(cut).prPurpose();
      assertTrue(
          kept == null || inOrder(spanTexts(kept), spanTexts(purpose)), purpose + "\n=> " + kept);
    }
  }

  private static List<String> spanTexts(String text) {
    return CodeSpans.spans(text).stream().map(s -> text.substring(s.start(), s.end())).toList();
  }

  /** Whether {@code kept} is {@code given} with some of its entries left out, in order. */
  private static boolean inOrder(List<String> kept, List<String> given) {
    var at = 0;
    for (var span : kept) {
      while (at < given.size() && !given.get(at).equals(span)) {
        at++;
      }
      if (at++ >= given.size()) {
        return false;
      }
    }
    return true;
  }
}
