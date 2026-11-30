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
package dev.thiagogonzaga.thrillhousebot.github;

import static dev.thiagogonzaga.thrillhousebot.github.GitHubStub.json;
import static dev.thiagogonzaga.thrillhousebot.github.StalledCalls.outcomeOf;
import static dev.thiagogonzaga.thrillhousebot.github.StalledCalls.timedOut;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.GitHubIssuesProvider;
import dev.thiagogonzaga.thrillhousebot.review.IssueTrackerProvider.TicketLookup;
import io.quarkiverse.githubapp.GitHubClientProvider;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.http.HttpClosedException;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.junit.jupiter.api.Test;

/**
 * A GitHub that accepts a request and then never answers, or answers the headers and never the
 * body, ends each of the application's GitHub clients with a failure inside the configured bound:
 * the extension's installation clients, the token request behind them, its GraphQL client and the
 * bot's REST clients.
 *
 * <p>The profile configures one second for hub4j and two for the REST clients. {@link
 * StalledCalls#outcomeOf} gives each call far longer than that, so a call with no bound of its own
 * fails the assertion instead of holding the build.
 */
@QuarkusTest
@TestProfile(StalledGitHubWiringTest.StalledGitHubProfile.class)
class StalledGitHubWiringTest {

  /**
   * Over half the two seconds the profile configures: a connection quiet for this long, then a
   * request answered after this long, spans more than the limit and stays inside it per wait.
   */
  private static final Duration QUIET = Duration.ofMillis(1200);

  private static final long ANSWERING = 7;
  private static final long TOKEN_NEVER_ANSWERED = 8;
  private static final long GRAPHQL_NEVER_ANSWERED = 9;
  private static final long GRAPHQL_ANSWERED_ONCE = 10;

  @ConfigProperty(name = "thrillhousebot.github.web-url")
  String webUrl;

  @Inject GitHubClientProvider extension;

  @Inject GitHubIssuesProvider issues;

  @Inject @RestClient GitHubInstallationClient botRest;

  @Inject @RestClient GitHubGraphQLClient botGraphql;

  private void assertReceived(String start, String authorization)
      throws IOException, InterruptedException {
    var received = GitHubStub.receivedBy(webUrl);
    assertTrue(
        received.stream()
            .anyMatch(line -> line.startsWith(start + " ") && line.contains(authorization)),
        () -> start + " with " + authorization + " is not among " + received);
  }

  private long requests(String start) throws IOException, InterruptedException {
    return GitHubStub.receivedBy(webUrl).stream()
        .filter(line -> line.startsWith(start + " "))
        .count();
  }

  @Test
  void anInstallationReadGitHubNeverAnswersFailsAsATimeoutAfterOneRequest() throws Exception {
    var client = extension.getInstallationClient(ANSWERING);

    var outcome = outcomeOf(() -> client.getRepository("octo/silent"));

    assertInstanceOf(IOException.class, outcome.failure());
    assertTrue(timedOut(outcome.failure()), () -> "not a timeout: " + outcome.failure());
    assertEquals(1, requests("GET /api/v3/repos/octo/silent"));
  }

  @Test
  void anInstallationReadWhoseBodyNeverArrivesFailsAsATimeout() throws Exception {
    var client = extension.getInstallationClient(ANSWERING);

    var outcome = outcomeOf(() -> client.getRepository("octo/stalled"));

    assertInstanceOf(IOException.class, outcome.failure());
    assertTrue(timedOut(outcome.failure()), () -> "not a timeout: " + outcome.failure());
    assertEquals(1, requests("GET /api/v3/repos/octo/stalled"));
  }

  @Test
  void anInstallationClientWhoseTokenRequestIsNeverAnsweredIsNotHandedOut() throws Exception {
    var outcome = outcomeOf(() -> extension.getInstallationClient(TOKEN_NEVER_ANSWERED));

    assertInstanceOf(IllegalStateException.class, outcome.failure());
    assertTrue(timedOut(outcome.failure()), () -> "not a timeout: " + outcome.failure());
    assertReceived("POST /api/v3/app/installations/8/access_tokens", "Bearer ");
  }

  @Test
  void linkedTicketsComeFromThePullRequestBodyWhenTheLinksQueryIsNeverAnswered() throws Exception {
    for (var installation : new long[] {GRAPHQL_NEVER_ANSWERED, GRAPHQL_ANSWERED_ONCE}) {
      var lookup =
          new TicketLookup("token unused", "octo", "repo", 5, "No reference", true, installation);

      var outcome = outcomeOf(() -> issues.linkedTickets(lookup, 3));

      assertEquals(List.of(), outcome.value(), () -> "installation " + installation);
    }
    assertReceived("POST /api/graphql", "ghs_9");
    assertEquals(
        2,
        GitHubStub.receivedBy(webUrl).stream()
            .filter(line -> line.startsWith("POST /api/graphql ") && line.contains("ghs_10"))
            .count());
  }

  @Test
  void aRestCallGitHubNeverAnswersFailsAfterOneRequest() throws Exception {
    var outcome =
        outcomeOf(
            () ->
                botRest.getRepository("token rest", "application/vnd.github+json", "o", "silent"));

    assertInstanceOf(ProcessingException.class, outcome.failure());
    assertEquals(1, requests("GET /api/v3/repos/o/silent"));
  }

