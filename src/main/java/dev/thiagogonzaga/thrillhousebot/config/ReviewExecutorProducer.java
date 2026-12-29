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
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Produces a dedicated executor for blocking review work so webhook handling does not pin {@link
 * java.util.concurrent.ForkJoinPool#commonPool()} threads.
 *
 * <p>A task runs with the OpenTelemetry context that was current when it was submitted (#1263), so
 * the spans a command, a maintainer reply or a notification makes stay in the trace of the webhook
 * delivery that queued it. A review starts a trace of its own in {@code ReviewDispatcher}.
 *
 * <p>The executor is drained on shutdown by {@link ReviewExecutorDrain}, before the beans its
 * reviews use close; this disposer only makes sure nothing is left running.
 */
@ApplicationScoped
public class ReviewExecutorProducer {

  @Produces
  @ApplicationScoped
  @ReviewExecutor
  ExecutorService reviewExecutor() {
    return tracedVirtualThreads();
  }

  /**
   * A virtual-thread-per-task executor whose tasks run with the OpenTelemetry context current when
   * they were submitted, so their spans stay in the submitter's trace (#1263).
   */
  public static ExecutorService tracedVirtualThreads() {
    return Context.taskWrapping(Executors.newVirtualThreadPerTaskExecutor());
  }

  void shutdown(@Disposes @ReviewExecutor ExecutorService executor) {
    executor.shutdownNow();
  }
}
