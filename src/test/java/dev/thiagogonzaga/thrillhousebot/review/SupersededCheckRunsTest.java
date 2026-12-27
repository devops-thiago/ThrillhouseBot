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
import org.junit.jupiter.params.provider.ValueSource;

class SupersededCheckRunsTest {

  private static final long CI = 1L;
  private static final long DOCS = 2L;
  private static final long OLD_SUITE = 10L;
  private static final long NEW_SUITE = 20L;

  /** A run created when it started. */
  private static CommitRun commitRun(
      long workflow,
      String event,
      long number,
      long suite,
      boolean completed,
      boolean succeededOrFailed,
      String headRepository,
      String headBranch,
      long startedAt) {
    return new CommitRun(
        workflow,
        event,
        number,
        suite,
        completed,
        succeededOrFailed,
        headRepository,
        headBranch,
        startedAt,
        startedAt);
  }

  /** A run as the listing gives it with no head and no times. */
  private static CommitRun commitRun(
      long workflow,
      String event,
      long number,
      long suite,
      boolean completed,
      boolean succeededOrFailed) {
    return commitRun(workflow, event, number, suite, completed, succeededOrFailed, "", "", 0L);
  }

  /** Minute {@code minute} of the hour every fixture happens in. */
  private static Instant at(long minute) {
    return Instant.parse("2026-11-29T10:00:00Z").plusSeconds(minute * 60);
  }

  /** A check of {@code suite}, started at the minute of its suite's number. */
  private static CheckRun check(long suite, String name, String conclusion) {
    return checkAt(suite, name, conclusion, suite);
  }

  private static CheckRun checkAt(long suite, String name, String conclusion, long minute) {
    return CheckRun.builder(suite * 100 + name.length())
        .name(name)
        .status(conclusion == null ? "in_progress" : "completed")
        .conclusion(conclusion)
        .checkSuite(new CheckRun.CheckSuite(suite))
        .startedAt(at(minute).toString())
        .build();
  }

  /**
   * A run of the CI workflow, started a minute before the checks {@link #check} gives its suite.
   */
  private static CommitRun ciRun(
      int number, long suite, boolean completed, boolean succeededOrFailed) {
    return commitRun(
        CI,
        "PULL_REQUEST",
        number,
        suite,
        completed,
        succeededOrFailed,
        "o/r",
        "feat/x",
        at(suite - 1).toEpochMilli());
  }

  /** A later run for the same head that differs from {@link #replaced} in workflow or event. */
  private static CommitRun otherRun(long workflow, String event) {
    return commitRun(
        workflow,
        event,
        9,
        NEW_SUITE,
        true,
        true,
        "o/r",
        "feat/x",
        at(NEW_SUITE - 1).toEpochMilli());
  }

  private static CommitRun replaced() {
    return ciRun(1, OLD_SUITE, true, false);
  }

  private static CommitRun newer(boolean completed, boolean succeededOrFailed) {
    return ciRun(2, NEW_SUITE, completed, succeededOrFailed);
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
            List.of(cancelled, otherWorkflow), List.of(replaced(), otherRun(DOCS, "PULL_REQUEST")));