  @Test
  void aRestCallWhoseBodyNeverArrivesFails() throws Exception {
    var outcome =
        outcomeOf(
            () ->
                botRest
                    .getRepository("token rest", "application/vnd.github+json", "o", "stalled")
                    .readEntity(String.class));

    assertInstanceOf(ProcessingException.class, outcome.failure());
    assertEquals(1, requests("GET /api/v3/repos/o/stalled"));
  }

  @Test
  void aRestGraphQlCallWhoseBodyNeverArrivesFails() throws Exception {
    var query = new GitHubGraphQLClient.GraphQLRequest("query { viewer { login } }", Map.of());

    var outcome = outcomeOf(() -> botGraphql.executeOnce("Bearer rest-stalled", query));

    // A typed answer cut off in its body is not wrapped: it is Vert.x's own unchecked exception,
    // not the ProcessingException a call that returns a Response gets.
    assertInstanceOf(HttpClosedException.class, outcome.failure());
    assertReceived("POST /api/graphql", "rest-stalled");
  }

  /**
   * The limit counts from the last byte in either direction, the request included. Counted from the
   * last byte read alone, a connection reused late in its quiet time would be closed under a
   * request GitHub is about to answer, and a write would be left in doubt for nothing.
   */
  @Test
  void aRestCallOnAConnectionQuietForAWhileStillGetsItsFullWait() throws Exception {
    botRest.getRepository("token rest", "application/vnd.github+json", "octo", "repo").close();
    LockSupport.parkNanos(QUIET.toNanos());

    var outcome =
        outcomeOf(
            () ->
                botRest
                    .getRepository("token rest", "application/vnd.github+json", "o", "slow")
                    .readEntity(String.class));

    assertEquals(StalledGitHubProfile.REPOSITORY, outcome.value(), () -> "" + outcome.failure());
  }

  public static class StalledGitHubProfile implements QuarkusTestProfile {

    static final String REPOSITORY = "{\"id\":1,\"name\":\"repo\",\"full_name\":\"octo/repo\"}";

    @Override
    public Map<String, String> getConfigOverrides() {
      var stub = GitHubStub.start();
      Runtime.getRuntime().addShutdownHook(new Thread(stub::close));
      stub.on("GET /api/v3/app", json(200, "{\"id\":12345}"))
          .on("GET /api/v3/repos/octo/repo", json(200, REPOSITORY))
          .on("GET /api/v3/repos/octo/silent", stub.silent())
          .on("GET /api/v3/repos/octo/stalled", stub.stalledBody())
          .on("GET /api/v3/repos/o/silent", stub.silent())
          .on(
              "GET /api/v3/repos/o/slow",
              exchange -> {
                LockSupport.parkNanos(QUIET.toNanos());
                json(200, REPOSITORY).to(exchange);
              })
          .on("GET /api/v3/repos/o/stalled", stub.stalledBody())
          .on("POST /api/v3/app/installations/8/access_tokens", stub.silent())
          .on("POST /api/graphql", graphql(stub));
      for (var installation : new long[] {ANSWERING, TOKEN_NEVER_ANSWERED, 9, 10}) {
        var path = "/api/v3/app/installations/" + installation;
        stub.on("GET " + path, json(200, "{\"id\":" + installation + "}"));
        if (installation != TOKEN_NEVER_ANSWERED) {
          var token =
              "{\"token\":\"ghs_" + installation + "\",\"expires_at\":\"2099-01-01T00:00:00Z\"}";
          stub.on("POST " + path + "/access_tokens", json(201, token));
        }
      }
      var key =
          ConfigProvider.getConfig().getValue("thrillhousebot.github.private-key", String.class);
      return Map.of(
          "GITHUB_URL",
          stub.url() + "/",
          "GITHUB_API_URL",
          "",
          "GITHUB_GRAPHQL_URL",
          "",
          "GITHUB_APP_ID",
          "12345",
          "GITHUB_PRIVATE_KEY",
          key,
          "HTTP_REQUEST_TIMEOUT",
          "1s",
          "quarkus.rest-client.read-timeout",
          "2000");
    }

    /**
     * Installation 9's token is never answered; installation 10's is answered once, which is the
     * check the extension makes when it hands the client out, and never again. The bot's own REST
     * GraphQL client gets the headers and never the body.
     */
    private static GitHubStub.Answer graphql(GitHubStub stub) {
      var answeredOnce = new AtomicInteger();
      return exchange -> {
        var token = String.valueOf(exchange.getRequestHeaders().getFirst("Authorization"));
        var stalls =
            token.contains("ghs_9")
                || (token.contains("ghs_10") && answeredOnce.getAndIncrement() > 0);
        var answer =
            stalls ? stub.silent() : json(200, "{\"data\":{\"viewer\":{\"login\":\"b\"}}}");
        if (token.contains("rest-stalled")) {
          answer = stub.stalledBody();
        }
        answer.to(exchange);
      };
    }
  }
}
