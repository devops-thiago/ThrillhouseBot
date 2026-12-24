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

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient.IssueComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.User;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** When what a round raised appeared on the pull request, by what the bot posted (#1897). */
class PostedOutputTest {

  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));
  private static final User BOT_USER = new User("thrillhousebot[bot]");
  private static final User MAINTAINER = new User("maintainer");

  private static final ReviewResponse.Finding RACE =
      FollowUpRounds.finding("high", "high", "src/A.java", 3, "Race", "Both write it.");
  private static final ReviewResponse.Finding OTHER =
      FollowUpRounds.finding("high", "high", "src/B.java", 9, "Leak", "It leaks.");

  private static final String KEY = FollowUpRounds.key(RACE);
  private static final Instant START = Instant.parse("2026-01-01T12:00:00Z");

  private final List<PullRequestComment> comments = new ArrayList<>();
  private final List<dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse>
      reviews = new ArrayList<>();
  private final List<IssueComment> conversation = new ArrayList<>();
  private List<String> heads = List.of("head");
  private boolean reviewsRead = true;
  private boolean commentsRead = true;
  private Map<String, String> raisedHeads = Map.of();
  private List<Instant> starts = List.of(START);

  /** A thread opened at {@code time} and posted alone, which GitHub wraps in a review. */
  private void thread(ReviewResponse.Finding finding, String head, String time) {
    var own = 100L + comments.size();
    reviews.add(posted(own, BOT_USER, "COMMENTED", null, head, time));
    comments.add(comment(finding, head, time, own));
  }

  private static PullRequestComment comment(
      ReviewResponse.Finding finding, String head, String time, Long review) {
    return PullRequestComment.builder(1)
        .path(finding.file())
        .body(SuggestionFormatter.findingMarker(1, finding.file(), finding.line(), finding.title()))
        .user(BOT_USER)
        .originalCommitId(head)
        .createdAt(time)
        .pullRequestReviewId(review)
        .build();
  }

  private static dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse posted(
      long id, User user, String state, String body, String head, String time) {
    return dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.builder(id)
        .user(user)
        .state(state)
        .body(body)
        .commitId(head)
        .submittedAt(time)
        .build();
  }

  private void review(User user, String state, String body, String head, String time) {
    reviews.add(posted(2, user, state, body, head, time));
  }

  private void review(String head, String time) {
    review(BOT_USER, "COMMENTED", "Findings below.", head, time);
  }

  private void says(User user, String body, String time) {
    conversation.add(IssueComments.of(3, body, user, "OWNER", time));
  }

  private ReviewContextLoader.ReviewContext context() {
    return ReviewContextLoader.ReviewContext.builder(
            List.of(), () -> new DiffLineResolver(Map.of()))
        .inlineComments(comments)
        .priorReviews(reviews)
        .priorReviewsRead(reviewsRead)
        .conversationComments(conversation)
        .priorRoundHeads(heads)
        .priorRoundStarts(starts)
        .raisedHeads(raisedHeads)
        .inlineCommentsComplete(commentsRead)
        .build();
  }

  private Optional<Instant> appeared() {
    return PostedOutput.of(context(), BOT).appeared(KEY, "head", START);
  }

  private static Optional<Instant> at(String time) {
    return Optional.of(Instant.parse(time));
  }

  @Test
  void aFindingAppearedWhenItsNewestThreadWasOpened() {
    thread(RACE, "head", "2026-01-01T12:07:00Z");
    thread(RACE, "head", "2026-01-01T12:05:00Z");
    thread(OTHER, "head", "2026-01-01T12:04:00Z");
    review("head", "2026-01-01T12:04:30Z");

    assertEquals(at("2026-01-01T12:07:00Z"), appeared());
  }

  /** The thread there is belongs to an earlier copy, and this one appeared with the review. */
  @Test
  void aThreadFromBeforeTheRoundIsNotThisCopys() {
    thread(RACE, "before", "2026-01-01T11:00:00Z");
    review("head", "2026-01-01T12:06:00Z");
    review("head", "2026-01-01T18:00:00Z");

    assertEquals(at("2026-01-01T12:06:00Z"), appeared());
  }

  /** A round may post its threads one by one, and no review beside them. */
  @Test
  void aFindingWithNoThreadAppearedWithAnotherOfItsRound() {
    thread(OTHER, "head", "2026-01-01T12:05:00Z");

    assertEquals(at("2026-01-01T12:05:00Z"), appeared());
  }

  @Test
  void aReviewGitHubRefusedIsReadFromItsComment() {
    says(BOT_USER, ReadBackMarkers.REFUSED_REVIEW + "\nFindings.", "2026-01-01T12:06:00Z");

    assertEquals(at("2026-01-01T12:06:00Z"), appeared());
  }

  /** None of these is a round posting findings on that commit. */
  @Test
  void otherReviewsAndCommentsSayNothing() {
    review("elsewhere", "2026-01-01T12:01:00Z");
    review(BOT_USER, "APPROVED", "All good.", "head", "2026-01-01T12:01:00Z");
    review(BOT_USER, "COMMENTED", " ", "head", "2026-01-01T12:01:00Z");
    review(BOT_USER, "COMMENTED", null, "head", "2026-01-01T12:01:00Z");
    review(MAINTAINER, "COMMENTED", "Looks odd.", "head", "2026-01-01T12:01:00Z");
    review(null, "COMMENTED", "Looks odd.", "head", "2026-01-01T12:01:00Z");
    review("head", null);
    says(BOT_USER, "A reply.", "2026-01-01T12:01:00Z");
    says(BOT_USER, null, "2026-01-01T12:01:00Z");
    says(MAINTAINER, ReadBackMarkers.REFUSED_REVIEW + "\nQuoted.", "2026-01-01T12:01:00Z");
    says(null, "Gone.", "2026-01-01T12:01:00Z");

    assertEquals(Optional.of(START), appeared());
    review("HEAD", "2026-01-01T12:06:00Z");
    assertEquals(at("2026-01-01T12:06:00Z"), appeared());
  }

  /**
   * The bot attaches its threads to a review and submits it at the end: nobody sees them before,
   * whatever time they were attached at. The same goes for what they tell of the round's others.
   */
  @Test
  void aThreadIsThereOnceItsReviewIsSubmitted() {
    comments.add(comment(RACE, "head", "2026-01-01T12:05:00Z", 2L));
    review("head", "2026-01-01T12:09:00Z");

    assertEquals(at("2026-01-01T12:09:00Z"), appeared());

    comments.clear();
    comments.add(comment(OTHER, "head", "2026-01-01T12:05:00Z", 2L));
    assertEquals(at("2026-01-01T12:09:00Z"), appeared());
  }

  /** A review left pending shows its threads to nobody, whichever round starts next. */
  @Test
  void aThreadOfAReviewNeverSubmittedIsNotThere() {
    comments.add(comment(RACE, "head", "2026-01-01T12:05:00Z", 2L));
    review(BOT_USER, "PENDING", "", "head", null);
    starts = List.of(LATER, START);

    assertEquals(Optional.empty(), appeared());
  }

  private static final Instant LATER = Instant.parse("2026-01-01T18:00:00Z");

  /**
   * The review the thread belongs to is not in the listing, or has no time: it was submitted before
   * the next round started, and before there is one nothing tells when.
   */
  @Test
  void aThreadWhoseReviewIsNotListedWasThereWhenTheNextRoundStarted() {
    for (var review : Arrays.asList(null, 7L, 8L)) {
      comments.clear();
      comments.add(comment(RACE, "head", "2026-01-01T12:05:00Z", review));
      reviews.clear();
      reviews.add(posted(8, BOT_USER, "DISMISSED", "Old.", "head", null));

      starts = List.of(START);
      assertEquals(Optional.empty(), appeared());
      starts = Arrays.asList(null, LATER, START);
      assertEquals(Optional.of(LATER), appeared());
    }
  }

  /** What would tell may be there and not read, so a comment is held back until a later round. */
  @Test
  void theStartTellsNothingUnlessEveryReviewAndCommentWasRead() {
    assertEquals(Optional.of(START), appeared());
    for (var reads : List.of(List.of(false, true), List.of(true, false), List.of(false, false))) {
      reviewsRead = reads.getFirst();
      commentsRead = reads.getLast();

      starts = List.of(START);
      assertEquals(Optional.empty(), appeared());
      starts = List.of(LATER, START);
      assertEquals(Optional.of(LATER), appeared());
    }
  }

  /** The comments were cut off at the limit of a read, and the round's review still tells. */
  @Test
  void aReadCutOffLeavesTheReviewsTime() {
    commentsRead = false;
    review("head", "2026-01-01T12:06:00Z");

    assertEquals(at("2026-01-01T12:06:00Z"), appeared());
  }

  /**
   * An open row says the finding was last raised on another head than the round's: the comment has
   * to be later than what the bot posted there too, if that is known and later.
   */
  @Test
  void aFindingLastRaisedOnAnotherHeadCountsFromItsOutputThere() {
    says(MAINTAINER, "before", "2026-01-01T12:30:00Z");
    says(MAINTAINER, "after", "2026-01-01T14:00:00Z");
    review("head", "2026-01-01T12:05:00Z");
    raisedHeads = Map.of(KEY, "elsewhere");
    assertEquals(List.of("before", "after"), counting(RACE), "nothing found there");

    review("elsewhere", "2026-01-01T13:00:00Z");

    assertEquals(List.of("after"), counting(RACE));
    assertEquals(List.of("before", "after"), counting(OTHER), "no row says so of this one");
    raisedHeads = Map.of(KEY, "head");
    assertEquals(List.of("before", "after"), counting(RACE), "the head the round reviewed");
  }

  private List<String> counting(ReviewResponse.Finding finding) {
    return ConversationComments.of(context(), BOT).since(0, finding).stream()
        .map(IssueComment::body)
        .toList();
  }

  /** The directive counts from when the finding could be read, not from when the round started. */
  @Test
  void aCommentCoversOnlyWhatWasOnThePullRequestWhenItWasWritten() {
    says(MAINTAINER, "while it ran", "2026-01-01T12:01:00Z");
    says(MAINTAINER, "right after", "2026-01-01T12:05:01Z");
    thread(RACE, "head", "2026-01-01T12:05:00Z");
    review("head", "2026-01-01T12:05:00Z");

    for (var known : List.of(List.of("head"), List.<String>of())) {
      heads = known;
      for (var finding : List.of(RACE, OTHER)) {
        assertEquals(List.of("right after"), counting(finding));
      }
    }
  }
}
