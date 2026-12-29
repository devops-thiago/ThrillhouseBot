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

import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Repeats a GitHub call that is safe to run twice when GitHub, or the gateway in front of it, fails
 * it with a 502, 503, 504 or a 500 with no body ({@link GitHubApiError#isTransientServerError()},
 * #1799).
 *
 * <p>On #1719 GitHub answered 5xx for about 35 seconds. The read that finds the summary comment
 * drew one 503, the round gave the summary up, and the pull request merged with a summary of the
 * head before. Labels, the head re-read, check runs, the combined status, branch rules and the
 * GraphQL thread queries failed the same way, each on its first attempt.
 *
 * <h2>Which calls</h2>
 *
 * A 5xx does not say the call did not run, so a content-creating POST (a review, a comment, an
 * inline comment, a check run, a reaction) is never repeated on one: a repeat could post it twice
 * (see {@link GitHubWriteRetry}). This is opt-in per call site for the calls that cannot: the GET
 * default methods of the REST clients and the {@link GitHubTokenReads} reads a review makes, which
 * wrap their {@link GitHubTokenRefresh#retrying} call in {@link #retrying}; {@link
 * GitHubGraphQLClient#execute}, whose callers send queries and {@code resolveReviewThread}; and,
 * through {@link GitHubWriteRetry#callIdempotent}, which asks {@link #serverErrorDelay} inside its
 * own loop, the edit of a comment body and the {@code minimizeComment} mutation. A mutation sets a
 * state: a repeat after a first attempt that landed sets the same state again and creates nothing.
 *
 * <h2>What it does not do</h2>
 *
 * Throttles are not this class's concern: a 403 or 429 is left to whatever the wrapped call does
 * with it ({@link GitHubTokenRefresh#retrying}, or {@link GitHubWriteRetry}), and so is a rejected
 * credential. Nor is a timeout repeated: it surfaces as a {@code ProcessingException}, and a call
 * that stalled for the whole request timeout once would hold the review that long again. A 4xx is
 * never repeated here.
 *
 * <h2>A connection GitHub closed</h2>
 *
 * The REST client keeps a connection open between calls, and GitHub may close it while it waits in
 * the pool. The next call sent on it fails at once with {@code Connection was closed} and no answer
 * (#1851). Such a call is sent once more, at once, on a fresh connection ({@link
 * #closedConnectionRepeat}), for the calls above and nowhere else: a content-creating write may
 * have reached GitHub before the connection went. The repeat is an attempt like any other and needs
 * the review's budget open, though it waits for nothing. A close that came only after the send had
 * been quiet for {@link GitHubRestClientOptions#silenceLimit()} may be the client's own, ending a
 * stall, and is not repeated.
 *
 * <h2>Bounds</h2>
 *
 * The bounds are {@link GitHubWriteRetry}'s: {@value GitHubWriteRetry#MAX_ATTEMPTS} attempts, and a
 * wait cut to {@link GitHubWriteRetry#MAX_DELAY_PER_ATTEMPT} however long a {@code Retry-After}
 * asks for (5, 10 and 15 seconds when it names none). Every wait is charged to the review's {@link
 * GitHubWriteBudget} when one is open on the thread, and none is served inside {@link
 * GitHubWriteBudget#withoutServerErrorWaits}. A wait is the call's own: it is never handed to
 * {@link GitHubWritePacer#holdFor}, which would stall every installation's writes over one flaky
 * GET.
 *
 * <h2>Jitter</h2>
 *
 * A wait of {@link #retrying} or {@link #call} gets {@link GitHubTokenRefresh#jittered a jitter on
 * top}, so reviews the same outage failed do not all repeat at once (#1867). It is never shorter
 * than the wait above. The cut comes first: cutting the jittered wait would leave none on a wait of
 * exactly the ceiling. One wait can therefore pass {@link GitHubWriteRetry#MAX_DELAY_PER_ATTEMPT}
 * by less than one second, and the waits of one call {@link GitHubWriteRetry#TOTAL_BUDGET} by less
 * than three. {@link GitHubWriteRetry#callIdempotent} adds no jitter: it takes a {@link
 * GitHubWritePacer} slot again before each repeat, which already spaces the writes of one process,
 * and {@link GitHubWriteRetry#TOTAL_BUDGET}, which the longest wait for a slot is sized by, stays
 * exact for writes.
 */
final class GitHubIdempotentRetry {

  private static final Logger log = LoggerFactory.getLogger(GitHubIdempotentRetry.class);

  /** The wait between attempts when GitHub names none: this, times the attempt just made. */
  static final Duration FALLBACK_DELAY = Duration.ofSeconds(5);

  /**
   * The message of the failure a call gets when its connection closed before any answer: Vert.x's
   * {@code HttpClosedException}, which the REST client hands back as the message of an {@link
   * IOException} inside a {@link ProcessingException}.
   */
  static final String CONNECTION_CLOSED = "Connection was closed";

  /** The instance production uses: real sleeping, the process-wide credential seam. */
  static final GitHubIdempotentRetry DEFAULT =
      new GitHubIdempotentRetry(
          Thread::sleep,
          GitHubTokenRefresh.SHARED,
          Instant::now,
          GitHubTokenRefresh.jitterFrom(ThreadLocalRandom::current));

  private final GitHubWriteRetry.Sleeper sleeper;
  private final GitHubTokenRefresh credentials;
  private final Supplier<Instant> clock;
  private final LongUnaryOperator jitter;

  /**
   * A retry over {@code credentials}, waiting through {@code sleeper} and timing each attempt by
   * {@code clock}; the seam the tests use. {@code jitter} returns a value in {@code [0, bound)}.
   */
  GitHubIdempotentRetry(
      GitHubWriteRetry.Sleeper sleeper,
      GitHubTokenRefresh credentials,
      Supplier<Instant> clock,
      LongUnaryOperator jitter) {
    this.sleeper = sleeper;
    this.credentials = credentials;
    this.clock = clock;
    this.jitter = jitter;
  }

  /**
   * {@link GitHubTokenRefresh#retrying}, repeated on a transient server error. Returns the call's
   * own result; rethrows the last failure unchanged.
   *
   * @param operation what is being read, for the log — never credentials or content
   */
  <T> T retrying(String operation, String auth, Function<String, T> call) {
    // When the last send began: a throttle wait or a credential swap before it is not the
    // connection's quiet time.
    var sent = new AtomicReference<>(Instant.MIN);
    return call(
        operation,
        () ->
            credentials.retrying(
                operation,
                auth,
                credential -> {
                  sent.set(clock.get());
                  return call.apply(credential);
                }),
        sent::get);
  }

  /**
   * Runs {@code attempt}, repeating it on a transient server error, or once on a connection GitHub
   * closed, within the bounds above.
   */
  <T> T call(String operation, Supplier<T> attempt) {
    return call(operation, attempt, () -> Instant.MIN);
  }

  /** The same, timing a closed connection from {@code lastSend} when it falls in the attempt. */
  private <T> T call(String operation, Supplier<T> attempt, Supplier<Instant> lastSend) {
    var attempts = 1;
    var mayReconnect = true;
    while (true) {
      var started = clock.get();
      try {
        return attempt.get();
      } catch (ProcessingException e) {
        var send = lastSend.get();
        var took = Duration.between(send.isAfter(started) ? send : started, clock.get());
        if (!mayReconnect || !closedConnectionRepeat(operation, e, took, attempts)) {
          throw e;
        }
        mayReconnect = false;
        attempts++;
      } catch (WebApplicationException e) {
        var delay =
            serverErrorDelay(
                    operation, e, attempts, wait -> GitHubTokenRefresh.jittered(wait, jitter))
                .orElseThrow(() -> e);
        try {
          sleeper.sleep(delay);
        } catch (InterruptedException _) {
          Thread.currentThread().interrupt();
          log.warn("Interrupted while waiting to repeat {}", operation);
          throw e;
        }
        attempts++;
      }
    }
  }

  /**
   * How long to wait before repeating {@code failure}, or empty when it must not be repeated: it is
   * not a transient server error, the calling thread must not wait ({@link
   * GitHubWriteBudget#withoutServerErrorWaits}), the attempts are spent, or the review's budget is.
   * The wait is GitHub's {@code Retry-After} in seconds, or the fallback, cut to {@link
   * GitHubWriteRetry#MAX_DELAY_PER_ATTEMPT} and then handed to {@code spread}. The rate-limit reset
   * is not read: it describes the quota, which a server error says nothing about.
   *
   * @param spread turns the wait into the one to serve, which is the one charged to the review's
   *     budget and logged: a jitter on top for a read, the wait itself for a paced write
   */
  static Optional<Duration> serverErrorDelay(
      String operation,
      WebApplicationException failure,
      int attempt,
      UnaryOperator<Duration> spread) {
    var error = GitHubApiError.of(failure).filter(GitHubApiError::isTransientServerError);
    if (error.isEmpty() || !GitHubWriteBudget.serverErrorWaitsAllowed()) {
      return Optional.empty();
    }
    // A server error's body is a gateway's short page, and it is read once per failure anyway.
    var diagnostics = error.get().diagnostics();
    if (attempt >= GitHubWriteRetry.MAX_ATTEMPTS) {
      log.warn(
          "GitHub still failing {} after {} attempts — not repeated again. {}",
          operation,
          GitHubWriteRetry.MAX_ATTEMPTS,
          diagnostics);
      return Optional.empty();
    }
    var wait = retryAfter(failure).orElseGet(() -> FALLBACK_DELAY.multipliedBy(attempt));
    if (wait.compareTo(GitHubWriteRetry.MAX_DELAY_PER_ATTEMPT) > 0) {
      wait = GitHubWriteRetry.MAX_DELAY_PER_ATTEMPT;
    }
    var delay = spread.apply(wait);
    if (!GitHubWriteBudget.admits(operation, delay)) {
      log.warn(
          "GitHub failed {} after the review's retry budget was spent — not repeated. {}",
          operation,
          diagnostics);
      return Optional.empty();
    }
    log.warn(
        "GitHub failed {} with a server error — repeating in {}ms (attempt {} of {}). {}",
        operation,
        delay.toMillis(),
        attempt + 1,
        GitHubWriteRetry.MAX_ATTEMPTS,
        diagnostics);
    return Optional.of(delay);
  }

  /**
   * Whether to send {@code failure}'s call once more, at once, on a fresh connection: GitHub closed
   * the connection before any answer, sooner than {@link GitHubRestClientOptions#silenceLimit()}
   * after the request was sent (after the attempt began when no send time is known), the calling
   * thread may repeat a call ({@link GitHubWriteBudget#withoutServerErrorWaits}), and neither the
   * attempts nor the review's budget are spent. The caller repeats it at most once per call.
   *
   * @param took how long the failed request ran from its send, or from the attempt's start when no
   *     send time is known
   */
  static boolean closedConnectionRepeat(
      String operation, ProcessingException failure, Duration took, int attempt) {
    if (!closedBeforeAnswer(failure)
        || took.compareTo(GitHubRestClientOptions.silenceLimit()) >= 0
        || !GitHubWriteBudget.serverErrorWaitsAllowed()
        || attempt >= GitHubWriteRetry.MAX_ATTEMPTS
        || !GitHubWriteBudget.admits(operation, Duration.ZERO)) {
      return false;
    }
    log.warn(
        "GitHub closed the connection {} was sent on before answering — sending it again on a"
            + " fresh connection (attempt {} of {})",
        operation,
        attempt + 1,
        GitHubWriteRetry.MAX_ATTEMPTS);
    return true;
  }

  /** The failure the REST client raises when the connection closed before any answer came. */
  private static boolean closedBeforeAnswer(ProcessingException failure) {
    var cause = failure.getCause();
    return cause != null
        && cause.getClass() == IOException.class
        && CONNECTION_CLOSED.equals(cause.getMessage());
  }

  /** The whole seconds {@code Retry-After} names, never negative; empty when it names none. */
  private static Optional<Duration> retryAfter(WebApplicationException failure) {
    var header = failure.getResponse().getHeaderString("Retry-After");
    if (header == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(Duration.ofSeconds(Math.max(0L, Long.parseLong(header.trim()))));
    } catch (NumberFormatException _) {
      // An HTTP-date or anything else is treated as "unspecified", as GitHubApiError does.
      return Optional.empty();
    }
  }
}
