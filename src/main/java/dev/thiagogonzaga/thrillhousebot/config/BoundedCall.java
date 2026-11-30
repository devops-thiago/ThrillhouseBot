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

import io.opentelemetry.context.Context;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs a blocking call that has no time limit of its own and stops waiting for it after one.
 *
 * <p>The call runs on a virtual thread of its own, in the caller's trace: the OpenTelemetry context
 * is handed over as it is for the review executor, and a new thread inherits the logging context
 * (MDC) of the thread that starts it. When the limit passes, or the waiting thread is interrupted,
 * that thread is interrupted and the caller gets the exception straight away; the caller closes
 * whatever the call was reading, which is what ends a read that ignores interrupts.
 */
public final class BoundedCall {

  private BoundedCall() {}

  /**
   * The result of {@code call}.
   *
   * @throws TimeoutException when {@code call} has not returned within {@code limit}
   * @throws ExecutionException when {@code call} threw; the cause is what it threw
   */
  public static <T> T within(Duration limit, Callable<T> call)
      throws InterruptedException, ExecutionException, TimeoutException {
    var task = new FutureTask<>(Context.current().wrap(call));
    Thread.ofVirtual().name("bounded-call").start(task);
    try {
      return task.get(limit.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException | TimeoutException e) {
      task.cancel(true);
      throw e;
    }
  }
}
