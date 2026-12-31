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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.core.Response;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import org.jboss.logmanager.Level;
import org.jboss.logmanager.LogContext;
import org.junit.jupiter.api.Test;

/**
 * The 503 the store-failure mapper answers (#23): the body carries no exception detail, the WARN is
 * rate-limited and names only the cause chain's classes and a SQLException's SQLState — never a
 * message, which for a JDBC batch insert can carry bound values — and the full throwable is logged
 * at DEBUG.
 */
class DashboardSessionStoreExceptionMapperTest {

  private final AtomicLong nanos = new AtomicLong(0);

  @Test
  void theFirstFailureLogsOneWarnWithClassNamesAndSqlStateOnly() {
    var mapper = new DashboardSessionStoreExceptionMapper(nanos::get);
    var failure =
        new DashboardSessionStoreException(
            new SQLException(
                "insert into dashboard_session (hash, token) values (?, 'secret-marker')",
                "08000",
                new SQLException(
                    "secret-marker rolled back",
                    new IllegalStateException("secret-marker innermost"))));
    var records = capture(() -> mapper.toResponse(failure));

    var warns = recordsOf(records, "WARN");
    assertEquals(1, warns.size(), "one WARN for the first failure");
    var text = format(warns.getFirst());
    assertFalse(text.contains("secret-marker"), "no cause message reaches the WARN: " + text);
    assertTrue(text.contains("java.sql.SQLException"), text);
    assertTrue(text.contains("(SQLState 08000)"), text);
    assertTrue(text.contains(IllegalStateException.class.getName()), text);

    var debugs = recordsOf(records, "DEBUG");
    assertEquals(1, debugs.size(), "the full throwable goes to DEBUG");
    assertSame(failure, debugs.getFirst().getThrown());

    assertEquals(Response.Status.SERVICE_UNAVAILABLE.getStatusCode(), responseStatus(mapper));
  }

  /** A second failure within the interval logs no new WARN. */
  @Test
  void aSecondFailureWithinTheIntervalLogsNoWarn() {
    var mapper = new DashboardSessionStoreExceptionMapper(nanos::get);
    var failure =
        new DashboardSessionStoreException(
            new IllegalStateException("secret-marker database unavailable"));

    var records =
        capture(
            () -> {
              mapper.toResponse(failure);
              mapper.toResponse(failure);
            });

    assertEquals(1, recordsOf(records, "WARN").size(), "the second call logs nothing new");
  }

  private static int responseStatus(DashboardSessionStoreExceptionMapper mapper) {
    return mapper
        .toResponse(new DashboardSessionStoreException(new IllegalStateException("db down")))
        .getStatus();
  }

  private static List<LogRecord> recordsOf(List<LogRecord> records, String level) {
    return records.stream().filter(r -> r.getLevel().getName().equals(level)).toList();
  }

  private static String format(LogRecord logRecord) {
    return logRecord.getParameters() != null && logRecord.getParameters().length > 0
        ? String.format(logRecord.getMessage(), logRecord.getParameters())
        : logRecord.getMessage();
  }

  /** Every LogRecord a class logged while {@code body} ran. */
  private static List<LogRecord> capture(Runnable body) {
    var records = new CopyOnWriteArrayList<LogRecord>();
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord logRecord) {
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
    var logger =
        LogContext.getLogContext().getLogger(DashboardSessionStoreExceptionMapper.class.getName());
    var previousLevel = logger.getLevel();
    logger.addHandler(handler);
    logger.setLevel(Level.ALL);
    try {
      body.run();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previousLevel);
    }
    return List.copyOf(records);
  }
}
