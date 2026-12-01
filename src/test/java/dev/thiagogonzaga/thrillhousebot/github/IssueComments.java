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

import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient.IssueComment;

/**
 * Conversation comments for tests, as GitHub's answer gives them: the text is what came in, and the
 * record cuts its own copy. A field a test has no use for is left as an answer without it.
 */
public final class IssueComments {

  private IssueComments() {}

  /** A comment whose id nothing reads, with no author association and no creation time. */
  public static IssueComment of(String body, GitHubReviewClient.ReviewResponse.User user) {
    return of(0, body, user);
  }

  /** A comment with no author association, which reads as not able to write. */
  public static IssueComment of(long id, String body, GitHubReviewClient.ReviewResponse.User user) {
    return of(id, body, user, null);
  }

  /** A comment with no creation time. */
  public static IssueComment of(
      long id, String body, GitHubReviewClient.ReviewResponse.User user, String authorAssociation) {
    return of(id, body, user, authorAssociation, null);
  }

  public static IssueComment of(
      long id,
      String body,
      GitHubReviewClient.ReviewResponse.User user,
      String authorAssociation,
      String createdAt) {
    return new IssueComment(id, body, user, authorAssociation, createdAt, null);
  }
}
