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

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Stable terminal outcome of a review run, shared across the session row, {@code
 * thrillhouse.reviews.total}, and the outgoing webhook payload (#1372).
 */
@RegisterForReflection
public enum ReviewTerminalOutcome {
  /** Review completed and posted cleanly with no degradation. */
  COMPLETED("completed"),
  /**
   * Review posted its verdict and findings, but with one or more disclosed degradations ({@link
   * DegradationReason}).
   */
  COMPLETED_DEGRADED("completed_degraded"),
  /** Review failed before posting a verdict. */
  FAILED("failed"),
  /** Review was abandoned because a newer PR head superseded it. */
  SUPERSEDED("superseded"),
  /** Review was skipped before posting due to a budget/rate limit or label gate. */
  SKIPPED("skipped");

  private final String wireName;

  ReviewTerminalOutcome(String wireName) {
    this.wireName = wireName;
  }

  /** Stable lowercase wire identifier used on session status, metrics, and notifications. */
  public String wireName() {
    return wireName;
  }

  /** Whether the review completed and posted its verdict ({@code completed} or degraded). */
  public boolean isCompleted() {
    return this == COMPLETED || this == COMPLETED_DEGRADED;
  }
}
