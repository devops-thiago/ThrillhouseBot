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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.StalledCalls;
import java.io.IOException;
import java.net.Authenticator;
import java.net.ConnectException;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import org.junit.jupiter.api.Test;

/**
 * The wrapper against a client whose answers the test holds. {@link HttpClientProducerTest} runs
 * the produced client against a server that stalls.
 */
class BoundedHttpClientTest {

  private static final Duration HOUR = Duration.ofHours(1);
  private static final Duration SHORT = Duration.ofMillis(100);
  private static final URI ANYWHERE = URI.create("http://localhost/");
  private static final HttpResponse.BodyHandler<String> BODY = HttpResponse.BodyHandlers.ofString();

  private final HttpClient wrapped = mock(HttpClient.class);
  private final CompletableFuture<HttpResponse<String>> pending = new CompletableFuture<>();

  private static HttpRequest request(Duration timeout) {
    var builder = HttpRequest.newBuilder(ANYWHERE);
    return timeout == null ? builder.build() : builder.timeout(timeout).build();
  }

  private Throwable failureOfSend(Duration limit, HttpRequest request) throws Exception {
    when(wrapped.sendAsync(request, BODY)).thenReturn(pending);
    var client = new BoundedHttpClient(wrapped, limit);
    return StalledCalls.outcomeOf(() -> client.send(request, BODY)).failure();
  }

  @Test
  void anAnswerInsideTheLimitIsReturned() throws Exception {
    var request = request(null);
    var answer = mock(HttpResponse.class);
    pending.complete(answer);
    when(wrapped.sendAsync(request, BODY)).thenReturn(pending);

    assertSame(answer, new BoundedHttpClient(wrapped, HOUR).send(request, BODY));
  }

  @Test
  void theRequestsOwnTimeoutIsTheLimitOfTheWholeExchange() throws Exception {
    var failure = failureOfSend(HOUR, request(SHORT));

    assertInstanceOf(HttpTimeoutException.class, failure);
    assertTrue(pending.isCancelled(), "the exchange is still open");
  }

  @Test
  void aRequestWithNoTimeoutGetsTheClientsLimit() throws Exception {
    var failure = failureOfSend(SHORT, request(null));

    assertInstanceOf(HttpTimeoutException.class, failure);
    assertTrue(pending.isCancelled(), "the exchange is still open");
  }

  @Test
  void anInterruptCancelsTheExchangeAndIsPassedOn() {
    var request = request(null);
    when(wrapped.sendAsync(request, BODY)).thenReturn(pending);
    var client = new BoundedHttpClient(wrapped, HOUR);

    Thread.currentThread().interrupt();
    try {
      assertThrows(InterruptedException.class, () -> client.send(request, BODY));
    } finally {
      Thread.interrupted();
    }

    assertTrue(pending.isCancelled(), "the exchange is still open");
  }

  @Test
  void anIoFailureKeepsItsType() throws Exception {
    var refused = new ConnectException("refused");
    pending.completeExceptionally(refused);

    assertSame(refused, failureOfSend(HOUR, request(null)));
  }

  @Test
  void anyOtherFailureIsReportedAsAnIoFailure() throws Exception {
    var broken = new IllegalStateException("broken");
    pending.completeExceptionally(broken);

    var failure = failureOfSend(HOUR, request(null));

    assertEquals(IOException.class, failure.getClass());
    assertSame(broken, failure.getCause());
  }

  @Test
  void anAsynchronousSendIsTheWrappedClients() {
    var request = request(null);
    HttpResponse.PushPromiseHandler<String> pushes = (_, _, _) -> {};
    when(wrapped.sendAsync(request, BODY)).thenReturn(pending);
    var pushed = new CompletableFuture<HttpResponse<String>>();
    when(wrapped.sendAsync(request, BODY, pushes)).thenReturn(pushed);
    var client = new BoundedHttpClient(wrapped, SHORT);

    assertSame(pending, client.sendAsync(request, BODY));
    assertSame(pushed, client.sendAsync(request, BODY, pushes));
  }

  @Test
  void everySettingIsTheWrappedClients() throws Exception {
    var cookies = Optional.of(mock(CookieHandler.class));
    var proxy = Optional.of(mock(ProxySelector.class));
    var authenticator = Optional.of(mock(Authenticator.class));
    var executor = Optional.of(mock(Executor.class));
    var tls = SSLContext.getDefault();
    var parameters = new SSLParameters();
    when(wrapped.cookieHandler()).thenReturn(cookies);
    when(wrapped.connectTimeout()).thenReturn(Optional.of(SHORT));
    when(wrapped.followRedirects()).thenReturn(HttpClient.Redirect.NEVER);
    when(wrapped.proxy()).thenReturn(proxy);
    when(wrapped.sslContext()).thenReturn(tls);
    when(wrapped.sslParameters()).thenReturn(parameters);
    when(wrapped.authenticator()).thenReturn(authenticator);
    when(wrapped.version()).thenReturn(HttpClient.Version.HTTP_1_1);
    when(wrapped.executor()).thenReturn(executor);
    var client = new BoundedHttpClient(wrapped, HOUR);

    assertSame(cookies, client.cookieHandler());
    assertEquals(Optional.of(SHORT), client.connectTimeout());
    assertEquals(HttpClient.Redirect.NEVER, client.followRedirects());
    assertSame(proxy, client.proxy());
    assertSame(tls, client.sslContext());
    assertSame(parameters, client.sslParameters());
    assertSame(authenticator, client.authenticator());
    assertEquals(HttpClient.Version.HTTP_1_1, client.version());
    assertSame(executor, client.executor());
  }

  @Test
  void stoppingItStopsTheWrappedClient() throws Exception {
    when(wrapped.awaitTermination(SHORT)).thenReturn(true);
    when(wrapped.isTerminated()).thenReturn(true);
    var client = new BoundedHttpClient(wrapped, HOUR);

    client.shutdown();
    client.shutdownNow();

    verify(wrapped).shutdown();
    verify(wrapped).shutdownNow();
    assertTrue(client.awaitTermination(SHORT));
    assertTrue(client.isTerminated());
  }
}
