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
package dev.thiagogonzaga.thrillhousebot.review;

import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import io.quarkus.logging.Log;
import java.util.List;

/** Resolves the review threads a round closes, one at a time, a refusal costing only its thread. */
final class ThreadResolution {

  private ThreadResolution() {}

  /**
   * Resolves one thread; a refusal is logged with GitHub's reason and costs only that thread, whose
   * visible root then goes into {@code refused}.
   */
  static boolean resolveUnlessRefused(
      ReviewThreadService reviewThreadService,
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      ReviewThreadService.ThreadRef thread,
      List<String> refused) {
    var threadId = thread.id();
    try {
      return reviewThreadService.resolve(auth, threadId);
    } catch (GitHubGraphQLException e) {
      if (thread.visibleRootId() != null) {
        refused.add(thread.visibleRootId());
      }
      Log.warnf(
          "GitHub refused to resolve review thread %s on %s/%s #%d: %s%s",
          threadId,
          req.owner(),
          req.repo(),
          req.prNumber(),
          e.refusal(),
          e.isNotPermitted()
              ? " (the App needs " + ReviewThreadService.RESOLVE_PERMISSION + ")"
              : "");
      return false;
    }
  }
}
