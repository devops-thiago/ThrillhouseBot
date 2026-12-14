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

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;

/**
 * How {@link ReviewDispatcher} times an approval withdrawal: the wait between two attempts of one
 * run, and the clock the later runs are due by ({@link WithdrawalRetries}). {@link ReviewPublisher}
 * also takes its wait for the second read of the reviews after a lost review post ({@link
 * StrandedThreads}, #1767). A bean of its own so that each is given its timing where it is built,
 * and a test builds it with another.
 */
@ApplicationScoped
public class WithdrawalTiming {

  private final Duration retryBudget;

  /** A timing with no retry budget: every wait is admitted. For the proxy and the tests. */
  public WithdrawalTiming() {
    this(Duration.ZERO);
  }

  /** The timing production uses: the review's retry budget bounds one withdrawal run. */
  @Inject
  WithdrawalTiming(ThrillhouseConfig config) {
    this(config.github().writeRetryBudget());
  }

  WithdrawalTiming(Duration retryBudget) {
    this.retryBudget = retryBudget;
  }

  /**
   * The ceiling on the waits one withdrawal run may serve across all of its attempts (#1799): the
   * listing of reviews and the dismissals repeat a server error, and the run holds the pull
   * request's slot while they wait. {@code GITHUB_WRITE_RETRY_BUDGET}, as for a review; zero admits
   * every wait.
   */
  public Duration retryBudget() {
    return retryBudget;
  }

  /** Waits {@code delay}; {@code false} when the wait was interrupted, which stays set. */
  public boolean pause(Duration delay) {
    try {
      Thread.sleep(delay);
      return true;
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** The time now, in milliseconds since the epoch. */
  public long now() {
    return System.currentTimeMillis();
  }
}
