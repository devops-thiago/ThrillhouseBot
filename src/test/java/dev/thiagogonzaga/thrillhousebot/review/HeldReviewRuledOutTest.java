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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.PullRequestClosure;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.webhook.PrPauseService;
import dev.thiagogonzaga.thrillhousebot.webhook.ReviewTriggerFilter;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.SpanContext;
import io.vertx.core.Vertx;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A review a limit held back, handed back to the dispatcher and waiting there for a repository
 * slot, against every reason its pull request stops being one to review. The review does not run,
 * and it is counted as skipped exactly once, by whoever knows the reason. Each reason is tried with
 * the review's entry still in {@link DeferredReviews} and with the entry given up by the tick, an
 * hour after the first hand-out, while the review still waits: what stops the review must not
 * depend on the entry.
 */
class HeldReviewRuledOutTest {

  private static final RepoScope SCOPE = new RepoScope(1L, TestScopes.REPOSITORY_ID);
  private static final ReviewTriggerFilter.Skip DRAFT =
      new ReviewTriggerFilter.Skip(ReviewSkipReason.DRAFT, "PR is a draft");

  private final ReviewOrchestrator orchestrator = mock(ReviewOrchestrator.class);
  private final ReviewSkipEmitter skipEmitter = mock(ReviewSkipEmitter.class);
  private final HeldReviewDraftCheck draftCheck = mock(HeldReviewDraftCheck.class);
  private final AutoReviewRateLimiter window = mock(AutoReviewRateLimiter.class);
  private final AtomicLong now = new AtomicLong(1_000);
  private final DeferredReviews deferred = new DeferredReviews(100, now::get);
  private final AutoReviewSlots slots = new AutoReviewSlots(1, 1);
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

  HeldReviewRuledOutTest() {
    when(window.hold(any(), any(), anyInt(), any())).thenReturn(AutoReviewRateLimiter.Hold.NONE);
    when(orchestrator.review(any())).thenAnswer(Reviews::posted);
    when(draftCheck.skipFor(any())).thenReturn(Optional.empty());
  }

  @AfterEach
  void stop() {
    executor.shutdownNow();
  }

  /** Why the pull request stops being one to review, as the code that learns of it acts. */
  enum Reason {
    /** {@code pull_request closed}: the closure is observed by the dispatcher. */
    CLOSED(ReviewSkipReason.PULL_REQUEST_CLOSED) {
      @Override
      void happens(HeldReviewRuledOutTest test) {
        test.dispatcher.onClosure(new PullRequestClosure(SCOPE, 2, true));
      }
    },
    /** {@code converted_to_draft} with drafts skipped: the webhook hands the skip over. */
    CONVERTED_TO_DRAFT(ReviewSkipReason.DRAFT) {
      @Override
      void happens(HeldReviewRuledOutTest test) {
        test.dispatcher.ruleOut(SCOPE, 2, ReviewSkipReason.DRAFT, "PR is a draft");
      }
    },
    /** An event for a paused pull request: the webhook records its skip, then rules out. */
    PAUSED_BY_EVENT(ReviewSkipReason.PAUSED) {
      @Override
      void happens(HeldReviewRuledOutTest test) {
        test.theEventRecords(ReviewSkipReason.PAUSED);
        test.dispatcher.ruleOut(SCOPE, 2, ReviewSkipReason.PAUSED);
      }
    },
    /** A {@code /pause} comment: the command hands the skip over. */
    PAUSED_BY_COMMENT(ReviewSkipReason.PAUSED) {
      @Override
      void happens(HeldReviewRuledOutTest test) {
        test.dispatcher.ruleOut(SCOPE, 2, ReviewSkipReason.PAUSED, "PR was paused via /pause");
      }
    },
    /** An event a trigger filter rejects: the webhook records its skip, then rules out. */
    FILTERED(ReviewSkipReason.EXCLUDED_LABEL) {
      @Override
      void happens(HeldReviewRuledOutTest test) {
        test.theEventRecords(ReviewSkipReason.EXCLUDED_LABEL);
        test.dispatcher.ruleOut(SCOPE, 2, ReviewSkipReason.EXCLUDED_LABEL);
      }
    },
    /**
     * An event for the head of the held review, which the window covers by now: the webhook records
     * its skip.
     */
    COVERED_HEAD(ReviewSkipReason.RATE_LIMITED) {
      @Override
      void happens(HeldReviewRuledOutTest test) {
        when(test.window.hold("owner", "repo", 2, "SHA2"))
            .thenReturn(AutoReviewRateLimiter.Hold.SKIP);
        assertEquals(
            ReviewDispatcher.RateWindowHold.NOT_KEPT,
            test.dispatcher.holdForRateWindow(request(2, "SHA2")));
        test.theEventRecords(ReviewSkipReason.RATE_LIMITED);
      }
    },
    /** The pull request is a draft when the review would start, and no event said so. */
    DRAFT_FOUND_AT_START(ReviewSkipReason.DRAFT) {
      @Override
      void happens(HeldReviewRuledOutTest test) {
        when(test.draftCheck.skipFor(request(2, "sha2"))).thenReturn(Optional.of(DRAFT));
      }
    };

