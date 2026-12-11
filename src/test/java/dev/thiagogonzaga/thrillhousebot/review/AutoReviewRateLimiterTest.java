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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class AutoReviewRateLimiterTest {

  private static final long INTERVAL_MS = 3_600_000L;
  private static final int BIG_THRESHOLD = 10_000;

  /** What every review in the posted-head tests read of its pull request, unless one says else. */
  private static final String TITLE = "Add a read cache";

  private static final String DESCRIPTION = "Caches the reads.";
  private static final String BASE = "main";

  @Test
  void injectionConstructorReadsIntervalFromConfig() {
    var config = mock(ThrillhouseConfig.class);
    var reviewConfig = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(reviewConfig);
    when(reviewConfig.autoReviewMinInterval()).thenReturn(Duration.ofHours(1));

    var limiter = new AutoReviewRateLimiter(config);

    assertFalse(limiter.hold("owner", "repo", 1, null).throttled());
    limiter.recordCompletion("owner", "repo", 1, "reviewed");
    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());
  }

  @Test
  void prWithoutRecordedReviewIsNotThrottled() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    assertFalse(limiter.hold("owner", "repo", 1, null).throttled());
  }

  @Test
  void prIsThrottledWithinIntervalEvenAcrossRepeatedChecks() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordCompletion("owner", "repo", 1, "reviewed");

    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());
    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());
  }

  @Test
  void distinctPrsAreThrottledIndependently() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordCompletion("owner", "repo", 1, "reviewed");

    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());
    assertFalse(limiter.hold("owner", "repo", 2, null).throttled());
    assertFalse(limiter.hold("owner", "other-repo", 1, null).throttled());
    assertFalse(limiter.hold("other-owner", "repo", 1, null).throttled());
  }

  @Test
  void prOpensAgainAfterIntervalElapses() {
    var clock = new MutableClock(0);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, clock);

    limiter.recordCompletion("owner", "repo", 1, "reviewed");
    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());

    clock.advance(INTERVAL_MS + 1);
    assertFalse(limiter.hold("owner", "repo", 1, null).throttled());
  }

  @Test
  void prStillThrottledJustBeforeIntervalElapses() {
    var clock = new MutableClock(0);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, clock);

    limiter.recordCompletion("owner", "repo", 1, "reviewed");
    clock.advance(INTERVAL_MS - 1);
    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());
  }

  @Test
  void prOpensExactlyAtIntervalBoundary() {
    var clock = new MutableClock(0);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, clock);

    limiter.recordCompletion("owner", "repo", 1, "reviewed");
    clock.advance(INTERVAL_MS);
    assertFalse(limiter.hold("owner", "repo", 1, null).throttled());
  }

  @Test
  void theFirstReadyForReviewOfAHeadLiftsTheWindow() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordCompletion("owner", "repo", 1, "reviewed");
    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());

    assertTrue(limiter.clearForReadyHead("owner", "repo", 1, "sha-a"));
    assertFalse(limiter.hold("owner", "repo", 1, null).throttled());
  }

  @Test
  void aRepeatedReadyForReviewOfTheSameHeadLeavesTheWindowInPlace() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));
    assertTrue(limiter.clearForReadyHead("owner", "repo", 1, "sha-a"));
    limiter.recordCompletion("owner", "repo", 1, "reviewed");

    assertFalse(limiter.clearForReadyHead("owner", "repo", 1, "SHA-A"));
    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());

    // A new head gets its own lift, and so does the same head on another pull request.
    assertTrue(limiter.clearForReadyHead("owner", "repo", 1, "sha-b"));
    assertFalse(limiter.hold("owner", "repo", 1, null).throttled());
    assertTrue(limiter.clearForReadyHead("owner", "repo", 2, "sha-a"));
  }

  @Test
  void aReadyForReviewWithNoHeadLiftsNothing() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));
    limiter.recordCompletion("owner", "repo", 1, "reviewed");

    assertFalse(limiter.clearForReadyHead("owner", "repo", 1, null));
    assertFalse(limiter.clearForReadyHead("owner", "repo", 1, " "));
    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());
    assertEquals(0, limiter.readyHeads.size());
  }

  @Test
  void withThrottlingOffAReadyForReviewRemembersNothing() {
    var limiter = new AutoReviewRateLimiter(0, BIG_THRESHOLD, new MutableClock(0));

    assertFalse(limiter.clearForReadyHead("owner", "repo", 1, "sha-a"));
    assertFalse(limiter.hold("owner", "repo", 1, null).throttled());
    assertEquals(0, limiter.readyHeads.size());
  }

  @Test
  void rememberedReadyHeadsAreReclaimedOnlyOnceNoWindowCanFollow() {
    var clock = new MutableClock(0);
    int threshold = 3;
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, threshold, clock);

    limiter.clearForReadyHead("owner", "repo", 1, "sha-1");
    limiter.clearForReadyHead("owner", "repo", 2, "sha-2");
    // PR 2's review completes late, so its window outlives the interval since its lift.
    clock.advance(INTERVAL_MS - 1);
    limiter.recordCompletion("owner", "repo", 2, "reviewed");
    clock.advance(2);
    limiter.clearForReadyHead("owner", "repo", 3, "sha-3");

    // PR 1 is past the interval with no window; PR 2 still has a window; PR 3 was just lifted.
    assertEquals(2, limiter.readyHeads.size());
    assertFalse(limiter.clearForReadyHead("owner", "repo", 2, "sha-2"));
    assertTrue(limiter.hold("owner", "repo", 2, null).throttled());
    assertFalse(limiter.clearForReadyHead("owner", "repo", 3, "sha-3"));
  }

  @Test
  void aPullRequestWhoseWindowHasClosedLosesItsRememberedReadyHeads() {
    var clock = new MutableClock(0);
    // Two pull requests with ready heads start a sweep of them; one stored window starts none.
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, 2, clock);
    limiter.clearForReadyHead("owner", "repo", 1, "sha-1");
    limiter.recordCompletion("owner", "repo", 1, "sha-1");
    clock.advance(INTERVAL_MS);

    limiter.clearForReadyHead("owner", "repo", 2, "sha-2");

    // PR 1's window is still stored but closed, so its heads go; PR 2 was just lifted.
    assertEquals(1, limiter.deadlines.size());
    assertEquals(java.util.Set.of("owner/repo#2"), limiter.readyHeads.keySet());
  }

  @Test
  void movingTheBranchBetweenTwoHeadsLiftsTheWindowOncePerHead() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    assertTrue(limiter.clearForReadyHead("owner", "repo", 1, "sha-a"));
    limiter.recordCompletion("owner", "repo", 1, "sha-a");
    assertTrue(limiter.clearForReadyHead("owner", "repo", 1, "sha-b"));
    limiter.recordCompletion("owner", "repo", 1, "sha-b");

    // Force-pushing back and forth and marking ready each time starts nothing more.
    for (int round = 0; round < 3; round++) {
      assertFalse(limiter.clearForReadyHead("owner", "repo", 1, "sha-a"));
      assertFalse(limiter.clearForReadyHead("owner", "repo", 1, "sha-b"));
    }
    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());
  }

  @Test
  void onlyTheLastFewReadyHeadsOfAPullRequestAreRemembered() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    for (int head = 0; head <= AutoReviewRateLimiter.MAX_READY_HEADS; head++) {
      assertTrue(limiter.clearForReadyHead("owner", "repo", 1, "sha-" + head));
    }

    var remembered = limiter.readyHeads.get("owner/repo#1").shas();
    assertEquals(AutoReviewRateLimiter.MAX_READY_HEADS, remembered.size());
    // The oldest head made room for the newest, so it alone lifts the window again.
    assertFalse(remembered.contains("sha-0"));
    assertFalse(limiter.clearForReadyHead("owner", "repo", 1, "sha-1"));
    assertTrue(limiter.clearForReadyHead("owner", "repo", 1, "sha-0"));
  }

  @Test
  void aHeadTheLastReviewDidNotCoverIsDueWhenTheWindowCloses() {
    var clock = new MutableClock(1_000);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, clock);
    limiter.recordCompletion("owner", "repo", 1, "sha-a");
    clock.advance(10);

    assertEquals(
        OptionalLong.of(1_000 + INTERVAL_MS),
        limiter.hold("owner", "repo", 1, "sha-b").reviewDueAt());
    // The head that review covered needs no second review, whatever its case.
    assertEquals(OptionalLong.empty(), limiter.hold("owner", "repo", 1, "SHA-A").reviewDueAt());
    // Neither does an event with no head to review.
    assertEquals(OptionalLong.empty(), limiter.hold("owner", "repo", 1, null).reviewDueAt());
    assertEquals(OptionalLong.empty(), limiter.hold("owner", "repo", 1, " ").reviewDueAt());
  }

  @Test
  void forgettingTheCoveredHeadKeepsTheWindowAndMakesThatHeadDueAtItsEnd() {
    var clock = new MutableClock(1_000);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, clock);
    assertTrue(limiter.clearForReadyHead("owner", "repo", 1, "sha-a"));
    limiter.recordCompletion("owner", "repo", 1, "sha-a");

    limiter.forgetCoveredHead("owner", "repo", 1);

    var hold = limiter.hold("owner", "repo", 1, "sha-a");
    assertTrue(hold.throttled());
    assertEquals(OptionalLong.of(1_000 + INTERVAL_MS), hold.reviewDueAt());
    // The ready-for-review lift is remembered apart from the window: no second lift for sha-a.
    assertFalse(limiter.clearForReadyHead("owner", "repo", 1, "sha-a"));
  }

  @Test
  void forgettingTheCoveredHeadOnlyWhenItIsOneOfTheNamedHeads() {
    var clock = new MutableClock(1_000);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, clock);
    limiter.recordCompletion("owner", "repo", 1, "sha-a");

    limiter.forgetCoveredHead("owner", "repo", 1, "sha-b"::equals);
    assertEquals(AutoReviewRateLimiter.Hold.SKIP, limiter.hold("owner", "repo", 1, "sha-a"));

    limiter.forgetCoveredHead("owner", "repo", 1, "sha-a"::equals);
    assertEquals(
        OptionalLong.of(1_000 + INTERVAL_MS),
        limiter.hold("owner", "repo", 1, "sha-a").reviewDueAt());

    // Nothing is covered any more, so there is no head left to ask about.
    limiter.forgetCoveredHead(
        "owner",
        "repo",
        1,
        sha -> {
          throw new AssertionError("asked about " + sha);
        });
    assertTrue(limiter.hold("owner", "repo", 1, "sha-a").throttled());
  }

  @Test
  void aHeadCoveredInsideAnOpenWindowIsSkippedLikeTheOneThatOpenedIt() {
    var clock = new MutableClock(0);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, clock);
    limiter.recordCompletion("owner", "repo", 1, "sha-a");
    clock.advance(INTERVAL_MS / 2);

    limiter.coverHead("owner", "repo", 1, "sha-b");

    // The head just covered needs no review; the window itself is where it was.
    assertEquals(AutoReviewRateLimiter.Hold.SKIP, limiter.hold("owner", "repo", 1, "SHA-B"));
    assertEquals(
        new AutoReviewRateLimiter.Hold(true, OptionalLong.of(INTERVAL_MS)),
        limiter.hold("owner", "repo", 1, "sha-a"));
    clock.advance(INTERVAL_MS / 2);
    assertEquals(AutoReviewRateLimiter.Hold.NONE, limiter.hold("owner", "repo", 1, "sha-b"));
  }

  @Test
  void coveringAHeadOpensNoWindowAndTouchesNoOtherPullRequest() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));
    limiter.recordCompletion("owner", "repo", 2, "sha-a");

    limiter.coverHead("owner", "repo", 1, "sha-b");

    assertEquals(AutoReviewRateLimiter.Hold.NONE, limiter.hold("owner", "repo", 1, "sha-b"));
    assertEquals(AutoReviewRateLimiter.Hold.SKIP, limiter.hold("owner", "repo", 2, "sha-a"));
    assertTrue(limiter.hold("owner", "repo", 2, "sha-b").reviewDueAt().isPresent());
  }

  @Test
  void aCoveredHeadIsForgottenLikeAnyOtherWhenItsApprovalIsWithdrawn() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));
    limiter.recordCompletion("owner", "repo", 1, "sha-a");
    limiter.coverHead("owner", "repo", 1, "sha-b");

    limiter.forgetCoveredHead("owner", "repo", 1);

    assertTrue(limiter.hold("owner", "repo", 1, "sha-b").reviewDueAt().isPresent());
  }

  @Test
  void forgettingTheCoveredHeadOfAPullRequestWithNoWindowOpensNone() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    limiter.forgetCoveredHead("owner", "repo", 1);

    assertEquals(AutoReviewRateLimiter.Hold.NONE, limiter.hold("owner", "repo", 1, "sha-a"));
    assertTrue(limiter.deadlines.isEmpty());
  }

  @Test
  void nothingIsDueLaterForAPullRequestThatIsNotThrottled() {
    var clock = new MutableClock(0);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, clock);

    assertEquals(OptionalLong.empty(), limiter.hold("owner", "repo", 1, "sha-b").reviewDueAt());

    limiter.recordCompletion("owner", "repo", 1, "sha-a");
    clock.advance(INTERVAL_MS);
    assertEquals(OptionalLong.empty(), limiter.hold("owner", "repo", 1, "sha-b").reviewDueAt());

    var off = new AutoReviewRateLimiter(0, BIG_THRESHOLD, clock);
    off.recordCompletion("owner", "repo", 1, "sha-a");
    assertEquals(OptionalLong.empty(), off.hold("owner", "repo", 1, "sha-b").reviewDueAt());
  }

  @Test
  void anEventThatArrivesAsTheWindowClosesIsHeldFromOneReadingOfTheClock() {
    // The clock passes the deadline right after it is first read, as it can between two reads.
    var readings = new AtomicLong(INTERVAL_MS - 1);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, readings::getAndIncrement);
    limiter.deadlines.put("owner/repo#1", new AutoReviewRateLimiter.Window(INTERVAL_MS, "sha-a"));

    var hold = limiter.hold("owner", "repo", 1, "sha-b");

    // Held, and with the time to review it at: never held with nothing to keep it by.
    assertTrue(hold.throttled());
    assertEquals(OptionalLong.of(INTERVAL_MS), hold.reviewDueAt());
    assertEquals(AutoReviewRateLimiter.Hold.NONE, limiter.hold("owner", "repo", 1, "sha-b"));
  }

  @Test
  void aWindowWhoseReviewedHeadIsUnknownHoldsEveryHeadForLater() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));
    limiter.recordCompletion("owner", "repo", 1, null);

    assertEquals(
        OptionalLong.of(INTERVAL_MS), limiter.hold("owner", "repo", 1, "sha-b").reviewDueAt());
  }

  @Test
  void newCompletionRestartsTheWindow() {
    var clock = new MutableClock(0);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, clock);

    limiter.recordCompletion("owner", "repo", 1, "reviewed");
    clock.advance(INTERVAL_MS + 1);
    assertFalse(limiter.hold("owner", "repo", 1, null).throttled());

    limiter.recordCompletion("owner", "repo", 1, "reviewed");
    clock.advance(INTERVAL_MS - 1);
    assertTrue(limiter.hold("owner", "repo", 1, null).throttled());
  }

  @Test
  void zeroIntervalDisablesThrottlingAndRecordsNothing() {
    var limiter = new AutoReviewRateLimiter(0, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordCompletion("owner", "repo", 1, "reviewed");

    assertFalse(limiter.hold("owner", "repo", 1, null).throttled());
    assertEquals(0, limiter.deadlines.size());
  }

  @Test
  void negativeIntervalDisablesThrottlingAndRecordsNothing() {
    var limiter = new AutoReviewRateLimiter(-1, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordCompletion("owner", "repo", 1, "reviewed");

    assertFalse(limiter.hold("owner", "repo", 1, null).throttled());
    assertEquals(0, limiter.deadlines.size());
  }

  @Test
  void expiredEntriesAreReclaimedOnceThresholdReached() {
    var clock = new MutableClock(0);
    int threshold = 4;
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, threshold, clock);

    for (int i = 0; i < threshold; i++) {
      limiter.recordCompletion("owner", "repo", i, "reviewed");
    }
    assertEquals(threshold, limiter.deadlines.size());

    clock.advance(INTERVAL_MS + 1);
    limiter.recordCompletion("owner", "repo", 100, "reviewed");

    assertEquals(1, limiter.deadlines.size());
  }

  @Test
  void liveEntriesAreNeverSweptAndStayThrottled() {
    var clock = new MutableClock(0);
    int threshold = 10;
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, threshold, clock);

    int count = threshold * 3;
    for (int i = 0; i < count; i++) {
      limiter.recordCompletion("owner", "repo", i, "reviewed");
    }

    assertEquals(count, limiter.deadlines.size());
    for (int i = 0; i < count; i++) {
      assertTrue(
          limiter.hold("owner", "repo", i, null).throttled(), "live PR #" + i + " was forgotten");
    }
  }

  @Test
  void thePostedHeadIsRememberedPerPullRequestAndComparedWithoutRegardToCase() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordPosted(reviewOf("repo", 1, "sha-a"));

    assertTrue(limiter.postedReviewOf(reviewOf("repo", 1, "SHA-A")));
    assertFalse(limiter.postedReviewOf(reviewOf("repo", 1, "sha-b")));
    assertFalse(limiter.postedReviewOf(reviewOf("repo", 2, "sha-a")));
    assertFalse(limiter.postedReviewOf(reviewOf("other-repo", 1, "sha-a")));
    // An event with no head names no reviewed head.
    assertFalse(limiter.postedReviewOf(reviewOf("repo", 1, null)));
    assertFalse(limiter.postedReviewOf(reviewOf("repo", 1, " ")));
  }

  @Test
  void onlyTheLastHeadAReviewWasPostedForIsRemembered() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordPosted(reviewOf("repo", 1, "sha-a"));
    limiter.recordPosted(reviewOf("repo", 1, "sha-b"));

    assertFalse(limiter.postedReviewOf(reviewOf("repo", 1, "sha-a")));
    assertTrue(limiter.postedReviewOf(reviewOf("repo", 1, "sha-b")));
  }

  @Test
  void thePostedHeadOutlivesTheWindowAndOpensNone() {
    var clock = new MutableClock(0);
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, clock);

    limiter.recordPosted(reviewOf("repo", 1, "sha-a"));

    // A posted review is not throttling: no window opens for it.
    assertEquals(AutoReviewRateLimiter.Hold.NONE, limiter.hold("owner", "repo", 1, "sha-b"));
    limiter.recordCompletion("owner", "repo", 1, "sha-a");
    clock.advance(INTERVAL_MS * 24);
    assertEquals(AutoReviewRateLimiter.Hold.NONE, limiter.hold("owner", "repo", 1, "sha-a"));
    assertTrue(limiter.postedReviewOf(reviewOf("repo", 1, "sha-a")));
  }

  @Test
  void thePostedHeadIsRememberedWithThrottlingOff() {
    var limiter = new AutoReviewRateLimiter(0, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordPosted(reviewOf("repo", 1, "sha-a"));

    assertTrue(limiter.postedReviewOf(reviewOf("repo", 1, "sha-a")));
    assertTrue(limiter.deadlines.isEmpty());
  }

  @Test
  void thePostedHeadIsForgottenWhenItsApprovalIsWithdrawn() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));
    limiter.recordPosted(reviewOf("repo", 1, "sha-a"));
    limiter.recordPosted(reviewOf("repo", 2, "sha-a"));

    limiter.forgetCoveredHead("owner", "repo", 1);

    assertFalse(limiter.postedReviewOf(reviewOf("repo", 1, "sha-a")));
    assertTrue(
        limiter.postedReviewOf(reviewOf("repo", 2, "sha-a")), "another pull request keeps it");
  }

  @Test
  void thePostedHeadIsForgottenOnlyWhenItIsOneOfTheNamedHeads() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));
    // The window covers the head an automatic review approved; a manual review posted later was
    // of another head.
    limiter.recordCompletion("owner", "repo", 1, "sha-a");
    limiter.recordPosted(reviewOf("repo", 1, "sha-b"));

    limiter.forgetCoveredHead("owner", "repo", 1, "sha-a"::equals);

    assertTrue(limiter.postedReviewOf(reviewOf("repo", 1, "sha-b")));
    assertTrue(limiter.hold("owner", "repo", 1, "sha-a").reviewDueAt().isPresent());

    limiter.forgetCoveredHead("owner", "repo", 1, "sha-b"::equals);

    assertFalse(limiter.postedReviewOf(reviewOf("repo", 1, "sha-b")));
  }

  @Test
  void rememberedPostedHeadsAreBoundedDroppingTheOldestFirst() {
    var clock = new MutableClock(0);
    int threshold = 4;
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, threshold, clock);
    for (int pr = 1; pr <= 3; pr++) {
      limiter.recordPosted(reviewOf("repo", pr, "sha-" + pr));
      clock.advance(1);
    }
    // PR 1 is reviewed again, so it is no longer the oldest.
    limiter.recordPosted(reviewOf("repo", 1, "sha-1b"));
    clock.advance(1);
    limiter.recordPosted(reviewOf("repo", 4, "sha-4"));
    clock.advance(1);
    assertEquals(threshold, limiter.postedHeads.size());

    limiter.recordPosted(reviewOf("repo", 5, "sha-5"));

    // Half the threshold is kept, the newest, and then the one just recorded.
    assertEquals(
        java.util.Set.of("owner/repo#1", "owner/repo#4", "owner/repo#5"),
        limiter.postedHeads.keySet());
    assertTrue(limiter.postedReviewOf(reviewOf("repo", 1, "sha-1b")));
    assertFalse(limiter.postedReviewOf(reviewOf("repo", 2, "sha-2")));
    assertFalse(limiter.postedReviewOf(reviewOf("repo", 3, "sha-3")));
  }

  @Test
  void aPostedHeadIsAlreadyReviewedOnlyWhileItsTitleDescriptionAndBaseAreTheSame() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordPosted(reviewOf("repo", 1, "sha-a"));

    assertTrue(limiter.postedReviewOf(request("repo", 1, "SHA-A", TITLE, DESCRIPTION, BASE)));
    // While the pull request was a draft, its title or description was edited on the same commit.
    assertFalse(
        limiter.postedReviewOf(request("repo", 1, "sha-a", "Add a write cache", DESCRIPTION, BASE)),
        "an edited title");
    assertFalse(
        limiter.postedReviewOf(
            request("repo", 1, "sha-a", TITLE, "Caches the reads and writes.", BASE)),
        "an edited description");
    // Or it was retargeted to another base.
    assertFalse(
        limiter.postedReviewOf(request("repo", 1, "sha-a", TITLE, DESCRIPTION, "release")),
        "a retargeted base");
  }

  @Test
  void theTextIsComparedAsTheSummaryMarksIt() {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordPosted(reviewOf("repo", 1, "sha-a"));

    // The fingerprint of the summary's pr-text marker: whitespace, case and punctuation alone are
    // no edit.
    assertTrue(
        limiter.postedReviewOf(
            request("repo", 1, "sha-a", " add a READ cache", "Caches the reads", BASE)));
    assertEquals(
        DescriptionGapCarryover.fingerprint(PromptSections.prContext(TITLE, DESCRIPTION)),
        limiter.postedHeads.get("owner/repo#1").prText());
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {" ", "\t"})
  void aBaseThatIsNotKnownOnEitherSideLeavesTheHeadToBeReviewed(String unknown) {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordPosted(request("repo", 1, "sha-a", TITLE, DESCRIPTION, unknown));

    assertFalse(limiter.postedReviewOf(request("repo", 1, "sha-a", TITLE, DESCRIPTION, unknown)));
    assertFalse(limiter.postedReviewOf(reviewOf("repo", 1, "sha-a")));

    limiter.recordPosted(reviewOf("repo", 1, "sha-a"));

    assertFalse(limiter.postedReviewOf(request("repo", 1, "sha-a", TITLE, DESCRIPTION, unknown)));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {" ", "\t"})
  void aPrTextThatIsNotKnownOnEitherSideLeavesTheHeadToBeReviewed(String unknown) {
    var limiter = new AutoReviewRateLimiter(INTERVAL_MS, BIG_THRESHOLD, new MutableClock(0));

    limiter.recordPosted(request("repo", 1, "sha-a", unknown, unknown, BASE));

    assertFalse(limiter.postedReviewOf(request("repo", 1, "sha-a", unknown, unknown, BASE)));
    assertFalse(limiter.postedReviewOf(reviewOf("repo", 1, "sha-a")));

    limiter.recordPosted(reviewOf("repo", 1, "sha-a"));

    assertFalse(limiter.postedReviewOf(request("repo", 1, "sha-a", unknown, unknown, BASE)));
  }

  /**
   * A review of {@code headSha} on pull request {@code prNumber} of {@code owner/repo}, with the
   * same title, description and base each time: the request a posted review resolved, or the {@code
   * ready_for_review} that names the head later.
   */
  private static ReviewOrchestrator.ReviewRequest reviewOf(
      String repo, int prNumber, String headSha) {
    return request(repo, prNumber, headSha, TITLE, DESCRIPTION, BASE);
  }

  private static ReviewOrchestrator.ReviewRequest request(
      String repo, int prNumber, String headSha, String title, String description, String baseRef) {
    return new ReviewOrchestrator.ReviewRequest(
        "owner",
        repo,
        prNumber,
        headSha,
        title,
        description,
        "base-sha",
        "main",
        1L,
        7L,
        false,
        baseRef);
  }

  /** A {@link LongSupplier} clock whose epoch-millis value can be advanced by tests. */
  private static final class MutableClock implements LongSupplier {
    private final AtomicLong millis;

    MutableClock(long startMillis) {
      this.millis = new AtomicLong(startMillis);
    }

    void advance(long byMillis) {
      millis.addAndGet(byMillis);
    }

    @Override
    public long getAsLong() {
      return millis.get();
    }
  }
}
