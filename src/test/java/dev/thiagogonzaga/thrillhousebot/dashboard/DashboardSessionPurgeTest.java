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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

/**
 * The dashboard session purge runs at startup and every interval, deletes expired sessions and
 * tickets in bounded batches, and a failed table is logged without dropping the other one.
 */
class DashboardSessionPurgeTest {

  @Test
  void aRunPurgesAtMostItsBatchesPerTable() {
    var sessions = mock(DashboardSessionRepository.class);
    var tickets = mock(DashboardSocketTicketRepository.class);
    when(sessions.purgeExpired(any(), anyInt())).thenReturn(DashboardSessionPurge.BATCH);
    when(tickets.purgeExpired(any(), anyInt())).thenReturn(DashboardSessionPurge.BATCH);
    var purge =
        new DashboardSessionPurge(
            sessions, tickets, mock(Vertx.class), Instant::now, Runnable::run);

    assertEquals(
        DashboardSessionPurge.BATCH * DashboardSessionPurge.MAX_BATCHES * 2, purge.purge());
    verify(sessions, times(DashboardSessionPurge.MAX_BATCHES))
        .purgeExpired(any(), eq(DashboardSessionPurge.BATCH));
    verify(tickets, times(DashboardSessionPurge.MAX_BATCHES))
        .purgeExpired(any(), eq(DashboardSessionPurge.BATCH));
  }

  @Test
  void aFailedTableIsLoggedAndTheOtherIsStillPurged() {
    var sessions = mock(DashboardSessionRepository.class);
    var tickets = mock(DashboardSocketTicketRepository.class);
    when(sessions.purgeExpired(any(), anyInt())).thenThrow(new IllegalStateException("db down"));
    when(tickets.purgeExpired(any(), anyInt())).thenReturn(3);
    var purge =
        new DashboardSessionPurge(
            sessions, tickets, mock(Vertx.class), Instant::now, Runnable::run);
    var logs = new ArrayList<String>();

    capturing(
        DashboardSessionPurge.class,
        logs,
        () -> assertEquals(3, purge.purge(), "the other table is still purged"));

    assertEquals(
        1,
        logs.stream().filter(line -> line.startsWith("WARN ")).count(),
        "one warning for the failed table\n" + String.join("\n", logs));
    assertTrue(
        logs.getFirst().contains("purge of session rows failed"),
        "the warning names the session table\n" + String.join("\n", logs));
    assertFalse(logs.getFirst().contains("ticket"), String.join("\n", logs));
  }

  @Test
  void thePurgeRunsAtStartupAndEveryIntervalAndStopsOnShutdown() {
    var vertx = mock(Vertx.class);
    var timer = new AtomicReference<Handler<Long>>();
    when(vertx.setPeriodic(
            eq(DashboardSessionPurge.INTERVAL.toMillis()), ArgumentMatchers.<Handler<Long>>any()))
        .thenAnswer(
            inv -> {
              timer.set(inv.getArgument(1));
              return 7L;
            });
    var sessions = mock(DashboardSessionRepository.class);
    var tickets = mock(DashboardSocketTicketRepository.class);
    when(sessions.purgeExpired(any(), anyInt())).thenReturn(0);
    when(tickets.purgeExpired(any(), anyInt())).thenReturn(0);
    var runs = new ArrayList<Runnable>();
    var purge = new DashboardSessionPurge(sessions, tickets, vertx, Instant::now, runs::add);

    purge.onStart(new StartupEvent());
    assertEquals(1, runs.size());
    runs.getFirst().run();
    assertFalse(purge.running(), "the run has ended");

    timer.get().handle(1L);
    assertEquals(2, runs.size());

    purge.onStop(new ShutdownEvent());
    verify(vertx).cancelTimer(7L);
  }

  @Test
  void onStopShutsDownItsExecutorService() {
    var sessions = mock(DashboardSessionRepository.class);
    var tickets = mock(DashboardSocketTicketRepository.class);
    var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
    var purge =
        new DashboardSessionPurge(sessions, tickets, mock(Vertx.class), Instant::now, executor);

    purge.onStop(new ShutdownEvent());

    assertTrue(executor.isShutdown(), "the executor is shut down on stop");
  }

  @Test
  void aRunWhileOneIsAlreadyRunningIsSkipped() {
    var sessions = mock(DashboardSessionRepository.class);
    var tickets = mock(DashboardSocketTicketRepository.class);
    var submitted = new ArrayList<Runnable>();
    var purge =
        new DashboardSessionPurge(
            sessions, tickets, mock(Vertx.class), Instant::now, submitted::add);

    purge.schedule();
    purge.schedule();

    assertEquals(1, submitted.size());
  }

