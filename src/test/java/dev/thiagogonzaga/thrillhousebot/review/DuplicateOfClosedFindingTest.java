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
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A finding raised again is dropped as a duplicate only when the finding it duplicates is counted
 * as open in the same round, or a maintainer's answer settles it (#1890). Each test runs whole
 * rounds ({@link FollowUpRounds}), so what a round drops is held against what it counts.
 */
class DuplicateOfClosedFindingTest {

  private static final String FILE = "src/Orders.java";
  private static final String TITLE = "The retry count is never reset";

  private static final String CODE = "retries = retries + 1;";

  /** A double-check item, and the same defect raised with a thread of its own. */
  private static final ReviewResponse.Finding ITEM = retry("low", 20);

  private static final ReviewResponse.Finding THREAD = retry("high", 21);

  private static ReviewResponse.Finding retry(String confidence, int line) {
    return FollowUpRounds.finding(
            "medium",
            confidence,
            FILE,
            line,
            TITLE,
            "The counter keeps the value of the last order.")
        .toBuilder()
        .suggestionOld(CODE)
        .build();
  }

  private static final String CLIENT = "src/Client.java";

  /**
   * A double-check item and the thread that replaced it, on two files: the item is no repeat of the
   * thread, so the guard over answered threads does not see it.
   */
  private static final ReviewResponse.Finding PAGE_ITEM =
      page("low", "src/Main.java", "syncSensors fetches only the first registry page");

  private static final ReviewResponse.Finding PAGE_THREAD =
      page("high", CLIENT, "syncSensors fetches only the first page of the registry");

  private static ReviewResponse.Finding page(String confidence, String file, String title) {
    return FollowUpRounds.finding("medium", confidence, file, 3, title, "The rest is never read.")
        .toBuilder()
        .suggestionOld("sync(first);")
        .build();
  }

  /** Another defect, which takes the place of the newest round that raised something. */
  private static final ReviewResponse.Finding OTHER =
      FollowUpRounds.finding(
          "high", "high", "src/Pool.java", 40, "Connection is never closed", "It leaks.");

  private static final String FIX = "if (sent) { retries = 0; }";

  private final FollowUpRounds pr = new FollowUpRounds(BlockingStrictness.BALANCED);

  /** The flagged code is in the diff whatever is pushed, so nothing leaves as gone. */
  @BeforeEach
  void theCodeStays() {
    pr.patches.put(FILE, "@@ -0,0 +20,2 @@\n+" + CODE + "\n+" + CODE);
  }

  /** A copy each time: a stored round is parsed anew, and copies are told apart by identity. */
  private ReviewResult raises(ReviewResponse.Finding... findings) {
    return pr.round(List.of(findings).stream().map(f -> f.toBuilder().build()).toList());
  }

  private void modelResolves() {
    modelReports("resolved");
  }

  /** The model reports {@code findings}, or every listed one, as {@code status}. */
  private void modelReports(String status, ReviewResponse.Finding... findings) {
    var keys = Stream.of(findings).map(FollowUpRounds::key).toList();
    pr.answer =
        statuses ->
            statuses.stream()
                .map(
                    listed ->
                        keys.isEmpty() || keys.contains(listed.key())
                            ? new ReviewResponse.PreviousFindingStatus(
                                listed.id(), status, "seen", listed.key())
                            : listed)
                .toList();
  }

  /** A maintainer's directive on the pull request conversation. */
  private void say(String directive, ReviewResponse.Finding finding) {
    pr.say(
        "@thrillhousebot "
            + directive
            + " "
            + finding.file()
            + ":"
            + finding.line()
            + " — "
            + finding.title()
            + "\nWe looked at it.");
  }

  private void modelStopsResolving() {
    pr.answer = UnaryOperator.identity();
  }

  private void assertCounts(ReviewResult round, ReviewResponse.Finding finding) {
    assertNotEquals(ReviewState.APPROVE, round.reviewState());
    assertEquals(
        Set.of(key(finding)),
        OpenSetInvariants.openSet(round, BlockingStrictness.BALANCED).keySet());
  }

  /** The round posts nothing, counts nothing and approves. */
  private static void assertStaysOut(ReviewResult round) {
    assertEquals(List.of(), round.findings());
    assertEquals(ReviewState.APPROVE, round.reviewState());
  }

