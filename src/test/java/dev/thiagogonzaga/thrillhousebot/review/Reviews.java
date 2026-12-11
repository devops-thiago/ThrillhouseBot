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
package dev.thiagogonzaga.thrillhousebot.review;

import java.util.Optional;
import org.mockito.invocation.InvocationOnMock;

/** What a stubbed {@link ReviewOrchestrator#review} answers in the dispatcher's tests. */
final class Reviews {

  private Reviews() {}

  /**
   * The review was posted, of its request as it came, for the head its request names; blank for a
   * request that names none. Empty for the call a test makes with a matcher while it stubs the
   * method again, whose answer is not used.
   */
  static Optional<ReviewOrchestrator.ReviewRequest> posted(InvocationOnMock invocation) {
    ReviewOrchestrator.ReviewRequest request = invocation.getArgument(0);
    if (request == null) {
      return Optional.empty();
    }
    return posted(request, request.commitSha() == null ? "" : request.commitSha());
  }

  /**
   * The review of {@code request} was posted, for {@code head}: the one it read, for a request that
   * names none, such as a manual {@code /review}. Its title, description and base are the ones the
   * request carries.
   */
  static Optional<ReviewOrchestrator.ReviewRequest> posted(
      ReviewOrchestrator.ReviewRequest request, String head) {
    return Optional.of(
        new ReviewOrchestrator.ReviewRequest(
            request.owner(),
            request.repo(),
            request.prNumber(),
            head,
            request.prTitle(),
            request.prDescription(),
            request.baseSha(),
            request.defaultBranch(),
            request.installationId(),
            request.repositoryId(),
            request.isManualTrigger(),
            request.baseRef(),
            request.forceSummary()));
  }

  /** The review failed or stood down before it posted. */
  static Optional<ReviewOrchestrator.ReviewRequest> notPosted() {
    return Optional.empty();
  }
}
