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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.net.SocketException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #1851: a call sent on a pooled connection GitHub had already closed fails at once with {@code
 * Connection was closed} and no answer. A call that is safe to run twice is sent once more, at
 * once; a content-creating write is not, nor is a timeout or a close that came only after the call
 * had been quiet for as long as the client's own idle limit.
 */
class GitHubClosedConnectionRetryTest {

  private final List<Duration> slept = new ArrayList<>();

  /** A clock each attempt can move on, to stand for how long the attempt ran. */
  private Instant now = Instant.ofEpochSecond(1_800_000_000L);

  private final GitHubTokenRefresh credentials = new GitHubTokenRefresh();

  private final GitHubIdempotentRetry reads =
      new GitHubIdempotentRetry(slept::add, credentials, () -> now, _ -> 0L);

  private final GitHubWriteRetry writes =
      new GitHubWriteRetry(slept::add, () -> now, GitHubWritePacer.NONE, credentials);

  /** What the REST client raises when the connection closed before any answer. */
  private static ProcessingException closed() {
    return new ProcessingException(new IOException(GitHubIdempotentRetry.CONNECTION_CLOSED));
  }

  /** A call that fails with {@code failure} {@code times} times, then answers "read". */
  private static Function<String, String> failing(
      AtomicInteger calls, int times, RuntimeException failure) {
    return _ -> {
      if (calls.incrementAndGet() <= times) {
        throw failure;
      }
      return "read";
    };
  }

  @Test
  void aReadOnAConnectionGitHubClosedIsSentOnceMoreWithoutWaiting() {
    var calls = new AtomicInteger();

    var result = reads.retrying("comments of o/r #1", "auth", failing(calls, 1, closed()));

    assertEquals("read", result);
    assertEquals(2, calls.get());
    assertEquals(List.of(), slept);
  }

  /** A call made with no credential layer around it is timed from the start of its attempt. */
  @Test
  void aCallWithNoCredentialLayerIsTimedFromItsAttempt() {
    var calls = new AtomicInteger();
    var call = failing(calls, 1, closed());

    var result = reads.call("the App's own read", () -> call.apply(null));

    assertEquals("read", result);
    assertEquals(2, calls.get());
  }

  @Test
  void aReadWhoseConnectionClosesAgainIsNotSentAThirdTime() {
    var calls = new AtomicInteger();
    var failure = closed();

    var failingCall = failing(calls, 10, failure);
    var thrown =
        assertThrows(
            ProcessingException.class,
            () -> reads.retrying("comments of o/r #1", "auth", failingCall));

    assertSame(failure, thrown);
    assertEquals(2, calls.get());
  }

  /**
   * The client closes a connection quiet for its own idle limit, which ends a stalled call with the
   * same failure; a stall is not waited out twice. One millisecond short of it, the close was not
   * the client's.
   */
  @Test
  void aCloseThatCameOnlyAfterTheIdleLimitIsNotRepeated() {
    var limit = GitHubRestClientOptions.silenceLimit();
    var calls = new AtomicInteger();
    var failure = closed();

    var thrown =
        assertThrows(
            ProcessingException.class,
            () ->
                reads.retrying(
                    "comments of o/r #1",
                    "auth",
                    _ -> {
                      calls.incrementAndGet();
                      now = now.plus(limit);
                      throw failure;
                    }));

    assertSame(failure, thrown);
    assertEquals(1, calls.get());

    calls.set(0);
    var result =
        reads.retrying(
            "comments of o/r #1",
            "auth",
            _ -> {
              if (calls.incrementAndGet() == 1) {
                now = now.plus(limit.minusMillis(1));
                throw closed();
              }
              return "read";
            });
    assertEquals("read", result);
    assertEquals(2, calls.get());
  }

  /**
   * The idle limit is measured from the send: a throttle the credential layer waited out before it
   * sent the read again is not time the connection was quiet under the read.
   */
  @Test
  void aCloseRightAfterAThrottleWaitIsStillRepeated() {
    var throttleAware =
        new GitHubIdempotentRetry(
            slept::add,
            new GitHubTokenRefresh(delay -> now = now.plus(delay), () -> now, _ -> 0L),
            () -> now,
            _ -> 0L);
    var throttle =
        new WebApplicationException(
            Response.status(403)
                .header("Retry-After", "30")
                .entity("{\"message\":\"You have exceeded a secondary rate limit.\"}")
                .build());
    var calls = new AtomicInteger();

    var result =
        throttleAware.retrying(
            "comments of o/r #1",
            "auth",
            _ -> {
              var call = calls.incrementAndGet();
              if (call == 1) {
                throw throttle;
              }
              if (call == 2) {
                throw closed();
              }
              return "read";
            });

    assertEquals("read", result);
    assertEquals(3, calls.get());
  }

  static Stream<ProcessingException> otherTransportFailures() {
    return Stream.of(
        // The REST client's read timeout.
        new ProcessingException(
            "The timeout period of 30000ms has been exceeded",
            new TimeoutException("The timeout period of 30000ms has been exceeded")),
        // GitHubAppConnector's timeout and its other transport failures.
        new ProcessingException(
            "GitHub request failed: timed out", new HttpTimeoutException("request timed out")),
        new ProcessingException("GitHub request failed", new IOException("Connection reset")),
        new ProcessingException(
            "GitHub request failed", new SocketException(GitHubIdempotentRetry.CONNECTION_CLOSED)),
        // A page GitHubReviewClient never got, and an answer GitHubTokenReads could not read.
        new ProcessingException("Reviews page 2 of o/r#1 did not come"),
        new ProcessingException(
            "GitHub answer unreadable", new IllegalStateException("Connection was closed")));
  }

