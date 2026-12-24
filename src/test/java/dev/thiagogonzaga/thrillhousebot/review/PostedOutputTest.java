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

  private void thread(ReviewResponse.Finding finding, String head, String time) {
    comments.add(
        PullRequestComment.builder(1)
            .path(finding.file())
            .body(
                SuggestionFormatter.findingMarker(
                    1, finding.file(), finding.line(), finding.title()))
            .user(BOT_USER)
            .originalCommitId(head)
            .createdAt(time)
            .build());
  }

  private void review(User user, String state, String body, String head, String time) {
    reviews.add(
        dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.builder(2)
            .user(user)
            .state(state)
            .body(body)
            .commitId(head)
            .submittedAt(time)
            .build());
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
        .priorRoundStarts(List.of(START))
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

  /** The round's review may be there and not read, so a comment is held back until it is. */
  @Test
  void nothingTellsWhenAFindingAppearedWhileTheReviewsCannotBeRead() {
    reviewsRead = false;
    assertEquals(Optional.empty(), appeared());

    thread(RACE, "head", "2026-01-01T12:05:00Z");
    assertEquals(at("2026-01-01T12:05:00Z"), appeared());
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
        assertEquals(
            List.of("right after"),
            ConversationComments.of(context(), BOT).since(0, finding).stream()
                .map(IssueComment::body)
                .toList());
      }
    }
  }
}
