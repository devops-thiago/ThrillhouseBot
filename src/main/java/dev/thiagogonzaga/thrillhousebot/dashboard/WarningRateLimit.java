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

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Lets a repeated warning through once per interval, however many times the condition fires, so one
 * outage does not flood the log. The dashboard session code's outage warnings go through one of
 * these: the session store's, those of the REST paths that call it (the logout failure and the 503
 * mapper), and the WebSocket endpoint's handshake-backlog and access-refresh warnings, each built
 * on its owner's clock so tests can drive it. The clock is monotonic ({@code System.nanoTime()}
 * style), so a backward wall-clock step cannot silence warnings.
 */
final class WarningRateLimit {

  /** The value {@link #last} holds before the first allowed call: never logged. */
  private static final long NEVER = -1;

  private final Duration interval;
  private final LongSupplier nanoClock;
  private final AtomicLong last = new AtomicLong(NEVER);

  WarningRateLimit(Duration interval, LongSupplier nanoClock) {
    this.interval = interval;
    this.nanoClock = nanoClock;
  }

  /** Whether this call is far enough from the last allowed one to log. */
  boolean allow() {
    var now = nanoClock.getAsLong();
    var intervalNanos = interval.toNanos();
    var prev = last.getAndUpdate(p -> p == NEVER || now - p >= intervalNanos ? now : p);
    return prev == NEVER || now - prev >= intervalNanos;
  }
}