    assertEquals(List.of(cancelled, otherWorkflow), judged);
  }

  @Test
  void aRunOfAnotherEventDoesNotReplaceARun() {
    var cancelled = check(OLD_SUITE, "test", "cancelled");

    var judged =
        SupersededCheckRuns.judge(List.of(cancelled), List.of(replaced(), otherRun(CI, "PUSH")));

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
    var later = at(NEW_SUITE).toString();
    var passed =
        CheckRun.builder(71L)
            .name("test")
            .status("completed")
            .conclusion("success")
            .checkSuite(suite(NEW_SUITE))
            .startedAt(later)
            .build();
    var skipped =
        CheckRun.builder(72L)
            .name("test")
            .status("completed")
            .conclusion("skipped")
            .checkSuite(suite(NEW_SUITE))
            .startedAt(later)
            .build();
    var running =
        CheckRun.builder(73L)
            .name("test")
            .status("in_progress")
            .checkSuite(suite(NEW_SUITE))
            .startedAt(later)
            .build();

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
    return ciRun(3, LATEST_SUITE, completed, succeededOrFailed);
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
    return commitRun(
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

  /** A run of the CI workflow for the fixtures' branch that started at {@code minute}. */
  private static CommitRun ciRunAt(int number, long suite, boolean completed, long minute) {
    return commitRun(
        CI,
        "PULL_REQUEST",
        number,
        suite,
        completed,
        completed,
        "o/r",
        "feat/x",
        at(minute).toEpochMilli());
  }

  /**
   * "Re-run failed jobs" starts a run again and runs only the jobs that failed: the others keep the
   * check runs of the first attempt. Run 1 passes {@code test} and fails {@code lint}; run 2 then
   * fails {@code test}; run 1's failed job is run again and passes, so run 1 is now the run that
   * started last. Its {@code test} is still the old one, older than run 2's failure, and clears
   * nothing: what is newer or older is the check run, not the workflow run.
   */
  @Test
  void aCheckThatWasNotRunAgainDoesNotClearANewerFailure() {
    var staleTest = checkAt(OLD_SUITE, "test", "success", 1);
    var lintAgain = checkAt(OLD_SUITE, "lint", "success", 30);
    var failed = checkAt(NEW_SUITE, "test", "failure", 11);
    var checks = List.of(staleTest, lintAgain, failed);

    assertEquals(
        checks,
        SupersededCheckRuns.judge(
            checks, List.of(ciRunAt(1, OLD_SUITE, true, 29), ciRunAt(2, NEW_SUITE, true, 10))));

    var whileRunningAgain = List.of(staleTest, checkAt(OLD_SUITE, "lint", null, 30), failed);
    assertEquals(
        whileRunningAgain,
        SupersededCheckRuns.judge(
            whileRunningAgain,
            List.of(ciRunAt(1, OLD_SUITE, false, 29), ciRunAt(2, NEW_SUITE, true, 10))));
  }

  /**
   * The mirror case, by the same rule. Run 1 fails {@code lint} and {@code test}, run 2 passes
   * both, and only {@code test} is run again in run 1, where it fails again. Run 2's later {@code
   * lint} replaces run 1's old failure; run 1's new {@code test} failure is newer than run 2's pass
   * and stands.
   */
  @Test
  void theNewerCheckRunWinsWhicheverRunItBelongsTo() {
    var oldLintFailure = checkAt(OLD_SUITE, "lint", "failure", 1);
    var testFailedAgain = checkAt(OLD_SUITE, "test", "failure", 30);
    var lintPassed = checkAt(NEW_SUITE, "lint", "success", 11);
    var testPassed = checkAt(NEW_SUITE, "test", "success", 11);

    assertEquals(
        List.of(testFailedAgain, lintPassed, testPassed),
        SupersededCheckRuns.judge(
            List.of(oldLintFailure, testFailedAgain, lintPassed, testPassed),
            List.of(ciRunAt(1, OLD_SUITE, true, 29), ciRunAt(2, NEW_SUITE, true, 10))));
  }

  /**
   * Recency as a dimension of the rule: a namesake clears or replaces a check only when it started
   * after it. One that started before it, at the same moment, or at a time that is not known leaves
   * the check standing, whatever either of them did.
   */
  @ParameterizedTest(name = "{0} before, namesake {1} that started {2}: {3}")
  @CsvSource({
    "failure,   success, later,   LEFT_OUT",
    "failure,   failure, later,   LEFT_OUT",
    "failure,   skipped, later,   STANDS",
    "failure,   running, later,   PENDING",
    "failure,   success, earlier, STANDS",
    "failure,   failure, earlier, STANDS",
    "failure,   running, earlier, STANDS",
    "failure,   success, same,    STANDS",
    "failure,   success, unknown, STANDS",
    "failure,   success, garbled, STANDS",
    "cancelled, success, later,   LEFT_OUT",
    "cancelled, skipped, later,   LEFT_OUT",
    "cancelled, success, earlier, STANDS",
    "cancelled, success, same,    STANDS",
    "cancelled, success, unknown, STANDS",
  })
  void aNamesakeCountsOnlyWhenItStartedAfterTheCheck(
      String before, String namesakeDid, String started, String expected) {
    var old = checkAt(OLD_SUITE, "test", before, 15);
    String namesakeStart =
        switch (started) {
          case "later" -> at(16).toString();
          case "earlier" -> at(14).toString();
          case "same" -> at(15).toString();
          case "garbled" -> "yesterday";
          default -> null;
        };
    boolean running = "running".equals(namesakeDid);
    var namesake =
        CheckRun.builder(7L)
            .name("test")
            .status(running ? "in_progress" : "completed")
            .conclusion(running ? null : namesakeDid)
            .checkSuite(suite(NEW_SUITE))
            .startedAt(namesakeStart)
            .build();

    var judged =
        SupersededCheckRuns.judge(
            List.of(old, namesake),
            List.of(ciRunAt(1, OLD_SUITE, true, 5), ciRunAt(2, NEW_SUITE, true, 5)));

    var mine = judged.stream().filter(run -> run.checkSuite().id() == OLD_SUITE).toList();
    switch (expected) {
      case "LEFT_OUT" -> assertEquals(List.of(), mine);
      case "STANDS" -> assertEquals(List.of(old), mine);
      default -> {
        assertEquals("queued", mine.getFirst().status());
        assertEquals(old.startedAt(), mine.getFirst().startedAt());
      }
    }
    // An earlier namesake that failed is itself replaced, by the later failure of the check.
    assertEquals(
        !("earlier".equals(started) && "failure".equals(namesakeDid)), judged.contains(namesake));
  }

  /**
   * #1575 with the times GitHub gave on commit c0cfbcec: the job cancelled before it started is
   * stamped when it was cancelled, a second after the run that replaced it started. Which run is
   * later is told by the two runs' own start times, not by the cancelled check's.
   */
  @Test
  void aJobCancelledBeforeItStartedIsStampedAfterTheRunThatReplacedIt() {
    var suiteOf4206 = suite(124938016393L);
    var suiteOf4212 = suite(124938018500L);
    var cancelled =
        CheckRun.builder(1L)
            .name("native-build")
            .status("completed")
            .conclusion("cancelled")
            .checkSuite(suiteOf4206)
            .startedAt("2026-11-28T20:08:12Z")
            .build();
    var cancelledTest =
        CheckRun.builder(2L)
            .name("test")
            .status("completed")
            .conclusion("cancelled")
            .checkSuite(suiteOf4206)
            .startedAt("2026-11-28T20:08:11Z")
            .build();
    var arm =
        CheckRun.builder(3L)
            .name("native-build (ubuntu-24.04-arm, arm64)")
            .status("completed")
            .conclusion("success")
            .checkSuite(suiteOf4212)
            .startedAt("2026-11-28T20:12:57Z")
            .build();
    var test =
        CheckRun.builder(4L)
            .name("test")
            .status("completed")
            .conclusion("success")
            .checkSuite(suiteOf4212)
            .startedAt("2026-11-28T20:11:12Z")
            .build();
    var runs =
        List.of(
            commitRun(
                294881068L,
                "PULL_REQUEST",
                4212,
                124938018500L,
                true,
                true,
                "o/r",
                "feat/x",
                Instant.parse("2026-11-28T20:08:11Z").toEpochMilli()),
            commitRun(
                294881068L,
                "PULL_REQUEST",
                4206,
                124938016393L,
                true,
                false,
                "o/r",
                "feat/x",
                Instant.parse("2026-11-28T20:08:10Z").toEpochMilli()));

    assertEquals(
        List.of(arm, test),
        SupersededCheckRuns.judge(List.of(cancelled, cancelledTest, arm, test), runs));
  }

  /**
   * The whole rule for one check and one other run of its group. The check's own run started at
   * minute 10 and the check is stamped at minute 15; the other run started at minute 12. Its check
   * of the same name, when it has one, succeeded and started after the check ("newer", minute 16),
   * with it ("tied", 15), before it but in that run's own attempt ("older", 13), or before that
   * run's start, carried over from an attempt before the run was started again ("carried", 5).
   *
   * <p>A cancelled check is stamped when it was cancelled, which can be after the check that
   * replaced it started, so any check the later-started run ran in its own attempt replaces it. A
   * failed check has its real start time and is replaced only by a check that started after it. A
   * carried-over check replaces nothing, and it also shows the run did not run the check again, so
   * the run's own ending says nothing either.
   */
  @ParameterizedTest(name = "{0} check, namesake {1}, later run {2}: {3}")
  @CsvSource({
    "cancelled, newer,   success,   LEFT_OUT",
    "cancelled, newer,   failure,   LEFT_OUT",
    "cancelled, newer,   cancelled, LEFT_OUT",
    "cancelled, newer,   running,   LEFT_OUT",
    "cancelled, tied,    success,   LEFT_OUT",
    "cancelled, tied,    failure,   LEFT_OUT",
    "cancelled, tied,    cancelled, LEFT_OUT",
    "cancelled, tied,    running,   LEFT_OUT",
    "cancelled, older,   success,   LEFT_OUT",
    "cancelled, older,   failure,   LEFT_OUT",
    "cancelled, older,   cancelled, LEFT_OUT",
    "cancelled, older,   running,   LEFT_OUT",
    "cancelled, carried, success,   STANDS",
    "cancelled, carried, failure,   STANDS",
    "cancelled, carried, cancelled, STANDS",
    "cancelled, carried, running,   STANDS",
    "cancelled, none,    success,   LEFT_OUT",
    "cancelled, none,    failure,   LEFT_OUT",
    "cancelled, none,    cancelled, STANDS",
    "cancelled, none,    running,   PENDING",
    "failure,   newer,   success,   LEFT_OUT",
    "failure,   newer,   failure,   LEFT_OUT",
    "failure,   newer,   cancelled, LEFT_OUT",
    "failure,   newer,   running,   LEFT_OUT",
    "failure,   tied,    success,   STANDS",
    "failure,   tied,    failure,   STANDS",
    "failure,   tied,    cancelled, STANDS",
    "failure,   tied,    running,   STANDS",
    "failure,   older,   success,   STANDS",
    "failure,   older,   failure,   STANDS",
    "failure,   older,   cancelled, STANDS",
    "failure,   older,   running,   STANDS",
    "failure,   carried, success,   STANDS",
    "failure,   carried, failure,   STANDS",
    "failure,   carried, cancelled, STANDS",
    "failure,   carried, running,   STANDS",
    "failure,   none,    success,   STANDS",
    "failure,   none,    failure,   STANDS",
    "failure,   none,    cancelled, STANDS",
    "failure,   none,    running,   PENDING",
  })
  void theRuleForOneCheckAndOneLaterStartedRun(
      String before, String namesake, String laterRun, String expected) {
    var old = checkAt(OLD_SUITE, "test", before, 15);
    var checks = new ArrayList<>(List.of(old));
    long namesakeAt =
        switch (namesake) {
          case "newer" -> 16;
          case "tied" -> 15;
          case "older" -> 13;
          case "carried" -> 5;
          default -> -1;
        };
    if (namesakeAt >= 0) {
      checks.add(checkAt(NEW_SUITE, "test", "success", namesakeAt));
    }
    var other =
        commitRun(
            CI,
            "PULL_REQUEST",
            2,
            NEW_SUITE,
            !"running".equals(laterRun),
            "success".equals(laterRun) || "failure".equals(laterRun),
            "o/r",
            "feat/x",
            at(12).toEpochMilli());

    var judged = SupersededCheckRuns.judge(checks, List.of(ciRunAt(1, OLD_SUITE, true, 10), other));

    var mine = judged.stream().filter(run -> run.checkSuite().id() == OLD_SUITE).toList();
    switch (expected) {
      case "LEFT_OUT" -> assertEquals(List.of(), mine);
      case "STANDS" -> assertEquals(List.of(old), mine);
      default -> assertEquals("queued", mine.getFirst().status());
    }
  }

  /**
   * A never-started job is stamped when its run was cancelled, which can be after the job that
   * replaced it started: run 1 starts at minute 0, run 2 at minute 1 with {@code test} starting at
   * minute 1, 2 or 3, and run 1's {@code test} is stamped cancelled at minute 3. Run 2 ran the
   * check in its own attempt, so the cancelled one is left out.
   */
  @ParameterizedTest
  @CsvSource({"1", "2", "3"})
  void aCancelledCheckStampedAfterItsReplacementStartedIsStillReplaced(long replacementAt) {
    var cancelled = checkAt(OLD_SUITE, "test", "cancelled", 3);
    var passed = checkAt(NEW_SUITE, "test", "success", replacementAt);

    assertEquals(
        List.of(passed),
        SupersededCheckRuns.judge(
            List.of(cancelled, passed),
            List.of(ciRunAt(1, OLD_SUITE, true, 0), ciRunAt(2, NEW_SUITE, true, 1))));
  }

  /** A check an earlier-started run ran in its own attempt was not run after the cancelled one. */
  @Test
  void aCheckOfAnEarlierStartedRunDoesNotReplaceACancelledCheck() {
    var cancelled = checkAt(OLD_SUITE, "test", "cancelled", 15);
    var earlier = checkAt(NEW_SUITE, "test", "success", 9);
    var checks = List.of(cancelled, earlier);

    assertEquals(
        checks,
        SupersededCheckRuns.judge(
            checks, List.of(ciRunAt(1, OLD_SUITE, true, 10), ciRunAt(2, NEW_SUITE, true, 8))));
  }

  /**
   * Every later-started run is asked whether it holds the name, not only the one that started last.
   * A middle run started again that carries an old pass over did not run the check since, so the
   * cancelled check stands though the last run ended well without the name; a middle run that ran
   * it in its own attempt replaces it.
   */
  @Test
  void aCarriedOverCheckInAnyLaterRunKeepsTheCancelledCheck() {
    var cancelled = checkAt(OLD_SUITE, "test", "cancelled", 13);
    var last = ciRunAt(3, LATEST_SUITE, true, 30);

    var carried = checkAt(NEW_SUITE, "test", "success", 3);
    assertEquals(
        List.of(cancelled, carried),
        SupersededCheckRuns.judge(
            List.of(cancelled, carried),
            List.of(ciRunAt(1, OLD_SUITE, true, 10), ciRunAt(2, NEW_SUITE, true, 20), last)));

    var ranSince = checkAt(NEW_SUITE, "test", "success", 12);
    assertEquals(
        List.of(ranSince),
        SupersededCheckRuns.judge(
            List.of(cancelled, ranSince),
            List.of(ciRunAt(1, OLD_SUITE, true, 10), ciRunAt(2, NEW_SUITE, true, 11), last)));
  }

  /**
   * Two runs that started at the same moment are ordered by when they were created; with that
   * missing or tied too, neither is the later one and nothing is replaced.
   */
  @ParameterizedTest(name = "own run created at {0}, the other at {1}: {2}")
  @CsvSource({"1, 2, LEFT_OUT", "2, 1, STANDS", "2, 2, STANDS", "0, 2, STANDS", "1, 0, STANDS"})
  void runsThatStartedTogetherAreOrderedByWhenTheyWereCreated(
      long ownCreated, long otherCreated, String expected) {
    var cancelled = checkAt(OLD_SUITE, "native-build", "cancelled", 12);
    long started = at(10).toEpochMilli();
    var own =
        new CommitRun(
            CI, "PULL_REQUEST", 1, OLD_SUITE, true, false, "o/r", "feat/x", started, ownCreated);
    var other =
        new CommitRun(
            CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "o/r", "feat/x", started, otherCreated);

    assertEquals(
        "LEFT_OUT".equals(expected) ? List.of() : List.of(cancelled),
        SupersededCheckRuns.judge(List.of(cancelled), List.of(own, other)));
  }

  /**
   * One missing part of the head is enough to keep two runs apart, even when both lack the same
   * part and agree on the other.
   */
  @Test
  void runsThatLackTheSamePartOfTheirHeadFormNoGroup() {
    var failed = check(OLD_SUITE, "test", "failure");
    var passed = check(NEW_SUITE, "test", "success");
    var checks = List.of(failed, passed);
    long first = at(OLD_SUITE - 1).toEpochMilli();
    long second = at(NEW_SUITE - 1).toEpochMilli();

    assertEquals(
        checks,
        SupersededCheckRuns.judge(
            checks,
            List.of(
                commitRun(CI, "PULL_REQUEST", 1, OLD_SUITE, true, false, "", "feat/x", first),
                commitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "", "feat/x", second))));
    assertEquals(
        checks,
        SupersededCheckRuns.judge(
            checks,
            List.of(
                commitRun(CI, "PULL_REQUEST", 1, OLD_SUITE, true, false, "o/r", "", first),
                commitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "o/r", "", second))));
  }

  /**
   * The run-level rule is for a job stopped before its matrix expanded, where the later run holds
   * no check of the name at all. A later-started run that does hold one, older than the cancelled
   * check, has not run it since: run 1 passes {@code test}, run 2's {@code test} is cancelled, and
   * "Re-run failed jobs" then starts run 1 again for {@code lint} only. The cancelled check stands.
   */
  @Test
  void aLaterStartedRunHoldingAnOlderNamesakeDoesNotReplaceACancelledCheck() {
    var staleTest = checkAt(OLD_SUITE, "test", "success", 1);
    var lintAgain = checkAt(OLD_SUITE, "lint", "success", 30);
    var cancelled = checkAt(NEW_SUITE, "test", "cancelled", 12);
    var checks = List.of(staleTest, lintAgain, cancelled);

    assertEquals(
        checks,
        SupersededCheckRuns.judge(
            checks, List.of(ciRunAt(1, OLD_SUITE, true, 29), ciRunAt(2, NEW_SUITE, true, 10))));
  }

  /**
   * A run still going on without the name is awaited when it started after the newest check of the
   * name, or at the same moment, since a tie replaces nothing; one that started before that check
   * was already under way when the check ran and is not waited for.
   */
  @ParameterizedTest(name = "run without the name started at minute {0}: {1}")
  @CsvSource({"21, PENDING", "20, PENDING", "10, LEFT_OUT"})
  void aRunStillGoingOnIsAwaitedUnlessItStartedBeforeTheNewestNamesake(
      long startedAtMinute, String expected) {
    var failed = checkAt(OLD_SUITE, "test", "failure", 5);
    var passed = checkAt(NEW_SUITE, "test", "success", 20);
    var runs =
        List.of(
            ciRunAt(1, OLD_SUITE, true, 4),
            ciRunAt(2, NEW_SUITE, true, 19),
            ciRunAt(3, LATEST_SUITE, false, startedAtMinute));

    var judged = SupersededCheckRuns.judge(List.of(failed, passed), runs);

    if ("PENDING".equals(expected)) {
      assertEquals("queued", judged.getFirst().status());
    } else {
      assertEquals(List.of(passed), judged);
    }
  }

  /** The newest check of the name decides: an older one in between, skipped, changes nothing. */
  @Test
  void onlyTheRunHoldingTheNewestNamesakeDecides() {
    var failed = checkAt(OLD_SUITE, "test", "failure", 5);
    var skipped = checkAt(NEW_SUITE, "test", "skipped", 20);
    var passed = checkAt(LATEST_SUITE, "test", "success", 30);

    assertEquals(
        List.of(skipped, passed),
        SupersededCheckRuns.judge(
            List.of(failed, skipped, passed),
            List.of(
                ciRunAt(1, OLD_SUITE, true, 4),
                ciRunAt(2, NEW_SUITE, true, 19),
                ciRunAt(3, LATEST_SUITE, true, 29))));
  }

  /**
   * Every newer check of the name in the deciding run must have run it again, not only the newest
   * of them: a matrix job that was skipped beside one that passed leaves the failure standing.
   */
  @Test
  void everyNewerNamesakeOfTheDecidingRunIsJudged() {
    var failed = checkAt(OLD_SUITE, "test", "failure", 5);
    var skipped =
        CheckRun.builder(81L)
            .name("test")
            .status("completed")
            .conclusion("skipped")
            .checkSuite(suite(NEW_SUITE))
            .startedAt(at(25).toString())
            .build();
    var passedEarlier =
        CheckRun.builder(82L)
            .name("test")
            .status("completed")
            .conclusion("success")
            .checkSuite(suite(NEW_SUITE))
            .startedAt(at(25).toString())
            .build();
    var passed =
        CheckRun.builder(83L)
            .name("test")
            .status("completed")
            .conclusion("success")
            .checkSuite(suite(NEW_SUITE))
            .startedAt(at(30).toString())
            .build();
    var runs = List.of(ciRunAt(1, OLD_SUITE, true, 4), ciRunAt(2, NEW_SUITE, true, 19));

    assertTrue(SupersededCheckRuns.judge(List.of(failed, skipped, passed), runs).contains(failed));
    assertFalse(
        SupersededCheckRuns.judge(List.of(failed, passedEarlier, passed), runs).contains(failed));
  }

  /**
   * Two jobs of one name in one run are GitHub's to order: a check is never judged by another check
   * of its own run, even one that started later.
   */
  @Test
  void aCheckIsNotJudgedByACheckOfItsOwnRun() {
    var failed = checkAt(OLD_SUITE, "test", "failure", 5);
    var passedLater =
        CheckRun.builder(84L)
            .name("test")
            .status("completed")
            .conclusion("success")
            .checkSuite(suite(OLD_SUITE))
            .startedAt(at(8).toString())
            .build();
    var checks = List.of(failed, passedLater);

    assertEquals(
        checks,
        SupersededCheckRuns.judge(
            checks, List.of(ciRunAt(1, OLD_SUITE, true, 4), ciRunAt(2, NEW_SUITE, true, 19))));
  }

  /** A time too far off to count in milliseconds is not a time: it replaces nothing. */
  @Test
  void aStartTimeThatCannotBeCountedReplacesNothing() {
    var failed = checkAt(OLD_SUITE, "test", "failure", 5);
    var farFuture =
        CheckRun.builder(85L)
            .name("test")
            .status("completed")
            .conclusion("success")
            .checkSuite(suite(NEW_SUITE))
            .startedAt("+999999999-12-31T23:59:59Z")
            .build();
    var checks = List.of(failed, farFuture);

    assertEquals(checks, SupersededCheckRuns.judge(checks, List.of(replaced(), newer(true, true))));
  }

  /**
   * A run GitHub listed without its head repository, its head branch or its start time cannot be
   * placed among the runs of one pull request, so it belongs to no group: its checks replace
   * nothing and nothing replaces them.
   */
  @Test
  void aRunListedWithoutItsHeadOrItsStartBelongsToNoGroup() {
    var failed = check(OLD_SUITE, "test", "failure");
    var cancelled = check(OLD_SUITE, "build", "cancelled");
    var passed = check(NEW_SUITE, "test", "success");
    var checks = List.of(failed, cancelled, passed);
    long later = at(NEW_SUITE - 1).toEpochMilli();

    for (var incomplete :
        List.of(
            commitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, true, true),
            commitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "", "feat/x", later),
            commitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "o/r", "", later),
            commitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "o/r", "feat/x", 0L))) {
      assertEquals(
          checks,
          SupersededCheckRuns.judge(checks, List.of(replaced(), incomplete)),
          "" + incomplete);
    }
    var bothWithoutAHead =
        List.of(
            commitRun(CI, "PULL_REQUEST", 1, OLD_SUITE, true, false, "", "", later - 1),
            commitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "", "", later));
    assertEquals(checks, SupersededCheckRuns.judge(checks, bothWithoutAHead));
  }

  /** Two runs whose checks of the name started together and ended differently clear nothing. */
  @Test
  void namesakesThatStartedTogetherInTwoRunsMustAllHaveRunTheCheckAgain() {
    var failed = checkAt(OLD_SUITE, "test", "failure", 5);
    var passed = checkAt(NEW_SUITE, "test", "success", 20);
    var skipped = checkAt(LATEST_SUITE, "test", "skipped", 20);
    var runs =
        List.of(
            ciRunAt(1, OLD_SUITE, true, 4),
            ciRunAt(2, NEW_SUITE, true, 19),
            ciRunAt(3, LATEST_SUITE, true, 19));

    assertTrue(SupersededCheckRuns.judge(List.of(failed, passed, skipped), runs).contains(failed));
    assertTrue(SupersededCheckRuns.judge(List.of(failed, skipped, passed), runs).contains(failed));
    assertFalse(
        SupersededCheckRuns.judge(
                List.of(failed, passed, checkAt(LATEST_SUITE, "test", "success", 20)), runs)
            .contains(failed));
  }

  /**
   * Where a time that would decide is missing or tied, nothing is replaced: a check with no start
   * time, a later run with none, and two runs that started together and ended differently.
   */
  @Test
  void aMissingOrTiedTimeReplacesNothing() {
    var untimed =
        CheckRun.builder(5L)
            .name("test")
            .status("completed")
            .conclusion("failure")
            .checkSuite(suite(OLD_SUITE))
            .build();
    var passed = check(NEW_SUITE, "test", "success");
    assertEquals(
        List.of(untimed, passed),
        SupersededCheckRuns.judge(
            List.of(untimed, passed), List.of(replaced(), newer(true, true))));

    var cancelled = check(OLD_SUITE, "native-build", "cancelled");
    var untimedRun = commitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "o/r", "feat/x", 0L);
    assertEquals(
        List.of(cancelled),
        SupersededCheckRuns.judge(List.of(cancelled), List.of(replaced(), untimedRun)),
        "a later run is not known to be later");
    var untimedRunning =
        commitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, false, false, "o/r", "feat/x", 0L);
    assertEquals(
        List.of(cancelled),
        SupersededCheckRuns.judge(List.of(cancelled), List.of(replaced(), untimedRunning)));

    var cancelledWithIt =
        commitRun(
            CI,
            "PULL_REQUEST",
            3,
            LATEST_SUITE,
            true,
            false,
            "o/r",
            "feat/x",
            at(40).toEpochMilli());
    assertEquals(
        List.of(cancelled),
        SupersededCheckRuns.judge(
            List.of(cancelled),
            List.of(replaced(), ciRunAt(2, NEW_SUITE, true, 40), cancelledWithIt)),
        "two runs started together, one of them cancelled: the newest run did not end well");
  }

  /**
   * The client names only the events it knows, and every other one reads as "UNKNOWN": {@code
   * pull_request_target} and a {@code push} run would then look alike. A run whose event is not
   * known belongs to no group: it replaces nothing and nothing replaces it.
   */
  @Test
  void aRunWhoseEventIsNotKnownReplacesNothingAndIsNotReplaced() {
    var failed = check(OLD_SUITE, "test", "failure");
    var cancelled = check(OLD_SUITE, "build", "cancelled");
    var passed = check(NEW_SUITE, "test", "success");
    var checks = List.of(failed, cancelled, passed);
    var unknownOld =
        commitRun(CI, "UNKNOWN", 1, OLD_SUITE, true, false, "o/r", "feat/x", at(9).toEpochMilli());
    var unknownNew =
        commitRun(CI, "UNKNOWN", 2, NEW_SUITE, true, true, "o/r", "feat/x", at(19).toEpochMilli());

    assertEquals(checks, SupersededCheckRuns.judge(checks, List.of(unknownOld, unknownNew)));
  }

  /**
   * GitHub starts some runs itself (CodeQL default setup, Dependabot updates) and gives every one
   * of them the event {@code dynamic}, whether a push or a schedule was behind it. Two such runs
   * are not known to stand for each other, so each check counts as reported, by the name of the
   * client's constant and by GitHub's own.
   */
  @ParameterizedTest
  @ValueSource(strings = {"DYNAMIC", "dynamic"})
  void aRunGitHubStartedItselfReplacesNothingAndIsNotReplaced(String event) {
    var checks =
        List.of(
            check(OLD_SUITE, "Analyze (java)", "failure"),
            check(OLD_SUITE, "Analyze (go)", "cancelled"),
            check(NEW_SUITE, "Analyze (java)", "success"));
    long first = at(9).toEpochMilli();
    var failed = commitRun(CI, event, 1, OLD_SUITE, true, false, "o/r", "feat/x", first);

    assertEquals(checks, SupersededCheckRuns.judge(checks, List.of(failed, otherRun(CI, event))));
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
                commitRun(CI, "PULL_REQUEST", 2, NEW_SUITE, true, true, "fork/r", "feat/x", 2L))));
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
            List.of(failed, namesake), List.of(replaced(), otherRun(DOCS, "PULL_REQUEST"))));
    assertEquals(
        List.of(failed, namesake),
        SupersededCheckRuns.judge(
            List.of(failed, namesake), List.of(replaced(), otherRun(CI, "PUSH"))));
  }

  @Test
  void aCheckRunWithNoCheckSuiteOrNoNameIsNotJudged() {
    var noSuite =
        CheckRun.builder(1L).name("test").status("completed").conclusion("cancelled").build();
    var noName =
        CheckRun.builder(2L)
            .name(null)
            .status("completed")
            .conclusion("failure")
            .checkSuite(new CheckRun.CheckSuite(OLD_SUITE))
            .build();
    var unnamedNewer =
        CheckRun.builder(9L)
            .name(null)
            .status("completed")
            .conclusion("success")
            .checkSuite(new CheckRun.CheckSuite(NEW_SUITE))
            .build();

    assertEquals(
        List.of(noSuite, noName, unnamedNewer),
        SupersededCheckRuns.judge(
            List.of(noSuite, noName, unnamedNewer), List.of(replaced(), newer(false, false))));
  }
}
