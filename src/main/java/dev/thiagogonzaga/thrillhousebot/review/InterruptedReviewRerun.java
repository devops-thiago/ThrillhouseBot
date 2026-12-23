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

import static jakarta.ws.rs.core.Response.Status.Family.CLIENT_ERROR;

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.config.ReviewExecutor;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions.Interrupted;
import dev.thiagogonzaga.thrillhousebot.github.GitHubApiError;
import dev.thiagogonzaga.thrillhousebot.review.ai.Throwables;
import io.quarkus.logging.Log;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.Vertx;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.spi.ObserverMethod;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Runs the reviews a restart interrupted again, once each (#1879). At startup it only sets a timer,
 * so neither the start nor readiness waits for it. The timer's first pass reads the interrupted
 * sessions, which {@code InterruptedSessionReconciler} has marked by then; each pass takes one of
 * them, so their reviews start {@link #TICK} apart and the ones of a repository then wait for its
 * slots like any other.
 *
 * <p>Only sessions that started within {@link #MAX_AGE}, and only the newest {@link
 * #MAX_PER_START}, are looked at. The rows an older version left behind for longer than that are
 * not, however many there are.
 *
 * <p>What uses the single re-run up is its session row ({@link InterruptedSessions#claim}), which
 * the review writes when it starts. A pull request that cannot be read is therefore asked about
 * again, after each of {@link #RETRY_AFTER}, and is a counted skip when that ends; its re-run is
 * not used up, and the next start asks again. GitHub refusing the read (an installation removed or
 * suspended, a repository or pull request gone) ends the matter at once.
 */
@ApplicationScoped
public class InterruptedReviewRerun {

  static final Duration TICK = Duration.ofSeconds(2);
  static final Duration MAX_AGE = Duration.ofHours(24);
  static final int MAX_PER_START = 20;

  /** How long to wait before each further attempt at a pull request that could not be read. */
  static final List<Duration> RETRY_AFTER =
      List.of(
          Duration.ofMinutes(1),
          Duration.ofMinutes(2),
          Duration.ofMinutes(5),
          Duration.ofMinutes(10),
          Duration.ofMinutes(20));

  private static final int AFTER_THE_OTHERS = ObserverMethod.DEFAULT_PRIORITY + 100;

  private final boolean enabled;
  private final InterruptedSessions sessions;
  private final InterruptedReviewCheck check;
  private final ReviewDispatcher dispatcher;
  private final ReviewSkipEmitter skipEmitter;
  private final Vertx vertx;
  private final ExecutorService executor;

  /**
   * One interrupted review that waits for GitHub, after {@code failures} failed attempts.
   *
   * @param posted {@code null} for one still to be decided about. Else what it had posted: that was
   *     decided, and only its check run is still to be concluded
   */
  private record Waiting(
      Interrupted session, InterruptedRounds.Posted posted, int failures, Instant dueAt) {}

  /** Read and changed by one pass at a time, which {@link #running} sees to. */
  private final Queue<Waiting> waiting = new ArrayDeque<>();

  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicBoolean loaded = new AtomicBoolean();
  private volatile Instant processStart = Instant.MIN;
  private volatile long timerId = -1;

  @Inject
  public InterruptedReviewRerun(
      ThrillhouseConfig config,
      InterruptedSessions sessions,
      InterruptedReviewCheck check,
      ReviewDispatcher dispatcher,
      ReviewSkipEmitter skipEmitter,
      Vertx vertx,
      @ReviewExecutor ExecutorService executor) {
    this.enabled = config.review().rerunInterrupted().enabled();
    this.sessions = sessions;
    this.check = check;
    this.dispatcher = dispatcher;
    this.skipEmitter = skipEmitter;
    this.vertx = vertx;
    this.executor = executor;
  }

  /** After the other observers, so the sessions left in progress are marked when a pass looks. */
  void onStart(@Observes @Priority(AFTER_THE_OTHERS) StartupEvent event) {
    if (!enabled) {
      return;
    }
    // GitHub gives a check run's start in whole seconds.
    processStart = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    timerId = vertx.setPeriodic(TICK.toMillis(), id -> schedule());
  }

  void onStop(@Observes ShutdownEvent event) {
    stopTimer();
  }

  private void stopTimer() {
    if (timerId >= 0) {
      vertx.cancelTimer(timerId);
    }
  }

  /** Runs one pass off the event loop; skipped while one runs. */
  void schedule() {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    try {
      executor.execute(
          () -> {
            try {
              pass(Instant.now());
            } finally {
              running.set(false);
            }
          });
    } catch (RuntimeException e) {
      // The executor refuses work while it shuts down; the next start looks at the rest.
      running.set(false);
      Log.debugf("Could not look at the interrupted reviews: %s", LogSafe.oneLine(e.toString()));
    }
  }

  /**
   * Looks at the first interrupted review that is due, after reading them on the first pass, and
   * stops the timer when none is left. Visible for tests.
   */
  void pass(Instant now) {
    if (loaded.compareAndSet(false, true)) {
      load(now);
    }
    var due = waiting.stream().filter(next -> !next.dueAt().isAfter(now)).findFirst();
    if (due.isPresent()) {
      waiting.remove(due.get());
      look(due.get(), now);
    }
    if (waiting.isEmpty()) {
      stopTimer();
    }
  }

  private void load(Instant now) {
    List<Interrupted> found;
    try {
      // One more than is looked at, which tells that some were left out.
      found = sessions.since(now.minus(MAX_AGE), MAX_PER_START + 1);
    } catch (RuntimeException e) {
      Log.warnf(e, "Could not read the interrupted reviews; none is run again on this start");
      return;
    }
    found.stream()
        .limit(MAX_PER_START)
        .forEach(session -> waiting.add(new Waiting(session, null, 0, now)));
    if (!found.isEmpty()) {
      Log.infof(
          "Looking at %d review(s) a restart interrupted, to run again once each%s",
          waiting.size(),
          found.size() > MAX_PER_START
              ? "; older ones are left out, and a push or a /review reviews those pull requests"
              : "");
    }
  }

  private void look(Waiting next, Instant now) {
    var session = next.session();
    var restart =
        new LeftOverCheckRuns.Restart(
            processStart,
            waiting.stream()
                .map(other -> other.session().publicId())
                .collect(Collectors.toUnmodifiableSet()));
    try {
      if (next.posted() != null) {
        if (!check.conclude(session, next.posted(), restart)) {
          tryAgain(next, next.posted(), now);
        }
        return;
      }
      var decision = check.decide(session, restart);
      decision.rerun().ifPresent(this::dispatch);
      decision
          .toConclude()
          .ifPresent(posted -> tryAgain(new Waiting(session, posted, 0, now), posted, now));
    } catch (RuntimeException e) {
      Log.warnf(
          "Could not look at the interrupted review of %s #%d: %s",
          session.repository(), session.prNumber(), LogSafe.oneLine(e.toString()));
      if ((refused(e) || !tryAgain(next, next.posted(), now)) && next.posted() == null) {
        giveUp(session, e);
      }
    }
  }

  /**
   * Makes {@code next} wait for its next attempt, with only its check run left to conclude when
   * {@code posted} is there.
   *
   * @return {@code false} when it has none left
   */
  private boolean tryAgain(Waiting next, InterruptedRounds.Posted posted, Instant now) {
    var session = next.session();
    if (next.failures() >= RETRY_AFTER.size()) {
      Log.warnf(
          "Not asking GitHub again about the interrupted review of %s #%d on this start",
          session.repository(), session.prNumber());
      return false;
    }
    var wait = RETRY_AFTER.get(next.failures());
    waiting.add(new Waiting(session, posted, next.failures() + 1, now.plus(wait)));
    Log.infof(
        "Asking GitHub again about the interrupted review of %s #%d in %ds",
        session.repository(), session.prNumber(), wait.toSeconds());
    return true;
  }

  private void dispatch(ReviewOrchestrator.ReviewRequest request) {
    var queued = dispatcher.dispatchRerun(request);
    Log.infof(
        "Running the interrupted review of %s/%s #%d again: %s",
        request.owner(),
        request.repo(),
        request.prNumber(),
        queued
            ? "queued"
            : "not now, a review of the pull request is queued or running, or the bot is"
                + " stopping");
  }

  private void giveUp(Interrupted session, RuntimeException e) {
    skipEmitter.recordSkip(
        ReviewSkipReason.INTERRUPTED_NOT_RERUN,
        session.scope().installationId(),
        session.owner(),
        session.repo(),
        session.prNumber(),
        "the pull request could not be read after a restart interrupted its review (a push or a"
            + " /review reviews it): "
            + LogSafe.oneLine(e.toString()));
  }

  /** Whether GitHub answered and refused, which another attempt would not change. */
  static boolean refused(RuntimeException e) {
    return Throwables.findCause(e, WebApplicationException.class)
        .filter(failure -> failure.getResponse().getStatusInfo().getFamily() == CLIENT_ERROR)
        .flatMap(GitHubApiError::of)
        .filter(error -> !error.isThrottled())
        .isPresent();
  }
}
