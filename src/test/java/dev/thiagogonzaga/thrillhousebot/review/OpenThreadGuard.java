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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;

/**
 * {@link FollowUpAnalyzer#withoutOpenThreadDuplicates} over stored rounds and threads alone, with
 * nothing said by a maintainer and no stand-in rule.
 */
final class OpenThreadGuard {

  private OpenThreadGuard() {}

  /**
   * @param priorAiResponses every completed prior round's parsed response, newest first
   */
  static ReviewResponse withoutOpenThreadDuplicates(
      ReviewResponse response,
      List<ReviewResponse> priorAiResponses,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      DiffLineResolver lineResolver,
      Map<String, String> renameTargets,
      BotIdentity botIdentity) {
    return FollowUpAnalyzer.withoutOpenThreadDuplicates(
        response,
        ReviewContextLoader.ReviewContext.builder(List.of(), () -> lineResolver)
            .priorAiResponses(priorAiResponses)
            .inlineComments(inlineComments)
            .build(),
        lineResolver,
        renameTargets,
        botIdentity,
        (finding, round) -> false);
  }
}
