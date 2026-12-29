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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.SSLContext;

/**
 * A loopback stand-in for the GitHub REST API: routes are keyed by method and path, every request
 * is kept, and an unrouted one is answered 404.
 */
public final class GitHubStub implements AutoCloseable {

  private static final String RECEIVED_PATH = "/__received";

  public record Received(String method, String uri, String authorization, String body) {}

  @FunctionalInterface
  public interface Answer {
    void to(HttpExchange exchange) throws IOException;
  }

  private final HttpServer server;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final Map<String, Answer> routes = new ConcurrentHashMap<>();
  private volatile Function<Received, Answer> unrouted =
      _ -> json(404, "{\"message\":\"Not Found\"}");
  private final List<Received> received = new CopyOnWriteArrayList<>();
  private final CountDownLatch closed = new CountDownLatch(1);

  private GitHubStub(HttpServer server) {
    this.server = server;
  }

  public static GitHubStub start() {
    try {
      return serving(HttpServer.create(anyLoopbackPort(), 0));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** A stub that answers over HTTPS with the certificate of {@code tls}. */
  public static GitHubStub start(SSLContext tls) {
    try {
      var server = HttpsServer.create(anyLoopbackPort(), 0);
      server.setHttpsConfigurator(new HttpsConfigurator(tls));
      return serving(server);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static InetSocketAddress anyLoopbackPort() {
    return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
  }

  private static GitHubStub serving(HttpServer server) {
    var stub = new GitHubStub(server);
    server.createContext("/", stub::handle);
    server.setExecutor(stub.executor);
    server.start();
    return stub;
  }

  public String url() {
    var scheme = server instanceof HttpsServer ? "https://" : "http://";
    return scheme + server.getAddress().getHostString() + ":" + server.getAddress().getPort();
  }

  public GitHubStub on(String methodAndPath, Answer answer) {
    routes.put(methodAndPath, answer);
    return this;
  }

  /** Answers every request no route names, from what was asked. */
  public GitHubStub otherwise(Function<Received, Answer> answer) {
    unrouted = answer;
    return this;
  }

  public List<Received> received() {
    return List.copyOf(received);
  }

  /** Asks a stub running in another class loader what it got, one request per line. */
  static List<String> receivedBy(String url) throws IOException, InterruptedException {
    try (var client = HttpClient.newHttpClient()) {
      var request = HttpRequest.newBuilder(URI.create(url + RECEIVED_PATH)).build();
      return client.send(request, HttpResponse.BodyHandlers.ofString()).body().lines().toList();
    }
  }

  public static Answer json(int status, String body, String... headers) {
    return exchange -> {
      for (var i = 0; i < headers.length; i += 2) {
        exchange.getResponseHeaders().add(headers[i], headers[i + 1]);
      }
      send(exchange, status, body.getBytes(StandardCharsets.UTF_8));
    };
  }

  static Answer gzipped(int status, String body) {
    return exchange -> {
      var bytes = new ByteArrayOutputStream();
      try (var gzip = new GZIPOutputStream(bytes)) {
        gzip.write(body.getBytes(StandardCharsets.UTF_8));
      }
      exchange.getResponseHeaders().add("Content-Encoding", "gzip");
      send(exchange, status, bytes.toByteArray());
    };
  }

  /** Reads the request and never answers it. */
  public Answer silent() {
    return _ -> awaitClose();
  }

  /** Sends the response headers and then never the body they announce. */
  public Answer stalledBody() {
    return exchange -> {
      exchange.sendResponseHeaders(200, 100);
      exchange.getResponseBody().flush();
      awaitClose();
    };
  }

  private void awaitClose() {
    try {
      closed.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private static void send(HttpExchange exchange, int status, byte[] body) throws IOException {
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, body.length);
    exchange.getResponseBody().write(body);
    exchange.close();
  }

  private void handle(HttpExchange exchange) throws IOException {
    var path = exchange.getRequestURI().getPath();
    if (RECEIVED_PATH.equals(path)) {
      var lines = new StringBuilder();
      received.forEach(
          r -> lines.append(r.method() + " " + r.uri() + " " + r.authorization() + "\n"));
      send(exchange, 200, lines.toString().getBytes(StandardCharsets.UTF_8));
      return;
    }
    var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    var request =
        new Received(
            exchange.getRequestMethod(),
            exchange.getRequestURI().toString(),
            exchange.getRequestHeaders().getFirst("Authorization"),
            body);
    received.add(request);
    var route = routes.get(exchange.getRequestMethod() + " " + path);
    (route != null ? route : unrouted.apply(request)).to(exchange);
  }

  @Override
  public void close() {
    closed.countDown();
    server.stop(0);
    executor.shutdownNow();
  }
}
