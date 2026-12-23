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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions.Interrupted;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.InterruptedReviewCheck.Decision;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/** When the interrupted reviews are looked at, how far apart, and when that ends (#1879). */
class InterruptedReviewRerunTest {

  private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
  private static final long TIMER = 42L;

  private final ThrillhouseConfig config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
  private final InterruptedSessions sessions = mock(InterruptedSessions.class);
  private final InterruptedReviewCheck check = mock(InterruptedReviewCheck.class);
  private final ReviewDispatcher dispatcher = mock(ReviewDispatcher.class);
  private final ReviewSkipEmitter skips = mock(ReviewSkipEmitter.class);
  private final Vertx vertx = mock(Vertx.class);
  private final ExecutorService executor = mock(ExecutorService.class);
  private final List<Runnable> submitted = new ArrayList<>();
  private final List<Handler<Long>> timer = new ArrayList<>();
  private final InterruptedReviewRerun rerun = started(true);

  private InterruptedReviewRerun started(boolean enabled) {
    when(config.review().rerunInterrupted().enabled()).thenReturn(enabled);
    when(vertx.setPeriodic(eq(InterruptedReviewRerun.TICK.toMillis()), any()))
        .thenAnswer(
            invocation -> {
              timer.add(invocation.getArgument(1));
              return TIMER;
            });
    doAnswer(invocation -> submitted.add(invocation.getArgument(0))).when(executor).execute(any());
    var started =
        new InterruptedReviewRerun(config, sessions, check, dispatcher, skips, vertx, executor);
    started.onStart(null);
    return started;
  }

  private static Interrupted session(int prNumber) {
    return new Interrupted(
        prNumber,
        "id-" + prNumber,
        TestScopes.scope("owner/repo"),
        "owner/repo",
        prNumber,
        "head",
        NOW,
        "event",
        null);
  }

  private static ReviewOrchestrator.ReviewRequest request(int prNumber) {
    return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", prNumber)
        .installationId(TestScopes.INSTALLATION_ID)
        .repositoryId(TestScopes.REPOSITORY_ID)
        .defaultBranch("main")
        .rerunOf("id-" + prNumber)
        .build();
  }

  private static final InterruptedRounds.Posted APPROVED = new InterruptedRounds.Posted("APPROVED");
  private static final Decision LEAVE = new Decision(Optional.empty(), Optional.empty());

  private static Decision runAgain(int prNumber) {
    return new Decision(Optional.of(request(prNumber)), Optional.empty());
  }

  private void found(int... prNumbers) {
    when(sessions.since(any(), anyInt()))
        .thenReturn(IntStream.of(prNumbers).mapToObj(InterruptedReviewRerunTest::session).toList());
  }

  private void passes(int count) {
    IntStream.range(0, count).forEach(_ -> rerun.pass(NOW));
  }

  private void assertGivenUp(int prNumber) {
    verify(skips)
        .recordSkip(
            eq(ReviewSkipReason.INTERRUPTED_NOT_RERUN),
            eq(TestScopes.INSTALLATION_ID),
            eq("owner"),
            eq("repo"),
            eq(prNumber),
            anyString());
  }

  private static WebApplicationException answered(int status) {
    return new WebApplicationException(Response.status(status).build());
  }

  @Test
  void startingReadsNothingAndOnlySetsATimer() {
    assertEquals(1, timer.size());
    verifyNoInteractions(sessions, check, dispatcher, executor);
  }

  @Test
  void switchedOffItDoesNothing() {
    timer.clear();
    var off = started(false);

    assertTrue(timer.isEmpty());
    off.onStop(null);
    verify(vertx, never()).cancelTimer(anyLong());
  }

