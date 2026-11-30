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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Collections;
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
    return new ReviewResult(
        findings,
        0,
        0,
        0,
        0,
        null,
        state,
        false,
        "",
        statuses,
        List.of(),
        0,
        false,
        true,
        ReviewResult.TruncationDetail.EMPTY,
        0,
        openPrevious,
        false,
        CheckFailOn.BLOCKING);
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
    assertFalse(mode.failsCheck(null));
    assertTrue(
        mode.failsCheck(result(ReviewState.REQUEST_CHANGES, List.of(), List.of(), List.of())));
  }

  @ParameterizedTest
  @EnumSource(CheckFailOn.class)
  void cleanAndCiHeldReviewsNeverFailUnderAnyMode(CheckFailOn mode) {
    assertFalse(mode.failsCheck(result(ReviewState.APPROVE, List.of(), List.of(), List.of())));
    var ciHeld =
        new ReviewResult(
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
            List.of(new ReviewResult.CiCheck("build", "check_run", "in_progress", null)),
            0);
    assertTrue(ciHeld.heldOnCiOnly());
    assertFalse(mode.failsCheck(ciHeld));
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
    assertEquals(expectedFailure, mode.failsCheck(r));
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
    assertEquals(expectedFailure, mode.failsCheck(r));
  }

  @Test
  void nullFindingOrNullRiskDoesNotFailMediumMode() {
    var mockResult = mock(ReviewResult.class);
    when(mockResult.findings()).thenReturn(Collections.singletonList(null));
    when(mockResult.openPreviousFindings()).thenReturn(List.of());
    assertFalse(CheckFailOn.MEDIUM.failsCheck(mockResult));
    assertTrue(CheckFailOn.ANY.failsCheck(mockResult));

    var mockPrevious = mock(ReviewResult.class);
    when(mockPrevious.findings()).thenReturn(List.of());
    when(mockPrevious.openPreviousFindings()).thenReturn(Collections.singletonList(null));
    assertFalse(CheckFailOn.MEDIUM.failsCheck(mockPrevious));
    assertTrue(CheckFailOn.ANY.failsCheck(mockPrevious));

    var withNullRisk = result(ReviewState.COMMENT, List.of(finding(null)), List.of(), List.of());
    assertFalse(CheckFailOn.MEDIUM.failsCheck(withNullRisk));
    assertTrue(CheckFailOn.ANY.failsCheck(withNullRisk));

    var withNullPreviousRisk =
        result(ReviewState.COMMENT, List.of(), List.of(finding(null)), List.of());
    assertFalse(CheckFailOn.MEDIUM.failsCheck(withNullPreviousRisk));
    assertTrue(CheckFailOn.ANY.failsCheck(withNullPreviousRisk));

    var nullEntry = result(ReviewState.COMMENT, List.of(), List.of(), List.of());
    assertFalse(CheckFailOn.MEDIUM.failsCheck(nullEntry));
    assertFalse(CheckFailOn.ANY.failsCheck(nullEntry));
    assertFalse(CheckFailOn.BLOCKING.failsCheck(nullEntry));
  }

  @Test
  void statusOnlyUnresolvedPreviousFindingFailsAnyMode() {
    var r =
        result(
            ReviewState.COMMENT,
            List.of(),
            List.of(),
            List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still open")));
    assertFalse(CheckFailOn.BLOCKING.failsCheck(r));
    assertFalse(CheckFailOn.MEDIUM.failsCheck(r));
    assertTrue(CheckFailOn.ANY.failsCheck(r));
  }
}
