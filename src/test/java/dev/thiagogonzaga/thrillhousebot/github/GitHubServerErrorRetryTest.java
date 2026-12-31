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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.LongUnaryOperator;
import java.util.logging.Level;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * #1799: a call that is safe to run twice — a read, the edit of a comment body, a mutation that
 * sets a state — is repeated when GitHub or its gateway fails it with a 502, 503, 504 or a 500 with
 * no body, within the bounds {@link GitHubWriteRetry} already keeps and the review's {@link
 * GitHubWriteBudget}. A content-creating write still is not: it may have landed.
 */
class GitHubServerErrorRetryTest {

  private static final String DEAD = "Bearer expired-token";
  private static final String FRESH = "Bearer minted-token";

  private final List<Duration> slept = new ArrayList<>();

  private final GitHubTokenRefresh credentials = new GitHubTokenRefresh();

  /** A write retry whose waiting is recorded instead of served, with no pacing. */
  private final GitHubWriteRetry writes =
      new GitHubWriteRetry(
          slept::add,
          () -> Instant.ofEpochSecond(1_800_000_000L),
          GitHubWritePacer.NONE,
          credentials);

  /** The bound of every jitter drawn by a retry {@link #readsDrawing} made. */
  private final List<Long> jitterBounds = new ArrayList<>();

  private final GitHubIdempotentRetry reads = readsDrawing(_ -> 0L);

  /** A read retry whose waiting is recorded instead of served, jittered by {@code draw}. */
  private GitHubIdempotentRetry readsDrawing(LongUnaryOperator draw) {
    return new GitHubIdempotentRetry(
        slept::add,
        credentials,
        Instant::now,
        bound -> {
          jitterBounds.add(bound);
          return draw.applyAsLong(bound);
        });
  }

  private static WebApplicationException failure(int status, String body, String... headers) {
    var builder = Response.status(status);
    for (int i = 0; i < headers.length; i += 2) {
      builder.header(headers[i], headers[i + 1]);
    }
    if (body != null) {
      builder.entity(body);
    }
    return new WebApplicationException(builder.build());
  }

  /** A call that fails with {@code failure} {@code times} times, then answers "read". */
  private static Function<String, String> failing(
      AtomicInteger calls, int times, WebApplicationException failure) {
    return _ -> {
      if (calls.incrementAndGet() <= times) {
        throw failure;
      }
      return "read";
    };
  }

  @ParameterizedTest
  @ValueSource(ints = {502, 503, 504})
  void aReadAGatewayFailsIsRepeatedAfterTheFallbackWait(int status) {
    var calls = new AtomicInteger();

    var result =
        reads.retrying("comments of o/r #1", "auth", failing(calls, 1, failure(status, null)));

    assertEquals("read", result);
    assertEquals(2, calls.get());
    assertEquals(List.of(Duration.ofSeconds(5)), slept);
  }

  /** The 500 the dev server logged on #1719 carried no body: {@code body=<unavailable>}. */
  @Test
  void aReadThatDrawsA500WithNoBodyIsRepeated() {
    var calls = new AtomicInteger();

    var result =
        reads.retrying("comments of o/r #1", "auth", failing(calls, 1, failure(500, null)));

    assertEquals("read", result);
    assertEquals(2, calls.get());
  }

  @Test
  void aReadThatDrawsA500WithABodyIsNotRepeated() {
    var calls = new AtomicInteger();
    var answer = failure(500, "{\"message\":\"Server Error\"}");

    var failingCall = failing(calls, 1, answer);
    var thrown =
        assertThrows(
            WebApplicationException.class,
            () -> reads.retrying("comments of o/r #1", "auth", failingCall));

    assertSame(answer, thrown);
    assertEquals(1, calls.get());
    assertEquals(List.of(), slept);
  }

  @ParameterizedTest
  @ValueSource(ints = {400, 403, 404, 409, 410, 422})
  void aReadRefusedWithA4xxIsNotRepeated(int status) {
    var calls = new AtomicInteger();
    var refusal = failure(status, "{\"message\":\"Not Found\"}");

    var failingCall = failing(calls, 1, refusal);
    var thrown =
        assertThrows(
            WebApplicationException.class,
            () -> reads.retrying("comments of o/r #1", "auth", failingCall));

    assertSame(refusal, thrown);
    assertEquals(1, calls.get());
    assertEquals(List.of(), slept);
  }

