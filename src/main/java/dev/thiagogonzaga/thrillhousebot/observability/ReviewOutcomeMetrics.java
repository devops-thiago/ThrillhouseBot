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

import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import dev.thiagogonzaga.thrillhousebot.review.DegradationReason;
import dev.thiagogonzaga.thrillhousebot.review.ReviewTerminalOutcome;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.EnumSet;
import java.util.List;

/**
 * Counts finished PR reviews by outcome and failure category, plus degradation reasons (#1372).
 * Recorded once per review at its terminal transition, never per retried AI call, with attribute
 * values bounded strictly to the enum taxonomies.
 */
@ApplicationScoped
public class ReviewOutcomeMetrics {

  static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("outcome");
  static final AttributeKey<String> CATEGORY = AttributeKey.stringKey("category");
  static final AttributeKey<String> REASON = AttributeKey.stringKey("reason");

  private final LongCounter reviews;
  private final LongCounter degradations;

  @Inject
  public ReviewOutcomeMetrics(OpenTelemetry otel) {
    var meter = otel.getMeter("thrillhousebot");
    this.reviews =
        meter
            .counterBuilder("thrillhouse.reviews.total")
            .setDescription("Finished PR reviews by outcome and category")
            .build();
    this.degradations =
        meter
            .counterBuilder("thrillhouse.review.degradations")
            .setDescription("Degradation reasons recorded on completed_degraded PR reviews")
            .build();
  }

  public void recordCompleted() {
    reviews.add(1, Attributes.of(OUTCOME, ReviewTerminalOutcome.COMPLETED.wireName()));
  }

  /**
   * Records a {@code completed_degraded} review once on {@code thrillhouse.reviews.total} and
   * increments {@code thrillhouse.review.degradations} once per distinct degradation reason.
   */
  public void recordCompletedDegraded(List<DegradationReason> reasons) {
    reviews.add(1, Attributes.of(OUTCOME, ReviewTerminalOutcome.COMPLETED_DEGRADED.wireName()));
    if (reasons == null || reasons.isEmpty()) {
      return;
    }
    var seen = EnumSet.noneOf(DegradationReason.class);
    for (var reason : reasons) {
      if (reason != null && seen.add(reason)) {
        degradations.add(1, Attributes.of(REASON, reason.wireName()));
      }
    }
  }

  /** Records a failed review tagged with its bounded {@link FailureCategory}. */
  public void recordFailed(FailureCategory category) {
    recordFailed(category, 1);
  }

  /** Records {@code count} failed reviews tagged with {@code category}. */
  public void recordFailed(FailureCategory category, long count) {
    if (count <= 0) {
      return;
    }
    var resolved = category == null ? FailureCategory.INTERNAL : category;
    reviews.add(
        count,
        Attributes.of(
            OUTCOME, ReviewTerminalOutcome.FAILED.wireName(), CATEGORY, resolved.wireName()));
  }

  /** Records a run abandoned because a newer PR head superseded it (not a failure). */
  public void recordSuperseded() {
    reviews.add(
        1,
        Attributes.of(
            OUTCOME,
            ReviewTerminalOutcome.SUPERSEDED.wireName(),
            CATEGORY,
            FailureCategory.SUPERSEDED.wireName()));
  }

  /**
   * Records a run skipped before completion (budget/rate limit when {@code category} is {@link
   * FailureCategory#BUDGET_SKIPPED}, or other non-failure skip).
   */
  public void recordSkipped(FailureCategory category) {
    if (category != null) {
      reviews.add(
          1,
          Attributes.of(
              OUTCOME, ReviewTerminalOutcome.SKIPPED.wireName(), CATEGORY, category.wireName()));
    } else {
      reviews.add(1, Attributes.of(OUTCOME, ReviewTerminalOutcome.SKIPPED.wireName()));
    }
  }
}
