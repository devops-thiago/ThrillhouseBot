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

import jakarta.ws.rs.WebApplicationException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Swaps an installation token GitHub has stopped accepting for a freshly minted one, so a call that
 * outlived its credential can be repeated instead of discarded.
 *
 * <p>#624: an installation token is read once, at the top of a review, and every write at the end
 * of that review reuses the string. A review on {@code AI_TIMEOUT=900s} runs longer than the margin
 * the cache leaves, so the token is dead by the time the findings are ready — and the review post,
 * the check-run conclusion, the mark-as-failed and the failure comment all drew {@code 401 Bad
 * credentials} off the same corpse. {@link GitHubWriteRetry} was already backing off and repeating
 * those calls, but a repeat that re-sends the dead token can only draw the same 401: a credential
 * fault is the one class of failure where retrying without refreshing first is guaranteed useless.
 *
 * <h2>Why a 401 cannot be a duplicate post</h2>
 *
 * GitHub authenticates before it routes, so a request it answers with 401 never reached the handler
 * that would have created the comment, the review or the check-run update. The response is the
 * rejection itself, not a report about a write that happened — the same argument {@link
 * GitHubWriteRetry} makes for a throttle, and a stronger one, because 401 leaves no room for the
 * request to have been partially applied. That is what makes repeating it safe when the ambiguous
 * failures (a reset connection, a read timeout, a 5xx) deliberately are not repeated.
 *
 * <h2>Why a throttled read waits here</h2>
 *
 * #25: reads went out once, so a burst of GitHub 403 or 429 answers failed a review's file fetch,
 * its PR read or its installation lookup outright. {@link #retrying} repeats such a call a bounded
 * number of times. It honours the wait GitHub names (a {@code Retry-After} or a reset instant) when
 * that wait is at most {@value #MAX_DELAY_SECONDS} seconds, and otherwise fails at once: a primary
 * window that reopens in an hour is not waited out inside a review (CHANGELOG, "A GitHub rate limit
 * no longer holds a review open"). A named wait is served with a small jitter on top, so reviews
 * given the same one do not all come back at the same moment (#1848). Without any named wait it
 * backs off exponentially with jitter. Reads never take a {@link GitHubWritePacer} slot and never
 * hold it for others, because the secondary limit a read draws is not the content-creation limit
 * the pacer spaces.
 *
 * <h2>Why the seam is a process-wide binding</h2>
 *
 * The calls that need this are {@code default} methods on the REST-client interfaces, which have no
 * injection point — the same reason {@link GitHubWritePacer#DEFAULT} and {@link
 * GitHubLostWrites#SHARED} are process-wide. {@link GitHubAuthClient} is the only thing that can
 * mint a token, and it binds itself here when CDI constructs it; until then, and in any unit test
 * that never builds one, {@link #NONE} makes every refusal behave exactly as it did before.
 */
final class GitHubTokenRefresh {

  private static final Logger log = LoggerFactory.getLogger(GitHubTokenRefresh.class);

  /** Mints a replacement for an {@code Authorization} header GitHub has stopped accepting. */
  @FunctionalInterface
  interface Source {

    /**
     * The current header for whichever installation minted {@code deadAuthHeader}, or empty when
     * the header is not one this process issued and so cannot be traced to an installation.
     */
    Optional<String> replace(String deadAuthHeader);

    /**
     * The header to send in place of {@code authHeader} when GitHub has already rejected it and it
     * has been replaced, or empty when it has not.
     */
    default Optional<String> successorOf(String authHeader) {
      return Optional.empty();
    }
  }

  /** Nothing can be replaced — the state before {@link GitHubAuthClient} binds itself. */
  static final Source NONE = _ -> Optional.empty();

  /** The process-wide seam: one binding, shared by every GitHub call in the instance. */
  static final GitHubTokenRefresh SHARED = new GitHubTokenRefresh();

  /** Total attempts a read makes, first included: one request and at most three repeats. */
  static final int MAX_ATTEMPTS = 4;

  /**
   * Longest wait GitHub may name; a longer one fails the read at once. It is checked before the
   * jitter is added, so the wait served can pass it by less than {@link #MAX_WAIT_JITTER}.
   */
  static final long MAX_DELAY_SECONDS = 30;

  static final Duration MAX_DELAY = Duration.ofSeconds(MAX_DELAY_SECONDS);

  /** The first fallback wait; each later one doubles it. */
  static final Duration BASE_BACKOFF = Duration.ofSeconds(1);

  /** The most {@link #jittered} adds to a wait, however long it is. */
  private static final Duration MAX_WAIT_JITTER = Duration.ofSeconds(1);

  /** The jitter on a wait is at most the wait divided by this: 20 percent of it. */
  private static final int WAIT_JITTER_DIVISOR = 5;

  private final AtomicReference<Source> source = new AtomicReference<>(NONE);
  private final GitHubWriteRetry.Sleeper sleeper;
  private final Supplier<Instant> clock;
  private final LongUnaryOperator jitter;

  GitHubTokenRefresh() {
    // Sleeps the whole Duration: its milliseconds alone would end a wait for a reset early.
    this(Thread::sleep, Instant::now, jitterFrom(ThreadLocalRandom::current));
  }

  /**
   * Jitter in {@code [0, bound)} drawn from the generator {@code random} supplies at each wait, so
   * every thread backing off draws from its own {@link ThreadLocalRandom}.
   */
  static LongUnaryOperator jitterFrom(Supplier<RandomGenerator> random) {
    return bound -> random.get().nextLong(bound);
  }

  /**
   * The seam the tests run the waits through: {@code jitter} returns a value in {@code [0, bound)}
   * and the waits are recorded through {@code sleeper} rather than served.
   */
  GitHubTokenRefresh(
      GitHubWriteRetry.Sleeper sleeper, Supplier<Instant> clock, LongUnaryOperator jitter) {
    this.sleeper = sleeper;
    this.clock = clock;
    this.jitter = jitter;
  }

  /** Points this seam at whatever can mint tokens; {@code null} restores {@link #NONE}. */
  void bind(Source replacement) {
    source.set(replacement == null ? NONE : replacement);
  }

  /**
   * The header to send for a caller holding {@code auth}: its successor once GitHub has rejected
   * it, otherwise {@code auth} itself. A review reads its header once and hands the same string to
   * every later call, so without this each of them would draw its own 401 before being repeated
   * (#1431). A successor that cannot be had leaves {@code auth} to be sent and healed as before.
   */
  String current(String auth) {
    if (auth == null) {
      return null;
    }
    try {
      return source.get().successorOf(auth).orElse(auth);
    } catch (RuntimeException e) {
      log.warn("Failed to read the replacement installation token", e);
      return auth;
    }
  }

  /**
   * The header {@code auth} should be repeated with after {@code failure}, or empty when the call
   * must not be repeated: the failure was not a rejected credential, the caller carries no
   * credential at all, or nothing fresher than the one that just failed can be minted.
   *
   * <p>A replacement equal to the header that failed is refused rather than returned. That is the
   * shape a genuinely revoked installation takes — the cache is already holding the newest token
   * GitHub will issue and it is still being turned away — and repeating the call with it would only
   * spend another request to be told the same thing.
   *
   * <p>Minting is a network call of its own, so a failure inside it is swallowed: the caller is
   * already handling {@code failure}, and replacing that with a token-endpoint error would hide the
   * 401 that actually explains the loss.
   */
  Optional<String> replacementFor(String operation, String auth, WebApplicationException failure) {
    if (auth == null
        || GitHubApiError.of(failure).filter(GitHubApiError::isExpiredCredential).isEmpty()) {
      return Optional.empty();
    }
    var fresh = mint(auth);
    if (fresh.isEmpty() || fresh.get().equals(auth)) {
      log.warn(
          "GitHub rejected the credential on {} and no fresher installation token is available —"
              + " the payload is lost",
          operation);
      return Optional.empty();
    }
    log.warn(
        "GitHub rejected the credential on {} — the installation token has expired, retrying once"
            + " with a freshly minted one",
        operation);
    return fresh;
  }

  private Optional<String> mint(String auth) {
    try {
      return source.get().replace(auth);
    } catch (RuntimeException e) {
      log.warn("Failed to mint a replacement installation token", e);
      return Optional.empty();
    }
  }

  /**
   * Runs a GitHub call with {@link #current(String) the current header} for {@code auth}. When
   * GitHub rejects the credential it runs once more with a fresh one (#626), and when GitHub
   * throttles the call it repeats it after the wait {@code throttleDelay} allows (#25). The two are
   * counted apart: a swap costs no attempt, and it happens at most once.
   *
   * <p>The throttle repeat is safe for every caller routed here, the writes without a backoff loop
   * of their own included. GitHub answers a throttled request before it runs, as it does a 401, so
   * a repeat cannot duplicate what the first attempt did. {@link GitHubWriteRetry} keeps the
   * content-creation schedule and the per-review budget for the comments and reviews it owns.
   */
  <T> T retrying(String operation, String auth, Function<String, T> call) {
    var credential = current(auth);
    var swapped = false;
    var attempt = 1;
    while (true) {
      try {
        return call.apply(credential);
      } catch (WebApplicationException e) {
        var fresh = swapped ? Optional.<String>empty() : replacementFor(operation, credential, e);
        if (fresh.isPresent()) {
          credential = fresh.get();
          swapped = true;
          continue;
        }
        var delay = throttleDelay(operation, e, attempt);
        if (delay.isEmpty()) {
          throw e;
        }
        log.warn(
            "GitHub throttled {} - retrying in {}ms (attempt {} of {})",
            operation,
            delay.get().toMillis(),
            attempt + 1,
            MAX_ATTEMPTS);
        pause(e, delay.get());
        attempt++;
      }
    }
  }

  /**
   * How long to wait before repeating a throttled read, or empty when the read must fail now:
   * because GitHub did not throttle it, because its attempts are spent, or because the wait GitHub
   * named is longer than {@link #MAX_DELAY}. A wait GitHub named is never cut short, nor served
   * below {@link #BASE_BACKOFF}, so a {@code Retry-After: 0} or a reset already past does not send
   * the read straight back, and it gets {@link #jittered a jitter on top}. A reset counts as named
   * only for a spent window; a fallback is {@link #BASE_BACKOFF} doubled per attempt with up to the
   * same again added as jitter.
   *
   * <p>{@link #MAX_DELAY} is compared with the named wait, not the jittered one. Cutting the
   * jittered wait to the cap would leave none on a wait of exactly {@link #MAX_DELAY}, and the
   * reads it was named to would come back together. The review's budget is charged the whole wait.
   */
  private Optional<Duration> throttleDelay(
      String operation, WebApplicationException failure, int attempt) {
    var error = GitHubApiError.of(failure);
    if (error.isEmpty() || !error.get().isThrottled()) {
      return Optional.empty();
    }
    if (attempt >= MAX_ATTEMPTS) {
      if (log.isWarnEnabled()) {
        log.warn(
            "GitHub still throttling {} after {} attempts - the read fails. {}",
            operation,
            MAX_ATTEMPTS,
            error.get().diagnostics());
      }
      return Optional.empty();
    }
    var named = error.get().namesWhenToRetry();
    var wait = named ? namedWait(error.get(), attempt) : backoff(attempt);
    if (wait.compareTo(MAX_DELAY) > 0) {
      if (log.isWarnEnabled()) {
        log.warn(
            "GitHub asked for a {}s wait on {}, longer than the {}s a read waits - the read fails"
                + " now. {}",
            wait.toSeconds(),
            operation,
            MAX_DELAY_SECONDS,
            error.get().diagnostics());
      }
      return Optional.empty();
    }
    var delay = named ? jittered(wait, jitter) : wait;
    if (!GitHubWriteBudget.admits(operation, delay)) {
      if (log.isWarnEnabled()) {
        log.warn(
            "GitHub throttled {} after the review's rate-limit budget was spent"
                + " - the read fails. {}",
            operation,
            error.get().diagnostics());
      }
      return Optional.empty();
    }
    return Optional.of(delay);
  }

  /** The wait GitHub named, or {@link #BASE_BACKOFF} when that is longer. */
  private Duration namedWait(GitHubApiError error, int attempt) {
    var named = error.retryDelay(attempt, clock.get());
    return named.compareTo(BASE_BACKOFF) < 0 ? BASE_BACKOFF : named;
  }

  /**
   * {@code wait} with a jitter on top, below the smaller of 20 percent of it and {@link
   * #MAX_WAIT_JITTER}: for a throttle wait GitHub named (#1848), and for the wait {@link
   * GitHubIdempotentRetry} serves on a server error (#1867). A wait too short to have a jitter of a
   * millisecond, such as the zero of a {@code Retry-After: 0} on a server error, is returned as it
   * is, since the generator refuses a bound of zero.
   */
  static Duration jittered(Duration wait, LongUnaryOperator jitter) {
    var bound = Math.min(wait.toMillis() / WAIT_JITTER_DIVISOR, MAX_WAIT_JITTER.toMillis());
    return bound == 0 ? wait : wait.plusMillis(jitter.applyAsLong(bound));
  }

  private Duration backoff(int attempt) {
    var base = BASE_BACKOFF.toMillis() << (attempt - 1);
    return Duration.ofMillis(base + jitter.applyAsLong(base));
  }

  private void pause(WebApplicationException cause, Duration delay) {
    try {
      sleeper.sleep(delay);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      log.warn("Interrupted while backing off a read - the read fails");
      throw cause;
    }
  }
}