  @Test
  void aReadWaitsTheRetryAfterGitHubSent() {
    var calls = new AtomicInteger();

    reads.retrying(
        "comments of o/r #1", "auth", failing(calls, 1, failure(503, null, "Retry-After", "12")));

    assertEquals(List.of(Duration.ofSeconds(12)), slept);
  }

  @Test
  void aRetryAfterPastThePerAttemptCeilingIsCutToIt() {
    var calls = new AtomicInteger();

    reads.retrying(
        "comments of o/r #1", "auth", failing(calls, 1, failure(503, null, "Retry-After", "600")));

    assertEquals(List.of(GitHubWriteRetry.MAX_DELAY_PER_ATTEMPT), slept);
  }

  /** The ceiling cuts the wait before the jitter, so a wait cut to it is still jittered. */
  @ParameterizedTest(name = "Retry-After: {0} waits at most {1} ms")
  @CsvSource({"1, 1199", "4, 4799", "5, 5999", "12, 12999", "30, 30999", "600, 30999"})
  void aRetryAfterIsLengthenedByAtMostAFifthAndOneSecond(String retryAfter, long longestMillis) {
    var outage = failure(503, null, "Retry-After", retryAfter);

    readsDrawing(bound -> bound - 1)
        .retrying("comments of o/r #1", "auth", failing(new AtomicInteger(), 1, outage));

    assertEquals(List.of(Duration.ofMillis(longestMillis)), slept);
  }

  @Test
  void theFallbackWaitsAreJitteredWithinTheSameAttempts() {
    var calls = new AtomicInteger();
    var highest = readsDrawing(bound -> bound - 1);

    var failingCall = failing(calls, 10, failure(503, null));
    assertThrows(
        WebApplicationException.class,
        () -> highest.retrying("comments of o/r #1", "auth", failingCall));

    assertEquals(4, calls.get());
    assertEquals(List.of(1000L, 1000L, 1000L), jitterBounds);
    assertEquals(
        List.of(Duration.ofMillis(5999), Duration.ofMillis(10_999), Duration.ofMillis(15_999)),
        slept);
  }

  @Test
  void twoReadsTheSameOutageFailsComeBackApart() {
    var draws = List.of(150L, 900L).iterator();
    var concurrent = readsDrawing(_ -> draws.next());
    var outage = failure(502, null);

    concurrent.retrying("comments of o/r #1", "auth", failing(new AtomicInteger(), 1, outage));
    concurrent.retrying("comments of o/r #2", "auth", failing(new AtomicInteger(), 1, outage));

    assertEquals(List.of(Duration.ofMillis(5150), Duration.ofMillis(5900)), slept);
  }

  /** A fifth of nothing is nothing, and the generator production uses refuses a bound of zero. */
  @Test
  void aRetryAfterOfZeroIsServedWithNoJitter() {
    var production = readsDrawing(GitHubTokenRefresh.jitterFrom(ThreadLocalRandom::current));
    var outage = failure(503, null, "Retry-After", "0");

    var result =
        production.retrying("comments of o/r #1", "auth", failing(new AtomicInteger(), 1, outage));

    assertEquals("read", result);
    assertEquals(List.of(Duration.ZERO), slept);
    assertEquals(List.of(), jitterBounds);
  }

  @Test
  void theJitteredWaitIsTheOneLogged() {
    var outage = failure(503, null, "Retry-After", "12");

    try (var log = CapturedLog.of(GitHubIdempotentRetry.class)) {
      readsDrawing(_ -> 345L)
          .retrying("comments of o/r #1", "auth", failing(new AtomicInteger(), 1, outage));

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(
          warnings.getFirst().contains("repeating in 12345ms (attempt 2 of 4)"),
          warnings.getFirst());
    }
  }

