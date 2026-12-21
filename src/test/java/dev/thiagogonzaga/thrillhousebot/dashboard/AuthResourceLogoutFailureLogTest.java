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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import jakarta.ws.rs.core.Response;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;

/**
 * What logout logs when the dashboard session store cannot be reached (#23): one WARN per 30 s,
 * which says what was deleted and what was revoked and carries neither the session id, nor the
 * exception's message, nor a throwable, and the full throwable at DEBUG only.
 */
class AuthResourceLogoutFailureLogTest {

  private static final String SESSION_ID = "session-id-never-logged";

  private static final String NO_DETAIL = "no failure detail may reach the response";

  @Test
  void aFailedLookupLogsWhatWasDeletedAndThatTheTokenWasNotRevoked() {
    var fixtures = AuthResourceTestFixtures.newContext();
    doThrow(storeFailure()).when(fixtures.sessionStore).findSession(any());

    run(fixtures, "the row was deleted", "the GitHub token was not revoked");
  }

  @Test
  void aFailedInvalidateLogsTheRowStaysValidAndTheTokenWasRevokedIfThereWasASession() {
    var fixtures = AuthResourceTestFixtures.newContext();
    doThrow(storeFailure()).when(fixtures.sessionStore).invalidate(any());

    run(fixtures, "the session row stays valid until it expires", "revoked if the session existed");
  }

  /** Both failing: the WARN says both residuals, and the DEBUG carries the suppressed exception. */
  @Test
  void bothCallsFailingLogsBothResidualsAndTheDebugCarriesOneSuppressedException() {
    var fixtures = AuthResourceTestFixtures.newContext();
    var lookupFailure = storeFailure();
    var deleteFailure = storeFailure();
    doThrow(lookupFailure).when(fixtures.sessionStore).findSession(any());
    doThrow(deleteFailure).when(fixtures.sessionStore).invalidate(any());

    try (var log = CapturedLog.of(AuthResource.class)) {
      var response = fixtures.build().logout(SESSION_ID);

      assertFailed(response);
      var warns = log.at(Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", warns));
      var warn = warns.getFirst();
      assertTrue(warn.contains("stays valid"), warn);
      assertTrue(warn.contains("was not revoked"), warn);
      assertNoDetail(warn);
      assertNull(log.recordsAt(Level.WARNING).getFirst().getThrown(), "no throwable on the WARN");

      var debugs = log.recordsAt(Level.FINE);
      assertEquals(1, debugs.size());
      var thrown = debugs.getFirst().getThrown();
      assertNotNull(thrown, "the DEBUG record carries the throwable");
      assertSame(lookupFailure, thrown, "the lookup failure is the primary one");
      assertEquals(1, thrown.getSuppressed().length, "the delete failure is suppressed once");
      assertSame(deleteFailure, thrown.getSuppressed()[0]);
    }
  }

  /** The WARN is rate-limited per resource: two failing logouts in a row log it once. */
  @Test
  void twoFailingLogoutsOnTheSameResourceLogOneWarn() {
    var fixtures = AuthResourceTestFixtures.newContext();
    doThrow(storeFailure()).when(fixtures.sessionStore).invalidate(any());
    var resource = fixtures.build();

    try (var log = CapturedLog.of(AuthResource.class)) {
      assertFailed(resource.logout(SESSION_ID));
      assertFailed(resource.logout(SESSION_ID));

      var warns = log.at(Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", warns));
      assertEquals(2, log.recordsAt(Level.FINE).size(), "every failure still reaches DEBUG");
    }
  }

  /** The WARN interval is 30 s on a monotonic clock: 29.999 s later is silent, 30 s is not. */
  @Test
  void theLogoutWarningComesBackAfterExactlyThirtySeconds() {
    var fixtures = AuthResourceTestFixtures.newContext();
    doThrow(storeFailure()).when(fixtures.sessionStore).invalidate(any());
    var nanos = new AtomicLong(10_000_000_000L);
    var resource = fixtures.build(nanos::get);

    try (var log = CapturedLog.of(AuthResource.class)) {
      assertFailed(resource.logout(SESSION_ID));
      assertEquals(1, log.at(Level.WARNING).size(), "the first failure warns");

      nanos.addAndGet(29_999_000_000L);
      assertFailed(resource.logout(SESSION_ID));
      assertEquals(1, log.at(Level.WARNING).size(), "29.999 s later is still silent");

      nanos.addAndGet(1_000_000L);
      assertFailed(resource.logout(SESSION_ID));
      assertEquals(2, log.at(Level.WARNING).size(), "exactly 30 s later warns again");
      assertEquals(3, log.recordsAt(Level.FINE).size(), "every failure still reaches DEBUG");
    }
  }

  private void run(
      AuthResourceTestFixtures.Context fixtures, String expectedRow, String expectedToken) {
    try (var log = CapturedLog.of(AuthResource.class)) {
      var response = fixtures.build().logout(SESSION_ID);

      assertFailed(response);
      var warns = log.at(Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", warns));
      var warn = warns.getFirst();
      assertTrue(warn.contains(expectedRow), warn);
      assertTrue(warn.contains(expectedToken), warn);
      assertNoDetail(warn);
      assertNull(log.recordsAt(Level.WARNING).getFirst().getThrown(), "no throwable on the WARN");
    }
  }

  private static void assertFailed(Response response) {
    assertEquals(503, response.getStatus());
    var cookie = response.getCookies().get("thrillhouse_session");
    assertNotNull(cookie, "the cookie is cleared whatever the database did");
    assertEquals(0, cookie.getMaxAge(), "the browser forgets the session");
  }

  private static void assertNoDetail(String warn) {
    assertFalse(warn.contains(SESSION_ID), warn);
    assertFalse(warn.contains(NO_DETAIL), warn);
  }

  private static DashboardSessionStoreException storeFailure() {
    return new DashboardSessionStoreException(new IllegalStateException(NO_DETAIL));
  }
}