  @Test
  void eachPassLooksAtOneReviewUntilNoneIsLeft() {
    found(1, 2);
    when(check.decide(any(), any()))
        .thenAnswer(invocation -> runAgain(invocation.<Interrupted>getArgument(0).prNumber()));
    when(dispatcher.dispatchRerun(any())).thenReturn(true, false);

    passes(1);
    verify(dispatcher).dispatchRerun(request(1));
    verify(dispatcher, never()).dispatchRerun(request(2));
    verify(vertx, never()).cancelTimer(TIMER);

    passes(1);
    verify(dispatcher).dispatchRerun(request(2));
    verify(vertx).cancelTimer(TIMER);
    verify(sessions, times(1)).since(any(), anyInt());
    verifyNoInteractions(skips);
  }

  @Test
  void aReviewThatIsNotToRunAgainIsNotDispatched() {
    found(1);
    when(check.decide(any(), any())).thenReturn(LEAVE);

    passes(1);

    verifyNoInteractions(dispatcher, skips);
  }

  @Test
  void nothingInterruptedEndsWithTheFirstPass() {
    found();

    passes(1);

    verify(vertx).cancelTimer(TIMER);
    verifyNoInteractions(check);
  }

  @Test
  void ageAndCountBoundWhatIsLookedAt() {
    found(IntStream.rangeClosed(1, InterruptedReviewRerun.MAX_PER_START + 1).toArray());
    when(check.decide(any(), any())).thenReturn(LEAVE);

    passes(InterruptedReviewRerun.MAX_PER_START + 5);

    verify(sessions)
        .since(NOW.minus(InterruptedReviewRerun.MAX_AGE), InterruptedReviewRerun.MAX_PER_START + 1);
    verify(check, times(InterruptedReviewRerun.MAX_PER_START)).decide(any(), any());
    verify(check, never()).decide(eq(session(InterruptedReviewRerun.MAX_PER_START + 1)), any());
  }

  @Test
  void aDatabaseThatFailsEndsItWithoutAnError() {
    when(sessions.since(any(), anyInt())).thenThrow(new IllegalStateException("database down"));

    passes(1);

    verify(vertx).cancelTimer(TIMER);
    verifyNoInteractions(check);
  }

  @ParameterizedTest
  @ValueSource(ints = {429, 500, 502})
  void anOutageIsWaitedOutAndDoesNotHoldTheOthersUp(int status) {
    found(1, 2);
    when(check.decide(eq(session(1)), any()))
        .thenThrow(new IllegalStateException(answered(status)))
        .thenReturn(runAgain(1));
    when(check.decide(eq(session(2)), any())).thenReturn(LEAVE);

    passes(5);
    verify(check, times(1)).decide(eq(session(1)), any());
    verify(check).decide(eq(session(2)), any());
    verify(vertx, never()).cancelTimer(TIMER);

    rerun.pass(NOW.plus(InterruptedReviewRerun.RETRY_AFTER.getFirst()));
    verify(dispatcher).dispatchRerun(request(1));
    verify(vertx).cancelTimer(TIMER);
    verifyNoInteractions(skips);
  }

  @Test
  void anOutageThatLastsIsACountedSkip() {
    found(1);
    when(check.decide(any(), any())).thenThrow(new IllegalStateException("connection refused"));

    var at = NOW;
    rerun.pass(at);
    for (var wait : InterruptedReviewRerun.RETRY_AFTER) {
      verifyNoInteractions(skips);
      at = at.plus(wait);
      rerun.pass(at);
    }

    assertGivenUp(1);
    verify(vertx).cancelTimer(TIMER);
    verifyNoInteractions(dispatcher);
  }

  @ParameterizedTest
  @ValueSource(ints = {401, 403, 404, 422})
  void aRefusalIsNotAskedAgain(int status) {
    found(1);
    when(check.decide(any(), any())).thenThrow(answered(status));

    passes(1);

    assertGivenUp(1);
    verify(vertx).cancelTimer(TIMER);
  }

  private void passAfter(int waits) {
    var at = NOW;
    for (var wait : InterruptedReviewRerun.RETRY_AFTER.subList(0, waits)) {
      at = at.plus(wait);
    }
    rerun.pass(at);
  }

