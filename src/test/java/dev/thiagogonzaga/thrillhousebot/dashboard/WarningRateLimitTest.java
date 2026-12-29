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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** A repeated warning goes through once per interval, on the owner's monotonic clock. */
class WarningRateLimitTest {

  private static final long SECOND = 1_000_000_000L;

  private final AtomicLong nanos = new AtomicLong(SECOND);
  private final WarningRateLimit limit = new WarningRateLimit(Duration.ofSeconds(30), nanos::get);

  @Test
  void theFirstCallIsAllowed() {
    assertTrue(limit.allow());
  }

  @Test
  void aCallWithinTheIntervalIsSuppressed() {
    assertTrue(limit.allow());
    nanos.addAndGet(10 * SECOND);
    assertFalse(limit.allow());
    nanos.addAndGet(19 * SECOND);
    assertFalse(limit.allow());
  }

  @Test
  void aCallAtTheIntervalIsAllowedAgain() {
    assertTrue(limit.allow());
    nanos.addAndGet(30 * SECOND);
    assertTrue(limit.allow());
    nanos.addAndGet(SECOND);
    assertFalse(limit.allow());
  }
}