  /**
   * A purger that refuses the task does not wedge the {@code running} flag: the refused run resets
   * it, so the next timer tick can schedule again.
   */
  @Test
  void aRefusedRunIsReleasedAndTheNextOneRuns() {
    var sessions = mock(DashboardSessionRepository.class);
    var tickets = mock(DashboardSocketTicketRepository.class);
    var submitted = new ArrayList<Runnable>();
    var refusing = new java.util.concurrent.atomic.AtomicBoolean(true);
    var purge =
        new DashboardSessionPurge(
            sessions,
            tickets,
            mock(Vertx.class),
            Instant::now,
            task -> {
              if (!refusing.compareAndSet(true, false)) {
                submitted.add(task);
                return;
              }
              throw new java.util.concurrent.RejectedExecutionException("shutting down");
            });

    purge.schedule();
    assertFalse(purge.running(), "the refused run released the flag");

    purge.schedule();
    assertEquals(1, submitted.size());
  }

  /**
   * An {@link Error} out of the executor propagates and does not wedge the {@code running} flag:
   * the next tick schedules again (the same guard as the re-check round).
   */
  @Test
  void anErrorFromTheExecutorPropagatesAndReleasesTheFlag() {
    var sessions = mock(DashboardSessionRepository.class);
    var tickets = mock(DashboardSocketTicketRepository.class);
    var submitted = new ArrayList<Runnable>();
    var erroring = new java.util.concurrent.atomic.AtomicBoolean(true);
    var purge =
        new DashboardSessionPurge(
            sessions,
            tickets,
            mock(Vertx.class),
            Instant::now,
            task -> {
              if (erroring.compareAndSet(true, false)) {
                throw new OutOfMemoryError("test");
              }
              submitted.add(task);
            });

    assertThrows(OutOfMemoryError.class, purge::schedule);
    assertFalse(purge.running(), "the Error released the flag");

    purge.schedule();
    assertEquals(1, submitted.size(), "the next tick schedules again");
    submitted.getFirst().run();
    assertFalse(purge.running());
  }

  @Test
  void purgeAndScheduleFailuresWarnWithCauseChainOnlyAndLogDetailAtDebug() {
    var sessions = mock(DashboardSessionRepository.class);
    var tickets = mock(DashboardSocketTicketRepository.class);
    var sqlFailure = new RuntimeException(new java.sql.SQLException("purge-sql-secret", "40P01"));
    when(sessions.purgeExpired(any(), anyInt())).thenThrow(sqlFailure);
    when(tickets.purgeExpired(any(), anyInt())).thenReturn(0);
    var purge =
        new DashboardSessionPurge(
            sessions, tickets, mock(Vertx.class), Instant::now, Runnable::run);

    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardSessionPurge.class)) {
      purge.purge();

      var warns = log.recordsAt(java.util.logging.Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", log.at(java.util.logging.Level.WARNING)));
      assertNull(warns.getFirst().getThrown(), "the purge WARN carries no throwable");
      var warnText = log.at(java.util.logging.Level.WARNING).getFirst();
      assertTrue(warnText.contains("java.sql.SQLException (SQLState 40P01)"), warnText);
      assertFalse(warnText.contains("purge-sql-secret"), warnText);

      var debugs = log.recordsAt(java.util.logging.Level.FINE);
      assertTrue(
          debugs.stream().anyMatch(r -> r.getThrown() == sqlFailure),
          "the purge DEBUG record carries the throwable");
    }

    var schedFailure = new java.util.concurrent.RejectedExecutionException("purge-sched-secret");
    var refusingPurge =
        new DashboardSessionPurge(
            sessions,
            tickets,
            mock(Vertx.class),
            Instant::now,
            task -> {
              throw schedFailure;
            });
    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardSessionPurge.class)) {
      refusingPurge.schedule();

      var warns = log.recordsAt(java.util.logging.Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", log.at(java.util.logging.Level.WARNING)));
      assertNull(warns.getFirst().getThrown(), "the schedule WARN carries no throwable");
      var warnText = log.at(java.util.logging.Level.WARNING).getFirst();
      assertTrue(warnText.contains("RejectedExecutionException"), warnText);
      assertFalse(warnText.contains("purge-sched-secret"), warnText);

      var debugs = log.recordsAt(java.util.logging.Level.FINE);
      assertTrue(
          debugs.stream().anyMatch(r -> r.getThrown() == schedFailure),
          "the schedule DEBUG record carries the throwable");
    }
  }

  /** Every line a class logged while {@code body} ran, as the log manager would render it. */
  private static void capturing(Class<?> source, List<String> into, Runnable body) {
    var records = new java.util.concurrent.CopyOnWriteArrayList<java.util.logging.LogRecord>();
    var handler =
        new java.util.logging.Handler() {
          @Override
          public void publish(java.util.logging.LogRecord logRecord) {
            records.add(logRecord);
          }

          @Override
          public void flush() {
            // Nothing is buffered.
          }

          @Override
          public void close() {
            // Nothing to release.
          }
        };
    var logger = org.jboss.logmanager.LogContext.getLogContext().getLogger(source.getName());
    var previousLevel = logger.getLevel();
    logger.addHandler(handler);
    logger.setLevel(java.util.logging.Level.ALL);
    try {
      body.run();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previousLevel);
    }
    records.forEach(
        r ->
            into.add(
                r.getLevel()
                    + " "
                    + (r.getParameters() != null && r.getParameters().length > 0
                        ? String.format(r.getMessage(), r.getParameters())
                        : r.getMessage())));
  }
}
