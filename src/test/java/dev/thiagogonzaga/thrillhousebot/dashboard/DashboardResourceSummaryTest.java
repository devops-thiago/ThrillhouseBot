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
package dev.thiagogonzaga.thrillhousebot.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import dev.thiagogonzaga.thrillhousebot.review.DegradationReason;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DashboardResourceSummaryTest {

  @Test
  void nullSafeCountShouldDefaultNullToZero() {
    assertEquals(0L, DashboardResource.nullSafeCount(null));
  }

  @Test
  void nullSafeCountShouldReturnValueWhenPresent() {
    assertEquals(42L, DashboardResource.nullSafeCount(42L));
  }

  @Test
  void extractTotalCostShouldReturnZeroForNullRow() {
    assertEquals(0.0, DashboardResource.extractTotalCost(null, "totalCost"));
  }

  @Test
  void extractTotalCostShouldReadNumericValue() {
    assertEquals(
        0.05, DashboardResource.extractTotalCost(Map.of("totalCost", 0.05), "totalCost"), 1e-9);
  }

  @Test
  void extractTotalCostShouldReturnZeroForMissingOrNonNumericValue() {
    assertEquals(0.0, DashboardResource.extractTotalCost(Map.of(), "totalCost"));
    assertEquals(0.0, DashboardResource.extractTotalCost(Map.of("totalCost", "n/a"), "totalCost"));
  }

  @Test
  void extractTopModelShouldDefaultWhenMissingOrBlank() {
    assertEquals("N/A", DashboardResource.extractTopModel(null));
    assertEquals("N/A", DashboardResource.extractTopModel(Map.of()));
    var nullModelRow = new HashMap<String, Object>();
    nullModelRow.put("model", null);
    assertEquals("N/A", DashboardResource.extractTopModel(nullModelRow));
    assertEquals("N/A", DashboardResource.extractTopModel(Map.of("model", "  ")));
  }

  @Test
  void extractTopModelShouldReturnModelName() {
    assertEquals(
        "deepseek-chat", DashboardResource.extractTopModel(Map.of("model", "deepseek-chat")));
  }

  @Test
  void toSessionDetailShouldIncludeAiResponseJson() {
    var session = new ReviewSession();
    session.id = 7L;
    session.setRepository("owner/repo");
    session.setPrNumber(1);
    session.setPrTitle("Test");
    session.setCommitSha("abc");
    session.setTimestamp(Instant.parse("2025-06-01T12:00:00Z"));
    session.setStatus(ReviewSession.STATUS_FAILED);
    session.setErrorMessage("422");
    session.setAiResponseJson("{\"findings\":[]}");

    var detail = DashboardResource.toSessionDetail(session);

    assertEquals(7L, detail.get("id"));
    assertEquals("422", detail.get("errorMessage"));
    assertEquals("{\"findings\":[]}", detail.get("aiResponseJson"));
    assertEquals("https://github.com/owner/repo/pull/1", detail.get("pullRequestUrl"));
  }

  @Test
  void toSessionDetailShouldExposeTheMissingPricingFlag() {
    var session = new ReviewSession();
    session.id = 8L;
    session.setPricingMissing(true);

    var detail = DashboardResource.toSessionDetail(session);

    assertEquals(true, detail.get("pricingMissing"));
    assertEquals(0.0, detail.get("cost"));
  }

  @Test
  void toSessionDetailShouldExposeTheFailedModelCallCount() {
    // #1417: a retried call is recorded as a count, not as an error on a completed session.
    var session = new ReviewSession();
    session.id = 9L;
    session.setStatus(ReviewSession.STATUS_COMPLETED);
    session.setFailedModelCalls(2);

    var detail = DashboardResource.toSessionDetail(session);

    assertEquals(2, detail.get("failedModelCalls"));
    assertNull(detail.get("errorMessage"));
  }

  @Test
  void toSessionDetailTellsARerunFromAFirstReview() {
    var session = new ReviewSession();
    session.id = 10L;
    session.setStartedBy(ReviewStart.RESTART);

    assertEquals("restart", DashboardResource.toSessionDetail(session).get("startedBy"));
  }

  @Test
  void toSessionDetailShouldExposeFailureCategoryAndDegradedReasons() {
    var session = new ReviewSession();
    session.id = 10L;
    session.setStatus(ReviewSession.STATUS_COMPLETED_DEGRADED);
    session.setFailureCategory(FailureCategory.PROVIDER_UNAVAILABLE);
    session.setDegradedReasons(
        List.of(DegradationReason.VERIFIER_FAILED_OPEN, DegradationReason.SUMMARY_DEGRADED));

    var detail = DashboardResource.toSessionDetail(session);

    assertEquals("provider_unavailable", detail.get("failureCategory"));
    assertEquals(
        List.of("verifier_failed_open", "summary_degraded"), detail.get("degradedReasons"));
  }

  @Test
  void extractStatusCountsAggregatesRowsAndHandlesNullStatus() {
    var nullStatusRow = new HashMap<String, Object>();
    nullStatusRow.put("status", null);
    nullStatusRow.put("cnt", 2L);
    var nullCountRow = new HashMap<String, Object>();
    nullCountRow.put("status", ReviewSession.STATUS_SKIPPED);
    nullCountRow.put("cnt", null);

    var counts =
        DashboardResource.extractStatusCounts(
            List.of(
                Map.of("status", ReviewSession.STATUS_COMPLETED, "cnt", 3L),
                Map.of("status", ReviewSession.STATUS_COMPLETED_DEGRADED, "cnt", 1L),
                Map.of("status", ReviewSession.STATUS_FAILED, "cnt", 4L),
                nullStatusRow,
                nullCountRow));

    assertEquals(10L, counts.total());
    assertEquals(3L, counts.count(ReviewSession.STATUS_COMPLETED));
    assertEquals(1L, counts.count(ReviewSession.STATUS_COMPLETED_DEGRADED));
    assertEquals(4L, counts.count(ReviewSession.STATUS_FAILED));
    assertEquals(0L, counts.count(ReviewSession.STATUS_SUPERSEDED));
  }
}
