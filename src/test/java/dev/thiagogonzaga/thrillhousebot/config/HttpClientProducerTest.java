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
package dev.thiagogonzaga.thrillhousebot.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.GitHubStub;
import dev.thiagogonzaga.thrillhousebot.github.StalledCalls;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class HttpClientProducerTest {

  @Test
  void shouldConfigureConnectTimeoutFromConfig() {
    ThrillhouseConfig config = mock(ThrillhouseConfig.class);
    when(config.httpConnectTimeout()).thenReturn(Duration.ofSeconds(10));

    var client = new HttpClientProducer(config).httpClient();

    assertTrue(client.connectTimeout().isPresent());
    assertEquals(Duration.ofSeconds(10), client.connectTimeout().get());
  }

  @Test
  void shouldHonorCustomConnectTimeout() {
    ThrillhouseConfig config = mock(ThrillhouseConfig.class);
    when(config.httpConnectTimeout()).thenReturn(Duration.ofSeconds(30));

    var client = new HttpClientProducer(config).httpClient();

    assertEquals(Duration.ofSeconds(30), client.connectTimeout().get());
  }

  @Test
  void neverFollowsRedirects() {
    // The outgoing review notification (#73) relies on this: a receiver must not be able to bounce
    // the payload and its signature to a host the operator did not configure.
    ThrillhouseConfig config = mock(ThrillhouseConfig.class);
    when(config.httpConnectTimeout()).thenReturn(Duration.ofSeconds(10));

    var client = new HttpClientProducer(config).httpClient();

    assertEquals(HttpClient.Redirect.NEVER, client.followRedirects());
  }

  @Test
  void aSendWhoseBodyNeverArrivesEndsAtTheRequestsTimeout() throws Exception {
    try (var stub = GitHubStub.start()) {
      stub.on("GET /stalled", stub.stalledBody());
      var request =
          HttpRequest.newBuilder(URI.create(stub.url() + "/stalled"))
              .timeout(Duration.ofMillis(300))
              .build();
      var client = TestHttpClients.shared(Duration.ofHours(1));

      var outcome =
          StalledCalls.outcomeOf(() -> client.send(request, HttpResponse.BodyHandlers.ofString()));

      assertInstanceOf(HttpTimeoutException.class, outcome.failure());
      assertEquals(1, stub.received().size());
    }
  }

  @Test
  void aSendWithNoTimeoutOfItsOwnEndsAtTheConfiguredRequestTimeout() throws Exception {
    try (var stub = GitHubStub.start()) {
      stub.on("GET /silent", stub.silent());
      var request = HttpRequest.newBuilder(URI.create(stub.url() + "/silent")).build();
      var client = TestHttpClients.shared(Duration.ofMillis(300));

      var outcome =
          StalledCalls.outcomeOf(
              () -> client.send(request, HttpResponse.BodyHandlers.discarding()));

      assertInstanceOf(HttpTimeoutException.class, outcome.failure());
      assertEquals(1, stub.received().size());
    }
  }
}
