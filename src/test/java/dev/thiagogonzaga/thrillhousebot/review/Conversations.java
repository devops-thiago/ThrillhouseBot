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

import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient.IssueComment;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** The pull request conversation for tests whose rounds have no times of their own. */
final class Conversations {

  private static final String WRITTEN = "2026-06-01T00:00:00Z";

  private Conversations() {}

  /** Nobody said anything. */
  static ConversationComments silent() {
    return afterEveryRound(List.of());
  }

  /** {@code comments}, each written after every prior round started. */
  static ConversationComments afterEveryRound(List<IssueComment> comments) {
    return of(timed(comments), starts());
  }

  /**
   * {@code comments} against rounds that started at {@code starts}, newest first, with nothing
   * found of what they posted.
   */
  static ConversationComments of(List<IssueComment> comments, List<Instant> starts) {
    return new ConversationComments(
        comments,
        starts.stream().map(start -> new ConversationComments.Round(null, start)).toList(),
        Map.of(),
        Map.of(),
        PostedOutput.none());
  }

  /** The start of as many rounds as a test has, all before {@link #timed}'s time. */
  static List<Instant> starts() {
    return Collections.nCopies(20, Instant.EPOCH);
  }

  /** {@code comments}, each written after every round in {@link #starts}. */
  static List<IssueComment> timed(List<IssueComment> comments) {
    return comments.stream().map(Conversations::timed).toList();
  }

  private static IssueComment timed(IssueComment comment) {
    return new IssueComment(
        comment.id(),
        comment.rawBody(),
        comment.user(),
        comment.authorAssociation(),
        WRITTEN,
        null);
  }
}
