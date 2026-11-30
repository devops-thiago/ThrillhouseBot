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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jboss.logging.MDC;
import org.junit.jupiter.api.Test;

class BoundedCallTest {

  private static final Duration PATIENT = Duration.ofSeconds(20);

  private final CountDownLatch started = new CountDownLatch(1);
  private final CountDownLatch interrupted = new CountDownLatch(1);

  /** A call that waits until its thread is interrupted, and records that it was. */
  private Callable<String> waitingForAnInterrupt() {
    return () -> {
      started.countDown();
      try {
        new CountDownLatch(1).await(PATIENT.toSeconds(), TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        interrupted.countDown();
        throw e;
      }
      return "never";
    };
  }

  @Test
  void returnsWhatTheCallReturns() throws Exception {
    assertEquals("done", BoundedCall.within(PATIENT, () -> "done"));
  }

  @Test
  void whatTheCallThrewIsTheCause() {
    var failure = new IOException("refused");

    var thrown =
        assertThrows(
            ExecutionException.class,
            () ->
                BoundedCall.within(
                    PATIENT,
                    () -> {
                      throw failure;
                    }));

    assertSame(failure, thrown.getCause());
  }

  @Test
  void aCallStillRunningAtTheLimitIsInterruptedAndReportedAsATimeout() throws Exception {
    assertThrows(
        TimeoutException.class,
        () -> BoundedCall.within(Duration.ofMillis(300), waitingForAnInterrupt()));

    // On a loaded machine the limit can pass before the call's thread first runs; it then never
    // runs at all, which is as good. A call that did start must have been interrupted.
    if (started.await(1, TimeUnit.SECONDS)) {
      assertTrue(interrupted.await(PATIENT.toSeconds(), TimeUnit.SECONDS), "the call still runs");
    }
  }

  @Test
  void anInterruptOfTheWaitingThreadReachesTheCall() throws Exception {
    var waiting = new FutureTask<>(() -> BoundedCall.within(PATIENT, waitingForAnInterrupt()));
    var waiter = Thread.ofVirtual().start(waiting);
    assertTrue(started.await(PATIENT.toSeconds(), TimeUnit.SECONDS), "the call never started");

    waiter.interrupt();

    var thrown =
        assertThrows(
            ExecutionException.class, () -> waiting.get(PATIENT.toSeconds(), TimeUnit.SECONDS));
    assertInstanceOf(InterruptedException.class, thrown.getCause());
    assertTrue(interrupted.await(PATIENT.toSeconds(), TimeUnit.SECONDS), "the call still runs");
  }

  @Test
  void theCallRunsInTheCallersTrace() throws Exception {
    var key = ContextKey.<String>named("review");
    try (var _ = Context.current().with(key, "review-7").makeCurrent()) {
      assertEquals("review-7", BoundedCall.within(PATIENT, () -> Context.current().get(key)));
    }
  }

  @Test
  void aLogLineInsideTheCallCarriesTheCallersLoggingContext() throws Exception {
    var seen = new AtomicReference<String>();
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord entry) {
            seen.set(MDC.get("review") + " " + entry.getMessage());
          }

          @Override
          public void flush() {
            // Nothing is buffered.
          }

          @Override
          public void close() {
            // Nothing to release.
          }
        };
    var logger = Logger.getLogger(BoundedCallTest.class.getName());
    logger.addHandler(handler);
    MDC.put("review", "review-7");
    try {
      BoundedCall.within(
          PATIENT,
          () -> {
            logger.info("inside");
            return null;
          });
    } finally {
      MDC.remove("review");
      logger.removeHandler(handler);
    }

    assertEquals("review-7 inside", seen.get());
  }
}
