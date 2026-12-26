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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

/**
 * Unit tests for {@link CiStatusEvaluator} — the CI-status subsystem extracted from {@code
 * ReviewOrchestrator}. Carries the original {@code EvaluateCiChecks} and {@code
 * ResolveRequiredContexts} cases verbatim, including the unknown-state-holds-approval coverage.
 */
class CiStatusEvaluatorTest {

  private GitHubCheckRunClient checkRunClient;

  private CiStatusEvaluator evaluator;

  @BeforeEach
  void setUp() {
    checkRunClient =
        mock(
            GitHubCheckRunClient.class,
            invocation ->
                invocation.getMethod().isDefault()
                    ? invocation.callRealMethod()
                    : Answers.RETURNS_DEFAULTS.answer(invocation));
    evaluator = new CiStatusEvaluator(checkRunClient, new BotIdentity(Set.of()));
  }

  @Nested
  class ReplacedWorkflowRuns {

    private final GitHubTokenReads tokenReads = mock(GitHubTokenReads.class);

    private static final long STARTED = Instant.parse("2026-11-29T10:00:00Z").toEpochMilli();

    private CiStatusEvaluator replacing;

    @BeforeEach
    void setUp() {
      var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
      when(config.review().ciGating()).thenReturn("strict");
      replacing =
          new CiStatusEvaluator(checkRunClient, tokenReads, new BotIdentity(Set.of()), config);
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));
    }

    private GitHubCheckRunClient.CheckRunsResponse.CheckRun check(
        long id, String name, String conclusion, long suite) {
      return GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(id)
          .name(name)
          .status("completed")
          .conclusion(conclusion)
          .app(
              new GitHubCheckRunClient.CheckRunsResponse.CheckRun.App(
                  15368L, "github-actions", "GitHub Actions"))
          .checkSuite(new GitHubCheckRunClient.CheckRunsResponse.CheckRun.CheckSuite(suite))
          .startedAt("2026-11-29T10:" + suite + ":00Z")
          .build();
    }

    private void givenCheckRuns(GitHubCheckRunClient.CheckRunsResponse.CheckRun... runs) {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(runs.length, List.of(runs)));
    }

    private void givenReplacedRun() {
      when(tokenReads.commitWorkflowRuns("auth", "owner", "repo", "sha"))
          .thenReturn(
              List.of(
                  new GitHubTokenReads.CommitRun(
                      1L,
                      "PULL_REQUEST",
                      2,
                      20L,
                      true,
                      true,
                      "o/r",
                      "feat/x",
                      STARTED + 19 * 60_000,
                      STARTED + 19 * 60_000),
                  new GitHubTokenReads.CommitRun(
                      1L,
                      "PULL_REQUEST",
                      1,
                      10L,
                      true,
                      false,
                      "o/r",
                      "feat/x",
                      STARTED + 9 * 60_000,
                      STARTED + 9 * 60_000)));
    }

    @Test
    void aReplacedCancelledCheckNeitherHoldsApprovalNorCountsAsAFailure() {
      givenCheckRuns(check(1, "test", "cancelled", 10), check(2, "test", "success", 20));
      givenReplacedRun();

      var result = replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(List.of(), result.offendingChecks());
      assertEquals(List.of(), result.failures().failed());
      assertFalse(result.unreadable());
    }

    @Test
    void theCiContextReadLeavesAReplacedCancelledCheckOutToo() {
      givenCheckRuns(check(1, "test", "cancelled", 10), check(2, "test", "success", 20));
      givenReplacedRun();

      var failures = replacing.checkRunFailures("auth", "owner", "repo", "sha").orElseThrow();

      assertEquals(List.of(), failures.failed());
    }

    /**
     * #1578: a check judged by its newest run, whether the replaced one was cancelled or failed.
     */
    @Test
    void aFailedCheckTheNewestRunPassesNeitherHoldsApprovalNorCountsAsAFailure() {
      givenCheckRuns(check(1, "test", "failure", 10), check(2, "test", "success", 20));
      givenReplacedRun();

      var result = replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(List.of(), result.offendingChecks());
      assertEquals(List.of(), result.failures().failed());
      assertEquals(
          List.of(),
          replacing.checkRunFailures("auth", "owner", "repo", "sha").orElseThrow().failed());
    }

    /**
     * A workflow started again by another action of the event can skip the job: a skipped namesake
     * did not run the check again, so the failure still holds approval.
     */
    @Test
    void aFailedCheckTheNewestRunSkippedStillHoldsApproval() {
      givenCheckRuns(check(1, "test", "failure", 10), check(2, "test", "skipped", 20));
      givenReplacedRun();

      var result = replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(
          List.of("test"),
          result.offendingChecks().stream().map(ReviewResult.CiCheck::name).toList());
      assertEquals(
          List.of(1L),
          result.failures().failed().stream()
              .map(CiStatusEvaluator.FailedCheck::checkRunId)
              .toList());
    }

    /** The opposite direction: the newest run's own failure is the one that counts. */
    @Test
    void aCheckTheNewestRunFailsStillHoldsApproval() {
      givenCheckRuns(check(1, "test", "failure", 10), check(2, "test", "failure", 20));
      givenReplacedRun();

      var result = replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(
          List.of("test"),
          result.offendingChecks().stream().map(ReviewResult.CiCheck::name).toList());
      assertEquals(
          List.of(2L),
          result.failures().failed().stream()
              .map(CiStatusEvaluator.FailedCheck::checkRunId)
              .toList());
    }

    /**
     * A failed check the newest run ended without ran and failed, and nothing ran it again: that
     * run's success does not clear it.
     */
    @Test
    void aFailedCheckTheNewestRunEndedWithoutStillHoldsApproval() {
      givenCheckRuns(check(1, "deploy-gate", "failure", 10), check(2, "test", "success", 20));
      givenReplacedRun();

      var result = replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(
          List.of("deploy-gate"),
          result.offendingChecks().stream().map(ReviewResult.CiCheck::name).toList());
    }

    /**
     * A cancelled check the newest run succeeded without is left out (#1575: a job stopped before
     * its matrix expanded has no namesake). When that check is required it is still awaited: a
     * required check that never reported counts as pending.
     */
    @Test
    void aCancelledRequiredCheckTheNewestRunEndedWithoutIsStillAwaited() {
      givenCheckRuns(check(1, "deploy-gate", "cancelled", 10), check(2, "test", "success", 20));
      givenReplacedRun();

      var result =
          replacing.evaluateCiChecks(
              "auth", "owner", "repo", "sha", List.of("deploy-gate", "test"));

      assertEquals(1, result.offendingChecks().size());
      var awaited = result.offendingChecks().getFirst();
      assertEquals("deploy-gate", awaited.name());
      assertTrue(awaited.isPending());
      assertEquals(
          List.of(),
          replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null).offendingChecks(),
          "with the required checks unknown, nothing else names it");
    }

    /** #1575's own case: the cancelled job's matrix expanded in the newest run. */
    @Test
    void aCancelledMatrixJobTheNewestRunExpandedDoesNotHoldApproval() {
      givenCheckRuns(
          check(1, "native-build", "cancelled", 10),
          check(2, "native-build (ubuntu-latest, amd64)", "success", 20),
          check(3, "native-build (ubuntu-24.04-arm, arm64)", "success", 20));
      givenReplacedRun();

      var result = replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(List.of(), result.offendingChecks());
    }

    @Test
    void theWorkflowRunsAreNotListedWhenEveryCheckPassedOrIsStillRunning() {
      givenCheckRuns(
          check(1, "test", "success", 10),
          check(2, "docs", "skipped", 10),
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(3L)
              .name("lint")
              .status("in_progress")
              .checkSuite(new GitHubCheckRunClient.CheckRunsResponse.CheckRun.CheckSuite(10L))
              .build());

      replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      verifyNoInteractions(tokenReads);
    }

    /**
     * Only a GitHub Actions check belongs to a workflow run. Another app's failed or cancelled
     * check, or one with no app named, can never be replaced by one, so it costs no listing.
     */
    @Test
    void aFailedCheckOfAnotherAppDoesNotCauseTheWorkflowRunsToBeListed() {
      var suite = new GitHubCheckRunClient.CheckRunsResponse.CheckRun.CheckSuite(10L);
      var sonar =
          new GitHubCheckRunClient.CheckRunsResponse.CheckRun.App(
              5L, "sonarqubecloud", "SonarQube Cloud");
      givenCheckRuns(
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("SonarCloud Code Analysis")
              .status("completed")
              .conclusion("failure")
              .app(sonar)
              .checkSuite(suite)
              .build(),
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(2L)
              .name("codecov/patch")
              .status("completed")
              .conclusion("cancelled")
              .app(sonar)
              .checkSuite(suite)
              .build(),
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(3L)
              .name("unnamed-app")
              .status("completed")
              .conclusion("failure")
              .checkSuite(suite)
              .build(),
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(4L)
              .name("no-slug")
              .status("completed")
              .conclusion("failure")
              .app(new GitHubCheckRunClient.CheckRunsResponse.CheckRun.App(6L, null, "Other"))
              .checkSuite(suite)
              .build());

      var result = replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      verifyNoInteractions(tokenReads);
      assertEquals(4, result.offendingChecks().size());
    }

    @Test
    void theWorkflowRunsAreListedForAFailedCheckToo() {
      givenCheckRuns(check(1, "test", "failure", 10));

      var result = replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      verify(tokenReads).commitWorkflowRuns("auth", "owner", "repo", "sha");
      assertEquals(
          List.of("test"),
          result.offendingChecks().stream().map(ReviewResult.CiCheck::name).toList());
    }

    @Test
    void theBotsOwnCancelledCheckDoesNotCauseTheWorkflowRunsToBeListed() {
      givenCheckRuns(
          check(1, CheckRunManager.CHECK_NAME, "cancelled", 10), check(2, "test", "success", 20));

      replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      verifyNoInteractions(tokenReads);
    }

    @Test
    void aCancelledCheckStillFailsWhenTheWorkflowRunsCannotBeListed() {
      givenCheckRuns(check(1, "test", "cancelled", 10), check(2, "test", "success", 20));
      when(tokenReads.commitWorkflowRuns(any(), any(), any(), any()))
          .thenThrow(new IllegalStateException("forbidden"));

      var result = replacing.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(
          List.of("test"),
          result.offendingChecks().stream().map(ReviewResult.CiCheck::name).toList());
      assertFalse(result.unreadable());
    }
  }

  @Nested
  class EvaluateCiChecks {

    @Test
    void shouldIgnoreThrillhouseBotChecks() {
      var app =
          new GitHubCheckRunClient.CheckRunsResponse.CheckRun.App(
              1L, "thrillhousebot", "ThrillhouseBot");
      var tbRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("ThrillhouseBot Review")
              .status("completed")
              .conclusion("failure")
              .app(app)
              .build();
      var appSlugRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(10L)
              .name("Some Checks")
              .status("completed")
              .conclusion("failure")
              .app(
                  new GitHubCheckRunClient.CheckRunsResponse.CheckRun.App(
                      2L, "thrillhousebot", null))
              .build();
      var appNameRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(11L)
              .name("Other Checks")
              .status("completed")
              .conclusion("failure")
              .app(
                  new GitHubCheckRunClient.CheckRunsResponse.CheckRun.App(
                      3L, null, "ThrillhouseBot"))
              .build();
      var otherRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(2L)
              .name("build")
              .status("completed")
              .conclusion("failure")
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CheckRunsResponse(
                  4, List.of(tbRun, appSlugRun, appNameRun, otherRun)));

      var tbStatus =
          new GitHubCheckRunClient.CombinedStatus.StatusDetail(
              1L, "failure", "thrillhousebot-status", "desc");
      var otherStatus =
          new GitHubCheckRunClient.CombinedStatus.StatusDetail(2L, "failure", "lint", "desc");
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CombinedStatus(
                  "failure", 2, List.of(tbStatus, otherStatus)));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(2, result.offendingChecks().size());
      assertTrue(result.offendingChecks().stream().anyMatch(c -> "build".equals(c.name())));
      assertTrue(result.offendingChecks().stream().anyMatch(c -> "lint".equals(c.name())));
      assertFalse(
          result.offendingChecks().stream().anyMatch(c -> c.name().contains("thrillhousebot")));
    }

    @Test
    void usesConfiguredBotIdentityToIgnoreItsOwnChecks() {
      var custom = new CiStatusEvaluator(checkRunClient, BotIdentity.of("acme-reviewer[bot]"));
      var botRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("Some Check")
              .status("completed")
              .conclusion("failure")
              .app(
                  new GitHubCheckRunClient.CheckRunsResponse.CheckRun.App(
                      1L, "acme-reviewer", "Acme Reviewer"))
              .build();
      var otherRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(2L)
              .name("build")
              .status("completed")
              .conclusion("failure")
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(2, List.of(botRun, otherRun)));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));

      var result = custom.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertTrue(result.offendingChecks().stream().anyMatch(c -> "build".equals(c.name())));
      assertFalse(result.offendingChecks().stream().anyMatch(c -> "Some Check".equals(c.name())));
    }

    @Test
    void botTokenMatchingHandlesAConfiguredLoginWithoutTheBotSuffix() {
      var custom = new CiStatusEvaluator(checkRunClient, BotIdentity.of("acme-bot-login"));
      var botRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("acme-bot-login check")
              .status("completed")
              .conclusion("failure")
              .build();
      var otherRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(2L)
              .name("build")
              .status("completed")
              .conclusion("failure")
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(2, List.of(botRun, otherRun)));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));

      var result = custom.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertTrue(result.offendingChecks().stream().anyMatch(c -> "build".equals(c.name())));
      assertFalse(
          result.offendingChecks().stream().anyMatch(c -> c.name().contains("acme-bot-login")));
    }

    @Test
    void shouldExcludePassingChecksFromOffendingList() {
      var passRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("build")
              .status("completed")
              .conclusion("success")
              .build();
      var skippedRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(2L)
              .name("docs")
              .status("completed")
              .conclusion("skipped")
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(2, List.of(passRun, skippedRun)));
      var passStatus =
          new GitHubCheckRunClient.CombinedStatus.StatusDetail(1L, "success", "lint", "desc");
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 1, List.of(passStatus)));

      var result =
          evaluator.evaluateCiChecks(
              "auth", "owner", "repo", "sha", List.of("build", "docs", "lint"));

      assertTrue(result.offendingChecks().isEmpty());
    }

    @Test
    void unreadableCheckRunsHoldApproveInGateAllMode() {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenThrow(new RuntimeException("rate limited"));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertTrue(result.unreadable(), "an unreadable CI source must hold the verdict");
      assertFalse(
          result.offendingChecks().stream().anyMatch(c -> "CI status unavailable".equals(c.name())),
          "unreadable CI is a first-class signal, not a synthetic offending check");
    }

    @Test
    void nullCombinedStatusBodyHoldsApproveInGateAllMode() {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(0, List.of()));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(null);

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertTrue(result.unreadable());
    }

    @Test
    void readableGreenCiInGateAllModeStillApproves() {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CheckRunsResponse(
                  1,
                  List.of(
                      GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
                          .name("build")
                          .status("completed")
                          .conclusion("success")
                          .build())));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertTrue(result.offendingChecks().isEmpty());
      assertFalse(result.unreadable());
    }

    @Test
    void requiredContextsKnownReflectsWhetherRequiredListWasResolved() {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CheckRunsResponse(
                  1,
                  List.of(
                      GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
                          .name("build")
                          .status("completed")
                          .conclusion("success")
                          .build())));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));

      assertFalse(
          evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null).requiredContextsKnown(),
          "a null required set (gate-all mode) is not a resolved list");
      assertTrue(
          evaluator
              .evaluateCiChecks("auth", "owner", "repo", "sha", List.of("build"))
              .requiredContextsKnown(),
          "a resolved required list is recorded as known");
    }

    @Test
    void unreadableCiInGateSpecificModeAlsoHoldsApproval() {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenThrow(new RuntimeException("boom"));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", List.of("build"));

      assertTrue(result.offendingChecks().stream().anyMatch(c -> "build".equals(c.name())));
      assertTrue(result.unreadable());
    }

    @Test
    void shouldHoldApprovalWhenAStatusStateIsUnrecognized() {
      var passRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("build")
              .status("completed")
              .conclusion("success")
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(1, List.of(passRun)));
      var unknownStatus =
          new GitHubCheckRunClient.CombinedStatus.StatusDetail(2L, "weird", "deploy", "desc");
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CombinedStatus("pending", 1, List.of(unknownStatus)));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(1, result.offendingChecks().size());
      var check = result.offendingChecks().get(0);
      assertEquals("deploy", check.name());
      assertTrue(check.isPending());
      assertFalse(check.isFailing());
    }

    @Test
    void shouldFilterByRequiredContextsWhenProvided() {
      var run1 =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("build")
              .status("completed")
              .conclusion("failure")
              .build();
      var run2 =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(2L)
              .name("test")
              .status("completed")
              .conclusion("failure")
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(2, List.of(run1, run2)));

      var status1 =
          new GitHubCheckRunClient.CombinedStatus.StatusDetail(1L, "failure", "lint", "desc");
      var status2 =
          new GitHubCheckRunClient.CombinedStatus.StatusDetail(2L, "failure", "deploy", "desc");
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CombinedStatus("failure", 2, List.of(status1, status2)));

      var result =
          evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", List.of("build", "lint"));

      assertEquals(2, result.offendingChecks().size());
      assertTrue(result.offendingChecks().stream().anyMatch(c -> "build".equals(c.name())));
      assertTrue(result.offendingChecks().stream().anyMatch(c -> "lint".equals(c.name())));
      assertFalse(result.offendingChecks().stream().anyMatch(c -> "test".equals(c.name())));
      assertFalse(result.offendingChecks().stream().anyMatch(c -> "deploy".equals(c.name())));
    }

    @Test
    void shouldMarkMissingRequiredChecksAsPending() {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(0, List.of()));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));

      var result =
          evaluator.evaluateCiChecks(
              "auth", "owner", "repo", "sha", List.of("build", "thrillhousebot"));

      assertEquals(1, result.offendingChecks().size());
      var check = result.offendingChecks().get(0);
      assertEquals("build", check.name());
      assertEquals("missing", check.type());
      assertEquals("pending", check.status());
    }

    @Test
    void shouldEvaluateStatusesAndConclusionsCorrectly() {
      var runPending =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("build")
              .status("in_progress")
              .build();
      var runFailed =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(2L)
              .name("test")
              .status("completed")
              .conclusion("failure")
              .build();
      var runSkipped =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(3L)
              .name("docs")
              .status("completed")
              .conclusion("skipped")
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CheckRunsResponse(
                  3, List.of(runPending, runFailed, runSkipped)));

      var statusPending =
          new GitHubCheckRunClient.CombinedStatus.StatusDetail(1L, "pending", "lint", "desc");
      var statusError =
          new GitHubCheckRunClient.CombinedStatus.StatusDetail(2L, "error", "security", "desc");
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CombinedStatus(
                  "pending", 2, List.of(statusPending, statusError)));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(4, result.offendingChecks().size());

      var build =
          result.offendingChecks().stream()
              .filter(c -> "build".equals(c.name()))
              .findFirst()
              .orElseThrow();
      assertEquals("pending", build.status());

      var test =
          result.offendingChecks().stream()
              .filter(c -> "test".equals(c.name()))
              .findFirst()
              .orElseThrow();
      assertEquals("failing", test.status());

      assertFalse(result.offendingChecks().stream().anyMatch(c -> "docs".equals(c.name())));

      var lint =
          result.offendingChecks().stream()
              .filter(c -> "lint".equals(c.name()))
              .findFirst()
              .orElseThrow();
      assertEquals("pending", lint.status());

      var security =
          result.offendingChecks().stream()
              .filter(c -> "security".equals(c.name()))
              .findFirst()
              .orElseThrow();
      assertEquals("failing", security.status());
    }

    @Test
    void shouldPageThroughCheckRunsUntilAShortPageIsReturned() {
      var fullPage = new java.util.ArrayList<GitHubCheckRunClient.CheckRunsResponse.CheckRun>();
      for (int i = 0; i < 100; i++) {
        fullPage.add(
            GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(i)
                .name("check-" + i)
                .status("completed")
                .conclusion("failure")
                .build());
      }
      var lastPage =
          List.of(
              GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(100L)
                  .name("check-100")
                  .status("completed")
                  .conclusion("failure")
                  .build());
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(101, fullPage))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(101, lastPage));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(101, result.offendingChecks().size());
      verify(checkRunClient).getCheckRuns(any(), any(), any(), any(), any(), eq(100), eq(1));
      verify(checkRunClient).getCheckRuns(any(), any(), any(), any(), any(), eq(100), eq(2));
    }

    @Test
    void shouldPageThroughCombinedStatusUntilAShortPageIsReturned() {
      var fullStatusPage =
          new java.util.ArrayList<GitHubCheckRunClient.CombinedStatus.StatusDetail>();
      for (int i = 0; i < 100; i++) {
        fullStatusPage.add(
            new GitHubCheckRunClient.CombinedStatus.StatusDetail(i, "failure", "ctx-" + i, "d"));
      }
      var lastStatusPage =
          List.of(
              new GitHubCheckRunClient.CombinedStatus.StatusDetail(
                  100L, "failure", "ctx-100", "d"));
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(0, List.of()));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("failure", 101, fullStatusPage))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("failure", 101, lastStatusPage));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(101, result.offendingChecks().size());
      verify(checkRunClient).getCombinedStatus(any(), any(), any(), any(), any(), eq(100), eq(2));
    }

    @Test
    void shouldStopPagingAtTheMaxPagesGuard() {
      var fullRuns = new java.util.ArrayList<GitHubCheckRunClient.CheckRunsResponse.CheckRun>();
      var fullStatuses =
          new java.util.ArrayList<GitHubCheckRunClient.CombinedStatus.StatusDetail>();
      for (int i = 0; i < GitHubCheckRunClient.CI_PER_PAGE; i++) {
        fullRuns.add(
            GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(i)
                .name("run-" + i)
                .status("completed")
                .conclusion("failure")
                .build());
        fullStatuses.add(
            new GitHubCheckRunClient.CombinedStatus.StatusDetail(i, "failure", "status-" + i, "d"));
      }
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CheckRunsResponse(
                  GitHubCheckRunClient.CI_PER_PAGE, fullRuns));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CombinedStatus(
                  "failure", GitHubCheckRunClient.CI_PER_PAGE, fullStatuses));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(2 * GitHubCheckRunClient.CI_PER_PAGE, result.offendingChecks().size());
      verify(checkRunClient, times(GitHubCheckRunClient.CI_MAX_PAGES))
          .getCheckRuns(
              any(), any(), any(), any(), any(), eq(GitHubCheckRunClient.CI_PER_PAGE), anyInt());
      verify(checkRunClient, times(GitHubCheckRunClient.CI_MAX_PAGES))
          .getCombinedStatus(
              any(), any(), any(), any(), any(), eq(GitHubCheckRunClient.CI_PER_PAGE), anyInt());
    }

    @Test
    void shouldBreakWhenCheckRunsAndStatusResponsesAreNull() {
      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);
      assertTrue(result.unreadable());
    }

    @Test
    void shouldTreatCompletedRunWithNullConclusionAsFailing() {
      var run =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("build")
              .status("completed")
              .conclusion(null)
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(1, List.of(run)));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(1, result.offendingChecks().size());
      assertEquals("failing", result.offendingChecks().get(0).status());
    }

    @Test
    void shouldDeduplicateContextReportedAsBothCheckRunAndStatus() {
      var run =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("build")
              .status("completed")
              .conclusion("failure")
              .build();
      var dupRun =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(2L)
              .name("build")
              .status("completed")
              .conclusion("failure")
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(2, List.of(run, dupRun)));
      var status =
          new GitHubCheckRunClient.CombinedStatus.StatusDetail(1L, "failure", "build", "d");
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("failure", 1, List.of(status)));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(1, result.offendingChecks().size());
      assertEquals("build", result.offendingChecks().get(0).name());
      assertEquals("check-run", result.offendingChecks().get(0).type());
    }

    @Test
    void shouldKeepNonBotChecksWhoseAppAndNameDoNotMatch() {
      var appWithName =
          new GitHubCheckRunClient.CheckRunsResponse.CheckRun.App(
              9L, "github-actions", "GitHub Actions");
      var appNoName = new GitHubCheckRunClient.CheckRunsResponse.CheckRun.App(8L, "circleci", null);
      var named =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
              .name("build")
              .status("completed")
              .conclusion("failure")
              .app(appWithName)
              .build();
      var namelessApp =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(3L)
              .name("deploy")
              .status("completed")
              .conclusion("failure")
              .app(appNoName)
              .build();
      var nullNamed =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(2L)
              .name(null)
              .status("completed")
              .conclusion("failure")
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CheckRunsResponse(
                  3, List.of(named, namelessApp, nullNamed)));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);

      assertEquals(3, result.offendingChecks().size());
      assertTrue(result.offendingChecks().stream().anyMatch(c -> "build".equals(c.name())));
      assertTrue(result.offendingChecks().stream().anyMatch(c -> "deploy".equals(c.name())));
    }

    @Test
    void shouldHandleNullChecksAndStatusesGracefully() {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(0, null));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("pending", 0, null));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);
      assertTrue(result.offendingChecks().isEmpty());
    }

    @Test
    void shouldHandleExceptionsGracefully() {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenThrow(new RuntimeException("failed"));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenThrow(new RuntimeException("failed"));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", null);
      assertTrue(result.unreadable());
      assertTrue(result.offendingChecks().isEmpty());
    }
  }

  @Nested
  class ResolveRequiredContexts {

    private GitHubCheckRunClient.BranchRule.Parameters.RequiredCheck check(String context) {
      return new GitHubCheckRunClient.BranchRule.Parameters.RequiredCheck(context, null);
    }

    private GitHubCheckRunClient.BranchRule statusCheckRule(
        GitHubCheckRunClient.BranchRule.Parameters.RequiredCheck... checks) {
      return new GitHubCheckRunClient.BranchRule(
          "required_status_checks",
          new GitHubCheckRunClient.BranchRule.Parameters(List.of(checks)));
    }

    private void stubClassic(GitHubCheckRunClient.RequiredStatusChecks protection) {
      when(checkRunClient.getRequiredStatusChecks(
              anyString(), anyString(), anyString(), anyString(), anyString()))
          .thenReturn(protection);
    }

    @Test
    void returnsEmptyWhenBaseBranchIsBlank() {
      assertTrue(evaluator.resolveRequiredContexts("auth", "owner", "repo", "").isEmpty());
      assertTrue(evaluator.resolveRequiredContexts("auth", "owner", "repo", null).isEmpty());
      verify(checkRunClient, never())
          .getBranchRules(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void fallsBackToClassicWhenRulesetLookupThrows() {
      when(checkRunClient.getBranchRules(
              anyString(), anyString(), anyString(), anyString(), anyString()))
          .thenThrow(new RuntimeException("rules boom"));
      stubClassic(new GitHubCheckRunClient.RequiredStatusChecks(List.of("build"), List.of()));

      assertEquals(
          List.of("build"),
          evaluator.resolveRequiredContexts("auth", "owner", "repo", "main").orElseThrow());
    }

    @Test
    void fallsBackToClassicWhenNoRulesetGovernsBranch() {
      when(checkRunClient.getBranchRules(
              anyString(), anyString(), anyString(), anyString(), anyString()))
          .thenReturn(List.of());
      stubClassic(new GitHubCheckRunClient.RequiredStatusChecks(List.of("build"), List.of()));

      assertEquals(
          List.of("build"),
          evaluator.resolveRequiredContexts("auth", "owner", "repo", "main").orElseThrow());
    }

    @Test
    void skipsRequiredStatusChecksRuleWithNullParameters() {
      when(checkRunClient.getBranchRules(
              anyString(), anyString(), anyString(), anyString(), anyString()))
          .thenReturn(List.of(new GitHubCheckRunClient.BranchRule("required_status_checks", null)));
      when(checkRunClient.getRequiredStatusChecks(
              anyString(), anyString(), anyString(), anyString(), anyString()))
          .thenThrow(new RuntimeException("Not Found, status code 404"));

      var result = evaluator.resolveRequiredContexts("auth", "owner", "repo", "main");
      assertTrue(result.isPresent());
      assertTrue(result.orElseThrow().isEmpty());
    }

    @Test
    void skipsRequiredCheckWithNullContext() {
      when(checkRunClient.getBranchRules(
              anyString(), anyString(), anyString(), anyString(), anyString()))
          .thenReturn(List.of(statusCheckRule(check(null), check("build"))));
      when(checkRunClient.getRequiredStatusChecks(
              anyString(), anyString(), anyString(), anyString(), anyString()))
          .thenThrow(new RuntimeException("Not Found, status code 404"));

      assertEquals(
          List.of("build"),
          evaluator.resolveRequiredContexts("auth", "owner", "repo", "main").orElseThrow());
    }

    @Test
    void unionsRulesetAndClassicContextsWithoutDuplicates() {
      when(checkRunClient.getBranchRules(
              anyString(), anyString(), anyString(), anyString(), anyString()))
          .thenReturn(List.of(statusCheckRule(check("build"), check("lint"))));
      stubClassic(
          new GitHubCheckRunClient.RequiredStatusChecks(List.of("lint", "deploy"), List.of()));

      assertEquals(
          List.of("build", "lint", "deploy"),
          evaluator.resolveRequiredContexts("auth", "owner", "repo", "main").orElseThrow());
    }

    @Test
    void returnsEmptyWhenNeitherMechanismGovernsBranch() {
      when(checkRunClient.getBranchRules(
              anyString(), anyString(), anyString(), anyString(), anyString()))
          .thenReturn(null);
      stubClassic(null);

      assertTrue(evaluator.resolveRequiredContexts("auth", "owner", "repo", "main").isEmpty());
    }
  }

  @Nested
  class CiGatingModes {

    @Test
    void offModeSkipsCiFetchAndReturnsClearEvaluation() {
      var off = new CiStatusEvaluator(checkRunClient, new BotIdentity(Set.of()), CiGatingMode.OFF);

      var result = off.evaluateCiChecks("auth", "owner", "repo", "sha", List.of("build"));

      assertTrue(result.offendingChecks().isEmpty());
      assertFalse(result.unreadable());
      assertTrue(result.requiredContextsKnown());
      verify(checkRunClient, never()).getAllCheckRuns(any(), any(), any(), any(), any());
      verify(checkRunClient, never()).getAllCombinedStatus(any(), any(), any(), any(), any());
    }

    @Test
    void offModeSkipsRequiredContextLookup() {
      var off = new CiStatusEvaluator(checkRunClient, new BotIdentity(Set.of()), CiGatingMode.OFF);

      assertEquals(
          List.of(), off.resolveRequiredContexts("auth", "owner", "repo", "main").orElseThrow());
      verify(checkRunClient, never())
          .getBranchRules(anyString(), anyString(), anyString(), anyString(), anyString());
      verify(checkRunClient, never())
          .getRequiredStatusChecks(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void warnModeStillEvaluatesOffendingChecks() {
      var warn =
          new CiStatusEvaluator(checkRunClient, new BotIdentity(Set.of()), CiGatingMode.WARN);
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CheckRunsResponse(
                  1,
                  List.of(
                      GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
                          .name("build")
                          .status("completed")
                          .conclusion("failure")
                          .build())));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("failure", 0, List.of()));

      var result = warn.evaluateCiChecks("auth", "owner", "repo", "sha", List.of("build"));

      assertEquals(1, result.offendingChecks().size());
      assertEquals("build", result.offendingChecks().get(0).name());
      assertFalse(result.unreadable());
    }

    @Test
    void configConstructorParsesCiGatingMode() {
      var config = mock(dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.class);
      var review =
          mock(dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.ReviewConfig.class);
      when(config.review()).thenReturn(review);
      when(review.ciGating()).thenReturn("off");
      var ciContext =
          mock(dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.CiContextConfig.class);
      when(review.ciContext()).thenReturn(ciContext);
      var staticAnalysis =
          mock(
              dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.StaticAnalysisConfig.class);
      when(review.staticAnalysis()).thenReturn(staticAnalysis);

      var fromConfig =
          new CiStatusEvaluator(
              checkRunClient, mock(GitHubTokenReads.class), new BotIdentity(Set.of()), config);
      var result = fromConfig.evaluateCiChecks("auth", "owner", "repo", "sha", List.of("build"));

      assertTrue(result.offendingChecks().isEmpty());
      verify(checkRunClient, never()).getAllCheckRuns(any(), any(), any(), any(), any());
    }

    @Test
    void configConstructorReadsCiForTheCiFailureContextWithTheGateOff() {
      var config = mock(dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.class);
      var review =
          mock(dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.ReviewConfig.class);
      when(config.review()).thenReturn(review);
      when(review.ciGating()).thenReturn("off");
      var ciContext =
          mock(dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.CiContextConfig.class);
      when(review.ciContext()).thenReturn(ciContext);
      when(ciContext.enabled()).thenReturn(true);
      var build =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(5L)
              .name("build")
              .status("completed")
              .conclusion("failure")
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(1, List.of(build)));

      var fromConfig =
          new CiStatusEvaluator(
              checkRunClient, mock(GitHubTokenReads.class), new BotIdentity(Set.of()), config);
      var result = fromConfig.evaluateCiChecks("auth", "owner", "repo", "sha", List.of("build"));

      assertTrue(result.offendingChecks().isEmpty());
      assertEquals(
          List.of("build"), result.failures().failed().stream().map(f -> f.name()).toList());
    }

    @Test
    void configConstructorReadsCiForTheStaticAnalysisContextWithTheGateOff() {
      var config = mock(dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.class);
      var review =
          mock(dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.ReviewConfig.class);
      when(config.review()).thenReturn(review);
      when(review.ciGating()).thenReturn("off");
      var ciContext =
          mock(dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.CiContextConfig.class);
      when(review.ciContext()).thenReturn(ciContext);
      var staticAnalysis =
          mock(
              dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.StaticAnalysisConfig.class);
      when(review.staticAnalysis()).thenReturn(staticAnalysis);
      when(staticAnalysis.enabled()).thenReturn(true);
      var codeql =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(7L)
              .name("CodeQL")
              .status("completed")
              .conclusion("success")
              .output(
                  new GitHubCheckRunClient.CheckRunsResponse.CheckRun.CheckRunOutput(
                      "1 alert", "s", 1))
              .build();
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(1, List.of(codeql)));

      var fromConfig =
          new CiStatusEvaluator(
              checkRunClient, mock(GitHubTokenReads.class), new BotIdentity(Set.of()), config);
      var result = fromConfig.evaluateCiChecks("auth", "owner", "repo", "sha", List.of("build"));

      assertTrue(result.offendingChecks().isEmpty());
      assertEquals(
          List.of(new CiStatusEvaluator.AnnotatedCheck("CodeQL", "success", 7L, null)),
          result.failures().annotated());
    }

    @Test
    void nullModeFallsBackToStrictAndStillEvaluates() {
      var fallback =
          new CiStatusEvaluator(checkRunClient, new BotIdentity(Set.of()), (CiGatingMode) null);
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CheckRunsResponse(
                  1,
                  List.of(
                      GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(1L)
                          .name("build")
                          .status("completed")
                          .conclusion("failure")
                          .build())));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CombinedStatus("failure", 0, List.of()));

      var result = fallback.evaluateCiChecks("auth", "owner", "repo", "sha", List.of("build"));

      assertEquals(1, result.offendingChecks().size());
    }
  }

  /** The CI-failure review context (#59) read off the same CI walk the gate makes. */
  @Nested
  class FailureContextCapture {

    private GitHubCheckRunClient.CheckRunsResponse.CheckRun run(
        long id, String name, String status, String conclusion, String slug, String title) {
      return GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(id)
          .name(name)
          .status(status)
          .conclusion(conclusion)
          .app(
              slug == null
                  ? null
                  : new GitHubCheckRunClient.CheckRunsResponse.CheckRun.App(1L, slug, slug))
          .output(
              title == null
                  ? null
                  : new GitHubCheckRunClient.CheckRunsResponse.CheckRun.CheckRunOutput(
                      title, "summary of " + name, 3))
          .build();
    }

    private void stubCi(
        List<GitHubCheckRunClient.CheckRunsResponse.CheckRun> runs,
        List<GitHubCheckRunClient.CombinedStatus.StatusDetail> statuses) {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(runs.size(), runs));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(
              new GitHubCheckRunClient.CombinedStatus("failure", statuses.size(), statuses));
    }

    @Test
    void capturesEveryFailingAndPendingCheckRequiredOrNotWithoutTheBotsOwn() {
      stubCi(
          List.of(
              run(1L, "build", "completed", "failure", "github-actions", "2 tests failed"),
              run(2L, "lint", "completed", "failure", "github-actions", "style"),
              run(3L, "e2e", "in_progress", null, "github-actions", null),
              run(4L, "ThrillhouseBot Review", "completed", "failure", "thrillhousebot", null),
              run(5L, "docs", "completed", "success", null, null),
              run(6L, null, "completed", "failure", null, null)),
          List.of(
              new GitHubCheckRunClient.CombinedStatus.StatusDetail(
                  7L, "error", "codecov/patch", "85% (-2%) below target"),
              new GitHubCheckRunClient.CombinedStatus.StatusDetail(
                  8L, "pending", "build", "queued again"),
              new GitHubCheckRunClient.CombinedStatus.StatusDetail(
                  9L, "failure", "lint", "status copy")));

      var result = evaluator.evaluateCiChecks("auth", "owner", "repo", "sha", List.of("build"));

      assertEquals(
          List.of("build"),
          result.offendingChecks().stream().map(ReviewResult.CiCheck::name).toList(),
          "the gate still only holds on the required check");
      var failed = result.failures().failed();
      assertEquals(
          List.of("build", "lint", "codecov/patch"),
          failed.stream().map(CiStatusEvaluator.FailedCheck::name).toList(),
          "optional failures explain defects too; the bot's own check and a nameless run do not");
      var build = failed.get(0);
      assertEquals(1L, build.checkRunId());
      assertEquals("github-actions", build.appSlug());
      assertEquals("2 tests failed", build.title());
      assertEquals("summary of build", build.summary());
      assertEquals(3, build.annotationsCount());
      assertEquals("style", failed.get(1).title(), "the check-run detail wins over a status copy");
      var codecov = failed.get(2);
      assertEquals(0L, codecov.checkRunId(), "a status has no run to fetch annotations from");
      assertNull(codecov.appSlug());
      assertEquals("85% (-2%) below target", codecov.summary());
      assertEquals(1, result.failures().pending(), "a failed name is not also counted pending");
    }

    @Test
    void aFailingRunWithNoOutputPanelCarriesNoDetail() {
      stubCi(List.of(run(1L, "build", "completed", "timed_out", null, null)), List.of());

      var failed = evaluator.evaluateCiChecks("a", "o", "r", "sha", null).failures().failed();

      assertEquals(1, failed.size());
      assertNull(failed.get(0).title());
      assertNull(failed.get(0).summary());
      assertEquals(0, failed.get(0).annotationsCount());
      assertEquals("timed_out", failed.get(0).conclusion());
    }

    @Test
    void capturesCompletedCheckRunsWithAnnotationsButNotTheBotsOwnPendingOrUnannotatedOnes() {
      var unannotated =
          GitHubCheckRunClient.CheckRunsResponse.CheckRun.builder(9L)
              .name("format")
              .status("completed")
              .conclusion("success")
              .output(
                  new GitHubCheckRunClient.CheckRunsResponse.CheckRun.CheckRunOutput("ok", "", 0))
              .build();
      stubCi(
          List.of(
              run(1L, "CodeQL", "completed", "success", "github-advanced-security", "1 alert"),
              run(2L, "lint", "completed", "neutral", "github-actions", "3 warnings"),
              run(3L, "docs", "completed", "success", "github-actions", null),
              run(4L, "build", "completed", "failure", "github-actions", "boom"),
              run(5L, "e2e", "in_progress", null, "github-actions", "running"),
              run(6L, CheckRunManager.CHECK_NAME, "completed", "success", "thrillhousebot", "ok"),
              run(7L, "CodeQL", "completed", "success", "github-advanced-security", "again"),
              run(8L, null, "completed", "success", "github-actions", "nameless"),
              unannotated),
          List.of());

      var annotated = evaluator.evaluate("auth", "owner", "repo", "sha", "main").failures();

      assertEquals(
          List.of(
              new CiStatusEvaluator.AnnotatedCheck(
                  "CodeQL", "success", 1L, "github-advanced-security"),
              new CiStatusEvaluator.AnnotatedCheck("lint", "neutral", 2L, "github-actions"),
              new CiStatusEvaluator.AnnotatedCheck("build", "failure", 4L, "github-actions"),
              // A second run of the same name is its own check run, kept by id.
              new CiStatusEvaluator.AnnotatedCheck(
                  "CodeQL", "success", 7L, "github-advanced-security")),
          annotated.annotated());
      assertEquals(List.of("build"), annotated.failed().stream().map(f -> f.name()).toList());
    }

    @Test
    void withTheGateOffItReadsCiForTheContextButNeverHoldsApproval() {
      var contextOnly =
          new CiStatusEvaluator(checkRunClient, new BotIdentity(Set.of()), CiGatingMode.OFF, true);
      stubCi(
          List.of(run(1L, "build", "completed", "failure", "github-actions", "boom")), List.of());

      var result = contextOnly.evaluate("auth", "owner", "repo", "sha", "main");

      assertTrue(result.offendingChecks().isEmpty());
      assertFalse(result.unreadable());
      assertEquals("build", result.failures().failed().get(0).name());
      verify(checkRunClient, never()).getBranchRules(any(), any(), any(), any(), any());
    }

    @Test
    void withTheGateOffAnUnreadableSourceStillDoesNotHoldApproval() {
      var contextOnly =
          new CiStatusEvaluator(checkRunClient, new BotIdentity(Set.of()), CiGatingMode.OFF, true);
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenThrow(new RuntimeException("503"));
      when(checkRunClient.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenThrow(new RuntimeException("503"));

      var result = contextOnly.evaluate("auth", "owner", "repo", "sha", "main");

      assertFalse(result.unreadable());
      assertTrue(result.failures().failed().isEmpty());
    }

    @Test
    void theCheckRunReReadReadsOnlyTheCheckRuns() {
      var runs =
          List.of(
              run(1L, "build", "completed", "success", "github-actions", null),
              run(2L, "test", "completed", "failure", "github-actions", "1 test failed"),
              run(3L, "e2e", "queued", null, "github-actions", null),
              run(4L, CheckRunManager.CHECK_NAME, "in_progress", null, "thrillhousebot", null));
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(runs.size(), runs));

      var failures = evaluator.checkRunFailures("auth", "owner", "repo", "sha").orElseThrow();
      // #1092: the passing check counts as reported; the bot's own check does not.
      assertEquals(3, failures.reported());

      assertEquals(
          List.of("test"),
          failures.failed().stream().map(CiStatusEvaluator.FailedCheck::name).toList());
      assertEquals("1 test failed", failures.failed().get(0).title());
      assertEquals(1, failures.pending());
      verify(checkRunClient, never())
          .getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt());
      verify(checkRunClient, never()).getBranchRules(any(), any(), any(), any(), any());
    }

    @Test
    void anUnreadableCheckRunReReadIsEmpty() {
      when(checkRunClient.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
          .thenThrow(new RuntimeException("503"));

      assertTrue(evaluator.checkRunFailures("auth", "owner", "repo", "sha").isEmpty());
    }

    @Test
    void failuresBuiltWithoutACountOfReportedChecksCountTheFailedAndPendingOnes() {
      var failed = new CiStatusEvaluator.FailedCheck("test", "failure", 2L, null, null, null, 0);

      assertEquals(3, new CiStatusEvaluator.CiFailures(List.of(failed), 2).reported());
      assertEquals(0, CiStatusEvaluator.CiFailures.NONE.reported());
    }

    @Test
    void anEvaluationBuiltWithoutDetailCarriesNone() {
      var evaluation = new CiStatusEvaluator.CiEvaluation(List.of(), false, true, null);

      assertSame(CiStatusEvaluator.CiFailures.NONE, evaluation.failures());
      assertSame(
          CiStatusEvaluator.CiFailures.NONE,
          new CiStatusEvaluator.CiEvaluation(List.of(), false).failures());
    }
  }
}
