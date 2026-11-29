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
import java.util.Set;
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
 * passing in a replaced run is judged by the newest run. It is left out when that run reports the
 * check, whose own result then stands; it counts as pending while that run goes on without having
 * reported it; and it stands as GitHub reports it once that run has ended without it, however the
 * run ended, since a run that never ran the check says nothing about it. The newest run reports a
 * check under its name, or as the matrix jobs of that name ({@code native-build (ubuntu-latest,
 * amd64)} for {@code native-build}): a job stopped before its matrix expanded has no other
 * namesake. Every other check run stands as GitHub reports it: one that passed or is still running,
 * and one that no newer run replaced.
 */
final class SupersededCheckRuns {

  /** What follows a job's name in the name of each of its matrix jobs. */
  private static final String MATRIX_OPENING = " (";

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
    var reported = reportedNames(checkRuns);
    return checkRuns.stream().flatMap(run -> judged(run, reported, replacements)).toList();
  }

  /** The names of the checks each check suite reports. */
  private static Map<Long, Set<String>> reportedNames(List<CheckRun> checkRuns) {
    return checkRuns.stream()
        .filter(run -> run.checkSuite() != null && run.name() != null)
        .collect(
            Collectors.groupingBy(
                run -> run.checkSuite().id(),
                Collectors.mapping(CheckRun::name, Collectors.toSet())));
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
      CheckRun run, Map<Long, Set<String>> reported, Map<Long, CommitRun> replacements) {
    var replacement = didNotPass(run) ? replacements.get(run.checkSuite().id()) : null;
    if (replacement == null) {
      return Stream.of(run);
    }
    if (reports(reported.getOrDefault(replacement.checkSuiteId(), Set.of()), run.name())) {
      return Stream.empty();
    }
    return Stream.of(replacement.completed() ? run : pending(run));
  }

  /** Whether {@code names} hold {@code name} or a matrix job of it. */
  private static boolean reports(Set<String> names, String name) {
    return names.contains(name)
        || names.stream().anyMatch(reported -> reported.startsWith(name + MATRIX_OPENING));
  }

  private static CheckRun pending(CheckRun run) {
    return new CheckRun(run.id(), run.name(), "queued", null, run.app(), null, run.checkSuite());
  }
}