  @Test
  void theJitteredWaitIsTheOneChargedToTheReviewsBudget() {
    var calls = new AtomicInteger();
    var highest = readsDrawing(bound -> bound - 1);
    var failingCall = failing(calls, 10, failure(503, null));

    // The waits before their jitter (5 + 10) stay under the ceiling and would admit a third.
    GitHubWriteBudget.within(
        "o/r #1",
        Duration.ofSeconds(16),
        () ->
            assertThrows(
                WebApplicationException.class,
                () -> highest.retrying("comments of o/r #1", "auth", failingCall)));

    assertEquals(3, calls.get());
    assertEquals(List.of(Duration.ofMillis(5999), Duration.ofMillis(10_999)), slept);
  }

  /** Also not the rate-limit reset: a server error says nothing about when the quota reopens. */
  @Test
  void aRateLimitResetOnAServerErrorDoesNotStretchTheWait() {
    var calls = new AtomicInteger();

    reads.retrying(
        "comments of o/r #1",
        "auth",
        failing(
            calls,
            1,
            failure(
                503, null, "x-ratelimit-remaining", "4000", "x-ratelimit-reset", "1800000900")));

    assertEquals(List.of(Duration.ofSeconds(5)), slept);
  }

  @Test
  void aReadGitHubKeepsFailingGivesUpAfterFourAttemptsWithTheLastFailure() {
    var calls = new AtomicInteger();
    var outage = failure(503, null);

    var failingCall = failing(calls, 10, outage);
    var thrown =
        assertThrows(
            WebApplicationException.class,
            () -> reads.retrying("comments of o/r #1", "auth", failingCall));

    assertSame(outage, thrown);
    assertEquals(GitHubWriteRetry.MAX_ATTEMPTS, calls.get());
    assertEquals(
        List.of(Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(15)), slept);
    var total = slept.stream().reduce(Duration.ZERO, Duration::plus);
    assertTrue(total.compareTo(GitHubWriteRetry.TOTAL_BUDGET) <= 0);
  }

  @Test
  void aReadsWaitsAreChargedToTheReviewsBudget() {
    var calls = new AtomicInteger();
    var outage = failure(503, null);
    var exhausted = new ArrayList<Optional<Duration>>();

    GitHubWriteBudget.within(
        "o/r #1",
        Duration.ofSeconds(6),
        () -> {
          var failingCall = failing(calls, 10, outage);
          assertThrows(
              WebApplicationException.class,
              () -> reads.retrying("comments of o/r #1", "auth", failingCall));
          exhausted.add(GitHubWriteBudget.exhausted());
        });

    // 5s is inside the six, the 10s that crosses it is still served, the next is refused.
    assertEquals(3, calls.get());
    assertEquals(List.of(Duration.ofSeconds(5), Duration.ofSeconds(10)), slept);
    assertEquals(List.of(Optional.of(Duration.ofSeconds(6))), exhausted);
  }

  @Test
  void aSpentBudgetStopsAThrottledWriteAfterReadsSpentIt() {
    var calls = new AtomicInteger();
    var writeCalls = new AtomicInteger();

    GitHubWriteBudget.within(
        "o/r #1",
        Duration.ofSeconds(5),
        () -> {
          reads.retrying("comments of o/r #1", "auth", failing(calls, 1, failure(503, null)));
          var failingCall =
              failing(
                  writeCalls,
                  10,
                  failure(
                      403,
                      "{\"message\":\"You have exceeded a secondary rate limit.\"}",
                      "Retry-After",
                      "1"));
          assertThrows(
              WebApplicationException.class,
              () -> writes.call("a comment on o/r #1", "auth", failingCall));
        });

    // One ledger for the round: what the read waited is what the write can no longer wait.
    assertEquals(1, writeCalls.get());
    assertEquals(List.of(Duration.ofSeconds(5)), slept);
  }

  @Test
  void insideTheWebhookScopeAReadIsOneAttemptAndNeverWaits() {
    var calls = new AtomicInteger();
    var outage = failure(503, null);

    var failingCall = failing(calls, 10, outage);
    GitHubWriteBudget.withoutServerErrorWaits(
        () ->
            assertThrows(
                WebApplicationException.class,
                () -> reads.retrying("labels of o/r#1", "auth", failingCall)));

    assertEquals(1, calls.get());
    assertEquals(List.of(), slept);
    assertEquals(List.of(), jitterBounds);
    // The scope ends with the work: the next read on this thread is repeated again.
    calls.set(0);
    assertEquals(
        "read", reads.retrying("labels of o/r#1", "auth", failing(calls, 1, failure(503, null))));
    assertEquals(2, calls.get());
  }

