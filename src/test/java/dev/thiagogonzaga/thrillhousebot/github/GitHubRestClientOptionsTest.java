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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.http.HttpClientOptions;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.junit.jupiter.api.Test;

/**
 * The options on their own, with no read timeout configured. {@link StalledGitHubWiringTest} sets
 * one and runs a REST client against a body that never arrives.
 */
class GitHubRestClientOptionsTest {

  @Test
  void aConnectionQuietInBothDirectionsForTheDefaultReadTimeoutIsClosed() {
    var options = new GitHubRestClientOptions().getContext(HttpClientOptions.class);

    assertEquals(30_000, options.getIdleTimeout());
    assertEquals(TimeUnit.MILLISECONDS, options.getIdleTimeoutUnit());
    // Counted from the last read alone, a reused connection is closed under a healthy request.
    assertEquals(0, options.getReadIdleTimeout());
  }

  private static final Set<String> GITHUB_CONFIG_KEYS = Set.of("github-api", "github-graphql");

  /** Every class under {@code src/main/java} whose source declares a REST client. */
  private static List<Class<?>> restClients() throws IOException {
    var root = Path.of("src", "main", "java");
    try (var files = Files.walk(root)) {
      return files
          .filter(file -> file.toString().endsWith(".java"))
          .filter(file -> read(file).contains("@RegisterRestClient"))
          .map(file -> root.relativize(file).toString())
          .map(name -> name.substring(0, name.length() - ".java".length()))
          .<Class<?>>map(name -> load(name.replace(File.separatorChar, '.')))
          .toList();
    }
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Class<?> load(String name) {
    try {
      return Class.forName(name);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  private static boolean carriesTheOptions(Class<?> client) {
    return Arrays.stream(client.getAnnotationsByType(RegisterProvider.class))
        .anyMatch(provider -> provider.value() == GitHubRestClientOptions.class);
  }

  /**
   * The options reach a client only through its own {@code @RegisterProvider}, so a client added
   * without one would wait on a stalled body with no limit, and the wiring test can only exercise
   * the clients that exist.
   */
  @Test
  void everyGitHubRestClientCarriesTheOptions() throws IOException {
    var gitHubClients =
        restClients().stream()
            .filter(
                client ->
                    GITHUB_CONFIG_KEYS.contains(
                        client.getAnnotation(RegisterRestClient.class).configKey()))
            .toList();

    assertTrue(gitHubClients.size() >= 8, () -> "the scan found only " + gitHubClients);
    assertEquals(
        List.of(),
        gitHubClients.stream()
            .filter(client -> !carriesTheOptions(client))
            .map(Class::getSimpleName)
            .sorted()
            .toList(),
        "REST clients without @RegisterProvider(GitHubRestClientOptions.class)");
  }
}
