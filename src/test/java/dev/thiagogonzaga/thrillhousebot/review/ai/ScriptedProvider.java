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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.thiagogonzaga.thrillhousebot.TestDelays;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * A loopback chat-completions provider whose answer is written in the prompt: {@link #answering}
 * writes the marker, and the provider sends back the bytes it holds, one SSE block at a time. A
 * test profile starts it in another class loader than the test runs in, so the two share nothing
 * but HTTP.
 */
final class ScriptedProvider implements AutoCloseable {

  private static final Pattern SCRIPT = Pattern.compile("\\[\\[script:(\\d+):([\\w=-]*)]]");

  private static final Pattern STREAMED = Pattern.compile("\"stream\"\\s*:\\s*true");

  private final HttpServer server;

  private ScriptedProvider(HttpServer server) {
    this.server = server;
  }

  static ScriptedProvider start() {
    try {
      var provider =
          new ScriptedProvider(HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0));
      provider.server.createContext("/", provider::serve);
      provider.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
      provider.server.start();
      return provider;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  /** The prompt text that makes the provider answer with {@code body}. */
  static String answering(String body) {
    return answeringThenPinging(body, 0);
  }

  /** The same, and a streamed answer goes on with keep-alive comments for {@code seconds}. */
  static String answeringThenPinging(String body, int seconds) {
    return "[[script:" + seconds + ":" + encoded(body) + "]]";
  }

  private static String encoded(String body) {
    return Base64.getUrlEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8));
  }

  private void serve(HttpExchange exchange) throws IOException {
    var request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    var script = SCRIPT.matcher(request);
    if (!script.find()) {
      // Every other caller: a success whose body is blank.
      send(exchange, "  ");
      return;
    }
    var body = new String(Base64.getUrlDecoder().decode(script.group(2)), StandardCharsets.UTF_8);
    if (!STREAMED.matcher(request).find()) {
      send(exchange, body);
      return;
    }
    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
    exchange.sendResponseHeaders(200, 0);
    try (var out = exchange.getResponseBody()) {
      for (var block : body.splitWithDelimiters("\n\n", 0)) {
        write(out, block);
      }
      var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(Long.parseLong(script.group(1)));
      while (System.nanoTime() < end && TestDelays.simulateLatency(20)) {
        write(out, ": ping\n\n");
      }
    }
  }

  private static void send(HttpExchange exchange, String body) throws IOException {
    var bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, bytes.length);
    try (var out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  private static void write(OutputStream out, String text) throws IOException {
    out.write(text.getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
