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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The validator is what a dashboard session may read, and whether it is still open (#23). Whether
 * it is open is the store's {@code isLive}, memory only; an unknown session reads as no scope
 * without asking GitHub, and a live entry is recorded only through {@code trackLive}.
 */
class DashboardSessionValidatorTest {

  private DashboardSessionStore sessionStore;
  private DashboardAccessChecker accessChecker;
  private DashboardSessionValidator validator;

  private final Map<String, DashboardSessionStore.DashboardSession> sessions = new HashMap<>();
  private final AtomicLong ids = new AtomicLong();

  @BeforeEach
  void setUp() {
    sessionStore = mock(DashboardSessionStore.class);
    accessChecker = mock(DashboardAccessChecker.class);
    when(accessChecker.resolve(anyString(), anyString()))
        .thenReturn(allowed(TestScopes.readable(false, "owner/repo")));
    when(sessionStore.createSession(any(), any(), any(), any()))
        .thenAnswer(
            inv -> {
              var id = "session-" + ids.incrementAndGet();
              sessions.put(
                  id,
                  new DashboardSessionStore.DashboardSession(
                      inv.getArgument(0),
                      inv.getArgument(1),
                      inv.getArgument(2, String.class) == null
                          ? ""
                          : inv.getArgument(2, String.class),
                      inv.getArgument(3, String.class),
                      Instant.now().plus(DashboardSessionStore.SESSION_TTL)));
              return id;
            });
    when(sessionStore.findSession(any()))
        .thenAnswer(inv -> Optional.ofNullable(sessions.get(inv.getArgument(0, String.class))));
    when(sessionStore.isLive(any()))
        .thenAnswer(inv -> sessions.containsKey(inv.getArgument(0, String.class)));
    when(sessionStore.trackLive(any()))
        .thenAnswer(inv -> sessions.containsKey(inv.getArgument(0, String.class)));
    doAnswer(
            inv -> {
              sessions.remove(inv.getArgument(0, String.class));
              return null;
            })
        .when(sessionStore)
        .invalidate(any());
    validator = new DashboardSessionValidator(sessionStore, accessChecker);
  }

  @Test
  void shouldResolveLoginFromSessionStore() {
    var sessionId = sessionStore.createSession("octocat", "gho_secret", "https://a.co", "Octocat");

    assertEquals(Optional.of("octocat"), validator.resolveLogin(sessionId));
    assertTrue(validator.isValidSession(sessionId));
  }

  @Test
  void shouldRejectUnknownSessionId() {
    assertTrue(validator.resolveLogin("unknown").isEmpty());
    assertFalse(validator.isValidSession("unknown"));
  }

  @Test
  void shouldRejectNullAndBlankSessionIds() {
    assertTrue(validator.resolveLogin(null).isEmpty());
    assertTrue(validator.resolveLogin("   ").isEmpty());
    assertFalse(validator.isValidSession(null));
  }

  @Test
  void shouldRejectWhenAccessCheckerDenies() {
    var sessionId = sessionStore.createSession("outsider", "gho_secret", "https://a.co", "Out");
    when(accessChecker.resolve("outsider", "gho_secret"))
        .thenReturn(DashboardAccessChecker.Resolution.DENIED);

    assertTrue(validator.resolveLogin(sessionId).isEmpty());
  }

  @Test
  void shouldRejectAfterSessionInvalidated() {
    var sessionId = sessionStore.createSession("octocat", "gho_secret", "https://a.co", "Octocat");
    sessionStore.invalidate(sessionId);

    assertTrue(validator.resolveLogin(sessionId).isEmpty());
  }

  @Test
  void shouldResolveTheRepositoryScopeOfAKnownSession() {
    var sessionId = sessionStore.createSession("octocat", "gho_secret", "https://a.co", "Octocat");
    var scope = TestScopes.readable(false, "owner/repo");
    when(accessChecker.resolve("octocat", "gho_secret")).thenReturn(allowed(scope));

    assertSame(scope, validator.repositoryScope(sessionId));
  }

  @Test
  void shouldGiveAnUnknownSessionAnEmptyScopeWithoutDelegating() {
    assertSame(RepositoryScope.NONE, validator.repositoryScope("unknown"));
    assertEquals(
        Optional.of(RepositoryScope.NONE),
        validator.refreshedScope("unknown"),
        "an unknown session is no scope, not a keep-the-last-scope");
    verify(accessChecker, never()).resolve(anyString(), anyString());
  }

  /**
   * A token GitHub rejects is ended through the store's one place for it, never a bare invalidate,
   * and every path answers the rejection. The mocked endRejected leaves the row in place, as a
   * failed delete would, so each check meets the rejection again and refuses it again.
   */
  @Test
  void aTokenGitHubRejectsIsEndedThroughEndRejectedOnEveryPath() {
    var sessionId = sessionStore.createSession("octocat", "gho_revoked", "https://a.co", "Octocat");
    when(accessChecker.resolve("octocat", "gho_revoked"))
        .thenReturn(
            new DashboardAccessChecker.Resolution(
                DashboardAccessChecker.AccessDecision.TOKEN_REJECTED, RepositoryScope.NONE));

    assertEquals(
        Optional.of(RepositoryScope.NONE),
        validator.refreshedScope(sessionId),
        "the access re-check reads a dead scope and closes the socket");
    assertTrue(validator.resolveLogin(sessionId).isEmpty(), "REST answers 401");
    assertSame(RepositoryScope.NONE, validator.repositoryScope(sessionId));

    verify(sessionStore, times(3)).endRejected(sessionId);
    verify(sessionStore, never()).invalidate(any());
  }

  @Test
  void anUnreachableGitHubDeniesButKeepsTheSession() {
    var sessionId = sessionStore.createSession("octocat", "gho_secret", "https://a.co", "Octocat");
    when(accessChecker.resolve("octocat", "gho_secret"))
        .thenReturn(
            new DashboardAccessChecker.Resolution(
                DashboardAccessChecker.AccessDecision.UNAVAILABLE, RepositoryScope.NONE));

    assertFalse(validator.isValidSession(sessionId));
    assertTrue(validator.isSessionOpen(sessionId));
    assertTrue(validator.refreshedScope(sessionId).isEmpty(), "keep what the socket had");
  }

  @Test
  void aRefreshedScopeIsTheCurrentAnswerOrNothingOnceTheSessionIsGone() {
    var sessionId = sessionStore.createSession("octocat", "gho_secret", "https://a.co", "Octocat");
    var scope = TestScopes.readable(false, "owner/repo");
    when(accessChecker.resolve("octocat", "gho_secret")).thenReturn(allowed(scope));

    assertEquals(Optional.of(scope), validator.refreshedScope(sessionId));
    assertEquals(Optional.of(RepositoryScope.NONE), validator.refreshedScope("unknown"));
  }

  /**
   * Whether a session is open is the store's memory-only answer, so no event ever asks GitHub or
   * the database; the REST and handshake calls are the ones that do.
   */
  @Test
  void shouldReportWhetherASessionIsStillOpenFromTheStoreOnly() {
    var sessionId = sessionStore.createSession("octocat", "gho_secret", "https://a.co", "Octocat");

    assertTrue(validator.isSessionOpen(sessionId));
    verify(sessionStore).isLive(sessionId);
    verify(accessChecker, never()).resolve(anyString(), anyString());
    verify(sessionStore, never()).findSession(any());

    sessionStore.invalidate(sessionId);
    assertFalse(validator.isSessionOpen(sessionId));
    verify(sessionStore, never()).findSession(any());
  }

  /** A socket's handshake records the session as live through the same store call. */
  @Test
  void trackLiveIsTheStoreAnswerForAHandshake() {
    var sessionId = sessionStore.createSession("octocat", "gho_secret", "https://a.co", "Octocat");

    assertTrue(validator.trackLive(sessionId));
    assertFalse(validator.trackLive("never-created"));
    verify(sessionStore).trackLive(sessionId);
    verify(sessionStore).trackLive("never-created");
  }

  private static DashboardAccessChecker.Resolution allowed(RepositoryScope scope) {
    return new DashboardAccessChecker.Resolution(
        DashboardAccessChecker.AccessDecision.ALLOWED, scope);
  }
}
