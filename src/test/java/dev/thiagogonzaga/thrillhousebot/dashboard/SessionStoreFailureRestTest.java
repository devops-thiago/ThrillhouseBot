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

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPEndpoint;
import io.quarkus.test.junit.QuarkusTest;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A dashboard session store the REST path cannot read answers an error, and never grants access
 * (#23): the body carries no exception detail, which could name tables or SQL. Logout fails safe:
 * it always tries the invalidate, and when the store could not be read or written it answers the
 * same 503 body plus the cleared cookie, so the browser forgets the session whatever the database
 * did.
 */
@QuarkusTest
@TestHTTPEndpoint(AuthResource.class)
class SessionStoreFailureRestTest {

  @InjectMock DashboardSessionStore sessionStore;
  @InjectMock DashboardAccessChecker accessChecker;

  /**
   * A token GitHub rejects answers 401 on {@code /me} and {@code /socket-ticket} even while the
   * session row cannot be deleted: the session ends through {@code endRejected}, which never throws
   * for a store failure, so the dashboard shows its sign-in page and not the "unavailable" one. A
   * bare invalidate, which throws here, would turn the answer into the store-failure 503.
   */
  @Test
  void aRejectedTokenAnswers401OnMeAndTheSocketTicketWhileTheDeleteFails() {
    when(sessionStore.findSession("session-1"))
        .thenReturn(
            Optional.of(
                new DashboardSessionStore.DashboardSession(
                    "octocat", "gho_revoked", "", "Octocat", Instant.now().plusSeconds(3600))));
    when(accessChecker.checkAccess("octocat", "gho_revoked"))
        .thenReturn(DashboardAccessChecker.AccessDecision.TOKEN_REJECTED);
    doThrow(
            new DashboardSessionStoreException(
                new IllegalStateException("DELETE from dashboard_session failed: lock timeout")))
        .when(sessionStore)
        .invalidate(any());

    given().cookie("thrillhouse_session", "session-1").when().get("/me").then().statusCode(401);
    given()
        .cookie("thrillhouse_session", "session-1")
        .when()
        .post("/socket-ticket")
        .then()
        .statusCode(401);

    verify(sessionStore, times(2)).endRejected("session-1");
    verify(sessionStore, never()).invalidate(any());
    verify(sessionStore, never()).issueSocketTicket(any());
  }

  @Test
  void aDatabaseFailureOnARestPathIsAnErrorWithoutTheDatabaseDetail() {
    when(sessionStore.findSession(any()))
        .thenThrow(
            new DashboardSessionStoreException(
                new IllegalStateException("SELECT 1 from dashboard_session failed: parser error")));

    given()
        .cookie("thrillhouse_session", "session-1")
        .when()
        .get("/me")
        .then()
        .statusCode(503)
        .body("error", not(containsString("dashboard_session")))
        .body("error", containsString("Try again"));
  }

  @Test
  void aDatabaseFailureOnTheSocketTicketPathIsAnErrorWithoutTheDatabaseDetail() {
    when(sessionStore.findSession(any()))
        .thenThrow(
            new DashboardSessionStoreException(
                new IllegalStateException("SELECT 1 from dashboard_session failed: parser error")));

    given()
        .cookie("thrillhouse_session", "session-1")
        .when()
        .post("/socket-ticket")
        .then()
        .statusCode(503)
        .body("error", not(containsString("dashboard_session")))
        .body("error", containsString("Try again"));
  }

  /**
   * Logout fails safe when the session row cannot be read: 503, cleared cookie, still invalidated.
   */
  @Test
  void aFindSessionFailureOnLogoutAnswers503ClearsTheCookieAndStillInvalidates() {
    when(sessionStore.findSession(any()))
        .thenThrow(
            new DashboardSessionStoreException(
                new IllegalStateException("SELECT 1 from dashboard_session failed: parser error")));

    given()
        .cookie("thrillhouse_session", "session-1")
        .when()
        .post("/logout")
        .then()
        .statusCode(503)
        .body("error", containsString("Try again"))
        .header("Set-Cookie", containsString("thrillhouse_session="))
        .header("Set-Cookie", containsString("Max-Age=0"));

    verify(sessionStore).invalidate(any());
  }

  /** The invalidate is always tried, and its failure answers the same 503 plus the cookie. */
  @Test
  void anInvalidateFailureOnLogoutAnswers503AndClearsTheCookie() {
    doThrow(
            new DashboardSessionStoreException(
                new IllegalStateException("DELETE from dashboard_session failed: lock timeout")))
        .when(sessionStore)
        .invalidate(any());

    given()
        .cookie("thrillhouse_session", "session-1")
        .when()
        .post("/logout")
        .then()
        .statusCode(503)
        .body("error", containsString("Try again"))
        .header("Set-Cookie", containsString("Max-Age=0"));
  }

  /** Both store calls failing is still a 503 plus the cleared cookie. */
  @Test
  void failuresOnBothStoreCallsOfLogoutAnswer503AndClearTheCookie() {
    when(sessionStore.findSession(any()))
        .thenThrow(
            new DashboardSessionStoreException(
                new IllegalStateException("SELECT 1 from dashboard_session failed: parser error")));
    doThrow(
            new DashboardSessionStoreException(
                new IllegalStateException("DELETE from dashboard_session failed: lock timeout")))
        .when(sessionStore)
        .invalidate(any());

    given()
        .cookie("thrillhouse_session", "session-1")
        .when()
        .post("/logout")
        .then()
        .statusCode(503)
        .body("error", containsString("Try again"))
        .header("Set-Cookie", containsString("Max-Age=0"));
  }
}
