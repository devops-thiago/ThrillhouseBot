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

import java.time.Duration;

/**
 * Reaches the retry's ledger and scope from tests in other packages, which see a round from the
 * outside and have no retry of their own to charge it through.
 */
public final class RetryBudgets {

  private RetryBudgets() {}

  /** {@link GitHubWriteBudget#admits}: charges {@code wait} to the review open on this thread. */
  public static boolean charge(String operation, Duration wait) {
    return GitHubWriteBudget.admits(operation, wait);
  }

  /** Whether a call on this thread may wait to repeat a server error. */
  public static boolean serverErrorWaitsAllowed() {
    return GitHubWriteBudget.serverErrorWaitsAllowed();
  }
}
