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

import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient.CheckRunsResponse.CheckRun;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads.CommitRun;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SupersededCheckRunsTest {

  private static final long CI = 1L;
  private static final long DOCS = 2L;
  private static final long OLD_SUITE = 10L;
  private static final long NEW_SUITE = 20L;

  private static CheckRun check(long suite, String name, String conclusion) {
    return new CheckRun(
        suite * 100 + name.length(),
        name,
        conclusion == null ? "in_progress" : "completed",
        conclusion,
        null,
        null,
        new CheckRun.CheckSuite(suite));
  }

  private static CommitRun replaced() {
    return new CommitRun(CI, "PULL_REQUEST", 1, OLD_SUITE, true, false);
  }

  private static CommitRun newer(boolean completed, boolean succeededOrFailed) {
    return new CommitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, completed, succeededOrFailed);
  }

  @Test
  void aCancelledCheckTheNewestRunReportsIsLeftOut() {
    var passed = check(NEW_SUITE, "test", "success");

    var judged =
        SupersededCheckRuns.judge(
            List.of(check(OLD_SUITE, "test", "cancelled"), passed),
            List.of(newer(false, false), replaced()));

    assertEquals(List.of(passed), judged);
  }

  @Test
  void aReplacedRunListedTwiceIsStillJudged() {
    var judged =
        SupersededCheckRuns.judge(
            List.of(check(OLD_SUITE, "test", "cancelled")),
            List.of(replaced(), replaced(), newer(true, true)));

    assertEquals(List.of(), judged);
  }

  @Test
  void aCancelledCheckWithNoNamesakeIsLeftOutOnceTheNewestRunSucceededOrFailed() {
    var matrix = check(NEW_SUITE, "native-build (amd64)", "success");

    var judged =
        SupersededCheckRuns.judge(
            List.of(check(OLD_SUITE, "native-build", "cancelled"), matrix),
            List.of(replaced(), newer(true, true)));

    assertEquals(List.of(matrix), judged);
  }

  @Test
  void aCancelledCheckIsPendingWhileTheNewestRunHasNotReportedIt() {
    var judged =
        SupersededCheckRuns.judge(
            List.of(check(OLD_SUITE, "native-build", "cancelled")),
            List.of(replaced(), newer(false, false)));

    assertEquals(1, judged.size());
    assertEquals("native-build", judged.getFirst().name());
    assertEquals("queued", judged.getFirst().status());
    assertNull(judged.getFirst().conclusion());
  }

  @Test
  void aCancelledCheckStandsWhenTheNewestRunWasCancelledOrSkippedWithoutIt() {
    var cancelled = check(OLD_SUITE, "test", "cancelled");

    var judged =
        SupersededCheckRuns.judge(List.of(cancelled), List.of(replaced(), newer(true, false)));

    assertEquals(List.of(cancelled), judged);
  }

  @Test
  void aSameNamedCheckOfAnotherWorkflowDoesNotReplaceACancelledOne() {
    var cancelled = check(OLD_SUITE, "build", "cancelled");
    var otherWorkflow = check(NEW_SUITE, "build", "success");

    var judged =
        SupersededCheckRuns.judge(
            List.of(cancelled, otherWorkflow),
            List.of(replaced(), new CommitRun(DOCS, "PULL_REQUEST", 9, NEW_SUITE, true, true)));

    assertEquals(List.of(cancelled, otherWorkflow), judged);
  }

  @Test
  void aRunOfAnotherEventDoesNotReplaceARun() {
    var cancelled = check(OLD_SUITE, "test", "cancelled");

    var judged =
        SupersededCheckRuns.judge(
            List.of(cancelled),
            List.of(replaced(), new CommitRun(CI, "PUSH", 2, NEW_SUITE, true, true)));

    assertEquals(List.of(cancelled), judged);
  }

  @Test
  void aFailedCheckTheNewestRunEndedWithoutAndThatRunsOwnChecksStand() {
    var failed = check(OLD_SUITE, "lint", "failure");
    var newestCancelled = check(NEW_SUITE, "test", "cancelled");

    var judged =
        SupersededCheckRuns.judge(
            List.of(failed, newestCancelled), List.of(replaced(), newer(true, false)));

    assertEquals(List.of(failed, newestCancelled), judged);
  }

  /**
   * The rule, once: a check that did not pass in a replaced run is judged by the newest run of its
   * workflow and event. That run's own result stands when it reports a check of the same name;
   * until it does, the check is pending while the run goes on. Once the run has ended without it, a
   * check that failed stands, since it ran and nothing ran it again, and a cancelled one is left
   * out when the run ended in success or failure, since a job stopped before its matrix expanded
   * has no namesake (#1575). A newest run that was itself cancelled or skipped settles nothing.
   */
  @ParameterizedTest(name = "{0} before, newest run {1}, which reports {2}: {3}")
  @CsvSource({
    "cancelled, running,   test,           LEFT_OUT",
    "cancelled, success,   test,           LEFT_OUT",
    "cancelled, failure,   test,           LEFT_OUT",
    "cancelled, cancelled, test,           LEFT_OUT",
    "cancelled, running,   ,               PENDING",
    "cancelled, running,   'test (17, x)', PENDING",
    "cancelled, success,   ,               LEFT_OUT",
    "cancelled, success,   'test (17, x)', LEFT_OUT",
    "cancelled, failure,   ,               LEFT_OUT",
    "cancelled, cancelled, ,               STANDS",
    "failure,   running,   test,           LEFT_OUT",
    "failure,   success,   test,           LEFT_OUT",
    "failure,   failure,   test,           LEFT_OUT",
    "failure,   cancelled, test,           LEFT_OUT",
    "failure,   running,   ,               PENDING",
    "failure,   success,   ,               STANDS",
    "failure,   success,   'test (17, x)', STANDS",
    "failure,   failure,   ,               STANDS",
    "failure,   cancelled, ,               STANDS",
    "timed_out, success,   test,           LEFT_OUT",
    "timed_out, running,   ,               PENDING",
    "timed_out, success,   ,               STANDS",
  })
  void aCheckOfAReplacedRunIsJudgedByTheNewestRun(
      String before, String newestRun, String reported, String expected) {
    var old = check(OLD_SUITE, "test", before);
    var other = check(NEW_SUITE, "lint", "success");
    var checkRuns = new ArrayList<>(List.of(old, other));
    if (reported != null) {
      checkRuns.add(check(NEW_SUITE, reported, "success"));
    }
    boolean ended = !"running".equals(newestRun);
    boolean succeededOrFailed = "success".equals(newestRun) || "failure".equals(newestRun);

    var judged =
        SupersededCheckRuns.judge(checkRuns, List.of(replaced(), newer(ended, succeededOrFailed)));

    var mine = judged.stream().filter(run -> run.checkSuite().id() == OLD_SUITE).toList();
    switch (expected) {
      case "LEFT_OUT" -> assertEquals(List.of(), mine);
      case "STANDS" -> assertEquals(List.of(old), mine);
      default -> {
        assertEquals(1, mine.size());
        assertEquals("queued", mine.getFirst().status());
        assertNull(mine.getFirst().conclusion());
      }
    }
    assertTrue(judged.contains(other), "the newest run's own checks stand");
  }

  /**
   * What the namesake in the newest run did decides for a check that failed: only a namesake that
   * succeeded clears the failure, and one that failed takes its place. A namesake that was skipped,
   * ended neutral or was cancelled did not run the check again, so the failure stands; one still
   * running makes it pending. A cancelled check never ran to a result, so any namesake replaces it
   * (#1575).
   */
  @ParameterizedTest(name = "{0} before, namesake in the newest run {1}: {2}")
  @CsvSource({
    "failure,   success,   LEFT_OUT",
    "failure,   failure,   LEFT_OUT",
    "failure,   timed_out, LEFT_OUT",
    "failure,   skipped,   STANDS",
    "failure,   neutral,   STANDS",
    "failure,   cancelled, STANDS",
    "failure,   running,   PENDING",
    "timed_out, success,   LEFT_OUT",
    "timed_out, skipped,   STANDS",
    "timed_out, running,   PENDING",
    "cancelled, success,   LEFT_OUT",
    "cancelled, failure,   LEFT_OUT",
    "cancelled, skipped,   LEFT_OUT",
    "cancelled, neutral,   LEFT_OUT",
    "cancelled, cancelled, LEFT_OUT",
    "cancelled, running,   LEFT_OUT",
  })
  void aFailedCheckIsClearedOnlyByANamesakeThatSucceeded(
      String before, String namesakeDid, String expected) {
    boolean running = "running".equals(namesakeDid);
    var old = check(OLD_SUITE, "test", before);
    var namesake = check(NEW_SUITE, "test", running ? null : namesakeDid);

    var judged =
        SupersededCheckRuns.judge(
            List.of(old, namesake), List.of(replaced(), newer(!running, !running)));

    var mine = judged.stream().filter(run -> run.checkSuite().id() == OLD_SUITE).toList();
    switch (expected) {
      case "LEFT_OUT" -> assertEquals(List.of(), mine);
      case "STANDS" -> assertEquals(List.of(old), mine);
      default -> {
        assertEquals(1, mine.size());
        assertEquals("queued", mine.getFirst().status());
        assertNull(mine.getFirst().conclusion());
      }
    }
    assertTrue(judged.contains(namesake), "the newest run's own check stands");
  }

  /** Two checks of the name in the newest run: one that did not succeed keeps the failure. */
  @Test
  void aFailedCheckStandsUnlessEveryNamesakeSucceeded() {
    var failed = check(OLD_SUITE, "test", "failure");
    var passed = new CheckRun(71L, "test", "completed", "success", null, null, suite(NEW_SUITE));
    var skipped = new CheckRun(72L, "test", "completed", "skipped", null, null, suite(NEW_SUITE));
    var running = new CheckRun(73L, "test", "in_progress", null, null, null, suite(NEW_SUITE));

    assertTrue(
        SupersededCheckRuns.judge(
                List.of(failed, passed, skipped), List.of(replaced(), newer(true, true)))
            .contains(failed));
    var pending =
        SupersededCheckRuns.judge(
            List.of(failed, passed, running), List.of(replaced(), newer(false, false)));
    assertEquals("queued", pending.getFirst().status());
  }

  private static CheckRun.CheckSuite suite(long id) {
    return new CheckRun.CheckSuite(id);
  }

  private static final long LATEST_SUITE = 30L;

  private static CommitRun latest(boolean completed, boolean succeededOrFailed) {
    return new CommitRun(CI, "PULL_REQUEST", 3, LATEST_SUITE, completed, succeededOrFailed);
  }

  /**
   * A check is judged by the newest run that reported a check of its name, not only by the newest
   * run: the first run fails {@code test}, the second passes it, and a third that has no such job
   * leaves the second run's result the current one.
   */
  @Test
  void aCheckIsJudgedByTheNewestRunThatReportedItsName() {
    var failed = check(OLD_SUITE, "test", "failure");
    var passed = check(NEW_SUITE, "test", "success");
    var lint = check(LATEST_SUITE, "lint", "success");

    var judged =
        SupersededCheckRuns.judge(
            List.of(failed, passed, lint),
            List.of(latest(true, true), newer(true, true), replaced()));

    assertEquals(List.of(passed, lint), judged);
  }

  /** The opposite directions of the same rule, each over three runs of one workflow. */
  @Test
  void theNewestRunThatReportedTheNameDecidesWhateverTheOlderOnesDid() {
    var failed = check(OLD_SUITE, "test", "failure");
    var runs = List.of(replaced(), newer(true, true), latest(true, true));

    var skippedSince = check(NEW_SUITE, "test", "skipped");
    assertTrue(
        SupersededCheckRuns.judge(List.of(failed, skippedSince), runs).contains(failed),
        "skipped in the second run, absent from the third: the failure stands");

    var passedThenFailed =
        List.of(
            failed, check(NEW_SUITE, "test", "success"), check(LATEST_SUITE, "test", "failure"));
    assertEquals(
        List.of(passedThenFailed.get(1), passedThenFailed.get(2)),
        SupersededCheckRuns.judge(passedThenFailed, runs),
        "the third run's failure is the one that counts");

    var passedThenSkipped =
        List.of(
            failed, check(NEW_SUITE, "test", "success"), check(LATEST_SUITE, "test", "skipped"));
    assertTrue(
        SupersededCheckRuns.judge(passedThenSkipped, runs).contains(failed),
        "the newest run to report the name skipped it: the failure stands");
  }

  /** A newer run still going on may yet report the check, so an older pass does not settle it. */
  @Test
  void aCheckIsPendingWhileARunNewerThanItsNamesakeIsStillGoingOn() {
    var failed = check(OLD_SUITE, "test", "failure");
    var passed = check(NEW_SUITE, "test", "success");

    var whileTheNewestRuns =
        SupersededCheckRuns.judge(
            List.of(failed, passed), List.of(replaced(), newer(true, true), latest(false, false)));
    assertEquals("queued", whileTheNewestRuns.getFirst().status());

    var whileTheSecondRuns =
        SupersededCheckRuns.judge(
            List.of(failed), List.of(replaced(), newer(false, false), latest(true, true)));
    assertEquals("queued", whileTheSecondRuns.getFirst().status());
  }

  /** With no run reporting the name, the newest run still decides for a cancelled check (#1575). */
  @Test
  void aCancelledCheckNoNewerRunReportedIsJudgedByHowTheNewestRunEnded() {
    var cancelled = check(OLD_SUITE, "native-build", "cancelled");

    assertEquals(
        List.of(),
        SupersededCheckRuns.judge(
            List.of(cancelled), List.of(replaced(), newer(true, false), latest(true, true))));
    assertEquals(
        List.of(cancelled),
        SupersededCheckRuns.judge(
            List.of(cancelled), List.of(replaced(), newer(true, true), latest(true, false))));
  }

  private static CommitRun run(int number, long suite, String branch, String startedAt) {
    return new CommitRun(
        CI,
        "PULL_REQUEST",
        number,
        suite,
        true,
        true,
        "o/r",
        branch,
        Instant.parse(startedAt).toEpochMilli());
  }

  /**
   * A run started again keeps its number and gets a new start time, so the run that ran last is the
   * one that started last: the first run fails {@code test}, the second passes it, and the first is
   * then run again and fails again. Its failure is the current result.
   */
  @Test
  void aRunStartedAgainAfterANewerRunIsTheOneThatRanLast() {
    var failedAgain = check(OLD_SUITE, "test", "failure");
    var passed = check(NEW_SUITE, "test", "success");
    var runs =
        List.of(
            run(1, OLD_SUITE, "feat/x", "2026-11-29T12:00:00Z"),
            run(2, NEW_SUITE, "feat/x", "2026-11-29T11:00:00Z"));

    assertEquals(
        List.of(failedAgain, passed),
        SupersededCheckRuns.judge(List.of(failedAgain, passed), runs));
  }

  /** And the other way round: started again and passing, it replaces the newer run's failure. */
  @Test
  void aRunStartedAgainReplacesTheFailureOfARunWithAHigherNumber() {
    var passedAgain = check(OLD_SUITE, "test", "success");
    var failed = check(NEW_SUITE, "test", "failure");
    var runs =
        List.of(
            run(1, OLD_SUITE, "feat/x", "2026-11-29T12:00:00Z"),
            run(2, NEW_SUITE, "feat/x", "2026-11-29T11:00:00Z"));

    assertEquals(
        List.of(passedAgain), SupersededCheckRuns.judge(List.of(passedAgain, failed), runs));
  }

  /** Runs that started at the same moment, or whose start is not known, go by their number. */
  @Test
  void runsWithNoTellingStartTimeAreOrderedByTheirNumber() {
    var failed = check(OLD_SUITE, "test", "failure");
    var passed = check(NEW_SUITE, "test", "success");

    assertEquals(
        List.of(passed),
        SupersededCheckRuns.judge(
            List.of(failed, passed),
            List.of(
                run(1, OLD_SUITE, "feat/x", "2026-11-29T12:00:00Z"),
                run(2, NEW_SUITE, "feat/x", "2026-11-29T12:00:00Z"))));
    assertEquals(
        List.of(passed),
        SupersededCheckRuns.judge(
            List.of(failed, passed),
            List.of(
                run(1, OLD_SUITE, "feat/x", "2026-11-29T12:00:00Z"),
                new CommitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "o/r", "feat/x", 0L))));
  }

  /**
   * Two pull requests can share a head commit. A run started for another branch, or for a fork's
   * branch of the same name, is another pull request's and replaces nothing here.
   */
  @Test
  void aRunForAnotherHeadBranchOrRepositoryReplacesNothing() {
    var failed = check(OLD_SUITE, "test", "failure");
    var passedElsewhere = check(NEW_SUITE, "test", "success");
    var mine = run(1, OLD_SUITE, "feat/x", "2026-11-29T11:00:00Z");

    assertEquals(
        List.of(failed, passedElsewhere),
        SupersededCheckRuns.judge(
            List.of(failed, passedElsewhere),
            List.of(mine, run(2, NEW_SUITE, "feat/y", "2026-11-29T12:00:00Z"))));
    assertEquals(
        List.of(failed, passedElsewhere),
        SupersededCheckRuns.judge(
            List.of(failed, passedElsewhere),
            List.of(
                mine,
                new CommitRun(
                    CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "fork/r", "feat/x", 2L))));
  }

  /**
   * The limit of what the listing tells: two pull requests from one branch into two bases have the
   * same head repository, branch, commit, workflow and event, and the listing names no pull request
   * a run was started for. A run of one then replaces a run of the other.
   */
  @Test
  void twoPullRequestsFromOneBranchCannotBeToldApart() {
    var failedForOneBase = check(OLD_SUITE, "test", "failure");
    var passedForTheOther = check(NEW_SUITE, "test", "success");

    assertEquals(
        List.of(passedForTheOther),
        SupersededCheckRuns.judge(
            List.of(failedForOneBase, passedForTheOther),
            List.of(
                run(1, OLD_SUITE, "feat/x", "2026-11-29T11:00:00Z"),
                run(2, NEW_SUITE, "feat/x", "2026-11-29T12:00:00Z"))));
  }

  /** A failed check is replaced only by a check of its own name: a longer name is another job. */
  @Test
  void aFailedCheckIsNotReplacedByACheckWhoseNameOnlyStartsTheSame() {
    var failed = check(OLD_SUITE, "deploy", "failure");

    var judged =
        SupersededCheckRuns.judge(
            List.of(
                failed,
                check(NEW_SUITE, "deploy-docs", "success"),
                check(NEW_SUITE, "deploy (prod)", "success")),
            List.of(replaced(), newer(true, true)));

    assertTrue(judged.contains(failed), judged.toString());
  }

  /** A check that passed in the replaced run is not judged: nothing about it holds a verdict. */
  @Test
  void aCheckThatPassedInAReplacedRunStands() {
    var passed = check(OLD_SUITE, "test", "success");
    var skipped = check(OLD_SUITE, "deploy", "skipped");
    var running = check(OLD_SUITE, "lint", null);

    var judged =
        SupersededCheckRuns.judge(
            List.of(passed, skipped, running), List.of(replaced(), newer(false, false)));

    assertEquals(List.of(passed, skipped, running), judged);
  }

  /** A newer run of another workflow or event replaces no failed check either. */
  @Test
  void aFailedCheckIsReplacedOnlyByItsOwnWorkflowAndEvent() {
    var failed = check(OLD_SUITE, "build", "failure");
    var namesake = check(NEW_SUITE, "build", "success");

    assertEquals(
        List.of(failed, namesake),
        SupersededCheckRuns.judge(
            List.of(failed, namesake),
            List.of(replaced(), new CommitRun(DOCS, "PULL_REQUEST", 9, NEW_SUITE, true, true))));
    assertEquals(
        List.of(failed, namesake),
        SupersededCheckRuns.judge(
            List.of(failed, namesake),
            List.of(replaced(), new CommitRun(CI, "PUSH", 2, NEW_SUITE, true, true))));
  }

  @Test
  void aCheckRunWithNoCheckSuiteOrNoNameIsNotJudged() {
    var noSuite = new CheckRun(1L, "test", "completed", "cancelled", null);
    var noName =
        new CheckRun(
            2L, null, "completed", "failure", null, null, new CheckRun.CheckSuite(OLD_SUITE));
    var unnamedNewer =
        new CheckRun(
            9L, null, "completed", "success", null, null, new CheckRun.CheckSuite(NEW_SUITE));

    assertEquals(
        List.of(noSuite, noName, unnamedNewer),
        SupersededCheckRuns.judge(
            List.of(noSuite, noName, unnamedNewer), List.of(replaced(), newer(false, false))));
  }
}
