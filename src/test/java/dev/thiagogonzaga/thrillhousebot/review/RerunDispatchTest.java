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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ReviewDispatcher.PerPrState;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.SpanContext;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** The re-run of an interrupted review gives way to any review its pull request has (#1879). */
class RerunDispatchTest {

  private static final SpanContext TRIGGER = SpanContext.getInvalid();
  private static final int TIMEOUT_MS = 5_000;

  private final ReviewOrchestrator orchestrator = mock(ReviewOrchestrator.class);
  private final AutoReviewRateLimiter window = mock(AutoReviewRateLimiter.class);
  private final ApprovalOnPush approvals = mock(ApprovalOnPush.class);
  private final AtomicLong now = new AtomicLong(1_000);
  private final DeferredReviews deferred = new DeferredReviews(100, now::get);
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final ReviewDispatcher dispatcher = dispatcher(executor);

  RerunDispatchTest() {
    when(window.hold(any(), any(), anyInt(), any())).thenReturn(AutoReviewRateLimiter.Hold.NONE);
  }

  private ReviewDispatcher dispatcher(ExecutorService reviews) {
    return new ReviewDispatcher(
        reviews,
        orchestrator,
        window,
        new AutoReviewSlots(1, 0),
        deferred,
        mock(ReviewSkipEmitter.class),
        mock(CiHoldRevisit.class),
        approvals,
        mock(RunningReviewCoverage.class),
        mock(HeldReviewDraftCheck.class),
        OpenTelemetry.noop(),
        new WithdrawalTiming());
  }

  @AfterEach
  void stop() {
    executor.shutdownNow();
  }

  private static ReviewOrchestrator.ReviewRequest event(int prNumber) {
    return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", prNumber)
        .commitSha("sha")
        .defaultBranch("main")
        .installationId(1L)
        .repositoryId(TestScopes.REPOSITORY_ID)
        .build();
  }

  private static ReviewOrchestrator.ReviewRequest rerun(int prNumber) {
    return event(prNumber).toBuilder().rerunOf("interrupted").build();
  }

  @Test
  void aRerunIsReviewedWhenNothingElseIs() {
    assertTrue(dispatcher.dispatchRerun(rerun(1)));

    verify(orchestrator, timeout(TIMEOUT_MS)).review(rerun(1));
  }

  @Test
  void aRerunGivesWayToTheReviewThatRuns() throws InterruptedException {
    var running = new CountDownLatch(1);
    var end = new CountDownLatch(1);
    when(orchestrator.review(any()))
        .thenAnswer(
            invocation -> {
              running.countDown();
              end.await();
              return Reviews.posted(invocation);
            });
    dispatcher.dispatch(event(1));
    assertTrue(running.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));

    assertFalse(dispatcher.dispatchRerun(rerun(1)));

    end.countDown();
    verify(orchestrator, never()).review(rerun(1));
  }

  @Test
  void aRerunDoesNotReplaceAQueuedReview() {
    var state = new PerPrState();
    state.onDispatch(event(1), TRIGGER);

    assertTrue(state.onDispatchRerun(rerun(1), TRIGGER).isEmpty());

    assertEquals(event(1), state.takeNext().review().request());
  }

  @Test
  void aRerunIsQueuedBehindAnApprovalWithdrawal() {
    var push = new ApprovalOnPush.Push("owner", "repo", 1, "sha", 1L);
    var state = new PerPrState();
    state.onWithdrawal(push, TRIGGER);

    assertFalse(state.onDispatchRerun(rerun(1), TRIGGER).orElseThrow().startWorker());

    assertEquals(push, state.takeNext().withdrawal());
    assertEquals(rerun(1), state.takeNext().review().request());

    // With a review queued behind the withdrawal, that one stands.
    var taken = new PerPrState();
    taken.onWithdrawal(push, TRIGGER);
    taken.onDispatch(event(1), TRIGGER);
    assertTrue(taken.onDispatchRerun(rerun(1), TRIGGER).isEmpty());
  }

  @Test
  void theWorkerThatWithdrawsAnApprovalReviewsTheRerunAfterIt() throws InterruptedException {
    var withdrawing = new CountDownLatch(1);
    var end = new CountDownLatch(1);
    Mockito.doAnswer(
            _ -> {
              withdrawing.countDown();
              end.await();
              return null;
            })
        .when(approvals)
        .withdraw(any());
    dispatcher.dispatchApprovalWithdrawal(new ApprovalOnPush.Push("owner", "repo", 1, "sha", 1L));
    assertTrue(withdrawing.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));

    assertTrue(dispatcher.dispatchRerun(rerun(1)));

    verify(orchestrator, never()).review(any());
    end.countDown();
    verify(orchestrator, timeout(TIMEOUT_MS)).review(rerun(1));
  }

  @Test
  void aStateRetiredMeanwhileIsReplaced() {
    var retired = new PerPrState();
    retired.markRetired();
    dispatcher.seedState(new ReviewDispatcher.PrKey("owner", "repo", 1), retired);

    assertTrue(dispatcher.dispatchRerun(rerun(1)));

    verify(orchestrator, timeout(TIMEOUT_MS)).review(rerun(1));
  }

  @Test
  void aStoppingExecutorTakesNoRerun() {
    executor.shutdown();
    assertFalse(dispatcher.dispatchRerun(rerun(1)));

    var refusing = mock(ExecutorService.class);
    Mockito.doThrow(new RejectedExecutionException("stopping")).when(refusing).execute(any());
    var late = dispatcher(refusing);
    assertFalse(late.dispatchRerun(rerun(1)));
    assertEquals(0, late.stateCount());
  }

  @Test
  void aRerunALimitHoldsBackIsStillThatRerunWhenItComesBack() {
    when(window.hold(any(), any(), anyInt(), any()))
        .thenReturn(new AutoReviewRateLimiter.Hold(true, OptionalLong.of(2_000)));

    var inline = mock(ExecutorService.class);
    Mockito.doAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(0).run();
              return null;
            })
        .when(inline)
        .execute(any());
    var atOnce = dispatcher(inline);

    assertTrue(atOnce.dispatchRerun(rerun(1)));

    now.set(2_000);
    assertEquals(
        List.of("interrupted"),
        deferred.takeDue().stream().map(ReviewOrchestrator.ReviewRequest::rerunOf).toList());
  }
}
