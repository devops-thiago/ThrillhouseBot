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
import java.util.List;
import org.junit.jupiter.api.Test;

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
  void onlyTheCancelledChecksOfAReplacedRunAreJudged() {
    var failed = check(OLD_SUITE, "lint", "failure");
    var newestCancelled = check(NEW_SUITE, "test", "cancelled");

    var judged =
        SupersededCheckRuns.judge(
            List.of(failed, newestCancelled), List.of(replaced(), newer(true, false)));

    assertEquals(List.of(failed, newestCancelled), judged);
  }

  @Test
  void aCheckRunWithNoCheckSuiteIsNotCancelledForThisPurpose() {
    var noSuite = new CheckRun(1L, "test", "completed", "cancelled", null);

    assertFalse(SupersededCheckRuns.isCancelled(noSuite));
    assertEquals(
        List.of(noSuite),
        SupersededCheckRuns.judge(List.of(noSuite), List.of(replaced(), newer(true, true))));
  }
}
