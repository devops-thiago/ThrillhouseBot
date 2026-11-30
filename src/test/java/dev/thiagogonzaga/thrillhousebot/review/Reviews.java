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
   * The review was posted, for the head its request names; blank for a request that names none, and
   * for the call a test makes with a matcher while it stubs the method again.
   */
  static Optional<String> posted(InvocationOnMock invocation) {
    ReviewOrchestrator.ReviewRequest request = invocation.getArgument(0);
    return Optional.of(request == null || request.commitSha() == null ? "" : request.commitSha());
  }

  /** The review failed or stood down before it posted. */
  static Optional<String> notPosted() {
    return Optional.empty();
  }
}
