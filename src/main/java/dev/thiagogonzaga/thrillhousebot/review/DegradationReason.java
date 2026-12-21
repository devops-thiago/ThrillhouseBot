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
import java.util.ArrayList;
import java.util.List;

/**
 * Stable reason explaining why a completed review was marked {@link
 * ReviewTerminalOutcome#COMPLETED_DEGRADED} (#1372).
 */
@RegisterForReflection
public enum DegradationReason {
  /** Second-pass finding verification failed open or covered only part of the finding set. */
  VERIFIER_FAILED_OPEN("verifier_failed_open"),
  /** The summary prose fell back to a degraded or counts-only rendering. */
  SUMMARY_DEGRADED("summary_degraded"),
  /** One or more batches were skipped because the review reached its token spend ceiling. */
  TOKEN_SPEND_CEILING("token_spend_ceiling"),
  /** One or more review responses were cut at the output length limit before finishing. */
  RESPONSE_TRUNCATED("response_truncated"),
  /** One or more batch review calls failed all attempts and had to be omitted. */
  BATCH_CALL_FAILED("batch_call_failed");

  private final String wireName;

  DegradationReason(String wireName) {
    this.wireName = wireName;
  }

  /** Stable lowercase wire identifier used on session records, metrics, and notifications. */
  public String wireName() {
    return wireName;
  }

  /**
   * Derives the distinct degradation reasons from {@code truncation} in canonical declaration
   * order. Returns an empty list when {@code truncation} is {@code null} or nothing degraded.
   */
  public static List<DegradationReason> of(ReviewResult.TruncationDetail truncation) {
    if (truncation == null) {
      return List.of();
    }
    var reasons = new ArrayList<DegradationReason>(values().length);
    if (truncation.verification().disclosed()) {
      reasons.add(VERIFIER_FAILED_OPEN);
    }
    if (truncation.summaryDegradation() != SummaryDegradation.NONE) {
      reasons.add(SUMMARY_DEGRADED);
    }
    if (!truncation.spendCeilingSkippedFileNames().isEmpty()) {
      reasons.add(TOKEN_SPEND_CEILING);
    }
    if (!truncation.responseCutFileNames().isEmpty()) {
      reasons.add(RESPONSE_TRUNCATED);
    }
    if (!truncation.callFailedFileNames().isEmpty()) {
      reasons.add(BATCH_CALL_FAILED);
    }
    return List.copyOf(reasons);
  }
}
