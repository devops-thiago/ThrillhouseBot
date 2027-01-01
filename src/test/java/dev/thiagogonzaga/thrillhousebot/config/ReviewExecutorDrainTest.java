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
package dev.thiagogonzaga.thrillhousebot.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import io.quarkus.runtime.ShutdownEvent;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ReviewExecutorDrainTest {

  private static final Duration GENEROUS = Duration.ofSeconds(5);

  @Mock private ThrillhouseConfig config;
  @Mock private ThrillhouseConfig.ReviewConfig reviewConfig;

  @Test
  void shouldLetAReviewThatFinishesInTimeRunToCompletion() {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    var finished = new AtomicBoolean();
    executor.execute(() -> finished.set(true));

    ReviewExecutorDrain.drain(executor, GENEROUS, GENEROUS);

    assertTrue(executor.isTerminated());
    assertTrue(finished.get());
  }

  @Test
  void shouldInterruptAReviewPastTheDrainTimeoutAndWaitForItToRecordItsFailure()
      throws InterruptedException {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    var started = new CountDownLatch(1);
    var recorded = new CountDownLatch(1);
    var draining = Thread.currentThread();
    executor.execute(
        () -> {
          started.countDown();
          try {
            new CountDownLatch(1).await(30, TimeUnit.SECONDS);
          } catch (InterruptedException _) {
            awaitWaitingOnTheRecording(draining);
            recorded.countDown();
          }
        });
    started.await(2, TimeUnit.SECONDS);

    ReviewExecutorDrain.drain(executor, Duration.ofMillis(20), GENEROUS);

    assertTrue(executor.isTerminated());
    assertEquals(0, recorded.getCount());
  }

  @Test
  void shouldStopWaitingForAReviewThatIgnoresTheInterruptWithinTheRecordingWindow()
      throws InterruptedException {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    var started = new CountDownLatch(1);
    var interruptIgnored = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    executor.execute(
        () -> {
          started.countDown();
          while (release.getCount() > 0) {
            try {
              release.await();
            } catch (InterruptedException _) {
              interruptIgnored.countDown();
            }
          }
        });
    started.await(2, TimeUnit.SECONDS);

    try {
      ReviewExecutorDrain.drain(executor, Duration.ofMillis(20), Duration.ofMillis(20));

      assertTrue(interruptIgnored.await(2, TimeUnit.SECONDS));
      assertFalse(executor.isTerminated());
    } finally {
      release.countDown();
      executor.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldShutTheExecutorDownAndKeepTheInterruptWhenTheDrainIsInterrupted()
      throws InterruptedException {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    var started = new CountDownLatch(1);
    executor.execute(
        () -> {
          started.countDown();
          try {
            new CountDownLatch(1).await(30, TimeUnit.SECONDS);
          } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
          }
        });
    started.await(2, TimeUnit.SECONDS);
    var keptInterrupt = new AtomicBoolean();
    var drainThread =
        new Thread(
            () -> {
              ReviewExecutorDrain.drain(executor, GENEROUS, GENEROUS);
              keptInterrupt.set(Thread.currentThread().isInterrupted());
            });

    drainThread.start();
    drainThread.interrupt();
    drainThread.join(5_000);

    assertTrue(executor.isShutdown());
    assertTrue(keptInterrupt.get());
  }

  @Test
  void shouldDrainTheExecutorWithTheConfiguredTimeOnShutdown() {
    when(config.review()).thenReturn(reviewConfig);
    when(reviewConfig.shutdownDrainTimeout()).thenReturn(GENEROUS);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    var finished = new AtomicBoolean();
    executor.execute(() -> finished.set(true));

    new ReviewExecutorDrain(executor, config).onShutdown(new ShutdownEvent());

    assertTrue(executor.isTerminated());
    assertTrue(finished.get());
  }

  /**
   * Holds the interrupted review until the drain is parked in its recording window, so the review
   * is still recording when the drain starts to wait for it.
   */
  private static void awaitWaitingOnTheRecording(Thread draining) {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (draining.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
  }
}
