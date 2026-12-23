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
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/**
 * Settles the inline comments a round posted on their own, outside a pending review, when the
 * review post that should follow them fails (#1767). A failed round is stored as failed and no
 * later round reads its findings, so a comment it leaves keeps a finding marker nothing tracks. The
 * exception is a round a shutdown interrupted: the next one finds its comments ({@link
 * InterruptedRounds}). A bean, injected into {@link ReviewPublisher}.
 *
 * <p>A refused review whose body the comment fallback posts is no failure: the round counts as
 * posted, and its comments stay as that round's threads. Only a failure that may have landed the
 * review (a timeout, a reset, a 5xx) is looked into. Two reads of the pull request's reviews,
 * {@link #RECHECK_DELAY} apart, decide, since a write whose answer was lost may show up late: when
 * either finds the bot's review for this round, the round counts as posted, as the batched submit
 * counts a review that reads as submitted; when both miss it, the comments are deleted by the ids
 * their own posts returned (one already gone counts as deleted), and the round still fails. When a
 * read fails or the wait is interrupted, or the review was refused and its comment fallback failed
 * too (that comment may carry the body pointing at the threads), nothing is deleted and the failure
 * says how many comments may remain, for the failure notice. So too when a bot review on the head
 * is found but the reviews were not listed before the round began ({@code priorReviewsRead} false):
 * that review may be an earlier round's, so whether this one landed cannot be told. So too when a
 * read that misses it returns a listing at its size limit ({@link
 * ReviewListing#MAX_LISTED_REVIEWS}): past that many reviews the listing may stop short of the
 * newest, this round's among them. A delete that fails is logged and counted the same way, and so
 * is a comment whose post answered without an id ({@link InlineFindingThreads#UNKNOWN_COMMENT}),
 * which no delete can name; neither changes the failure the round reports.
 */
@ApplicationScoped
class StrandedThreads {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String REVIEW_PENDING = "PENDING";
  private static final int NOT_FOUND = 404;

  /** How long the second read of the reviews waits after the first finds none of this round. */
  static final Duration RECHECK_DELAY = Duration.ofSeconds(3);

  private final GitHubReviewClient reviewClient;
  private final BotIdentity botIdentity;
  private final WithdrawalTiming timing;

  /** {@code timing} waits {@link #RECHECK_DELAY} between the two reads. */
  @Inject
  StrandedThreads(
      @RestClient GitHubReviewClient reviewClient,
      BotIdentity botIdentity,
      WithdrawalTiming timing) {
    this.reviewClient = reviewClient;
    this.botIdentity = botIdentity;
    this.timing = timing;
  }

  /**
   * Returns when the review reads as posted despite {@code failure}; otherwise deletes or keeps
   * {@code separateComments} as the class comment says and throws {@code failure}, carrying how
   * many of them may remain.
   */
  void settle(
      ReviewPublisher.PostReviewRequest post,
      List<Long> separateComments,
      ReviewPostException failure) {
    var where = post.owner() + "/" + post.repo() + " #" + post.prNumber();
    if (!failure.mayHaveLanded()) {
      Log.warnf(
          "The review post on %s failed after %d inline comment(s) were posted on their own, and"
              + " its comment fallback may have landed — leaving the comments in place",
          where, separateComments.size());
      throw failure.leavingThreads(separateComments.size());
    }
    // A write whose answer was lost can take a moment to show up in the listing, so the comments go
    // only when a second read, after a short wait, misses the review too.
    if (landed(post, separateComments.size(), failure, where)) {
      return;
    }
    if (!timing.pause(RECHECK_DELAY)) {
      Log.warnf(
          "The wait before reading the reviews on %s again was interrupted — leaving the %d inline"
              + " comment(s) posted on their own",
          where, separateComments.size());
      throw failure.leavingThreads(separateComments.size());
    }
    if (landed(post, separateComments.size(), failure, where)) {
      return;
    }
    var left = 0;
    for (var commentId : separateComments) {
      if (commentId == InlineFindingThreads.UNKNOWN_COMMENT || !deleted(post, commentId, where)) {
        left++;
      }
    }
    Log.infof(
        "The review post on %s did not land — deleted %d of the %d inline comment(s) posted on"
            + " their own",
        where, separateComments.size() - left, separateComments.size());
    throw failure.leavingThreads(left);
  }