  @Test
  void anInnerWebhookScopeEndingLeavesTheOuterOneInForce() {
    var allowed = new ArrayList<Boolean>();

    GitHubWriteBudget.withoutServerErrorWaits(
        () -> {
          GitHubWriteBudget.withoutServerErrorWaits(
              () -> allowed.add(GitHubWriteBudget.serverErrorWaitsAllowed()));
          allowed.add(GitHubWriteBudget.serverErrorWaitsAllowed());
        });
    allowed.add(GitHubWriteBudget.serverErrorWaitsAllowed());

    assertEquals(List.of(false, false, true), allowed);
  }

  @Test
  void theWebhookScopeLeavesAThrottledWritesRepeatAlone() {
    var calls = new AtomicInteger();

    GitHubWriteBudget.withoutServerErrorWaits(
        () ->
            writes.call(
                "a reaction on o/r #1",
                "auth",
                failing(
                    calls,
                    1,
                    failure(
                        403,
                        "{\"message\":\"You have exceeded a secondary rate limit.\"}",
                        "Retry-After",
                        "2"))));

    assertEquals(2, calls.get());
    assertEquals(List.of(Duration.ofSeconds(2)), slept);
  }

  @Test
  void aReadRefreshesARejectedCredentialAndStillRidesOutA503() {
    var swapped = new AtomicBoolean();
    credentials.bind(
        new GitHubTokenRefresh.Source() {
          @Override
          public Optional<String> replace(String deadAuthHeader) {
            return Optional.of(FRESH);
          }

          @Override
          public Optional<String> successorOf(String authHeader) {
            return DEAD.equals(authHeader) && swapped.get() ? Optional.of(FRESH) : Optional.empty();
          }
        });
    var seen = new ArrayList<String>();
    var calls = new AtomicInteger();

    var result =
        reads.retrying(
            "comments of o/r #1",
            DEAD,
            credential -> {
              seen.add(credential);
              swapped.set(FRESH.equals(credential));
              return switch (calls.incrementAndGet()) {
                case 1 -> throw failure(401, "{\"message\":\"Bad credentials\"}");
                case 2 -> throw failure(503, null);
                default -> "read";
              };
            });

    assertEquals("read", result);
    assertEquals(List.of(DEAD, FRESH, FRESH), seen);
    assertEquals(List.of(Duration.ofSeconds(5)), slept);
  }

  /**
   * Throttles are the wrapped call's concern ({@link GitHubTokenRefresh#retrying}), not this one's.
   */
  @Test
  void aThrottleIsLeftToTheWrappedCall() {
    var calls = new AtomicInteger();
    var throttle = failure(429, "{\"message\":\"API rate limit exceeded\"}", "Retry-After", "3");

    var thrown =
        assertThrows(
            WebApplicationException.class,
            () ->
                reads.call(
                    "comments of o/r #1",
                    () -> {
                      calls.incrementAndGet();
                      throw throttle;
                    }));

    assertSame(throttle, thrown);
    assertEquals(1, calls.get());
    assertEquals(List.of(), slept);
  }

  @Test
  void aRetryAfterThatIsNotANumberFallsBackToTheLinearWait() {
    var calls = new AtomicInteger();

    reads.retrying(
        "comments of o/r #1",
        "auth",
        failing(calls, 1, failure(503, null, "Retry-After", "Wed, 21 Oct 2026 07:28:00 GMT")));

    assertEquals(List.of(Duration.ofSeconds(5)), slept);
  }

  @ParameterizedTest
  @ValueSource(ints = {502, 503, 504})
  void anIdempotentWriteAGatewayFailsIsRepeated(int status) {
    var calls = new AtomicInteger();

    var result =
        writes.callIdempotent(
            "an edit of comment 5 on o/r", "auth", failing(calls, 1, failure(status, null)));

    assertEquals("read", result);
    assertEquals(2, calls.get());
    assertEquals(List.of(Duration.ofSeconds(5)), slept);
  }

