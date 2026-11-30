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
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Bounds the automatic reviews of one repository: at most {@code
 * thrillhousebot.review.auto-review-max-concurrent-per-repo} run at once, and at most {@code
 * auto-review-max-queued-per-repo} wait for a slot. Anyone who can open pull requests on a
 * repository starts automatic reviews, so without a bound the number of pull requests alone decides
 * how many reviews, and how many model calls, run at the same time.
 *
 * <p>A review past the running limit waits on its own worker thread, so a burst of pull requests is
 * reviewed a few at a time instead of being dropped. A freed slot goes to the longest waiter unless
 * a review arriving at that moment takes it first; the limit holds either way. {@link
 * ReviewDispatcher} keeps one worker per pull request, so the queue holds one entry per pull
 * request however often it is pushed. Only a review past the queue limit is refused; a waiter that
 * steps out for other work ({@link Outcome#STEPPED_OUT}) keeps its place and is not refused when it
 * comes back. Manual reviews never come here, and a waiting review gives its place up when a newer
 * request for its pull request arrives ({@link #recheckWaiters}), so a manual review is not held
 * behind the automatic one it replaces. State is in memory per replica, and a repository's entry is
 * removed when nothing of it runs or waits.
 */
@ApplicationScoped
public class AutoReviewSlots {

  /** What {@link #acquire} decided. Only {@link #ACQUIRED} is paired with a {@link #release}. */
  public enum Outcome {
    /** The caller holds a slot and must release it. */
    ACQUIRED,
    /** As many reviews of the repository wait as may; this one is not run. */
    QUEUE_FULL,
    /** The wait was interrupted (shutdown); the interrupt flag is set again. */
    INTERRUPTED,
    /** The caller's own test said, while it waited, that the review is no longer wanted. */
    SUPERSEDED,
    /**
     * The caller's own test said, while it waited, that it has other work to do first. It is still
     * counted among the waiters, so its place cannot go to a review that arrives meanwhile, and it
     * must come back with {@link #resume} or give the place up with {@link #leave}.
     */
    STEPPED_OUT
  }

  /** A repository as the signed webhook payload names it: installation and repository id. */
  private record Key(long installationId, long repositoryId) {}

  private static final class Repository {
    int running;
    int waiting;
    final Condition freed;

    Repository(Condition freed) {
      this.freed = freed;
    }
  }

  private final int maxConcurrent;
  private final int maxQueued;
  private final ReentrantLock lock = new ReentrantLock();
  private final Map<Key, Repository> repositories = new HashMap<>();

  @Inject
  public AutoReviewSlots(ThrillhouseConfig config) {
    this(
        config.review().autoReviewMaxConcurrentPerRepo(),
        config.review().autoReviewMaxQueuedPerRepo());
  }

  /** Visible for tests: {@code 0} turns the matching limit off. */
  AutoReviewSlots(int maxConcurrent, int maxQueued) {
    this.maxConcurrent = maxConcurrent;
    this.maxQueued = maxQueued;
  }

  /**
   * Takes a slot for an automatic review of {@code repository}, waiting while as many run as may.
   * With the running limit off it returns {@link Outcome#ACQUIRED} at once and keeps no state.
   *
   * @param superseded asked before each wait; {@code true} ends the wait with {@link
   *     Outcome#SUPERSEDED}. {@link #recheckWaiters} makes the waiters of a repository ask again.
   *     It is asked while this class's lock is held, so it may take a lock of its own only if that
   *     lock is never held around a call into this class. {@link ReviewDispatcher}'s test takes its
   *     pull request's monitor, which is private to {@code PerPrState} and released before the
   *     dispatcher calls {@code acquire}, {@code release} or {@code recheckWaiters}.
   */
  public Outcome acquire(long installationId, long repositoryId, BooleanSupplier superseded) {
    return acquire(installationId, repositoryId, superseded, () -> false);
  }

  /**
   * {@link #acquire(long, long, BooleanSupplier)} for a waiter that may have other work to do while
   * it waits.
   *
   * @param stepsOut asked before each wait, after {@code superseded} and under the same rules;
   *     {@code true} ends the wait with {@link Outcome#STEPPED_OUT}. The waiter keeps its place in
   *     the queue: it still counts towards the queue limit, so a review that arrives while it is
   *     away is the one turned away, not this one when it comes back with {@link #resume}.
   */
  public Outcome acquire(
      long installationId,
      long repositoryId,
      BooleanSupplier superseded,
      BooleanSupplier stepsOut) {
    if (maxConcurrent <= 0) {
      return Outcome.ACQUIRED;
    }
    var repository = new Key(installationId, repositoryId);
    lock.lock();
    try {
      var state =
          repositories.computeIfAbsent(repository, _ -> new Repository(lock.newCondition()));
      if (state.running < maxConcurrent) {
        state.running++;
        return Outcome.ACQUIRED;
      }
      if (maxQueued > 0 && state.waiting >= maxQueued) {
        return Outcome.QUEUE_FULL;
      }
      state.waiting++;
      return awaitSlot(repository, state, superseded, stepsOut);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Goes back to waiting for a slot after {@link Outcome#STEPPED_OUT}, in the place that was kept.
   * The outcomes are those of {@link #acquire(long, long, BooleanSupplier, BooleanSupplier)},
   * except that the queue is never full for a waiter that is already in it. Only for a caller whose
   * last outcome for the repository was {@link Outcome#STEPPED_OUT}.
   */
  public Outcome resume(
      long installationId,
      long repositoryId,
      BooleanSupplier superseded,
      BooleanSupplier stepsOut) {
    var repository = new Key(installationId, repositoryId);
    lock.lock();
    try {
      return awaitSlot(repository, repositories.get(repository), superseded, stepsOut);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Gives up the place kept after {@link Outcome#STEPPED_OUT}, for a caller that will not come back
   * with {@link #resume}. Only for a caller whose last outcome for the repository was {@link
   * Outcome#STEPPED_OUT}.
   */
  public void leave(long installationId, long repositoryId) {
    var repository = new Key(installationId, repositoryId);
    lock.lock();
    try {
      leaveQueue(repository, repositories.get(repository), Outcome.SUPERSEDED);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Waits for a slot as a waiter already counted in {@code state.waiting}. Called with the lock
   * held. Every outcome but {@link Outcome#STEPPED_OUT} takes the waiter out of the count.
   */
  private Outcome awaitSlot(
      Key repository, Repository state, BooleanSupplier superseded, BooleanSupplier stepsOut) {
    try {
      while (state.running >= maxConcurrent) {
        if (superseded.getAsBoolean()) {
          return leaveQueue(repository, state, Outcome.SUPERSEDED);
        }
        if (stepsOut.getAsBoolean()) {
          // The signal this waiter may have consumed goes to the next one; the place is kept.
          state.freed.signal();
          return Outcome.STEPPED_OUT;
        }
        state.freed.await();
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return leaveQueue(repository, state, Outcome.INTERRUPTED);
    }
    if (Thread.currentThread().isInterrupted()) {
      // A shutdown can free the slot and interrupt the waiter together; the review is not run.
      return leaveQueue(repository, state, Outcome.INTERRUPTED);
    }
    state.waiting--;
    state.running++;
    return Outcome.ACQUIRED;
  }

  /** Takes a waiter out of the queue without a slot. Called with the lock held. */
  private Outcome leaveQueue(Key repository, Repository state, Outcome outcome) {
    state.waiting--;
    // The signal this waiter may have consumed goes to the next one.
    state.freed.signal();
    forgetIfIdle(repository, state);
    return outcome;
  }

  /**
   * Makes every review waiting for a slot of the repository ask its {@code superseded} test again.
   * Called when a newer request arrives for a pull request, whose review may be among them.
   */
  public void recheckWaiters(long installationId, long repositoryId) {
    if (maxConcurrent <= 0) {
      return;
    }
    lock.lock();
    try {
      var state = repositories.get(new Key(installationId, repositoryId));
      if (state != null) {
        state.freed.signalAll();
      }
    } finally {
      lock.unlock();
    }
  }

  /** Returns the slot an {@link Outcome#ACQUIRED} call took and wakes the longest waiter. */
  public void release(long installationId, long repositoryId) {
    if (maxConcurrent <= 0) {
      return;
    }
    var repository = new Key(installationId, repositoryId);
    lock.lock();
    try {
      var state = repositories.get(repository);
      if (state == null) {
        return;
      }
      state.running--;
      state.freed.signal();
      forgetIfIdle(repository, state);
    } finally {
      lock.unlock();
    }
  }

  private void forgetIfIdle(Key repository, Repository state) {
    if (state.running <= 0 && state.waiting == 0) {
      repositories.remove(repository);
    }
  }

  /** Visible for tests: automatic reviews of the repository holding a slot. */
  int running(long installationId, long repositoryId) {
    lock.lock();
    try {
      var state = repositories.get(new Key(installationId, repositoryId));
      return state == null ? 0 : state.running;
    } finally {
      lock.unlock();
    }
  }

  /** Visible for tests: automatic reviews of the repository waiting for a slot. */
  int waiting(long installationId, long repositoryId) {
    lock.lock();
    try {
      var state = repositories.get(new Key(installationId, repositoryId));
      return state == null ? 0 : state.waiting;
    } finally {
      lock.unlock();
    }
  }

  /** Visible for tests: repositories with a review running or waiting. */
  int trackedRepositories() {
    lock.lock();
    try {
      return repositories.size();
    } finally {
      lock.unlock();
    }
  }
}
