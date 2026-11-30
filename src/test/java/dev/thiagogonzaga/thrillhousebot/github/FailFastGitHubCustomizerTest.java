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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.kohsuke.github.GitHubAbuseLimitHandler;
import org.kohsuke.github.GitHubBuilder;
import org.kohsuke.github.GitHubRateLimitHandler;
import org.kohsuke.github.connector.GitHubConnector;
import org.mockito.ArgumentCaptor;

class FailFastGitHubCustomizerTest {

  private static FailFastGitHubCustomizer customizer() {
    var config = mock(ThrillhouseConfig.class);
    when(config.httpRequestTimeout()).thenReturn(Duration.ofSeconds(10));
    return new FailFastGitHubCustomizer(() -> mock(HttpClient.class), config);
  }

  private static GitHubBuilder builder() {
    var builder = mock(GitHubBuilder.class);
    when(builder.withRateLimitHandler(any(GitHubRateLimitHandler.class))).thenReturn(builder);
    when(builder.withAbuseLimitHandler(any(GitHubAbuseLimitHandler.class))).thenReturn(builder);
    return builder;
  }

  private static GitHubConnector connectorOn(GitHubBuilder builder) {
    var connector = ArgumentCaptor.forClass(GitHubConnector.class);
    verify(builder).withConnector(connector.capture());
    return connector.getValue();
  }

  @Test
  void installationAndApplicationClientsFailOnALimitInsteadOfWaiting() {
    var customizer = customizer();
    for (var forApplication : new boolean[] {false, true}) {
      var builder = builder();

      if (forApplication) {
        customizer.customizeApplicationClient(builder);
      } else {
        customizer.customize(builder);
      }

      verify(builder).withRateLimitHandler(GitHubRateLimitHandler.FAIL);
      verify(builder).withAbuseLimitHandler(GitHubAbuseLimitHandler.FAIL);
    }
  }

  /**
   * This test used to pin that only the App API's application clients got a connector, and every
   * other client kept the extension's, which has no time limit. Those clients are the ones a
   * stalled GitHub connection held, so each now gets the bounded connector.
   */
  @Test
  void everyClientTheExtensionBuildsForItselfGetsTheBoundedConnector() {
    var customizer = customizer();
    var installation = builder();
    var application = builder();

    customizer.customize(installation);
    customizer.customizeApplicationClient(application);

    assertInstanceOf(BoundedGitHubConnector.class, connectorOn(installation));
    assertSame(connectorOn(installation), connectorOn(application));
  }

  @Test
  void onlyTheApplicationClientsAskedForByTheAppApiGetItsConnector() {
    var customizer = customizer();
    var installation = builder();
    var application = builder();
    var connector = mock(GitHubConnector.class);

    ScopedValue.where(GitHubAppApi.CONNECTOR, connector)
        .run(
            () -> {
              customizer.customize(installation);
              customizer.customizeApplicationClient(application);
            });

    assertInstanceOf(BoundedGitHubConnector.class, connectorOn(installation));
    assertSame(connector, connectorOn(application));
  }
}
