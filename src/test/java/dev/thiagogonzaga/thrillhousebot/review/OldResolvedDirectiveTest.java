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

import static dev.thiagogonzaga.thrillhousebot.review.FollowUpRounds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A {@code resolved} directive on the pull request conversation closes the copies of a finding
 * raised before it was written, and none raised after it (#1897). A finding cleared once and raised
 * again after its file changed was closed by the old comment one review later, and approved over.
 */
class OldResolvedDirectiveTest {

  private static final String FILE = "src/Orders.java";
  private static final String CODE = "map.put(id);";

  private static final ReviewResponse.Finding RACE = race("high");

  /** The same finding as a "Things to double-check" item, which has no thread. */
  private static final ReviewResponse.Finding ITEM = race("low");

  /** Another defect: the round that raises it is the newest one that raised something. */
  private static final ReviewResponse.Finding OTHER =
      FollowUpRounds.finding(
          "high", "high", "src/Pool.java", 40, "Connection is never closed", "It leaks.");

  private static ReviewResponse.Finding race(String confidence) {
    return FollowUpRounds.finding(
            "medium",
            confidence,
            FILE,
            20,
            "Two threads race on the order map",
            "Both write the same key.")
        .toBuilder()
        .suggestionOld(CODE)
        .build();
  }

  private final FollowUpRounds pr = new FollowUpRounds(BlockingStrictness.BALANCED);

  /** The flagged code is in the diff whatever is pushed, so nothing leaves as gone. */
  @BeforeEach
  void theCodeStays() {
    pr.patches.put(FILE, "@@ -0,0 +20,1 @@\n+" + CODE);
  }

  /** A copy each time: a stored round is parsed anew, and copies are told apart by identity. */
  private ReviewResult raises(ReviewResponse.Finding... findings) {
    return pr.round(Stream.of(findings).map(f -> f.toBuilder().build()).toList());
  }

  /** A maintainer's directive on the pull request conversation. */
  private void say(String directive, ReviewResponse.Finding finding) {
    pr.say(naming(directive, finding));
  }

  private static String naming(String directive, ReviewResponse.Finding finding) {
    return "@thrillhousebot %s %s:%d — %s"
        .formatted(directive, finding.file(), finding.line(), finding.title());
  }

  /** The finding is cleared and closed, its file changes, and it is raised again. */
  private void clearedAndRaisedAgain(ReviewResponse.Finding finding) {
    raises(finding);
    say("resolved", finding);
    assertEquals(ReviewState.APPROVE, raises().reviewState(), "the clear closes what it covers");
    pr.push(FILE);
    assertCounts(raises(finding), finding);
  }

  private static void assertCounts(ReviewResult round, ReviewResponse.Finding... findings) {
    var expected = new TreeSet<String>();
    Stream.of(findings).forEach(finding -> expected.add(key(finding)));
    assertNotEquals(ReviewState.APPROVE, round.reviewState());
    assertEquals(expected, OpenSetInvariants.openSet(round, BlockingStrictness.BALANCED).keySet());
  }

  /** The three steps of the issue, whether or not the model reports the finding. */
  @ParameterizedTest
  @CsvSource({"high, true", "high, false", "low, true", "low, false"})
  void aFindingRaisedAgainAfterTheCommentStaysOpen(String confidence, boolean modelReports) {
    var finding = race(confidence);
    clearedAndRaisedAgain(finding);
    pr.modelReports = modelReports;

    assertCounts(raises(), finding);
    assertCounts(raises(), finding);
    assertEquals(FindingLedger.OPEN, pr.states.statusOf(key(finding)));
  }

  /** The round after next no longer reports on it, so the backstop weighs the comment. */
  @Test
  void anOlderRoundsFindingRaisedAgainAfterTheCommentStaysOpen() {
    clearedAndRaisedAgain(RACE);
    raises(OTHER);

    assertCounts(raises(), RACE, OTHER);
  }

  /** Raised again while the first copy was still open: the newest copy is the one to close. */
  @Test
  void aFindingRaisedAgainInTheReviewThatReadsTheCommentStaysOpen() {
    raises(RACE);
    say("resolved", RACE);
    pr.push(FILE);
    assertCounts(raises(RACE), RACE);

    assertCounts(raises(), RACE);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aSecondCommentAfterTheSecondRaiseClosesIt(boolean older) {
    clearedAndRaisedAgain(RACE);
    if (older) {
      raises(OTHER);
    }
    say("resolved", RACE);

    var round = raises();

    assertEquals(1, round.resolvedPreviousCount());
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
    assertEquals(
        older ? Set.of(key(OTHER)) : Set.of(),
        OpenSetInvariants.openSet(round, BlockingStrictness.BALANCED).keySet());
  }

  /**
   * The first review after the comment could not confirm its author and listed the finding again.
   * The round that raised it still started before the comment, so a later one closes it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingListedAgainAfterTheCommentIsClosedByIt(boolean older) {
    raises(RACE);
    if (older) {
      raises(OTHER);
    }
    say("resolved", RACE);
    pr.push("src/Unrelated.java");
    var confirmed = pr.writers;
    pr.writers = VerifiedWriters.none();
    raises();
    raises();
    pr.writers = confirmed;

    var round = raises();

    assertEquals(1, round.resolvedPreviousCount());
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
  }

  /** Changed back to what it was when cleared, the copy raised in between is still open. */
  @Test
  void aCopyRaisedAfterTheCommentStaysOpenOnTheHeadThatWasCleared() {
    pr.checkOut("H1");
    raises(RACE);
    say("resolved", RACE);
    raises();
    pr.push(FILE);
    raises(RACE);
    pr.checkOut("H1");

    assertCounts(raises(RACE), RACE);
  }

  /**
   * The review that raised it again was not stored, and its row alone knows the finding: the
   * comment is as old for that copy.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingRaisedAgainByAReviewThatWasNotStoredStaysOpen(boolean clearedAgain) {
    pr.checksRounds = false;
    raises(RACE);
    say("resolved", RACE);
    raises();
    pr.push(FILE);
    pr.losesResponses = true;
    raises(RACE);
    pr.losesResponses = false;

    if (clearedAgain) {
      say("resolved", RACE);
      assertEquals(ReviewState.APPROVE, raises().reviewState());
    } else {
      assertCounts(raises(), RACE);
      assertCounts(raises(), RACE);
    }
  }

  /**
   * The review that read the comment closed the first copy and raised the finding again, and was
   * not stored. The rounds still hold the first copy, which the comment covers.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCopyOnlyItsRowTellsOfStaysOpenThoughTheRoundsHoldTheOneBeforeIt(boolean clearedAgain) {
    pr.checksRounds = false;
    raises(RACE);
    say("resolved", RACE);
    pr.push(FILE);
    pr.losesResponses = true;
    raises(RACE);
    pr.losesResponses = false;

    if (clearedAgain) {
      say("resolved", RACE);
      assertEquals(ReviewState.APPROVE, raises().reviewState());
    } else {
      assertCounts(raises(), RACE);
      assertCounts(raises(), RACE);
    }
  }

  /**
   * A stored round closed the finding of one that was not, because the model said it was fixed. The
   * comment names the finding and is older, so it did not close it and does not keep it out, though
   * a newer one closed another finding in that round.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingAStoredRoundClosedForALostOneIsNotKeptOutByAnOlderComment(boolean besideAnother) {
    pr.checksRounds = false;
    say("resolved", RACE);
    pr.losesResponses = true;
    raises(RACE, OTHER);
    pr.losesResponses = false;
    pr.push(FILE);
    if (besideAnother) {
      say("resolved", OTHER);
    } else {
      pr.push(OTHER.file());
    }
    pr.answer =
        statuses ->
            statuses.stream()
                .map(
                    listed ->
                        new ReviewResponse.PreviousFindingStatus(
                            listed.id(), "resolved", "fixed", listed.key()))
                .toList();
    assertEquals(2, raises().resolvedPreviousCount());

    assertCounts(raises(RACE), RACE);
  }

  /**
   * A {@code declined} directive says that the finding is wrong, not that the code was fixed: it
   * covers every copy, whatever is pushed or raised after it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aDeclineCoversACopyRaisedAfterIt(boolean modelReports) {
    raises(ITEM);
    raises(OTHER);
    say("declined", ITEM);
    raises();
    pr.push(FILE);
    // An item is no duplicate of a finding rated for a thread, so this one is posted.
    assertCounts(raises(RACE), RACE, OTHER);
    pr.modelReports = modelReports;

    assertCounts(raises(), OTHER);
    assertEquals(FindingLedger.JUSTIFIED, pr.states.statusOf(key(RACE)));
  }

  /** A clear on the finding's own thread names that thread's finding, whenever it was raised. */
  @Test
  void aClearOnTheNewThreadClosesTheCopyRaisedAgain() {
    clearedAndRaisedAgain(RACE);
    pr.replyOnNewest(RACE, "@thrillhousebot resolved");

    assertEquals(ReviewState.APPROVE, raises().reviewState());
  }

  /** {@code /resolve} closes threads on GitHub and no finding. */
  @Test
  void theResolveCommandClosesNoFinding() {
    raises(RACE);
    pr.say("/resolve");

    assertCounts(raises(), RACE);
  }

  /**
   * Written while the review that raises the finding again was running, so about the copy that was
   * on the pull request: it closes that one and not the new one, though it is later than the
   * review's start. Whether the running review read it in time makes no difference.
   */
  @ParameterizedTest
  @CsvSource({"high, true", "high, false", "low, true", "low, false"})
  void aCommentWrittenWhileAReviewRanDoesNotCoverWhatItRaised(String confidence, boolean read) {
    var finding = race(confidence);
    if (read) {
      raises(finding);
      pr.push(FILE);
      pr.sayAsTheNextStarts(naming("resolved", finding));
      assertCounts(raises(finding), finding);
    } else {
      // A finding still open is not raised again, so an earlier review has to have closed it.
      clearedAndRaisedAgain(finding);
      pr.sayWhileItRan(naming("resolved", finding));
    }

    assertCounts(raises(), finding);
    assertCounts(raises(), finding);
    say("resolved", finding);
    assertEquals(ReviewState.APPROVE, raises().reviewState());
  }

  /**
   * A round attaches its threads to a review and submits it at the end. The thread's own time is
   * when it was attached, and until the review is there nobody can mean it.
   */
  @ParameterizedTest
  @ValueSource(strings = {"high", "low"})
  void aCommentWrittenBeforeTheReviewWasSubmittedDoesNotCoverItsFindings(String confidence) {
    var finding = race(confidence);
    clearedAndRaisedAgain(finding);
    pr.sayBeforeItWasSubmitted(naming("resolved", finding));
    assertCounts(raises(), finding);

    say("resolved", finding);
    assertEquals(ReviewState.APPROVE, raises().reviewState());
  }

  /** The first review's summary lists what it raised, and is posted before the review. */
  @ParameterizedTest
  @ValueSource(strings = {"high", "low"})
  void aCommentWrittenOnceTheSummaryListsTheFindingClosesIt(String confidence) {
    var finding = race(confidence);
    pr.postsSummary = true;
    raises(finding);
    pr.sayBeforeItWasSubmitted(naming("resolved", finding));

    assertEquals(ReviewState.APPROVE, raises().reviewState());
    assertEquals(ReviewState.APPROVE, raises().reviewState());
  }

  /** A later round edits the summary in place, so its time says nothing of what that one raised. */
  @ParameterizedTest
  @ValueSource(strings = {"high", "low"})
  void theSummarysTimeDoesNotTellForALaterRound(String confidence) {
    var finding = race(confidence);
    pr.postsSummary = true;
    clearedAndRaisedAgain(finding);
    pr.sayBeforeItWasSubmitted(naming("resolved", finding));

    assertCounts(raises(), finding);
  }

  /** The finding is on the pull request, though the review that raised it has not ended. */
  @ParameterizedTest
  @ValueSource(strings = {"high", "low"})
  void aCommentWrittenAsSoonAsTheFindingAppearsClosesIt(String confidence) {
    var finding = race(confidence);
    raises(finding);
    pr.sayAtOnce(naming("resolved", finding));

    assertEquals(ReviewState.APPROVE, raises().reviewState());
  }

  /** With the threads deleted or not read, the review says when the finding appeared. */
  @ParameterizedTest
  @CsvSource({"true, true", "true, false", "false, true", "false, false"})
  void aFindingWhoseThreadIsNotFoundIsReadAgainstItsReview(boolean whileItRan, boolean readAll) {
    pr.readsAllComments = readAll;
    raises(RACE);
    if (whileItRan) {
      pr.sayWhileItRan(naming("resolved", RACE));
    } else {
      pr.sayAtOnce(naming("resolved", RACE));
    }
    pr.forgetThreads();

    var round = raises();

    assertEquals(whileItRan, round.reviewState() != ReviewState.APPROVE);
  }

  /**
   * On a pull request with more comments and reviews than a read holds, neither the thread nor the
   * review may ever be read again. The finding was there when the next review started, so a comment
   * written after that one closes it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingNothingReadTellsOfIsClosedByACommentAfterALaterReview(boolean threadRead) {
    raises(RACE);
    pr.readsAllComments = false;
    pr.forgetReviews();
    if (!threadRead) {
      pr.forgetThreads();
    }
    pr.sayWhileItRan(naming("resolved", RACE));
    assertCounts(raises(), RACE);
    assertCounts(raises(), RACE);

    say("resolved", RACE);

    assertEquals(ReviewState.APPROVE, raises().reviewState());
  }

  /**
   * The listing holds only newer reviews, so it is not known that the round's own is not there. The
   * inline comments are all read.
   */
  @ParameterizedTest
  @ValueSource(strings = {"high", "low"})
  void aCommentFromWhileTheReviewRanDoesNotCountOnceTheListingIsCut(String confidence) {
    var finding = race(confidence);
    clearedAndRaisedAgain(finding);
    pr.sayWhileItRan(naming("resolved", finding));
    assertCounts(raises(), finding);
    pr.cutsReviews = true;

    assertCounts(raises(), finding);
    assertCounts(raises(), finding);

    say("resolved", finding);
    assertEquals(ReviewState.APPROVE, raises().reviewState(), "it still can be cleared");
  }

  /** The review is there and its time cannot be read: that is not a round that posted nothing. */
  @ParameterizedTest
  @ValueSource(strings = {"high", "low"})
  void aCommentFromWhileTheReviewRanDoesNotCountWhenItsTimeCannotBeRead(String confidence) {
    var finding = race(confidence);
    clearedAndRaisedAgain(finding);
    pr.sayWhileItRan(naming("resolved", finding));
    pr.losesReviewTime = true;

    assertCounts(raises(), finding);
    assertCounts(raises(), finding);

    say("resolved", finding);
    assertEquals(ReviewState.APPROVE, raises().reviewState(), "it still can be cleared");
  }

  /**
   * GitHub refused the review, and the comment that stands in for it says when an item appeared.
   * Threads posted one by one tell the same.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void anItemAppearsWithWhateverTheRoundPosted(boolean refused) {
    pr.refusesReview = refused;
    pr.postsOneByOne = !refused;
    raises(ITEM, OTHER);
    pr.sayWhileItRan(naming("resolved", ITEM));
    assertCounts(raises(), ITEM, OTHER);

    say("resolved", ITEM);

    assertCounts(raises(), OTHER);
  }

  /** Nothing tells when it appeared until the reviews can be read: a comment then closes it. */
  @Test
  void aCommentClosesAnItemOnceTheReviewsCanBeRead() {
    raises(ITEM);
    say("resolved", ITEM);
    pr.readsReviews = false;
    assertCounts(raises(), ITEM);
    pr.readsReviews = true;

    assertEquals(ReviewState.APPROVE, raises().reviewState());
  }

  /**
   * The review that raised it again is stored, and its response cannot be read. Only the row tells
   * of that copy, as when nothing was stored.
   */
  @ParameterizedTest
  @CsvSource({"high, true", "high, false", "low, true", "low, false"})
  void aFindingRaisedAgainByAReviewThatCannotBeReadStaysOpen(String confidence, boolean cleared) {
    var finding = race(confidence);
    pr.checksRounds = false;
    raises(finding);
    say("resolved", finding);
    pr.push(FILE);
    pr.storesUnreadable = true;
    assertCounts(raises(finding), finding);
    pr.storesUnreadable = false;

    if (cleared) {
      say("resolved", finding);
      raises();
      assertEquals(ReviewState.APPROVE, raises().reviewState(), "the unreadable round held one");
    } else {
      assertCounts(raises(), finding);
      assertCounts(raises(), finding);
    }
  }

  /**
   * The row of the copy that was not stored is from before a row kept the review that set it. The
   * head it was raised on is not that of the copy the rounds have, and what the bot posted there
   * tells when it appeared, also once a later review has set the row.
   */
  @ParameterizedTest
  @CsvSource({"high, true", "high, false", "low, true", "low, false"})
  void aCopyAnOldRowTellsOfByItsHeadStaysOpen(String confidence, boolean cleared) {
    var finding = race(confidence);
    pr.checksRounds = false;
    raises(finding);
    say("resolved", finding);
    pr.push(FILE);
    pr.losesResponses = true;
    raises(finding);
    pr.losesResponses = false;
    pr.states.forgetRounds();

    if (cleared) {
      say("resolved", finding);
      assertEquals(ReviewState.APPROVE, raises().reviewState());
    } else {
      assertCounts(raises(), finding);
      assertCounts(raises(), finding);
    }
  }

  /**
   * As above, in a round that cannot read the reviews: that nothing is found on that head does not
   * say that nothing was posted there. The next one, which can, still knows of the newer copy.
   */
  @ParameterizedTest
  @CsvSource({"high, failed", "low, failed", "high, cut", "low, cut"})
  void aCopyAnOldRowTellsOfStaysOpenWhenTheReviewsAreNotRead(String confidence, String read) {
    var finding = race(confidence);
    pr.checksRounds = false;
    raises(finding);
    say("resolved", finding);
    pr.push(FILE);
    pr.losesResponses = true;
    raises(finding);
    pr.losesResponses = false;
    pr.states.forgetRounds();
    pr.readsReviews = !"failed".equals(read);
    pr.cutsReviews = "cut".equals(read);

    assertCounts(raises(), finding);
    assertCounts(raises(), finding);

    say("resolved", finding);
    assertEquals(ReviewState.APPROVE, raises().reviewState(), "it still can be cleared");
  }

  /**
   * The head the row names was reviewed twice, and the finding was raised there the second time: a
   * comment between the two is not later than it.
   */
  @Test
  void aCopyAnOldRowTellsOfCountsFromTheLastReviewOfItsHead() {
    pr.checksRounds = false;
    pr.checkOut("H1");
    raises(ITEM);
    pr.push(FILE);
    pr.checkOut("H2");
    raises(OTHER);
    pr.checkOut("H2");
    say("resolved", ITEM);
    pr.losesResponses = true;
    raises(ITEM);
    pr.losesResponses = false;
    pr.states.forgetRounds();

    assertCounts(raises(), ITEM, OTHER);

    say("resolved", ITEM);
    assertCounts(raises(), OTHER);
  }

  /**
   * The rows are from before they named a review, and a second review of the same head ran while
   * the comment was written. That one is stored and did not raise the finding, so what it posted
   * says nothing of a newer copy (#1916).
   */
  @ParameterizedTest
  @CsvSource({"high, true", "high, false", "low, true", "low, false"})
  void aCommentWrittenWhileAReviewOfTheSameHeadRaisedSomethingElseClosesIt(
      String confidence, boolean closedAtOnce) {
    var finding = race(confidence);
    reviewedAgainWhileTheCommentWasWritten(finding);

    if (!closedAtOnce) {
      var confirmed = pr.writers;
      pr.writers = VerifiedWriters.none();
      assertCounts(raises(), finding, OTHER);
      pr.writers = confirmed;
    }

    assertCounts(raises(), OTHER);
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(finding)));
  }

  /** As above, with the result of the second review lost: it may have raised the finding again. */
  @ParameterizedTest
  @CsvSource({"high, true", "high, false", "low, true", "low, false"})
  void aCommentWrittenWhileAReviewWhoseResultIsLostRanClosesNothing(
      String confidence, boolean unreadable) {
    var finding = race(confidence);
    pr.checksRounds = false;
    pr.storesUnreadable = unreadable;
    pr.losesResponses = !unreadable;
    reviewedAgainWhileTheCommentWasWritten(finding);

    assertCounts(raises(), finding, OTHER);

    say("resolved", finding);
    assertCounts(raises(), OTHER);
  }

  /** The review that raised the finding is the lost one, so only its old row tells of it. */
  @ParameterizedTest
  @ValueSource(strings = {"high", "low"})
  void aFindingOnlyAnOldRowTellsOfIsClosedThoughAStoredReviewOfItsHeadFollowed(String confidence) {
    var finding = race(confidence);
    pr.checksRounds = false;
    pr.checkOut("H1");
    pr.losesResponses = true;
    raises(finding);
    pr.losesResponses = false;
    pr.checkOut("H1");
    raises(OTHER);
    pr.sayWhileItRan(naming("resolved", finding));
    pr.states.forgetRounds();
    pr.checkOut("H1");

    assertCounts(raises(), OTHER);
  }

  /**
   * As above, with nothing telling when the second review ended: what it posted may be another's.
   */
  @ParameterizedTest
  @ValueSource(strings = {"high", "low"})
  void aCommentWrittenWhileAReviewWithNoKnownEndRanClosesNothing(String confidence) {
    var finding = race(confidence);
    pr.knowsEnds = false;
    reviewedAgainWhileTheCommentWasWritten(finding);

    assertCounts(raises(), finding, OTHER);

    say("resolved", finding);
    assertCounts(raises(), OTHER);
  }

  /** The second review raised the finding again itself, after the comment was written. */
  @ParameterizedTest
  @ValueSource(strings = {"high", "low"})
  void aCommentWrittenWhileAReviewRaisedTheFindingAgainClosesNothingForAnOldRow(String confidence) {
    var finding = race(confidence);
    clearedAndRaisedAgain(finding);
    pr.sayWhileItRan(naming("resolved", finding));
    pr.states.forgetRounds();

    assertCounts(raises(), finding);
  }

  /**
   * One head is reviewed twice by a release whose rows name no review: the first review raises
   * {@code finding}, always stored, and a comment clears it while the second one raises another.
   */
  private void reviewedAgainWhileTheCommentWasWritten(ReviewResponse.Finding finding) {
    var unreadable = pr.storesUnreadable;
    var loses = pr.losesResponses;
    pr.storesUnreadable = false;
    pr.losesResponses = false;
    pr.checkOut("H1");
    raises(finding);
    pr.storesUnreadable = unreadable;
    pr.losesResponses = loses;
    pr.checkOut("H1");
    raises(OTHER);
    pr.sayWhileItRan(naming("resolved", finding));
    pr.storesUnreadable = false;
    pr.losesResponses = false;
    pr.states.forgetRounds();
    pr.checkOut("H1");
  }

  /**
   * An old row gets its number from the first review that lists it. When that one is not stored, it
   * did not raise the finding again for that, and a comment from before it still closes the copy.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void anOldRowAReviewOnlyListedTellsOfNoNewerCopy(boolean old) {
    pr.checksRounds = false;
    pr.checkOut("H1");
    raises(ITEM);
    if (old) {
      pr.states.forgetRounds();
    }
    say("resolved", ITEM);
    var confirmed = pr.writers;
    pr.writers = VerifiedWriters.none();
    pr.checkOut("H1");
    pr.losesResponses = true;
    raises();
    pr.losesResponses = false;
    pr.writers = confirmed;
    pr.checkOut("H1");

    assertEquals(ReviewState.APPROVE, raises().reviewState());
  }

  /**
   * The rows alone tell of the copy raised again, and one round cannot read them: it takes no
   * comment for later than a copy it may not know of. The next one can.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aRoundThatCannotReadTheRowsClosesNothingByAComment(boolean cleared) {
    pr.checksRounds = false;
    raises(ITEM);
    say("resolved", ITEM);
    pr.push(FILE);
    pr.losesResponses = true;
    raises(ITEM);
    pr.losesResponses = false;
    if (cleared) {
      say("resolved", ITEM);
    }
    pr.losesReads = true;
    assertCounts(raises(), ITEM);
    pr.losesReads = false;

    assertEquals(cleared, raises().reviewState() == ReviewState.APPROVE);
  }

  /**
   * Only an old row tells of the finding, and no stored round: what the bot posted on the head it
   * was raised on tells when, so a comment closes it like any other, also when the first review to
   * list it could not confirm who wrote it.
   */
  @ParameterizedTest
  @CsvSource({"high, true", "high, false", "low, true", "low, false"})
  void aFindingOnlyAnOldRowTellsOfIsClosedByACommentAfterIt(String confidence, boolean after) {
    var finding = race(confidence);
    pr.checksRounds = false;
    pr.losesResponses = true;
    raises(finding);
    pr.losesResponses = false;
    pr.states.forgetRounds();
    if (after) {
      say("resolved", finding);
    } else {
      pr.sayWhileItRan(naming("resolved", finding));
    }

    var confirmed = pr.writers;
    pr.writers = VerifiedWriters.none();
    assertCounts(raises(), finding);
    pr.writers = confirmed;

    assertEquals(after, raises().reviewState() == ReviewState.APPROVE);
  }

  /**
   * The random history of seed 40008721, cut down: a review that was not stored had only listed the
   * finding, a comment closed it on the same head, and it was posted again there. The review of
   * that head that closed it is no output of the round that raised it either.
   */
  @ParameterizedTest
  @CsvSource({"true, true", "true, false", "false, true", "false, false"})
  void aFindingClearedOnItsHeadIsNotPostedAgainThereForAnOldRow(boolean old, boolean losesRows) {
    pr.checksRounds = false;
    pr.checkOut("H1");
    raises(RACE);
    if (old) {
      pr.states.forgetRounds();
    }
    pr.checkOut("H1");
    pr.losesResponses = true;
    raises();
    pr.losesResponses = false;
    say("resolved", RACE);
    pr.checkOut("H1");
    pr.states.losesWrites = losesRows;
    assertCounts(raises(OTHER), OTHER);
    pr.states.losesWrites = false;
    pr.checkOut("H1");

    assertEquals(List.of(), raises(RACE).findings());
  }

  /**
   * A review that lost its rows and its response leaves the thread it opened, which is later than
   * the comment. An item it raised again leaves nothing, and the older copy is closed.
   */
  @ParameterizedTest
  @ValueSource(strings = {"high", "low"})
  void aFindingRaisedAgainByAReviewNothingStoredTellsOfIsKnownByItsThread(String confidence) {
    var finding = race(confidence);
    pr.checksRounds = false;
    raises(finding);
    say("resolved", finding);
    pr.push(FILE);
    pr.losesResponses = true;
    pr.states.losesWrites = true;
    raises(finding);
    pr.losesResponses = false;
    pr.states.losesWrites = false;

    assertEquals("low".equals(confidence), raises().reviewState() == ReviewState.APPROVE);
  }

  /**
   * The rows of the review that raised it were lost, so the next one wrote its row, and was not
   * stored. That one only listed the finding: the comment came before it, and after the finding.
   */
  @Test
  void aReviewThatWasNotStoredAndOnlyListedTheFindingDoesNotMakeTheCommentOlder() {
    pr.checksRounds = false;
    pr.states.losesWrites = true;
    raises(ITEM);
    pr.states.losesWrites = false;
    pr.losesResponses = true;
    raises();
    pr.losesResponses = false;
    pr.sayWhileItRan(naming("resolved", ITEM));

    assertEquals(ReviewState.APPROVE, raises().reviewState());
  }

  /**
   * Neither the review that raised the finding nor the one that closed it by the comment was
   * stored, so a third one reads the comment and closes it again, on a file pushed since. The
   * comment is about the file as it was before the push (#1915).
   */
  @ParameterizedTest
  @CsvSource({"high, true", "high, false", "low, true", "low, false"})
  void aFindingClearedBeforeItsFileChangedIsPostedAfterTwoReviewsThatWereNotStored(
      String confidence, boolean unreadable) {
    var finding = race(confidence);
    clearedByReviewsThatWereNotStored(finding, unreadable);
    pr.push(FILE);
    raises();

    assertCounts(raises(finding), finding);
    assertCounts(raises(), finding);
  }

  /** As above, with the file as it was when the comment closed the finding. */
  @ParameterizedTest
  @CsvSource({"high, true", "high, false", "low, true", "low, false"})
  void aFindingClearedOnAFileThatDidNotChangeSinceIsNotPostedAfterTwoReviewsThatWereNotStored(
      String confidence, boolean unreadable) {
    var finding = race(confidence);
    clearedByReviewsThatWereNotStored(finding, unreadable);
    pr.push("src/Unrelated.java");
    raises();

    assertEquals(List.of(), raises(finding).findings());
  }

  /** The finding's own file did not change since, and one its title names did (#1316). */
  @Test
  void aFindingClearedBeforeAFileItNamesChangedIsPostedAfterTwoReviewsThatWereNotStored() {
    var finding = RACE.toBuilder().title("The order map races with Pool.java").build();
    clearedByReviewsThatWereNotStored(finding, false);
    pr.push(OTHER.file());
    raises(OTHER);

    assertCounts(raises(finding), finding, OTHER);
  }

  /** The file was pushed before the comment, and is what the comment is about since. */
  @Test
  void aFindingClearedAfterItsFileChangedIsNotPostedAfterTwoReviewsThatWereNotStored() {
    pr.checksRounds = false;
    pr.losesResponses = true;
    raises(RACE);
    pr.push(FILE);
    say("resolved", RACE);
    raises();
    pr.losesResponses = false;
    raises();

    assertEquals(List.of(), raises(RACE).findings());
  }

  /** The third review closes a copy raised since and cleared anew, so its own head counts. */
  @Test
  void aFindingClearedAgainOnTheChangedFileIsNotPostedAgainThere() {
    clearedByReviewsThatWereNotStored(RACE, false);
    pr.push(FILE);
    raises();
    assertCounts(raises(RACE), RACE);
    say("resolved", RACE);
    raises();

    assertEquals(List.of(), raises(RACE).findings());
  }

  /** A comment closes {@code finding}, in reviews whose results are lost or cannot be read. */
  private void clearedByReviewsThatWereNotStored(
      ReviewResponse.Finding finding, boolean unreadable) {
    pr.checksRounds = false;
    pr.storesUnreadable = unreadable;
    pr.losesResponses = !unreadable;
    raises(finding);
    say("resolved", finding);
    raises();
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(finding)));
    pr.storesUnreadable = false;
    pr.losesResponses = false;
  }

  /** Nothing of the finding changes for a review that runs long after the comment. */
  @Test
  void aCommentStillClosesAFindingRaisedBeforeItManyReviewsLater() {
    raises(RACE);
    raises(OTHER);
    for (var round = 0; round < 5; round++) {
      assertCounts(raises(), RACE, OTHER);
    }
    say("resolved", RACE);
    raises();

    assertCounts(raises(), OTHER);
    assertEquals(List.of(), raises(RACE).findings());
  }
}