  /** The item is listed, a thread replaces it, and the thread is closed by a fix. */
  private void itemReplacedByAThreadThatWasFixed() {
    raises(ITEM);
    raises(THREAD);
    pr.push(FILE);
    modelResolves();
    raises();
    modelStopsResolving();
  }

  @Test
  void anItemRaisedAgainAfterTheThreadThatReplacedItWasFixedIsCounted() {
    itemReplacedByAThreadThatWasFixed();
    pr.push(FILE);

    assertCounts(raises(ITEM), ITEM);
    assertCounts(raises(), ITEM);
  }

  /** The thread replaced an item that had replaced this one: the last of them decides. */
  @Test
  void anItemReplacedThroughAnotherItemIsCountedOnceTheThreadIsFixed() {
    var between = retry("low", 22);
    raises(ITEM);
    raises(between);
    raises(THREAD);
    pr.push(FILE);
    modelResolves();
    raises();
    modelStopsResolving();

    assertCounts(raises(ITEM), ITEM);
  }

  @Test
  void anItemThatRepeatsTheOpenThreadThatReplacedItIsDroppedAndCountedOnce() {
    raises(ITEM);
    raises(THREAD);
    pr.push(FILE);

    assertCounts(raises(ITEM), THREAD);
    assertCounts(raises(), THREAD);
    assertEquals(1, pr.threadsOn(FILE));
  }

  /** The item it repeats is carried by the thread, though the thread is rated below both. */
  @Test
  void anItemRatedAboveTheOpenThreadThatReplacedItIsDroppedAndCountedOnce() {
    var lower = THREAD.toBuilder().risk("low").build();
    raises(ITEM);
    raises(lower);

    assertCounts(raises(ITEM), lower);
  }

  @Test
  void anItemStillOpenThatIsRaisedAgainIsDroppedAndCountedOnce() {
    raises(ITEM);
    pr.push(FILE);

    var again = raises(ITEM);

    assertEquals(List.of(), again.findings());
    assertCounts(again, ITEM);
  }

  /** {@code /resolve} closes the threads on GitHub and no finding: the thread is counted. */
  @Test
  void theResolveCommandLeavesTheThreadCountedAndTheItemOut() {
    raises(ITEM);
    raises(THREAD);
    pr.say("/resolve");

    assertCounts(raises(ITEM), THREAD);
  }

  @Test
  void anItemWhoseThreadWasDeclinedInAReplyStaysOutWhateverIsPushed() {
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    pr.reply(PAGE_THREAD, "This is intended, we will not change it.");
    modelReports("justified");
    assertEquals(ReviewState.APPROVE, raises().reviewState());
    modelStopsResolving();

    assertStaysOut(raises(PAGE_ITEM));
    pr.push(CLIENT);
    assertStaysOut(raises(PAGE_ITEM));
  }

  /** The thread's round is no longer the newest that raised something: the backstop weighs it. */
  @Test
  void anItemWhoseOlderThreadWasDeclinedInAReplyStaysOut() {
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    raises(OTHER);
    pr.reply(PAGE_THREAD, "This is intended, we will not change it.");
    assertCounts(raises(), OTHER);

    assertCounts(raises(PAGE_ITEM), OTHER);
  }

  @Test
  void anItemWhoseThreadWasDeclinedOnTheConversationStaysOutWhateverIsPushed() {
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    say("declined", PAGE_THREAD);

    assertStaysOut(raises(PAGE_ITEM));
    assertStaysOut(raises(PAGE_ITEM));
    pr.push(CLIENT);
    assertStaysOut(raises(PAGE_ITEM));
    // The round that recorded the decline is stored, so the comment is not needed any more.
    pr.forgetConversation();
    assertStaysOut(raises(PAGE_ITEM));
  }

  /** The model reports {@code finding} fixed after a push to {@code file}. */
  private void fixes(String file, ReviewResponse.Finding finding) {
    pr.push(file);
    modelReports("resolved", finding);
    raises();
    modelStopsResolving();
  }

  /** The item itself was declined, not the thread that replaced it, which a push then fixed. */
  @Test
  void anItemDeclinedAfterAThreadReplacedItStaysOutOnceTheThreadIsFixed() {
    raises(ITEM);
    raises(THREAD);
    say("declined", ITEM);
    raises();
    fixes(FILE, THREAD);

    assertStaysOut(raises(ITEM));
    assertStaysOut(raises(ITEM));
  }

