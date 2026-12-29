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

import dev.thiagogonzaga.thrillhousebot.PurgeTimer;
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
  private final Supplier<Instant> clock;
  private final PurgeTimer timer;

  @Inject
  public DashboardSessionPurge(
      DashboardSessionRepository sessions, DashboardSocketTicketRepository tickets, Vertx vertx) {
    this(
        sessions,
        tickets,
        vertx,
        Instant::now,
        PurgeTimer.virtualThreads("dashboard-session-purge-"));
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
    this.clock = clock;
    this.timer =
        new PurgeTimer(
            vertx,
            INTERVAL,
            purger,
            () -> purgeTables(sessions, tickets, clock.get()),
            DashboardSessionPurge::refused);
  }

  void onStart(@Observes StartupEvent event) {
    timer.start();
  }

  void onStop(@Observes ShutdownEvent event) {
    timer.stop();
  }

  /**
   * Runs the purge off the event loop, where the timer fires; skipped while one is running. An
   * {@link Error} out of the executor propagates, and the flag is released so the next tick runs
   * again (the same guard as {@code DashboardSessionStore.scheduleReconfirm}).
   */
  void schedule() {
    timer.schedule();
  }

  private static void refused(RuntimeException e) {
    Log.warnf(
        "Could not schedule the dashboard session purge: %s",
        DashboardSessionStoreExceptionMapper.causeChain(e));
    Log.debug("Could not schedule the dashboard session purge", e);
  }

  /** Whether a purge is running. Visible for tests. */
  boolean running() {
    return timer.running();
  }

  /**
   * Deletes expired rows of both tables, a batch at a time, until a batch comes back short or the
   * run's batches are used up.
   *
   * @return how many rows it deleted
   */
  int purge() {
    return purgeTables(sessions, tickets, clock.get());
  }

  /** The run behind {@link #purge}, static so the constructor can hand it to the timer. */
  private static int purgeTables(
      DashboardSessionRepository sessions, DashboardSocketTicketRepository tickets, Instant now) {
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
