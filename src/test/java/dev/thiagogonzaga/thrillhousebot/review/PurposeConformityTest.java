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
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.logging.Level;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The purpose sentence that credits the change with what the PR description, the title or a linked
 * issue states (#1629), cut while the summary it is rendered in lists the mismatch. The texts are
 * ThrillhouseBot-test#307's and the other round-20 corpus answers.
 */
class PurposeConformityTest {

  /** What the summary call wrote on ThrillhouseBot-test#307 in round 20. */
  private static final String PURPOSE_307 =
      "It implements the billed duration, the payable fee with grace period and rate handling, any"
          + " refund due to the driver, and a formatted receipt line — the features the PR"
          + " description states.";

  /** What that purpose says once the claim is cut at clause level. */
  private static final String FACTS_307 =
      "It implements the billed duration, the payable fee with grace period and rate handling, any"
          + " refund due to the driver, and a formatted receipt line.";

  /** The claim that refuted the paragraph, which the summary's own section contradicted. */
  private static final String CLAIM_307 = "the features the PR description states";

  private static final List<String> PATHS = List.of("src/main/A.java", "src/test/AT.java");

  /**
   * #307: the paragraph ends with the claim the section below it refutes. The facts before the dash
   * stay and the sentence still ends as it did; the paragraph is not given a computed lead, since
   * it still opens with the sentence it opened with. Nothing but the purpose paragraph is read: the
   * findings, gaps and rows come back as they went in.
   */
  @Test
  void aClaimThatClosesTheSentenceIsCutAtClauseLevel() {
    var summary = answer(PURPOSE_307);

    var screened = PurposeConformity.screen(summary, true, PATHS);

    assertEquals(FACTS_307, screened.prPurpose());
    assertFalse(screened.prPurpose().contains(CLAIM_307), screened.prPurpose());
    assertEquals(summary.totalFindings(), screened.totalFindings());
    assertEquals(summary.overallAssessment(), screened.overallAssessment());
    assertEquals(summary.descriptionGaps(), screened.descriptionGaps());
    assertEquals(summary.suggestedLabels(), screened.suggestedLabels());
    assertEquals(summary.fileSummaries(), screened.fileSummaries());
    assertEquals(summary.walkthroughDiagram(), screened.walkthroughDiagram());
    assertEquals(summary.addressedGaps(), screened.addressedGaps());
  }

  /** With no Description vs. Implementation entry and no unmet criterion, nothing is read. */
  @Test
  void nothingIsCutWhileTheSummaryListsNoMismatch() {
    var summary = answer(PURPOSE_307);

    assertSame(summary, PurposeConformity.screen(summary, false, PATHS));
  }

  /** A summary that is not there, or whose purpose says nothing, is returned as it is. */
  @Test
  void anAbsentSummaryOrAnEmptyPurposeIsLeftAlone() {
    assertNull(PurposeConformity.screen(null, true, PATHS));
    var blank = answer("  ");
    assertSame(blank, PurposeConformity.screen(blank, true, PATHS));
    var absent = answer(null);
    assertSame(absent, PurposeConformity.screen(absent, true, PATHS));
  }

  /**
   * Naming the issue as the source of the work is not claiming the work meets it: the sentence
   * holds no verb of stating after the issue, so it stays whatever the section lists.
   */
  @Test
  void aPurposeThatNamesTheIssueAsItsSourceIsKept() {
    var naming = answer("Adds the tool library waitlist from issue ThrillhouseBot-test#289 across");
    var named = answer("Adds the waitlist from issue #289.");

    assertSame(naming, PurposeConformity.screen(naming, true, PATHS));
    assertSame(named, PurposeConformity.screen(named, true, PATHS));
  }

  /**
   * The rc8 protection: a finding about one case, or a gap, never cuts the statement of what the
   * change does. Only a conformity claim is read, so a sentence with none stays whole.
   */
  @Test
  void aSentenceThatStatesWhatTheChangeDoesIsNeverCut() {
    var doing =
        answer("It implements the billed duration and the payable fee with a grace period.");

    assertSame(doing, PurposeConformity.screen(doing, true, PATHS));
  }

  /** A sentence that reports what a source says is not a claim that the change matches it. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The PR description states that the endpoint returns 400.",
        "The description says the fee is 5%.",
        "The linked issue asks for a waitlist, which the store does not cap.",
        "It implements the fee. The PR description states the cap is a ceiling."
      })
  void aSentenceReportingWhatASourceSaysIsKept(String purpose) {
    var summary = answer(purpose);

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
  }

  /**
   * A claim that sits inside its sentence is left alone: cutting it would break the sentence, or
   * drop the facts that follow it. ThrillhouseBot-test#297's opening is this shape, and the issue
   * leaves it to the maintainer.
   */
  @Test
  void aClaimInsideItsSentenceIsKept() {
    var inside =
        answer(
            "Adds the readings endpoint, as the title and linked issue ThrillhouseBot-test#283"
                + " describe: a `POST /readings` ingest path, plus the store.");

    assertSame(inside, PurposeConformity.screen(inside, true, PATHS));
  }

  /** A negated claim states what the change leaves out, which is true. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "It does not implement the features the PR description states.",
        "It implements the fee, not the features the description promises.",
        "Unlike what the issue asks, the store never caps the waitlist.",
        "It cannot do what the description says."
      })
  void aClaimANegationGovernsIsKept(String purpose) {
    var summary = answer(purpose);

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
  }

  /** Every shape of clause break opens the claim's clause, so the facts before it stay. */
  static Stream<String> closingClaims() {
    return Stream.of(
        "It implements the fee, as the description describes.",
        "It implements the fee; as issue #12 asks.",
        "It implements the fee - as described in the PR body.",
        "It implements the fee: the behaviour the PR title states.",
        "It implements the fee (as the acceptance criteria require).",
        "It implements the fee as the description says.",
        "It implements the fee, as the title and linked issue ThrillhouseBot-test#283 describe.",
        "It implements the fee — everything the linked issue requires.",
        "It implements the fee, — the features the PR description states.");
  }

  @ParameterizedTest
  @MethodSource("closingClaims")
  void aClaimAfterEveryKindOfClauseBreakIsCutAtClauseLevel(String purpose) {
    var screened = PurposeConformity.screen(answer(purpose), true, PATHS);

    assertEquals("It implements the fee.", screened.prPurpose());
  }

  /**
   * The sentence ends as it did: with its own mark, with none when it had none, and with none added
   * when the facts before the claim already end with a mark no sentence break follows.
   */
  @Test
  void aCutSentenceKeepsTheMarkItEndedWith() {
    assertEquals(
        "It implements the fee!",
        PurposeConformity.screen(
                answer("It implements the fee — the features the PR description states!"),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It implements the fee.",
        PurposeConformity.screen(
                answer("It implements the fee — the features the PR description states**."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It implements the fee",
        PurposeConformity.screen(
                answer("It implements the fee — the features the PR description states"),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It implements the fee",
        PurposeConformity.screen(
                answer("It implements the fee — the features the PR description states**"),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It implements the fee?",
        PurposeConformity.screen(
                answer("It implements the fee?—the features the PR description states."),
                true,
                PATHS)
            .prPurpose());
  }

  /**
   * A relative clause that restricts a concrete noun states what the change does, not that it
   * matches everything a source says, so it stays: "the endpoints the issue requires" names which
   * endpoints, unlike "what the issue requires", which claims the whole of it.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Adds the endpoints the issue requires.",
        "Implements the retry the issue asks for.",
        "Adds the header the PR description expects.",
        "Adds the fields the description listed.",
        "The change delivers the features the description promises."
      })
  void aSentenceFinalRelativeClauseIsKept(String purpose) {
    var summary = answer(purpose);

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
  }

  /** Punctuation inside a code span is code, not the clause break that opens a claim. */
  @Test
  void aCommaInsideACodeSpanIsNotAClauseBreak() {
    var purpose = "It implements the fee `A,B` — the features the PR description states.";

    assertEquals(
        "It implements the fee `A,B`.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /** An unclosed code span masks nothing, but the later dash still opens the claim's clause. */
  @Test
  void anUnclosedCodeSpanMasksNothing() {
    var purpose = "It implements the fee `A,B — the features the PR description states.";

    assertEquals(
        "It implements the fee `A,B.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /** A code span that closes on another line is masked too, so its comma is still code. */
  @Test
  void aCodeSpanThatClosesOnAnotherLineIsMasked() {
    var purpose = "It implements the fee `A,\nB` — the features the PR description states.";

    assertEquals(
        "It implements the fee `A,\nB`.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /** A cut that would leave an open parenthesis in the facts takes the sentence instead. */
  @Test
  void aCutThatStrandsAnOpenParenthesisTakesTheSentence() {
    var purpose = "It adds the waitlist (see issue #12 — the features the PR description states.)";

    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /**
   * A claim the facts cannot be cut away from takes the sentence: when nothing opens its clause,
   * when the facts before it cannot stand, and when they hold a claim of their own.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements what the PR description states.",
        "It implements the fee and — the features the PR description states.",
        "It implements the fee to — the features the PR description states.",
        "42 — the features the PR description states.",
        "It implements what the description states, as issue #12 asks."
      })
  void aClaimTheFactsCannotBeCutFromTakesTheSentence(String purpose) {
    var screened = PurposeConformity.screen(answer(purpose), true, PATHS);

    assertEquals("", screened.prPurpose());
  }

  /**
   * A first sentence that goes is replaced by a lead computed from the changed files, as any other
   * cut lead is (#1626); a lead before a block is a paragraph of its own.
   */
  @Test
  void aFirstSentenceThatGoesIsReplacedByAComputedLead() {
    var purpose =
        "It implements what the PR description states. The change set also includes tests.";

    assertEquals(
        "This pull request changes files under src/main/ and src/test/. The change set also"
            + " includes tests.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
    assertEquals(
        "This pull request changes files under src/main/ and src/test/.\n\n- It adds a cache.",
        PurposeConformity.screen(
                answer("It implements what the PR description states.\n- It adds a cache."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        PurposeLead.GENERIC + " The change set also includes tests.",
        PurposeConformity.screen(answer(purpose), true, List.of()).prPurpose());
  }

  /**
   * A cut keeps the widest break that stood around the sentence, so a paragraph break stays: a
   * blank after the cut sentence is the narrower break, and the one before it wins.
   */
  @Test
  void theWidestBreakAroundACutSentenceStays() {
    var purpose =
        "It adds the store.\n\nIt implements what the PR description states.\n\nIt adds the tests.";

    assertEquals(
        "It adds the store.\n\nIt adds the tests.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
    assertEquals(
        "It adds the store.\n\nIt adds the tests.",
        PurposeConformity.screen(
                answer(
                    "It adds the store.\n\nIt implements what the PR description states. It"
                        + " adds the tests."),
                true,
                PATHS)
            .prPurpose());
  }

  /** Every cut is logged with what it took and the sentence's place, never the sentence itself. */
  @Test
  void eachCutIsLoggedByItsPlaceAndNeverItsText() {
    try (var log = CapturedLog.of(PurposeConformity.class)) {
      PurposeConformity.screen(answer(PURPOSE_307), true, PATHS);
      PurposeConformity.screen(
          answer("It adds the store. It implements what the PR description states."), true, PATHS);

      var lines = log.at(Level.INFO);
      assertEquals(
          List.of(
              "Conformity screen cut the closing clause of purpose sentence 1 of 1:"
                  + " PurposeConformity",
              "Conformity screen cut purpose sentence 2 of 2: PurposeConformity"),
          lines,
          lines::toString);
      assertTrue(
          lines.stream().noneMatch(line -> line.contains("billed duration")), lines::toString);
    }
  }

  private static ReviewResponse.Summary answer(String purpose) {
    return new ReviewResponse.Summary(
        4,
        1,
        1,
        0,
        2,
        "Looks fine.",
        purpose,
        List.of("The description states the cap is a ceiling; the code applies it as a floor"),
        List.of("bug"),
        List.of(new ReviewResponse.FileSummary("src/main/A.java", "Computes the fee.")),
        "flowchart TD\n  A --> B",
        List.of("G1"));
  }
}
