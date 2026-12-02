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

import static dev.thiagogonzaga.thrillhousebot.github.GitHubStub.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.TestHttpClients;
import dev.thiagogonzaga.thrillhousebot.github.GitHubStub;
import dev.thiagogonzaga.thrillhousebot.github.StalledCalls;
import jakarta.ws.rs.core.Response;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Dashboard sign-in and sign-out against a GitHub that sends the response headers and then never
 * the body: each ends within the request timeout instead of holding the request.
 */
class AuthResourceStalledGitHubTest {

  private final GitHubStub stub = GitHubStub.start();
  private final AuthResourceTestFixtures.Context context = AuthResourceTestFixtures.newContext();
  private AuthResource resource;

  @BeforeEach
  void setUp() {
    when(context.dashboardConfig.oauthUrl()).thenReturn(Optional.of(stub.url() + "/login/oauth"));
    when(context.config.github().apiUrl()).thenReturn(stub.url());
    when(context.config.httpRequestTimeout()).thenReturn(Duration.ofMillis(300));
    resource =
        new AuthResource(
            context.config,
            context.objectMapper,
            context.accessChecker,
            context.sessionStore,
            TestHttpClients.shared(Duration.ofHours(1)));
  }

  @AfterEach
  void stop() {
    stub.close();
  }

  private int callbackStatus() throws InterruptedException {
    var outcome = StalledCalls.outcomeOf(() -> resource.callback("code", "state", "state"));
    return ((Response) outcome.value()).getStatus();
  }

  @Test
  void signInFailsWhenTheTokenAnswerNeverArrives() throws Exception {
    stub.on("POST /login/oauth/access_token", stub.stalledBody());

    assertEquals(500, callbackStatus());
    assertEquals(1, stub.received().size());
  }

  @Test
  void signInFailsWhenTheUserAnswerNeverArrives() throws Exception {
    stub.on("POST /login/oauth/access_token", json(200, "{\"access_token\":\"gho_x\"}"))
        .on("GET /user", stub.stalledBody());

    assertEquals(500, callbackStatus());
    assertEquals(2, stub.received().size());
  }

  @Test
  void signOutEndsTheSessionWhenTheRevocationAnswerNeverArrives() throws Exception {
    // A 200 that announces a body it never sends.
    stub.on("DELETE /applications/test-client-id/token", stub.stalledBody());
    var session = context.sessionStore.createSession("octocat", "gho_x", null, "Octo Cat");

    var outcome = StalledCalls.outcomeOf(() -> resource.logout(session));

    assertEquals(204, ((Response) outcome.value()).getStatus());
    assertTrue(context.sessionStore.findSession(session).isEmpty());
    assertEquals(1, stub.received().size());
  }
}
