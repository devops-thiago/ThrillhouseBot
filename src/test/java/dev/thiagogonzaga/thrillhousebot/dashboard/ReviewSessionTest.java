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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import dev.thiagogonzaga.thrillhousebot.review.DegradationReason;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewSessionTest {

  @Test
  void elapsedIsTheTimeSinceTheSessionStarted() {
    var session = new ReviewSession();
    session.setTimestamp(Instant.now().minusSeconds(5));

    var elapsed = session.elapsedMs();

    assertTrue(elapsed >= 5_000L && elapsed < 60_000L, "elapsed " + elapsed);
  }

  @Test
  void elapsedIsZeroWithoutAStartOrForAStartInTheFuture() {
    assertEquals(0L, new ReviewSession().elapsedMs());
    var skewed = new ReviewSession();
    skewed.setTimestamp(Instant.now().plusSeconds(60));
    assertEquals(0L, skewed.elapsedMs());
  }

  @Test
  void failureCategoryAndDegradedReasonsRoundTripAndClearCleanly() {
    var session = new ReviewSession();
    assertEquals(List.of(), session.getDegradedReasons());

    session.setFailureCategory(FailureCategory.PROVIDER_UNAVAILABLE);
    assertEquals("provider_unavailable", session.getFailureCategory());
    session.setFailureCategory((FailureCategory) null);
    assertEquals(null, session.getFailureCategory());

    session.setDegradedReasons(
        List.of(DegradationReason.VERIFIER_FAILED_OPEN, DegradationReason.SUMMARY_DEGRADED));
    assertEquals("verifier_failed_open,summary_degraded", session.getDegradedReasonsRaw());
    assertEquals(List.of("verifier_failed_open", "summary_degraded"), session.getDegradedReasons());

    session.setDegradedReasonsRaw(" verifier_failed_open , , summary_degraded ");
    assertEquals(List.of("verifier_failed_open", "summary_degraded"), session.getDegradedReasons());

    session.setDegradedReasons(List.of());
    assertEquals(null, session.getDegradedReasonsRaw());
    assertEquals(List.of(), session.getDegradedReasons());

    session.setDegradedReasonsRaw("  ");
    assertEquals(List.of(), session.getDegradedReasons());
    session.setDegradedReasons(null);
    assertEquals(List.of(), session.getDegradedReasons());
  }
}
