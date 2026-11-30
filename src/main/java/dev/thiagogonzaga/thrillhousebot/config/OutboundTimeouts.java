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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Refuses a time limit on outbound calls that would switch the limit off or fail every call: the
 * bot's own two HTTP timeouts, and the REST clients' read timeout, which is also how long a GitHub
 * REST connection may stay silent ({@code GitHubRestClientOptions}). Zero means no limit to the
 * libraries underneath, and Vert.x refuses a negative one only when the first client is built.
 */
final class OutboundTimeouts {

  static final String REST_READ_TIMEOUT = "quarkus.rest-client.read-timeout";

  private OutboundTimeouts() {}

  /** What is wrong with the outbound time limits, empty when they can be used. */
  static List<String> problems(
      ThrillhouseConfig config, Function<String, Optional<String>> property) {
    var problems = new ArrayList<String>();
    requireAboveZero(
        problems,
        config.httpConnectTimeout(),
        "HTTP_CONNECT_TIMEOUT",
        "thrillhousebot.http-connect-timeout");
    requireAboveZero(
        problems,
        config.httpRequestTimeout(),
        "HTTP_REQUEST_TIMEOUT",
        "thrillhousebot.http-request-timeout");
    var readTimeout = property.apply(REST_READ_TIMEOUT).map(String::strip).orElse("");
    if (!readTimeout.isEmpty() && !isPositiveMillis(readTimeout)) {
      problems.add(
          REST_READ_TIMEOUT
              + " must be a whole number of milliseconds between 1 and "
              + Integer.MAX_VALUE);
    }
    return problems;
  }

  private static void requireAboveZero(
      List<String> problems, Duration timeout, String env, String key) {
    if (!timeout.isPositive()) {
      problems.add(env + " must be above 0 (" + key + "): " + timeout);
    }
  }

  private static boolean isPositiveMillis(String value) {
    try {
      return Integer.parseInt(value) > 0;
    } catch (NumberFormatException _) {
      return false;
    }
  }
}
