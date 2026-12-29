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

import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.Map;
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import tools.jackson.databind.JsonNode;

/**
 * Minimal GitHub GraphQL access for the operations the REST API does not expose — resolving review
 * threads in particular.
 */
@RegisterRestClient(configKey = "github-graphql")
@RegisterProvider(GitHubErrorLogger.class)
@RegisterProvider(GitHubRestClientOptions.class)
public interface GitHubGraphQLClient {

  /** One HTTP attempt at a GraphQL operation. Callers want {@link #execute} instead. */
  @POST
  @Produces(MediaType.APPLICATION_JSON)
  @Consumes(MediaType.APPLICATION_JSON)
  JsonNode executeOnce(@HeaderParam("Authorization") String auth, GraphQLRequest request);

  /**
   * Runs a GraphQL query, or a mutation that sets a state, minting a fresh installation token and
   * repeating the call once when GitHub rejects the credential (#626). Thread resolution runs at
   * the very end of a review — exactly where a token read at its start has expired — and a 401 is
   * decided before the operation runs, so repeating it can neither resolve a thread twice nor skip
   * one.
   *
   * <p>It is also repeated on a 502, 503, 504 or a 500 with no body ({@link GitHubIdempotentRetry},
   * #1799), which may have run the operation, so the caller decides whether that is safe; the one
   * endpoint serves queries and mutations alike. A query is. So is {@code resolveReviewThread}: it
   * sets a state, so a repeat after a first attempt that landed sets the same state again and
   * creates nothing; the caller reads the answer's {@code isResolved} either way. The same holds
   * for the one repeat on a fresh connection when GitHub closed the pooled one before answering
   * (#1851). A mutation that creates content, such as {@code addPullRequestReviewThread}, must not
   * come through here: it runs {@link #executeOnce} inside {@link GitHubWriteRetry#call(String,
   * String, java.util.function.Function)}, which does not repeat a 5xx. {@code minimizeComment}
   * runs inside {@link GitHubWriteRetry#callIdempotent}, for its throttle backoff and pacing.
   */
  default JsonNode execute(String auth, GraphQLRequest request) {
    return GitHubIdempotentRetry.DEFAULT.retrying(
        "GraphQL operation", auth, credential -> executeOnce(credential, request));
  }

  @RegisterForReflection
  record GraphQLRequest(String query, Map<String, Object> variables) {
    public GraphQLRequest {
      variables = Map.copyOf(variables != null ? variables : Map.of());
    }
  }
}
