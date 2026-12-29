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

import io.vertx.core.http.HttpClientOptions;
import jakarta.ws.rs.ext.ContextResolver;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * Makes the GitHub REST clients give up a connection GitHub has stopped sending on.
 *
 * <p>A REST client's read timeout stops at the response headers: a response whose body stalls after
 * them held the call for as long as the connection stayed open. With these options a connection
 * that carries nothing in either direction for as long as the read timeout is closed, which fails
 * the call waiting on it. The limit is the idle timeout, not the read idle timeout: that one counts
 * from the last byte read even when a request has been written since, so it would close a
 * connection reused late in its quiet time under a request GitHub is about to answer.
 *
 * <p>The time is the global {@code quarkus.rest-client.read-timeout}, 30 seconds unless set. A read
 * timeout set for one client alone is not followed here.
 *
 * <p>Each GitHub REST client names this class in a {@code @RegisterProvider}, which the build
 * reads, so nothing is looked up by name when the application runs. It is never a global
 * {@code @Provider}: the model's client streams and may stay silent for longer than that while the
 * model works.
 */
public class GitHubRestClientOptions implements ContextResolver<HttpClientOptions> {

  static final String READ_TIMEOUT = "quarkus.rest-client.read-timeout";

  /** Quarkus's own default for {@value #READ_TIMEOUT}, in milliseconds. */
  static final int DEFAULT_READ_TIMEOUT_MILLIS = 30_000;

  @Override
  public HttpClientOptions getContext(Class<?> type) {
    return new HttpClientOptions()
        .setIdleTimeoutUnit(TimeUnit.MILLISECONDS)
        .setIdleTimeout((int) silenceLimit().toMillis());
  }

  /**
   * How long a connection may carry nothing before these options close it. A connection that closed
   * under a call sooner than this after the call's request was sent was not closed by them.
   */
  static Duration silenceLimit() {
    return Duration.ofMillis(
        ConfigProvider.getConfig()
            .getOptionalValue(READ_TIMEOUT, Integer.class)
            .orElse(DEFAULT_READ_TIMEOUT_MILLIS));
  }
}
