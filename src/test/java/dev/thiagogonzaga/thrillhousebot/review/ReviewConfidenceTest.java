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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ReviewConfidenceTest {

  static final ReviewConfidence UNCAPPED =
      new ReviewConfidence(ReviewConfidence.Reason.NOTHING_OPEN);

  private static final ReviewResult.CiCheck PENDING =
      new ReviewResult.CiCheck("build", "check-run", "pending", null);
  private static final ReviewResult.CiCheck FAILED =
      new ReviewResult.CiCheck("build", "check-run", "failing", "failure");

  private final PrSummaryGenerator withRibbon =
      new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryRibbon(true, false, true));
  private final PrSummaryGenerator withoutRibbon =
      new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryRibbon(false, false, true));

  @ParameterizedTest
  @CsvSource({
    "CRITICAL, 1, CRITICAL_FINDING",
    "HIGH, 2, HIGH_FINDING",
    "MEDIUM, 3, MEDIUM_FINDING",
    "LOW, 4, LOW_FINDING"
  })
  void scoresByTheWorstOpenFinding(RiskLevel risk, int score, ReviewConfidence.Reason reason) {
    var confidence = of(round(ReviewState.COMMENT, RiskLevel.LOW, risk));

    assertEquals(score, confidence.score());
    assertEquals(reason, confidence.reason());
  }

  @Test
  void givesTheFullScoreWhenNothingIsOpen() {
    var confidence = of(round(ReviewState.APPROVE));

    assertEquals(5, confidence.score());
    assertEquals(ReviewConfidence.Reason.NOTHING_OPEN, confidence.reason());
  }

  @Test
  void capsAReviewThatCoveredOnlyPartOfTheDiff() {
    var confidence = of(partial(RiskLevel.LOW));

    assertEquals(3, confidence.score());
    assertEquals(ReviewConfidence.Reason.PARTIAL_COVERAGE, confidence.reason());
  }

  @Test
  void aWorseFindingOutweighsPartialCoverage() {
    assertEquals(ReviewConfidence.Reason.HIGH_FINDING, of(partial(RiskLevel.HIGH)).reason());
  }

  @Test
  void countsAFileTheDiffDidNotCarryAsPartialCoverage() {
    var round = withCaveats(List.of(), gaps(List.of("assets/logo.png"), 1, 1), false);

    assertEquals(ReviewConfidence.Reason.PARTIAL_COVERAGE, of(round).reason());
  }

  @Test
  void capsAReviewThatCouldNotReadEarlierRounds() {
    var round = withCaveats(List.of(), ReviewResult.TruncationDetail.EMPTY, true);

    var confidence = of(round);

    assertEquals(3, confidence.score());
    assertEquals(ReviewConfidence.Reason.EARLIER_ROUNDS_UNREADABLE, confidence.reason());
  }

  @Test
  void capsAReviewWithAnUnresolvedEarlierFindingItCannotList() {
    var unresolved = new ReviewResult.PreviousFindingStatus(1, "unresolved", "still there");
    var round = withCaveats(List.of(unresolved), ReviewResult.TruncationDetail.EMPTY, false);

    var confidence = of(round);

    assertEquals(3, confidence.score());
    assertEquals(ReviewConfidence.Reason.EARLIER_FINDING_OPEN, confidence.reason());
  }

  @Test
  void capsAReviewWhoseFindingsWereNotAllVerified() {
    var round = withCaveats(List.of(), gaps(List.of(), 2, 1), false);

    var confidence = of(round);

    assertEquals(4, confidence.score());
    assertEquals(ReviewConfidence.Reason.UNVERIFIED, confidence.reason());
  }

  @ParameterizedTest
  @CsvSource({"failing, 3, CI_FAILING", "pending, 4, CI_PENDING", "unreadable, 4, CI_UNREADABLE"})
  void capsAReviewHeldOnCiAlone(String ci, int score, ReviewConfidence.Reason reason) {
    var held =
        switch (ci) {
          case "failing" -> held(List.of(PENDING, FAILED), false);
          case "pending" -> held(List.of(PENDING), false);
          default -> held(List.of(), true);
        };

    var confidence = of(held);

    assertEquals(score, confidence.score());
    assertEquals(reason, confidence.reason());
  }

  @Test
  void leavesCiOutWhenItIsNotAloneInHoldingApproval() {
    var round =
        new ReviewResult(
            findings(RiskLevel.LOW),
            0,
            0,
            0,
            1,
            null,
            ReviewState.COMMENT,
            true,
            "",
            List.of(),
            List.of(FAILED),
            0);

    assertEquals(ReviewConfidence.Reason.LOW_FINDING, of(round).reason());
  }

  @Test
  void showsTheScoreAndItsMarkerInTheRibbon() {
    var summary = generate(withRibbon, round(ReviewState.COMMENT, RiskLevel.MEDIUM));

    assertTrue(
        summary.contains(
            "Review confidence: **3/5** (a medium finding is open) "
                + "<!-- thrillhousebot:review-confidence v=1 score=3 max=5 reason=medium-finding -->"
                + "\n\n"
                + SummaryRibbon.END),
        summary);
    assertFalse(summary.contains("thrillhousebot:ci-"), summary);
  }

  @Test
  void keepsTheMarkerWhenTheRibbonIsOff() {
    var summary = generate(withoutRibbon, round(ReviewState.APPROVE));

    assertTrue(
        summary.startsWith(
            PrSummaryGenerator.SUMMARY_HEADING
                + "\n\n<!-- thrillhousebot:review-confidence v=1 score=5 max=5"
                + " reason=no-open-findings -->\n"),
        summary);
    assertFalse(summary.contains("Review confidence:"), summary);
  }

  @Test
  void saysNothingUnlessAskedTo() {
    var summary = generate(new PrSummaryGenerator(false), round(ReviewState.APPROVE));

    assertFalse(summary.contains("review-confidence"), summary);
  }

  @Test
  void rewritesTheScoreWhenAHeldApprovalIsReleased() {
    var summary = generate(withRibbon, held(List.of(PENDING), false));

    var released = CiSummarySections.refresh(summary, round(ReviewState.APPROVE), UNCAPPED);

    assertTrue(summary.contains("**4/5** (CI has not finished)"), summary);
    assertTrue(released.contains("**5/5** (no open findings)"), released);
    assertFalse(released.contains("reason=ci-pending"), released);
  }

  @Test
  void rewritesTheScoreWhenAHeldCheckFails() {
    var summary = generate(withRibbon, held(List.of(PENDING), false));

    var kept = CiSummarySections.refresh(summary, held(List.of(FAILED), false), UNCAPPED);

    assertTrue(kept.contains("**3/5** (a CI check is failing)"), kept);
  }

  @Test
  void rewritesTheBareMarkerWithoutAddingALine() {
    var summary = generate(withoutRibbon, held(List.of(PENDING), false));

    var released = CiSummarySections.refresh(summary, round(ReviewState.APPROVE), UNCAPPED);

    assertTrue(released.contains("score=5 max=5 reason=no-open-findings"), released);
    assertFalse(released.contains("Review confidence:"), released);
  }

  @Test
  void aReleasedHoldKeepsTheCapOfAFileTheReviewDidNotSee() {
    var heldRound = heldWith(gaps(List.of("assets/logo.png"), 1, 1), PENDING);
    var summary = generate(withRibbon, heldRound);

    var released = release(summary, heldRound);

    assertTrue(summary.contains("**3/5** (part of the diff was not reviewed)"), summary);
    assertTrue(released.contains("**3/5** (part of the diff was not reviewed)"), released);
  }

  @Test
  void aReleasedHoldKeepsAnUnverifiedCapThatAFailingCheckOutweighed() {
    var heldRound = heldWith(gaps(List.of(), 2, 1), FAILED);
    var summary = generate(withoutRibbon, heldRound);

    var released = release(summary, heldRound);

    assertTrue(summary.contains("score=3 max=5 reason=ci-failing"), summary);
    assertTrue(released.contains("score=4 max=5 reason=unverified-findings"), released);
  }

  private static String release(String summary, ReviewResult heldRound) {
    return CiSummarySections.refresh(
        summary, round(ReviewState.APPROVE), ReviewConfidence.apartFromCi(heldRound, heldRound));
  }

  private static ReviewResult heldWith(
      ReviewResult.TruncationDetail truncation, ReviewResult.CiCheck check) {
    return new ReviewResult(
        List.of(),
        0,
        0,
        0,
        0,
        null,
        ReviewState.COMMENT,
        true,
        "",
        List.of(),
        List.of(check),
        0,
        false,
        true,
        truncation);
  }

  private static String generate(PrSummaryGenerator generator, ReviewResult round) {
    return generator.generate(1, 5, 0, List.of(), null, round);
  }

  private static ReviewConfidence of(ReviewResult round) {
    return ReviewConfidence.of(round, round);
  }

  private static List<Finding> findings(RiskLevel... risks) {
    return Arrays.stream(risks)
        .map(risk -> new Finding(risk, "src/A.java", 1, "Bug " + risk, "desc", null, null))
        .toList();
  }

  private static ReviewResult round(ReviewState state, RiskLevel... risks) {
    return result(state, 0, risks);
  }

  private static ReviewResult partial(RiskLevel... risks) {
    return result(ReviewState.COMMENT, 2, risks);
  }

  private static ReviewResult result(ReviewState state, int omitted, RiskLevel... risks) {
    var counts = Arrays.asList(risks);
    return new ReviewResult(
        findings(risks),
        Collections.frequency(counts, RiskLevel.CRITICAL),
        Collections.frequency(counts, RiskLevel.HIGH),
        Collections.frequency(counts, RiskLevel.MEDIUM),
        Collections.frequency(counts, RiskLevel.LOW),
        null,
        state,
        true,
        "",
        List.of(),
        List.of(),
        omitted);
  }

  private static ReviewResult.TruncationDetail gaps(
      List<String> patchless, int candidates, int verified) {
    return new ReviewResult.TruncationDetail(
        List.of(),
        List.of(),
        patchless,
        List.of(),
        List.of(),
        List.of(),
        SummaryDegradation.NONE,
        new VerificationCoverage(candidates, verified));
  }

  private static ReviewResult withCaveats(
      List<ReviewResult.PreviousFindingStatus> previous,
      ReviewResult.TruncationDetail truncation,
      boolean priorRoundsUnreadable) {
    return new ReviewResult(
        List.of(),
        0,
        0,
        0,
        0,
        null,
        new ReviewResult.Verdict(
            ReviewState.COMMENT, priorRoundsUnreadable, ReviewResult.CheckRunSettings.DEFAULT),
        false,
        "",
        previous,
        List.of(),
        0,
        false,
        true,
        truncation,
        0,
        List.of());
  }

  private static ReviewResult held(List<ReviewResult.CiCheck> checks, boolean unreadable) {
    return new ReviewResult(
        List.of(),
        0,
        0,
        0,
        0,
        null,
        ReviewState.COMMENT,
        true,
        "",
        List.of(),
        checks,
        0,
        unreadable);
  }
}
