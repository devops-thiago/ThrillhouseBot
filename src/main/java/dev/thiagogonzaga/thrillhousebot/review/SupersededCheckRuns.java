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

import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient.CheckRunsResponse.CheckRun;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads.CommitRun;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Judges the check runs of a workflow run that a newer run of the same workflow and event replaced
 * on the same commit, as happens when {@code cancel-in-progress} stops the first one (#1575) or the
 * workflow is started again after a failure (#1578).
 *
 * <p>One rule decides which run's result for a check is current: a check that completed without
 * passing in a replaced run is judged by the newest run. It is left out when that run reports a
 * check of the same name, whose own result then stands, and counts as pending while that run goes
 * on without having reported it. Once that run has ended without it, the older result stands, with
 * one exception: a cancelled check is left out when the run ended in success or failure. A
 * cancelled check did not run to a result of its own, and a job stopped before its matrix expanded
 * or its called workflow started has no namesake in the run that replaced it ({@code native-build}
 * against {@code native-build (ubuntu-latest, amd64)}), under whatever name the workflow gives the
 * expanded jobs. A required check dropped this way is still awaited, since the gate adds a required
 * check that never reported as pending. A check that failed did run, so only a newer result under
 * its name replaces it. Every other check run stands as GitHub reports it: one that passed or is
 * still running, and one that no newer run replaced.
 */
final class SupersededCheckRuns {

  private record Trigger(long workflowId, String event) {
    static Trigger of(CommitRun run) {
      return new Trigger(run.workflowId(), run.event());
    }
  }

  private SupersededCheckRuns() {}

  /**
   * Whether {@code run} completed without passing under a name and names the check suite it belongs
   * to, so that a newer run may have replaced it.
   */
  static boolean didNotPass(CheckRun run) {
    return run.checkSuite() != null && run.name() != null && CiStatusEvaluator.failed(run);
  }

  static List<CheckRun> judge(List<CheckRun> checkRuns, List<CommitRun> commitRuns) {
    var replacements = replacementsBySuite(commitRuns);
    var reported = reportedChecks(checkRuns);
    return checkRuns.stream().flatMap(run -> judged(run, reported, replacements)).toList();
  }

  /** The named checks each check suite reports, by name. */
  private static Map<Long, Map<String, List<CheckRun>>> reportedChecks(List<CheckRun> checkRuns) {
    return checkRuns.stream()
        .filter(run -> run.checkSuite() != null && run.name() != null)
        .collect(
            Collectors.groupingBy(
                run -> run.checkSuite().id(), Collectors.groupingBy(CheckRun::name)));
  }

  /** The newest run of its workflow and event for the check suite of each older one. */
  private static Map<Long, CommitRun> replacementsBySuite(List<CommitRun> commitRuns) {
    var newest =
        commitRuns.stream()
            .collect(
                Collectors.toMap(
                    Trigger::of,
                    Function.identity(),
                    BinaryOperator.maxBy(Comparator.comparingLong(CommitRun::runNumber))));
    return commitRuns.stream()
        .filter(run -> newest.get(Trigger.of(run)).runNumber() > run.runNumber())
        .collect(
            Collectors.toMap(
                CommitRun::checkSuiteId,
                run -> newest.get(Trigger.of(run)),
                (first, second) -> first));
  }

  private static Stream<CheckRun> judged(
      CheckRun run,
      Map<Long, Map<String, List<CheckRun>>> reported,
      Map<Long, CommitRun> replacements) {
    var replacement = didNotPass(run) ? replacements.get(run.checkSuite().id()) : null;
    if (replacement == null) {
      return Stream.of(run);
    }
    var namesakes =
        reported
            .getOrDefault(replacement.checkSuiteId(), Map.of())
            .getOrDefault(run.name(), List.of());
    if (!namesakes.isEmpty()) {
      return againstNamesakes(run, namesakes);
    }
    if (isCancelled(run) && replacement.succeededOrFailed()) {
      return Stream.empty();
    }
    return Stream.of(replacement.completed() ? run : pending(run));
  }

  /**
   * {@code run} judged by the checks of its name in the newer run. A cancelled check never ran to a
   * result, so any namesake replaces it. A check that failed is replaced only when every namesake
   * ran the check again to a result of its own: it succeeded, or it failed and now counts in its
   * place. While one is still running the check is pending, and a namesake that was skipped, ended
   * neutral or was cancelled leaves the failure standing, since nothing has shown it gone.
   */
  private static Stream<CheckRun> againstNamesakes(CheckRun run, List<CheckRun> namesakes) {
    if (isCancelled(run) || namesakes.stream().allMatch(SupersededCheckRuns::ranToAResult)) {
      return Stream.empty();
    }
    boolean running = namesakes.stream().anyMatch(namesake -> !isCompleted(namesake));
    return Stream.of(running ? pending(run) : run);
  }

  /** Whether {@code run} succeeded, or failed other than by being cancelled. */
  private static boolean ranToAResult(CheckRun run) {
    return isCompleted(run)
        && ("success".equalsIgnoreCase(run.conclusion())
            || (CiStatusEvaluator.failed(run) && !isCancelled(run)));
  }

  private static boolean isCompleted(CheckRun run) {
    return "completed".equalsIgnoreCase(run.status());
  }

  private static boolean isCancelled(CheckRun run) {
    return "cancelled".equalsIgnoreCase(run.conclusion());
  }

  private static CheckRun pending(CheckRun run) {
    return new CheckRun(run.id(), run.name(), "queued", null, run.app(), null, run.checkSuite());
  }
}
