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
 * Judges the check runs of a workflow run that a newer run replaced on the same commit, as happens
 * when {@code cancel-in-progress} stops the first one (#1575) or the workflow is started again
 * after a failure (#1578).
 *
 * <p>One rule decides which run's result for a check is current: a check that completed without
 * passing is judged by the newest run that reported a check of its name. Where the rule has a
 * choice it holds the approval.
 *
 * <ul>
 *   <li><b>Which runs.</b> A run replaces another of the same workflow, event, head repository and
 *       head branch that ran before it. The run that ran last is the one that started last, since a
 *       run started again keeps its number; without start times the numbers decide.
 *   <li><b>A check that failed</b> is left out only when every check of its name in that run ran it
 *       again to a result: it succeeded, or it failed and counts in its place. While one is still
 *       running the check is pending. One that was skipped, ended neutral or was cancelled leaves
 *       the failure standing.
 *   <li><b>A cancelled check</b> never ran to a result, so any check of its name replaces it.
 *   <li><b>A newer run without the name</b> that is still going on may yet report it, so the check
 *       is pending. Once every newer run has ended without it, a failed check stands, and a
 *       cancelled one is left out when the newest run ended in success or failure: a job stopped
 *       before its matrix expanded or its called workflow started has no namesake in the run that
 *       replaced it ({@code native-build} against {@code native-build (ubuntu-latest, amd64)}),
 *       under whatever name the workflow gives the expanded jobs. A required check dropped this way
 *       is still awaited, since the gate adds a required check that never reported as pending.
 * </ul>
 *
 * <p>Every other check run stands as GitHub reports it: one that passed or is still running, and
 * one that no newer run replaced.
 *
 * <p>Two limits come from what the workflow-run listing tells. It names no pull request a run was
 * started for, so two pull requests from one branch into two bases, on the same commit, are one
 * group here. And a check that is not a GitHub Actions job belongs to no workflow run and is never
 * judged.
 */
final class SupersededCheckRuns {

  /**
   * What two runs share when one can replace the other: the workflow, the event, and the repository
   * and branch they were started for. The last two keep a run of another pull request on the same
   * commit apart, as far as the listing tells ({@link CommitRun}).
   */
  private record Trigger(long workflowId, String event, String headRepository, String headBranch) {
    static Trigger of(CommitRun run) {
      return new Trigger(run.workflowId(), run.event(), run.headRepository(), run.headBranch());
    }
  }

  private static final Comparator<CommitRun> BY_NUMBER =
      Comparator.comparingLong(CommitRun::runNumber);

  private static final Comparator<CommitRun> BY_START =
      Comparator.comparingLong(CommitRun::startedAt).thenComparing(BY_NUMBER);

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
      var oldestFirst = oldestFirst(runs);
      for (CommitRun older : runs) {
        var newer =
            runs.stream()
                .filter(run -> oldestFirst.compare(run, older) > 0)
                .sorted(oldestFirst.reversed())
                .toList();
        if (!newer.isEmpty()) {
          newerRuns.putIfAbsent(older.checkSuiteId(), newer);
        }
      }
    }
    return newerRuns;
  }

  /**
   * The order {@code runs} ran in: by when each last started, since a run started again keeps its
   * number and is then the one that ran last, and by number when a start time is missing.
   */
  private static Comparator<CommitRun> oldestFirst(List<CommitRun> runs) {
    return runs.stream().allMatch(run -> run.startedAt() > 0) ? BY_START : BY_NUMBER;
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
