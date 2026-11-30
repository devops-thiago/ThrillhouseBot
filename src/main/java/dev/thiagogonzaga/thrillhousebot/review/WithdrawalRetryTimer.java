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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.config.ReviewExecutor;
import io.quarkus.logging.Log;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Brings the approval withdrawals that did not conclude back to {@link ReviewDispatcher} when they
 * are due ({@link WithdrawalRetries}). It mirrors {@link DeferredReviewRelease} on purpose, a
 * second periodic timer of the same shape and at the same pace: one timer serves every pull
 * request, and the work runs off the event loop, one pass at a time. The two stay separate, each
 * with its own "a pass is running" mark: under one mark a pass of held reviews that hangs (it reads
 * the pause from the database for every due request) would keep every approval withdrawal from
 * being run again, and the other way round.
 */
@ApplicationScoped
public class WithdrawalRetryTimer {

  private final ReviewDispatcher dispatcher;
  private final Vertx vertx;
  private final ExecutorService executor;
  private final AtomicBoolean running = new AtomicBoolean();
  private volatile long timerId = -1;

  @Inject
  public WithdrawalRetryTimer(
      ReviewDispatcher dispatcher, Vertx vertx, @ReviewExecutor ExecutorService executor) {
    this.dispatcher = dispatcher;
    this.vertx = vertx;
    this.executor = executor;
  }

  void onStart(@Observes StartupEvent event) {
    timerId = vertx.setPeriodic(DeferredReviewRelease.TICK.toMillis(), id -> schedule());
  }

  void onStop(@Observes ShutdownEvent event) {
    if (timerId >= 0) {
      vertx.cancelTimer(timerId);
    }
  }

  /** Runs one pass off the event loop; skipped while one runs, and when nothing waits. */
  void schedule() {
    if (!dispatcher.hasWithdrawalsWaiting() || !running.compareAndSet(false, true)) {
      return;
    }
    try {
      executor.execute(
          () -> {
            try {
              dispatcher.retryDueWithdrawals();
            } finally {
              running.set(false);
            }
          });
    } catch (RuntimeException e) {
      // The executor refuses work while it shuts down; nothing is run again then.
      running.set(false);
      Log.debugf("Could not run the due approval withdrawals: %s", LogSafe.oneLine(e.toString()));
    }
  }
}
