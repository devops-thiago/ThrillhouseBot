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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The approval withdrawals whose run did not conclude because reads or dismissals failed ({@link
 * ApprovalOnPush.NotConcluded}), each waiting for a later run. Time brings them back, nothing else:
 * no event on the pull request does, so nobody who can comment there can make the bot call GitHub.
 *
 * <p>A withdrawal is run again after each of {@link #BACKOFF} and then given up with one warning. A
 * newer push for the pull request replaces what waits with its own run ({@link #settle}). At most
 * {@value #MAX_PER_REPOSITORY} pull requests of one repository wait; one more gets no later run and
 * a warning, and nobody else's is dropped for it. In memory: a restart loses what waits, and
 * nothing works it out again at start-up.
 */
final class WithdrawalRetries {

  private static final Logger log = LoggerFactory.getLogger(WithdrawalRetries.class);

  /** How long after a run that did not conclude the next one is made: four later runs at most. */
  static final List<Duration> BACKOFF =
      List.of(
          Duration.ofMinutes(1),
          Duration.ofMinutes(5),
          Duration.ofMinutes(15),
          Duration.ofMinutes(30));

  static final int MAX_PER_REPOSITORY = 100;

  /** No time: the run is under way, and reports back through {@link #failed} or {@link #settle}. */
  private static final long UNDER_WAY = Long.MAX_VALUE;

  /** One withdrawal that waits: its event, the later runs already made, and when the next is. */
  private record Waiting(ApprovalOnPush.Push push, int laterRuns, long dueAt) {}

  /** The repository a pull request belongs to, under which its withdrawals are counted. */
  private record Repository(String owner, String repo) {

    static Repository of(ReviewDispatcher.PrKey key) {
      return new Repository(key.owner(), key.repo());
    }
  }

  private final LongSupplier clock;
  private final Map<ReviewDispatcher.PrKey, Waiting> waiting = new HashMap<>();

  /**
   * How many of {@link #waiting} each repository has, kept with it, so booking one counts its own
   * repository without walking every repository's.
   */
  private final Map<Repository, Integer> waitingPerRepository = new HashMap<>();

  WithdrawalRetries(LongSupplier clock) {
    this.clock = clock;
  }

  /**
   * Records that the run for {@code push} did not conclude, and logs at warn, once, what becomes of
   * it: when it is made again, that it is given up, or that it gets no later run. The line is
   * written after the monitor is given up, which the timer's thread also takes.
   *
   * @return {@code true} when no later run is made for {@code push}: it is given up, or it gets no
   *     later run because too many of the repository wait
   */
  boolean failed(ReviewDispatcher.PrKey key, ApprovalOnPush.Push push, Throwable why) {
    var fate = fateOf(key, push);
    if (log.isWarnEnabled()) {
      log.warn(
          "The withdrawal of the bot's approval on {}/{} #{} after the event for {} did not"
              + " conclude {} — an approval it gave may still count until a later push, a review"
              + " that does not approve or a person withdraws it: {}",
          key.owner(),
          key.repo(),
          key.prNumber(),
          push.headSha(),
          fate.said(),
          LogSafe.oneLine(why + (why.getCause() == null ? "" : " (" + why.getCause() + ")")));
    }
    return fate.over();
  }

  /** What becomes of a run that did not conclude, as the warning says it, and whether it ends. */
  private record Fate(String said, boolean over) {}

  /** Books the run that did not conclude and says what becomes of the withdrawal. */
  private synchronized Fate fateOf(ReviewDispatcher.PrKey key, ApprovalOnPush.Push push) {
    var before = waiting.get(key);
    int laterRuns = before == null ? 0 : before.laterRuns();
    // One that waits already keeps its place: the limit is on taking a new one in.
    if (before == null
        && waitingPerRepository.getOrDefault(Repository.of(key), 0) >= MAX_PER_REPOSITORY) {
      return new Fate("and gets no later run, because too many of the repository wait", true);
    }
    if (laterRuns == BACKOFF.size()) {
      remove(key);
      return new Fate("after " + (laterRuns + 1) + " runs, and is given up", true);
    }
    var delay = BACKOFF.get(laterRuns);
    if (waiting.put(key, new Waiting(push, laterRuns + 1, clock.getAsLong() + delay.toMillis()))
        == null) {
      waitingPerRepository.merge(Repository.of(key), 1, Integer::sum);
    }
    return new Fate("and is run again in " + delay.toMinutes() + " minute(s)", false);
  }

  /** Nothing waits for the pull request any more: its run concluded, or a newer push took over. */
  synchronized void settle(ReviewDispatcher.PrKey key) {
    remove(key);
  }

  /** Takes what waits for {@code key} out, and its place in its repository's count. */
  private void remove(ReviewDispatcher.PrKey key) {
    if (waiting.remove(key) != null) {
      waitingPerRepository.computeIfPresent(
          Repository.of(key), (_, count) -> count == 1 ? null : count - 1);
    }
  }

  /** The withdrawals that are due, each handed out once and marked as under way. */
  synchronized List<ApprovalOnPush.Push> takeDue() {
    long now = clock.getAsLong();
    var due = new ArrayList<ApprovalOnPush.Push>();
    waiting.replaceAll(
        (_, entry) -> {
          if (entry.dueAt() > now) {
            return entry;
          }
          due.add(entry.push());
          return new Waiting(entry.push(), entry.laterRuns(), UNDER_WAY);
        });
    return due;
  }

  synchronized boolean isEmpty() {
    return waiting.isEmpty();
  }
}