  @Test
  void anItemDeclinedBeforeAThreadReplacedItStaysOutOnceTheThreadIsFixed() {
    raises(ITEM);
    raises(OTHER);
    say("declined", ITEM);
    raises();
    raises(THREAD);
    fixes(FILE, THREAD);

    assertCounts(raises(ITEM), OTHER);
    assertCounts(raises(ITEM), OTHER);
  }

  @Test
  void aDeclinedItemStaysOutOnceTheThreadOnAnotherFileIsFixed() {
    showThePages();
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    say("declined", PAGE_ITEM);
    fixes(CLIENT, PAGE_THREAD);

    assertStaysOut(raises(PAGE_ITEM));
  }

  /** The decline names the copy between the item and the thread: one the item was replaced by. */
  @Test
  void anItemStaysOutWhenTheCopyThatReplacedItWasDeclined() {
    var first = ITEM.toBuilder().risk("low").build();
    var between = retry("low", 22);
    raises(first);
    raises(between);
    raises(OTHER);
    say("declined", between);
    raises();
    raises(THREAD);
    fixes(FILE, THREAD);

    assertCounts(raises(first), OTHER);
  }

  /** The decline is on record for the first copy, and the later one is what the replay holds. */
  @Test
  void anItemStaysOutWhenItsDeclinedCopyWasReplacedAndTheReplacementFixed() {
    var first = ITEM.toBuilder().risk("low").build();
    var between = retry("low", 22);
    raises(first);
    say("declined", first);
    assertStaysOut(raises());
    pr.forgetConversation();
    raises(between);
    raises(THREAD);
    fixes(FILE, THREAD);

    assertStaysOut(raises(first));
  }

  /**
   * The maintainer declined the item, and the thread that replaced it is raised again in the round
   * that reports it fixed: the decline covers a copy no more severe than the item, not a worse one.
   */
  @ParameterizedTest
  @ValueSource(strings = {"medium", "high"})
  void aDeclinedItemKeepsAThreadOutUnlessItIsMoreSevere(String risk) {
    var thread = THREAD.toBuilder().risk(risk).build();
    raises(ITEM);
    say("declined", ITEM);
    raises(thread);
    pr.push(FILE);
    modelReports("resolved", thread);

    var again = raises(thread);

    if ("high".equals(risk)) {
      assertCounts(again, thread);
    } else {
      assertStaysOut(again);
    }
  }

  /** The item's own clear covers it like a decline, while its file is as it was. */
  @Test
  void aClearedItemStaysOutOnceItsThreadOnAnotherFileIsFixedUntilItsOwnFileChanges() {
    showThePages();
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    say("resolved", PAGE_ITEM);
    fixes(CLIENT, PAGE_THREAD);

    assertStaysOut(raises(PAGE_ITEM));
    pr.push(PAGE_ITEM.file());
    assertCounts(raises(PAGE_ITEM), PAGE_ITEM);
  }

  /**
   * A comment covers only what was raised before it: this one was written before the item was
   * raised at all, so it does not answer for the item once the thread that replaced it is fixed.
   */
  @Test
  void aClearWrittenBeforeTheItemWasRaisedKeepsNoRepeatOut() {
    pr.checkOut("H1");
    raises(OTHER);
    say("resolved", ITEM);
    raises(ITEM, OTHER);
    pr.push(FILE);
    raises(THREAD);
    pr.checkOut("H1");
    modelReports("resolved", THREAD);

    var again = raises(THREAD);

    assertEquals(
        Set.of(key(THREAD), key(OTHER)),
        OpenSetInvariants.openSet(again, BlockingStrictness.BALANCED).keySet());
  }

  /** With no known start a round's findings cannot be told from what a comment covered. */
  @Test
  void aClearKeepsNoRepeatOutWhenTheRoundsStartIsNotKnown() {
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    say("resolved", PAGE_THREAD);
    var ctx = pr.context(List.of(PAGE_ITEM));

    assertEquals(List.of(), pr.guarded(ctx, List.of(PAGE_ITEM)).findings());
    assertEquals(
        List.of(PAGE_ITEM),
        pr.guarded(ctx.toBuilder().priorRoundStarts(List.of()).build(), List.of(PAGE_ITEM))
            .findings());
  }

