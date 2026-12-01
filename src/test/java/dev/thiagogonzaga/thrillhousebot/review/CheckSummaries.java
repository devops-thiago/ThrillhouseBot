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
import java.util.List;

/** The check-run summary of a result under the bot's default login, for tests that name none. */
final class CheckSummaries {

  private static final BotIdentity BOT = BotIdentity.from(BotIdentity.DEFAULT_LOGINS);

  private CheckSummaries() {}

  /** On a pull request that carries no inline comment, so no open finding has a thread. */
  static String of(ReviewResult result) {
    return of(result, InlineComments.NONE);
  }

  /** On a pull request that carries {@code inlineComments}, all of them read. */
  static String of(
      ReviewResult result, List<GitHubReviewClient.PullRequestComment> inlineComments) {
    return of(result, new InlineComments(inlineComments, true));
  }

  /** On a pull request whose inline comments were read as {@code inlineComments}. */
  static String of(ReviewResult result, InlineComments inlineComments) {
    return VerdictBuilder.checkSummaryForResult(
        result, BOT, ManifestThreads.onThePullRequest(inlineComments, BOT));
  }
}
