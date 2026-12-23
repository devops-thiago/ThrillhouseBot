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

import static dev.thiagogonzaga.thrillhousebot.review.ReviewDispatcher.PerPrState.Held.NO;
import static dev.thiagogonzaga.thrillhousebot.review.ReviewDispatcher.PerPrState.Held.RULED_OUT;
import static dev.thiagogonzaga.thrillhousebot.review.ReviewDispatcher.PerPrState.Held.YES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.webhook.PrPauseService;
import dev.thiagogonzaga.thrillhousebot.webhook.ReviewTriggerFilter;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.vertx.core.Vertx;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/**
 * What becomes of a review a limit held back between its hand-back to the dispatcher and its start.
 * It passed the trigger filters when its event arrived, possibly an hour ago, and it can wait again
 * behind another review of its pull request or for a repository slot. An event that rules the pull
 * request out in that time stops it, and the pull request is read for a draft, once, on its own
 * worker, when the review would start (#1552). Nothing of this touches a review that was not held
 * back, or one that has started.
 */
class HeldReviewStartTest {

  private static final RepoScope SCOPE = new RepoScope(1L, TestScopes.REPOSITORY_ID);
  private static final String RULED_OUT_DETAIL = "ruled out by the event of the test";
  private static final ReviewTriggerFilter.Skip DRAFT =
      new ReviewTriggerFilter.Skip(ReviewSkipReason.DRAFT, "PR is a draft");

  private final ReviewOrchestrator orchestrator = mock(ReviewOrchestrator.class);
  private final ReviewSkipEmitter skipEmitter = mock(ReviewSkipEmitter.class);
  private final HeldReviewDraftCheck draftCheck = mock(HeldReviewDraftCheck.class);
  private final AutoReviewRateLimiter window = mock(AutoReviewRateLimiter.class);
  private final AtomicLong now = new AtomicLong(1_000);
  private final DeferredReviews deferred = new DeferredReviews(100, now::get);
  private final AutoReviewSlots slots = new AutoReviewSlots(1, 50);
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final ReviewDispatcher dispatcher =
      new ReviewDispatcher(
          executor,
          orchestrator,
          window,
          slots,
          deferred,
          skipEmitter,
          mock(CiHoldRevisit.class),
          mock(ApprovalOnPush.class),
          mock(RunningReviewCoverage.class),
          draftCheck,
          OpenTelemetry.noop(),
          new WithdrawalTiming());

