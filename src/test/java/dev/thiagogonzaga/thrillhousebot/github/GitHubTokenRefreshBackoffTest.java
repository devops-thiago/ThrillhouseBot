package dev.thiagogonzaga.thrillhousebot.github;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongUnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Covers the throttle repeat that {@link GitHubTokenRefresh#retrying} makes for reads (#25). The
 * bounds are written out as literals, so the tests pin them rather than restate the constants: four
 * attempts, a 30-second ceiling on the wait GitHub names, a jitter on top of it of at most a fifth
 * of the wait and one second (#1848), and a one-second first fallback that doubles.
 */
class GitHubTokenRefreshBackoffTest {

  private static final Instant NOW = Instant.ofEpochSecond(1_800_000_000L);
  private static final String DEAD = "Bearer expired-token";
  private static final String FRESH = "Bearer minted-token";
  private static final String SECONDARY_LIMIT_BODY =
      "{\"message\":\"You have exceeded a secondary rate limit.\"}";

  private final List<Duration> slept = new ArrayList<>();
  private final List<Long> jitterBounds = new ArrayList<>();
  private final List<String> credentials = new ArrayList<>();
  private final GitHubTokenRefresh refresh = refreshDrawing(_ -> 0L);

  /** A seam that records its waits and the bound of each jitter {@code draw} answers. */
  private GitHubTokenRefresh refreshDrawing(LongUnaryOperator draw) {
    return new GitHubTokenRefresh(
        slept::add,
        () -> NOW,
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
    return new WebApplicationException(builder.entity(body).build());
  }

  private static WebApplicationException throttled(String... headers) {
    return failure(403, SECONDARY_LIMIT_BODY, headers);
  }

  private String read(String operation, String auth, Attempt attempt) {
    return refresh.retrying(
        operation,
        auth,
        credential -> {
          credentials.add(credential);
          return attempt.run();
        });
  }

  @FunctionalInterface
  private interface Attempt {
    String run();
  }

  @Test
  void aReadThatSucceedsIsNotRepeatedAndNeverWaits() {
    var calls = new AtomicInteger();

    var result = read("a PR read", DEAD, () -> "read " + calls.incrementAndGet());

    assertEquals("read 1", result);
    assertEquals(1, calls.get());
    assertEquals(List.of(), slept);
  }

  @Test
  void aRefusalThatIsNotAThrottleFailsAtOnce() {
    var calls = new AtomicInteger();
    var refusal = failure(403, "{\"message\":\"Resource not accessible by integration\"}");

    var thrown =
        assertThrows(
            WebApplicationException.class,
            () ->
                read(
                    "a PR read",
                    DEAD,
                    () -> {
                      calls.incrementAndGet();
                      throw refusal;
                    }));

    assertSame(refusal, thrown);
    assertEquals(1, calls.get());
    assertEquals(List.of(), slept);
  }

  @Test
  void aThrottledReadIsRepeatedAfterTheWaitGitHubNamed() {
    var calls = new AtomicInteger();

    var result =
        read(
            "a PR read",
            DEAD,
            () -> {
              if (calls.incrementAndGet() == 1) {
                throw throttled("Retry-After", "12");
              }
              return "read";
            });

    assertEquals("read", result);
    assertEquals(2, calls.get());
    assertEquals(List.of(Duration.ofSeconds(12)), slept);
    assertEquals(List.of(1000L), jitterBounds);
  }

  @Test
  void aPrimaryLimitTooFarOffToWaitForFailsAtOnce() {
    var calls = new AtomicInteger();
    var limited =
        failure(
            429,
            "{\"message\":\"API rate limit exceeded\"}",
            "x-ratelimit-remaining",
            "0",
            "x-ratelimit-reset",
            Long.toString(NOW.plusSeconds(3600).getEpochSecond()));

    var thrown =
        assertThrows(
            WebApplicationException.class,
            () ->
                read(
                    "a PR read",
                    DEAD,
                    () -> {
                      calls.incrementAndGet();
                      throw limited;
                    }));

    assertSame(limited, thrown);
    assertEquals(1, calls.get());
    assertEquals(List.of(), slept);
  }

  @Test
  void aRetryAfterLongerThanTheCeilingFailsAtOnce() {
    var calls = new AtomicInteger();
    var limited = throttled("Retry-After", "31");

    assertThrows(
        WebApplicationException.class,
        () ->
            read(
                "a PR read",
                DEAD,
                () -> {
                  calls.incrementAndGet();
                  throw limited;
                }));

    assertEquals(1, calls.get());
    assertEquals(List.of(), jitterBounds);
    assertEquals(List.of(), slept);
  }

  @Test
  void aResetInstantWithinTheCeilingIsWaitedFor() {
    var calls = new AtomicInteger();

    var result =
        read(
            "a PR read",
            DEAD,
            () -> {
              if (calls.incrementAndGet() == 1) {
                throw failure(
                    403,
                    "{\"message\":\"API rate limit exceeded\"}",
                    "x-ratelimit-remaining",
                    "0",
                    "x-ratelimit-reset",
                    Long.toString(NOW.plusSeconds(10).getEpochSecond()));
              }
              return "read";
            });

    assertEquals("read", result);
    assertEquals(List.of(Duration.ofSeconds(10)), slept);
  }

  private List<Duration> waitsBeforeTheRepeatOf(WebApplicationException refusal) {
    return waitsBeforeTheRepeatOf(refresh, refusal);
  }

  private List<Duration> waitsBeforeTheRepeatOf(
      GitHubTokenRefresh waiting, WebApplicationException refusal) {
    var calls = new AtomicInteger();
    waiting.retrying(
        "a PR read",
        DEAD,
        _ -> {
          if (calls.incrementAndGet() == 1) {
            throw refusal;
          }
          return "read";
        });
    return slept;
  }

  @Test
  void aResetOfAWindowWithCallsToSpareIsNotWaitedFor() {
    var refusal =
        throttled(
            "x-ratelimit-remaining",
            "4771",
            "x-ratelimit-reset",
            Long.toString(NOW.plusSeconds(20).getEpochSecond()));

    assertEquals(List.of(Duration.ofSeconds(1)), waitsBeforeTheRepeatOf(refusal));
  }

  @Test
  void aPastResetOfAWindowWithCallsToSpareWaitsTheBackoff() {
    var refusal =
        throttled(
            "x-ratelimit-remaining",
            "12",
            "x-ratelimit-reset",
            Long.toString(NOW.minusSeconds(30).getEpochSecond()));

    assertEquals(List.of(Duration.ofSeconds(1)), waitsBeforeTheRepeatOf(refusal));
  }

  @Test
  void aSpentWindowWhoseResetHasPassedStillWaitsTheFloor() {
    var refusal =
        failure(
            403,
            "{\"message\":\"API rate limit exceeded\"}",
            "x-ratelimit-remaining",
            "0",
            "x-ratelimit-reset",
            Long.toString(NOW.minusSeconds(5).getEpochSecond()));

    assertEquals(List.of(Duration.ofSeconds(1)), waitsBeforeTheRepeatOf(refusal));
  }

  @Test
  void aSpentWindowThatNamesNoResetWaitsTheBackoff() {
    var refusal = throttled("x-ratelimit-remaining", "0");

    assertEquals(List.of(Duration.ofSeconds(1)), waitsBeforeTheRepeatOf(refusal));
  }

  @Test
  void aRetryAfterOfZeroStillWaitsTheFloor() {
    assertEquals(
        List.of(Duration.ofSeconds(1)), waitsBeforeTheRepeatOf(throttled("Retry-After", "0")));
  }

  @ParameterizedTest(name = "Retry-After: {0} waits at most {1} ms")
  @CsvSource({
    "0, 1199",
    "1, 1199",
    "2, 2399",
    "4, 4799",
    "5, 5999",
    "12, 12999",
    "29, 29999",
    "30, 30999"
  })
  void aNamedWaitIsLengthenedByAtMostAFifthAndOneSecond(String retryAfter, long longestMillis) {
    var highest = refreshDrawing(bound -> bound - 1);

    assertEquals(
        List.of(Duration.ofMillis(longestMillis)),
        waitsBeforeTheRepeatOf(highest, throttled("Retry-After", retryAfter)));
  }

  @ParameterizedTest(name = "Retry-After: {0} waits no less")
  @ValueSource(longs = {1, 2, 29, 30})
  void aNamedWaitIsNeverServedShort(long retryAfter) {
    assertEquals(
        List.of(Duration.ofSeconds(retryAfter)),
        waitsBeforeTheRepeatOf(throttled("Retry-After", Long.toString(retryAfter))));
    assertEquals(1, jitterBounds.size(), "the wait was jittered, by a draw of zero");
  }

  @Test
  void twoReadsGivenTheSameRetryAfterComeBackApart() {
    var draws = List.of(150L, 900L).iterator();
    var concurrent = refreshDrawing(_ -> draws.next());

    waitsBeforeTheRepeatOf(concurrent, throttled("Retry-After", "12"));
    waitsBeforeTheRepeatOf(concurrent, throttled("Retry-After", "12"));

    assertEquals(List.of(Duration.ofMillis(12_150), Duration.ofMillis(12_900)), slept);
  }

  @Test
  void theResetOfASpentWindowIsJitteredToo() {
    var refusal =
        failure(
            403,
            "{\"message\":\"API rate limit exceeded\"}",
            "x-ratelimit-remaining",
            "0",
            "x-ratelimit-reset",
            Long.toString(NOW.plusSeconds(3).getEpochSecond()));

    assertEquals(
        List.of(Duration.ofMillis(3599)),
        waitsBeforeTheRepeatOf(refreshDrawing(bound -> bound - 1), refusal));
  }

  @Test
  void theJitteredWaitIsTheOneLogged() {
    try (var log = CapturedLog.of(GitHubTokenRefresh.class)) {
      waitsBeforeTheRepeatOf(refreshDrawing(_ -> 345L), throttled("Retry-After", "12"));

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(
          warnings.getFirst().contains("retrying in 12345ms (attempt 2 of 4)"),
          warnings.getFirst());
    }
  }

  @Test
  void theJitteredWaitIsTheOneChargedToTheReviewsBudget() {
    var refusal = throttled("Retry-After", "3");
    var highest = refreshDrawing(bound -> bound - 1);
    var calls = new AtomicInteger();

    // The named seconds alone (3 + 3) stay under the ceiling and would admit a third wait.
    GitHubWriteBudget.within(
        "a review",
        Duration.ofSeconds(7),
        () ->
            assertThrows(
                WebApplicationException.class,
                () ->
                    highest.retrying(
                        "a PR read",
                        DEAD,
                        _ -> {
                          calls.incrementAndGet();
                          throw refusal;
                        })));

    assertEquals(3, calls.get());
    assertEquals(List.of(Duration.ofMillis(3599), Duration.ofMillis(3599)), slept);
  }

  @Test
  void aThrottleThatNamesNoWaitBacksOffExponentiallyAndThenFails() {
    var calls = new AtomicInteger();
    var refusal = throttled();

    var thrown =
        assertThrows(
            WebApplicationException.class,
            () ->
                read(
                    "a PR read",
                    DEAD,
                    () -> {
                      calls.incrementAndGet();
                      throw refusal;
                    }));

    assertSame(refusal, thrown);
    assertEquals(4, calls.get());
    assertEquals(
        List.of(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4)), slept);
    assertEquals(List.of(1000L, 2000L, 4000L), jitterBounds);
  }

  @Test
  void jitterOnlyLengthensTheFallbackWithinItsDoubledBound() {
    var calls = new AtomicInteger();
    var jittered = refreshDrawing(bound -> bound - 1);

    assertThrows(
        WebApplicationException.class,
        () ->
            jittered.retrying(
                "a PR read",
                DEAD,
                credential -> {
                  calls.incrementAndGet();
                  throw throttled();
                }));

    assertEquals(4, calls.get());
    assertEquals(
        List.of(Duration.ofMillis(1999), Duration.ofMillis(3999), Duration.ofMillis(7999)), slept);
  }

  @Test
  void aReadThrottledPastTheReviewsBudgetIsNotRepeatedAgain() {
    var calls = new AtomicInteger();
    var refusal = throttled("Retry-After", "3");
    var thrown = new AtomicReference<WebApplicationException>();

    GitHubWriteBudget.within(
        "a review",
        Duration.ofSeconds(5),
        () ->
            thrown.set(
                assertThrows(
                    WebApplicationException.class,
                    () ->
                        refresh.retrying(
                            "a PR read",
                            DEAD,
                            credential -> {
                              calls.incrementAndGet();
                              throw refusal;
                            }))));

    assertSame(refusal, thrown.get());
    assertEquals(3, calls.get());
    assertEquals(List.of(Duration.ofSeconds(3), Duration.ofSeconds(3)), slept);
  }

  @Test
  void aWaitInterruptedWhileBackingOffFailsWithTheRefusalAndKeepsTheInterrupt() {
    var calls = new AtomicInteger();
    var refusal = throttled("Retry-After", "5");
    var interrupted =
        new GitHubTokenRefresh(
            _ -> {
              throw new InterruptedException();
            },
            () -> NOW,
            bound -> 0L);

    var thrown =
        assertThrows(
            WebApplicationException.class,
            () ->
                interrupted.retrying(
                    "a PR read",
                    DEAD,
                    credential -> {
                      calls.incrementAndGet();
                      throw refusal;
                    }));

    assertSame(refusal, thrown);
    assertEquals(1, calls.get());
    assertTrue(Thread.interrupted());
  }

  @Test
  void aRejectedCredentialIsSwappedOnceAndThenAThrottleIsWaitedOut() {
    refresh.bind(_ -> Optional.of(FRESH));
    var calls = new AtomicInteger();

    var result =
        read(
            "a PR read",
            DEAD,
            () -> {
              if (calls.incrementAndGet() == 1) {
                throw failure(401, "{\"message\":\"Bad credentials\"}");
              }
              if (calls.get() == 2) {
                throw throttled("Retry-After", "2");
              }
              return "read";
            });

    assertEquals("read", result);
    assertEquals(List.of(DEAD, FRESH, FRESH), credentials);
    assertEquals(List.of(Duration.ofSeconds(2)), slept);
  }

  @Test
  void aSecondRejectionAfterTheSwapIsFinalAndNotSwappedAgain() {
    refresh.bind(_ -> Optional.of(FRESH));
    var rejection = failure(401, "{\"message\":\"Bad credentials\"}");

    var thrown =
        assertThrows(
            WebApplicationException.class,
            () ->
                read(
                    "a PR read",
                    DEAD,
                    () -> {
                      throw rejection;
                    }));

    assertSame(rejection, thrown);
    assertEquals(List.of(DEAD, FRESH), credentials);
    assertEquals(List.of(), slept);
  }

  @Test
  void aFailureThatCarriesNoResponseFailsAtOnce() {
    var bare =
        new WebApplicationException("no response") {
          @Override
          public Response getResponse() {
            return null;
          }
        };

    var thrown =
        assertThrows(
            WebApplicationException.class,
            () ->
                read(
                    "a PR read",
                    DEAD,
                    () -> {
                      throw bare;
                    }));

    assertSame(bare, thrown);
    assertEquals(List.of(DEAD), credentials);
    assertEquals(List.of(), slept);
  }

  @Test
  void aReadGivesUpTheSameWayWhenWarningsAreOff() {
    var julLogger = Logger.getLogger(GitHubTokenRefresh.class.getName());
    var originalLevel = julLogger.getLevel();
    julLogger.setLevel(Level.OFF);
    var spent = throttled("Retry-After", "1");
    var far = throttled("Retry-After", "31");
    var budgeted = throttled("Retry-After", "3");

    try {
      assertSame(
          spent,
          assertThrows(
              WebApplicationException.class,
              () ->
                  read(
                      "a PR read",
                      DEAD,
                      () -> {
                        throw spent;
                      })));
      assertEquals(
          List.of(Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1)), slept);

      slept.clear();
      assertSame(
          far,
          assertThrows(
              WebApplicationException.class,
              () ->
                  read(
                      "a PR read",
                      DEAD,
                      () -> {
                        throw far;
                      })));
      assertEquals(List.of(), slept);

      GitHubWriteBudget.within(
          "a review",
          Duration.ofSeconds(5),
          () ->
              assertSame(
                  budgeted,
                  assertThrows(
                      WebApplicationException.class,
                      () ->
                          refresh.retrying(
                              "a PR read",
                              DEAD,
                              credential -> {
                                throw budgeted;
                              }))));
      assertEquals(List.of(Duration.ofSeconds(3), Duration.ofSeconds(3)), slept);
    } finally {
      julLogger.setLevel(originalLevel);
    }
  }

  @Test
  void theDefaultSeamServesTheWaitAndTheJitterItIsBuiltWith() {
    var real = new GitHubTokenRefresh();
    var calls = new AtomicInteger();

    var result =
        real.retrying(
            "a PR read",
            DEAD,
            credential -> {
              if (calls.incrementAndGet() == 1) {
                throw failure(429, "{\"message\":\"API rate limit exceeded\"}");
              }
              return "read";
            });

    assertEquals("read", result);
    assertEquals(2, calls.get());
  }

  @Test
  void theJitterDrawsBelowItsBoundFromTheGeneratorSuppliedAtEachWait() {
    var supplied = new AtomicInteger();
    var bounds = new ArrayList<Long>();
    RandomGenerator lastBelowBound =
        new RandomGenerator() {
          @Override
          public long nextLong() {
            return 0L;
          }

          @Override
          public long nextLong(long bound) {
            bounds.add(bound);
            return bound - 1;
          }
        };
    var jitter =
        GitHubTokenRefresh.jitterFrom(
            () -> {
              supplied.incrementAndGet();
              return lastBelowBound;
            });

    assertEquals(999L, jitter.applyAsLong(1_000L));
    assertEquals(1_999L, jitter.applyAsLong(2_000L));
    assertEquals(List.of(1_000L, 2_000L), bounds);
    assertEquals(2, supplied.get(), "the generator is asked for at every wait");
  }
}
