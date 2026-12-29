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

import static dev.thiagogonzaga.thrillhousebot.github.PullRequestTargetRunJson.asListed;
import static dev.thiagogonzaga.thrillhousebot.github.PullRequestTargetRunJson.fromFork;
import static dev.thiagogonzaga.thrillhousebot.github.PullRequestTargetRunJson.listing;
import static dev.thiagogonzaga.thrillhousebot.github.PullRequestTargetRunJson.with;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient.CheckRunsResponse.CheckRun;
import dev.thiagogonzaga.thrillhousebot.github.GitHubStub;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.kohsuke.github.internal.EnumUtils;
import org.mockito.Answers;

/**
 * #1766: what the CI gate makes of the checks of runs {@code pull_request_target} started, with the
 * run listing read from a loopback GitHub that answers as GitHub does. The first run is in suite 10
 * and started at 10:00, the second in suite 20 and started at 10:10.
 */
class PullRequestTargetChecksTest {

  private static final String FIRST = with(asListed(), "conclusion", "\"cancelled\"");
  private static final String SECOND = second("completed", "\"success\"");

  private final GitHubCheckRunClient checkRuns =
      mock(
          GitHubCheckRunClient.class,
          invocation ->
              invocation.getMethod().isDefault()
                  ? invocation.callRealMethod()
                  : Answers.RETURNS_DEFAULTS.answer(invocation));

  private GitHubStub github;
  private CiStatusEvaluator gate;

  @BeforeEach
  void start() {
    github = GitHubStub.start();
    github.on(
        "GET /repos/o/r",
        GitHubStub.json(
            200, "{\"id\":1,\"name\":\"r\",\"full_name\":\"o/r\",\"owner\":{\"login\":\"o\"}}"));
    var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
    when(config.github().apiUrl()).thenReturn(github.url());
    when(config.httpRequestTimeout()).thenReturn(Duration.ofSeconds(10));
    when(config.review().ciGating()).thenReturn("strict");
    when(checkRuns.getCombinedStatus(any(), any(), any(), any(), any(), anyInt(), anyInt()))
        .thenReturn(new GitHubCheckRunClient.CombinedStatus("success", 0, List.of()));
    var reads = new GitHubTokenReads(HttpClient.newHttpClient(), config);
    gate = new CiStatusEvaluator(checkRuns, reads, new BotIdentity(Set.of()), config);
  }

  @AfterEach
  void stop() {
    github.close();
  }

  private static String second(String status, String conclusion) {
    var run = with(with(asListed(), "id", "43"), "run_number", "4");
    run = with(run, "check_suite_url", "\"https://api.github.com/repos/o/r/check-suites/20\"");
    run = with(run, "created_at", "\"2026-12-26T10:10:00Z\"");
    run = with(run, "run_started_at", "\"2026-12-26T10:10:00Z\"");
    return with(with(run, "status", "\"" + status + "\""), "conclusion", conclusion);
  }

  /** A check of {@code suite} that started a minute after its run. */
  private static CheckRun check(long suite, String conclusion) {
    return CheckRun.builder(suite)
        .name("history")
        .status(conclusion == null ? "in_progress" : "completed")
        .conclusion(conclusion)
        .app(new CheckRun.App(15368L, "github-actions", "GitHub Actions"))
        .checkSuite(new CheckRun.CheckSuite(suite))
        .startedAt("2026-12-26T10:%02d:00Z".formatted(suite - 9))
        .build();
  }

  /**
   * What holds the approval, as {@code name:conclusion} or {@code name:pending}. A listing that
   * could not be read also leaves every check standing, so that is ruled out here.
   */
  private List<String> holding(List<String> runs, CheckRun... checks) {
    github.on("GET /repos/o/r/actions/runs", GitHubStub.json(200, listing(runs)));
    when(checkRuns.getCheckRuns(any(), any(), any(), any(), any(), anyInt(), anyInt()))
        .thenReturn(new GitHubCheckRunClient.CheckRunsResponse(checks.length, List.of(checks)));
    try (var log = CapturedLog.of(CiStatusEvaluator.class)) {
      var holding =
          gate.evaluateCiChecks("Bearer t", "o", "r", "abc", null).offendingChecks().stream()
              .map(
                  check ->
                      check.name() + ":" + (check.isPending() ? "pending" : check.conclusion()))
              .toList();
      assertEquals(List.of(), log.at(Level.WARNING));
      return holding;
    }
  }

