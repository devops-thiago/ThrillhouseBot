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

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for {@link CheckFailOn} (#1540). */
class CheckFailOnTest {

  private static Finding finding(RiskLevel risk) {
    return new Finding(risk, Confidence.HIGH, "a.java", 1, "t", "d", null, null);
  }

  private static ReviewResult result(
      ReviewState state,
      List<Finding> findings,
      List<Finding> openPrevious,
      List<ReviewResult.PreviousFindingStatus> statuses) {
    return result(state, findings, openPrevious, statuses, CheckFailOn.BLOCKING);
  }

  private static ReviewResult result(
      ReviewState state,
      List<Finding> findings,
      List<Finding> openPrevious,
      List<ReviewResult.PreviousFindingStatus> statuses,
      CheckFailOn checkFailOn) {
    return ReviewResult.builder(
            findings,
            new ReviewResult.Verdict(
                state,
                false,
                new ReviewResult.CheckRunSettings(checkFailOn, BlockingStrictness.BALANCED)))
        .previousStatuses(statuses)
        .openPreviousFindings(openPrevious)
        .build();
  }

  /** Whether {@code result} fails the check under {@code mode}, at the result's own strictness. */
  private static boolean failsCheck(CheckFailOn mode, ReviewResult result) {
    return mode.failsCheck(result, result.checkRunSettings().blockingStrictness());
  }

  @ParameterizedTest
  @CsvSource({
    "blocking, BLOCKING",
    " BLOCKING , BLOCKING",
    "medium, MEDIUM",
    " Medium , MEDIUM",
    "any, ANY",
    " ANY , ANY"
  })
  void fromStringParsesAllowedModesCaseInsensitively(String raw, CheckFailOn expected) {
    assertEquals(Optional.of(expected), CheckFailOn.fromString(raw));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"   ", "high", "low", "strict", "none"})
  void fromStringRejectsMissingAndUnknownValues(String raw) {
    assertEquals(Optional.empty(), CheckFailOn.fromString(raw));
  }

  @Test
  void allowedListMatchesDocumentedOrder() {
    assertEquals(CheckFailOn.ALLOWED, List.of("blocking", "medium", "any"));
  }

  @Test
  void normalizeTrimsAndLowercases() {
    assertEquals("blocking", CheckFailOn.normalize("  BLOCKING  "));
  }

  @ParameterizedTest
  @EnumSource(CheckFailOn.class)
  void nullResultNeverFailsAndRequestChangesAlwaysFails(CheckFailOn mode) {
    assertFalse(mode.failsCheck(null, BlockingStrictness.BALANCED));
    assertTrue(
        failsCheck(mode, result(ReviewState.REQUEST_CHANGES, List.of(), List.of(), List.of())));
  }

  @ParameterizedTest
  @EnumSource(CheckFailOn.class)
  void cleanAndCiHeldReviewsNeverFailUnderAnyMode(CheckFailOn mode) {
    assertFalse(failsCheck(mode, result(ReviewState.APPROVE, List.of(), List.of(), List.of())));
    var ciHeld =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .offendingCiChecks(
                List.of(new ReviewResult.CiCheck("build", "check_run", "in_progress", null)))
            .build();
    assertTrue(ciHeld.heldOnCiOnly());
    assertFalse(failsCheck(mode, ciHeld));
  }

  @ParameterizedTest
  @CsvSource({
    "BLOCKING, CRITICAL, false",
    "BLOCKING, HIGH, false",
    "BLOCKING, MEDIUM, false",
    "BLOCKING, LOW, false",
    "MEDIUM, CRITICAL, true",
    "MEDIUM, HIGH, true",
    "MEDIUM, MEDIUM, true",
    "MEDIUM, LOW, false",
    "ANY, CRITICAL, true",
    "ANY, HIGH, true",
    "ANY, MEDIUM, true",
    "ANY, LOW, true"
  })
  void newFindingOnCommentReviewFollowsThreshold(
      CheckFailOn mode, RiskLevel risk, boolean expectedFailure) {
    var r = result(ReviewState.COMMENT, List.of(finding(risk)), List.of(), List.of());
    assertEquals(expectedFailure, failsCheck(mode, r));
  }

  @ParameterizedTest
  @CsvSource({
    "BLOCKING, CRITICAL, false",
    "BLOCKING, MEDIUM, false",
    "BLOCKING, LOW, false",
    "MEDIUM, CRITICAL, true",
    "MEDIUM, HIGH, true",
    "MEDIUM, MEDIUM, true",
    "MEDIUM, LOW, false",
    "ANY, CRITICAL, true",
    "ANY, HIGH, true",
    "ANY, MEDIUM, true",
    "ANY, LOW, true"
  })
  void earlierOpenFindingCountsTheSameAsANewOne(
      CheckFailOn mode, RiskLevel risk, boolean expectedFailure) {
    var r = result(ReviewState.COMMENT, List.of(), List.of(finding(risk)), List.of());
    assertEquals(expectedFailure, failsCheck(mode, r));
  }

  @Test
  void unknownRiskFailsMediumModeConservatively() {
    var withNullRisk =
        result(
            ReviewState.COMMENT, List.of(finding(null)), List.of(), List.of(), CheckFailOn.MEDIUM);
    assertEquals("failure", withNullRisk.checkRunConclusion());
    assertTrue(failsCheck(CheckFailOn.ANY, withNullRisk));

    var withNullPreviousRisk =
        result(
            ReviewState.COMMENT, List.of(), List.of(finding(null)), List.of(), CheckFailOn.MEDIUM);
    assertEquals("failure", withNullPreviousRisk.checkRunConclusion());
    assertTrue(failsCheck(CheckFailOn.ANY, withNullPreviousRisk));

    var nullEntry = result(ReviewState.COMMENT, List.of(), List.of(), List.of());
    assertFalse(failsCheck(CheckFailOn.MEDIUM, nullEntry));
    assertFalse(failsCheck(CheckFailOn.ANY, nullEntry));
    assertFalse(failsCheck(CheckFailOn.BLOCKING, nullEntry));
  }

  @Test
  void mediumModeUsesTheWeightedGradeWhenAnEarlierFindingIsReRaised() {
    var earlier =
        new Finding(RiskLevel.MEDIUM, Confidence.LOW, "a.java", 1, "t", "old", null, null);
    var raised = new Finding(RiskLevel.LOW, Confidence.HIGH, "a.java", 1, "t", "new", null, null);
    var result =
        result(
            ReviewState.COMMENT, List.of(raised), List.of(earlier), List.of(), CheckFailOn.MEDIUM);

    assertEquals("neutral", result.checkRunConclusion());
    assertTrue(
        VerdictBuilder.checkTitleForResult(result, BlockingStrictness.BALANCED)
            .contains("failure threshold: MEDIUM or higher"));
  }

  @Test
  void anyModeNamesItsThresholdInTheCheckTitle() {
    var result =
        result(
            ReviewState.COMMENT,
            List.of(finding(RiskLevel.LOW)),
            List.of(),
            List.of(),
            CheckFailOn.ANY);

    assertTrue(
        VerdictBuilder.checkTitleForResult(result, BlockingStrictness.BALANCED)
            .contains("failure threshold: any open finding"));
  }

  @Test
  void statusOnlyUnresolvedPreviousFindingFailsAnyMode() {
    var medium =
        result(
            ReviewState.COMMENT,
            List.of(),
            List.of(),
            List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still open")),
            CheckFailOn.MEDIUM);
    assertEquals("failure", medium.checkRunConclusion());

    var any =
        result(
            ReviewState.COMMENT,
            List.of(),
            List.of(),
            List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still open")),
            CheckFailOn.ANY);
    assertEquals("failure", any.checkRunConclusion());

    var blocking =
        result(
            ReviewState.COMMENT,
            List.of(),
            List.of(),
            List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still open")));
    assertEquals("neutral", blocking.checkRunConclusion());
  }
}
