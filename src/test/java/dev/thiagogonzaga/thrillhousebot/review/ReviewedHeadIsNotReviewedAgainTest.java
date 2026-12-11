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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import io.opentelemetry.api.OpenTelemetry;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * One head is reviewed once, however many times a review of it was asked for (#1152). A manual
 * {@code /review} names its head only when it has run, so what an automatic review settles when it
 * is dispatched is settled when the manual one is posted: the review a limit held back for that
 * head, the automatic request queued behind it, and what the open rate window counts as covered.
 * Each is decided by the commit id the review reports, and a review of another commit, or one that
 * was not posted, changes none of them.
 */
class ReviewedHeadIsNotReviewedAgainTest {

  private static final long WINDOW_MS = 60_000;

  private final ReviewOrchestrator orchestrator = mock(ReviewOrchestrator.class);
  private final ReviewSkipEmitter skipEmitter = mock(ReviewSkipEmitter.class);
  private final RunningReviewCoverage coverage = mock(RunningReviewCoverage.class);
  private final AtomicLong now = new AtomicLong(1_000);
  private final DeferredReviews deferred = new DeferredReviews(100, now::get);
  private final AutoReviewRateLimiter window =
      new AutoReviewRateLimiter(WINDOW_MS, 10_000, now::get);
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final ReviewDispatcher dispatcher =
      new ReviewDispatcher(
          executor,
          orchestrator,
          window,
          new AutoReviewSlots(4, 50),
          deferred,
          skipEmitter,
          mock(CiHoldRevisit.class),
          mock(ApprovalOnPush.class),
          coverage,
          mock(HeldReviewDraftCheck.class),
          OpenTelemetry.noop(),
          new WithdrawalTiming());

  @AfterEach
  void stop() {
    executor.shutdownNow();
  }

  private static ReviewOrchestrator.ReviewRequest automatic(String sha) {
    return new ReviewOrchestrator.ReviewRequest(
        "owner", "repo", 42, sha, "title", null, "", "main", 1L, TestScopes.REPOSITORY_ID, false);
  }

  /**
   * The automatic request a {@code pull_request} event makes, such as a {@code ready_for_review}:
   * it carries the pull request's title, description and base.
   */
  private static ReviewOrchestrator.ReviewRequest event(String sha) {
    return new ReviewOrchestrator.ReviewRequest(
        "owner",
        "repo",
        42,
        sha,
        "title",
        "description",
        "",
        "main",
        1L,
        TestScopes.REPOSITORY_ID,
        false,
        "main");
  }

  private static ReviewOrchestrator.ReviewRequest manual() {
    return new ReviewOrchestrator.ReviewRequest(
        "owner",
        "repo",
        42,
        "",
        "(manual review)",
        "",
        "",
        "main",
        1L,
        TestScopes.REPOSITORY_ID,
        true);
  }

  /** Every automatic review is posted for the head it names, and the manual one for this head. */
  private void theManualReviewIsOf(String head) {
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);
    when(orchestrator.review(manual())).thenReturn(postedByTheManualReview(head));
  }

  /**
   * The manual review was posted for {@code head}, with the title, description and base it read of
   * the pull request: the ones {@link #event} carries.
   */
  private static Optional<ReviewOrchestrator.ReviewRequest> postedByTheManualReview(String head) {
    return Optional.of(
        new ReviewOrchestrator.ReviewRequest(
            "owner",
            "repo",
            42,
            head,
            "title",
            "description",
            "",
            "main",
            1L,
            TestScopes.REPOSITORY_ID,
            true,
            "main"));
  }

  private void awaitIdle() {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.stateCount() > 0 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(0, dispatcher.stateCount(), "the dispatcher did not come to rest");
  }

  /** An automatic review of sha1 is posted, and a push of sha2 inside its window is held back. */
  private void aPushIsHeldBackInsideTheWindow() {
    dispatcher.dispatch(automatic("sha1"));
    awaitIdle();
    assertEquals(
        ReviewDispatcher.RateWindowHold.KEPT, dispatcher.holdForRateWindow(automatic("sha2")));
  }

  private void theWindowCloses() {
    now.addAndGet(WINDOW_MS);
  }

  @Test
  void aManualReviewOfTheHeldHeadLeavesNoReviewOfItToRunWhenTheWindowCloses() {
    theManualReviewIsOf("sha2");
    aPushIsHeldBackInsideTheWindow();

    dispatcher.dispatch(manual());
    awaitIdle();

    assertTrue(deferred.isEmpty(), "the head was reviewed, so nothing is held for it");
    theWindowCloses();
    assertEquals(List.of(), deferred.takeDue());
    verify(orchestrator, never()).review(automatic("sha2"));
    // The automatic review that is not run is counted, once.
    verify(skipEmitter, times(1))
        .recordSkip(
            eq(ReviewSkipReason.ALREADY_REVIEWED), eq(1L), eq("owner"), eq("repo"), eq(42), any());
    verifyNoMoreInteractions(skipEmitter);
  }

  @Test
  void theHeadIsComparedWithoutRegardToCase() {
    theManualReviewIsOf("SHA2");
    aPushIsHeldBackInsideTheWindow();

    dispatcher.dispatch(manual());
    awaitIdle();

    assertTrue(deferred.isEmpty());
  }

  @Test
  void aManualReviewOfAnotherHeadLeavesTheHeldReviewToRun() {
    theManualReviewIsOf("sha1");
    aPushIsHeldBackInsideTheWindow();

    dispatcher.dispatch(manual());
    awaitIdle();

    theWindowCloses();
    assertEquals(List.of(automatic("sha2")), deferred.takeDue());
  }

  @Test
  void aManualReviewThatWasNotPostedLeavesTheHeldReviewToRun() {
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);
    when(orchestrator.review(manual())).thenReturn(Reviews.notPosted());
    aPushIsHeldBackInsideTheWindow();

    dispatcher.dispatch(manual());
    awaitIdle();

    theWindowCloses();
    assertEquals(List.of(automatic("sha2")), deferred.takeDue());
  }

  @Test
  void aManualReviewThatFailedLeavesTheHeldReviewToRun() {
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);
    when(orchestrator.review(manual())).thenThrow(new IllegalStateException("model unavailable"));
    aPushIsHeldBackInsideTheWindow();

    dispatcher.dispatch(manual());
    awaitIdle();

    theWindowCloses();
    assertEquals(List.of(automatic("sha2")), deferred.takeDue());
  }

  @Test
  void aReviewThatReportsNoHeadDropsNothingNotEvenAReviewHeldForNoHead() {
    theManualReviewIsOf("");
    deferred.defer(automatic(""), Long.MAX_VALUE);

    dispatcher.dispatch(manual());
    awaitIdle();

    assertFalse(deferred.isEmpty());
  }

  @Test
  void theHeldReviewHandedBackWhileTheManualReviewRanIsNotRunAfterIt() throws Exception {
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);
    aPushIsHeldBackInsideTheWindow();
    when(orchestrator.review(manual()))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return postedByTheManualReview("sha2");
            });
    dispatcher.dispatch(manual());
    assertTrue(started.await(5, TimeUnit.SECONDS));

    // The window closes while the manual review runs, and the held review queues behind it.
    theWindowCloses();
    var due = deferred.takeDue();
    assertEquals(
        DeferredReviews.HandedOut.HANDED_BACK,
        deferred.handBack(due.getFirst(), dispatcher::dispatchDeferred));
    finish.countDown();
    awaitIdle();

    verify(orchestrator, never()).review(automatic("sha2"));
    assertTrue(deferred.isEmpty());
    // Held and queued at once, and still one review that is not run: counted once.
    verify(skipEmitter, times(1))
        .recordSkip(
            eq(ReviewSkipReason.ALREADY_REVIEWED), eq(1L), eq("owner"), eq("repo"), eq(42), any());
    verifyNoMoreInteractions(skipEmitter);
  }

  /**
   * A second {@code /review} waited behind the running one, and an automatic request for the head
   * then took its place in the queue. When that request is dropped, the command it replaced is
   * answered: the review just posted is of the commit it asked about.
   */
  @Test
  void aCommandMergedIntoTheDroppedRequestIsToldTheReviewJustPostedCoversIt() throws Exception {
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(manual()))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return postedByTheManualReview("sha2");
            });
    dispatcher.dispatch(manual());
    assertTrue(started.await(5, TimeUnit.SECONDS));
    var second = manual();

    dispatcher.dispatch(second);
    dispatcher.dispatch(automatic("sha2"));
    finish.countDown();
    awaitIdle();

    verify(orchestrator, times(1)).review(any());
    verify(coverage).notifyPosted(second, "sha2");
    verify(skipEmitter, times(1))
        .recordSkip(eq(ReviewSkipReason.ALREADY_REVIEWED), anyLong(), any(), any(), eq(42), any());
  }

  @Test
  void aRequestDroppedWithNoCommandMergedIntoItAnswersNobody() throws Exception {
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(manual()))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return postedByTheManualReview("sha2");
            });
    dispatcher.dispatch(manual());
    assertTrue(started.await(5, TimeUnit.SECONDS));

    dispatcher.dispatch(automatic("sha2"));
    finish.countDown();
    awaitIdle();

    verify(coverage, never()).notifyPosted(any(), any());
    verify(coverage, never()).notifyCovered(any(), any());
  }

  /**
   * The held review of the head ran and failed, so its entry is still there, taken by the
   * dispatcher. A manual review of that head then drops the entry, and no review with it: there is
   * nothing to count.
   */
  @Test
  void theEntryOfAHeldReviewThatAlreadyRanIsDroppedWithoutBeingCounted() {
    when(orchestrator.review(automatic("sha1"))).thenAnswer(Reviews::posted);
    when(orchestrator.review(automatic("sha2"))).thenReturn(Reviews.notPosted());
    when(orchestrator.review(manual())).thenReturn(postedByTheManualReview("sha2"));
    aPushIsHeldBackInsideTheWindow();
    theWindowCloses();
    deferred.handBack(deferred.takeDue().getFirst(), dispatcher::dispatchDeferred);
    awaitIdle();
    assertFalse(deferred.isEmpty());

    dispatcher.dispatch(manual());
    awaitIdle();

    assertTrue(deferred.isEmpty());
    verifyNoInteractions(skipEmitter);
  }

  @Test
  void aRequestQueuedBehindTheManualReviewForAnotherHeadStillRuns() throws Exception {
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);
    when(orchestrator.review(manual()))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return postedByTheManualReview("sha2");
            });
    dispatcher.dispatch(manual());
    assertTrue(started.await(5, TimeUnit.SECONDS));

    // A push that landed after the manual review read its head.
    dispatcher.dispatch(automatic("sha3"));
    finish.countDown();

    verify(orchestrator, timeout(5000)).review(automatic("sha3"));
    awaitIdle();
  }

  @Test
  void aRequestQueuedBehindAnAutomaticReviewOfItsHeadIsLeftToTheRateWindow() throws Exception {
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(automatic("sha1")))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return Reviews.posted(invocation);
            });
    dispatcher.dispatch(automatic("sha1"));
    assertTrue(started.await(5, TimeUnit.SECONDS));

    // The same head again, while its automatic review runs: the window decides, and counts it.
    dispatcher.dispatch(automatic("sha1"));
    finish.countDown();
    awaitIdle();

    verify(orchestrator, times(1)).review(automatic("sha1"));
    verify(skipEmitter)
        .recordSkip(
            eq(ReviewSkipReason.RATE_LIMITED), anyLong(), eq("owner"), eq("repo"), eq(42), any());
  }

  @Test
  void anEventForTheHeadAManualReviewCoveredIsSkippedInsideTheWindowAndNotKept() {
    theManualReviewIsOf("sha2");
    aPushIsHeldBackInsideTheWindow();
    dispatcher.dispatch(manual());
    awaitIdle();

    // The pull request is closed and reopened on the head the manual review covered.
    assertEquals(
        ReviewDispatcher.RateWindowHold.NOT_KEPT, dispatcher.holdForRateWindow(automatic("sha2")));
    assertTrue(deferred.isEmpty());
    // Another head is still reviewed when the window closes.
    assertEquals(
        ReviewDispatcher.RateWindowHold.KEPT, dispatcher.holdForRateWindow(automatic("sha3")));
  }

  @Test
  void aManualReviewNeitherOpensNorMovesTheWindow() {
    theManualReviewIsOf("sha2");

    dispatcher.dispatch(manual());
    awaitIdle();
    // No automatic review ran, so there is no window, and the manual review opened none.
    assertEquals(
        ReviewDispatcher.RateWindowHold.NOT_HELD, dispatcher.holdForRateWindow(automatic("sha2")));

    dispatcher.dispatch(automatic("sha1"));
    awaitIdle();
    now.addAndGet(WINDOW_MS - 1);
    dispatcher.dispatch(manual());
    awaitIdle();
    // The window still closes when the automatic review's interval has passed.
    now.addAndGet(1);
    assertEquals(
        ReviewDispatcher.RateWindowHold.NOT_HELD, dispatcher.holdForRateWindow(automatic("sha3")));
  }

  /**
   * PR #1639 (#1680): a manual review approved the draft's head, and the draft was marked ready
   * minutes later on that same commit. No window was ever open, and the head is still the one
   * reviewed.
   */
  @Test
  void aDraftMarkedReadyOnTheHeadAManualReviewPostedForIsAlreadyReviewed() {
    theManualReviewIsOf("sha2");

    dispatcher.dispatch(manual());
    awaitIdle();

    assertTrue(dispatcher.alreadyReviewed(event("SHA2")));
    assertFalse(dispatcher.alreadyReviewed(event("sha3")));
    // Remembering the head opened no window: a manual review still never delays an automatic one.
    assertEquals(
        ReviewDispatcher.RateWindowHold.NOT_HELD, dispatcher.holdForRateWindow(automatic("sha3")));
    verifyNoInteractions(skipEmitter);
  }

  @Test
  void theHeadAnAutomaticReviewPostedForIsStillAlreadyReviewedOnceItsWindowCloses() {
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);

    dispatcher.dispatch(event("sha1"));
    awaitIdle();
    theWindowCloses();

    assertEquals(
        ReviewDispatcher.RateWindowHold.NOT_HELD, dispatcher.holdForRateWindow(event("sha1")));
    assertTrue(dispatcher.alreadyReviewed(event("sha1")));
  }

  @Test
  void aReviewThatWasNotPostedFailedOrReportsNoHeadLeavesItsHeadToBeReviewed() {
    when(orchestrator.review(event("sha1"))).thenReturn(Reviews.notPosted());
    when(orchestrator.review(event("sha2"))).thenThrow(new IllegalStateException("down"));
    when(orchestrator.review(manual())).thenReturn(postedByTheManualReview(""));

    dispatcher.dispatch(event("sha1"));
    awaitIdle();
    dispatcher.dispatch(event("sha2"));
    awaitIdle();
    dispatcher.dispatch(manual());
    awaitIdle();

    assertFalse(dispatcher.alreadyReviewed(event("sha1")));
    assertFalse(dispatcher.alreadyReviewed(event("sha2")));
    assertFalse(dispatcher.alreadyReviewed(event("")));
  }

  /** A review of sha1 is posted and opens the window, and a push of sha2 inside it is held back. */
  private void aPushIsHeldBackAfterAReviewOfSha1() {
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);
    dispatcher.dispatch(event("sha1"));
    awaitIdle();
    assertEquals(ReviewDispatcher.RateWindowHold.KEPT, dispatcher.holdForRateWindow(event("sha2")));
  }

  /**
   * The sequence of the review of PR #1693 (#1680): a review of sha1 is posted and opens the
   * window, a push of sha2 is held back by it, and only then is the {@code ready_for_review} for
   * sha1 delivered. That event needs no review, and it does not show that the pull request left
   * sha2: the review held back for sha2 is still kept, and runs when the window closes.
   */
  @Test
  void aLateReadyForReviewOfTheReviewedHeadLeavesTheReviewHeldBackForANewerHead() {
    aPushIsHeldBackAfterAReviewOfSha1();

    assertTrue(dispatcher.alreadyReviewed(event("sha1")));

    assertFalse(deferred.isEmpty(), "the review held back for sha2 is still kept");
    theWindowCloses();
    var due = deferred.takeDue();
    assertEquals(List.of(automatic("sha2")), due);
    assertEquals(
        DeferredReviews.HandedOut.HANDED_BACK,
        deferred.handBack(due.getFirst(), dispatcher::dispatchDeferred));
    awaitIdle();
    verify(orchestrator).review(automatic("sha2"));
    verifyNoInteractions(skipEmitter);
  }

  @Test
  void aDraftMarkedReadyOnTheReviewedHeadDropsTheReviewOfThatHeadALimitHeldBack() {
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);
    dispatcher.dispatch(event("sha1"));
    awaitIdle();
    // A review of sha1 itself that a limit held back, such as the repository's slots.
    assertTrue(deferred.defer(event("sha1"), now.get()));

    assertTrue(dispatcher.alreadyReviewed(event("SHA1")));

    assertTrue(deferred.isEmpty());
    assertEquals(List.of(), deferred.takeDue());
    verify(orchestrator, never()).review(automatic("sha1"));
  }

  @Test
  void aDraftMarkedReadyOnTheReviewedHeadStopsAHeldReviewOfThatHeadTheDispatcherTook()
      throws Exception {
    // A manual review of sha1 is posted, and opens no window.
    theManualReviewIsOf("sha1");
    dispatcher.dispatch(manual());
    awaitIdle();
    // Another manual review runs, and the review a limit held back for sha1 queues behind it.
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(manual()))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return Reviews.notPosted();
            });
    dispatcher.dispatch(manual());
    assertTrue(started.await(5, TimeUnit.SECONDS));
    assertTrue(deferred.defer(event("sha1"), now.get()));
    assertEquals(
        DeferredReviews.HandedOut.HANDED_BACK,
        deferred.handBack(deferred.takeDue().getFirst(), dispatcher::dispatchDeferred));

    assertTrue(dispatcher.alreadyReviewed(event("sha1")));
    finish.countDown();
    awaitIdle();

    verify(orchestrator, never()).review(automatic("sha1"));
    assertTrue(deferred.isEmpty());
  }

  @Test
  void aDraftMarkedReadyOnAnotherHeadLeavesTheReviewALimitHeldBack() {
    aPushIsHeldBackAfterAReviewOfSha1();

    assertFalse(dispatcher.alreadyReviewed(event("sha3")));

    assertFalse(deferred.isEmpty());
  }

  @Test
  void aHeldReviewThatWasPostedLeavesNoEntryBehind() {
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);
    aPushIsHeldBackInsideTheWindow();
    theWindowCloses();

    var due = deferred.takeDue();
    deferred.handBack(due.getFirst(), dispatcher::dispatchDeferred);
    awaitIdle();

    verify(orchestrator, times(1)).review(automatic("sha2"));
    assertTrue(deferred.isEmpty(), "its place in the store is free once it was reviewed");
  }

  @Test
  void aHeldReviewThatWasNotPostedKeepsItsEntryUntilItIsGivenUp() {
    when(orchestrator.review(automatic("sha1"))).thenAnswer(Reviews::posted);
    when(orchestrator.review(automatic("sha2"))).thenReturn(Reviews.notPosted());
    aPushIsHeldBackInsideTheWindow();
    theWindowCloses();

    var due = deferred.takeDue();
    deferred.handBack(due.getFirst(), dispatcher::dispatchDeferred);
    awaitIdle();

    assertFalse(deferred.isEmpty());
  }
}
