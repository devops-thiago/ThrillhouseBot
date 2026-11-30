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

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import java.net.http.HttpClient;

@ApplicationScoped
public class HttpClientProducer {

  private final ThrillhouseConfig config;

  @Inject
  public HttpClientProducer(ThrillhouseConfig config) {
    this.config = config;
  }

  /**
   * The shared outbound client. A {@code send} through it ends within the request's own timeout, or
   * {@code HTTP_REQUEST_TIMEOUT} when the request sets none, the response body included.
   */
  @Produces
  @ApplicationScoped
  HttpClient httpClient() {
    return new BoundedHttpClient(
        HttpClient.newBuilder().connectTimeout(config.httpConnectTimeout()).build(),
        config.httpRequestTimeout());
  }
}