  @Test
  void anIdempotentWriteStillRepeatsAThrottleAndSharesItsAttemptsWithServerErrors() {
    var calls = new AtomicInteger();
    var throttle =
        failure(
            403, "{\"message\":\"You have exceeded a secondary rate limit.\"}", "Retry-After", "2");

    var thrown =
        assertThrows(
            WebApplicationException.class,
            () ->
                writes.callIdempotent(
                    "an edit of comment 5 on o/r",
                    "auth",
                    _ -> {
                      throw calls.incrementAndGet() % 2 == 1 ? throttle : failure(503, null);
                    }));

    assertEquals(GitHubWriteRetry.MAX_ATTEMPTS, calls.get());
    assertTrue(GitHubApiError.of(thrown).orElseThrow().isTransientServerError());
    assertEquals(
        List.of(Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(2)), slept);
  }

  /**
   * The wait on a server error is this call's own: GitHub is not limiting the installation, so no
   * other write is held behind it, as it is behind a throttle (#919).
   */
  @Test
  void aServerErrorWaitDoesNotHoldTheSharedPacer() {
    var paced = new ArrayList<Duration>();
    var calls = new AtomicInteger();
    var pacedRetry =
        new GitHubWriteRetry(
            slept::add,
            () -> Instant.ofEpochSecond(1_800_000_000L),
            new GitHubWritePacer(
                Duration.ofSeconds(1), Duration.ofSeconds(60), paced::add, () -> 0L),
            credentials);

    pacedRetry.callIdempotent(
        "an edit of comment 5 on o/r",
        "auth",
        failing(calls, 1, failure(503, null, "Retry-After", "20")));

    assertEquals(List.of(Duration.ofSeconds(1)), paced);
    assertEquals(List.of(Duration.ofSeconds(20)), slept);
  }

  @ParameterizedTest
  @ValueSource(ints = {500, 502, 503, 504})
  void aContentCreatingPostIsNeverRepeatedOnAServerError(int status) {
    var calls = new AtomicInteger();
    var outage = failure(status, null, "Retry-After", "0");

    var failingCall = failing(calls, 1, outage);
    var thrown =
        assertThrows(
            WebApplicationException.class,
            () -> writes.call("a comment on o/r #1", "auth", failingCall));

    // The comment may exist: a repeat could post it twice.
    assertSame(outage, thrown);
    assertEquals(1, calls.get());
    assertEquals(List.of(), slept);
  }

  @Test
  void anInterruptedServerErrorWaitStopsAndKeepsTheInterrupt() {
    var calls = new AtomicInteger();
    var interrupting =
        new GitHubIdempotentRetry(
            _ -> {
              throw new InterruptedException("shutting down");
            },
            credentials,
            Instant::now,
            _ -> 0L);
    var outage = failure(503, null);

    var failingCall = failing(calls, 10, outage);
    var thrown =
        assertThrows(
            WebApplicationException.class,
            () -> interrupting.retrying("comments of o/r #1", "auth", failingCall));

    assertSame(outage, thrown);
    assertEquals(1, calls.get());
    assertTrue(Thread.interrupted(), "interrupt status restored");
    assertFalse(Thread.currentThread().isInterrupted());
  }

  @Test
  void anInterruptedWaitOnAnIdempotentWriteStopsAndKeepsTheInterrupt() {
    var calls = new AtomicInteger();
    var interrupting =
        new GitHubWriteRetry(
            _ -> {
              throw new InterruptedException("shutting down");
            },
            Instant::now);
    var outage = failure(503, null);

    var failingCall = failing(calls, 10, outage);
    var thrown =
        assertThrows(
            WebApplicationException.class,
            () -> interrupting.callIdempotent("an edit of comment 5 on o/r", "auth", failingCall));

    assertSame(outage, thrown);
    assertEquals(1, calls.get());
    assertTrue(Thread.interrupted(), "interrupt status restored");
  }

  /**
   * The call sites, through the default methods of the REST clients and the process-wide retry.
   * {@code Retry-After: 0} keeps the wait instant; the wait itself is pinned above.
   */
  @Nested
  class CallSites {

    private static WebApplicationException outage(int status) {
      return failure(status, null, "Retry-After", "0");
    }

