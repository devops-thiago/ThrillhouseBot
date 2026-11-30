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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.AutoReviewSlots.Outcome;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.SpanContext;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * A waiter that steps out of the wait for a repository slot to do other work and comes back to the
 * place it kept ({@link Outcome#STEPPED_OUT}), and the two questions {@link ReviewDispatcher} asks
 * during that wait. Apart from {@link AutoReviewSlotsTest} because these call methods the step-out
 * added.
 */
class AutoReviewSlotsStepOutTest {

  private static final long INSTALLATION = 1L;
  private static final long REPO = 7L;

  /** A test of being replaced that answers no and tells that the waiter asked it. */
  private static BooleanSupplier asking(CountDownLatch asked) {
    return () -> {
      asked.countDown();
      return false;
    };
  }

  /**
   * Returns once the waiter that came back is parked for a slot. The count of waiters does not show
   * that, since the place was counted all along: the waiter asks its test under the slots' lock and
   * gives the lock up only when it parks, so a call that needs the lock returns after.
   */
  private static void awaitParked(AutoReviewSlots slots, CountDownLatch asked)
      throws InterruptedException {
    assertTrue(asked.await(5, TimeUnit.SECONDS));
    slots.recheckWaiters(INSTALLATION, REPO);
  }

  private static void awaitWaiting(AutoReviewSlots slots, int expected) {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (slots.waiting(INSTALLATION, REPO) != expected && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(expected, slots.waiting(INSTALLATION, REPO));
  }

  @Test
  void aWaiterThatStepsOutKeepsItsPlaceAndIsNotRefusedWhenItComesBack() throws Exception {
    var slots = new AutoReviewSlots(1, 1);
    slots.acquire(INSTALLATION, REPO, () -> false, () -> false);
    var otherWork = new AtomicBoolean(true);

    // The one place in the queue is taken and kept while the waiter is away.
    assertEquals(
        Outcome.STEPPED_OUT, slots.acquire(INSTALLATION, REPO, () -> false, otherWork::get));
    assertEquals(1, slots.waiting(INSTALLATION, REPO));
    assertEquals(Outcome.QUEUE_FULL, slots.acquire(INSTALLATION, REPO, () -> false, () -> false));

    otherWork.set(false);
    var asked = new CountDownLatch(1);
    var outcome = new CompletableFuture<Outcome>();
    Thread.ofVirtual()
        .start(
            () ->
                outcome.complete(slots.resume(INSTALLATION, REPO, asking(asked), otherWork::get)));
    awaitParked(slots, asked);
    assertFalse(outcome.isDone());
    slots.release(INSTALLATION, REPO);

    assertEquals(Outcome.ACQUIRED, outcome.get(5, TimeUnit.SECONDS));
    assertEquals(0, slots.waiting(INSTALLATION, REPO));
    assertEquals(1, slots.running(INSTALLATION, REPO));
    slots.release(INSTALLATION, REPO);
    assertEquals(0, slots.trackedRepositories());
  }

  @Test
  void aWaiterThatStepsOutAgainOnItsWayBackStillHoldsOnePlace() {
    var slots = new AutoReviewSlots(1, 2);
    slots.acquire(INSTALLATION, REPO, () -> false, () -> false);

    assertEquals(Outcome.STEPPED_OUT, slots.acquire(INSTALLATION, REPO, () -> false, () -> true));
    assertEquals(Outcome.STEPPED_OUT, slots.resume(INSTALLATION, REPO, () -> false, () -> true));
    assertEquals(Outcome.STEPPED_OUT, slots.resume(INSTALLATION, REPO, () -> false, () -> true));

    assertEquals(1, slots.waiting(INSTALLATION, REPO));
  }

  @Test
  void aWaiterThatComesBackToAFreeSlotTakesIt() {
    var slots = new AutoReviewSlots(1, 1);
    slots.acquire(INSTALLATION, REPO, () -> false, () -> false);
    assertEquals(Outcome.STEPPED_OUT, slots.acquire(INSTALLATION, REPO, () -> false, () -> true));
    slots.release(INSTALLATION, REPO);

    assertEquals(Outcome.ACQUIRED, slots.resume(INSTALLATION, REPO, () -> false, () -> true));

    assertEquals(0, slots.waiting(INSTALLATION, REPO));
    assertEquals(1, slots.running(INSTALLATION, REPO));
  }

  @Test
  void aWaiterReplacedWhileItWasAwayGivesItsPlaceUpWhenItComesBack() {
    var slots = new AutoReviewSlots(1, 1);
    slots.acquire(INSTALLATION, REPO, () -> false, () -> false);
    assertEquals(Outcome.STEPPED_OUT, slots.acquire(INSTALLATION, REPO, () -> false, () -> true));

    // Being replaced is asked first: a replaced review does not step out again.
    assertEquals(Outcome.SUPERSEDED, slots.resume(INSTALLATION, REPO, () -> true, () -> true));

    assertEquals(0, slots.waiting(INSTALLATION, REPO));
    assertEquals(Outcome.STEPPED_OUT, slots.acquire(INSTALLATION, REPO, () -> false, () -> true));
  }

  @Test
  void aWaiterInterruptedOnItsWayBackGivesItsPlaceUp() throws Exception {
    var slots = new AutoReviewSlots(1, 1);
    slots.acquire(INSTALLATION, REPO, () -> false, () -> false);
    assertEquals(Outcome.STEPPED_OUT, slots.acquire(INSTALLATION, REPO, () -> false, () -> true));
    var asked = new CountDownLatch(1);
    var outcome = new CompletableFuture<Outcome>();
    var thread =
        Thread.ofVirtual()
            .start(
                () ->
                    outcome.complete(slots.resume(INSTALLATION, REPO, asking(asked), () -> false)));
    awaitParked(slots, asked);
    assertFalse(outcome.isDone());

    thread.interrupt();

    assertEquals(Outcome.INTERRUPTED, outcome.get(5, TimeUnit.SECONDS));
    assertEquals(0, slots.waiting(INSTALLATION, REPO));
  }

  @Test
  void aWaiterThatDoesNotComeBackLeavesAndAnIdleRepositoryIsForgotten() {
    var slots = new AutoReviewSlots(1, 1);
    slots.acquire(INSTALLATION, REPO, () -> false, () -> false);
    assertEquals(Outcome.STEPPED_OUT, slots.acquire(INSTALLATION, REPO, () -> false, () -> true));

    slots.leave(INSTALLATION, REPO);

    assertEquals(0, slots.waiting(INSTALLATION, REPO));
    assertEquals(Outcome.STEPPED_OUT, slots.acquire(INSTALLATION, REPO, () -> false, () -> true));
    slots.leave(INSTALLATION, REPO);
    slots.release(INSTALLATION, REPO);
    assertEquals(0, slots.trackedRepositories());
  }

  @Test
  void withTheRunningLimitOffNothingStepsOut() {
    var slots = new AutoReviewSlots(0, 1);

    assertEquals(Outcome.ACQUIRED, slots.acquire(INSTALLATION, REPO, () -> false, () -> true));
    assertEquals(0, slots.trackedRepositories());
  }

  @Test
  void aWithdrawalMakesTheWorkerStepOutAndOnlyANewerRequestEndsTheWait() {
    var state = new ReviewDispatcher.PerPrState();
    var trigger = SpanContext.getInvalid();
    state.onDispatch(request("sha2"), trigger);
    state.takeNext();
    assertFalse(state.replacedInSlotWait());
    assertFalse(state.withdrawalDueNow());

    state.onWithdrawal(new ApprovalOnPush.Push("owner", "repo", 42, "sha3", 1L), trigger);
    assertTrue(state.withdrawalDueNow());
    assertFalse(state.replacedInSlotWait());

    state.onDispatch(request("sha3"), trigger);
    assertTrue(state.replacedInSlotWait());
  }

  @Test
  void aWorkerThatSteppedOutForAWithdrawalAlreadyReplacedRunsNoneAndGivesItsPlaceUp() {
    var orchestrator = mock(ReviewOrchestrator.class);
    var approvalOnPush = mock(ApprovalOnPush.class);
    var rateLimiter = mock(AutoReviewRateLimiter.class);
    when(rateLimiter.hold(anyString(), anyString(), anyInt(), any()))
        .thenReturn(AutoReviewRateLimiter.Hold.NONE);
    var dispatcher = new AtomicReference<ReviewDispatcher>();
    var resumed = new AtomicBoolean();
    // The first wait steps out, and a newer request arrives before the worker asks what is due.
    var slots =
        new AutoReviewSlots(1, 1) {
          private boolean steppedOut;

          @Override
          public Outcome acquire(
              long installationId,
              long repositoryId,
              BooleanSupplier superseded,
              BooleanSupplier stepsOut) {
            if (steppedOut) {
              return Outcome.ACQUIRED;
            }
            steppedOut = true;
            dispatcher.get().dispatch(request("sha3"));
            return Outcome.STEPPED_OUT;
          }

          @Override
          public Outcome resume(
              long installationId,
              long repositoryId,
              BooleanSupplier superseded,
              BooleanSupplier stepsOut) {
            resumed.set(superseded.getAsBoolean());
            return Outcome.SUPERSEDED;
          }
        };
    var executor = Executors.newSingleThreadExecutor();
    dispatcher.set(
        new ReviewDispatcher(
            executor,
            orchestrator,
            rateLimiter,
            slots,
            new DeferredReviews(100, System::currentTimeMillis),
            mock(ReviewSkipEmitter.class),
            mock(CiHoldRevisit.class),
            approvalOnPush,
            mock(RunningReviewCoverage.class),
            mock(HeldReviewDraftCheck.class),
            OpenTelemetry.noop(),
            new WithdrawalTiming()));
    try {
      dispatcher.get().dispatch(request("sha2"));

      verify(orchestrator, timeout(5000)).review(request("sha3"));
      verify(orchestrator, never()).review(request("sha2"));
      verify(approvalOnPush, never()).withdraw(any());
      assertTrue(resumed.get(), "the worker came back and was told it is replaced");
    } finally {
      executor.shutdownNow();
    }
  }

  private static ReviewOrchestrator.ReviewRequest request(String sha) {
    return new ReviewOrchestrator.ReviewRequest(
        "owner", "repo", 42, sha, "title", "", "base", "main", 1L, TestScopes.REPOSITORY_ID, false);
  }
}
