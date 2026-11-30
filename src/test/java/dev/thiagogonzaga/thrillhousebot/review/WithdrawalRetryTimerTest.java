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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** The timer that brings waiting approval withdrawals back to the dispatcher. */
class WithdrawalRetryTimerTest {

  private final ReviewDispatcher dispatcher = mock(ReviewDispatcher.class);
  private final Vertx vertx = mock(Vertx.class);
  private final ExecutorService executor = mock(ExecutorService.class);
  private final WithdrawalRetryTimer timer = new WithdrawalRetryTimer(dispatcher, vertx, executor);

  private void runTasksAtOnce() {
    doAnswer(
            call -> {
              call.<Runnable>getArgument(0).run();
              return null;
            })
        .when(executor)
        .execute(any());
  }

  @Test
  void oneTimerTicksAtThePaceOfTheDeferredReviewsAndIsCancelledOnShutdown() {
    var tick = new ArrayList<Handler<Long>>();
    when(vertx.setPeriodic(eq(DeferredReviewRelease.TICK.toMillis()), any()))
        .thenAnswer(
            call -> {
              tick.add(call.getArgument(1));
              return 42L;
            });
    when(dispatcher.hasWithdrawalsWaiting()).thenReturn(true);
    runTasksAtOnce();

    timer.onStart(null);
    tick.getFirst().handle(42L);

    verify(dispatcher).retryDueWithdrawals();
    timer.onStop(null);
    verify(vertx).cancelTimer(42L);
  }

  @Test
  void shutdownBeforeAnyStartCancelsNothing() {
    timer.onStop(null);

    verify(vertx, never()).cancelTimer(anyLong());
  }

  @Test
  void nothingRunsWhileNothingWaits() {
    timer.schedule();

    verifyNoInteractions(executor);
    verify(dispatcher, never()).retryDueWithdrawals();
  }

  @Test
  void onePassRunsAtATimeAndTheNextTickRunsAnother() {
    when(dispatcher.hasWithdrawalsWaiting()).thenReturn(true);

    // The first pass was handed to the executor and has not run yet.
    timer.schedule();
    timer.schedule();
    var pass = ArgumentCaptor.forClass(Runnable.class);
    verify(executor, times(1)).execute(pass.capture());
    pass.getValue().run();
    verify(dispatcher, times(1)).retryDueWithdrawals();

    timer.schedule();
    verify(executor, times(2)).execute(any());
  }

  @Test
  void passThatFailsStillLetsTheNextOneRun() {
    when(dispatcher.hasWithdrawalsWaiting()).thenReturn(true);
    doThrow(new IllegalStateException("boom")).when(dispatcher).retryDueWithdrawals();
    timer.schedule();
    var pass = ArgumentCaptor.forClass(Runnable.class);
    verify(executor).execute(pass.capture());
    try {
      pass.getValue().run();
    } catch (IllegalStateException _) {
      // The executor's thread sees it; the timer is free again all the same.
    }

    timer.schedule();

    verify(executor, times(2)).execute(any());
  }

  @Test
  void executorThatTakesNoMoreWorkLeavesTheTimerFreeForTheNextTick() {
    when(dispatcher.hasWithdrawalsWaiting()).thenReturn(true);
    doThrow(new RejectedExecutionException("shutting down")).when(executor).execute(any());

    timer.schedule();
    timer.schedule();

    verify(executor, times(2)).execute(any());
    verify(dispatcher, never()).retryDueWithdrawals();
  }
}
