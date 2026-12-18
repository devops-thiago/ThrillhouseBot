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
package dev.thiagogonzaga.thrillhousebot.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import dev.thiagogonzaga.thrillhousebot.review.DegradationReason;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReviewOutcomeMetricsTest {

  private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("outcome");
  private static final AttributeKey<String> CATEGORY = AttributeKey.stringKey("category");
  private static final AttributeKey<String> REASON = AttributeKey.stringKey("reason");

  private InMemoryMetricReader reader;
  private SdkMeterProvider meterProvider;
  private ReviewOutcomeMetrics metrics;

  @BeforeEach
  void setUp() {
    reader = InMemoryMetricReader.create();
    meterProvider = SdkMeterProvider.builder().registerMetricReader(reader).build();
    var sdk = OpenTelemetrySdk.builder().setMeterProvider(meterProvider).build();
    metrics = new ReviewOutcomeMetrics(sdk);
  }

  @AfterEach
  void tearDown() {
    meterProvider.close();
  }

  @Test
  void recordsAllTerminalOutcomesWithBoundedCategoryAttributes() {
    metrics.recordCompleted();
    metrics.recordCompletedDegraded(
        Arrays.asList(
            DegradationReason.VERIFIER_FAILED_OPEN,
            DegradationReason.VERIFIER_FAILED_OPEN,
            DegradationReason.SUMMARY_DEGRADED,
            null));
    metrics.recordCompletedDegraded(null);
    metrics.recordCompletedDegraded(List.of());
    metrics.recordFailed(FailureCategory.PROVIDER_KEY_REJECTED);
    metrics.recordFailed(FailureCategory.INTERRUPTED_SHUTDOWN, 2);
    metrics.recordFailed(null);
    metrics.recordFailed(FailureCategory.INTERNAL, 0);
    metrics.recordSuperseded();
    metrics.recordSkipped(FailureCategory.BUDGET_SKIPPED);
    metrics.recordSkipped(null);

    var collected = reader.collectAllMetrics();

    assertEquals(1L, pointValue(collected, "thrillhouse.reviews.total", "completed", null));
    assertEquals(
        3L, pointValue(collected, "thrillhouse.reviews.total", "completed_degraded", null));
    assertEquals(
        1L, pointValue(collected, "thrillhouse.reviews.total", "failed", "provider_key_rejected"));
    assertEquals(
        2L, pointValue(collected, "thrillhouse.reviews.total", "failed", "interrupted_shutdown"));
    assertEquals(1L, pointValue(collected, "thrillhouse.reviews.total", "failed", "internal"));
    assertEquals(
        1L, pointValue(collected, "thrillhouse.reviews.total", "superseded", "superseded"));
    assertEquals(
        1L, pointValue(collected, "thrillhouse.reviews.total", "skipped", "budget_skipped"));
    assertEquals(1L, pointValue(collected, "thrillhouse.reviews.total", "skipped", null));

    assertEquals(
        1L, reasonValue(collected, "thrillhouse.review.degradations", "verifier_failed_open"));
    assertEquals(1L, reasonValue(collected, "thrillhouse.review.degradations", "summary_degraded"));
  }

  private static long pointValue(
      java.util.Collection<MetricData> metrics,
      String metricName,
      String outcome,
      String category) {
    return metrics.stream()
        .filter(m -> m.getName().equals(metricName))
        .flatMap(m -> m.getLongSumData().getPoints().stream())
        .filter(p -> outcome.equals(p.getAttributes().get(OUTCOME)))
        .filter(
            p ->
                category == null
                    ? p.getAttributes().get(CATEGORY) == null
                    : category.equals(p.getAttributes().get(CATEGORY)))
        .mapToLong(LongPointData::getValue)
        .sum();
  }

  private static long reasonValue(
      java.util.Collection<MetricData> metrics, String metricName, String reason) {
    return metrics.stream()
        .filter(m -> m.getName().equals(metricName))
        .flatMap(m -> m.getLongSumData().getPoints().stream())
        .filter(p -> reason.equals(p.getAttributes().get(REASON)))
        .mapToLong(LongPointData::getValue)
        .sum();
  }
}