    @Test
    void aSummaryEditAGatewayFailedIsRepeated() {
      var client = mock(GitHubCommentClient.class);
      doCallRealMethod()
          .when(client)
          .updateComment(anyString(), anyString(), anyString(), anyString(), anyLong(), any());
      var edited = new GitHubCommentClient.CommentResponse(5L, "u");
      when(client.updateCommentOnce(
              anyString(), anyString(), anyString(), anyString(), anyLong(), any()))
          .thenThrow(outage(503))
          .thenReturn(edited);

      assertSame(
          edited,
          client.updateComment(
              "auth", "json", "o", "r", 5L, new GitHubCommentClient.CreateCommentRequest("b")));
      verify(client, times(2))
          .updateCommentOnce(anyString(), anyString(), anyString(), anyString(), anyLong(), any());
    }

    @Test
    void aCommentPostAGatewayFailedIsNotRepeated() {
      var client = mock(GitHubCommentClient.class);
      doCallRealMethod()
          .when(client)
          .createComment(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
      when(client.createCommentOnce(
              anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
          .thenThrow(outage(503));

      var request = new GitHubCommentClient.CreateCommentRequest("b");
      assertThrows(
          WebApplicationException.class,
          () -> client.createComment("auth", "json", "o", "r", 1, request));
      verify(client, times(1))
          .createCommentOnce(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void aReviewPostAGatewayFailedIsNotRepeated() {
      var client = mock(GitHubReviewClient.class);
      doCallRealMethod()
          .when(client)
          .createReview(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
      when(client.createReviewOnce(
              anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
          .thenThrow(outage(503));
      var review = new GitHubReviewClient.CreateReviewRequest("sha", "body", "COMMENT", List.of());

      assertThrows(
          WebApplicationException.class,
          () -> client.createReview("auth", "json", "o", "r", 1, review));
      verify(client, times(1))
          .createReviewOnce(anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void anInlineCommentPostAGatewayFailedIsNotRepeated() {
      var client = mock(GitHubReviewClient.class);
      doCallRealMethod()
          .when(client)
          .createPullRequestComment(
              anyString(), anyString(), anyString(), anyString(), anyInt(), any());
      when(client.createPullRequestCommentOnce(
              anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
          .thenThrow(outage(503));
      var comment =
          new GitHubReviewClient.CreatePullRequestCommentRequest(
              "sha", "body", "src/A.java", 12, "RIGHT", null, null);

      assertThrows(
          WebApplicationException.class,
          () -> client.createPullRequestComment("auth", "json", "o", "r", 1, comment));
      verify(client, times(1))
          .createPullRequestCommentOnce(
              anyString(), anyString(), anyString(), anyString(), anyInt(), any());
    }

    @Test
    void aGraphQlQueryAGatewayFailedIsRepeated() {
      var client = mock(GitHubGraphQLClient.class);
      doCallRealMethod().when(client).execute(anyString(), any());
      var answer = JsonNodeFactory.instance.objectNode();
      when(client.executeOnce(anyString(), any())).thenThrow(outage(502)).thenReturn(answer);

      assertSame(
          answer,
          client.execute("auth", new GitHubGraphQLClient.GraphQLRequest("query { viewer }", null)));
      verify(client, times(2)).executeOnce(anyString(), any());
    }

    @Test
    void theCombinedStatusAndTheCheckRunsAreReadAgainAfterAGatewayFailure() {
      var client = mock(GitHubCheckRunClient.class);
      doCallRealMethod()
          .when(client)
          .getCombinedStatus(
              anyString(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt());
      doCallRealMethod()
          .when(client)
          .getCheckRuns(
              anyString(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt());
      var status = new GitHubCheckRunClient.CombinedStatus("success", 0, List.of());
      var runs = new GitHubCheckRunClient.CheckRunsResponse(0, List.of());
      when(client.getCombinedStatusOnce(
              anyString(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt()))
          .thenThrow(outage(504))
          .thenReturn(status);
      when(client.getCheckRunsOnce(
              anyString(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt()))
          .thenThrow(outage(504))
          .thenReturn(runs);

      assertSame(status, client.getCombinedStatus("auth", "json", "o", "r", "sha", 100, 1));
      assertSame(runs, client.getCheckRuns("auth", "json", "o", "r", "sha", 100, 1));
    }
  }
}
