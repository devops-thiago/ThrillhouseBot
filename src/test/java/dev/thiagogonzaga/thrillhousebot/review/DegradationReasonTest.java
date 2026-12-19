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

import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import java.util.List;
import org.junit.jupiter.api.Test;

class DegradationReasonTest {

  @Test
  void emptyOrNullTruncationProducesNoDegradationReasons() {
    assertEquals(List.of(), DegradationReason.of(null));
    assertEquals(List.of(), DegradationReason.of(ReviewResult.TruncationDetail.EMPTY));

    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE)).build();
    assertFalse(clean.isDegraded());
    assertEquals(List.of(), clean.degradedReasons());
    assertEquals(ReviewTerminalOutcome.COMPLETED, clean.terminalOutcome());
    assertTrue(ReviewTerminalOutcome.COMPLETED.isCompleted());
  }

  @Test
  void extractsEachIndividualDegradationReason() {
    assertEquals(
        List.of(DegradationReason.VERIFIER_FAILED_OPEN),
        DegradationReason.of(
            ReviewResult.TruncationDetail.builder()
                .verification(new VerificationCoverage(2, 0))
                .build()));
    assertEquals(
        List.of(DegradationReason.SUMMARY_DEGRADED),
        DegradationReason.of(
            ReviewResult.TruncationDetail.builder()
                .summaryDegradation(SummaryDegradation.SUMMARY_FAILED)
                .build()));
    assertEquals(
        List.of(DegradationReason.TOKEN_SPEND_CEILING),
        DegradationReason.of(
            ReviewResult.TruncationDetail.builder()
                .spendCeilingSkippedFileNames(List.of("a.java"))
                .build()));
    assertEquals(
        List.of(DegradationReason.RESPONSE_TRUNCATED),
        DegradationReason.of(
            ReviewResult.TruncationDetail.builder()
                .responseCutFileNames(List.of("b.java"))
                .build()));
    assertEquals(
        List.of(DegradationReason.BATCH_CALL_FAILED),
        DegradationReason.of(
            ReviewResult.TruncationDetail.builder()
                .callFailedFileNames(List.of("c.java"))
                .build()));
  }

  @Test
  void combinesMultipleReasonsInCanonicalOrderAndMarksResultDegraded() {
    var detail =
        ReviewResult.TruncationDetail.builder()
            .callFailedFileNames(List.of("c.java"))
            .responseCutFileNames(List.of("b.java"))
            .spendCeilingSkippedFileNames(List.of("a.java"))
            .summaryDegradation(SummaryDegradation.SKIPPED_AT_CEILING)
            .verification(new VerificationCoverage(4, 2))
            .build();
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .truncation(detail)
            .build();

    assertTrue(result.isDegraded());
    assertEquals(ReviewTerminalOutcome.COMPLETED_DEGRADED, result.terminalOutcome());
    assertTrue(ReviewTerminalOutcome.COMPLETED_DEGRADED.isCompleted());
    assertEquals(
        List.of(
            DegradationReason.VERIFIER_FAILED_OPEN,
            DegradationReason.SUMMARY_DEGRADED,
            DegradationReason.TOKEN_SPEND_CEILING,
            DegradationReason.RESPONSE_TRUNCATED,
            DegradationReason.BATCH_CALL_FAILED),
        result.degradedReasons());
    assertEquals("verifier_failed_open", DegradationReason.VERIFIER_FAILED_OPEN.wireName());
    assertEquals("completed_degraded", ReviewTerminalOutcome.COMPLETED_DEGRADED.wireName());
    assertFalse(ReviewTerminalOutcome.FAILED.isCompleted());
    assertFalse(ReviewTerminalOutcome.SUPERSEDED.isCompleted());
    assertFalse(ReviewTerminalOutcome.SKIPPED.isCompleted());
  }

  @Test
  void classifiesMovedHeadStaleReviewExceptionAsSupersededAndUnreadableHeadAsInternal() {
    assertEquals(
        FailureCategory.SUPERSEDED,
        FailureCategory.of(new ReviewContextLoader.StaleReviewException("aaaa", "bbbb")));
    assertEquals(
        FailureCategory.SUPERSEDED,
        FailureCategory.of(
            new RuntimeException(new ReviewContextLoader.StaleReviewException("aaaa", "bbbb"))));
    assertEquals(
        FailureCategory.INTERNAL,
        FailureCategory.of(new ReviewContextLoader.StaleReviewException("aaaa", null)));
  }
}
