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

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The approval withdrawals that ran and did not conclude, one per pull request ({@link
 * ApprovalOnPush.NotConcluded}). The approval may still stand on a head nobody reviewed, so the
 * withdrawal is owed: {@link ReviewDispatcher} runs it again before the next review or CI
 * re-evaluation of the pull request, and when the next event for it arrives.
 *
 * <p>An entry is written before a withdrawal runs and removed only when it concludes, so a worker
 * that dies in between leaves it owed. In memory, like the queue it backs: a restart loses it. At
 * most {@value #MAX_OWED} pull requests are kept; past that the one owed longest is dropped with a
 * warning.
 */
final class OwedWithdrawals {

  private static final Logger log = LoggerFactory.getLogger(OwedWithdrawals.class);

  static final int MAX_OWED = 10_000;

  /**
   * One owed withdrawal: the event to run it for, and the review the rate window skipped as covered
   * while it was pending ({@code null} when none), which is decided again once it concludes.
   */
  record Owed(ApprovalOnPush.Push push, ReviewOrchestrator.ReviewRequest skippedAsCovered) {}

  private final int max;
  private final Map<ReviewDispatcher.PrKey, Owed> owed = new LinkedHashMap<>();

  OwedWithdrawals() {
    this(MAX_OWED);
  }

  /** Visible for tests: a smaller limit. */
  OwedWithdrawals(int max) {
    this.max = max;
  }

  /**
   * Records that the withdrawal for {@code push} is about to run and is owed until {@link #settle}.
   * A review an earlier owed withdrawal carried is kept when {@code skippedAsCovered} is {@code
   * null}.
   */
  synchronized Owed owe(
      ReviewDispatcher.PrKey key,
      ApprovalOnPush.Push push,
      ReviewOrchestrator.ReviewRequest skippedAsCovered) {
    var before = owed.remove(key);
    var skipped =
        skippedAsCovered == null && before != null ? before.skippedAsCovered() : skippedAsCovered;
    var entry = new Owed(push, skipped);
    owed.put(key, entry);
    if (owed.size() > max) {
      var eldest = owed.keySet().iterator().next();
      owed.remove(eldest);
      log.warn(
          "More than {} approval withdrawals are owed; dropping the one owed longest, for {}/{}"
              + " #{} — an approval the bot gave there may still count until a later push or"
              + " review withdraws it",
          max,
          eldest.owner(),
          eldest.repo(),
          eldest.prNumber());
    }
    return entry;
  }

  /** The withdrawal for the pull request concluded; nothing is owed for it. */
  synchronized void settle(ReviewDispatcher.PrKey key) {
    owed.remove(key);
  }

  /** The withdrawal owed for the pull request, or {@code null}. */
  synchronized Owed owedFor(ReviewDispatcher.PrKey key) {
    return owed.get(key);
  }

  /** Visible for tests: how many pull requests have a withdrawal owed. */
  synchronized int size() {
    return owed.size();
  }
}
