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

import io.quarkus.logging.Log;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Deletes the expired dashboard sessions and WebSocket tickets (#23) at startup and then every
 * {@link #INTERVAL}, at most {@link #BATCH} rows per transaction and {@link #MAX_BATCHES}
 * transactions per table, so up to twice that many per run; one run stays short however far behind
 * it is and the tables stay bounded by the sessions of one TTL window. A failed run is logged and
 * the next one carries on.
 */
@ApplicationScoped
public class DashboardSessionPurge {

  /** How often the purge runs. */
  static final Duration INTERVAL = Duration.ofMinutes(15);

  /** Rows deleted per transaction. */
  static final int BATCH = 500;

  /** Transactions per run. */
  static final int MAX_BATCHES = 20;

  private final DashboardSessionRepository sessions;
  private final DashboardSocketTicketRepository tickets;
  private final Vertx vertx;
  private final Supplier<Instant> clock;
  private final Executor purger;
  private final AtomicBoolean running = new AtomicBoolean();
  private volatile long timerId = -1;

  @Inject
  public DashboardSessionPurge(
      DashboardSessionRepository sessions, DashboardSocketTicketRepository tickets, Vertx vertx) {
    this(
        sessions,
        tickets,
        vertx,
        Instant::now,
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("dashboard-session-purge-", 0).factory()));
  }

  /** Visible for tests: a controllable clock, and where the purge runs. */
  DashboardSessionPurge(
      DashboardSessionRepository sessions,
      DashboardSocketTicketRepository tickets,
      Vertx vertx,
      Supplier<Instant> clock,
      Executor purger) {
    this.sessions = sessions;
    this.tickets = tickets;
    this.vertx = vertx;
    this.clock = clock;
    this.purger = purger;
  }

  void onStart(@Observes StartupEvent event) {
    timerId = vertx.setPeriodic(INTERVAL.toMillis(), id -> schedule());
    schedule();
  }

  void onStop(@Observes ShutdownEvent event) {
    if (timerId >= 0) {
      vertx.cancelTimer(timerId);
    }
    if (purger instanceof ExecutorService service) {
      service.shutdownNow();
    }
  }

  /**
   * Runs the purge off the event loop, where the timer fires; skipped while one is running. An
   * {@link Error} out of the executor propagates, and the flag is released so the next tick runs
   * again (the same guard as {@code DashboardSessionStore.scheduleReconfirm}).
   */
  void schedule() {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    var submitted = false;
    try {
      purger.execute(
          () -> {
            try {
              purge();
            } finally {
              running.set(false);
            }
          });
      submitted = true;
    } catch (RuntimeException e) {
      Log.warnf(
          "Could not schedule the dashboard session purge: %s",
          DashboardSessionStoreExceptionMapper.causeChain(e));
      Log.debug("Could not schedule the dashboard session purge", e);
    } finally {
      if (!submitted) {
        running.set(false);
      }
    }
  }

  /** Whether a purge is running. Visible for tests. */
  boolean running() {
    return running.get();
  }

  /**
   * Deletes expired rows of both tables, a batch at a time, until a batch comes back short or the
   * run's batches are used up.
   *
   * @return how many rows it deleted
   */
  int purge() {
    var now = clock.get();
    var total = 0;
    // One table's failure does not skip the other's purge.
    total += purgeTable("session", sessions::purgeExpired, now);
    total += purgeTable("ticket", tickets::purgeExpired, now);
    if (total > 0) {
      Log.infof("Deleted %d expired dashboard session row(s)", total);
    }
    return total;
  }

  /** One table's bounded delete. */
  private interface PurgeBatch {
    int purge(Instant now, int limit);
  }

  private static int purgeTable(String name, PurgeBatch purge, Instant now) {
    var total = 0;
    try {
      for (var batch = 0; batch < MAX_BATCHES; batch++) {
        var deleted = purge.purge(now, BATCH);
        total += deleted;
        if (deleted < BATCH) {
          break;
        }
      }
    } catch (RuntimeException e) {
      Log.warnf(
          "The dashboard session purge of %s rows failed: %s",
          name, DashboardSessionStoreExceptionMapper.causeChain(e));
      Log.debugf(e, "The dashboard session purge of %s rows failed", name);
    }
    Log.debugf("Deleted %d expired dashboard %s row(s)", total, name);
    return total;
  }
}
