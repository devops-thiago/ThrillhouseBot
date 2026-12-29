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

import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Answers a request that needed the dashboard session store with a 503 that carries nothing about
 * the failure: a cause's detail could name tables or carry SQL, so it goes to the log only (#23).
 * The dashboard shows its access-check-unavailable page, which keeps the user signed out and
 * retries on the next focus, so it does not ask the user to sign in again over an outage. The WARN
 * is rate-limited and names only the cause chain's classes and a SQLException's SQLState — never a
 * message, which for a JDBC batch insert can include bound values; the full throwable is logged at
 * DEBUG. {@link #serviceUnavailable()} is the 503 body's one source, so other REST paths answer
 * with the same body.
 */
@Provider
public class DashboardSessionStoreExceptionMapper
    implements ExceptionMapper<DashboardSessionStoreException> {

  private static final Logger log =
      LoggerFactory.getLogger(DashboardSessionStoreExceptionMapper.class);

  static final String MESSAGE = "The dashboard could not read your login. Try again in a moment.";

  private final WarningRateLimit warnings;

  public DashboardSessionStoreExceptionMapper() {
    this(System::nanoTime);
  }

  /** Visible for tests: a controlled monotonic clock. */
  DashboardSessionStoreExceptionMapper(LongSupplier nanoClock) {
    this.warnings = new WarningRateLimit(Duration.ofSeconds(30), nanoClock);
  }

  @Override
  public Response toResponse(DashboardSessionStoreException exception) {
    // The detail goes to the log; the response carries none of it (a cause's message can name
    // tables or carry SQL).
    if (warnings.allow()) {
      var causes = causeChain(exception);
      log.warn(
          "Could not reach the dashboard session store; answering 503 without the failure's"
              + " detail: {}",
          causes);
    }
    log.debug("Could not reach the dashboard session store.", exception);
    return serviceUnavailable().build();
  }

  /** The 503 body's one source: the error page's message, no failure detail. */
  static Response.ResponseBuilder serviceUnavailable() {
    return Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(Map.of("error", MESSAGE));
  }

  /**
   * Only the cause chain's class names, plus a {@link SQLException}'s SQLState; never a message,
   * which for a JDBC batch insert can include bound values. Shared by every dashboard session-store
   * WARN path so no failure warning leaks SQL or bound parameters.
   */
  static String causeChain(Throwable throwable) {
    var names = new StringBuilder();
    var seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (var cause = throwable; cause != null && seen.add(cause); cause = cause.getCause()) {
      if (!names.isEmpty()) {
        names.append(" <- ");
      }
      names.append(cause.getClass().getName());
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        names.append(" (SQLState ").append(sql.getSQLState()).append(")");
      }
    }
    return names.toString();
  }
}