  /** A clear of the middle copy covers the item too: no other step looks for it there. */
  @Test
  void anItemStaysOutWhenTheCopyThatReplacedItWasCleared() {
    showThePages();
    var first = PAGE_ITEM.toBuilder().risk("low").build();
    var between =
        page("low", "src/Third.java", "syncSensors fetches only the first page of the registry");
    raises(first);
    raises(between);
    raises(PAGE_THREAD);
    say("resolved", between);
    fixes(CLIENT, PAGE_THREAD);

    assertStaysOut(raises(first));
    pr.push("src/Third.java");
    assertCounts(raises(first), first);
  }

  /** The lines both pages quote are in the diff, so a push does not make either read as gone. */
  private void showThePages() {
    pr.patches.put("src/Main.java", "@@ -0,0 +3,1 @@\n+sync(first);");
    pr.patches.put("src/Third.java", "@@ -0,0 +3,1 @@\n+sync(first);");
    pr.patches.put(CLIENT, "@@ -0,0 +3,1 @@\n+sync(first);");
  }

  /** The clear covered the thread's file; the item's own changed since, and so may its defect. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void anItemWhoseOwnFileChangedSinceItsThreadWasClearedIsCounted(boolean onTheThread) {
    showThePages();
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    if (onTheThread) {
      pr.reply(PAGE_THREAD, "@thrillhousebot resolved");
    } else {
      say("resolved", PAGE_THREAD);
    }
    raises();
    assertStaysOut(raises(PAGE_ITEM));
    pr.push(PAGE_ITEM.file());

    assertCounts(raises(PAGE_ITEM), PAGE_ITEM);
    assertCounts(raises(), PAGE_ITEM);
  }

  /** Raised for the first time on a file that changed since: the clear said nothing of it. */
  @Test
  void anItemOnAFileThatChangedSinceTheThreadItRepeatsWasClearedIsCounted() {
    showThePages();
    raises(PAGE_THREAD);
    say("resolved", PAGE_THREAD);
    pr.push(PAGE_ITEM.file());

    assertCounts(raises(PAGE_ITEM), PAGE_ITEM);
  }

  /** The repeat is on a third file: the item it repeats sits on one that changed since. */
  @Test
  void anItemOnAnotherFileIsCountedWhenTheFileOfTheOneItRepeatsChangedSinceTheClear() {
    showThePages();
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    say("resolved", PAGE_THREAD);
    raises();
    pr.push(PAGE_ITEM.file());
    var third = page("low", "src/Third.java", PAGE_ITEM.title());

    assertCounts(raises(third), third);
  }

  /** The very finding that was declined stays out at any grade. */
  @Test
  void aDeclinedFindingRaisedAgainAtAHigherGradeStaysOut() {
    raises(THREAD);
    say("declined", THREAD);

    assertStaysOut(raises(THREAD.toBuilder().risk("high").build()));
  }

  /** The decline comes before the landed fix in the verdict, so it does in the guard. */
  @Test
  void aDeclinedFindingRaisedAgainInTheRoundItsFixLandsStaysOut() {
    raises(fixable(THREAD));
    raises(OTHER);
    say("declined", THREAD);
    theFixLands();

    assertCounts(raises(THREAD), OTHER);
  }

  /** The reply on the thread is a decline the round weighs, whatever landed beside the code. */
  @Test
  void anItemWhoseThreadWasAnsweredStaysOutInTheRoundTheFixLands() {
    showThePages();
    raises(PAGE_THREAD.toBuilder().suggestionNew("sync(first);\n" + FIX).build());
    raises(OTHER);
    pr.reply(PAGE_THREAD, "This is intended, we will not change it.");
    pr.push(CLIENT);
    pr.patches.put(CLIENT, "@@ -0,0 +3,2 @@\n+sync(first);\n+" + FIX);

    assertCounts(raises(PAGE_ITEM), OTHER);
  }

  @Test
  void anItemRaisedAgainInTheRoundThatReportsItsThreadJustifiedStaysOut() {
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    pr.reply(PAGE_THREAD, "This is intended, we will not change it.");
    modelReports("justified");

    assertStaysOut(raises(PAGE_ITEM));
  }