  @ParameterizedTest
  @MethodSource("otherTransportFailures")
  void anyOtherTransportFailureIsNotRepeated(ProcessingException failure) {
    var calls = new AtomicInteger();

    var failingCall = failing(calls, 1, failure);
    var thrown =
        assertThrows(
            ProcessingException.class,
            () -> reads.retrying("comments of o/r #1", "auth", failingCall));
    assertSame(failure, thrown);
    assertEquals(1, calls.get());

    calls.set(0);
    var edit = failing(calls, 1, failure);
    assertThrows(
        ProcessingException.class,
        () -> writes.callIdempotent("an edit of comment 5 on o/r", "auth", edit));
    assertEquals(1, calls.get());
  }

  /** A read on the webhook delivery's thread keeps its one attempt. */
  @Test
  void insideTheWebhookScopeAClosedConnectionIsNotRepeated() {
    var calls = new AtomicInteger();

    var failingCall = failing(calls, 1, closed());
    GitHubWriteBudget.withoutServerErrorWaits(
        () ->
            assertThrows(
                ProcessingException.class,
                () -> reads.retrying("labels of o/r#1", "auth", failingCall)));

    assertEquals(1, calls.get());
  }

  @Test
  void aReviewThatSpentItsBudgetDoesNotRepeatAClosedConnection() {
    var calls = new AtomicInteger();

    GitHubWriteBudget.within(
        "o/r #1",
        Duration.ofSeconds(5),
        () -> {
          // A 503's five-second wait spends the budget.
          var outage = new WebApplicationException(Response.status(503).build());
          reads.retrying("labels of o/r#1", "auth", failing(new AtomicInteger(), 1, outage));
          var failingCall = failing(calls, 1, closed());
          assertThrows(
              ProcessingException.class,
              () -> reads.retrying("comments of o/r #1", "auth", failingCall));
        });

    assertEquals(1, calls.get());
  }

  /** The repeat is an attempt: a 503 after it gets the attempts that are left. */
  @Test
  void theRepeatSharesTheAttemptsWithServerErrors() {
    var calls = new AtomicInteger();
    var outage = new WebApplicationException(Response.status(503).build());

    var thrown =
        assertThrows(
            WebApplicationException.class,
            () ->
                reads.retrying(
                    "comments of o/r #1",
                    "auth",
                    _ -> {
                      throw calls.incrementAndGet() == 1 ? closed() : outage;
                    }));

    assertSame(outage, thrown);
    assertEquals(GitHubWriteRetry.MAX_ATTEMPTS, calls.get());
    assertEquals(List.of(Duration.ofSeconds(10), Duration.ofSeconds(15)), slept);
  }

  /** After three 503s the attempts are spent, and a closed connection is the last failure. */
  @Test
  void aClosedConnectionOnTheLastAttemptIsNotRepeated() {
    var calls = new AtomicInteger();
    var failure = closed();
    var outage = new WebApplicationException(Response.status(503).build());

    var thrown =
        assertThrows(
            ProcessingException.class,
            () ->
                reads.retrying(
                    "comments of o/r #1",
                    "auth",
                    _ -> {
                      if (calls.incrementAndGet() < GitHubWriteRetry.MAX_ATTEMPTS) {
                        throw outage;
                      }
                      throw failure;
                    }));

    assertSame(failure, thrown);
    assertEquals(GitHubWriteRetry.MAX_ATTEMPTS, calls.get());
  }

  @Test
  void anIdempotentWriteOnAConnectionGitHubClosedIsSentOnceMoreWithoutWaiting() {
    var calls = new AtomicInteger();

    var result =
        writes.callIdempotent(
            "minimizing an outdated comment", "auth", failing(calls, 1, closed()));

    assertEquals("read", result);
    assertEquals(2, calls.get());
    assertEquals(List.of(), slept);
  }

  @Test
  void anIdempotentWriteWhoseConnectionClosesAgainIsNotSentAThirdTime() {
    var calls = new AtomicInteger();
    var failure = closed();

    var failingCall = failing(calls, 10, failure);
    var thrown =
        assertThrows(
            ProcessingException.class,
            () -> writes.callIdempotent("minimizing an outdated comment", "auth", failingCall));

    assertSame(failure, thrown);
    assertEquals(2, calls.get());
  }

  @Test
  void anIdempotentWriteClosedOnlyAfterTheIdleLimitIsNotRepeated() {
    var calls = new AtomicInteger();

    assertThrows(
        ProcessingException.class,
        () ->
            writes.callIdempotent(
                "minimizing an outdated comment",
                "auth",
                _ -> {
                  calls.incrementAndGet();
                  now = now.plus(GitHubRestClientOptions.silenceLimit());
                  throw closed();
                }));

    assertEquals(1, calls.get());
  }

  /** A review, a comment or a thread may have reached GitHub before the connection went. */
  @Test
  void aContentCreatingWriteOnAConnectionGitHubClosedIsNotRepeated() {
    var calls = new AtomicInteger();
    var failure = closed();

    var failingCall = failing(calls, 1, failure);
    var thrown =
        assertThrows(
            ProcessingException.class,
            () -> writes.call("posting the review on o/r #1", "auth", failingCall));

    assertSame(failure, thrown);
    assertEquals(1, calls.get());
  }
}
