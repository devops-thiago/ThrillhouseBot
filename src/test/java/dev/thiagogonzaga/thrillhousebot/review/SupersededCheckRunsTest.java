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
    var passed = check(NEW_SUITE, "test", "success");

    var judged =
        SupersededCheckRuns.judge(
            List.of(check(OLD_SUITE, "test", "cancelled"), passed),
            List.of(replaced(), replaced(), newer(true, true)));

    assertEquals(List.of(passed), judged);
  }

  @Test
  void aCancelledJobIsLeftOutForTheMatrixJobsTheNewestRunReports() {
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
   * workflow and event. That run's own result stands when it reports the check, under its name or
   * as the matrix jobs of that name; until it does, the check is pending while the run goes on and
   * stands as it was once the run has ended without it. How the older check failed and how the
   * newest run ended change nothing.
   */
  @ParameterizedTest(name = "{0} before, newest run {1}, which reports {2}: {3}")
  @CsvSource({
    "cancelled, running,   test,           LEFT_OUT",
    "cancelled, success,   test,           LEFT_OUT",
    "cancelled, failure,   test,           LEFT_OUT",
    "cancelled, cancelled, test,           LEFT_OUT",
    "cancelled, running,   'test (17, x)', LEFT_OUT",
    "cancelled, success,   'test (17, x)', LEFT_OUT",
    "cancelled, running,   ,               PENDING",
    "cancelled, success,   ,               STANDS",
    "cancelled, failure,   ,               STANDS",
    "cancelled, cancelled, ,               STANDS",
    "failure,   running,   test,           LEFT_OUT",
    "failure,   success,   test,           LEFT_OUT",
    "failure,   failure,   test,           LEFT_OUT",
    "failure,   cancelled, test,           LEFT_OUT",
    "failure,   running,   'test (17, x)', LEFT_OUT",
    "failure,   success,   'test (17, x)', LEFT_OUT",
    "failure,   running,   ,               PENDING",
    "failure,   success,   ,               STANDS",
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

  /** Only a matrix job of the name stands in for it: a longer name is another job. */
  @Test
  void aCheckWhoseNameOnlyStartsTheSameIsNotItsNamesake() {
    var cancelled = check(OLD_SUITE, "test", "cancelled");
    var failed = check(OLD_SUITE, "deploy", "failure");

    var judged =
        SupersededCheckRuns.judge(
            List.of(
                cancelled,
                failed,
                check(NEW_SUITE, "test-windows", "success"),
                check(NEW_SUITE, "tests (17)", "success"),
                check(NEW_SUITE, "deploy(prod)", "success")),
            List.of(replaced(), newer(true, true)));

    assertTrue(judged.contains(cancelled), judged.toString());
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
    var noName = check(OLD_SUITE, "x", "failure");
    noName =
        new CheckRun(noName.id(), null, "completed", "failure", null, null, noName.checkSuite());
    var unnamedNewer = new CheckRun(9L, null, "completed", "success", null, null, null);

    assertFalse(SupersededCheckRuns.didNotPass(noSuite));
    assertFalse(SupersededCheckRuns.didNotPass(noName));
    assertTrue(SupersededCheckRuns.didNotPass(check(OLD_SUITE, "test", "cancelled")));
    assertTrue(SupersededCheckRuns.didNotPass(check(OLD_SUITE, "test", "failure")));
    assertFalse(SupersededCheckRuns.didNotPass(check(OLD_SUITE, "test", "success")));
    assertFalse(SupersededCheckRuns.didNotPass(check(OLD_SUITE, "test", null)));
    assertEquals(
        List.of(noSuite, noName, unnamedNewer),
        SupersededCheckRuns.judge(
            List.of(noSuite, noName, unnamedNewer), List.of(replaced(), newer(true, true))));
  }
}
