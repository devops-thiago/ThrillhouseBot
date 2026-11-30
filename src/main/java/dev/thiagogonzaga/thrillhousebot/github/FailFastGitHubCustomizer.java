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
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import io.quarkiverse.githubapp.GitHubCustomizer;
import io.quarkiverse.githubapp.JavaHttpClientFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.kohsuke.github.GitHubAbuseLimitHandler;
import org.kohsuke.github.GitHubBuilder;
import org.kohsuke.github.GitHubRateLimitHandler;
import org.kohsuke.github.connector.GitHubConnector;

/**
 * Makes the GitHub App extension's clients fail instead of waiting: on a rate or secondary limit,
 * and on a GitHub connection that stalls. hub4j's default handlers sleep until the limit resets, up
 * to an hour, and the extension's connector sets no request timeout; either would hold a review or
 * a dashboard request open, and every caller already treats a failed read as unavailable.
 *
 * <p>Every client the extension builds gets {@link BoundedGitHubConnector}, which ends a request
 * within {@code HTTP_REQUEST_TIMEOUT}: the installation clients, and the application clients the
 * extension builds for itself to mint the tokens behind them. Its HTTP client comes from the
 * extension's own factory, so the proxy and tracing set up there still apply. The application
 * clients {@link GitHubAppApi} asks for get {@link GitHubAppConnector} instead.
 *
 * <p>This stays the application's only {@link GitHubCustomizer}: the extension uses one only when
 * exactly one bean exists, so a second would switch both off without an error.
 */
@ApplicationScoped
public class FailFastGitHubCustomizer implements GitHubCustomizer {

  private final GitHubConnector bounded;

  @Inject
  public FailFastGitHubCustomizer(JavaHttpClientFactory clients, ThrillhouseConfig config) {
    this.bounded =
        new BoundedGitHubConnector(
            new BoundedHttpClient(clients.create(), config.httpRequestTimeout()));
  }

  @Override
  public void customize(GitHubBuilder builder) {
    failFast(builder);
    builder.withConnector(bounded);
  }

  @Override
  public void customizeApplicationClient(GitHubBuilder builder) {
    failFast(builder);
    builder.withConnector(
        GitHubAppApi.CONNECTOR.isBound() ? GitHubAppApi.CONNECTOR.get() : bounded);
  }

  static void failFast(GitHubBuilder builder) {
    builder
        .withRateLimitHandler(GitHubRateLimitHandler.FAIL)
        .withAbuseLimitHandler(GitHubAbuseLimitHandler.FAIL);
  }
}
