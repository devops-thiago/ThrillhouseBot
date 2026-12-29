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

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient.IssueComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.User;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.PostedOutput.Appeared;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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
  private Map<String, Instant> raisedAgain = Map.of();
  private Map<String, String> raisedHeads = Map.of();
  private Map<String, Instant> raisedBefore = Map.of();
  private List<Instant> starts = List.of(START);
  private List<Instant> ends = List.of();
  private List<ReviewResponse> responses = List.of();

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
        .priorRoundEnds(ends)
        .priorAiResponses(responses)
        .raisedAgain(raisedAgain)
        .raisedHeads(raisedHeads)
        .raisedBefore(raisedBefore)
        .inlineCommentsComplete(commentsRead)
        .build();
  }

  private Appeared appeared() {
    return PostedOutput.of(context(), BOT).appeared(KEY, "head", START);
  }

  private static Appeared at(String time) {
    return Appeared.at(Instant.parse(time));
  }

  /** Not on the pull request before {@code from}, and there by {@code by} if that is known. */
  private static Appeared between(Instant from, Instant by) {
    return new Appeared(from, by);
  }

  @Test
  void aFindingAppearedWhenItsNewestThreadWasOpened() {
    thread(RACE, "head", "2026-01-01T12:07:00Z");
    thread(RACE, "head", "2026-01-01T12:05:00Z");
    thread(OTHER, "head", "2026-01-01T12:04:00Z");
    review("head", "2026-01-01T12:04:30Z");

    assertEquals(at("2026-01-01T12:07:00Z"), appeared());
  }

  /** The bot's summary, first posted at {@code time}. */
  private void summary(User user, String time) {
    says(user, PrSummaryGenerator.SUMMARY_MARKER + "\nThe findings.", time);
  }

  @Test
  void aFindingAppearedWithTheSummaryItsRoundPosted() {
    summary(BOT_USER, "2026-01-01T12:03:00Z");
    review("head", "2026-01-01T12:05:00Z");
    assertEquals(at("2026-01-01T12:03:00Z"), appeared());

    thread(RACE, "head", "2026-01-01T12:05:00Z");
    assertEquals(at("2026-01-01T12:03:00Z"), appeared());

    // The thread of a copy raised again, by a review nothing else tells of.
    thread(RACE, "head", "2026-01-01T12:30:00Z");
    assertEquals(at("2026-01-01T12:30:00Z"), appeared());
  }

  @Test
  void aSummaryTellsWhereTheReviewsWereNotRead() {
    summary(BOT_USER, "2026-01-01T12:03:00Z");
    assertEquals(at("2026-01-01T12:03:00Z"), appeared());
    reviewsRead = false;
    assertEquals(between(START, Instant.parse("2026-01-01T12:03:00Z")), appeared());

    // The round of a thread cannot be told then.
    comments.add(comment(RACE, "head", "2026-01-01T12:05:00Z", 7L));
    assertEquals(between(Instant.parse("2026-01-01T12:05:00Z"), null), appeared());
  }

  /** Its list may leave out a finding raised again, and a comment then means the older copy. */
  @Test
  void aSummaryPostedAnewByALaterRoundSaysNothing() {
    starts = List.of(START, Instant.parse("2026-01-01T09:00:00Z"));
    summary(BOT_USER, "2026-01-01T12:03:00Z");
    review("head", "2026-01-01T12:05:00Z");
    assertEquals(at("2026-01-01T12:05:00Z"), appeared());

    thread(RACE, "head", "2026-01-01T12:05:00Z");
    assertEquals(at("2026-01-01T12:05:00Z"), appeared());
  }

  @Test
  void aSummaryOfAnotherRoundOrAuthorSaysNothing() {
    starts = List.of(START, Instant.parse("2026-01-01T13:00:00Z"));
    summary(BOT_USER, "2026-01-01T11:00:00Z");
    summary(MAINTAINER, "2026-01-01T12:01:00Z");
    summary(BOT_USER, "2026-01-01T13:05:00Z");
    assertEquals(Appeared.at(START), appeared());

    review("head", "2026-01-01T12:05:00Z");
    assertEquals(at("2026-01-01T12:05:00Z"), appeared());

    summary(BOT_USER, "2026-01-01T12:06:00Z");
    assertEquals(at("2026-01-01T12:05:00Z"), appeared());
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
    review(BOT_USER, "PENDING", "Not sent.", "head", null);
    says(BOT_USER, "A reply.", "2026-01-01T12:01:00Z");
    says(BOT_USER, null, "2026-01-01T12:01:00Z");
    says(MAINTAINER, ReadBackMarkers.REFUSED_REVIEW + "\nQuoted.", "2026-01-01T12:01:00Z");
    says(null, "Gone.", "2026-01-01T12:01:00Z");

    assertEquals(Appeared.at(START), appeared());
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

    assertEquals(between(Instant.parse("2026-01-01T12:05:00Z"), null), appeared());
    comments.set(0, comment(OTHER, "head", "2026-01-01T12:05:00Z", 2L));
    assertEquals(Appeared.at(START), appeared(), "it tells nothing of the others either");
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

      var opened = Instant.parse("2026-01-01T12:05:00Z");
      starts = List.of(START);
      assertEquals(between(opened, null), appeared());
      starts = Arrays.asList(null, LATER, START);
      assertEquals(between(opened, LATER), appeared());
    }
  }

  /** What would tell may be there and not read, so the start does not. */
  @Test
  void theStartTellsNothingUnlessEveryReviewAndCommentWasRead() {
    assertEquals(Appeared.at(START), appeared());
    for (var reads : List.of(List.of(false, true), List.of(true, false), List.of(false, false))) {
      reviewsRead = reads.getFirst();
      commentsRead = reads.getLast();
      assertUnknownWithinTheRound();
    }
  }

  /** The finding was there when the next round started, and before there is one nothing tells. */
  private void assertUnknownWithinTheRound() {
    starts = List.of(START);
    assertEquals(between(START, null), appeared());
    starts = List.of(LATER, START);
    assertEquals(between(START, LATER), appeared());
  }

  /** A listing that reached its limit has pushed older reviews out, the round's perhaps. */
  @Test
  void aListingCutAtItsLimitIsNotReadInFull() {
    for (var i = 0; i < ReviewListing.MAX_LISTED_REVIEWS; i++) {
      reviews.add(posted(1000L + i, MAINTAINER, "COMMENTED", "x", "z", "2026-01-01T19:00:00Z"));
    }
    assertUnknownWithinTheRound();

    reviews.removeLast();

    assertEquals(Appeared.at(START), appeared());
  }

  /** The bot posted something there, and when cannot be read: that is not nothing. */
  @Test
  void outputWithNoReadableTimeLeavesTheTimeUnknown() {
    review("head", null);
    assertUnknownWithinTheRound();
    reviews.clear();
    review("head", "yesterday");
    assertUnknownWithinTheRound();
    reviews.clear();
    comments.add(comment(OTHER, "head", "2026-01-01T12:05:00Z", 7L));
    assertUnknownWithinTheRound();
    comments.clear();
    says(BOT_USER, ReadBackMarkers.REFUSED_REVIEW + "\nFindings.", null);
    assertUnknownWithinTheRound();
    conversation.clear();

    review("elsewhere", null);
    assertEquals(Appeared.at(START), appeared(), "on another commit it is another round's");
  }

  /** What is found bounds the time though something else may have been there before it. */
  @Test
  void aReadCutOffLeavesTheReviewsTimeAsABound() {
    commentsRead = false;
    review("head", "2026-01-01T12:06:00Z");

    assertEquals(between(START, Instant.parse("2026-01-01T12:06:00Z")), appeared());
  }

  /** The same commit reviewed again later is not when this round's finding appeared. */
  @Test
  void aLaterRoundsOutputOnTheSameHeadIsNotThisRounds() {
    starts = List.of(LATER, START);
    review("head", "2026-01-01T18:05:00Z");

    assertEquals(between(START, LATER), appeared());
  }

  /**
   * An open row may say that the finding was last raised on another head than the round's. The bot
   * may have posted there more than once, and nothing tells which time the finding was among it, so
   * the comment has to be later than the last.
   */
  @Test
  void aFindingLastRaisedOnAnotherHeadCountsFromTheLastOutputThere() {
    says(MAINTAINER, "before", "2026-01-01T12:30:00Z");
    says(MAINTAINER, "between", "2026-01-01T13:30:00Z");
    says(MAINTAINER, "after", "2026-01-01T15:00:00Z");
    review("head", "2026-01-01T12:05:00Z");
    raisedHeads = Map.of(KEY, "elsewhere");
    var every = List.of("before", "between", "after");
    assertEquals(every, counting(RACE), "nothing was posted there");

    review("elsewhere", "2026-01-01T13:00:00Z");
    assertEquals(List.of("between", "after"), counting(RACE));
    review("elsewhere", "2026-01-01T14:00:00Z");
    assertEquals(List.of("after"), counting(RACE));

    assertEquals(every, counting(OTHER), "no row says so of this one");
    raisedHeads = Map.of(KEY, "HEAD");
    assertEquals(every, counting(RACE), "the head the round reviewed");
    review("head", "2026-01-01T13:00:00Z");
    assertEquals(List.of("between", "after"), counting(RACE), "and reviewed again");
  }

  /**
   * What a stored round posted from its start to its end is that round's, and says nothing of a
   * finding it did not raise (#1916). Anything else on that head may be of a round that is lost.
   */
  @Test
  void whatAStoredRoundPostedWithoutTheFindingIsLeftOut() {
    var second = Instant.parse("2026-01-01T13:00:00Z");
    says(MAINTAINER, "while the second ran", "2026-01-01T13:01:00Z");
    review("head", "2026-01-01T12:05:00Z");
    review("head", "2026-01-01T13:05:00Z");
    raisedHeads = Map.of(KEY, "head");
    heads = List.of("head", "head");
    starts = List.of(second, START);
    responses = List.of(raising(OTHER), raising(RACE));
    assertEquals(List.of(), countingFrom(1), "nothing says when the second ended");

    ends = Arrays.asList(null, null);
    assertEquals(List.of(), countingFrom(1), "nor here");
    ends = Arrays.asList(Instant.parse("2026-01-01T13:04:59Z"), null);
    assertEquals(List.of(), countingFrom(1), "it had ended before");
    for (var end : List.of("2026-01-01T13:05:00Z", "2026-01-01T13:06:00Z")) {
      ends = Arrays.asList(Instant.parse(end), null);
      assertEquals(List.of("while the second ran"), countingFrom(1));
    }

    responses = List.of(raising(RACE), raising(RACE));
    assertEquals(List.of(), countingFrom(1), "the second raised it");
    responses =
        List.of(
            new FollowUpAnalyzer(TestMappers.strict())
                .parsePreviousResponses(List.of("not json"))
                .getFirst(),
            raising(RACE));
    assertEquals(List.of(), countingFrom(1), "nothing says what the second raised");
    responses = List.of(raising(OTHER));
    assertEquals(List.of(), countingFrom(1), "nor which round is which");
    responses = List.of(raising(OTHER), raising(RACE));
    starts = List.of(Instant.parse("2026-01-01T13:05:01Z"), START);
    assertEquals(List.of(), countingFrom(1), "it started later");
  }

  private static ReviewResponse raising(ReviewResponse.Finding finding) {
    return ReviewResponse.builder().findings(List.of(finding)).build();
  }

  /** The comments counting for {@link #RACE} as the round at {@code round} raised it. */
  private List<String> countingFrom(int round) {
    return ConversationComments.of(context(), BOT).since(round, RACE).after().stream()
        .map(IssueComment::body)
        .toList();
  }

  /** The row was first listed by a review that started before the later of the two. */
  @Test
  void aFindingRaisedOnAnotherHeadWasRaisedBeforeTheReviewThatFirstListedItsRow() {
    says(MAINTAINER, "between", "2026-01-01T13:30:00Z");
    review("head", "2026-01-01T12:05:00Z");
    review("elsewhere", "2026-01-01T13:00:00Z");
    review("elsewhere", "2026-01-01T14:00:00Z");
    raisedHeads = Map.of(KEY, "elsewhere");
    assertEquals(List.of(), counting(RACE));

    raisedBefore = Map.of(KEY, Instant.parse("2026-01-01T13:40:00Z"));

    assertEquals(List.of("between"), counting(RACE));
  }

  /** The finding's own copy may be the later one: its output on the other head came before. */
  @Test
  void theLaterOfTheTwoCopiesCounts() {
    says(MAINTAINER, "between", "2026-01-01T12:30:00Z");
    review("elsewhere", "2026-01-01T12:05:00Z");
    review("head", "2026-01-01T13:00:00Z");
    raisedHeads = Map.of(KEY, "elsewhere");

    assertEquals(List.of(), counting(RACE));
  }

  /**
   * With a read that failed or was cut off, not finding output on that head does not say that there
   * is none: the comment has to be later than the review that first listed the row.
   */
  @Test
  void aFindingRaisedOnAnotherHeadIsNotKnownToBeOlderWhenTheReadIsNotFull() {
    says(MAINTAINER, "early", "2026-01-01T12:30:00Z");
    says(MAINTAINER, "late", "2026-01-01T15:00:00Z");
    thread(RACE, "head", "2026-01-01T12:05:00Z");
    raisedHeads = Map.of(KEY, "elsewhere");
    assertEquals(List.of("early", "late"), counting(RACE));

    commentsRead = false;

    assertEquals(List.of(), counting(RACE));
    raisedBefore = Map.of(KEY, Instant.parse("2026-01-01T14:00:00Z"));
    assertEquals(List.of("late"), counting(RACE));
  }

  /** A review that was not stored raised it again on its own head, not on the one before. */
  @Test
  void aCopyRaisedAgainIsLookedForOnTheHeadItWasRaisedOn() {
    var again = Instant.parse("2026-01-01T13:00:00Z");
    says(MAINTAINER, "while it ran", "2026-01-01T13:05:00Z");
    says(MAINTAINER, "after", "2026-01-01T13:30:00Z");
    review("other", "2026-01-01T13:01:00Z");
    review("elsewhere", "2026-01-01T13:10:00Z");
    raisedAgain = Map.of(KEY, again);
    raisedHeads = Map.of(KEY, "elsewhere");

    assertEquals(List.of("after"), counting(RACE));

    review("elsewhere", "2026-01-01T15:00:00Z");
    assertEquals(List.of("after"), counting(RACE), "that one is another review's");
  }

  /**
   * A reader that must not act against a clear is told of the comments nothing shows to be older:
   * those written in the time that is not known, and those with no readable time of their own.
   */
  @Test
  void aCommentThatMayBeLaterIsToldApartFromOneThatIsNot() {
    says(MAINTAINER, "old", "2026-01-01T11:00:00Z");
    says(MAINTAINER, "while it ran", "2026-01-01T12:01:00Z");
    says(MAINTAINER, "no time", null);
    review("head", "2026-01-01T12:05:00Z");
    assertEquals(List.of("no time"), maybe());

    reviewsRead = false;
    assertEquals(List.of("while it ran", "no time"), maybe());

    raisedAgain = Map.of(KEY, Instant.MAX);
    assertEquals(List.of("old", "while it ran", "no time"), maybe(), "nothing tells when");
    raisedAgain = Map.of();
    starts = List.of();
    assertEquals(List.of("old", "while it ran", "no time"), maybe(), "no start");
    assertEquals(List.of(), counting(RACE));
  }

  /**
   * Only a row tells of the finding, and it does not name the review that raised it: the comment
   * has to be later than the last thing the bot posted on the head the row says it was raised on.
   */
  @Test
  void aFindingOfAReviewThatIsNotKnownCountsFromTheLastOutputOnItsHead() {
    says(MAINTAINER, "between", "2026-01-01T12:30:00Z");
    says(MAINTAINER, "after", "2026-01-01T14:00:00Z");
    starts = Collections.singletonList(null);
    assertEquals(List.of(), counting(RACE), "nothing was posted there");

    review("head", "2026-01-01T12:05:00Z");
    review("head", "2026-01-01T13:00:00Z");
    assertEquals(List.of("after"), counting(RACE));
    assertEquals(List.of("between", "after"), maybe());

    thread(RACE, "elsewhere", "2026-01-01T15:00:00Z");
    assertEquals(List.of(), counting(RACE), "a copy nothing else tells of");
    comments.clear();

    reviewsRead = false;
    assertEquals(List.of(), counting(RACE), "there may be a later one");
    raisedBefore = Map.of(KEY, Instant.parse("2026-01-01T12:15:00Z"));
    assertEquals(List.of("between", "after"), counting(RACE), "not after the row was listed");
    reviewsRead = true;
    heads = Collections.singletonList(null);
    assertEquals(List.of(), counting(RACE), "nothing says where");
  }

  private List<String> maybe() {
    return ConversationComments.of(context(), BOT).since(0, RACE).maybeAfter().stream()
        .map(IssueComment::body)
        .toList();
  }

  private List<String> counting(ReviewResponse.Finding finding) {
    return ConversationComments.of(context(), BOT).since(0, finding).after().stream()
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
