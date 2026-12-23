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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.webhook.ReviewTriggerFilter;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Unit tests for {@link CiHoldRevisit}: the CI-completion path that posts, keeps or drops a verdict
 * the strict CI gate held back (#825).
 */
class CiHoldRevisitTest {

  private static final String AUTH = "Bearer test";
  private static final String HEAD = "abc123";
  private static final String DETAILS_URL = "https://bot.example/session/x";
  private static final CiHoldRevisit.Recheck RECHECK =
      new CiHoldRevisit.Recheck("owner", "repo", 42, HEAD, 123L, TestScopes.REPOSITORY_ID);

  private final GitHubAuthClient authClient = mock(GitHubAuthClient.class);
  private final ReviewContextLoader contextLoader = mock(ReviewContextLoader.class);
  private final CiStatusEvaluator ciStatusEvaluator = mock(CiStatusEvaluator.class);
  private final CheckRunManager checkRunManager = mock(CheckRunManager.class);
  private final ReviewPublisher reviewPublisher = mock(ReviewPublisher.class);
  private final CiHoldRegistry registry = new CiHoldRegistry();
  private final OutdatedOutputHider outdatedOutput = mock(OutdatedOutputHider.class);
  private final ReviewSkipEmitter skipEmitter =
      new ReviewSkipEmitter(io.opentelemetry.api.OpenTelemetry.noop());

  /** The real stand-down over the check-run mock, with the gate's reads stubbed per test. */
  private final PullRequestLabelGate labelGate =
      spy(
          new PullRequestLabelGate(
              mock(ReviewTriggerFilter.class),
              authClient,
              mock(GitHubTokenReads.class),
              checkRunManager,
              skipEmitter));

  private CiHoldRevisit revisit;

  @BeforeEach
  void setUp() {
    var verdictBuilder =
        new VerdictBuilder(
            mock(PrSummaryGenerator.class),
            mock(FollowUpAnalyzer.class),
            BotIdentity.of("thrillhousebot[bot]"),
            CiGatingMode.STRICT);
    revisit =
        new CiHoldRevisit(
            authClient,
            contextLoader,
            ciStatusEvaluator,
            verdictBuilder,
            checkRunManager,
            reviewPublisher,
            registry,
            labelGate,
            outdatedOutput);
    when(authClient.getAuthHeader(123L, "repo")).thenReturn(AUTH);
    when(contextLoader.currentHeadSha(eq(AUTH), any())).thenReturn(Optional.of(HEAD));
  }

  private void hold() {
    hold(false);
  }

  private void hold(boolean manualTrigger) {
    registry.hold(
        "owner",
        "repo",
        42,
        new CiHoldRegistry.HeldVerdict(
            HEAD,
            "main",
            7L,
            DETAILS_URL,
            manualTrigger,
            ReviewConfidenceTest.UNCAPPED,
            ReviewResult.CheckRunSettings.DEFAULT));
  }

  private void labelsOnThePullRequest(List<String> labels, ReviewSkipReason gateSays) {
    when(labelGate.configured()).thenReturn(true);
    when(labelGate.currentLabels(AUTH, "owner", "repo", 42)).thenReturn(Optional.of(labels));
    when(labelGate.skipFor(labels))
        .thenReturn(
            gateSays == null
                ? Optional.empty()
                : Optional.of(new ReviewTriggerFilter.Skip(gateSays, "PR carries a gated label")));
  }

  @Test
  void anExcludedLabelDropsTheHeldApprovalAndConcludesTheCheckRunSkipped() {
    hold();
    labelsOnThePullRequest(List.of("dependencies"), ReviewSkipReason.EXCLUDED_LABEL);
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(green());

    revisit.revisit(RECHECK);

    verifyNoInteractions(reviewPublisher);
    verifyNoInteractions(ciStatusEvaluator);
    var update = ArgumentCaptor.forClass(CheckRunManager.CheckRunUpdate.class);
    verify(checkRunManager).updateCheckRun(update.capture());
    assertEquals(7L, update.getValue().checkRunId());
    assertEquals("completed", update.getValue().status());
    assertEquals("skipped", update.getValue().conclusion());
    assertEquals(PullRequestLabelGate.CHECK_TITLE, update.getValue().title());
    assertTrue(update.getValue().summary().startsWith("PR carries a gated label"));
    assertEquals(DETAILS_URL, update.getValue().detailsUrl());
    assertEquals(1L, skipEmitter.countsByReason(java.util.List.of(123L)).get("EXCLUDED_LABEL"));
    assertTrue(registry.pullRequestsAt("owner", "repo", HEAD).isEmpty());
  }

  @Test
  void aMissingRequiredLabelDropsTheHoldEvenWhenTheCheckRunCannotBeConcluded() {
    hold();
    labelsOnThePullRequest(List.of(), ReviewSkipReason.MISSING_REQUIRED_LABEL);
    doThrow(new RuntimeException("check runs down")).when(checkRunManager).updateCheckRun(any());

    revisit.revisit(RECHECK);

    verifyNoInteractions(reviewPublisher);
    assertEquals(
        1L, skipEmitter.countsByReason(java.util.List.of(123L)).get("MISSING_REQUIRED_LABEL"));
    assertTrue(registry.pullRequestsAt("owner", "repo", HEAD).isEmpty());
  }

  @Test
  void labelsTheGatesAllowStillPostTheHeldApproval() {
    hold();
    labelsOnThePullRequest(List.of("java"), null);
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(green());

    revisit.revisit(RECHECK);

    verify(reviewPublisher)
        .createReviewWithFallback(eq(AUTH), eq("owner"), eq("repo"), eq(42), any());
  }

  @Test
  void unreadableLabelsKeepTheHoldForTheNextCiEvent() {
    hold();
    when(labelGate.configured()).thenReturn(true);
    when(labelGate.currentLabels(AUTH, "owner", "repo", 42)).thenReturn(Optional.empty());

    revisit.revisit(RECHECK);

    verifyNoInteractions(reviewPublisher);
    verifyNoInteractions(checkRunManager);
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isPresent());
  }

  @Test
  void aVerdictAManualReviewEarnedIsNotLabelGated() {
    hold(true);
    labelsOnThePullRequest(List.of("dependencies"), ReviewSkipReason.EXCLUDED_LABEL);
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(green());

    revisit.revisit(RECHECK);

    verify(labelGate, never()).currentLabels(anyString(), anyString(), anyString(), anyInt());
    verify(reviewPublisher)
        .createReviewWithFallback(eq(AUTH), eq("owner"), eq("repo"), eq(42), any());
  }

  private static CiStatusEvaluator.CiEvaluation green() {
    return new CiStatusEvaluator.CiEvaluation(List.of(), false);
  }

  private static CiStatusEvaluator.CiEvaluation red() {
    return new CiStatusEvaluator.CiEvaluation(
        List.of(new ReviewResult.CiCheck("test", "check-run", "failing", "failure")), false);
  }

  @Test
  void greenCiPostsTheHeldApprovalAndConcludesTheCheckRunSuccess() {
    hold();
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(green());

    revisit.revisit(RECHECK);

    var review = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewPublisher)
        .createReviewWithFallback(eq(AUTH), eq("owner"), eq("repo"), eq(42), review.capture());
    assertEquals("APPROVE", review.getValue().event());
    assertEquals(HEAD, review.getValue().commitId());
    assertTrue(
        review.getValue().body().contains("Required CI is now green"), review.getValue().body());
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(review.getValue().body()));

    var update = ArgumentCaptor.forClass(CheckRunManager.CheckRunUpdate.class);
    verify(checkRunManager).updateCheckRun(update.capture());
    assertEquals(7L, update.getValue().checkRunId());
    assertEquals("completed", update.getValue().status());
    assertEquals("success", update.getValue().conclusion());
    assertEquals("Approved ✅", update.getValue().title());
    assertEquals(DETAILS_URL, update.getValue().detailsUrl());
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isEmpty());
    verify(outdatedOutput).hide(eq(AUTH), any(), any(), eq(List.of()), eq(List.of()));
  }

  @Test
  void greenCiRecheckPreservesTheEffectiveCheckRunThreshold() {
    registry.hold(
        "owner",
        "repo",
        42,
        new CiHoldRegistry.HeldVerdict(
            HEAD,
            "main",
            7L,
            DETAILS_URL,
            false,
            ReviewConfidenceTest.UNCAPPED,
            new ReviewResult.CheckRunSettings(CheckFailOn.MEDIUM, BlockingStrictness.BALANCED)));
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(green());

    revisit.revisit(RECHECK);

    var update = ArgumentCaptor.forClass(CheckRunManager.CheckRunUpdate.class);
    verify(checkRunManager).updateCheckRun(update.capture());
    assertEquals("Approved ✅ · failure threshold: MEDIUM or higher", update.getValue().title());
  }

  @Test
  void aFailedTidyUpAfterTheApprovalIsSwallowed() {
    hold();
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(green());
    doThrow(new RuntimeException("boom"))
        .when(outdatedOutput)
        .hide(any(), any(), any(), any(), any());

    revisit.revisit(RECHECK);

    verify(checkRunManager).updateCheckRun(any());
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isEmpty());
  }

  @Test
  void greenCiWithUnknownRequiredContextsDropsTheWordRequired() {
    hold();
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main"))
        .thenReturn(new CiStatusEvaluator.CiEvaluation(List.of(), false, false));

    revisit.revisit(RECHECK);

    var review = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewPublisher)
        .createReviewWithFallback(
            anyString(), anyString(), anyString(), anyInt(), review.capture());
    assertTrue(
        review.getValue().body().startsWith(ReadBackMarkers.STATUS + "\nCI is now green"),
        review.getValue().body());
  }

  @Test
  void redCiKeepsTheHoldAndRefreshesTheCheckRunSummary() {
    hold();
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(red());

    revisit.revisit(RECHECK);

    verify(reviewPublisher, never())
        .createReviewWithFallback(anyString(), anyString(), anyString(), anyInt(), any());
    var update = ArgumentCaptor.forClass(CheckRunManager.CheckRunUpdate.class);
    verify(checkRunManager).updateCheckRun(update.capture());
    assertEquals("neutral", update.getValue().conclusion());
    assertEquals("Held: required checks not green", update.getValue().title());
    assertTrue(
        update.getValue().summary().contains("1 required CI check(s) failed"),
        update.getValue().summary());
    assertTrue(update.getValue().summary().endsWith(CiHoldRevisit.REVISIT_NOTE));
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isPresent());
    verifyNoInteractions(outdatedOutput);
  }

  @Test
  void unreadableCiKeepsTheHold() {
    hold();
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main"))
        .thenReturn(new CiStatusEvaluator.CiEvaluation(List.of(), true));

    revisit.revisit(RECHECK);

    verify(reviewPublisher, never())
        .createReviewWithFallback(anyString(), anyString(), anyString(), anyInt(), any());
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isPresent());
  }

  @Test
  void movedHeadDropsTheHoldWithoutPosting() {
    hold();
    when(contextLoader.currentHeadSha(eq(AUTH), any())).thenReturn(Optional.of("def456"));

    revisit.revisit(RECHECK);

    verifyNoInteractions(ciStatusEvaluator, reviewPublisher, checkRunManager);
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isEmpty());
  }

  @Test
  void unreadableHeadKeepsTheHoldWithoutPosting() {
    hold();
    when(contextLoader.currentHeadSha(eq(AUTH), any())).thenReturn(Optional.empty());

    revisit.revisit(RECHECK);

    verifyNoInteractions(ciStatusEvaluator, reviewPublisher, checkRunManager);
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isPresent());
  }

  @Test
  void pullRequestWithoutAHeldVerdictIsIgnored() {
    registry.track("owner", "repo", 42, HEAD);

    revisit.revisit(RECHECK);

    verifyNoInteractions(authClient, contextLoader, ciStatusEvaluator, reviewPublisher);
    verifyNoInteractions(checkRunManager);
  }

  @Test
  void eventForAnotherHeadThanTheHeldOneIsIgnored() {
    hold();

    revisit.revisit(
        new CiHoldRevisit.Recheck("owner", "repo", 42, "def456", 123L, TestScopes.REPOSITORY_ID));

    verifyNoInteractions(authClient, contextLoader, ciStatusEvaluator, reviewPublisher);
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isPresent());
  }

  @Test
  void failedApprovalPostKeepsTheHoldForTheNextEvent() {
    hold();
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(green());
    doThrow(new RuntimeException("boom"))
        .when(reviewPublisher)
        .createReviewWithFallback(anyString(), anyString(), anyString(), anyInt(), any());

    revisit.revisit(RECHECK);

    verify(checkRunManager, never()).updateCheckRun(any());
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isPresent());
  }

  @Test
  void failedCheckRunUpdateAfterApprovalIsSwallowed() {
    hold();
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(green());
    doThrow(new RuntimeException("boom")).when(checkRunManager).updateCheckRun(any());

    revisit.revisit(RECHECK);

    verify(reviewPublisher)
        .createReviewWithFallback(anyString(), anyString(), anyString(), anyInt(), any());
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isEmpty());
  }

  @Test
  void theSummaryIsRefreshedWithTheOutcomeOfTheRecheck() {
    var capped = new ReviewConfidence(ReviewConfidence.Reason.UNVERIFIED);
    registry.hold(
        "owner",
        "repo",
        42,
        new CiHoldRegistry.HeldVerdict(
            HEAD, "main", 7L, DETAILS_URL, false, capped, ReviewResult.CheckRunSettings.DEFAULT));
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main"))
        .thenReturn(red(), green());

    revisit.revisit(RECHECK);
    revisit.revisit(RECHECK);

    var states = ArgumentCaptor.forClass(ReviewResult.class);
    verify(reviewPublisher, times(2))
        .refreshCiState(eq(AUTH), eq("owner"), eq("repo"), eq(42), states.capture(), eq(capped));
    assertEquals(
        List.of(ReviewState.COMMENT, ReviewState.APPROVE),
        states.getAllValues().stream().map(ReviewResult::reviewState).toList());
  }

  @Test
  void aSummaryThatCannotBeEditedStillLeavesTheApprovalAndConcludesTheCheckRun() {
    hold();
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(green());
    doThrow(new RuntimeException("boom"))
        .when(reviewPublisher)
        .refreshCiState(anyString(), anyString(), anyString(), anyInt(), any(), any());

    revisit.revisit(RECHECK);

    verify(checkRunManager).updateCheckRun(any());
    assertTrue(registry.heldAt("owner", "repo", 42, HEAD).isEmpty());
  }

  @Test
  void failedCheckRunUpdateOnRedCiKeepsTheHold() {
    hold();
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main")).thenReturn(red());
    doThrow(new RuntimeException("boom")).when(checkRunManager).updateCheckRun(any());

    revisit.revisit(RECHECK);

    assertFalse(registry.heldAt("owner", "repo", 42, HEAD).isEmpty());
    verify(reviewPublisher).refreshCiState(eq(AUTH), eq("owner"), eq("repo"), eq(42), any(), any());
  }

  @Test
  void checkConclusionStaysNeutralOrSuccessUnderAnyCheckFailOnWhenNoFindingsAreOpen() {
    var anyFailVerdictBuilder =
        new VerdictBuilder(
            mock(PrSummaryGenerator.class),
            mock(FollowUpAnalyzer.class),
            BotIdentity.of("thrillhousebot[bot]"),
            CheckFailOn.ANY);
    var strictAnyRevisit =
        new CiHoldRevisit(
            authClient,
            contextLoader,
            ciStatusEvaluator,
            anyFailVerdictBuilder,
            checkRunManager,
            reviewPublisher,
            registry,
            labelGate,
            outdatedOutput);
    hold();
    when(ciStatusEvaluator.evaluate(AUTH, "owner", "repo", HEAD, "main"))
        .thenReturn(red(), green());

    strictAnyRevisit.revisit(RECHECK);
    strictAnyRevisit.revisit(RECHECK);

    var updates = ArgumentCaptor.forClass(CheckRunManager.CheckRunUpdate.class);
    verify(checkRunManager, times(2)).updateCheckRun(updates.capture());
    assertEquals(
        List.of("neutral", "success"),
        updates.getAllValues().stream().map(CheckRunManager.CheckRunUpdate::conclusion).toList());
  }
}