  /**
   * Whether one read of the pull request's reviews finds the review this round posted. Throws
   * {@code failure}, with {@code separate} comments left, when the read fails, when a review found
   * cannot be told from one posted before the round began, or when none is found in a listing cut
   * at its size limit ({@link ReviewListing#MAX_LISTED_REVIEWS}), which may have stopped short of
   * it.
   */
  private boolean landed(
      ReviewPublisher.PostReviewRequest post,
      int separate,
      ReviewPostException failure,
      String where) {
    List<GitHubReviewClient.ReviewResponse> reviews;
    try {
      reviews =
          reviewClient.listReviews(post.auth(), ACCEPT, post.owner(), post.repo(), post.prNumber());
    } catch (RuntimeException readFailure) {
      Log.warnf(
          "Could not read the reviews on %s after the review post failed — leaving the %d inline"
              + " comment(s) posted on their own, since the review may hold them",
          where, separate);
      var left = failure.leavingThreads(separate);
      left.addSuppressed(readFailure);
      throw left;
    }
    var earlier =
        post.priorReviews().stream()
            .map(GitHubReviewClient.ReviewResponse::id)
            .collect(Collectors.toSet());
    if (reviews.stream().noneMatch(review -> isThisRoundsReview(review, post, earlier))) {
      if (reviews.size() >= ReviewListing.MAX_LISTED_REVIEWS) {
        // A listing at its size limit may have stopped short of the newest reviews.
        Log.warnf(
            "The reviews on %s were listed up to the listing's limit of %d, so this round's review"
                + " may lie past them — leaving the %d inline comment(s) posted on their own",
            where, ReviewListing.MAX_LISTED_REVIEWS, separate);
        throw failure.leavingThreads(separate);
      }
      return false;
    }
    if (!post.priorReviewsRead()) {
      // #1767: with no earlier listing, the bot review found may be an earlier round's.
      Log.warnf(
          "A bot review with a body is on the head of %s, but the reviews were not listed before"
              + " the round began, so it may be an earlier one — leaving the %d inline comment(s)"
              + " posted on their own",
          where, separate);
      throw failure.leavingThreads(separate);
    }
    Log.infof(
        "The review on %s reads as posted after its post failed — treating it as posted", where);
    return true;
  }

  /**
   * Whether {@code review} can be the one this round posted: the bot's, submitted, on the round's
   * head, with a body, and not among the reviews the round listed before it began. The review
   * GitHub makes around each comment posted on its own has an empty body. The body is not compared
   * with the one sent: a carried notice, the length cap and the read-side cleanup all change it,
   * and a review taken for this one by mistake only keeps comments, while one missed would delete
   * the threads of a review that landed.
   */
  private boolean isThisRoundsReview(
      GitHubReviewClient.ReviewResponse review,
      ReviewPublisher.PostReviewRequest post,
      Set<Long> earlier) {
    return review.user() != null
        && botIdentity.matches(review.user().login())
        && !REVIEW_PENDING.equals(review.state())
        && post.commitSha().equals(review.commitId())
        && review.body() != null
        && !review.body().isBlank()
        && !earlier.contains(review.id());
  }

  private boolean deleted(ReviewPublisher.PostReviewRequest post, long commentId, String where) {
    try {
      reviewClient.deletePullRequestComment(
          post.auth(), ACCEPT, post.owner(), post.repo(), post.prNumber(), commentId);
      return true;
    } catch (RuntimeException e) {
      if (ReviewPublisher.webApplicationFailure(e)
          .filter(gone -> gone.getResponse().getStatus() == NOT_FOUND)
          .isPresent()) {
        // Someone removed it already, which is what the delete was for.
        return true;
      }
      Log.warnf(
          e,
          "Could not delete inline comment %d on %s after the review post failed — it stays with"
              + " no review behind it",
          commentId,
          where);
      return false;
    }
  }
}
