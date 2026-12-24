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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * When what the earlier rounds raised appeared on the pull request (#1897), by the times GitHub
 * gives: the bot's threads and its reviews. A round starts minutes before that, and its start is a
 * time of the bot's own clock, so a comment written while a round ran can be later than the start
 * and still know nothing of what the round raised.
 */
final class PostedOutput {

  /** Something the bot posted on the commit {@code head}. */
  private record Post(String head, Instant at) {}

  private final Map<String, Instant> newestThreads = new HashMap<>();
  private final List<Post> posts = new ArrayList<>();
  private final boolean reviewsRead;

  private PostedOutput(boolean reviewsRead) {
    this.reviewsRead = reviewsRead;
  }

  /** A pull request nothing is known to be posted on, so a round's start is all there is. */
  static PostedOutput none() {
    return new PostedOutput(true);
  }

  static PostedOutput of(ReviewContextLoader.ReviewContext ctx, BotIdentity bot) {
    var output = new PostedOutput(ctx.priorReviewsRead());
    FindingLedger.markedRoots(ctx.inlineComments(), bot)
        .forEach((key, roots) -> roots.forEach(root -> output.addThread(key, root)));
    for (var review : ctx.priorReviews()) {
      if (raisesFindings(review, bot)) {
        output.add(review.commitId(), review.id(), review.submittedAt());
      }
    }
    for (var comment : ctx.conversationComments()) {
      // A review GitHub refused is on the pull request as a comment, which names no commit.
      if (comment.user() != null
          && bot.matches(comment.user().login())
          && comment.body() != null
          && ReadBackMarkers.isRefusedReview(comment.body())) {
        output.add(null, comment.id(), comment.createdAt());
      }
    }
    output.posts.sort(Comparator.comparing(Post::at));
    return output;
  }

  /**
   * Whether {@code review} may be one a round posted with findings: no approval, and none of the
   * empty ones GitHub wraps a single comment or a reply in.
   */
  private static boolean raisesFindings(GitHubReviewClient.ReviewResponse review, BotIdentity bot) {
    return review.user() != null
        && bot.matches(review.user().login())
        && !"APPROVED".equals(review.state())
        && !(review.body() == null || review.body().isBlank());
  }

  private void addThread(String key, GitHubReviewClient.PullRequestComment root) {
    ConversationComments.writtenAt(root.id(), root.createdAt())
        .ifPresent(
            at -> {
              newestThreads.merge(key, at, (one, other) -> one.isAfter(other) ? one : other);
              posts.add(new Post(root.originalCommitId(), at));
            });
  }

  private void add(String head, long id, String time) {
    ConversationComments.writtenAt(id, time).ifPresent(at -> posts.add(new Post(head, at)));
  }

  /**
   * When the finding under {@code key}, raised by the round that reviewed {@code head} and started
   * at {@code start}, appeared on the pull request. That is when its newest thread was opened, if
   * after the round started: an older thread is an earlier copy's. A finding with no thread of its
   * own appeared with the first thing the round posted. With neither to be found, the start is all
   * there is, unless the reviews could not be read this time.
   *
   * @param head {@code null} when not known, which any commit answers to
   * @return empty when nothing tells, and a later round may know
   */
  Optional<Instant> appeared(String key, String head, Instant start) {
    var thread = newestThreads.get(key);
    if (thread != null && thread.isAfter(start)) {
      return Optional.of(thread);
    }
    var first =
        posts.stream()
            .filter(post -> post.at().isAfter(start))
            .filter(
                post -> head == null || post.head() == null || head.equalsIgnoreCase(post.head()))
            .map(Post::at)
            .findFirst();
    return first.isPresent() || !reviewsRead ? first : Optional.of(start);
  }
}
