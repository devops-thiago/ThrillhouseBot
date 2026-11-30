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
package dev.thiagogonzaga.thrillhousebot.github;

import java.net.http.HttpTimeoutException;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * Runs a call against a server that stalls without letting it hold the build: the call gets {@link
 * #PATIENCE_SECONDS}, far above the short limits the tests configure, and a call still waiting
 * after that fails the assertion.
 */
public final class StalledCalls {

  public static final int PATIENCE_SECONDS = 20;

  /** What a call ended with: its value, or what it threw. */
  public record Outcome(Object value, Throwable failure) {}

  private StalledCalls() {}

  /** What {@code call} ended with, or a failed assertion when it is still waiting. */
  public static Outcome outcomeOf(Callable<Object> call) throws InterruptedException {
    var task = new FutureTask<>(call);
    Thread.ofVirtual().start(task);
    try {
      return new Outcome(task.get(PATIENCE_SECONDS, TimeUnit.SECONDS), null);
    } catch (ExecutionException e) {
      return new Outcome(null, e.getCause());
    } catch (TimeoutException _) {
      task.cancel(true);
      throw new AssertionError("still waiting after " + PATIENCE_SECONDS + "s");
    }
  }

  /** Whether {@code failure} is, or was caused by, a request that ran out of time. */
  public static boolean timedOut(Throwable failure) {
    return causes(failure).anyMatch(HttpTimeoutException.class::isInstance);
  }

  /** {@code failure} and every cause under it. */
  public static Stream<Throwable> causes(Throwable failure) {
    return Stream.iterate(failure, Objects::nonNull, Throwable::getCause);
  }
}