  /** The comment names two findings alike, so it declines neither, and the fix is what counts. */
  @Test
  void aDeclineThatNamesTwoFindingsAlikeKeepsNoRepeatOut() {
    var twin = THREAD.toBuilder().file("src/`Orders.java").build();
    raises(THREAD, twin);
    raises(OTHER);
    say("declined", THREAD);
    pr.push(FILE);
    modelReports("resolved", THREAD);

    assertEquals(
        List.of(key(THREAD)),
        raises(THREAD).findings().stream()
            .map(f -> OpenSetInvariants.key(f.file(), f.line(), f.title()))
            .toList());
  }

  /** An answer to a thread that covered the code it was given for, and only that code. */
  @Test
  void anItemWhoseThreadWasResolvedInAReplyStaysOutUntilItsFileChanges() {
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    pr.reply(PAGE_THREAD, "@thrillhousebot resolved");

    assertStaysOut(raises(PAGE_ITEM));
    assertStaysOut(raises(PAGE_ITEM));
    pr.push(CLIENT);
    assertCounts(raises(PAGE_ITEM), PAGE_ITEM);
  }

  @Test
  void anItemWhoseThreadWasResolvedOnTheConversationStaysOutUntilItsFileChanges() {
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    say("resolved", PAGE_THREAD);

    assertStaysOut(raises(PAGE_ITEM));
    assertStaysOut(raises(PAGE_ITEM));
    pr.push(CLIENT);
    assertCounts(raises(PAGE_ITEM), PAGE_ITEM);
  }

  /** The clear covered what the finding says of the other file too, and that file changed. */
  @Test
  void anItemWhoseClearedThreadNamesAnotherFileThatChangedIsCounted() {
    var naming =
        PAGE_THREAD.toBuilder().description("The page size is set in src/Paging.java.").build();
    raises(PAGE_ITEM);
    raises(naming, OTHER);
    say("resolved", naming);
    assertCounts(raises(), OTHER);
    assertCounts(raises(PAGE_ITEM), OTHER);
    pr.push("src/Paging.java");

    var paging = FollowUpRounds.finding("low", "high", "src/Paging.java", 5, "Typo", "In a name.");
    var again = raises(PAGE_ITEM, paging);

    assertEquals(
        Set.of(key(PAGE_ITEM), key(OTHER), key(paging)),
        OpenSetInvariants.openSet(again, BlockingStrictness.BALANCED).keySet());
  }

  /** A reply that was no decline and no clear answers nothing once a fix closed the thread. */
  @Test
  void anItemWhoseThreadWasFixedAfterAReplyIsCountedWhenAForcePushBringsTheCodeBack() {
    pr.checkOut("H1");
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    pr.reply(PAGE_THREAD, "Good catch, the next commit fixes it.");
    pr.push(CLIENT);
    modelResolves();
    raises();
    modelStopsResolving();
    pr.checkOut("H1");

    assertCounts(raises(PAGE_ITEM), PAGE_ITEM);
  }

  /** The thread's code is gone, so this round closes it, and the item's own is still there. */
  @Test
  void anItemRaisedAgainInTheRoundItsThreadsCodeLeavesIsCounted() {
    raises(PAGE_ITEM);
    raises(PAGE_THREAD);
    pr.pushWithout(CLIENT);

    assertCounts(raises(PAGE_ITEM), PAGE_ITEM);
  }

  /** Two paths the bot prints alike: a comment can name neither, and each is still counted. */
  @Test
  void aFindingNoCommentCanNameIsDroppedAndCountedOnce() {
    var twin = THREAD.toBuilder().file("src/`Orders.java").build();
    raises(THREAD, twin);
    say("declined", THREAD);

    var again = raises(THREAD);

    assertEquals(List.of(), again.findings());
    assertEquals(
        Set.of(key(THREAD), key(twin)),
        OpenSetInvariants.openSet(again, BlockingStrictness.BALANCED).keySet());
  }

  /** The directive answered the finding on the file as it was; the round reviews another. */
  @Test
  void aFindingRaisedAgainOnAChangedFileInTheRoundThatClearsItIsCounted() {
    raises(THREAD);
    say("resolved", THREAD);
    pr.push(FILE);

    assertCounts(raises(THREAD), THREAD);
  }

  @Test
  void aFindingRaisedAgainInTheRoundThatDeclinesItStaysOut() {
    raises(ITEM);
    say("declined", ITEM);
    pr.push(FILE);

    assertStaysOut(raises(ITEM));
  }

