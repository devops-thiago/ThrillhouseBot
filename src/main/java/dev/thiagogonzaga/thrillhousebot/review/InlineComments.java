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

import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import java.util.List;

/**
 * The pull request's inline comments as a round read them, and whether that read is known to hold
 * every one of them. A read that failed holds none and is not complete; a read that stopped at the
 * client's page limit holds what it reached and is not complete either.
 *
 * <p>The difference matters where a comment is looked for and not found. In a complete read that
 * settles it: the comment is not on the pull request. In any other read it settles nothing, and the
 * answer is unknown ({@link ManifestThreads.Presence#UNKNOWN}). A comment that is found is found,
 * whatever the read left out.
 *
 * @param comments the comments read, oldest first; empty when the read failed
 * @param complete whether {@code comments} is known to be all of them
 */
public record InlineComments(
    List<GitHubReviewClient.PullRequestComment> comments, boolean complete) {

  /** A pull request whose inline comments no round has a use for: it is known to need none. */
  public static final InlineComments NONE = new InlineComments(List.of(), true);

  /** A read that failed: nothing was read, so finding nothing in it settles nothing. */
  public static final InlineComments UNREAD = new InlineComments(List.of(), false);

  public InlineComments {
    comments = List.copyOf(comments);
  }

  /** {@code comments} as a read known to hold every inline comment of the pull request. */
  public static InlineComments complete(List<GitHubReviewClient.PullRequestComment> comments) {
    return new InlineComments(comments, true);
  }
}
