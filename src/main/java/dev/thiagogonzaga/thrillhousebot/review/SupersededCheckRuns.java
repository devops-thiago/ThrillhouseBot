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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

  /** The order the runs of one workflow and event ran in. */
  private static final Comparator<CommitRun> OLDEST_FIRST =
      Comparator.comparingLong(CommitRun::runNumber);

  private SupersededCheckRuns() {}

  /**
   * Whether {@code run} completed without passing under a name and names the check suite it belongs
   * to, so that a newer run may have replaced it.
   */
  static boolean didNotPass(CheckRun run) {
    return run.checkSuite() != null && run.name() != null && CiStatusEvaluator.failed(run);
  }

  static List<CheckRun> judge(List<CheckRun> checkRuns, List<CommitRun> commitRuns) {
    var newerRuns = newerRunsBySuite(commitRuns);
    var reported = reportedChecks(checkRuns);
    return checkRuns.stream().flatMap(run -> judged(run, reported, newerRuns)).toList();
  }

  /** The named checks each check suite reports, by name. */
  private static Map<Long, Map<String, List<CheckRun>>> reportedChecks(List<CheckRun> checkRuns) {
    return checkRuns.stream()
        .filter(run -> run.checkSuite() != null && run.name() != null)
        .collect(
            Collectors.groupingBy(
                run -> run.checkSuite().id(), Collectors.groupingBy(CheckRun::name)));
  }

  /** The runs of its workflow and event newer than the run of each check suite, newest first. */
  private static Map<Long, List<CommitRun>> newerRunsBySuite(List<CommitRun> commitRuns) {
    var newerRuns = new HashMap<Long, List<CommitRun>>();
    for (var runs : commitRuns.stream().collect(Collectors.groupingBy(Trigger::of)).values()) {
      for (CommitRun older : runs) {
        var newer =
            runs.stream()
                .filter(run -> OLDEST_FIRST.compare(run, older) > 0)
                .sorted(OLDEST_FIRST.reversed())
                .toList();
        if (!newer.isEmpty()) {
          newerRuns.putIfAbsent(older.checkSuiteId(), newer);
        }
      }
    }
    return newerRuns;
  }

  /**
   * {@code run} judged by the newest run that reported a check of its name. A newer run that has
   * not reported one and is still going on may yet do so, which makes the check pending. With no
   * such check in any newer run, a cancelled check is left out when the newest run ended in success
   * or failure (#1575), and every other check stands.
   */
  private static Stream<CheckRun> judged(
      CheckRun run,
      Map<Long, Map<String, List<CheckRun>>> reported,
      Map<Long, List<CommitRun>> newerRuns) {
    var newer =
        didNotPass(run)
            ? newerRuns.getOrDefault(run.checkSuite().id(), List.<CommitRun>of())
            : List.<CommitRun>of();
    for (CommitRun candidate : newer) {
      var namesakes =
          reported
              .getOrDefault(candidate.checkSuiteId(), Map.of())
              .getOrDefault(run.name(), List.of());
      if (!namesakes.isEmpty()) {
        return againstNamesakes(run, namesakes);
      }
      if (!candidate.completed()) {
        return Stream.of(pending(run));
      }
    }
    boolean leftOut = !newer.isEmpty() && isCancelled(run) && newer.getFirst().succeededOrFailed();
    return leftOut ? Stream.empty() : Stream.of(run);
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
