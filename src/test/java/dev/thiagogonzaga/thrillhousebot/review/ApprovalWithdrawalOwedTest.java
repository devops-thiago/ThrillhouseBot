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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.ApprovalOnPush.NotConcluded;
import dev.thiagogonzaga.thrillhousebot.review.ApprovalOnPush.Unconcluded;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.SpanContext;
import jakarta.ws.rs.WebApplicationException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A withdrawal of the bot's approval is concluded only by something that was established, and one
 * that is not concluded stays owed until it is: tried again on the worker, then before the pull
 * request's next review and at its next event. Apart from {@link ApprovalOnPushTest} because these
 * call what that added.
 */
class ApprovalWithdrawalOwedTest {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String BOT = "thrillhousebot";
  private static final long WINDOW_MS = 60_000;
  private static final String HEAD_UNCONFIRMED =
      "ThrillhouseBot withdrew this approval: GitHub reported a change to the pull request, and"
          + " its current head could not be read to confirm that this approval is of it.";

  /** Where an attempt at a withdrawal can fail. */
  private enum Point {
    AUTH,
    LISTING,
    BY_AUTHOR,
    HEAD,
    DISMISS
  }

  private final List<World> worlds = new ArrayList<>();

  @AfterEach
  void stopWorkers() throws InterruptedException {
    for (var world : worlds) {
      world.executor.shutdownNow();
      assertTrue(world.executor.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  private World world() {
    var world = new World();
    worlds.add(world);
    return world;
  }

  /**
   * One pull request as GitHub holds it, o/r #1: the bot approved {@code shaA}, the approval stands
   * until it is dismissed, and each call the withdrawal makes can be told to fail a number of
   * times. Around it, the real withdrawal and a dispatcher whose waits between attempts are
   * recorded, not slept.
   */
  private final class World {
    final GitHubAuthClient authClient = mock(GitHubAuthClient.class);
    final GitHubReviewClient reviewClient = mock(GitHubReviewClient.class);
    final GitHubPullRequestClient prClient = mock(GitHubPullRequestClient.class);
    final GitHubGraphQLClient graphQLClient = mock(GitHubGraphQLClient.class);
    final ReviewOrchestrator orchestrator = mock(ReviewOrchestrator.class);
    final ReviewSkipEmitter skipEmitter = mock(ReviewSkipEmitter.class);
    final CiHoldRevisit ciHoldRevisit = mock(CiHoldRevisit.class);
    final AtomicLong now = new AtomicLong(1_000);
    final AutoReviewRateLimiter limiter = new AutoReviewRateLimiter(WINDOW_MS, 10_000, now::get);
    final DeferredReviews deferred = new DeferredReviews(100, now::get);
    final ExecutorService executor = Executors.newSingleThreadExecutor();
    final AtomicBoolean stands = new AtomicBoolean(true);
    final Map<Point, AtomicInteger> failures = new EnumMap<>(Point.class);
    final List<Duration> pauses = new CopyOnWriteArrayList<>();
    final List<String> dismissalReasons = new CopyOnWriteArrayList<>();
    volatile String head = "shaB";

    /** Whether the pull request has as many reviews as a listing returns, the approval outside. */
    volatile boolean atTheReadLimit;

    final ApprovalOnPush approvalOnPush;
    final ReviewDispatcher dispatcher;

    World() {
      for (var point : Point.values()) {
        failures.put(point, new AtomicInteger());
      }
      var config = mock(ThrillhouseConfig.class);
      var githubConfig = mock(ThrillhouseConfig.GitHubConfig.class);
      when(config.github()).thenReturn(githubConfig);
      when(githubConfig.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
      var publisher =
          new ReviewPublisher(
              reviewClient,
              mock(GitHubCommentClient.class),
              mock(ReviewThreadService.class),
              mock(SuggestionFormatter.class),
              mock(FollowUpAnalyzer.class),
              mock(PrLabeler.class),
              config,
              BotIdentity.of(BOT),
              new PendingReviewGuard());
      when(authClient.getAuthHeader(77L, "r"))
          .thenAnswer(
              call -> {
                failIfTold(Point.AUTH);
                return "auth";
              });
      when(reviewClient.listReviews("auth", ACCEPT, "o", "r", 1))
          .thenAnswer(
              call -> {
                failIfTold(Point.LISTING);
                return atTheReadLimit
                    ? Collections.nCopies(
                        ReviewListing.MAX_LISTED_REVIEWS, review(9_000L, "COMMENTED", "someone"))
                    : List.of(review(1L, state(), BOT));
              });
      when(graphQLClient.execute(eq("auth"), any()))
          .thenAnswer(
              call -> {
                failIfTold(Point.BY_AUTHOR);
                return ownReviews();
              });
      when(prClient.getPullRequest("auth", ACCEPT, "o", "r", 1))
          .thenAnswer(
              call -> {
                failIfTold(Point.HEAD);
                return new GitHubPullRequestClient.PullRequestDetails(
                    "t", "b", new GitHubPullRequestClient.Ref(head), null);
              });
      when(reviewClient.dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString()))
          .thenAnswer(
              call -> {
                failIfTold(Point.DISMISS);
                stands.set(false);
                dismissalReasons.add(call.getArgument(6));
                return null;
              });
      when(orchestrator.review(any())).thenReturn(true);
      approvalOnPush =
          new ApprovalOnPush(
              authClient,
              new ReviewListing(reviewClient, graphQLClient, BotIdentity.of(BOT)),
              prClient,
              publisher,
              limiter);
      dispatcher =
          new ReviewDispatcher(
              executor,
              orchestrator,
              limiter,
              new AutoReviewSlots(4, 50),
              deferred,
              skipEmitter,
              ciHoldRevisit,
              approvalOnPush,
              mock(RunningReviewCoverage.class),
              OpenTelemetry.noop());
      dispatcher.pauseWithdrawalRetriesWith(pauses::add);
    }

    void failIfTold(Point point) {
      if (failures.get(point).getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
        throw new WebApplicationException(502);
      }
    }

    void fail(Point point, int times) {
      failures.get(point).set(times);
      if (point == Point.BY_AUTHOR) {
        atTheReadLimit = true;
      }
    }

    String state() {
      return stands.get() ? "APPROVED" : "DISMISSED";
    }

    JsonNode ownReviews() throws Exception {
      var node = "{\"fullDatabaseId\":\"1\",\"commit\":{\"oid\":\"shaA\"}}";
      return new ObjectMapper()
          .readTree(
              "{\"data\":{\"repository\":{\"pullRequest\":{\"reviews\":{\"nodes\":["
                  + (stands.get() ? node : "")
                  + "]},\"dismissed\":{\"nodes\":["
                  + (stands.get() ? "" : node)
                  + "]},\"pending\":{\"nodes\":[]}}}}}");
    }

    void awaitIdle() {
      var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (dispatcher.stateCount() > 0 && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      assertEquals(0, dispatcher.stateCount());
    }

    boolean owes() {
      return dispatcher.owesWithdrawal("o", "r", 1);
    }
  }

  private static GitHubReviewClient.ReviewResponse review(long id, String state, String login) {
    return new GitHubReviewClient.ReviewResponse(
        id, "", state, "shaA", new GitHubReviewClient.ReviewResponse.User(login));
  }

  private static ApprovalOnPush.Push push(String sha) {
    return new ApprovalOnPush.Push("o", "r", 1, sha, 77L);
  }

  private static ReviewOrchestrator.ReviewRequest request(String sha) {
    return new ReviewOrchestrator.ReviewRequest(
        "o", "r", 1, sha, "title", "", "base", "main", 77L, 7L, false, "main");
  }

  @Test
  void approvalNeverStaysOnAnUnreviewedHeadWhereverAndHoweverOftenAnAttemptFails() {
    // Fewer failures than one run's attempts, exactly as many, and more than two runs make.
    for (var point : Point.values()) {
      for (int failures : new int[] {1, 2, 3, 4, 7}) {
        var world = world();
        world.fail(point, failures);
        var where = point + " fails " + failures + " time(s)";

        // The only event for the push: no review follows it.
        assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")), where);
        world.awaitIdle();
        // Then whatever happens next on the pull request, a comment say, until it is quiet.
        for (int event = 0; world.owes() && event < 5; event++) {
          assertTrue(world.stands.get(), where + ": owed means it was not dismissed");
          assertTrue(world.dispatcher.retryOwedWithdrawal("o", "r", 1), where);
          world.awaitIdle();
        }

        assertFalse(world.stands.get(), where);
        assertFalse(world.owes(), where);
      }
    }
  }

  @Test
  void withdrawalThatKeepsFailingIsNeverDroppedAndEachRunIsBounded() {
    var world = world();
    world.fail(Point.LISTING, Integer.MAX_VALUE);

    try (var log = CapturedLog.of(ReviewDispatcher.class)) {
      assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
      world.awaitIdle();

      assertTrue(world.owes());
      // Three attempts a run, with the stated waits between them, and no more.
      verify(world.reviewClient, times(3)).listReviews("auth", ACCEPT, "o", "r", 1);
      assertEquals(ReviewDispatcher.WITHDRAWAL_RETRY_DELAYS, world.pauses);
      assertEquals(2, ReviewDispatcher.WITHDRAWAL_RETRY_DELAYS.size());
      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("still owed"), warnings.getFirst());
      assertTrue(warnings.getFirst().endsWith("[o, r, 1, shaB]"), warnings.getFirst());
    }
    for (int event = 0; event < 3; event++) {
      assertTrue(world.dispatcher.retryOwedWithdrawal("o", "r", 1));
      world.awaitIdle();
      assertTrue(world.owes(), "still owed after event " + event);
    }
    verify(world.reviewClient, times(12)).listReviews("auth", ACCEPT, "o", "r", 1);
    assertTrue(world.stands.get());
  }

  @Test
  void nothingIsOwedAndNoEventRetriesWhenTheWithdrawalConcludedAtOnce() {
    var world = world();

    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();

    assertFalse(world.stands.get());
    assertFalse(world.owes());
    assertEquals(List.of(), world.pauses);
    assertTrue(world.dispatcher.retryOwedWithdrawal("o", "r", 1));
    world.awaitIdle();
    verify(world.reviewClient, times(1)).listReviews("auth", ACCEPT, "o", "r", 1);
  }

  @Test
  void dismissalGitHubRefusesIsNotTriedAgainAtOnceButStaysOwed() {
    var world = world();
    when(world.reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString()))
        .thenThrow(new WebApplicationException(403));

    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();

    // The same refusal would meet the next attempt, so the worker does not wait to make it.
    assertEquals(List.of(), world.pauses);
    verify(world.reviewClient, times(1)).listReviews("auth", ACCEPT, "o", "r", 1);
    assertTrue(world.owes());
  }

  @Test
  void waitBetweenAttemptsThatIsInterruptedEndsTheRunAndLeavesTheWithdrawalOwed() {
    var world = world();
    world.fail(Point.HEAD, Integer.MAX_VALUE);
    world.dispatcher.pauseWithdrawalRetriesWith(delay -> false);

    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();

    assertTrue(world.owes());
    assertTrue(world.stands.get(), "an interrupted run does not go on to dismiss");
    verify(world.prClient, times(1)).getPullRequest("auth", ACCEPT, "o", "r", 1);
  }

  @Test
  void owedWithdrawalRunsBeforeThePullRequestsNextReview() {
    var world = world();
    world.fail(Point.LISTING, 3);
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();
    assertTrue(world.owes());

    // A manual review, say: no push, and no event that asked for the withdrawal.
    assertTrue(world.dispatcher.dispatch(request("shaB")));
    world.awaitIdle();

    var order = inOrder(world.reviewClient, world.orchestrator);
    order
        .verify(world.reviewClient)
        .dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString());
    order.verify(world.orchestrator).review(request("shaB"));
    assertFalse(world.owes());
  }

  @Test
  void owedWithdrawalRunsBeforeThePullRequestsNextCiReEvaluation() {
    var world = world();
    world.fail(Point.DISMISS, 3);
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();
    assertTrue(world.owes());
    var recheck = new CiHoldRevisit.Recheck("o", "r", 1, "shaB", 77L, 7L);

    assertTrue(world.dispatcher.dispatchCiRecheck(recheck));
    world.awaitIdle();

    assertFalse(world.stands.get());
    assertFalse(world.owes());
    verify(world.ciHoldRevisit).revisit(recheck);
  }

  @Test
  void headThatIsNeverReadEndsInADismissalThatSaysOnlyThatItCouldNotBeConfirmed() {
    // An event for another commit, and one for the very commit the bot approved.
    for (var eventSha : List.of("shaB", "shaA", "SHAA")) {
      var world = world();
      world.fail(Point.HEAD, Integer.MAX_VALUE);

      assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push(eventSha)));
      world.awaitIdle();

      // Read three times before the approval is given up, and then not left to stand.
      verify(world.prClient, times(3)).getPullRequest("auth", ACCEPT, "o", "r", 1);
      assertEquals(ReviewDispatcher.WITHDRAWAL_RETRY_DELAYS, world.pauses);
      assertFalse(world.stands.get(), eventSha);
      assertFalse(world.owes(), eventSha);
      // No commit is named and no push is claimed: neither was established.
      assertEquals(List.of(HEAD_UNCONFIRMED), world.dismissalReasons, eventSha);
      assertEquals(HEAD_UNCONFIRMED, ApprovalWithdrawals.approvalWithdrawnHeadUnreadMessage());
      assertFalse(HEAD_UNCONFIRMED.contains("sha"));
      assertFalse(HEAD_UNCONFIRMED.contains("pushed"));
    }
  }

  @Test
  void reviewSkippedAsCoveredIsKeptWhenTheWithdrawalThenDismissesTheCoveredHeadsApproval()
      throws InterruptedException {
    var world = world();
    // The last review covered shaA and approved it; the pull request is reopened on shaA.
    world.limiter.recordCompletion("o", "r", 1, "shaA");
    world.head = "shaA";
    world.fail(Point.HEAD, Integer.MAX_VALUE);
    var waiting = new CountDownLatch(1);
    var goOn = new CountDownLatch(1);
    world.dispatcher.pauseWithdrawalRetriesWith(
        delay -> {
          waiting.countDown();
          try {
            return goOn.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException _) {
            return false;
          }
        });

    // As the webhook handles the event: the withdrawal first, then the rate window.
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaA")));
    assertTrue(waiting.await(5, TimeUnit.SECONDS));
    assertEquals(
        ReviewDispatcher.RateWindowHold.AFTER_WITHDRAWAL,
        world.dispatcher.holdForRateWindow(request("shaA")));
    goOn.countDown();
    world.awaitIdle();

    assertEquals(List.of(HEAD_UNCONFIRMED), world.dismissalReasons);
    // shaA has neither approval nor review coming, so its review is kept for the window's end.
    world.now.addAndGet(WINDOW_MS + 1);
    assertEquals(List.of(request("shaA")), world.deferred.takeDue());
    verify(world.skipEmitter, never()).recordSkip(any(), anyLong(), any(), any(), anyInt(), any());
  }

  @Test
  void reviewSkippedAsCoveredIsRecordedAsSkippedWhenTheWithdrawalKeepsTheApproval()
      throws InterruptedException {
    var world = world();
    world.limiter.recordCompletion("o", "r", 1, "shaA");
    world.head = "shaA";
    var reviewing = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(world.orchestrator.review(any()))
        .thenAnswer(
            call -> {
              reviewing.countDown();
              release.await(5, TimeUnit.SECONDS);
              return true;
            });
    // A manual review is in flight, so the withdrawal that follows is still pending.
    world.dispatcher.dispatch(
        new ReviewOrchestrator.ReviewRequest(
            "o", "r", 1, "shaA", "title", "", "base", "main", 77L, 7L, true, "main"));
    assertTrue(reviewing.await(5, TimeUnit.SECONDS));

    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaA")));
    assertEquals(
        ReviewDispatcher.RateWindowHold.AFTER_WITHDRAWAL,
        world.dispatcher.holdForRateWindow(request("shaA")));
    release.countDown();
    world.awaitIdle();

    assertTrue(world.stands.get());
    verify(world.skipEmitter)
        .recordSkip(
            eq(ReviewSkipReason.RATE_LIMITED), eq(77L), eq("o"), eq("r"), eq(1), anyString());
    world.now.addAndGet(WINDOW_MS + 1);
    assertEquals(List.of(), world.deferred.takeDue());
    verify(world.orchestrator, times(1)).review(any());
  }

  @Test
  void reviewOfTheCoveredHeadIsDecidedAtOnceWhenNoWithdrawalIsPending() {
    var world = world();
    world.limiter.recordCompletion("o", "r", 1, "shaA");

    assertEquals(
        ReviewDispatcher.RateWindowHold.NOT_KEPT,
        world.dispatcher.holdForRateWindow(request("shaA")));
  }

  @Test
  void reviewLeftToAnOwedWithdrawalIsDecidedWhenThatWithdrawalConcludesLater()
      throws InterruptedException {
    var world = world();
    world.limiter.recordCompletion("o", "r", 1, "shaA");
    // The head moved to shaB, and the event for shaA arrives late while every listing fails.
    world.fail(Point.LISTING, 3);
    var waiting = new CountDownLatch(1);
    var goOn = new CountDownLatch(1);
    world.dispatcher.pauseWithdrawalRetriesWith(
        delay -> {
          waiting.countDown();
          try {
            return goOn.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException _) {
            return false;
          }
        });
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaA")));
    assertTrue(waiting.await(5, TimeUnit.SECONDS));
    assertEquals(
        ReviewDispatcher.RateWindowHold.AFTER_WITHDRAWAL,
        world.dispatcher.holdForRateWindow(request("shaA")));
    goOn.countDown();
    world.awaitIdle();
    assertTrue(world.owes());
    assertTrue(world.deferred.isEmpty());

    // The next event makes the owed withdrawal run; it dismisses, and the review is kept.
    assertTrue(world.dispatcher.retryOwedWithdrawal("o", "r", 1));
    world.awaitIdle();

    assertFalse(world.stands.get());
    world.now.addAndGet(WINDOW_MS + 1);
    assertEquals(List.of(request("shaA")), world.deferred.takeDue());
  }

  @Test
  void reviewSkippedAsCoveredRunsWhenTheWindowClosedBeforeTheWithdrawalConcluded()
      throws InterruptedException {
    var world = world();
    world.limiter.recordCompletion("o", "r", 1, "shaA");
    world.head = "shaA";
    world.fail(Point.HEAD, 1);
    var waiting = new CountDownLatch(1);
    var goOn = new CountDownLatch(1);
    world.dispatcher.pauseWithdrawalRetriesWith(
        delay -> {
          waiting.countDown();
          try {
            return goOn.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException _) {
            return false;
          }
        });
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaA")));
    assertTrue(waiting.await(5, TimeUnit.SECONDS));
    assertEquals(
        ReviewDispatcher.RateWindowHold.AFTER_WITHDRAWAL,
        world.dispatcher.holdForRateWindow(request("shaA")));

    // The window closes while the withdrawal is still at it: nothing holds the review back now.
    world.now.addAndGet(WINDOW_MS + 1);
    goOn.countDown();

    verify(world.orchestrator, timeout(5000)).review(request("shaA"));
    world.awaitIdle();
    assertTrue(world.stands.get(), "the head was read on the second try and is the approved one");
  }

  @Test
  void reviewOfTheCoveredHeadIsDecidedAtOnceWhileTheWorkerDoesSomethingElse()
      throws InterruptedException {
    var world = world();
    world.limiter.recordCompletion("o", "r", 1, "shaA");
    var reviewing = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(world.orchestrator.review(any()))
        .thenAnswer(
            call -> {
              reviewing.countDown();
              release.await(5, TimeUnit.SECONDS);
              return false;
            });
    world.dispatcher.dispatch(
        new ReviewOrchestrator.ReviewRequest(
            "o", "r", 1, "shaA", "title", "", "base", "main", 77L, 7L, true, "main"));
    assertTrue(reviewing.await(5, TimeUnit.SECONDS));

    // A worker runs for the pull request, with no withdrawal pending or running.
    assertEquals(
        ReviewDispatcher.RateWindowHold.NOT_KEPT,
        world.dispatcher.holdForRateWindow(request("shaA")));
    release.countDown();
    world.awaitIdle();
  }

  @Test
  void reviewIsLeftToAWithdrawalOnlyWhileOneIsPendingOrRunning() {
    var trigger = SpanContext.getInvalid();
    var idle = new ReviewDispatcher.PerPrState();
    assertFalse(idle.leaveToWithdrawal(request("shaA")));

    var pending = new ReviewDispatcher.PerPrState();
    pending.onWithdrawal(push("shaA"), trigger);
    assertTrue(pending.leaveToWithdrawal(request("shaA")));

    var running = new ReviewDispatcher.PerPrState();
    running.onWithdrawal(push("shaA"), trigger);
    running.takeNext();
    assertTrue(running.leaveToWithdrawal(request("shaA")));
    assertEquals(request("shaA"), running.endWithdrawal());
    assertNull(running.endWithdrawal());
    assertFalse(running.leaveToWithdrawal(request("shaA")));

    var retired = new ReviewDispatcher.PerPrState();
    retired.onWithdrawal(push("shaA"), trigger);
    retired.markRetired();
    assertFalse(retired.leaveToWithdrawal(request("shaA")));
  }

  @Test
  void workerShutDownWhileItWaitsToTryAgainStopsAndLeavesTheWithdrawalOwed()
      throws InterruptedException {
    var world = world();
    world.fail(Point.LISTING, Integer.MAX_VALUE);
    // The dispatcher as it ships, with the real wait between attempts.
    var executor = Executors.newSingleThreadExecutor();
    var dispatcher =
        new ReviewDispatcher(
            executor,
            world.orchestrator,
            world.limiter,
            new AutoReviewSlots(4, 50),
            world.deferred,
            world.skipEmitter,
            world.ciHoldRevisit,
            world.approvalOnPush,
            mock(RunningReviewCoverage.class),
            OpenTelemetry.noop());

    assertTrue(dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    verify(world.reviewClient, timeout(5000)).listReviews("auth", ACCEPT, "o", "r", 1);
    executor.shutdownNow();

    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    verify(world.reviewClient, times(1)).listReviews("auth", ACCEPT, "o", "r", 1);
    assertTrue(dispatcher.owesWithdrawal("o", "r", 1));
    // An executor that takes no more work says so, and the withdrawal stays owed.
    assertFalse(dispatcher.retryOwedWithdrawal("o", "r", 1));
    assertTrue(dispatcher.owesWithdrawal("o", "r", 1));
  }

  @Test
  void withdrawalRightBeforeAReviewMakesOneAttemptAndLeavesTheRestForAfterIt() {
    var world = world();
    world.fail(Point.LISTING, 2);
    var worker = new AtomicBoolean();
    var testThread = Thread.currentThread();
    var rateLimiter = mock(AutoReviewRateLimiter.class);
    // The push arrives after the worker took the review and before the review starts, which is
    // where a repository slot can be held.
    var dispatcher = new AtomicReference<ReviewDispatcher>();
    when(rateLimiter.hold("o", "r", 1, "shaA"))
        .thenAnswer(
            call -> {
              if (Thread.currentThread() != testThread && worker.compareAndSet(false, true)) {
                assertTrue(dispatcher.get().dispatchApprovalWithdrawal(push("shaB")));
              }
              return AutoReviewRateLimiter.Hold.NONE;
            });
    var pausesBeforeTheReview = new AtomicInteger(-1);
    when(world.orchestrator.review(any()))
        .thenAnswer(
            call -> {
              pausesBeforeTheReview.set(world.pauses.size());
              return true;
            });
    dispatcher.set(
        new ReviewDispatcher(
            world.executor,
            world.orchestrator,
            rateLimiter,
            new AutoReviewSlots(1, 1),
            world.deferred,
            world.skipEmitter,
            world.ciHoldRevisit,
            world.approvalOnPush,
            mock(RunningReviewCoverage.class),
            OpenTelemetry.noop()));
    dispatcher.get().pauseWithdrawalRetriesWith(world.pauses::add);

    assertTrue(dispatcher.get().dispatch(request("shaA")));

    verify(world.orchestrator, timeout(5000)).review(request("shaA"));
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.get().stateCount() > 0 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    // No wait while the slot was held; the run after the review tried again and concluded.
    assertEquals(0, pausesBeforeTheReview.get());
    assertEquals(List.of(ReviewDispatcher.WITHDRAWAL_RETRY_DELAYS.getFirst()), world.pauses);
    assertFalse(world.stands.get());
    assertFalse(dispatcher.get().owesWithdrawal("o", "r", 1));
  }

  @Test
  void aStoredRoundKeepsThatItWasHeldThroughEveryCopyOfIt() {
    var held =
        new ReviewResponse(List.of(), List.of(), null).asRecorded(List.of(), List.of(), true);

    assertTrue(held.heldForUnreadableRound());
    assertTrue(held.withFindings(List.of()).heldForUnreadableRound());
    assertTrue(held.withClosedEarlierRound(List.of()).heldForUnreadableRound());
    assertTrue(held.withLinkedIssueCriteria(List.of()).heldForUnreadableRound());
    assertFalse(held.asRecorded(List.of(), List.of(), false).heldForUnreadableRound());
  }

  @Test
  void withdrawalInterruptedByAnErrorOnItsWorkerIsStillOwedAndRunsBeforeTheNextReview() {
    var approvalOnPush = mock(ApprovalOnPush.class);
    var orchestrator = mock(ReviewOrchestrator.class);
    when(orchestrator.review(any())).thenReturn(true);
    var rateLimiter = mock(AutoReviewRateLimiter.class);
    when(rateLimiter.hold(anyString(), anyString(), anyInt(), any()))
        .thenReturn(AutoReviewRateLimiter.Hold.NONE);
    var world = world();
    var dispatcher =
        new ReviewDispatcher(
            world.executor,
            orchestrator,
            rateLimiter,
            new AutoReviewSlots(4, 50),
            world.deferred,
            world.skipEmitter,
            world.ciHoldRevisit,
            approvalOnPush,
            mock(RunningReviewCoverage.class),
            OpenTelemetry.noop());
    // Not a RuntimeException: nothing catches it, and it ends the pull request's worker.
    doThrow(new StackOverflowError("simulated")).doNothing().when(approvalOnPush).withdraw(any());

    assertTrue(dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.stateCount() > 0 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(0, dispatcher.stateCount());
    assertTrue(dispatcher.owesWithdrawal("o", "r", 1), "written down before it ran");

    assertTrue(dispatcher.dispatch(request("shaB")));

    verify(orchestrator, timeout(5000)).review(request("shaB"));
    var order = inOrder(approvalOnPush, orchestrator);
    order.verify(approvalOnPush, times(2)).withdraw(push("shaB"));
    order.verify(orchestrator).review(request("shaB"));
    assertFalse(dispatcher.owesWithdrawal("o", "r", 1));
  }

  @Test
  void attemptSaysWhyItDidNotConcludeAndWarnsWithThePullRequest() {
    var listing = world();
    listing.fail(Point.LISTING, 1);
    var auth = world();
    auth.fail(Point.AUTH, 1);
    var head = world();
    head.fail(Point.HEAD, 1);
    var dismissal = world();
    dismissal.fail(Point.DISMISS, 1);
    var refused = world();
    when(refused.reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString()))
        .thenThrow(new WebApplicationException(403));

    try (var log = CapturedLog.of(ApprovalOnPush.class)) {
      assertEquals(Unconcluded.FAILED, reasonOf(listing));
      assertEquals(Unconcluded.FAILED, reasonOf(auth));
      assertEquals(Unconcluded.HEAD_UNREAD, reasonOf(head));
      assertEquals(Unconcluded.FAILED, reasonOf(dismissal));
      assertEquals(Unconcluded.REFUSED, reasonOf(refused));

      var warnings = log.at(Level.WARNING);
      assertEquals(5, warnings.size(), warnings.toString());
      for (var warning : warnings) {
        assertTrue(warning.contains("o/r #1"), warning);
        assertTrue(warning.contains("stays owed"), warning);
      }
    }
    assertTrue(head.stands.get(), "an unread head dismisses nothing on that attempt");
  }

  private static Unconcluded reasonOf(World world) {
    return assertThrows(NotConcluded.class, () -> world.approvalOnPush.withdraw(push("shaB")))
        .reason();
  }

  @Test
  void readThatIsKnownToBeIncompleteNeverConcludesWhateverElseItShows() throws Exception {
    // Past the read limit, with the read of the bot's own approvals failing every time.
    var nothingSeen = world();
    nothingSeen.fail(Point.BY_AUTHOR, Integer.MAX_VALUE);
    assertEquals(Unconcluded.FAILED, reasonOf(nothingSeen));
    verify(nothingSeen.prClient, never()).getPullRequest(any(), any(), any(), any(), anyInt());

    // An approval of the head is in the listing: it is kept, and still nothing says it is the
    // only one.
    var approvalOfHead = world();
    approvalOfHead.fail(Point.BY_AUTHOR, Integer.MAX_VALUE);
    approvalOfHead.head = "shaA";
    listingAtTheLimitWith(approvalOfHead, review(1L, "APPROVED", BOT));
    assertEquals(Unconcluded.FAILED, reasonOf(approvalOfHead));
    assertTrue(approvalOfHead.stands.get());

    // An approval of another commit is in the listing: it is dismissed, and the same holds.
    var approvalOfAnother = world();
    approvalOfAnother.fail(Point.BY_AUTHOR, Integer.MAX_VALUE);
    listingAtTheLimitWith(approvalOfAnother, review(1L, "APPROVED", BOT));
    assertEquals(Unconcluded.FAILED, reasonOf(approvalOfAnother));
    assertFalse(approvalOfAnother.stands.get());

    var headUnconfirmed = world();
    headUnconfirmed.fail(Point.BY_AUTHOR, Integer.MAX_VALUE);
    assertEquals(
        Unconcluded.FAILED,
        assertThrows(
                NotConcluded.class,
                () -> headUnconfirmed.approvalOnPush.withdrawWithHeadUnconfirmed(push("shaB")))
            .reason());
  }

  private static void listingAtTheLimitWith(
      World world, GitHubReviewClient.ReviewResponse approval) {
    var reviews =
        new ArrayList<>(
            Collections.nCopies(
                ReviewListing.MAX_LISTED_REVIEWS - 1, review(9_000L, "COMMENTED", "someone")));
    reviews.add(approval);
    when(world.reviewClient.listReviews("auth", ACCEPT, "o", "r", 1)).thenReturn(reviews);
  }

  @Test
  void dismissalWithTheHeadUnconfirmedFindsNothingToDoWhenNoApprovalStands() {
    var world = world();
    world.stands.set(false);

    world.approvalOnPush.withdrawWithHeadUnconfirmed(push("shaB"));

    assertEquals(List.of(), world.dismissalReasons);
    verify(world.prClient, never()).getPullRequest(any(), any(), any(), any(), anyInt());
  }

  @Test
  void readSaysWhetherEveryApprovalOfTheBotsIsKnownToBeInIt() throws Exception {
    var below = world();
    assertTrue(listing(below).read("auth", "o", "r", 1).approvalsComplete());

    var atTheLimit = world();
    atTheLimit.atTheReadLimit = true;
    var read = listing(atTheLimit).read("auth", "o", "r", 1);
    assertTrue(read.approvalsComplete());
    assertEquals(ReviewListing.MAX_LISTED_REVIEWS + 1, read.reviews().size());
    assertEquals(read.reviews(), listing(atTheLimit).list("auth", "o", "r", 1));

    var loginUnread = world();
    loginUnread.fail(Point.BY_AUTHOR, 1);
    assertFalse(listing(loginUnread).read("auth", "o", "r", 1).approvalsComplete());

    var approvalWithoutAnId = world();
    approvalWithoutAnId.atTheReadLimit = true;
    when(approvalWithoutAnId.graphQLClient.execute(eq("auth"), any()))
        .thenReturn(
            new ObjectMapper()
                .readTree(
                    """
                    {"data":{"repository":{"pullRequest":{"reviews":{"nodes":[
                      {"fullDatabaseId":null,"commit":{"oid":"shaA"}}]},
                      "dismissed":{"nodes":[{"fullDatabaseId":null,"commit":{"oid":"sha0"}}]},
                      "pending":null}}}}"""));
    assertFalse(listing(approvalWithoutAnId).read("auth", "o", "r", 1).approvalsComplete());

    // A dismissed or a pending review that was not read says nothing about the approvals.
    var onlyTheOthersUnread = world();
    onlyTheOthersUnread.atTheReadLimit = true;
    when(onlyTheOthersUnread.graphQLClient.execute(eq("auth"), any()))
        .thenReturn(
            new ObjectMapper()
                .readTree(
                    """
                    {"data":{"repository":{"pullRequest":{"reviews":{"nodes":[]},
                      "dismissed":{"nodes":[{"fullDatabaseId":null,"commit":{"oid":"sha0"}}]},
                      "pending":null}}}}"""));
    assertTrue(listing(onlyTheOthersUnread).read("auth", "o", "r", 1).approvalsComplete());
  }

  private static ReviewListing listing(World world) {
    return new ReviewListing(world.reviewClient, world.graphQLClient, BotIdentity.of(BOT));
  }

  @Test
  void pendingReviewFoundOutsideTheListingIsLoggedTheFirstTimeOnly() throws Exception {
    var world = world();
    world.atTheReadLimit = true;
    when(world.graphQLClient.execute(eq("auth"), any()))
        .thenReturn(
            new ObjectMapper()
                .readTree(
                    """
                    {"data":{"repository":{"pullRequest":{"reviews":{"nodes":[]},
                      "dismissed":{"nodes":[]},"pending":{"nodes":[
                        {"fullDatabaseId":"5","commit":{"oid":"shaA"}}]}}}}}"""));
    var listing = listing(world);

    try (var log = CapturedLog.of(ReviewListing.class)) {
      listing.read("auth", "o", "r", 1);
      listing.read("auth", "o", "r", 1);

      var found =
          log.at(Level.INFO).stream()
              .filter(line -> line.startsWith("Found a pending review"))
              .toList();
      assertEquals(1, found.size(), found.toString());
      assertTrue(found.getFirst().contains("by author and state"), found.getFirst());
    }
  }

  @Test
  void owedWithdrawalsAreBoundedAndTheOneOwedLongestIsDroppedWithAWarning() {
    var owed = new OwedWithdrawals(2);
    var first = new ReviewDispatcher.PrKey("o", "r", 1);
    var second = new ReviewDispatcher.PrKey("o", "r", 2);
    var third = new ReviewDispatcher.PrKey("o", "r", 3);

    try (var log = CapturedLog.of(OwedWithdrawals.class)) {
      owed.owe(first, push("sha1"), null);
      owed.owe(second, push("sha2"), null);
      assertEquals(List.of(), log.at(Level.WARNING));
      owed.owe(third, push("sha3"), null);

      assertEquals(2, owed.size());
      assertNull(owed.owedFor(first));
      assertEquals(push("sha3"), owed.owedFor(third).push());
      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().endsWith("[2, o, r, 1]"), warnings.getFirst());
    }
    assertEquals(10_000, OwedWithdrawals.MAX_OWED);
    assertEquals(0, new OwedWithdrawals().size());
  }

  @Test
  void owedWithdrawalKeepsTheReviewLeftToItUntilItIsSettled() {
    var owed = new OwedWithdrawals(2);
    var key = new ReviewDispatcher.PrKey("o", "r", 1);

    assertNull(owed.owe(key, push("sha1"), null).skippedAsCovered());
    assertEquals(request("sha1"), owed.owe(key, push("sha1"), request("sha1")).skippedAsCovered());
    // A later run for another event still carries it, and a newer one replaces it.
    assertEquals(request("sha1"), owed.owe(key, push("sha2"), null).skippedAsCovered());
    assertEquals(request("sha2"), owed.owe(key, push("sha2"), request("sha2")).skippedAsCovered());

    owed.settle(key);

    assertNull(owed.owedFor(key));
    assertNull(owed.owe(key, push("sha3"), null).skippedAsCovered());
  }
}
