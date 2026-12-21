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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubWriteBudget;
import dev.thiagogonzaga.thrillhousebot.github.RetryBudgets;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.ApprovalOnPush.NotConcluded;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.opentelemetry.api.OpenTelemetry;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A withdrawal of the bot's approval is concluded only by something that was established. A run
 * that does not conclude is made again by time alone, a bounded number of times, and then given up
 * with a warning. Apart from {@link ApprovalOnPushTest} because these call what that added.
 */
class ApprovalWithdrawalRetriesTest {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String BOT = "thrillhousebot";
  private static final long WINDOW_MS = 60_000;

  /** The push to {@code shaB} that the withdrawals below answer. */
  private static final ApprovalOnPush.Push PUSH_TO_B = push("shaB");

  /** A timing a test drives: its own wait between two attempts, and its own clock. */
  private static WithdrawalTiming timing(Predicate<Duration> pause, LongSupplier clock) {
    return new WithdrawalTiming() {
      @Override
      public boolean pause(Duration delay) {
        return pause.test(delay);
      }

      @Override
      public long now() {
        return clock.getAsLong();
      }
    };
  }

  private static final int ATTEMPTS_A_RUN = 1 + ReviewDispatcher.WITHDRAWAL_RETRY_DELAYS.size();

  private static final int RUNS_A_PUSH = 1 + WithdrawalRetries.BACKOFF.size();

  /** The most attempts one push can cost, whatever fails and whatever else happens: 15. */
  private static final int ATTEMPTS_A_PUSH = ATTEMPTS_A_RUN * RUNS_A_PUSH;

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

    /** What stands in for the wait between two attempts of a run; a test may replace it. */
    volatile Predicate<Duration> pause = pauses::add;