  @Test
  void aCheckRunThatWasNotConcludedIsTriedAgainWhileTheReviewRuns() {
    found(1);
    when(check.decide(any(), any()))
        .thenReturn(new Decision(Optional.of(request(1)), Optional.of(APPROVED)));
    when(check.conclude(any(), any(), any()))
        .thenReturn(false)
        .thenThrow(new IllegalStateException("connection refused"))
        .thenReturn(true);

    passes(3);
    verify(dispatcher).dispatchRerun(request(1));
    verify(check, never()).conclude(any(), any(), any());

    passAfter(1);
    passAfter(2);
    verify(vertx, never()).cancelTimer(TIMER);
    passAfter(3);

    verify(check, times(3)).conclude(eq(session(1)), eq(APPROVED), any());
    verify(check, times(1)).decide(any(), any());
    verify(dispatcher, times(1)).dispatchRerun(any());
    verify(vertx).cancelTimer(TIMER);
    verifyNoInteractions(skips);
  }

  @Test
  void aCheckRunThatIsNeverConcludedEndsWithoutASkip() {
    found(1);
    when(check.decide(any(), any()))
        .thenReturn(new Decision(Optional.empty(), Optional.of(APPROVED)));
    when(check.conclude(any(), any(), any())).thenReturn(false);

    passes(1);
    for (var waits = 1; waits <= InterruptedReviewRerun.RETRY_AFTER.size(); waits++) {
      passAfter(waits);
    }

    verify(check, times(InterruptedReviewRerun.RETRY_AFTER.size())).conclude(any(), any(), any());
    verify(vertx).cancelTimer(TIMER);
    verifyNoInteractions(skips);
  }

  @Test
  void aRefusalToConcludeIsFinalAndNoSkip() {
    found(1);
    when(check.decide(any(), any()))
        .thenReturn(new Decision(Optional.empty(), Optional.of(APPROVED)));
    when(check.conclude(any(), any(), any())).thenThrow(answered(404));

    passes(1);
    passAfter(1);

    verify(vertx).cancelTimer(TIMER);
    verifyNoInteractions(skips);
  }

  @Test
  void eachLookKnowsWhichReviewsAreStillToCome() {
    found(1, 2);
    when(check.decide(any(), any())).thenReturn(LEAVE);

    passes(2);

    var restarts = ArgumentCaptor.forClass(LeftOverCheckRuns.Restart.class);
    verify(check, times(2)).decide(any(), restarts.capture());
    assertEquals(
        List.of(Set.of("id-2"), Set.of()),
        restarts.getAllValues().stream().map(LeftOverCheckRuns.Restart::stillToCome).toList());
  }

  @Test
  void aTickRunsOnePassAtATimeOffTheEventLoop() {
    found(1);
    when(check.decide(any(), any())).thenReturn(LEAVE);

    timer.getFirst().handle(TIMER);
    timer.getFirst().handle(TIMER);
    assertEquals(1, submitted.size());
    verifyNoInteractions(check);

    submitted.removeFirst().run();
    var restart = ArgumentCaptor.forClass(LeftOverCheckRuns.Restart.class);
    verify(check).decide(eq(session(1)), restart.capture());
    var processStart = restart.getValue().processStart();
    assertEquals(0, processStart.getNano());
    assertFalse(processStart.isAfter(Instant.now()));

    timer.getFirst().handle(TIMER);
    assertEquals(1, submitted.size());
  }

  @Test
  void anExecutorThatStopsLeavesTheTimerUsable() {
    doThrow(new RejectedExecutionException("shutting down")).when(executor).execute(any());

    rerun.schedule();
    rerun.schedule();

    verify(executor, times(2)).execute(any());
    rerun.onStop(null);
    verify(vertx).cancelTimer(TIMER);
  }
}