  @Test
  void aCancelledCheckThatANewerRunOfTheSameWorkflowAndHeadReplacedDoesNotHoldApproval() {
    try (var log = CapturedLog.of(EnumUtils.class)) {
      assertEquals(
          List.of(), holding(List.of(SECOND, FIRST), check(10, "cancelled"), check(20, "success")));
      assertEquals(List.of(), log.at(Level.WARNING));
    }
  }

  /** A fork's run is listed with the fork as its head repository and with no pull request. */
  @Test
  void aCancelledCheckOfAForksPullRequestIsReplacedByTheNewerRunOfThatFork() {
    var runs =
        Stream.of(SECOND, FIRST)
            .map(
                run ->
                    run.replaceFirst("(?s)\"pull_requests\": \\[.*?\n  ]", "\"pull_requests\": []"))
            .map(run -> fromFork(run, "fork/r"))
            .toList();

    assertEquals(List.of(), holding(runs, check(10, "cancelled"), check(20, "success")));
  }

  @Test
  void theNewerRunsOwnFailureHoldsApproval() {
    assertEquals(
        List.of("history:failure"),
        holding(
            List.of(second("completed", "\"failure\""), FIRST),
            check(10, "cancelled"),
            check(20, "failure")));
  }

  @Test
  void aCheckTheNewerRunHasNotReportedYetIsPending() {
    assertEquals(
        List.of("history:pending"),
        holding(List.of(second("in_progress", "null"), FIRST), check(10, "cancelled")));
  }

  @Test
  void aFailedCheckIsPendingWhileTheNewerRunRepeatsIt() {
    var running = check(20, null);

    assertEquals(
        List.of("history:pending"),
        holding(
            List.of(second("in_progress", "null"), with(asListed(), "conclusion", "\"failure\"")),
            check(10, "failure"),
            running));
  }

  static Stream<Arguments> aRunThatIsNotOfTheSameGroup() {
    var withoutEvent = "  \"event\": \"pull_request_target\",\n";
    return Stream.of(
        Arguments.of("another branch", FIRST, with(SECOND, "head_branch", "\"feat/y\"")),
        Arguments.of("the same branch name of a fork", FIRST, fromFork(SECOND, "fork/r")),
        Arguments.of("the branches of two forks", fromFork(FIRST, "a/r"), fromFork(SECOND, "b/r")),
        Arguments.of("another workflow", FIRST, with(SECOND, "workflow_id", "8")),
        Arguments.of(
            "the same workflow by pull_request", FIRST, with(SECOND, "event", "\"pull_request\"")),
        Arguments.of(
            "an event GitHub does not give",
            FIRST.replace(withoutEvent, ""),
            SECOND.replace(withoutEvent, "")),
        Arguments.of("a null event", with(FIRST, "event", "null"), with(SECOND, "event", "null")),
        Arguments.of(
            "no head branch",
            with(FIRST, "head_branch", "null"),
            with(SECOND, "head_branch", "null")),
        Arguments.of(
            "no head repository", withoutHeadRepository(FIRST), withoutHeadRepository(SECOND)),
        Arguments.of("no start time", FIRST, with(SECOND, "run_started_at", "null")));
  }

  private static String withoutHeadRepository(String run) {
    return run.substring(0, run.indexOf("  \"head_repository\"")) + "  \"head_repository\": null}";
  }

  /** Every other run leaves the check as GitHub reports it, which holds the approval. */
  @ParameterizedTest(name = "{0}")
  @MethodSource
  void aRunThatIsNotOfTheSameGroup(String why, String first, String second) {
    assertEquals(
        List.of("history:cancelled"),
        holding(List.of(second, first), check(10, "cancelled"), check(20, "success")),
        why);
  }

  /** The rule compares the event's name only, so one GitHub adds later forms groups like others. */
  @Test
  void runsOfAnEventAddedLaterReplaceEachOtherAndNoRunOfAnotherEvent() {
    var later = "\"pull_request_of_tomorrow\"";

    assertEquals(
        List.of(),
        holding(
            List.of(with(SECOND, "event", later), with(FIRST, "event", later)),
            check(10, "cancelled"),
            check(20, "success")));
    assertEquals(
        List.of("history:cancelled"),
        holding(
            List.of(with(SECOND, "event", later), FIRST),
            check(10, "cancelled"),
            check(20, "success")));
  }
}
