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
package dev.thiagogonzaga.thrillhousebot;

import io.vertx.core.Vertx;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Runs a periodic purge: once at startup and then every interval on a Vert.x timer, each run handed
 * off the event loop the timer fires on, and a tick skipped while a run is still going. The purges
 * of the dashboard login tables and of the webhook delivery ids share it.
 */
public final class PurgeTimer {

  private final Vertx vertx;
  private final Duration interval;
  private final Executor purger;
  private final Runnable purge;
  private final Consumer<RuntimeException> refused;
  private final AtomicBoolean running = new AtomicBoolean();
  private volatile long timerId = -1;

  /**
   * @param purger where each run executes
   * @param purge one run
   * @param refused told when {@code purger} refuses a run, so the owner logs it under its own name
   */
  public PurgeTimer(
      Vertx vertx,
      Duration interval,
      Executor purger,
      Runnable purge,
      Consumer<RuntimeException> refused) {
    this.vertx = vertx;
    this.interval = interval;
    this.purger = purger;
    this.purge = purge;
    this.refused = refused;
  }

  /** An executor running each purge on a new virtual thread named {@code prefix} and a number. */
  public static Executor virtualThreads(String prefix) {
    return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name(prefix, 0).factory());
  }

  /** Starts the timer and runs the first purge now. */
  public void start() {
    timerId = vertx.setPeriodic(interval.toMillis(), id -> schedule());
    schedule();
  }

  /** Cancels the timer, and shuts the executor down when it is one this timer may stop. */
  public void stop() {
    if (timerId >= 0) {
      vertx.cancelTimer(timerId);
    }
    if (purger instanceof ExecutorService service) {
      service.shutdownNow();
    }
  }

  /**
   * Hands one run to the executor; skipped while one is running. A refusal goes to the owner's
   * handler; an {@link Error} out of the executor propagates. Either way the flag is released, so
   * the next tick runs again.
   */
  public void schedule() {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    var submitted = false;
    try {
      purger.execute(
          () -> {
            try {
              purge.run();
            } finally {
              running.set(false);
            }
          });
      submitted = true;
    } catch (RuntimeException e) {
      refused.accept(e);
    } finally {
      if (!submitted) {
        running.set(false);
      }
    }
  }

  /** Whether a run is going. */
  public boolean running() {
    return running.get();
  }
}
