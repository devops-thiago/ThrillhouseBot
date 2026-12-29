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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.BoundedHttpClient;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kohsuke.github.GHFileNotFoundException;
import org.kohsuke.github.GitHubBuilder;
import org.kohsuke.github.connector.GitHubConnectorRequest;

class BoundedGitHubConnectorTest {

  private final GitHubStub stub = GitHubStub.start();
  private final HttpClient httpClient = HttpClient.newHttpClient();
  private final BoundedGitHubConnector connector =
      new BoundedGitHubConnector(new BoundedHttpClient(httpClient, Duration.ofMillis(300)));

  @AfterEach
  void stop() {
    stub.close();
    httpClient.shutdownNow();
  }

  private GitHubConnectorRequest request(String method, String url, String body)
      throws IOException {
    var request = mock(GitHubConnectorRequest.class);
    when(request.method()).thenReturn(method);
    when(request.url()).thenReturn(URI.create(url).toURL());
    when(request.allHeaders()).thenReturn(Map.of("Authorization", List.of("token t")));
    when(request.body())
        .thenReturn(
            body == null ? null : new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    return request;
  }

  @Test
  void anAnswerIsHandedToHub4jWithItsStatusHeadersAndBody() throws Exception {
    stub.on("POST /things", json(201, "{\"id\":7}", "X-Kind", "thing"));

    try (var answer = connector.send(request("POST", stub.url() + "/things", "{\"a\":1}"))) {
      assertEquals(201, answer.statusCode());
      assertEquals("thing", answer.header("X-Kind"));
      assertEquals("{\"id\":7}", new String(answer.bodyStream().readAllBytes()));
    }
    var received = stub.received().getFirst();
    assertEquals("token t", received.authorization());
    assertEquals("{\"a\":1}", received.body());
  }

  @Test
  void aRefusalIsLeftForHub4jToRead() throws Exception {
    var github = new GitHubBuilder().withEndpoint(stub.url()).withConnector(connector).build();

    assertThrows(GHFileNotFoundException.class, () -> github.getRepository("octo/missing"));
  }

  @Test
  void aRequestGitHubNeverAnswersFailsAsATimeoutThatHub4jDoesNotRepeat() throws Exception {
    stub.on("GET /repos/octo/silent", stub.silent());
    var github = new GitHubBuilder().withEndpoint(stub.url()).withConnector(connector).build();

    var outcome = StalledCalls.outcomeOf(() -> github.getRepository("octo/silent"));

    assertInstanceOf(IOException.class, outcome.failure());
    assertTrue(StalledCalls.timedOut(outcome.failure()), () -> "" + outcome.failure());
    assertEquals(1, stub.received().size());
  }

  @Test
  void aBodyThatNeverArrivesFailsAsATimeout() throws Exception {
    stub.on("GET /stalled", stub.stalledBody());
    var request = request("GET", stub.url() + "/stalled", null);

    var outcome = StalledCalls.outcomeOf(() -> connector.send(request));

    assertInstanceOf(HttpTimeoutException.class, outcome.failure());
  }

  @Test
  void anInterruptKeepsTheFlagAndIsReportedAsInterruptedIo() throws Exception {
    stub.on("GET /silent", stub.silent());
    var request = request("GET", stub.url() + "/silent", null);

    Thread.currentThread().interrupt();
    try {
      var thrown = assertThrows(InterruptedIOException.class, () -> connector.send(request));
      assertInstanceOf(InterruptedException.class, thrown.getCause());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void anAddressThatIsNotAUriIsAnIoFailure() throws Exception {
    // hub4j refuses such an address before it calls a connector, so the connector is called here.
    var request = mock(GitHubConnectorRequest.class);
    when(request.url()).thenReturn(notAUri(stub.url() + "/with space/app"));

    var thrown = assertThrows(IOException.class, () -> connector.send(request));

    assertEquals("Invalid URL", thrown.getMessage());
    assertEquals(List.of(), stub.received());
  }

  /** A URL whose text is not a URI, which only the deprecated constructor builds. */
  @SuppressWarnings("deprecation")
  static URL notAUri(String address) throws IOException {
    return new URL(address);
  }
}
