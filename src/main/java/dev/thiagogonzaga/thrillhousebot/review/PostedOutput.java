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
import java.util.Objects;
import java.util.Optional;

/**
 * When what the earlier rounds raised appeared on the pull request (#1897), by the times GitHub
 * gives: the bot's threads and its reviews. A round starts minutes before that, and its start is a
 * time of the bot's own clock, so a comment written while a round ran can be later than the start
 * and still know nothing of what the round raised.
 *
 * <p>A thread appears with its review. The bot attaches threads to a pending review and submits it
 * at the end, and the time GitHub gives a comment is when it was attached.
 */
final class PostedOutput {

  private static final String PENDING = "PENDING";

  /** Something of the bot's on the commit {@code head}, there since {@code at}. */
  private record Post(String head, Instant at) {}

  /** The root comment of a finding's thread, opened at {@code opened}. */
  private record Thread(GitHubReviewClient.PullRequestComment root, Instant opened) {}

  private final Map<String, Thread> newestThreads = new HashMap<>();
  private final Map<Long, GitHubReviewClient.ReviewResponse> reviews = new HashMap<>();
  private final List<Post> posts = new ArrayList<>();
  private final List<Instant> starts;
  private final boolean readInFull;

  private PostedOutput(List<Instant> starts, boolean readInFull) {
    this.starts = starts.stream().filter(Objects::nonNull).sorted().toList();
    this.readInFull = readInFull;
  }

  /** A pull request nothing is known to be posted on, so a round's start is all there is. */
  static PostedOutput none() {
    return new PostedOutput(List.of(), true);
  }

  static PostedOutput of(ReviewContextLoader.ReviewContext ctx, BotIdentity bot) {
    var output =
        new PostedOutput(
            ctx.priorRoundStarts(), ctx.priorReviewsRead() && ctx.inlineCommentsRead().complete());
    for (var review : ctx.priorReviews()) {
      output.reviews.put(review.id(), review);
      if (raisesFindings(review, bot)) {
        timeOf(review).ifPresent(at -> output.add(review.commitId(), at));
      }
    }
    FindingLedger.markedRoots(ctx.inlineComments(), bot)
        .forEach((key, roots) -> roots.forEach(root -> output.addThread(key, root)));
    for (var comment : ctx.conversationComments()) {
      // A review GitHub refused is on the pull request as a comment, which names no commit.
      if (comment.user() != null
          && bot.matches(comment.user().login())
          && comment.body() != null
          && ReadBackMarkers.isRefusedReview(comment.body())) {
        ConversationComments.writtenAt(comment.id(), comment.createdAt())
            .ifPresent(at -> output.add(null, at));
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

  private static Optional<Instant> timeOf(GitHubReviewClient.ReviewResponse review) {
    return ConversationComments.writtenAt(review.id(), review.submittedAt());
  }

  private void add(String head, Instant at) {
    posts.add(new Post(head, at));
  }

  private void addThread(String key, GitHubReviewClient.PullRequestComment root) {
    ConversationComments.writtenAt(root.id(), root.createdAt())
        .map(opened -> new Thread(root, opened))
        .ifPresent(
            thread -> {
              newestThreads.merge(
                  key, thread, (one, other) -> one.opened().isAfter(other.opened()) ? one : other);
              submitted(thread).ifPresent(at -> add(root.originalCommitId(), at));
            });
  }

  /** When the review {@code thread} belongs to was submitted, or it was opened if that is later. */
  private Optional<Instant> submitted(Thread thread) {
    return Optional.ofNullable(reviews.get(thread.root().pullRequestReviewId()))
        .flatMap(PostedOutput::timeOf)
        .map(at -> at.isAfter(thread.opened()) ? at : thread.opened());
  }

  /**
   * When the finding under {@code key}, raised by the round that reviewed {@code head} and started
   * at {@code start}, appeared on the pull request. That is with its newest thread, if that one was
   * opened after the round started: an older thread is an earlier copy's. A finding with no thread
   * of its own appeared with the first thing the round posted. When neither is found though every
   * review and comment was read, the start is all there is.
   *
   * <p>Where what would tell was not read, the finding was there when the next round started: a
   * pull request's rounds run one after the other. So on one with more reviews or comments than a
   * read holds, a comment written after a later review still counts.
   *
   * @param head {@code null} when not known, which any commit answers to
   * @return empty when nothing tells, and a later round may know
   */
  Optional<Instant> appeared(String key, String head, Instant start) {
    var thread = newestThreads.get(key);
    if (thread != null && thread.opened().isAfter(start)) {
      return isPending(thread)
          ? Optional.empty()
          : submitted(thread).or(() -> nextStart(thread.opened()));
    }
    return firstOn(head, start).or(() -> readInFull ? Optional.of(start) : nextStart(start));
  }

  /** When the bot's first output on {@code head} after {@code start} appeared, if it is known. */
  Optional<Instant> firstOn(String head, Instant start) {
    return posts.stream()
        .filter(post -> post.at().isAfter(start))
        .filter(post -> head == null || post.head() == null || head.equalsIgnoreCase(post.head()))
        .map(Post::at)
        .findFirst();
  }

  /** Whether the review {@code thread} belongs to was never submitted, so nobody can see it. */
  private boolean isPending(Thread thread) {
    var review = reviews.get(thread.root().pullRequestReviewId());
    return review != null && PENDING.equals(review.state());
  }

  /** When the first of the prior rounds to start after {@code time} did. */
  private Optional<Instant> nextStart(Instant time) {
    return starts.stream().filter(start -> start.isAfter(time)).findFirst();
  }
}
