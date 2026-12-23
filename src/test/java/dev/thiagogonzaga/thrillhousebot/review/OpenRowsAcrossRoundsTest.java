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

import static dev.thiagogonzaga.thrillhousebot.review.FollowUpRounds.finding;
import static dev.thiagogonzaga.thrillhousebot.review.FollowUpRounds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * A finding row is open exactly while the rounds count its finding (#1437). {@link FollowUpRounds}
 * checks that after every round whose rows are written, over every multi-round test; these are the
 * rounds where one write is lost, or a finding leaves the count with no status.
 */
class OpenRowsAcrossRoundsTest {

  private static final String FILE = "src/Orders.java";

  private static final ReviewResponse.Finding RACE =
      finding("high", "high", FILE, 10, "Race on the order counter", "Two threads can write it.");
  private static final ReviewResponse.Finding LEAK =
      finding("high", "high", "src/Pool.java", 40, "Connection is never closed", "It leaks.");

  private static final UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> ALL_RESOLVED =
      statuses ->
          statuses.stream()
              .map(
                  status ->
                      new ReviewResponse.PreviousFindingStatus(
                          status.id(), "resolved", "fixed", status.key()))
              .toList();

  private final FollowUpRounds pr = new FollowUpRounds(BlockingStrictness.BALANCED);

  /** A round that reports every listed finding fixed, after a push to {@code file}. */
  private void fixedBy(String file) {
    pr.push(file);
    pr.answer = ALL_RESOLVED;
    pr.round(List.of());
    pr.answer = UnaryOperator.identity();
  }

  @Test
  void aRoundThatClosesAFindingWritesItsRowInTheSameRound() {
    pr.round(List.of(RACE));

    fixedBy(FILE);

    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
  }

  @Test
  void aCloseWhoseRowWasNotWrittenIsWrittenByTheNextRound() {
    pr.round(List.of(RACE));
    pr.states.losesWrites = true;
    fixedBy(FILE);
    pr.states.losesWrites = false;

    pr.round(List.of());

    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
  }

  /** The close was never written, and the finding is back: it is open, not closed late. */
  @Test
  void aFindingRaisedAgainAfterACloseThatWasNotWrittenStaysOpen() {
    pr.round(List.of(RACE));
    pr.states.losesWrites = true;
    fixedBy(FILE);
    pr.states.losesWrites = false;

    pr.round(List.of(RACE));

    assertEquals(Set.of(key(RACE)), pr.states.openKeys());
  }

  @Test
  void anOlderRoundsCloseWhoseRowWasNotWrittenIsWrittenByTheNextRound() {
    pr.round(List.of(RACE));
    pr.round(List.of(LEAK));
    pr.states.losesWrites = true;
    fixedBy(FILE);
    pr.states.losesWrites = false;

    pr.round(List.of());

    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
    assertEquals(Set.of(key(LEAK)), pr.states.openKeys());
  }

  /** A double-check item, with the code it quotes. */
  private static ReviewResponse.Finding item(int line, String quote) {
    return ReviewResponse.Finding.builder()
        .risk("medium")
        .confidence("low")
        .file(FILE)
        .line(line)
        .title("The retry count is never reset")
        .description("The counter keeps the value of the last order.")
        .suggestionOld(quote)
        .build();
  }

  private static final ReviewResponse.Finding ITEM = item(20, "retries = retries + 1;");
  private static final ReviewResponse.Finding ITEM_AGAIN = item(21, "attempts = attempts + 1;");

  /** The file with the line {@code finding} quotes and no other. */
  private void shows(ReviewResponse.Finding finding) {
    pr.patches.put(FILE, "@@ -0,0 +" + finding.line() + ",1 @@\n+" + finding.suggestionOld());
  }

  /**
   * The item's code left the diff in the round that raised it again elsewhere: the close was
   * dropped for the replacement, and the row stayed open with no finding counted under its key.
   */
  @Test
  void anItemWhoseCodeLeftInTheRoundThatReplacedItIsClosedInThatRound() {
    shows(ITEM);
    pr.round(List.of(ITEM));
    pr.round(List.of(LEAK));
    pr.push(FILE);
    shows(ITEM_AGAIN);
    pr.modelReports = false;

    pr.round(List.of(ITEM_AGAIN));

    assertEquals(FindingLedger.SUPERSEDED, pr.states.statusOf(key(ITEM)));
    assertEquals(Set.of(key(LEAK), key(ITEM_AGAIN)), pr.states.openKeys());
  }

  /** The item raised again on a thread, whose round could not mark the item's row replaced. */
  @Test
  void aReplacementWhoseRowWasNotWrittenIsWrittenByTheNextRound() {
    var thread =
        finding("medium", "high", FILE, 21, ITEM.title(), "The counter is never set back.");
    pr.round(List.of(ITEM));
    pr.states.losesWrites = true;
    pr.round(List.of(thread));
    pr.states.losesWrites = false;

    pr.round(List.of());

    assertEquals(FindingLedger.REPLACED, pr.states.statusOf(key(ITEM)));
    assertEquals(Set.of(key(thread)), pr.states.openKeys());
  }

  /** A round whose review, threads and rows are posted and written, and whose response is lost. */
  private void notStored(ReviewResponse.Finding raised) {
    pr.losesResponses = true;
    pr.round(List.of(raised));
    pr.losesResponses = false;
  }

  @Test
  void aFindingOfARoundWhoseResponseWasLostIsStillCountedAndChecked() {
    pr.round(List.of(LEAK));
    notStored(RACE);

    // The harness checks that the rows left open are the findings the round counts.
    var next = pr.round(List.of());

    assertEquals(2, next.unresolvedPreviousCount());
    assertEquals(Set.of(key(LEAK), key(RACE)), pr.states.openKeys());
    assertEquals(2, pr.round(List.of()).unresolvedPreviousCount(), "and in every round after");
  }

  @Test
  void aFindingOfTheOnlyRoundWhoseResponseWasLostIsCountedUntilItIsFixed() {
    notStored(RACE);

    assertEquals(1, pr.round(List.of()).unresolvedPreviousCount());
    fixedBy(FILE);

    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
    assertEquals(0, pr.round(List.of()).unresolvedPreviousCount(), "closed once");
  }

  /** The stored rounds say the finding is resolved; the round that raised it again is lost. */
  @Test
  void aClosedFindingRaisedAgainByARoundWhoseResponseWasLostStaysOpen() {
    pr.round(List.of(RACE));
    fixedBy(FILE);
    notStored(RACE);

    assertEquals(1, pr.round(List.of()).unresolvedPreviousCount());
    assertEquals(FindingLedger.OPEN, pr.states.statusOf(key(RACE)));

    fixedBy(FILE);
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
  }

  /** The row was closed, and the round that closed it is not stored: the round after decides. */
  @Test
  void aCloseWhoseResponseWasLostIsWeighedAgain() {
    pr.patches.put(FILE, "@@ -0,0 +10,1 @@\n+count = count + 1;");
    pr.round(List.of(RACE));
    pr.losesResponses = true;
    fixedBy(FILE);
    pr.losesResponses = false;
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));

    assertEquals(1, pr.round(List.of()).unresolvedPreviousCount());

    assertEquals(FindingLedger.OPEN, pr.states.statusOf(key(RACE)));
  }

  /**
   * The close is on record, its thread could not be resolved: the next round tries it once more.
   */
  @Test
  void aCloseWhoseThreadStayedOpenHandsItsThreadToTheNextRound() {
    pr.round(List.of(RACE));
    pr.unresolvedThreads = Set.of(key(RACE));
    fixedBy(FILE);
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
    assertEquals(List.of(), pr.lastThreads);

    pr.unresolvedThreads = Set.of();
    pr.round(List.of());

    assertEquals(
        List.of(key(RACE)), pr.lastThreads.stream().map(AddressedThreads.Left::key).toList());
    assertEquals(1, pr.lastThreads.getFirst().rootIds().size());
    assertFalse(pr.lastMoved, "the pull request heard of the close when it happened");

    pr.round(List.of());
    assertEquals(List.of(), pr.lastThreads, "done");
  }

  /** The thread is resolved and the row was not written: both are looked at again, quietly. */
  @Test
  void aCloseWrittenLateHandsItsThreadOnAndPostsNothing() {
    pr.round(List.of(RACE));
    pr.states.losesWrites = true;
    fixedBy(FILE);
    pr.states.losesWrites = false;

    pr.round(List.of());

    assertEquals(
        List.of(key(RACE)), pr.lastThreads.stream().map(AddressedThreads.Left::key).toList());
    assertFalse(pr.lastMoved);
  }

  /**
   * A restart stopped the round after it had posted (#1879): its result is stored, and neither the
   * row nor the thread was reached.
   */
  @Test
  void aCloseOfARoundARestartStoppedIsFinishedByTheNextReview() {
    pr.round(List.of(RACE));
    pr.states.losesWrites = true;
    pr.unresolvedThreads = Set.of(key(RACE));
    fixedBy(FILE);
    pr.states.losesWrites = false;
    pr.unresolvedThreads = Set.of();
    assertEquals(Set.of(key(RACE)), pr.states.openKeys());

    pr.round(List.of());

    assertEquals(List.of(key(RACE)), handedOn());
    assertEquals(1, pr.lastThreads.getFirst().rootIds().size());
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
  }

  /** The threads the newest round handed on, by finding key. */
  private List<String> handedOn() {
    return pr.lastThreads.stream().map(AddressedThreads.Left::key).toList();
  }

  /** Checks that the newest round counts {@code finding}, does not approve and leaves it open. */
  private void assertStillOpen(ReviewResponse.Finding finding, ReviewResult round) {
    assertTrue(pr.states.openKeys().contains(key(finding)), "the row");
    assertTrue(
        OpenSetInvariants.openSet(round, BlockingStrictness.BALANCED).containsKey(key(finding)),
        "the count");
    assertNotEquals(ReviewState.APPROVE, round.reviewState());
    assertFalse(handedOn().contains(key(finding)), "its live thread is not handed on");
  }

  @Test
  void aFindingRaisedAgainOnAHeadAForcePushBroughtBackStaysOpen() {
    pr.checkOut("H1");
    pr.round(List.of(RACE));
    fixedBy(FILE);
    pr.checkOut("H1");
    notStored(RACE);
    pr.checkOut("H3");

    assertStillOpen(RACE, pr.round(List.of()));
  }

  @Test
  void aFindingRaisedAgainOnTheHeadThatClosedItStaysOpen() {
    pr.checkOut("H1");
    pr.round(List.of(RACE));
    pr.say("@thrillhousebot resolved " + FILE + ":10 — " + RACE.title());
    pr.round(List.of());
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
    pr.forgetConversation();
    notStored(RACE);

    assertStillOpen(RACE, pr.round(List.of()));
  }

  @Test
  void aFindingRaisedAgainOnARowItsCloseNeverReachedStaysOpen() {
    pr.checkOut("H1");
    pr.round(List.of(RACE));
    pr.states.losesWrites = true;
    fixedBy(FILE);
    pr.states.losesWrites = false;
    notStored(RACE);

    assertStillOpen(RACE, pr.round(List.of()));
  }

  /**
   * No write is lost here. The model says nothing of a finding a maintainer cleared, so the
   * backstop closes it and its thread is resolved; the round after was shown it as still open, and
   * its answer opened the row again. The next round that said nothing dropped it from the count
   * with the row open: the state the report shows (#1437).
   */
  @Test
  void aFindingTheBackstopClosedIsNotShownToTheModelAgain() {
    pr.round(List.of(RACE));
    pr.modelReports = false;
    pr.say("@thrillhousebot resolved " + FILE + ":10 — " + RACE.title());
    pr.round(List.of());
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
    pr.forgetConversation();
    pr.modelReports = true;

    assertEquals(0, pr.round(List.of()).unresolvedPreviousCount());

    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
  }

  /** The same with no word from anyone: the suggested fix landed, and the model did not say so. */
  @Test
  void aFindingClosedBecauseItsFixLandedStaysClosedWhateverTheModelSaysNext() {
    var guarded =
        RACE.toBuilder()
            .suggestionOld("write(order);")
            .suggestionNew("lock.lock(); // guard\nwrite(order);")
            .build();
    pr.patches.put(FILE, "@@ -0,0 +10,1 @@\n+write(order);");
    pr.round(List.of(guarded));
    pr.push(FILE);
    pr.patches.put(FILE, "@@ -0,0 +10,2 @@\n+lock.lock(); // guard\n+write(order);");
    pr.modelReports = false;
    pr.round(List.of());
    pr.modelReports = true;
    pr.round(List.of());
    pr.modelReports = false;

    pr.round(List.of());

    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
  }

  /** The item's defect raised at another line, on a thread. */
  private static final ReviewResponse.Finding ITEM_THREAD =
      finding("medium", "high", FILE, 21, ITEM.title(), "The counter is never set back.");

  /** The same defect rated lower, on a thread: the item raised again beside it says more. */
  private static final ReviewResponse.Finding LOWER_THREAD =
      finding("low", "high", FILE, 21, ITEM.title(), "The counter is never set back.");

  @Test
  void anItemOpenedAgainAfterTheFindingThatReplacedItIsCountedUntilItIsClosed() {
    pr.round(List.of(ITEM));
    fixedBy(FILE);
    pr.round(List.of(LOWER_THREAD));
    notStored(ITEM);
    assertEquals(Set.of(key(ITEM), key(LOWER_THREAD)), pr.states.openKeys());
    pr.push(FILE);
    pr.answer =
        statuses ->
            ALL_RESOLVED.apply(
                statuses.stream()
                    .filter(status -> key(LOWER_THREAD).equals(status.key()))
                    .toList());
    pr.patches.put(FILE, "@@ -0,0 +20,1 @@\n+" + ITEM.suggestionOld());

    assertStillOpen(ITEM, pr.round(List.of()));
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(LOWER_THREAD)));
  }

  @Test
  void anItemOfARoundThatWasNotStoredIsReplacedInTheRoundThatRaisesItsThread() {
    notStored(ITEM);

    pr.round(List.of(ITEM_THREAD));

    assertEquals(FindingLedger.REPLACED, pr.states.statusOf(key(ITEM)));
    assertEquals(Set.of(key(ITEM_THREAD)), pr.states.openKeys());
    assertEquals(1, pr.open().size());
    pr.round(List.of());
    assertEquals(Set.of(key(ITEM_THREAD)), pr.states.openKeys());
  }

  /** Released versions wrote a row for a finding with no file, and rounds count one (#1437). */
  @Test
  void aFindingWithNoFileHasARowWhileItIsCountedAndAClosedOneAfter() {
    var noFile = finding("high", "high", null, 0, "The change has no tests", "None at all.");
    // It leaves the count with no status, as before: only the round right after it holds one.
    pr.checksRounds = false;

    pr.round(List.of(noFile));
    assertEquals(Set.of(key(noFile)), pr.states.openKeys());
    pr.round(List.of());
    assertEquals(Set.of(key(noFile)), pr.states.openKeys());
    pr.round(List.of(LEAK));
    pr.round(List.of());

    assertEquals(Set.of(key(LEAK)), pr.states.openKeys());
    assertEquals(FindingLedger.SUPERSEDED, pr.states.statusOf(key(noFile)));
  }

  /** How many statuses of {@code round} close {@code finding} as resolved. */
  private static long closes(ReviewResult round, ReviewResponse.Finding finding) {
    return round.previousStatuses().stream()
        .filter(status -> "resolved".equals(status.status()) && status.fromEarlierRound())
        .filter(status -> key(finding).equals(key(status.earlierRound().finding())))
        .count();
  }

  /**
   * The round that raised the finding posted it, and its response was never stored. A maintainer
   * answered {@code resolved} on its thread, which closed the row: the next round still reads that
   * reply, and says that the finding is closed.
   */
  @Test
  void aReplyOnAFindingWhoseResponseWasLostIsReadByTheNextRound() {
    notStored(RACE);
    pr.resolvedByReply(RACE);

    var next = pr.round(List.of());

    assertEquals(1, closes(next, RACE));
    assertTrue(pr.lastMoved, "the pull request has not heard of the close");
    assertFalse(pr.states.rows.get(key(RACE)).status().unfinished());
    assertEquals(0, closes(pr.round(List.of()), RACE), "closed once");
  }

  /** The maintainer answered once: neither the next round nor a later one opens a new thread. */
  @Test
  void aFindingClosedByAReplyIsNotPostedAgainWhenItsResponseWasLost() {
    notStored(RACE);
    pr.resolvedByReply(RACE);

    for (var round : List.of("the next one", "the one after", "and any later one")) {
      var result = pr.round(List.of(RACE));

      assertEquals(1, pr.threadsOn(FILE), round);
      assertEquals(ReviewState.APPROVE, result.reviewState(), round);
      assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)), round);
    }
  }

  /**
   * A decline on the thread is weighed again in every round, since no round stores it as a close:
   * the finding stays known by its row, and is not posted again beside the declined thread.
   */
  @Test
  void aFindingDeclinedOnItsThreadIsNotPostedAgainWhenItsResponseWasLost() {
    notStored(RACE);
    pr.reply(RACE, "This is intended, we will not change it.");

    for (var round : List.of("the next one", "the one after", "and any later one")) {
      var result = pr.round(List.of(RACE));

      assertEquals(1, pr.threadsOn(FILE), round);
      assertEquals(ReviewState.APPROVE, result.reviewState(), round);
      assertEquals(FindingLedger.JUSTIFIED, pr.states.statusOf(key(RACE)), round);
    }
    assertFalse(pr.lastMoved, "the pull request heard of the decline once");
  }

  /**
   * The line was rewritten since, so the finding under review is not the one still in the diff. The
   * maintainer answered it all the same: it is not posted again, stored round or not.
   */
  @Test
  void anAnsweredFindingIsNotPostedAgainOnRewrittenCodeWhetherItsRoundWasStoredOrNot() {
    var before = RACE.toBuilder().suggestionOld("count = count + 1;").build();
    var after = RACE.toBuilder().suggestionOld("total.add(order.lines());").build();
    for (var lost : List.of(false, true)) {
      var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
      rounds.patches.put(FILE, "@@ -0,0 +10,1 @@\n+" + before.suggestionOld());
      rounds.losesResponses = lost;
      rounds.round(List.of(before));
      rounds.losesResponses = false;
      rounds.resolvedByReply(before);
      rounds.push(FILE);
      rounds.patches.put(FILE, "@@ -0,0 +10,1 @@\n+" + after.suggestionOld());

      rounds.round(List.of(after));

      assertEquals(1, rounds.threadsOn(FILE), "response lost: " + lost);
    }
  }

  /** The round that read the reply was not stored either, so the next one reads it again. */
  @Test
  void aReplyReadByARoundThatWasNotStoredIsReadAgain() {
    pr.checksRounds = false;
    notStored(RACE);
    pr.resolvedByReply(RACE);
    pr.losesResponses = true;
    pr.round(List.of());
    pr.losesResponses = false;

    assertEquals(ReviewState.APPROVE, pr.round(List.of(RACE)).reviewState());

    assertEquals(1, pr.threadsOn(FILE));
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
  }

  /** The stored rounds closed the finding, and it was raised again by the lost one. */
  @Test
  void aReplyOnAFindingRaisedAgainByALostRoundIsReadByTheNextRound() {
    pr.round(List.of(RACE));
    fixedBy(FILE);
    notStored(RACE);
    pr.resolvedByReply(RACE);

    assertEquals(1, closes(pr.round(List.of(RACE)), RACE));
    assertEquals(2, pr.threadsOn(FILE));
    assertEquals(Set.of(), pr.states.openKeys());
  }

  @Test
  void aReplyGitHubDoesNotConfirmLeavesAFindingWhoseResponseWasLostOpen() {
    notStored(RACE);
    pr.resolvedByReply(RACE);
    pr.writers = VerifiedWriters.none();

    assertStillOpen(RACE, pr.round(List.of()));
  }

  /** A round that could not read the rows read no reply either, so it settles nothing. */
  @Test
  void aReplyOnALostFindingWaitsForARoundThatReadsTheRows() {
    notStored(RACE);
    pr.resolvedByReply(RACE);
    // The round that read no row says nothing of the finding, which the harness would report.
    pr.checksRounds = false;
    pr.losesReads = true;
    pr.round(List.of());
    pr.losesReads = false;
    assertTrue(pr.states.rows.get(key(RACE)).status().unfinished());

    assertEquals(1, closes(pr.round(List.of(RACE)), RACE));
    assertEquals(1, pr.threadsOn(FILE));
  }

  /**
   * The close was written a round late, and that round could not resolve the thread either. The row
   * is one a stored round closed, not one a reply closed and no review has read.
   */
  @Test
  void aCloseWrittenLateWhoseThreadStaysOpenIsStillAClose() {
    pr.round(List.of(RACE));
    pr.states.losesWrites = true;
    fixedBy(FILE);
    pr.states.losesWrites = false;
    pr.unresolvedThreads = Set.of(key(RACE));
    pr.round(List.of());
    pr.unresolvedThreads = Set.of();

    var next = pr.round(List.of());

    assertEquals(0, next.unresolvedPreviousCount());
    assertEquals(FindingLedger.RESOLVED, pr.states.statusOf(key(RACE)));
    assertEquals(Set.copyOf(pr.threadsOf(RACE)), pr.handedOn(RACE));
  }

  /** The round raised the finding on a new thread, and was killed before it wrote anything else. */
  private void raisedByAKilledRound(ReviewResponse.Finding finding) {
    pr.states.losesWrites = true;
    notStored(finding);
    pr.states.losesWrites = false;
  }

  /**
   * The close left its thread open for the next review to resolve. The thread opened since is a
   * finding raised again, and stays open whatever became of the round that opened it.
   */
  @Test
  void aThreadOpenedAfterTheCloseIsNotTriedWithTheOneTheCloseLeft() {
    pr.checksRounds = false;
    pr.round(List.of(RACE));
    pr.unresolvedThreads = Set.of(key(RACE));
    fixedBy(FILE);
    pr.unresolvedThreads = Set.of();
    raisedByAKilledRound(RACE);
    assertEquals(2, pr.threadsOf(RACE).size());

    pr.round(List.of());

    assertEquals(Set.of(pr.threadsOf(RACE).getFirst()), pr.handedOn(RACE));
  }

  /** The same after a close whose row could not be written. */
  @Test
  void aThreadOpenedAfterACloseWrittenLateIsNotTried() {
    pr.checksRounds = false;
    pr.round(List.of(RACE));
    pr.states.losesWrites = true;
    fixedBy(FILE);
    pr.states.losesWrites = false;
    raisedByAKilledRound(RACE);

    pr.round(List.of());

    assertEquals(Set.of(pr.threadsOf(RACE).getFirst()), pr.handedOn(RACE));
  }

  /** A maintainer's directive on the conversation that names {@code finding}. */
  private void clearedInConversation(ReviewResponse.Finding finding) {
    pr.say(
        "@thrillhousebot resolved "
            + finding.file()
            + ":"
            + finding.line()
            + " — "
            + finding.title());
  }

  /**
   * The round that raised the finding was not stored, and a maintainer cleared it on the
   * conversation. Nothing was pushed since, so no later round posts it again, thread or not.
   */
  @Test
  void aFindingClearedOnTheConversationIsNotPostedAgainWhenItsResponseWasLost() {
    for (var finding : List.of(RACE, ITEM)) {
      for (var lost : List.of(false, true)) {
        var when = finding.title() + ", response lost: " + lost;
        var rounds = new OpenRowsAcrossRoundsTest();
        rounds.pr.checksRounds = false;
        rounds.pr.losesResponses = lost;
        rounds.pr.round(List.of(finding));
        rounds.pr.losesResponses = false;
        rounds.clearedInConversation(finding);

        for (var round = 2; round < 6; round++) {
          var result = rounds.pr.round(List.of(finding));

          assertEquals(List.of(), result.findings(), when + ", round " + round);
          assertEquals(ReviewState.APPROVE, result.reviewState(), when + ", round " + round);
        }
      }
    }
  }

  /**
   * A stored round raised it too, on the file as it was before, and it was closed since. What the
   * lost round raised is a new finding, and the clear that answered that one stands.
   */
  @Test
  void aFindingRaisedAgainByALostRoundAndClearedIsNotPostedAgain() {
    pr.checksRounds = false;
    pr.round(List.of(RACE));
    fixedBy(FILE);
    notStored(RACE);
    clearedInConversation(RACE);
    pr.round(List.of());

    var result = pr.round(List.of(RACE));

    assertEquals(List.of(), result.findings());
    assertEquals(ReviewState.APPROVE, result.reviewState());
  }

  /** A change to the file can bring the defect back, and the old directive does not answer that. */
  @Test
  void aFindingClearedOnTheConversationIsPostedAgainOnceItsFileChanged() {
    pr.checksRounds = false;
    notStored(RACE);
    clearedInConversation(RACE);
    pr.round(List.of());
    pr.push(FILE);

    assertEquals(1, pr.round(List.of(RACE)).findings().size());
  }

  private static final ReviewResponse.Finding NO_FILE =
      finding("high", "high", null, 0, "The change has no tests", "None at all.");

  /** Checks that the newest round neither approves over {@link #NO_FILE} nor closes its row. */
  private void assertHeldForNoFile(ReviewResult round, String when) {
    assertNotEquals(ReviewState.APPROVE, round.reviewState(), when);
    assertEquals(FindingLedger.OPEN, pr.states.statusOf(key(NO_FILE)), when);
  }

  /**
   * No review can place a finding with no file, so none can say that it was fixed. The approval is
   * held for it in every review of the head that first said so, and a push after that ends it.
   */
  @Test
  void aFindingWithNoFileWhoseResponseWasLostHoldsTheApprovalUntilAPushAfterTheHold() {
    pr.checksRounds = false;
    pr.checkOut("H1");
    notStored(NO_FILE);
    var held = pr.round(List.of());
    assertHeldForNoFile(held, "the head that raised it");
    // The hold outlives the round and has no thread to look at, and both texts say so.
    assertTrue(
        held.summaryMarkdown().startsWith(ReviewResult.PRIOR_ROUNDS_HELD_UNTIL_PUSH_NOTICE),
        held.summaryMarkdown());
    assertEquals(
        "No new issues found. " + ReviewResult.PRIOR_ROUNDS_HELD_UNTIL_PUSH_BRIEF,
        CheckSummaries.of(held));
    pr.checkOut("H1");
    assertHeldForNoFile(pr.round(List.of()), "nothing was pushed");

    pr.checkOut("H2");

    assertEquals(ReviewState.APPROVE, pr.round(List.of()).reviewState());
    assertEquals(FindingLedger.SUPERSEDED, pr.states.statusOf(key(NO_FILE)));
  }

  /** A stored round raised it as well: what the lost one raised on this head is still not fixed. */
  @Test
  void aFindingWithNoFileRaisedAgainByALostRoundHoldsTheApprovalToo() {
    pr.checksRounds = false;
    pr.checkOut("H1");
    pr.round(List.of(NO_FILE));
    notStored(NO_FILE);
    pr.modelReports = false;

    assertHeldForNoFile(pr.round(List.of()), "the head the lost round reviewed");
  }

  /** Rows that could not be read hold the approval for that round alone. */
  @Test
  void aRoundThatCouldNotReadTheRowsSaysItsHoldIsForThatRound() {
    pr.checksRounds = false;
    pr.round(List.of());
    pr.losesReads = true;

    var held = pr.round(List.of());

    assertTrue(
        held.summaryMarkdown().startsWith(ReviewResult.PRIOR_ROUNDS_UNREADABLE_NOTICE),
        held.summaryMarkdown());
    assertEquals(
        "No new issues found. " + ReviewResult.PRIOR_ROUNDS_UNREADABLE_BRIEF,
        CheckSummaries.of(held));
  }

  /** The push came before any review said that a finding may be missing. */
  @Test
  void aPushBeforeTheHoldDoesNotEndIt() {
    pr.checksRounds = false;
    pr.checkOut("H1");
    notStored(NO_FILE);
    pr.checkOut("H2");
    assertHeldForNoFile(pr.round(List.of()), "the first review to say so");
    assertHeldForNoFile(pr.round(List.of()), "nothing was pushed since");

    pr.checkOut("H3");

    assertEquals(ReviewState.APPROVE, pr.round(List.of()).reviewState());
  }

  /** A review with a finding of its own says nothing of the missing one, so the hold waits. */
  @Test
  void aReviewThatHeldNothingForItDoesNotEndTheHold() {
    pr.checksRounds = false;
    pr.checkOut("H1");
    notStored(NO_FILE);
    pr.checkOut("H2");
    pr.round(List.of(LEAK));
    pr.push("src/Pool.java");
    pr.answer = ALL_RESOLVED;

    assertHeldForNoFile(pr.round(List.of()), "the first review with nothing else to say");
  }
}
