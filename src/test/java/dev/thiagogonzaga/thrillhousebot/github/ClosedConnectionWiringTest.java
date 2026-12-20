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

import static dev.thiagogonzaga.thrillhousebot.github.StalledCalls.outcomeOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.junit.jupiter.api.Test;

/**
 * #1851: GitHub closes a keep-alive connection the REST client still holds in its pool, and the
 * next call sent on it can fail with {@code Connection was closed} before any answer. A call that
 * is safe to run twice is sent again on a fresh connection; a content-creating write is not, and a
 * call that ran out of time is not either.
 */
@QuarkusTest
@TestProfile(ClosedConnectionWiringTest.ClosingGitHubProfile.class)
class ClosedConnectionWiringTest {

  private static final String ACCEPT = "application/vnd.github+json";

  private static final GitHubGraphQLClient.GraphQLRequest QUERY =
      new GitHubGraphQLClient.GraphQLRequest("query { viewer { login } }", Map.of());

  @ConfigProperty(name = "thrillhousebot.github.web-url")
  String webUrl;

  @Inject @RestClient GitHubGraphQLClient graphql;

  @Inject @RestClient GitHubCheckRunClient checks;

  @Inject CommentVisibilityService visibility;

  /** The requests that carried {@code token}, each as {@code connection authorization line}. */
  private List<String> sent(String token) throws IOException, InterruptedException {
    return ClosingGitHub.receivedWith(webUrl, token);
  }

  private static String connection(String sent) {
    return sent.substring(0, sent.indexOf(' '));
  }

  /**
   * {@code token} was sent twice, the first time on a connection GitHub dropped under it and the
   * second on another one.
   */
  private void assertSentAgainOnAnotherConnection(String token) throws Exception {
    var sent = sent(token);
    assertEquals(2, sent.size(), sent::toString);
    assertNotEquals(connection(sent.get(0)), connection(sent.get(1)), sent::toString);
  }

  /** Leaves an answered connection in the GraphQL client's pool for the next call to reuse. */
  private void warmGraphQl() {
    graphql.executeOnce("Bearer warm", QUERY);
  }

  @Test
  void aGraphQlQuerySentOnAConnectionGitHubClosedIsSentAgainOnAFreshOne() throws Exception {
    warmGraphQl();
    var auth = "Bearer query-" + ClosingGitHub.CLOSE_REUSED;

    var outcome = outcomeOf(() -> graphql.execute(auth, QUERY));

    assertNull(outcome.failure());
    assertSentAgainOnAnotherConnection("query-");
  }

  @Test
  void aRestReadSentOnAConnectionGitHubClosedIsSentAgainOnAFreshOne() throws Exception {
    checks.getCheckRunsOnce("Bearer warm", ACCEPT, "octo", "repo", "main", 100, 1);
    var auth = "Bearer checks-" + ClosingGitHub.CLOSE_REUSED;

    var outcome =
        outcomeOf(() -> checks.getCheckRuns(auth, ACCEPT, "octo", "repo", "main", 100, 1));

    assertNull(outcome.failure());
    assertSentAgainOnAnotherConnection("checks-");
  }

  /** The hide step's own write: minimizing sets a state, so a second attempt creates nothing. */
  @Test
  void aMinimizeSentOnAConnectionGitHubClosedIsSentAgainOnAFreshOne() throws Exception {
    warmGraphQl();
    var auth = "Bearer minimize-" + ClosingGitHub.CLOSE_REUSED;

    var outcome =
        outcomeOf(
            () -> {
              visibility.minimize(auth, "IC_1");
              return "minimized";
            });

    assertEquals("minimized", outcome.value(), () -> String.valueOf(outcome.failure()));
    assertSentAgainOnAnotherConnection("minimize-");
  }

  /** A content-creating mutation may have landed before the connection went: never sent twice. */
  @Test
  void aContentCreatingMutationSentOnAConnectionGitHubClosedIsNotSentAgain() throws Exception {
    warmGraphQl();
    var auth = "Bearer create-" + ClosingGitHub.CLOSE_REUSED;
    var mutation =
        new GitHubGraphQLClient.GraphQLRequest(
            "mutation { addPullRequestReviewThread(input: {}) { thread { id } } }", Map.of());

    var outcome =
        outcomeOf(
            () ->
                GitHubWriteRetry.DEFAULT.call(
                    "posting a thread",
                    auth,
                    credential -> graphql.executeOnce(credential, mutation)));

    assertInstanceOf(ProcessingException.class, outcome.failure());
    assertEquals(1, sent("create-").size());
  }

  /** The reason a transport failure was not repeated before: a stall is not waited out twice. */
  @Test
  void aQueryGitHubNeverAnswersIsNotSentAgain() throws Exception {
    var auth = "Bearer " + ClosingGitHub.SILENT;

    var outcome = outcomeOf(() -> graphql.execute(auth, QUERY));

    assertInstanceOf(ProcessingException.class, outcome.failure());
    assertEquals(1, sent(ClosingGitHub.SILENT).size());
  }

  public static class ClosingGitHubProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
      var github = ClosingGitHub.start();
      Runtime.getRuntime().addShutdownHook(new Thread(github::close));
      var key =
          ConfigProvider.getConfig().getValue("thrillhousebot.github.private-key", String.class);
      return Map.of(
          "GITHUB_URL",
          github.url() + "/",
          "GITHUB_API_URL",
          "",
          "GITHUB_GRAPHQL_URL",
          "",
          "GITHUB_APP_ID",
          "12345",
          "GITHUB_PRIVATE_KEY",
          key,
          // Long enough that a dropped connection is never mistaken for the client's own idle close
          // on a busy machine, short enough that the stalled query ends quickly.
          "quarkus.rest-client.read-timeout",
          "3000");
    }
  }
}
