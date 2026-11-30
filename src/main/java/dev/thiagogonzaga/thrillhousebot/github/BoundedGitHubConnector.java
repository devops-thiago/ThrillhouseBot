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

import dev.thiagogonzaga.thrillhousebot.config.BoundedHttpClient;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URISyntaxException;
import java.net.http.HttpResponse;
import org.kohsuke.github.connector.GitHubConnector;
import org.kohsuke.github.connector.GitHubConnectorRequest;
import org.kohsuke.github.connector.GitHubConnectorResponse;

/**
 * The transport of the hub4j clients the GitHub App extension builds: its installation clients and
 * the application clients it mints their tokens with.
 *
 * <p>The extension's own connector sets no request timeout and hands hub4j the body as a stream, so
 * a GitHub connection that stalls, before the headers or in the middle of the body, held the caller
 * for as long as the connection stayed open. This one reads the whole body inside the limit of its
 * {@link BoundedHttpClient} and otherwise keeps hub4j's contract: every status is handed back for
 * hub4j to read, and a failure is an {@link IOException}. A request that ran out of time fails with
 * an {@code HttpTimeoutException}, which hub4j does not send again; it repeats only a {@code
 * SocketException}, a {@code SocketTimeoutException} and a failed TLS handshake.
 */
final class BoundedGitHubConnector implements GitHubConnector {

  private final BoundedHttpClient client;

  BoundedGitHubConnector(BoundedHttpClient client) {
    this.client = client;
  }

  @Override
  public GitHubConnectorResponse send(GitHubConnectorRequest request) throws IOException {
    try {
      var sent = GitHubAppConnector.httpRequest(request, request.url().toURI());
      var answer = client.send(sent, HttpResponse.BodyHandlers.ofByteArray());
      return new GitHubAppConnector.BufferedResponse(request, answer);
    } catch (URISyntaxException e) {
      throw new IOException("Invalid URL", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      var interrupted = new InterruptedIOException("interrupted while waiting for GitHub");
      interrupted.initCause(e);
      throw interrupted;
    }
  }
}
