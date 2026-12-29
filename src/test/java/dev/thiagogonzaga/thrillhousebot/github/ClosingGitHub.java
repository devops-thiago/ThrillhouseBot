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

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

/**
 * A loopback GitHub that keeps each connection open between requests, as GitHub does, and drops a
 * connection it has already answered on under the first request that carries a given {@code
 * Authorization} header holding {@link #CLOSE_REUSED}: the request is read and the socket closed
 * with no answer. That is what a client sees when it sends on a pooled connection the other side
 * has just closed. Every later request with that header is answered.
 *
 * <p>{@link com.sun.net.httpserver.HttpServer} cannot close a connection without answering, so this
 * speaks HTTP/1.1 itself: one request at a time, a {@code Content-Length} body, a JSON answer.
 */
final class ClosingGitHub implements AutoCloseable {

  /** In the {@code Authorization} header: drop the connection when it is a reused one. */
  static final String CLOSE_REUSED = "close-reused";

  /** In the {@code Authorization} header: read the request and never answer it. */
  static final String SILENT = "silent";

  private static final String RECEIVED_PATH = "/__received";

  /** One request as it arrived: its first line, credential, connection and body. */
  record Request(String line, String authorization, int connection, String body) {}

  private final ServerSocket server;
  private final List<Request> received = new CopyOnWriteArrayList<>();
  private final Set<String> dropped = ConcurrentHashMap.newKeySet();
  private final CountDownLatch closed = new CountDownLatch(1);
  private int connections;

  private ClosingGitHub(ServerSocket server) {
    this.server = server;
  }

  static ClosingGitHub start() {
    try {
      var github = new ClosingGitHub(new ServerSocket(0, 50, InetAddress.getLoopbackAddress()));
      Thread.ofVirtual().start(github::accept);
      return github;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  String url() {
    return "http://" + server.getInetAddress().getHostAddress() + ":" + server.getLocalPort();
  }

  /**
   * Asks a server started in another class loader (a test profile's) which requests carried {@code
   * token}: one {@code connection request-line} pair per request, in arrival order.
   */
  static List<String> receivedWith(String url, String token)
      throws IOException, InterruptedException {
    try (var client = HttpClient.newHttpClient()) {
      var request = HttpRequest.newBuilder(URI.create(url + RECEIVED_PATH)).build();
      return client
          .send(request, HttpResponse.BodyHandlers.ofString())
          .body()
          .lines()
          .filter(line -> line.contains(token))
          .toList();
    }
  }

  private void accept() {
    while (!server.isClosed()) {
      try {
        var socket = server.accept();
        int connection;
        synchronized (this) {
          connection = ++connections;
        }
        Thread.ofVirtual().start(() -> serve(socket, connection));
      } catch (IOException _) {
        // Closed by close(): the loop ends.
      }
    }
  }

  private void serve(Socket socket, int connection) {
    try (socket) {
      var in = new BufferedInputStream(socket.getInputStream());
      var answered = 0;
      while (true) {
        var request = read(in, connection);
        if (request == null) {
          return;
        }
        if (request.line().startsWith("GET " + RECEIVED_PATH)) {
          report(socket);
          return;
        }
        received.add(request);
        var auth = String.valueOf(request.authorization());
        if (auth.contains(SILENT)) {
          closed.await();
          return;
        }
        if (answered > 0 && auth.contains(CLOSE_REUSED) && dropped.add(auth)) {
          return;
        }
        var body = answer(request).getBytes(StandardCharsets.UTF_8);
        var head =
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                + body.length
                + "\r\n\r\n";
        var out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
        answered++;
      }
    } catch (IOException _) {
      // The client went away.
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private void report(Socket socket) throws IOException {
    var lines = new StringBuilder();
    received.forEach(
        r ->
            lines
                .append(r.connection())
                .append(' ')
                .append(r.authorization())
                .append(' ')
                .append(r.line())
                .append('\n'));
    var body = lines.toString().getBytes(StandardCharsets.UTF_8);
    var head =
        "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " + body.length + "\r\n\r\n";
    var out = socket.getOutputStream();
    out.write(head.getBytes(StandardCharsets.US_ASCII));
    out.write(body);
    out.flush();
  }

  private static String answer(Request request) {
    if (request.body().contains("minimizeComment")) {
      return "{\"data\":{\"minimizeComment\":{\"minimizedComment\":{\"isMinimized\":true}}}}";
    }
    if (request.line().startsWith("POST /api/graphql")) {
      return "{\"data\":{\"viewer\":{\"login\":\"b\"}}}";
    }
    if (request.line().startsWith("GET /api/v3/app ")) {
      return "{\"id\":12345}";
    }
    if (request.line().contains("/check-runs")) {
      return "{\"total_count\":0,\"check_runs\":[]}";
    }
    return "{\"id\":1,\"name\":\"repo\",\"full_name\":\"octo/repo\"}";
  }

  /** The next request on the connection, or {@code null} once the client closed it. */
  private static Request read(InputStream in, int connection) throws IOException {
    var line = line(in);
    if (line == null || line.isEmpty()) {
      return null;
    }
    String authorization = null;
    var length = 0;
    for (var header = line(in); header != null && !header.isEmpty(); header = line(in)) {
      var colon = header.indexOf(':');
      var name = header.substring(0, colon).trim().toLowerCase(Locale.ROOT);
      var value = header.substring(colon + 1).trim();
      if ("authorization".equals(name)) {
        authorization = value;
      } else if ("content-length".equals(name)) {
        length = Integer.parseInt(value);
      }
    }
    var body = new String(in.readNBytes(length), StandardCharsets.UTF_8);
    return new Request(line, authorization, connection, body);
  }

  private static String line(InputStream in) throws IOException {
    var bytes = new ByteArrayOutputStream();
    for (var b = in.read(); b != -1; b = in.read()) {
      if (b == '\n') {
        return bytes.toString(StandardCharsets.US_ASCII).stripTrailing();
      }
      bytes.write(b);
    }
    return bytes.size() == 0 ? null : bytes.toString(StandardCharsets.US_ASCII);
  }

  @Override
  public void close() {
    closed.countDown();
    try {
      server.close();
    } catch (IOException _) {
      // Nothing left to release.
    }
  }
}
