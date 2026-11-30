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

import io.vertx.core.http.HttpClientOptions;
import java.util.concurrent.TimeUnit;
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
}