  /** The model says an older round's finding is fixed and raises the same defect beside it. */
  @Test
  void aFindingRaisedAgainInTheRoundThatResolvesTheOlderOneIsCounted() {
    raises(THREAD);
    raises(OTHER);
    pr.push(FILE);
    modelReports("resolved", THREAD);

    var again = raises(THREAD);

    assertEquals(
        Set.of(key(THREAD), key(OTHER)),
        OpenSetInvariants.openSet(again, BlockingStrictness.BALANCED).keySet());
  }

  /** The same defect, with a suggestion that then lands beside the code it flags. */
  private static ReviewResponse.Finding fixable(ReviewResponse.Finding finding) {
    return finding.toBuilder().suggestionNew(CODE + "\n" + FIX).build();
  }

  private void theFixLands() {
    pr.push(FILE);
    pr.patches.put(FILE, "@@ -0,0 +20,3 @@\n+" + CODE + "\n+" + CODE + "\n+" + FIX);
  }

  /** The backstop closes the older finding for its fix, so nothing would count the repeat. */
  @Test
  void aFindingRaisedAgainInTheRoundItsFixLandsIsCounted() {
    raises(fixable(THREAD));
    raises(OTHER);
    theFixLands();

    var again = raises(THREAD);

    assertEquals(
        Set.of(key(THREAD), key(OTHER)),
        OpenSetInvariants.openSet(again, BlockingStrictness.BALANCED).keySet());
  }

  /** The model still reports the finding, which keeps it open and counted whatever landed. */
  @Test
  void aFindingTheModelReportsStillOpenIsCountedOnceThoughItsFixLanded() {
    raises(fixable(ITEM));
    theFixLands();

    var again = raises(ITEM);

    assertEquals(List.of(), again.findings());
    assertCounts(again, ITEM);
  }

  /** The bot closed the thread itself; the code is back, and nothing open says so. */
  @Test
  void aFindingWhoseCodeIsBackAfterItsFixLandedIsCounted() {
    raises(ITEM);
    raises(fixable(THREAD));
    raises(OTHER);
    theFixLands();
    assertCounts(raises(), OTHER);
    pr.push(FILE);
    theCodeStays();

    var again = raises(ITEM);

    assertEquals(
        Set.of(key(ITEM), key(OTHER)),
        OpenSetInvariants.openSet(again, BlockingStrictness.BALANCED).keySet());
  }

  /**
   * The earlier finding is closed because its line only copies a variable, in the round that raises
   * the written-out value two lines below under the same title.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aSecretRaisedInTheRoundThatClosesItsStandInIsCounted(boolean olderRound) {
    var token = "ENV BACKUP_API_TOKEN=" + new FakeCredentials(1890).genericSecret(32);
    var written =
        StandInThreads.VET_BOARD_TOKEN.toBuilder()
            .line(12)
            .description("Line 12 writes the credential out in the image.")
            .suggestionOld(token)
            .build();
    raises(StandInThreads.VET_BOARD_TOKEN);
    if (olderRound) {
      raises(OTHER);
    }
    pr.patches.put(
        StandInThreads.ANGULAR,
        StandInThreads.added(StandInThreads.withLine(StandInThreads.ANGULAR_LINES, 12, token)));

    var round = raises(written);

    assertEquals(1, round.resolvedPreviousCount());
    assertEquals(
        List.of(key(written)),
        round.findings().stream()
            .map(f -> OpenSetInvariants.key(f.file(), f.line(), f.title()))
            .toList());
    assertNotEquals(ReviewState.APPROVE, round.reviewState());
  }

  /** With the review comments not read in full the stand-in rule closes nothing: a reply may be. */
  @Test
  void aSecretThatRepeatsAStandInHeldOpenIsDropped() {
    var again = StandInThreads.VET_BOARD_TOKEN.toBuilder().line(12).build();
    raises(StandInThreads.VET_BOARD_TOKEN);
    pr.patches.put(StandInThreads.ANGULAR, StandInThreads.added(StandInThreads.ANGULAR_LINES));
    var ctx = pr.context(List.of(again));

    assertEquals(List.of(again), pr.guarded(ctx, List.of(again)).findings());
    assertEquals(
        List.of(),
        pr.guarded(ctx.toBuilder().inlineCommentsComplete(false).build(), List.of(again))
            .findings());
  }
}