    final List<String> dismissalReasons = new CopyOnWriteArrayList<>();
    volatile String head = "shaB";
    volatile String state = "open";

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
              new PendingReviewGuard(),
              new StrandedThreads(reviewClient, BotIdentity.of(BOT), new WithdrawalTiming()));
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
                return GitHubPullRequestClient.PullRequestDetails.builder()
                    .title("t")
                    .body("b")
                    .head(new GitHubPullRequestClient.Ref(head))
                    .state(state)
                    .build();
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
      when(orchestrator.review(any())).thenAnswer(Reviews::posted);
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
              mock(HeldReviewDraftCheck.class),
              OpenTelemetry.noop(),
              timing(delay -> pause.test(delay), now::get));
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
      return TestMappers.strict()
          .readTree(
              "{\"data\":{\"repository\":{\"pullRequest\":{\"reviews\":{\"nodes\":["
                  + (stands.get() ? node : "")
                  + "],\"pageInfo\":{\"hasPreviousPage\":false}},\"dismissed\":{\"nodes\":["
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

    /** Lets the longest wait between two runs pass and runs what is due. */
    void laterRun() {
      now.addAndGet(WithdrawalRetries.BACKOFF.getLast().toMillis());
      dispatcher.retryDueWithdrawals();
      awaitIdle();
    }

    boolean waiting() {
      return dispatcher.hasWithdrawalsWaiting();
    }

    /** Asserts that nothing called GitHub more often than {@code attempts} attempts may. */
    void verifyCallsWithin(int attempts, String where) {
      verify(authClient, atMost(attempts).description(where)).getAuthHeader(77L, "r");
      verify(reviewClient, atMost(attempts).description(where))
          .listReviews("auth", ACCEPT, "o", "r", 1);
      verify(prClient, atMost(attempts).description(where))
          .getPullRequest("auth", ACCEPT, "o", "r", 1);
      verify(reviewClient, atMost(attempts).description(where))
          .dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString());
      // One login, and no older page of dismissed reviews in these answers.
      verify(graphQLClient, atMost(attempts).description(where)).execute(eq("auth"), any());
    }
  }

  private static GitHubReviewClient.ReviewResponse review(long id, String state, String login) {
    return GitHubReviewClient.ReviewResponse.builder(id)
        .body("")
        .state(state)
        .commitId("shaA")
        .user(new GitHubReviewClient.ReviewResponse.User(login))
        .build();
  }

  private static ApprovalOnPush.Push push(String sha) {
    return new ApprovalOnPush.Push("o", "r", 1, sha, 77L);
  }

  private static ReviewOrchestrator.ReviewRequest request(String sha) {
    return ReviewOrchestrator.ReviewRequest.builder("o", "r", 1)
        .commitSha(sha)
        .prTitle("title")
        .prDescription("")
        .baseSha("base")
        .defaultBranch("main")
        .installationId(77L)
        .repositoryId(7L)
        .baseRef("main")
        .build();
  }

  @Test
  void everyFailureEndsInExactlyOneOfConcludedWaitingOrGivenUpWithinTheStatedCalls() {
    // Failures that clear within the first run, within the later runs, and never.
    for (var point : Point.values()) {
      for (int failures : new int[] {1, 2, 3, 4, 7, 14, Integer.MAX_VALUE}) {
        var world = world();
        world.fail(point, failures);
        var where = point + " fails " + failures + " time(s)";

        try (var log = CapturedLog.of(WithdrawalRetries.class)) {
          // The only event for the push: no review follows it, and nothing else arrives.
          assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")), where);
          world.awaitIdle();
          boolean clearsInTheFirstRun = failures < ATTEMPTS_A_RUN;
          assertEquals(!clearsInTheFirstRun, world.waiting(), where);
          assertEquals(clearsInTheFirstRun, !world.stands.get(), where);

          int laterRuns = 0;
          while (world.waiting() && laterRuns < 10) {
            assertTrue(world.stands.get(), where + ": it waits because it was not dismissed");
            world.laterRun();
            laterRuns++;
          }

          boolean clears = failures < ATTEMPTS_A_PUSH;
          assertFalse(world.waiting(), where);
          assertEquals(clears, !world.stands.get(), where);
          assertTrue(laterRuns <= WithdrawalRetries.BACKOFF.size(), where);
          world.verifyCallsWithin(ATTEMPTS_A_PUSH, where);
          // One warning a run that did not conclude, the last of them the one that gives up.
          var warnings = log.at(Level.WARNING);
          assertEquals(clears ? laterRuns : RUNS_A_PUSH, warnings.size(), where + warnings);
          assertEquals(
              clears ? 0 : 1,
              warnings.stream().filter(warning -> warning.contains("is given up")).count(),
              where);
          warnings.forEach(
              warning -> assertTrue(warning.contains("[o, r, 1, shaB"), where + warning));
        }
      }
    }
    assertEquals(15, ATTEMPTS_A_PUSH);
  }

  @Test
  void onlyTimeBringsAWaitingWithdrawalBackAndTheWaitsGrow() {
    var world = world();
    world.fail(Point.LISTING, Integer.MAX_VALUE);
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();
    verify(world.reviewClient, times(ATTEMPTS_A_RUN)).listReviews("auth", ACCEPT, "o", "r", 1);
    assertEquals(ReviewDispatcher.WITHDRAWAL_RETRY_DELAYS, world.pauses);

    int runs = 1;
    for (var wait : WithdrawalRetries.BACKOFF) {
      // Not before its time, however often the timer looks; then once.
      world.now.addAndGet(wait.toMillis() - 1);
      world.dispatcher.retryDueWithdrawals();
      world.dispatcher.retryDueWithdrawals();
      world.awaitIdle();
      verify(world.reviewClient, times(runs * ATTEMPTS_A_RUN))
          .listReviews("auth", ACCEPT, "o", "r", 1);
      world.now.addAndGet(1);
      world.dispatcher.retryDueWithdrawals();
      world.dispatcher.retryDueWithdrawals();
      world.awaitIdle();
      runs++;
      verify(world.reviewClient, times(runs * ATTEMPTS_A_RUN))
          .listReviews("auth", ACCEPT, "o", "r", 1);
    }

    assertFalse(world.waiting(), "given up after the last of them");
    assertFalse(world.dispatcher.hasWithdrawalsWaiting());
    world.laterRun();
    verify(world.reviewClient, times(ATTEMPTS_A_PUSH)).listReviews("auth", ACCEPT, "o", "r", 1);
    assertTrue(world.stands.get());
    assertEquals(
        WithdrawalRetries.BACKOFF,
        List.of(
            Duration.ofMinutes(1),
            Duration.ofMinutes(5),
            Duration.ofMinutes(15),
            Duration.ofMinutes(30)));
  }

  @Test
  void dismissalGitHubRefusesForWantOfPermissionIsFinalForTheHeadAndNeverTriedAgain() {
    var world = world();
    when(world.reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString()))
        .thenThrow(new WebApplicationException(403));

    try (var refusals = CapturedLog.of(ApprovalWithdrawals.class);
        var retries = CapturedLog.of(WithdrawalRetries.class)) {
      assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
      world.awaitIdle();
      // However long it is left and however often the timer looks, nothing calls GitHub again.
      for (int tick = 0; tick < 200; tick++) {
        world.laterRun();
      }

      // One warning in all, the one that names the approval GitHub would not let go.
      assertEquals(1, refusals.at(Level.WARNING).size(), refusals.at(Level.WARNING).toString());
      assertEquals(List.of(), retries.at(Level.WARNING));
    }
    assertFalse(world.waiting());
    assertEquals(List.of(), world.pauses);
    world.verifyCallsWithin(1, "HTTP 403");
    assertTrue(world.stands.get());
  }

  @Test
  void dismissalGitHubAnswersAboutTheOneReviewIsTriedAgainOnAFreshListing() {
    // The two answers GitHub documents for a dismissal: about one review, or a proxy's.
    for (int status : new int[] {404, 422}) {
      // The answer was passing: the next attempt dismisses.
      var passing = world();
      passing.fail(Point.DISMISS, 1);
      when(passing.reviewClient.dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString()))
          .thenThrow(new WebApplicationException(status))
          .thenAnswer(
              call -> {
                passing.stands.set(false);
                return null;
              });
      assertTrue(passing.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
      passing.awaitIdle();
      assertFalse(passing.stands.get(), "HTTP " + status);
      assertFalse(passing.waiting());
      verify(passing.reviewClient, times(2)).listReviews("auth", ACCEPT, "o", "r", 1);

      // The review was dismissed by someone else meanwhile: the fresh listing shows it, and the
      // withdrawal concludes without another dismissal.
      var gone = world();
      when(gone.reviewClient.dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString()))
          .thenAnswer(
              call -> {
                gone.stands.set(false);
                throw new WebApplicationException(status);
              });
      assertTrue(gone.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
      gone.awaitIdle();
      assertFalse(gone.waiting(), "HTTP " + status);
      verify(gone.reviewClient, times(1))
          .dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString());

      // The answer never changes: tried within the bound, then given up with a warning.
      var stuck = world();
      when(stuck.reviewClient.dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString()))
          .thenThrow(new WebApplicationException(status));
      try (var log = CapturedLog.of(WithdrawalRetries.class)) {
        assertTrue(stuck.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
        stuck.awaitIdle();
        assertTrue(stuck.waiting(), "HTTP " + status);
        for (int run = 0; run < 10; run++) {
          stuck.laterRun();
        }
        assertFalse(stuck.waiting());
        assertTrue(log.at(Level.WARNING).getLast().contains("is given up"));
      }
      stuck.verifyCallsWithin(ATTEMPTS_A_PUSH, "HTTP " + status);
    }
  }

  @Test
  void refusalDoesNotConcludeAWithdrawalWhoseReadWasNotComplete() {
    // Past the read limit the by-author read fails, so an approval outside the listing was never
    // read. One inside it is refused.
    var world = world();
    world.fail(Point.BY_AUTHOR, Integer.MAX_VALUE);
    var listed =
        new ArrayList<>(
            Collections.nCopies(
                ReviewListing.MAX_LISTED_REVIEWS - 2, review(9_000L, "COMMENTED", "someone")));
    listed.add(review(1L, "APPROVED", BOT));
    listed.add(review(2L, "APPROVED", BOT));
    when(world.reviewClient.listReviews("auth", ACCEPT, "o", "r", 1)).thenReturn(listed);
    when(world.reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString()))
        .thenThrow(new WebApplicationException(403));

    assertThrows(NotConcluded.class, () -> world.approvalOnPush.withdraw(PUSH_TO_B));

    // The refusal still stops the walk: the older approval is not tried in this attempt.
    verify(world.reviewClient, times(1))
        .dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), anyLong(), anyString());
    verify(world.reviewClient)
        .dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(2L), anyString());

    // And the run is made again later, since nothing was established.
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();
    assertTrue(world.waiting());
  }

  @Test
  void refusalConcludesAWithdrawalWhoseReadWasComplete() {
    var world = world();
    when(world.reviewClient.dismissReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString()))
        .thenThrow(new WebApplicationException(403));

    world.approvalOnPush.withdraw(push("shaB"));

    assertTrue(world.stands.get());
  }

  @Test
  void dismissalThatFailsWithoutAnAnswerFromGitHubIsTriedAgain() {
    for (var failure :
        List.of(
            new WebApplicationException(502),
            new WebApplicationException(429),
            new WebApplicationException(401),
            new WebApplicationException(404),
            new WebApplicationException(422),
            new WebApplicationException(408),
            new WebApplicationException(409),
            new WebApplicationException(
                Response.status(422)
                    .entity("{\"message\":\"You have exceeded a secondary rate limit\"}")
                    .build()),
            new WebApplicationException(Response.status(302).build()),
            new ProcessingException("timed out"))) {
      var world = world();
      var calls = new AtomicInteger();
      when(world.reviewClient.dismissReview(
              anyString(), anyString(), anyString(), anyString(), anyInt(), eq(1L), anyString()))
          .thenAnswer(
              call -> {
                if (calls.getAndIncrement() == 0) {
                  throw failure;
                }
                world.stands.set(false);
                return null;
              });

      assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
      world.awaitIdle();

      assertFalse(world.stands.get(), failure.toString());
      assertEquals(List.of(ReviewDispatcher.WITHDRAWAL_RETRY_DELAYS.getFirst()), world.pauses);
    }
  }

  // A closed pull request ends the matter whatever was read: also when the listing shows no
  // approval and the bot's own approvals past it could not be read.
  @Test
  void closedPullRequestEndsTheMatterWhenTheListingShowsNoApprovalAndWasNotReadInFull() {
    var closed = world();
    closed.state = "closed";
    closed.fail(Point.BY_AUTHOR, Integer.MAX_VALUE);

    assertTrue(closed.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    closed.awaitIdle();

    assertFalse(closed.waiting());
    assertTrue(closed.stands.get());
    verify(closed.reviewClient, times(1)).listReviews("auth", ACCEPT, "o", "r", 1);
  }

  // While it is open, a listing with no approval that was not read in full still concludes
  // nothing, and the pull request read costs no dismissal.
  @Test
  void openPullRequestWithNoApprovalListedAndAListingNotReadInFullIsTriedAgain() {
    var open = world();
    open.fail(Point.BY_AUTHOR, Integer.MAX_VALUE);

    assertTrue(open.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    open.awaitIdle();

    assertTrue(open.waiting());
    assertTrue(open.stands.get());
  }

  @Test
  void closedPullRequestKeepsItsApprovalAndCancelsWhatWaits() {
    // Closed or merged when the event is handled: the approval gates nothing there.
    var closed = world();
    closed.state = "closed";
    assertTrue(closed.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    closed.awaitIdle();
    assertTrue(closed.stands.get());
    assertFalse(closed.waiting());

    // Closed while a run waits to be made again: the later run finds it so and ends the matter.
    var closedSince = world();
    closedSince.fail(Point.LISTING, ATTEMPTS_A_RUN);
    assertTrue(closedSince.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    closedSince.awaitIdle();
    assertTrue(closedSince.waiting());
    closedSince.state = "CLOSED";

    closedSince.laterRun();

    assertTrue(closedSince.stands.get());
    assertFalse(closedSince.waiting());
    assertEquals(List.of(), closedSince.dismissalReasons);
    closedSince.laterRun();
    verify(closedSince.reviewClient, times(ATTEMPTS_A_RUN + 1))
        .listReviews("auth", ACCEPT, "o", "r", 1);
  }

  @Test
  void newerPushReplacesTheRunThatWaitsWithItsOwn() {
    var world = world();
    world.fail(Point.LISTING, ATTEMPTS_A_RUN);
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();
    assertTrue(world.waiting());

    world.head = "shaC";
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaC")));
    world.awaitIdle();

    assertFalse(world.waiting());
    assertEquals(
        List.of(ApprovalWithdrawals.approvalWithdrawnOnPushMessage(BotIdentity.of(BOT), "shaC")),
        world.dismissalReasons);
    // The run that waited for the older push is gone with it.
    world.laterRun();
    verify(world.reviewClient, times(ATTEMPTS_A_RUN + 1)).listReviews("auth", ACCEPT, "o", "r", 1);
  }

  @Test
  void newerPushThatFailsTooStartsItsOwnCountOfLaterRuns() {
    var world = world();
    world.fail(Point.LISTING, Integer.MAX_VALUE);
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();
    world.laterRun();
    world.laterRun();

    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaC")));
    world.awaitIdle();

    int laterRuns = 0;
    while (world.waiting() && laterRuns < 10) {
      world.laterRun();
      laterRuns++;
    }
    assertEquals(WithdrawalRetries.BACKOFF.size(), laterRuns);
  }

  @Test
  void waitBetweenAttemptsThatIsInterruptedEndsTheRunWhichThenWaitsForItsTime() {
    var world = world();
    world.fail(Point.HEAD, Integer.MAX_VALUE);
    world.pause = delay -> false;

    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();

    assertTrue(world.waiting());
    assertTrue(world.stands.get());
    verify(world.prClient, times(1)).getPullRequest("auth", ACCEPT, "o", "r", 1);
  }

  @Test
  void headThatIsNeverReadDismissesNothingHoweverOftenItIsTried() {
    // An event for another commit, and one for the very commit the bot approved.
    for (var eventSha : List.of("shaB", "shaA")) {
      var world = world();
      world.fail(Point.HEAD, Integer.MAX_VALUE);

      assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push(eventSha)));
      world.awaitIdle();
      for (int run = 0; run < 10; run++) {
        world.laterRun();
      }

      verify(world.prClient, times(ATTEMPTS_A_PUSH)).getPullRequest("auth", ACCEPT, "o", "r", 1);
      assertTrue(world.stands.get(), "no approval is dismissed on the strength of a failed read");
      assertEquals(List.of(), world.dismissalReasons);
      assertFalse(world.waiting(), "given up");
    }
  }

  @Test
  void attemptThatEstablishesNothingSaysSoWhereverItFailsAndDismissesNothingItShouldNot() {
    for (var point : Point.values()) {
      var world = world();
      world.fail(point, 1);

      var failure =
          assertThrows(NotConcluded.class, () -> world.approvalOnPush.withdraw(PUSH_TO_B));

      assertTrue(failure.getMessage().contains("o/r #1"), failure.getMessage());
      assertTrue(failure.getMessage().contains("shaB"), failure.getMessage());
      assertTrue(world.stands.get(), point.toString());
    }
    // A pull request that comes back empty, or without a head, is a read that failed too.
    var empty = world();
    when(empty.prClient.getPullRequest("auth", ACCEPT, "o", "r", 1)).thenReturn(null);
    assertThrows(NotConcluded.class, () -> empty.approvalOnPush.withdraw(PUSH_TO_B));
    var headless = world();
    headless.head = " ";
    assertThrows(NotConcluded.class, () -> headless.approvalOnPush.withdraw(PUSH_TO_B));
    var noRef = world();
    when(noRef.prClient.getPullRequest("auth", ACCEPT, "o", "r", 1))
        .thenReturn(
            GitHubPullRequestClient.PullRequestDetails.builder().title("t").body("b").build());
    assertThrows(NotConcluded.class, () -> noRef.approvalOnPush.withdraw(PUSH_TO_B));
    assertTrue(empty.stands.get() && headless.stands.get() && noRef.stands.get());
  }

  @Test
  void readThatIsKnownToBeIncompleteNeverConcludesWhateverElseItShows() {
    // Past the read limit, with the read of the bot's own approvals failing every time.
    var nothingSeen = world();
    nothingSeen.fail(Point.BY_AUTHOR, Integer.MAX_VALUE);
    assertThrows(NotConcluded.class, () -> nothingSeen.approvalOnPush.withdraw(PUSH_TO_B));
    // The pull request is read once, only to tell whether it is closed, which would end the matter.
    verify(nothingSeen.prClient, times(1)).getPullRequest(any(), any(), any(), any(), anyInt());

    // An approval of the head is in the listing: it is kept, and still nothing says it is the
    // only one.
    var approvalOfHead = world();
    approvalOfHead.fail(Point.BY_AUTHOR, Integer.MAX_VALUE);
    approvalOfHead.head = "shaA";
    listingAtTheLimitWith(approvalOfHead, review(1L, "APPROVED", BOT));
    assertThrows(NotConcluded.class, () -> approvalOfHead.approvalOnPush.withdraw(PUSH_TO_B));
    assertTrue(approvalOfHead.stands.get());

    // An approval of another commit is in the listing: it is dismissed, and the same holds.
    var approvalOfAnother = world();
    approvalOfAnother.fail(Point.BY_AUTHOR, Integer.MAX_VALUE);
    listingAtTheLimitWith(approvalOfAnother, review(1L, "APPROVED", BOT));
    assertThrows(NotConcluded.class, () -> approvalOfAnother.approvalOnPush.withdraw(PUSH_TO_B));
    assertFalse(approvalOfAnother.stands.get());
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
  void rateWindowAnswersForACoveredHeadWithoutWaitingForAWithdrawal() throws InterruptedException {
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
              return Reviews.notPosted();
            });
    world.dispatcher.dispatch(
        ReviewOrchestrator.ReviewRequest.builder("o", "r", 1)
            .commitSha("shaA")
            .prTitle("title")
            .prDescription("")
            .baseSha("base")
            .defaultBranch("main")
            .installationId(77L)
            .repositoryId(7L)
            .manualTrigger(true)
            .baseRef("main")
            .build());
    assertTrue(reviewing.await(5, TimeUnit.SECONDS));
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaA")));

    // Decided when the event arrives, as before: nothing is carried to be queued again later.
    assertEquals("NOT_KEPT", world.dispatcher.holdForRateWindow(request("shaA")).name());
    release.countDown();
    world.awaitIdle();
    verify(world.orchestrator, times(1)).review(any());
  }

  @Test
  void withdrawalThatArrivesAsAReviewIsTakenRunsInFullBeforeAnySlotIsHeld() {
    var world = world();
    world.fail(Point.LISTING, 2);
    var worker = new AtomicBoolean();
    var testThread = Thread.currentThread();
    var rateLimiter = mock(AutoReviewRateLimiter.class);
    var slots = new AutoReviewSlots(1, 1);
    var dispatcher = new AtomicReference<ReviewDispatcher>();
    // The push arrives after the worker took the review and before the review starts.
    when(rateLimiter.hold("o", "r", 1, "shaA"))
        .thenAnswer(
            call -> {
              if (Thread.currentThread() != testThread && worker.compareAndSet(false, true)) {
                assertTrue(dispatcher.get().dispatchApprovalWithdrawal(push("shaB")));
              }
              return AutoReviewRateLimiter.Hold.NONE;
            });
    var slotsHeldWhileWaiting = new CopyOnWriteArrayList<Integer>();
    var dismissedBeforeTheReview = new AtomicBoolean();
    when(world.orchestrator.review(any()))
        .thenAnswer(
            call -> {
              dismissedBeforeTheReview.set(!world.stands.get());
              return Reviews.posted(call);
            });
    dispatcher.set(
        new ReviewDispatcher(
            world.executor,
            world.orchestrator,
            rateLimiter,
            slots,
            world.deferred,
            world.skipEmitter,
            world.ciHoldRevisit,
            world.approvalOnPush,
            mock(RunningReviewCoverage.class),
            mock(HeldReviewDraftCheck.class),
            OpenTelemetry.noop(),
            timing(
                delay -> {
                  slotsHeldWhileWaiting.add(slots.running(77L, 7L));
                  return true;
                },
                world.now::get)));

    assertTrue(dispatcher.get().dispatch(request("shaA")));

    verify(world.orchestrator, timeout(5000)).review(request("shaA"));
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.get().stateCount() > 0 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    // Both waits of the run were made with no repository slot held, and the run concluded
    // before the review started.
    assertEquals(List.of(0, 0), slotsHeldWhileWaiting);
    assertTrue(dismissedBeforeTheReview.get());
    assertFalse(dispatcher.get().hasWithdrawalsWaiting());
  }

  @Test
  void withdrawalThatWaitedOnAWorkerAnErrorEndsIsRunAgainLater() throws InterruptedException {
    var world = world();
    var reviewing = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(world.orchestrator.review(any()))
        .thenAnswer(
            call -> {
              reviewing.countDown();
              release.await(5, TimeUnit.SECONDS);
              // Not a RuntimeException: it ends the worker, with the withdrawal still queued.
              throw new StackOverflowError("simulated");
            });
    world.dispatcher.dispatch(
        ReviewOrchestrator.ReviewRequest.builder("o", "r", 1)
            .commitSha("shaA")
            .prTitle("title")
            .prDescription("")
            .baseSha("base")
            .defaultBranch("main")
            .installationId(77L)
            .repositoryId(7L)
            .manualTrigger(true)
            .baseRef("main")
            .build());
    assertTrue(reviewing.await(5, TimeUnit.SECONDS));
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));

    release.countDown();
    world.awaitIdle();

    assertTrue(world.stands.get());
    assertTrue(world.waiting(), "not dropped with the worker, and not left under way");
    world.laterRun();
    assertFalse(world.stands.get());
    assertFalse(world.waiting());
  }

  /**
   * #1799: a withdrawal's listing and dismissals repeat a server error, so every attempt of one run
   * waits on one ledger. A run whose first attempt spent the budget does not wait again in the
   * next, and the ledger ends with the run.
   */
  @Test
  void theAttemptsOfOneRunShareOneRetryBudget() {
    var approvalOnPush = mock(ApprovalOnPush.class);
    var world = world();
    var budget = Duration.ofMinutes(5);
    var timing =
        new WithdrawalTiming(budget) {
          @Override
          public boolean pause(Duration delay) {
            return world.pauses.add(delay);
          }

          @Override
          public long now() {
            return world.now.get();
          }
        };
    var dispatcher =
        new ReviewDispatcher(
            world.executor,
            world.orchestrator,
            world.limiter,
            new AutoReviewSlots(4, 50),
            world.deferred,
            world.skipEmitter,
            world.ciHoldRevisit,
            approvalOnPush,
            mock(RunningReviewCoverage.class),
            mock(HeldReviewDraftCheck.class),
            OpenTelemetry.noop(),
            timing);
    var seen = new java.util.concurrent.CopyOnWriteArrayList<Optional<Duration>>();
    doAnswer(
            _ -> {
              seen.add(GitHubWriteBudget.exhausted());
              // A listing GitHub failed throughout: its waits are past the whole budget.
              RetryBudgets.charge("reviews of o/r #1", Duration.ofMinutes(10));
              throw new NotConcluded("not yet", null);
            })
        .when(approvalOnPush)
        .withdraw(any());

    assertTrue(dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    awaitNoState(dispatcher);

    assertEquals(
        List.of(Optional.empty(), Optional.of(budget), Optional.of(budget)), List.copyOf(seen));
  }

  @Test
  void theWithdrawalRetryBudgetIsTheConfiguredReviewBudget() {
    var config = mock(ThrillhouseConfig.class);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(github);
    when(github.writeRetryBudget()).thenReturn(Duration.ofMinutes(3));

    assertEquals(Duration.ofMinutes(3), new WithdrawalTiming(config).retryBudget());
    assertEquals(Duration.ZERO, new WithdrawalTiming().retryBudget());
  }

  @Test
  void runThatAnErrorEndsOnItsWorkerWaitsToBeMadeAgain() {
    var approvalOnPush = mock(ApprovalOnPush.class);
    var world = world();
    var dispatcher =
        new ReviewDispatcher(
            world.executor,
            world.orchestrator,
            world.limiter,
            new AutoReviewSlots(4, 50),
            world.deferred,
            world.skipEmitter,
            world.ciHoldRevisit,
            approvalOnPush,
            mock(RunningReviewCoverage.class),
            mock(HeldReviewDraftCheck.class),
            OpenTelemetry.noop(),
            timing(world.pauses::add, world.now::get));
    // Not a RuntimeException: nothing catches it, and it ends the pull request's worker.
    doThrow(new StackOverflowError("simulated")).doNothing().when(approvalOnPush).withdraw(any());

    assertTrue(dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    awaitNoState(dispatcher);
    assertTrue(dispatcher.hasWithdrawalsWaiting());

    world.now.addAndGet(WithdrawalRetries.BACKOFF.getFirst().toMillis());
    dispatcher.retryDueWithdrawals();
    awaitNoState(dispatcher);

    verify(approvalOnPush, times(2)).withdraw(push("shaB"));
    assertFalse(dispatcher.hasWithdrawalsWaiting());
  }

  @Test
  void failureTheWithdrawalDidNotExpectIsNotTriedAgainAtOnceButWaitsForItsTime() {
    var approvalOnPush = mock(ApprovalOnPush.class);
    var world = world();
    var dispatcher =
        new ReviewDispatcher(
            world.executor,
            world.orchestrator,
            world.limiter,
            new AutoReviewSlots(4, 50),
            world.deferred,
            world.skipEmitter,
            world.ciHoldRevisit,
            approvalOnPush,
            mock(RunningReviewCoverage.class),
            mock(HeldReviewDraftCheck.class),
            OpenTelemetry.noop(),
            timing(world.pauses::add, world.now::get));
    doThrow(new IllegalStateException("a defect")).when(approvalOnPush).withdraw(any());

    assertTrue(dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    awaitNoState(dispatcher);

    verify(approvalOnPush, times(1)).withdraw(push("shaB"));
    assertEquals(List.of(), world.pauses);
    assertTrue(dispatcher.hasWithdrawalsWaiting());
  }

  @Test
  void dueRunTheExecutorTurnsAwayCountsAsARunThatDidNotConclude() throws InterruptedException {
    var world = world();
    world.fail(Point.LISTING, Integer.MAX_VALUE);
    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    world.awaitIdle();
    world.executor.shutdownNow();
    assertTrue(world.executor.awaitTermination(5, TimeUnit.SECONDS));

    try (var log = CapturedLog.of(WithdrawalRetries.class)) {
      for (int run = 0; run < 10; run++) {
        world.now.addAndGet(WithdrawalRetries.BACKOFF.getLast().toMillis());
        world.dispatcher.retryDueWithdrawals();
      }

      assertFalse(world.waiting(), "given up like any other");
      var warnings = log.at(Level.WARNING);
      assertEquals(WithdrawalRetries.BACKOFF.size(), warnings.size(), warnings.toString());
      assertTrue(warnings.getLast().contains("is given up"), warnings.getLast());
    }
    verify(world.reviewClient, times(ATTEMPTS_A_RUN)).listReviews("auth", ACCEPT, "o", "r", 1);
  }

  @Test
  void dueRunThatCannotBeQueuedGoesBackToWaitingAndTheOthersAreStillQueued()
      throws InterruptedException {
    var approvalOnPush = mock(ApprovalOnPush.class);
    doThrow(new NotConcluded("still failing", null)).when(approvalOnPush).withdraw(any());
    var world = world();
    var threads = Executors.newCachedThreadPool();
    var refuseTheNext = new AtomicBoolean();
    // An executor that fails one hand-over, the second of three, in a way nothing expects.
    var executor = mock(ExecutorService.class);
    var handedOver = new AtomicInteger();
    doAnswer(
            call -> {
              if (refuseTheNext.get() && handedOver.incrementAndGet() == 2) {
                throw new IllegalStateException("simulated");
              }
              threads.execute(call.getArgument(0));
              return null;
            })
        .when(executor)
        .execute(any());
    var dispatcher =
        new ReviewDispatcher(
            executor,
            world.orchestrator,
            world.limiter,
            new AutoReviewSlots(4, 50),
            world.deferred,
            world.skipEmitter,
            world.ciHoldRevisit,
            approvalOnPush,
            mock(RunningReviewCoverage.class),
            mock(HeldReviewDraftCheck.class),
            OpenTelemetry.noop(),
            timing(delay -> true, world.now::get));
    try {
      for (int pr = 1; pr <= 3; pr++) {
        dispatcher.dispatchApprovalWithdrawal(new ApprovalOnPush.Push("o", "r", pr, "sha", 77L));
      }
      awaitNoState(dispatcher);
      assertTrue(dispatcher.hasWithdrawalsWaiting());
      clearInvocations(approvalOnPush);

      refuseTheNext.set(true);
      world.now.addAndGet(WithdrawalRetries.BACKOFF.getFirst().toMillis());
      dispatcher.retryDueWithdrawals();
      awaitNoState(dispatcher);

      // Two ran; the one that could not be handed over is not stranded as under way.
      verify(approvalOnPush, times(2 * ATTEMPTS_A_RUN)).withdraw(any());
      assertTrue(dispatcher.hasWithdrawalsWaiting());
      clearInvocations(approvalOnPush);
      world.now.addAndGet(WithdrawalRetries.BACKOFF.get(1).toMillis());
      dispatcher.retryDueWithdrawals();
      awaitNoState(dispatcher);
      verify(approvalOnPush, times(3 * ATTEMPTS_A_RUN)).withdraw(any());
    } finally {
      threads.shutdownNow();
      assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void runThatAnErrorEndsWhileItsWithdrawalStillWaitsIsCountedOnce() {
    var approvalOnPush = mock(ApprovalOnPush.class);
    var world = world();
    var worker = new AtomicBoolean();
    var testThread = Thread.currentThread();
    var rateLimiter = mock(AutoReviewRateLimiter.class);
    var dispatcher = new AtomicReference<ReviewDispatcher>();
    // The push arrives after the worker took a review: the run before the review leaves the
    // withdrawal queued for the run after it, and an Error ends that first run and the worker.
    when(rateLimiter.hold("o", "r", 1, "shaA"))
        .thenAnswer(
            call -> {
              if (Thread.currentThread() != testThread && worker.compareAndSet(false, true)) {
                assertTrue(dispatcher.get().dispatchApprovalWithdrawal(push("shaB")));
              }
              return AutoReviewRateLimiter.Hold.NONE;
            });
    doThrow(new StackOverflowError("simulated")).doNothing().when(approvalOnPush).withdraw(any());
    dispatcher.set(
        new ReviewDispatcher(
            world.executor,
            world.orchestrator,
            rateLimiter,
            new AutoReviewSlots(4, 50),
            world.deferred,
            world.skipEmitter,
            world.ciHoldRevisit,
            approvalOnPush,
            mock(RunningReviewCoverage.class),
            mock(HeldReviewDraftCheck.class),
            OpenTelemetry.noop(),
            timing(world.pauses::add, world.now::get)));

    try (var log = CapturedLog.of(WithdrawalRetries.class)) {
      assertTrue(dispatcher.get().dispatch(request("shaA")));
      awaitNoState(dispatcher.get());

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
    }
    assertTrue(dispatcher.get().hasWithdrawalsWaiting());
    // One run was counted: it is due after the first wait, not the second.
    world.now.addAndGet(WithdrawalRetries.BACKOFF.getFirst().toMillis());
    dispatcher.get().retryDueWithdrawals();
    awaitNoState(dispatcher.get());
    verify(approvalOnPush, times(2)).withdraw(push("shaB"));
    assertFalse(dispatcher.get().hasWithdrawalsWaiting());
  }

  /**
   * A withdrawal run while a review waits for the repository slot stays queued for the run after
   * that review. When its last run is given up in the wait, the run after the review is not made:
   * the push is over, and it costs no more than its stated attempts, with one warning that it was
   * given up.
   */
  @Test
  void aWithdrawalGivenUpWhileAReviewWaitsForTheSlotIsNotRunAgainAfterTheReview() {
    var approvalOnPush = mock(ApprovalOnPush.class);
    doThrow(new NotConcluded("still failing", null)).when(approvalOnPush).withdraw(any());
    var world = world();
    var slots = new AutoReviewSlots(1, 5);
    var dispatcher =
        new ReviewDispatcher(
            world.executor,
            world.orchestrator,
            world.limiter,
            slots,
            world.deferred,
            world.skipEmitter,
            world.ciHoldRevisit,
            approvalOnPush,
            mock(RunningReviewCoverage.class),
            mock(HeldReviewDraftCheck.class),
            OpenTelemetry.noop(),
            timing(delay -> true, world.now::get));
    // The test holds the repository's one slot, so the review of the pull request waits for it.
    assertEquals(
        AutoReviewSlots.Outcome.ACQUIRED, slots.acquire(77L, 7L, () -> false, () -> false));

    try (var log = CapturedLog.of(WithdrawalRetries.class)) {
      assertTrue(dispatcher.dispatch(request("shaA")));
      awaitSlotWaiters(slots, 1);
      assertTrue(dispatcher.dispatchApprovalWithdrawal(push("shaB")));
      // A run has ended once its fate is booked and logged; its last attempt being called is not
      // enough, since the run is still under way while that attempt fails.
      awaitWarnings(log, 1);
      for (var run = 1; run < RUNS_A_PUSH; run++) {
        world.now.addAndGet(WithdrawalRetries.BACKOFF.get(run - 1).toMillis());
        dispatcher.retryDueWithdrawals();
        awaitWarnings(log, run + 1);
      }
      verify(approvalOnPush, times(ATTEMPTS_A_PUSH)).withdraw(push("shaB"));
      assertFalse(dispatcher.hasWithdrawalsWaiting());

      slots.release(77L, 7L);
      awaitNoState(dispatcher);

      verify(approvalOnPush, times(ATTEMPTS_A_PUSH)).withdraw(any());
      assertFalse(dispatcher.hasWithdrawalsWaiting());
      assertEquals(
          1,
          log.at(Level.WARNING).stream().filter(line -> line.contains("is given up")).count(),
          log.at(Level.WARNING).toString());
    }
  }

  /** Waits until {@code count} warnings are written: each run that does not conclude writes one. */
  private static void awaitWarnings(CapturedLog log, int count) {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (log.at(Level.WARNING).size() < count && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(count, log.at(Level.WARNING).size(), log.at(Level.WARNING).toString());
  }

  private static void awaitSlotWaiters(AutoReviewSlots slots, int expected) {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (slots.waiting(77L, 7L) != expected && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(expected, slots.waiting(77L, 7L));
  }

  /**
   * A push that arrives while the run for an earlier one is under way is the withdrawal that waits.
   * When that run then ends in an Error, the newer push is the one the retired worker hands over to
   * be run again, not the run that ended.
   */
  @Test
  void aNewerPushThatArrivesWhileARunEndsInAnErrorIsTheOneHandedOver() {
    var world = world();
    var ended = new AtomicBoolean();
    doAnswer(
            call -> {
              if (ended.compareAndSet(false, true)) {
                assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaC")));
                throw new StackOverflowError("simulated");
              }
              return List.of(review(1L, world.state(), BOT));
            })
        .when(world.reviewClient)
        .listReviews("auth", ACCEPT, "o", "r", 1);

    try (var log = CapturedLog.of(WithdrawalRetries.class)) {
      assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
      world.awaitIdle();

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("after the event for shaC"), warnings.getFirst());
    }
    assertTrue(world.waiting());
  }

  private static void awaitNoState(ReviewDispatcher dispatcher) {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (dispatcher.stateCount() > 0 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    assertEquals(0, dispatcher.stateCount());
  }

  @Test
  void workerShutDownWhileItWaitsToTryAgainStopsTheRun() throws InterruptedException {
    var world = world();
    world.fail(Point.LISTING, Integer.MAX_VALUE);
    var waiting = new CountDownLatch(1);
    // A wait that only an interrupt ends, as the shipped one is ended by a shutdown.
    world.pause =
        delay -> {
          waiting.countDown();
          try {
            new CountDownLatch(1).await();
            return true;
          } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
          }
        };

    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaB")));
    assertTrue(waiting.await(5, TimeUnit.SECONDS));
    world.executor.shutdownNow();

    assertTrue(world.executor.awaitTermination(5, TimeUnit.SECONDS));
    verify(world.reviewClient, times(1)).listReviews("auth", ACCEPT, "o", "r", 1);
    assertTrue(world.waiting());
  }

  @Test
  void waitAsItShipsSaysWhetherItWasInterrupted() {
    assertTrue(new WithdrawalTiming().pause(Duration.ofMillis(1)));

    Thread.currentThread().interrupt();
    try {
      assertFalse(new WithdrawalTiming().pause(Duration.ofSeconds(30)));
      assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept for the caller");
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void waitingWithdrawalsAreBoundedARepositoryAndNobodyElsesIsDroppedForOneMore() {
    var now = new AtomicLong(1_000);
    var retries = new WithdrawalRetries(now::get);
    var why = new IllegalStateException("502");
    for (int pr = 1; pr <= WithdrawalRetries.MAX_PER_REPOSITORY; pr++) {
      retries.failed(new ReviewDispatcher.PrKey("o", "r", pr), push("sha"), why);
    }

    try (var log = CapturedLog.of(WithdrawalRetries.class)) {
      retries.failed(new ReviewDispatcher.PrKey("o", "r", 5_000), push("sha"), why);

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      assertTrue(warnings.getFirst().contains("gets no later run"), warnings.getFirst());
    }
    // Another repository has its own room, also one whose name only starts the same.
    retries.failed(new ReviewDispatcher.PrKey("o", "r2", 1), push("sha"), why);
    retries.failed(new ReviewDispatcher.PrKey("o2", "r", 1), push("sha"), why);
    // One that waits already goes on to its next run, full or not; the one more is not among them.
    now.addAndGet(WithdrawalRetries.BACKOFF.getFirst().toMillis());
    assertEquals(WithdrawalRetries.MAX_PER_REPOSITORY + 2, retries.takeDue().size());
    assertEquals(List.of(), retries.takeDue(), "each is handed out once");
    retries.failed(new ReviewDispatcher.PrKey("o", "r", 1), push("sha-of-1"), why);
    // It is not left under way: it is due again after the second wait, and only it is.
    now.addAndGet(WithdrawalRetries.BACKOFF.get(1).toMillis() - 1);
    assertEquals(List.of(), retries.takeDue());
    now.addAndGet(1);
    assertEquals(List.of(push("sha-of-1")), retries.takeDue());
    // Failing again took no second place and gave none up: the repository is still full.
    assertEquals("refused", fateOfOneMore(retries, 6_000, why));
    // Settling takes out that one and no other: there is room for exactly one more.
    retries.settle(new ReviewDispatcher.PrKey("o", "r", 1));
    assertFalse(retries.isEmpty());
    assertEquals("taken in", fateOfOneMore(retries, 6_001, why));
    assertEquals("refused", fateOfOneMore(retries, 6_002, why));
    now.addAndGet(WithdrawalRetries.BACKOFF.getFirst().toMillis());
    assertEquals(List.of(push("sha-of-6001")), retries.takeDue(), "only the one taken in is due");
    assertEquals(100, WithdrawalRetries.MAX_PER_REPOSITORY);
  }

  /**
   * Whether a withdrawal of a pull request of {@code o/r} that does not wait yet is taken in or
   * refused, by the one warning it gets: how many of the repository wait is read from outside.
   */
  private static String fateOfOneMore(WithdrawalRetries retries, int prNumber, Throwable why) {
    try (var log = CapturedLog.of(WithdrawalRetries.class)) {
      retries.failed(
          new ReviewDispatcher.PrKey("o", "r", prNumber), push("sha-of-" + prNumber), why);

      var warnings = log.at(Level.WARNING);
      assertEquals(1, warnings.size(), warnings.toString());
      return warnings.getFirst().contains("gets no later run") ? "refused" : "taken in";
    }
  }

  // A booking counts only its own repository's withdrawals: one that waits is not read again
  // however many are booked for other repositories after it. Counting by walking every withdrawal
  // that waits read it once a booking.
  @Test
  void bookingAWithdrawalCountsOnlyItsOwnRepository() {
    assertEquals(ownerReadsOfOneThatWaitsAfter(1), ownerReadsOfOneThatWaitsAfter(50));
  }

  /** How often a waiting withdrawal's repository is read while {@code bookings} others are made. */
  private static long ownerReadsOfOneThatWaitsAfter(int bookings) {
    var retries = new WithdrawalRetries(new AtomicLong(1_000)::get);
    var why = new IllegalStateException("502");
    var waits = spy(new ReviewDispatcher.PrKey("o", "r", 1));

    try (var log = CapturedLog.of(WithdrawalRetries.class)) {
      Logger.getLogger(WithdrawalRetries.class.getName()).setLevel(Level.OFF);
      retries.failed(waits, push("sha"), why);
      for (int other = 0; other < bookings; other++) {
        retries.failed(new ReviewDispatcher.PrKey("o", "other" + other, 1), push("sha"), why);
      }
      // Warnings are off, so the bookings are not spent writing them.
      assertEquals(List.of(), log.at(Level.WARNING));
    }

    return mockingDetails(waits).getInvocations().stream()
        .filter(call -> call.getMethod().getName().equals("owner"))
        .count();
  }

  // A repository has room again for each one that leaves: settled, or given up after its last run.
  // A newer push for one that waits takes no second place.
  @Test
  void aRepositoryHasRoomAgainForEachWithdrawalThatLeaves() {
    var now = new AtomicLong(1_000);
    var retries = new WithdrawalRetries(now::get);
    var why = new IllegalStateException("502");
    for (int pr = 1; pr <= WithdrawalRetries.MAX_PER_REPOSITORY; pr++) {
      retries.failed(new ReviewDispatcher.PrKey("o", "r", pr), push("sha"), why);
    }
    retries.failed(new ReviewDispatcher.PrKey("o", "r", 1), push("newer"), why);
    assertEquals(
        "and gets no later run, because too many of the repository wait", fateSaid(retries, 1_001));

    retries.settle(new ReviewDispatcher.PrKey("o", "r", 2));
    retries.settle(new ReviewDispatcher.PrKey("o", "r", 2));
    assertEquals("and is run again in 1 minute(s)", fateSaid(retries, 1_002));
    assertEquals(
        "and gets no later run, because too many of the repository wait", fateSaid(retries, 1_003));

    for (int run = 1; run <= WithdrawalRetries.BACKOFF.size(); run++) {
      retries.failed(new ReviewDispatcher.PrKey("o", "r", 3), push("sha"), why);
    }
    assertEquals("and is run again in 1 minute(s)", fateSaid(retries, 1_004));
  }

  /** What the warning says becomes of a withdrawal booked for pull request {@code pr} of o/r. */
  private static String fateSaid(WithdrawalRetries retries, int pr) {
    try (var log = CapturedLog.of(WithdrawalRetries.class)) {
      retries.failed(
          new ReviewDispatcher.PrKey("o", "r", pr), push("sha"), new IllegalStateException("502"));
      var warning =
          log.at(Level.WARNING).stream()
              .filter(line -> line.contains(" on o/r #" + pr + " "))
              .findFirst()
              .orElseThrow();
      return warning.substring(
          warning.indexOf(" conclude ") + " conclude ".length(), warning.indexOf(" — "));
    }
  }

  // The warning sits behind a level check, since its last argument is built eagerly. With
  // warnings off nothing is logged, and the run that did not conclude is still booked.
  @Test
  void aWithdrawalThatDidNotConcludeIsStillBookedWhenWarningsAreOff() {
    var now = new AtomicLong(1_000);
    var retries = new WithdrawalRetries(now::get);

    try (var log = CapturedLog.of(WithdrawalRetries.class)) {
      Logger.getLogger(WithdrawalRetries.class.getName()).setLevel(Level.OFF);
      retries.failed(
          new ReviewDispatcher.PrKey("o", "r", 1), push("sha"), new IllegalStateException("502"));

      assertEquals(List.of(), log.at(Level.WARNING));
    }
    now.addAndGet(WithdrawalRetries.BACKOFF.getFirst().toMillis());
    assertEquals(List.of(push("sha")), retries.takeDue());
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

    // More standing approvals than the one answer holds, and an answer that does not say.
    for (var pageInfo : List.of(",\"pageInfo\":{\"hasPreviousPage\":true}", "")) {
      var moreThanRead = world();
      moreThanRead.atTheReadLimit = true;
      when(moreThanRead.graphQLClient.execute(eq("auth"), any()))
          .thenReturn(
              TestMappers.strict()
                  .readTree(
                      "{\"data\":{\"repository\":{\"pullRequest\":{\"reviews\":{\"nodes\":[]"
                          + pageInfo
                          + "},\"dismissed\":{\"nodes\":[]},\"pending\":{\"nodes\":[]}}}}}"));
      assertFalse(listing(moreThanRead).read("auth", "o", "r", 1).approvalsComplete(), pageInfo);
      // No approval was seen, and the withdrawal does not take that for none.
      assertThrows(
          NotConcluded.class, () -> moreThanRead.approvalOnPush.withdraw(PUSH_TO_B), pageInfo);
    }

    var approvalWithoutAnId = world();
    approvalWithoutAnId.atTheReadLimit = true;
    when(approvalWithoutAnId.graphQLClient.execute(eq("auth"), any()))
        .thenReturn(
            TestMappers.strict()
                .readTree(
                    """
                    {"data":{"repository":{"pullRequest":{"reviews":{"nodes":[
                      {"fullDatabaseId":null,"commit":{"oid":"shaA"}}],"pageInfo":{"hasPreviousPage":false}},
                      "dismissed":{"nodes":[{"fullDatabaseId":null,"commit":{"oid":"sha0"}}]},
                      "pending":null}}}}"""));
    assertFalse(listing(approvalWithoutAnId).read("auth", "o", "r", 1).approvalsComplete());

    // A dismissed or a pending review that was not read says nothing about the approvals.
    var onlyTheOthersUnread = world();
    onlyTheOthersUnread.atTheReadLimit = true;
    when(onlyTheOthersUnread.graphQLClient.execute(eq("auth"), any()))
        .thenReturn(
            TestMappers.strict()
                .readTree(
                    """
                    {"data":{"repository":{"pullRequest":{"reviews":{"nodes":[],"pageInfo":{"hasPreviousPage":false}},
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
            TestMappers.strict()
                .readTree(
                    """
                    {"data":{"repository":{"pullRequest":{"reviews":{"nodes":[],"pageInfo":{"hasPreviousPage":false}},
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
  void aStoredRoundKeepsThatItWasHeldThroughEveryCopyOfIt() {
    var held = ReviewResponse.builder().build().asRecorded(List.of(), List.of(), true);

    assertTrue(held.heldForUnreadableRound());
    assertTrue(held.withFindings(List.of()).heldForUnreadableRound());
    assertTrue(held.withClosedEarlierRound(List.of()).heldForUnreadableRound());
    assertTrue(held.withLinkedIssueCriteria(List.of()).heldForUnreadableRound());
    assertFalse(held.asRecorded(List.of(), List.of(), false).heldForUnreadableRound());
  }

  @Test
  void oneFailedHeadReadAfterOtherFailuresDismissesNothing() {
    var world = world();
    world.head = "shaA";
    // Two attempts fail at the listing; the third lists and then fails once at the head.
    world.fail(Point.LISTING, 2);
    world.fail(Point.HEAD, 1);

    assertTrue(world.dispatcher.dispatchApprovalWithdrawal(push("shaA")));
    world.awaitIdle();

    assertTrue(world.stands.get(), "the approval is of the head, which one read failed to show");
    assertEquals(List.of(), world.dismissalReasons);
  }
}
