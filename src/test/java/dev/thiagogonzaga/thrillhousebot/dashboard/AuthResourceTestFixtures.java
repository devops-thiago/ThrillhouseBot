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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import tools.jackson.databind.ObjectMapper;

/** Shared mock wiring and {@link AuthResource} construction for dashboard auth tests. */
final class AuthResourceTestFixtures {

  private AuthResourceTestFixtures() {}

  static final class Context {
    final ThrillhouseConfig config = mock(ThrillhouseConfig.class);
    final ThrillhouseConfig.DashboardConfig dashboardConfig =
        mock(ThrillhouseConfig.DashboardConfig.class);
    final DashboardAccessChecker accessChecker = mock(DashboardAccessChecker.class);
    final DashboardSessionStore sessionStore = mock(DashboardSessionStore.class);
    final HttpClient httpClient = mock(HttpClient.class);
    final ObjectMapper objectMapper = TestMappers.strict();

    private Context(Supplier<Instant> clock) {
      // An in-memory stand-in for the persisted store: same create/find/invalidate/endRejected
      // semantics, no database. The persisted behavior itself is covered in
      // DashboardSessionStoreTest.
      var sessions = new ConcurrentHashMap<String, DashboardSessionStore.DashboardSession>();
      var counter = new AtomicLong();
      when(sessionStore.createSession(any(), any(), any(), any()))
          .thenAnswer(
              inv -> {
                var id = "session-" + counter.incrementAndGet();
                var login = inv.getArgument(0, String.class);
                var name = inv.getArgument(3, String.class);
                var avatarUrl = inv.getArgument(2, String.class);
                sessions.put(
                    id,
                    new DashboardSessionStore.DashboardSession(
                        login,
                        inv.getArgument(1, String.class),
                        avatarUrl != null ? avatarUrl : "",
                        name != null && !name.isBlank() ? name : login,
                        clock.get().plus(DashboardSessionStore.SESSION_TTL)));
                return id;
              });
      when(sessionStore.findSession(any()))
          .thenAnswer(
              inv -> {
                var session = sessions.get(inv.getArgument(0, String.class));
                if (session == null || !session.expiresAt().isAfter(clock.get())) {
                  return Optional.empty();
                }
                return Optional.of(session);
              });
      doAnswer(
              inv -> {
                sessions.remove(inv.getArgument(0, String.class));
                return null;
              })
          .when(sessionStore)
          .invalidate(any());
      // A rejected token ends the session the same way here; the store's own handling of a failed
      // delete is covered in DashboardSessionStoreMemoryTest.
      doAnswer(
              inv -> {
                sessions.remove(inv.getArgument(0, String.class));
                return null;
              })
          .when(sessionStore)
          .endRejected(any());
    }

    AuthResource build() {
      return new AuthResource(config, objectMapper, accessChecker, sessionStore, httpClient);
    }

    /** A resource whose logout warning is rate-limited on the given monotonic clock. */
    AuthResource build(LongSupplier nanoClock) {
      return new AuthResource(
          config, objectMapper, accessChecker, sessionStore, httpClient, nanoClock);
    }

    Context withClientId(String clientId) {
      doReturn(Optional.of(clientId)).when(dashboardConfig).clientId();
      return this;
    }
  }

  static Context newContext() {
    return newContext(Instant::now);
  }

  /** A context whose stand-in store expires sessions on {@code clock}. */
  static Context newContext(Supplier<Instant> clock) {
    var context = new Context(clock);
    wireDefaultOAuth(context.config, context.dashboardConfig);
    wirePermissiveAccess(context.accessChecker);
    return context;
  }

  static void wireDefaultOAuth(
      ThrillhouseConfig config, ThrillhouseConfig.DashboardConfig dashboardConfig) {
    doReturn(dashboardConfig).when(config).dashboard();
    when(dashboardConfig.clientId()).thenReturn(Optional.of("test-client-id"));
    when(dashboardConfig.clientSecret()).thenReturn(Optional.of("test-secret"));
    when(dashboardConfig.redirectUri()).thenReturn("http://localhost:8080/api/auth/callback");
    when(dashboardConfig.oauthUrl()).thenReturn(Optional.of("https://github.com/login/oauth"));
    var gitHub = mock(ThrillhouseConfig.GitHubConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var aiPricing = mock(ThrillhouseConfig.AiPricingConfig.class);
    when(config.github()).thenReturn(gitHub);
    when(gitHub.apiUrl()).thenReturn("https://api.github.com");
    when(config.review()).thenReturn(review);
    when(config.ai()).thenReturn(aiPricing);
    when(config.httpRequestTimeout()).thenReturn(Duration.ofSeconds(10));
  }

  static void wirePermissiveAccess(DashboardAccessChecker accessChecker) {
    when(accessChecker.checkAccess(anyString(), anyString()))
        .thenReturn(DashboardAccessChecker.AccessDecision.ALLOWED);
  }
}
