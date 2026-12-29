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

import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Drains the review executor on shutdown while the database and the GitHub clients are still open,
 * so a review the drain interrupts can record its failure: the check run, the failure notice and
 * the session. Quarkus 4 fires {@link ShutdownEvent} before it shuts the ArC container down, and
 * that shutdown is what destroys those beans and runs the executor's disposer.
 *
 * <p>The drain waits {@code thrillhousebot.review.shutdown-drain-timeout} for the reviews in
 * flight, then interrupts them and gives them {@link #FAILURE_RECORDING_WINDOW} to finish
 * recording.
 */
@ApplicationScoped
public class ReviewExecutorDrain {

  static final Duration FAILURE_RECORDING_WINDOW = Duration.ofSeconds(10);

  private static final Logger log = LoggerFactory.getLogger(ReviewExecutorDrain.class);

  private final ExecutorService executor;
  private final Duration drainTimeout;

  @Inject
  public ReviewExecutorDrain(@ReviewExecutor ExecutorService executor, ThrillhouseConfig config) {
    this.executor = executor;
    this.drainTimeout = config.review().shutdownDrainTimeout();
  }

  void onShutdown(@Observes ShutdownEvent event) {
    drain(executor, drainTimeout, FAILURE_RECORDING_WINDOW);
  }

  static void drain(ExecutorService executor, Duration drainTimeout, Duration recordingWindow) {
    executor.shutdown();
    try {
      if (executor.awaitTermination(drainTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
        return;
      }
      log.warn(
          "Reviews still running {} after shutdown began: interrupting them so each records its"
              + " failure",
          drainTimeout);
      executor.shutdownNow();
      if (!executor.awaitTermination(recordingWindow.toMillis(), TimeUnit.MILLISECONDS)) {
        log.warn(
            "Interrupted reviews did not finish recording their failure within {}",
            recordingWindow);
      }
    } catch (InterruptedException _) {
      executor.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }
}