    final ReviewSkipReason counted;

    Reason(ReviewSkipReason counted) {
      this.counted = counted;
    }

    abstract void happens(HeldReviewRuledOutTest test);
  }

  static Stream<Arguments> everyReasonWithAndWithoutTheEntry() {
    return Stream.of(Reason.values())
        .flatMap(reason -> Stream.of(Arguments.of(reason, false), Arguments.of(reason, true)));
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

  /** What {@code WebhookEvents} does for an event that is itself skipped. */
  private void theEventRecords(ReviewSkipReason reason) {
    skipEmitter.recordSkip(reason, 1L, "owner", "repo", 2, "the event's own skip");
  }

  private List<ReviewSkipReason> skipsRecorded() {
    return mockingDetails(skipEmitter).getInvocations().stream()
        .map(call -> call.<ReviewSkipReason>getArgument(0))
        .toList();
  }

  private void awaitIdle() {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.stateCount() > 0 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(0, dispatcher.stateCount(), "the dispatcher did not come to rest");
  }

  private void awaitWaitingForASlot() {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (slots.waiting(1L, TestScopes.REPOSITORY_ID) != 1 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(1, slots.waiting(1L, TestScopes.REPOSITORY_ID));
  }

  /** Keeps a review of pull request 1 running with the repository's only slot, until told. */
  private CountDownLatch aReviewHoldsTheOnlySlot() throws InterruptedException {
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(request(1, "sha1")))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return Reviews.posted(invocation);
            });
    dispatcher.dispatch(request(1, "sha1"));
    assertTrue(started.await(5, TimeUnit.SECONDS));
    return finish;
  }

  /** The held review of pull request 2 is handed back and waits for the slot. */
  private ReviewOrchestrator.ReviewRequest aHeldReviewWaitsForTheSlot(boolean entryGivenUp) {
    assertTrue(deferred.defer(request(2, "sha2"), now.get()));
    var held = deferred.takeDue().getFirst();
    assertEquals(
        DeferredReviews.HandedOut.HANDED_BACK,
        deferred.handBack(held, dispatcher::dispatchDeferred));
    awaitWaitingForASlot();
    if (entryGivenUp) {
      // An hour after the first hand-out the tick gives the entry up; the review still waits.
      now.addAndGet(DeferredReviews.GIVE_UP_AFTER.toMillis());
      assertEquals(List.of(), deferred.takeDue());
      assertTrue(deferred.isEmpty());
    }
    return held;
  }

  @ParameterizedTest(name = "{0}, entry given up by the tick: {1}")
  @MethodSource("everyReasonWithAndWithoutTheEntry")
  void theReviewDoesNotRunAndIsCountedExactlyOnce(Reason reason, boolean entryGivenUp)
      throws Exception {
    var finish = aReviewHoldsTheOnlySlot();
    var held = aHeldReviewWaitsForTheSlot(entryGivenUp);

    reason.happens(this);
    finish.countDown();
    awaitIdle();

    verify(orchestrator, never()).review(held);
    assertEquals(List.of(reason.counted), skipsRecorded());
    assertTrue(deferred.isEmpty(), "nothing is kept for the pull request");
    assertEquals(0, slots.running(1L, TestScopes.REPOSITORY_ID));
  }

  /** The same event twice, or two reasons one after the other, still count the review once. */
  @ParameterizedTest(name = "entry given up by the tick: {0}")
  @MethodSource("withAndWithoutTheEntry")
  void aSecondReasonCountsNothingMore(boolean entryGivenUp) throws Exception {
    var finish = aReviewHoldsTheOnlySlot();
    var held = aHeldReviewWaitsForTheSlot(entryGivenUp);

    Reason.CONVERTED_TO_DRAFT.happens(this);
    Reason.CLOSED.happens(this);
    Reason.PAUSED_BY_COMMENT.happens(this);
    finish.countDown();
    awaitIdle();

    verify(orchestrator, never()).review(held);
    assertEquals(List.of(ReviewSkipReason.DRAFT), skipsRecorded());
  }

  static Stream<Boolean> withAndWithoutTheEntry() {
    return Stream.of(false, true);
  }

  /**
   * A limit turns the review away when it gets its turn. With its entry it goes back to wait and
   * nothing is counted. Without it, given up an hour after the first hand-out, there is nothing to
   * go back to: the review is lost and counted under the limit that turned it away.
   */
  @ParameterizedTest(name = "entry given up by the tick: {0}")
  @MethodSource("withAndWithoutTheEntry")
  void aReviewTheWindowTurnsAwayWaitsAgainWithItsEntryAndIsCountedOnceWithout(boolean entryGivenUp)
      throws Exception {
    var finish = aReviewHoldsTheOnlySlot();
    var held = aHeldReviewWaitsForTheSlot(entryGivenUp);
    when(window.hold("owner", "repo", 2, "sha2"))
        .thenReturn(new AutoReviewRateLimiter.Hold(true, OptionalLong.of(Long.MAX_VALUE)));

    finish.countDown();
    awaitIdle();

    verify(orchestrator, never()).review(held);
    assertEquals(
        entryGivenUp ? List.of(ReviewSkipReason.RATE_LIMITED) : List.of(), skipsRecorded());
    assertEquals(entryGivenUp, deferred.isEmpty());
  }

  @ParameterizedTest(name = "entry given up by the tick: {0}")
  @MethodSource("withAndWithoutTheEntry")
  void aReviewAFullQueueTurnsAwayWaitsAgainWithItsEntryAndIsCountedOnceWithout(boolean entryGivenUp)
      throws Exception {
    var finish = aReviewHoldsTheOnlySlot();
    // Pull request 3 waits for the slot, so the queue of one is full when the held review asks.
    dispatcher.dispatch(request(3, "sha3"));
    awaitWaitingForASlot();
    assertTrue(deferred.defer(request(2, "sha2"), now.get()));
    var held = deferred.takeDue().getFirst();
    // The worker has the review in hand when the tick gives its entry up.
    when(window.hold("owner", "repo", 2, "sha2"))
        .thenAnswer(
            invocation -> {
              if (entryGivenUp) {
                now.addAndGet(DeferredReviews.GIVE_UP_AFTER.toMillis());
                deferred.takeDue();
              }
              return AutoReviewRateLimiter.Hold.NONE;
            });

    deferred.handBack(held, dispatcher::dispatchDeferred);
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.stateCount() != 2 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(2, dispatcher.stateCount());

    assertEquals(
        entryGivenUp ? List.of(ReviewSkipReason.REPOSITORY_QUEUE_FULL) : List.of(),
        skipsRecorded());
    assertEquals(entryGivenUp, deferred.isEmpty());
    finish.countDown();
    awaitIdle();
    verify(orchestrator, never()).review(held);
  }

  static Stream<Reason> everyReasonAnEventGives() {
    return Stream.of(Reason.values()).filter(reason -> reason != Reason.DRAFT_FOUND_AT_START);
  }

  private static ReviewOrchestrator.ReviewRequest manual() {
    return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 2)
        .prTitle("(manual review)")
        .prDescription("")
        .defaultBranch("main")
        .installationId(1L)
        .repositoryId(TestScopes.REPOSITORY_ID)
        .manualTrigger(true)
        .build();
  }

  /**
   * A {@code /review} runs; the held review of the same head is handed back and queues behind it;
   * the pull request is then ruled out; the {@code /review} posts that head. The held review did
   * not run once, so it is counted once, by what ruled it out, and not again as already reviewed.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("everyReasonAnEventGives")
  void aHeldReviewRuledOutBehindAManualReviewOfItsHeadIsCountedOnce(Reason reason)
      throws Exception {
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    when(orchestrator.review(manual()))
        .thenAnswer(
            invocation -> {
              started.countDown();
              assertTrue(finish.await(5, TimeUnit.SECONDS));
              return Optional.of("sha2");
            });
    dispatcher.dispatch(manual());
    assertTrue(started.await(5, TimeUnit.SECONDS));
    assertTrue(deferred.defer(request(2, "sha2"), now.get()));
    var held = deferred.takeDue().getFirst();
    deferred.handBack(held, dispatcher::dispatchDeferred);

    reason.happens(this);
    finish.countDown();
    awaitIdle();

    verify(orchestrator, never()).review(held);
    assertEquals(List.of(reason.counted), skipsRecorded());
  }

  /**
   * The worker has the held review in hand when a newer push of the pull request is dispatched,
   * which drops the entry and queues the newer request. The rate window then turns the older one
   * away. It was replaced, not skipped: nothing is counted for it, and the newer request is the
   * pull request's review.
   */
  @Test
  void aHeldReviewANewerRequestReplacedIsNotCountedWhenTheWindowThenTurnsItAway() {
    var newer = request(2, "sha3");
    when(window.hold("owner", "repo", 2, "sha2"))
        .thenAnswer(
            invocation -> {
              dispatcher.dispatch(newer);
              return new AutoReviewRateLimiter.Hold(true, OptionalLong.of(Long.MAX_VALUE));
            });
    assertTrue(deferred.defer(request(2, "sha2"), now.get()));
    var held = deferred.takeDue().getFirst();

    deferred.handBack(held, dispatcher::dispatchDeferred);
    awaitIdle();

    verify(orchestrator, never()).review(held);
    verify(orchestrator).review(newer);
    assertEquals(List.of(), skipsRecorded());
  }

  @Test
  void aHeldReviewANewerRequestReplacedIsNotCountedWhenAFullQueueThenTurnsItAway()
      throws Exception {
    var finish = aReviewHoldsTheOnlySlot();
    dispatcher.dispatch(request(3, "sha3"));
    awaitWaitingForASlot();
    var newer = request(2, "newer");
    when(window.hold("owner", "repo", 2, "sha2"))
        .thenAnswer(
            invocation -> {
              dispatcher.dispatch(newer);
              return AutoReviewRateLimiter.Hold.NONE;
            });
    assertTrue(deferred.defer(request(2, "sha2"), now.get()));
    var held = deferred.takeDue().getFirst();

    deferred.handBack(held, dispatcher::dispatchDeferred);
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.stateCount() != 2 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(2, dispatcher.stateCount());

    // The older one is not counted; the newer one, turned away in its turn, is kept for later.
    assertEquals(List.of(), skipsRecorded());
    assertEquals(
        Optional.of(new DeferredReviews.Forgotten(newer, false)), deferred.forget(SCOPE, 2));
    finish.countDown();
    awaitIdle();
    verify(orchestrator, never()).review(held);
  }

  /**
   * States are kept by repository name, so a repository renamed while its reviews wait can have two
   * for one pull request. An event stops the held review on both, and counts once.
   */
  @Test
  void aPullRequestWithAStateUnderEachOfTwoNamesIsRuledOutOnBoth() {
    var underTheOldName = new ReviewDispatcher.PerPrState();
    var underTheNewName = new ReviewDispatcher.PerPrState();
    var old = request(2, "sha2");
    var renamed =
        ReviewOrchestrator.ReviewRequest.builder("owner", "renamed", 2)
            .commitSha("sha2")
            .prTitle("title")
            .defaultBranch("main")
            .installationId(1L)
            .repositoryId(TestScopes.REPOSITORY_ID)
            .build();
    underTheOldName.onDispatchHeld(old, SpanContext.getInvalid());
    underTheNewName.onDispatchHeld(renamed, SpanContext.getInvalid());
    dispatcher.seedState(new ReviewDispatcher.PrKey("owner", "repo", 2), underTheOldName);
    dispatcher.seedState(new ReviewDispatcher.PrKey("owner", "renamed", 2), underTheNewName);

    Reason.CONVERTED_TO_DRAFT.happens(this);

    assertEquals(List.of(ReviewSkipReason.DRAFT), skipsRecorded());
    underTheOldName.takeNext();
    underTheNewName.takeNext();
    assertEquals(ReviewDispatcher.PerPrState.Held.RULED_OUT, underTheOldName.leaveHeld(old));
    assertEquals(ReviewDispatcher.PerPrState.Held.RULED_OUT, underTheNewName.leaveHeld(renamed));
  }

  /**
   * A manual review posted for the head the held review waits to review covers it, whichever name
   * of a renamed repository each was asked under: the held review waiting under the old name does
   * not run after the manual one posted that head under the new name, and is counted once.
   */
  @ParameterizedTest(name = "entry given up by the tick: {0}")
  @MethodSource("withAndWithoutTheEntry")
  void aManualReviewPostedUnderTheNewNameStopsTheHeldReviewOfItsHeadUnderTheOldName(
      boolean entryGivenUp) throws Exception {
    var finish = aReviewHoldsTheOnlySlot();
    var held = aHeldReviewWaitsForTheSlot(entryGivenUp);
    var manual =
        ReviewOrchestrator.ReviewRequest.builder("owner", "renamed", 2)
            .prTitle("(manual review)")
            .prDescription("")
            .defaultBranch("main")
            .installationId(1L)
            .repositoryId(TestScopes.REPOSITORY_ID)
            .manualTrigger(true)
            .build();
    when(orchestrator.review(manual)).thenReturn(Optional.of("SHA2"));

    dispatcher.dispatch(manual);
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.stateCount() > 2 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    finish.countDown();
    awaitIdle();

    verify(orchestrator, never()).review(held);
    assertEquals(List.of(ReviewSkipReason.ALREADY_REVIEWED), skipsRecorded());
  }

  /**
   * A delivery can be late or out of order. One that names a head the window covers does not show
   * that the pull request left the head of the review that waits, so that review is not stopped: if
   * the pull request did leave it, the review finds out when it starts.
   */
  @ParameterizedTest(name = "entry given up by the tick: {0}")
  @MethodSource("withAndWithoutTheEntry")
  void anEventForACoveredHeadLeavesAWaitingReviewOfAnotherHeadToRun(boolean entryGivenUp)
      throws Exception {
    var finish = aReviewHoldsTheOnlySlot();
    var held = aHeldReviewWaitsForTheSlot(entryGivenUp);
    when(window.hold("owner", "repo", 2, "covered")).thenReturn(AutoReviewRateLimiter.Hold.SKIP);

    assertEquals(
        ReviewDispatcher.RateWindowHold.NOT_KEPT,
        dispatcher.holdForRateWindow(request(2, "covered")));
    finish.countDown();

    verify(orchestrator, timeout(5000)).review(held);
    awaitIdle();
    assertEquals(List.of(), skipsRecorded());
  }

  /** A reopening is no reason to stop anything. */
  @Test
  void aReopenedPullRequestKeepsItsHeldReview() throws Exception {
    var finish = aReviewHoldsTheOnlySlot();
    var held = aHeldReviewWaitsForTheSlot(false);

    dispatcher.onClosure(new PullRequestClosure(SCOPE, 2, false));
    finish.countDown();

    verify(orchestrator, timeout(5000)).review(held);
    awaitIdle();
    assertEquals(List.of(), skipsRecorded());
  }

  /** Another pull request's event stops nothing. */
  @Test
  void anEventForAnotherPullRequestOrRepositoryStopsNothing() throws Exception {
    var finish = aReviewHoldsTheOnlySlot();
    var held = aHeldReviewWaitsForTheSlot(true);

    dispatcher.onClosure(new PullRequestClosure(SCOPE, 3, true));
    dispatcher.ruleOut(new RepoScope(1L, TestScopes.REPOSITORY_ID + 1), 2, ReviewSkipReason.PAUSED);
    dispatcher.ruleOut(
        new RepoScope(2L, TestScopes.REPOSITORY_ID), 2, ReviewSkipReason.PAUSED, "paused");
    finish.countDown();

    verify(orchestrator, timeout(5000)).review(held);
    awaitIdle();
    assertEquals(List.of(), skipsRecorded());
  }

  /**
   * The pass that hands held reviews back marks every due entry as handed out before it hands the
   * first one back. An event that arrives for one of them in between drops it before any worker has
   * it, and counts it: the hand-back then finds no entry and queues nothing.
   */
  @Test
  void aReviewRuledOutOnItsWayToTheDispatcherIsCountedOnceAndNeverQueued() {
    var pauses = mock(PrPauseService.class);
    // The event for pull request 2 arrives while the pass is busy with pull request 1.
    when(pauses.isPaused(any(), any(), any(), eq(1)))
        .thenAnswer(
            invocation -> {
              Reason.CONVERTED_TO_DRAFT.happens(this);
              return false;
            });
    deferred.defer(request(1, "sha1"), now.get());
    deferred.defer(request(2, "sha2"), now.get());
    var release =
        new DeferredReviewRelease(
            deferred, dispatcher, pauses, skipEmitter, mock(Vertx.class), executor);

    release.release();
    awaitIdle();

    verify(orchestrator).review(request(1, "sha1"));
    verify(orchestrator, never()).review(request(2, "sha2"));
    assertEquals(List.of(ReviewSkipReason.DRAFT), skipsRecorded());
  }
}