  HeldReviewStartTest() {
    when(window.hold(any(), any(), anyInt(), any())).thenReturn(AutoReviewRateLimiter.Hold.NONE);
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);
    when(draftCheck.skipFor(any())).thenReturn(Optional.empty());
  }

  @AfterEach
  void stop() {
    executor.shutdownNow();
  }

  private static ReviewOrchestrator.ReviewRequest request(int prNumber, String sha) {
    return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", prNumber)
        .commitSha(sha)
        .prTitle("title")
        .defaultBranch("main")
        .installationId(1L)
        .repositoryId(TestScopes.REPOSITORY_ID)
        .build();
  }

  /**
   * Rules pull request 2 out the way an event that records no skip of its own does (a conversion to
   * draft, a closure, a {@code /pause}), and says whether a review was dropped and counted.
   */
  private boolean ruledOutAndCounted(ReviewDispatcher target) {
    var before = countedByTheEvent();
    target.ruleOut(SCOPE, 2, ReviewSkipReason.DRAFT, RULED_OUT_DETAIL);
    return countedByTheEvent() > before;
  }

  private long countedByTheEvent() {
    return mockingDetails(skipEmitter).getInvocations().stream()
        .filter(call -> RULED_OUT_DETAIL.equals(call.getArgument(5)))
        .count();
  }

  /** The event counted the review it dropped, and nothing else counted it again. */
  private void onlyTheEventCounted() {
    verify(skipEmitter)
        .recordSkip(ReviewSkipReason.DRAFT, 1L, "owner", "repo", 2, RULED_OUT_DETAIL);
    verifyNoMoreInteractions(skipEmitter);
  }

  private void awaitIdle() {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.stateCount() > 0 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(0, dispatcher.stateCount(), "the dispatcher did not come to rest");
  }

  private void awaitWaitingForASlot(int expected) {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (slots.waiting(1L, TestScopes.REPOSITORY_ID) != expected
        && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(expected, slots.waiting(1L, TestScopes.REPOSITORY_ID));
  }

  /** Keeps the review of {@code blocker} running, with the repository's only slot, until told. */
  private CountDownLatch aReviewHoldsTheOnlySlot(ReviewOrchestrator.ReviewRequest blocker)
      throws InterruptedException {
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(blocker))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return Reviews.posted(invocation);
            });
    dispatcher.dispatch(blocker);
    assertTrue(started.await(5, TimeUnit.SECONDS));
    return finish;
  }

  /** Holds {@code request} back, has it come due and hands it back to the dispatcher. */
  private ReviewOrchestrator.ReviewRequest handedBack(ReviewOrchestrator.ReviewRequest request) {
    assertTrue(deferred.defer(request, now.get()));
    var due = deferred.takeDue();
    assertEquals(List.of(request), due);
    assertEquals(
        DeferredReviews.HandedOut.HANDED_BACK,
        deferred.handBack(due.getFirst(), dispatcher::dispatchDeferred));
    return due.getFirst();
  }

  @Test
  void aHeldReviewWaitingForASlotIsNotRunOnceAnEventRuledItsPullRequestOut() throws Exception {
    var finish = aReviewHoldsTheOnlySlot(request(1, "sha1"));
    var held = handedBack(request(2, "sha2"));
    awaitWaitingForASlot(1);

    // converted_to_draft is delivered while the review waits: it has not started, so it counts.
    assertTrue(ruledOutAndCounted(dispatcher));
    finish.countDown();
    awaitIdle();

    verify(orchestrator, never()).review(held);
    assertTrue(deferred.isEmpty());
    assertEquals(0, slots.running(1L, TestScopes.REPOSITORY_ID));
    // The event counted the skip; the worker counts none of its own.
    onlyTheEventCounted();
  }

  @Test
  void aHeldReviewQueuedBehindAReviewOfItsPullRequestIsNotRunOnceAnEventRuledItOut()
      throws Exception {
    var finish = aReviewHoldsTheOnlySlot(request(2, "sha1"));
    var held = handedBack(request(2, "sha2"));

    assertTrue(ruledOutAndCounted(dispatcher));
    finish.countDown();
    awaitIdle();

    verify(orchestrator, never()).review(held);
  }

  @Test
  void anEventThatRecordsItsOwnSkipStopsTheHeldReviewToo() throws Exception {
    var finish = aReviewHoldsTheOnlySlot(request(1, "sha1"));
    var held = handedBack(request(2, "sha2"));
    awaitWaitingForASlot(1);

    // A pause, or an event the trigger filters reject.
    dispatcher.ruleOut(SCOPE, 2, ReviewSkipReason.PAUSED);
    finish.countDown();
    awaitIdle();

    verify(orchestrator, never()).review(held);
  }

  @Test
  void aHeldReviewThatHasStartedRunsOnAndIsNotCountedAsDropped() throws Exception {
    var held = request(2, "sha2");
    assertTrue(deferred.defer(held, now.get()));
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(held))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return Reviews.posted(invocation);
            });
    deferred.handBack(deferred.takeDue().getFirst(), dispatcher::dispatchDeferred);
    assertTrue(started.await(5, TimeUnit.SECONDS));

    assertFalse(ruledOutAndCounted(dispatcher));
    finish.countDown();
    awaitIdle();

    verify(orchestrator, times(1)).review(held);
  }

  @Test
  void aHeldReviewAManualReviewReplacedWhileItWaitedIsNotCountedAsStoppedLater() throws Exception {
    var finish = aReviewHoldsTheOnlySlot(request(1, "sha1"));
    handedBack(request(2, "sha2"));
    awaitWaitingForASlot(1);
    var manual =
        ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 2)
            .prTitle("(manual)")
            .prDescription("")
            .defaultBranch("main")
            .installationId(1L)
            .repositoryId(TestScopes.REPOSITORY_ID)
            .manualTrigger(true)
            .build();
    var manualStarted = new CountDownLatch(1);
    var manualFinish = new CountDownLatch(1);
    when(orchestrator.review(manual))
        .thenAnswer(
            invocation -> {
              manualStarted.countDown();
              assertTrue(manualFinish.await(5, TimeUnit.SECONDS));
              return Reviews.notPosted();
            });

    // The /review takes the place of the review that waited, which gives its place up.
    dispatcher.dispatch(manual);
    assertTrue(manualStarted.await(5, TimeUnit.SECONDS));

    // The held review is with nobody now: the event stops nothing, so it counts nothing.
    assertFalse(ruledOutAndCounted(dispatcher));
    manualFinish.countDown();
    finish.countDown();
    awaitIdle();
    verify(orchestrator, never()).review(request(2, "sha2"));
  }

  @Test
  void aHeldReviewThatAlreadyRanIsNotCountedAsDropped() {
    when(orchestrator.review(any())).thenReturn(Reviews.notPosted());
    handedBack(request(2, "sha2"));
    awaitIdle();

    // Its entry is still there, handed out, and no worker holds the review any more.
    assertFalse(ruledOutAndCounted(dispatcher));
    assertTrue(deferred.isEmpty());
  }

  @Test
  void aReviewThatStillWaitsInTheStoreIsDroppedThereAndCounted() {
    deferred.defer(request(2, "sha2"), Long.MAX_VALUE);

    assertTrue(ruledOutAndCounted(dispatcher));
    assertFalse(ruledOutAndCounted(dispatcher));
    assertTrue(deferred.isEmpty());
  }

  @Test
  void aHeldReviewOfAPullRequestThatIsADraftNowIsNotStartedAndIsCountedOnce() {
    when(draftCheck.skipFor(request(2, "sha2"))).thenReturn(Optional.of(DRAFT));

    var held = handedBack(request(2, "sha2"));
    awaitIdle();

    verify(orchestrator, never()).review(held);
    verify(skipEmitter)
        .recordSkip(
            ReviewSkipReason.DRAFT,
            1L,
            "owner",
            "repo",
            2,
            "PR is a draft; the review a limit held back for it is dropped");
    assertTrue(deferred.isEmpty());
    assertEquals(0, slots.running(1L, TestScopes.REPOSITORY_ID));
  }

  @Test
  void aHeldReviewOfAPullRequestThatIsNotADraftIsStartedAfterOneRead() {
    var held = handedBack(request(2, "sha2"));
    awaitIdle();

    verify(orchestrator).review(held);
    verify(draftCheck, times(1)).skipFor(held);
    verifyNoInteractions(skipEmitter);
  }

  @Test
  void aDraftFoundForAReviewANewerHeadReplacedMeanwhileIsNotCountedAndTheNewerHeadWaits() {
    var newer = request(2, "sha3");
    when(draftCheck.skipFor(request(2, "sha2")))
        .thenAnswer(
            invocation -> {
              // A push is held back while the pull request is read.
              deferred.defer(newer, Long.MAX_VALUE);
              return Optional.of(DRAFT);
            });

    var held = handedBack(request(2, "sha2"));
    awaitIdle();

    verify(orchestrator, never()).review(held);
    verifyNoInteractions(skipEmitter);
    assertEquals(
        Optional.of(new DeferredReviews.Forgotten(newer, false)), deferred.forget(SCOPE, 2));
  }

  @Test
  void anEventThatRulesThePullRequestOutWhileItIsReadStopsTheReviewWhateverTheReadSaid() {
    var counted = new AtomicBoolean();
    when(draftCheck.skipFor(request(2, "sha2")))
        .thenAnswer(
            invocation -> {
              // The event arrives while the read is under way, and the read then fails.
              counted.set(ruledOutAndCounted(dispatcher));
              return Optional.empty();
            });

    var held = handedBack(request(2, "sha2"));
    awaitIdle();

    assertTrue(counted.get(), "the review had not started when the event arrived");
    verify(orchestrator, never()).review(held);
    onlyTheEventCounted();
  }

  @Test
  void aHeldReviewAnEventRuledOutIsNotKeptAgainWhenTheWindowThenTurnsItAway() throws Exception {
    var finish = aReviewHoldsTheOnlySlot(request(2, "sha1"));
    var held = handedBack(request(2, "sha2"));
    assertTrue(ruledOutAndCounted(dispatcher));
    // The review that ran opened the window, which now holds the handed-back review.
    when(window.hold(any(), any(), anyInt(), any()))
        .thenReturn(new AutoReviewRateLimiter.Hold(true, OptionalLong.of(now.get() + 60_000)));

    finish.countDown();
    awaitIdle();

    // The event dropped it and counted it: it does not come back, and is not counted again.
    assertTrue(deferred.isEmpty());
    verify(orchestrator, never()).review(held);
    onlyTheEventCounted();
  }

  @Test
  void aHeldReviewAnEventRuledOutIsNotKeptAgainWhenAFullQueueThenTurnsItAway() throws Exception {
    var full = new AutoReviewSlots(1, 1);
    var limited =
        new ReviewDispatcher(
            executor,
            orchestrator,
            window,
            full,
            deferred,
            skipEmitter,
            mock(CiHoldRevisit.class),
            mock(ApprovalOnPush.class),
            mock(RunningReviewCoverage.class),
            draftCheck,
            OpenTelemetry.noop(),
            new WithdrawalTiming());
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(request(1, "sha1")))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return Reviews.posted(invocation);
            });
    limited.dispatch(request(1, "sha1"));
    assertTrue(started.await(5, TimeUnit.SECONDS));
    limited.dispatch(request(3, "sha3"));
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (full.waiting(1L, TestScopes.REPOSITORY_ID) != 1 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(1, full.waiting(1L, TestScopes.REPOSITORY_ID));
    // The event arrives when the worker has the review in hand, before it asks for a slot.
    var counted = new AtomicBoolean();
    when(window.hold("owner", "repo", 2, "sha2"))
        .thenAnswer(
            invocation -> {
              counted.set(ruledOutAndCounted(limited));
              return AutoReviewRateLimiter.Hold.NONE;
            });
    assertTrue(deferred.defer(request(2, "sha2"), now.get()));

    deferred.handBack(deferred.takeDue().getFirst(), limited::dispatchDeferred);
    awaitStates(limited, 2);

    assertTrue(counted.get());
    assertTrue(deferred.isEmpty(), "the full queue did not keep it again");
    onlyTheEventCounted();
    finish.countDown();
    awaitStates(limited, 0);
    verify(orchestrator, never()).review(request(2, "sha2"));
  }

  @Test
  void aHeldReviewGivenUpWhenALimitTurnsItAwayAgainIsCountedAsSkipped() {
    when(window.hold(any(), any(), anyInt(), any()))
        .thenReturn(new AutoReviewRateLimiter.Hold(true, OptionalLong.of(Long.MAX_VALUE)));
    assertTrue(deferred.defer(request(2, "sha2"), now.get()));
    var due = deferred.takeDue();
    // An hour after it was first handed out it is still being turned away.
    now.addAndGet(DeferredReviews.GIVE_UP_AFTER.toMillis());

    deferred.handBack(due.getFirst(), dispatcher::dispatchDeferred);
    awaitIdle();

    assertTrue(deferred.isEmpty());
    verify(skipEmitter)
        .recordSkip(eq(ReviewSkipReason.RATE_LIMITED), eq(1L), any(), any(), eq(2), any());
  }

  @Test
  void aReviewThatWasNotHeldBackIsNeverReadForADraft() {
    dispatcher.dispatch(request(2, "sha2"));
    awaitIdle();

    verify(orchestrator).review(request(2, "sha2"));
    verifyNoInteractions(draftCheck);
  }

  @Test
  void aHeldReviewTheWindowTurnsAwayAgainCostsNoRead() {
    when(window.hold(any(), any(), anyInt(), any()))
        .thenReturn(new AutoReviewRateLimiter.Hold(true, OptionalLong.of(now.get() + 60_000)));

    handedBack(request(2, "sha2"));
    awaitIdle();

    verifyNoInteractions(draftCheck);
    verify(orchestrator, never()).review(any());
    assertFalse(deferred.isEmpty(), "it waits for the window again");
  }

  @Test
  void aHeldReviewAFullQueueTurnsAwayAgainCostsNoReadHoweverOftenItComesBack() throws Exception {
    var full = new AutoReviewSlots(1, 1);
    var limited =
        new ReviewDispatcher(
            executor,
            orchestrator,
            window,
            full,
            deferred,
            skipEmitter,
            mock(CiHoldRevisit.class),
            mock(ApprovalOnPush.class),
            mock(RunningReviewCoverage.class),
            draftCheck,
            OpenTelemetry.noop(),
            new WithdrawalTiming());
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(request(1, "sha1")))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return Reviews.posted(invocation);
            });
    // One review runs and one waits: the repository's queue is full.
    limited.dispatch(request(1, "sha1"));
    assertTrue(started.await(5, TimeUnit.SECONDS));
    limited.dispatch(request(3, "sha3"));
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (full.waiting(1L, TestScopes.REPOSITORY_ID) != 1 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(1, full.waiting(1L, TestScopes.REPOSITORY_ID));
    assertTrue(deferred.defer(request(2, "sha2"), now.get()));

    for (int attempt = 0; attempt < 20; attempt++) {
      var due = deferred.takeDue();
      assertEquals(1, due.size(), "attempt " + attempt);
      deferred.handBack(due.getFirst(), limited::dispatchDeferred);
      awaitStates(limited, 2);
      now.addAndGet(ReviewDispatcher.QUEUE_FULL_RETRY.toMillis());
    }

    verifyNoInteractions(draftCheck);
    verify(orchestrator, never()).review(request(2, "sha2"));
    finish.countDown();
    awaitStates(limited, 0);
  }

  private static void awaitStates(ReviewDispatcher dispatcher, int expected) {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.stateCount() != expected && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(expected, dispatcher.stateCount());
  }

  /**
   * A read that is slow for one pull request holds up the hand-back of no other, and no review that
   * has a slot of its own: each read is made on its pull request's own worker, not in the pass that
   * hands the held reviews back. It does keep the slot its review took.
   */
  @RepeatedTest(6)
  void aSlowDraftReadDelaysNoHandBackAndNoReviewWithASlotOfItsOwn() throws Exception {
    var plenty = new AutoReviewSlots(4, 50);
    var free =
        new ReviewDispatcher(
            executor,
            orchestrator,
            window,
            plenty,
            deferred,
            skipEmitter,
            mock(CiHoldRevisit.class),
            mock(ApprovalOnPush.class),
            mock(RunningReviewCoverage.class),
            draftCheck,
            OpenTelemetry.noop(),
            new WithdrawalTiming());
    var reading = new CountDownLatch(1);
    var answer = new CountDownLatch(1);
    when(draftCheck.skipFor(request(1, "sha1")))
        .thenAnswer(
            invocation -> {
              reading.countDown();
              assertTrue(answer.await(5, TimeUnit.SECONDS));
              return Optional.empty();
            });
    deferred.defer(request(1, "sha1"), now.get());
    deferred.defer(request(2, "sha2"), now.get());
    var release =
        new DeferredReviewRelease(
            deferred, free, mock(PrPauseService.class), skipEmitter, mock(Vertx.class), executor);

    // The pass returns although the read for the first pull request has not answered.
    release.release();
    assertTrue(reading.await(5, TimeUnit.SECONDS));

    verify(orchestrator, timeout(5000)).review(request(2, "sha2"));
    verify(orchestrator, never()).review(request(1, "sha1"));
    answer.countDown();
    verify(orchestrator, timeout(5000)).review(request(1, "sha1"));
    awaitStates(free, 0);
  }

  @Test
  void aReadThatEndsInAnErrorReturnsTheSlotAndLeavesNoHeldReviewBehind() throws Exception {
    var ended = new CountDownLatch(1);
    when(draftCheck.skipFor(request(2, "sha2")))
        .thenAnswer(
            invocation -> {
              ended.countDown();
              throw new StackOverflowError("simulated");
            });

    handedBack(request(2, "sha2"));
    assertTrue(ended.await(5, TimeUnit.SECONDS));
    awaitIdle();

    assertEquals(0, slots.running(1L, TestScopes.REPOSITORY_ID));
    verify(orchestrator, never()).review(any());
    // The worker is gone: the review is with nobody, and an event stops nothing.
    assertFalse(ruledOutAndCounted(dispatcher));
  }

  /**
   * The marks {@link ReviewDispatcher.PerPrState} keeps for the held reviews not started yet: the
   * one that is queued, and the one the worker took.
   */
  @Nested
  class Marks {

    private final ReviewDispatcher.PerPrState state = new ReviewDispatcher.PerPrState();
    private final ReviewOrchestrator.ReviewRequest held = request(2, "sha2");

    private Optional<ReviewOrchestrator.ReviewRequest> ruleOut(RepoScope scope, int prNumber) {
      return state.ruleOutHeld(scope, prNumber, anyHead -> true);
    }

    /** The worker takes the queued request, as it does before it asks anything about it. */
    private void theWorkerTakes(ReviewOrchestrator.ReviewRequest expected) {
      assertSame(expected, state.takeNext().review().request());
    }

    @Test
    void theWorkerKnowsTheHeldReviewItTookByIdentity() {
      state.onDispatchHeld(held, SpanContext.getInvalid());
      assertFalse(state.holdsUnstarted(held), "queued, not in hand yet");

      theWorkerTakes(held);

      assertTrue(state.holdsUnstarted(held));
      assertFalse(state.holdsUnstarted(request(2, "sha2")), "an equal request is not the one");
      assertEquals(YES, state.leaveHeld(held));
    }

    @Test
    void aHeldReviewRuledOutWhileQueuedIsStillRuledOutInTheWorkersHand() {
      state.onDispatchHeld(held, SpanContext.getInvalid());

      assertEquals(Optional.of(held), ruleOut(SCOPE, 2));
      theWorkerTakes(held);

      assertEquals(RULED_OUT, state.leaveHeld(held));
    }

    @Test
    void aHeldReviewIsRuledOutInTheWorkersHandToo() {
      state.onDispatchHeld(held, SpanContext.getInvalid());
      theWorkerTakes(held);

      assertEquals(Optional.of(held), ruleOut(SCOPE, 2));

      assertEquals(RULED_OUT, state.leaveHeld(held));
    }

    @Test
    void aSecondEventFindsTheHeldReviewAlreadyRuledOutAndNamesNothing() {
      state.onDispatchHeld(held, SpanContext.getInvalid());
      assertEquals(Optional.of(held), ruleOut(SCOPE, 2));
      assertEquals(Optional.empty(), ruleOut(SCOPE, 2));

      theWorkerTakes(held);

      assertEquals(Optional.empty(), ruleOut(SCOPE, 2));
      assertEquals(RULED_OUT, state.leaveHeld(held));
    }

    @Test
    void anEventForAnotherPullRequestRepositoryOrInstallationRulesNothingOut() {
      state.onDispatchHeld(held, SpanContext.getInvalid());

      assertEquals(Optional.empty(), ruleOut(SCOPE, 3));
      assertEquals(Optional.empty(), ruleOut(new RepoScope(1L, TestScopes.REPOSITORY_ID + 1), 2));
      assertEquals(Optional.empty(), ruleOut(new RepoScope(2L, TestScopes.REPOSITORY_ID), 2));
      theWorkerTakes(held);
      assertEquals(Optional.empty(), ruleOut(SCOPE, 3));
      assertEquals(Optional.empty(), ruleOut(new RepoScope(1L, TestScopes.REPOSITORY_ID + 1), 2));
      assertEquals(Optional.empty(), ruleOut(new RepoScope(2L, TestScopes.REPOSITORY_ID), 2));

      assertEquals(YES, state.leaveHeld(held));
    }

    @Test
    void anEventThatNamesAHeadRulesOutOnlyTheHeldReviewOfThatHead() {
      state.onDispatchHeld(held, SpanContext.getInvalid());

      assertEquals(Optional.empty(), state.ruleOutHeld(SCOPE, 2, "sha1"::equalsIgnoreCase));
      theWorkerTakes(held);
      assertEquals(Optional.empty(), state.ruleOutHeld(SCOPE, 2, "sha1"::equalsIgnoreCase));
      assertEquals(Optional.of(held), state.ruleOutHeld(SCOPE, 2, "SHA2"::equalsIgnoreCase));

      assertEquals(RULED_OUT, state.leaveHeld(held));
    }

    @Test
    void aReviewThatWasNotHeldBackIsNoHeldReview() {
      var plain = request(2, "sha2");
      state.onDispatch(plain, SpanContext.getInvalid());
      assertEquals(Optional.empty(), ruleOut(SCOPE, 2));
      theWorkerTakes(plain);

      assertFalse(state.holdsUnstarted(plain));
      assertEquals(Optional.empty(), ruleOut(SCOPE, 2));
      assertEquals(NO, state.leaveHeld(plain));
    }

    @Test
    void onceTheWorkerLeftItAHeldReviewCanNoLongerBeRuledOut() {
      state.onDispatchHeld(held, SpanContext.getInvalid());
      theWorkerTakes(held);

      assertEquals(YES, state.leaveHeld(held));

      assertEquals(Optional.empty(), ruleOut(SCOPE, 2));
      assertFalse(state.holdsUnstarted(held));
      assertEquals(NO, state.leaveHeld(held));
    }

    @Test
    void aRequestThatReplacesTheQueuedHeldReviewEndsIt() {
      state.onDispatchHeld(held, SpanContext.getInvalid());

      var newer = request(2, "sha3");
      state.onDispatch(newer, SpanContext.getInvalid());

      // The held review never starts, so an event stops nothing and counts nothing.
      assertEquals(Optional.empty(), ruleOut(SCOPE, 2));
      theWorkerTakes(newer);
      assertEquals(NO, state.leaveHeld(newer));
    }

    @Test
    void aRequestThatArrivesWhileTheHeldReviewIsInHandDoesNotEndIt() {
      state.onDispatchHeld(held, SpanContext.getInvalid());
      theWorkerTakes(held);

      state.onDispatch(request(2, "sha3"), SpanContext.getInvalid());

      assertTrue(state.holdsUnstarted(held));
      assertEquals(Optional.of(held), ruleOut(SCOPE, 2));
    }

    /**
     * A newer head is held back and handed back while the worker still has the older held review in
     * hand. Each keeps its own mark: the newer one does not take over the older one's, so the older
     * one is still read for a draft and still stopped when it was ruled out.
     */
    @Test
    void aNewerHeldReviewHandedBackMeanwhileLeavesTheOneInHandItsOwnMark() {
      state.onDispatchHeld(held, SpanContext.getInvalid());
      theWorkerTakes(held);
      assertEquals(Optional.of(held), ruleOut(SCOPE, 2));
      var newer = request(2, "sha3");

      state.onDispatchHeld(newer, SpanContext.getInvalid());

      assertTrue(state.holdsUnstarted(held));
      assertEquals(RULED_OUT, state.leaveHeld(held));
      // The newer one was handed back after the event: it is not ruled out.
      theWorkerTakes(newer);
      assertEquals(YES, state.leaveHeld(newer));
    }

    @Test
    void oneEventRulesOutTheHeldReviewInHandAndTheOneQueuedBehindItAndNamesTheNewer() {
      state.onDispatchHeld(held, SpanContext.getInvalid());
      theWorkerTakes(held);
      var newer = request(2, "sha3");
      state.onDispatchHeld(newer, SpanContext.getInvalid());

      assertEquals(Optional.of(newer), ruleOut(SCOPE, 2));

      assertEquals(RULED_OUT, state.leaveHeld(held));
      theWorkerTakes(newer);
      assertEquals(RULED_OUT, state.leaveHeld(newer));
    }

    @Test
    void aNewHeldReviewStartsWithoutTheMarkOfTheQueuedOneItReplaces() {
      state.onDispatchHeld(held, SpanContext.getInvalid());
      assertEquals(Optional.of(held), ruleOut(SCOPE, 2));
      var newer = request(2, "sha3");

      state.onDispatchHeld(newer, SpanContext.getInvalid());
      theWorkerTakes(newer);

      assertEquals(YES, state.leaveHeld(newer));
    }

    /**
     * A hand-back that finds the state retired is dispatched again on a new one. Nothing is marked
     * on the retired state, which an event scanning the states could otherwise count.
     */
    @Test
    void aHandBackOnARetiredStateLeavesNoMarkThere() {
      state.markRetired();

      assertTrue(state.onDispatchHeld(held, SpanContext.getInvalid()).removeAndRetry());

      assertEquals(Optional.empty(), ruleOut(SCOPE, 2));
    }

    @Test
    void aQueuedHeldReviewDroppedForItsHeadIsNoLongerOneAnEventCouldStop() {
      state.onDispatch(request(2, "sha1"), SpanContext.getInvalid());
      state.takeNext();
      state.onDispatchHeld(held, SpanContext.getInvalid());

      var dropped = state.dropQueuedFor("sha2").orElseThrow();

      assertFalse(dropped.ruledOut());
      assertEquals(Optional.empty(), ruleOut(SCOPE, 2));
    }

    @Test
    void aQueuedHeldReviewAnEventRuledOutIsDroppedAsOneAlreadyCounted() {
      state.onDispatch(request(2, "sha1"), SpanContext.getInvalid());
      state.takeNext();
      state.onDispatchHeld(held, SpanContext.getInvalid());
      assertEquals(Optional.of(held), ruleOut(SCOPE, 2));

      assertTrue(state.dropQueuedFor("sha2").orElseThrow().ruledOut());
    }

    @Test
    void aQueuedRequestThatWasNotHeldBackIsNeverDroppedAsAlreadyCounted() {
      state.onDispatchHeld(held, SpanContext.getInvalid());
      assertEquals(Optional.of(held), ruleOut(SCOPE, 2));
      state.takeNext();
      state.onDispatch(request(2, "sha2"), SpanContext.getInvalid());

      // The ruled-out held review is the one in hand; the queued request is another, and counts.
      assertFalse(state.dropQueuedFor("sha2").orElseThrow().ruledOut());
    }

    @Test
    void whatWasCountedForADroppedRequestIsNotCountedForTheNextOne() {
      var manual =
          ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 2)
              .prTitle("(manual)")
              .prDescription("")
              .defaultBranch("main")
              .installationId(1L)
              .repositoryId(TestScopes.REPOSITORY_ID)
              .manualTrigger(true)
              .build();
      var trigger =
          SpanContext.create(
              "0af7651916cd43dd8448eb211c80319c",
              "b7ad6b7169203331",
              TraceFlags.getSampled(),
              TraceState.getDefault());
      state.onDispatch(request(2, "sha1"), SpanContext.getInvalid());
      state.takeNext();
      state.onDispatch(manual, trigger);
      state.onDispatch(held, trigger);

      var dropped = state.dropQueuedFor("sha2").orElseThrow();

      assertEquals(Optional.of(manual), dropped.mergedCommand());
      // The next request starts from nothing: no merged requests, no spans, no command.
      var next = request(2, "sha3");
      assertEquals(1, state.onDispatch(next, SpanContext.getInvalid()).coalescedCount());
      var taken = state.takeNext();
      assertEquals(1, taken.review().coalesced());
      assertEquals(1, taken.served().requests());
      assertEquals(List.of(), taken.served().links());
      // An automatic request that another one replaces is no command to answer.
      state.onDispatch(request(2, "other"), SpanContext.getInvalid());
      state.onDispatch(request(2, "sha3"), SpanContext.getInvalid());
      assertEquals(Optional.empty(), state.dropQueuedFor("sha3").orElseThrow().mergedCommand());
    }

    @Test
    void aCommandAnsweredForOneDroppedRequestIsNotAnsweredAgainForTheNext() {
      var manual =
          ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 2)
              .prTitle("(manual)")
              .prDescription("")
              .defaultBranch("main")
              .installationId(1L)
              .repositoryId(TestScopes.REPOSITORY_ID)
              .manualTrigger(true)
              .build();
      state.onDispatch(request(2, "sha1"), SpanContext.getInvalid());
      state.takeNext();
      state.onDispatch(manual, SpanContext.getInvalid());
      state.onDispatch(held, SpanContext.getInvalid());
      assertEquals(Optional.of(manual), state.dropQueuedFor("sha2").orElseThrow().mergedCommand());

      // The worker has not taken anything since; the next request has no command merged into it.
      state.onDispatch(request(2, "sha3"), SpanContext.getInvalid());

      assertEquals(Optional.empty(), state.dropQueuedFor("sha3").orElseThrow().mergedCommand());
    }

    @Test
    void aCommandTheWorkerTookWithItsRequestIsNotAnsweredLater() {
      var manual =
          ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 2)
              .prTitle("(manual)")
              .prDescription("")
              .defaultBranch("main")
              .installationId(1L)
              .repositoryId(TestScopes.REPOSITORY_ID)
              .manualTrigger(true)
              .build();
      state.onDispatch(manual, SpanContext.getInvalid());
      state.onDispatch(request(2, "sha1"), SpanContext.getInvalid());
      // The worker takes the request the command was merged into: its review serves the command.
      state.takeNext();
      state.onDispatch(held, SpanContext.getInvalid());

      assertEquals(Optional.empty(), state.dropQueuedFor("sha2").orElseThrow().mergedCommand());
    }

    @Test
    void theQueuedRequestIsDroppedOnlyForTheHeadItNames() {
      state.onDispatch(request(2, "sha1"), SpanContext.getInvalid());
      state.takeNext();
      assertFalse(state.dropQueuedFor("sha2").isPresent());
      state.onDispatch(held, SpanContext.getInvalid());

      assertFalse(state.dropQueuedFor("sha3").isPresent());
      assertFalse(state.tryRetireIfIdle());
      assertTrue(state.dropQueuedFor("SHA2").isPresent());
      assertTrue(state.tryRetireIfIdle(), "nothing waits any more");
    }
  }
}
