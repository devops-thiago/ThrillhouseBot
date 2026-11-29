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
 * Judges the cancelled check runs of a workflow run that a newer run of the same workflow and event
 * replaced on the same commit, as happens when {@code cancel-in-progress} stops the first one
 * (#1575). Such a check run is left out when the newest run reports a check of the same name or has
 * ended in success or failure, and counts as pending while that run goes on. Every other check run
 * stands as GitHub reports it, a cancelled one that no newer run replaced included.
 */
final class SupersededCheckRuns {

  private record Trigger(long workflowId, String event) {
    static Trigger of(CommitRun run) {
      return new Trigger(run.workflowId(), run.event());
    }
  }

  private record SuiteCheck(long checkSuiteId, String name) {}

  private SupersededCheckRuns() {}

  /** Whether {@code run} was cancelled and names the check suite it belongs to. */
  static boolean isCancelled(CheckRun run) {
    return run.checkSuite() != null && "cancelled".equalsIgnoreCase(run.conclusion());
  }

  static List<CheckRun> judge(List<CheckRun> checkRuns, List<CommitRun> commitRuns) {
    var replacements = replacementsBySuite(commitRuns);
    var reported = reportedChecks(checkRuns);
    return checkRuns.stream().flatMap(run -> judged(run, reported, replacements)).toList();
  }

  private static Set<SuiteCheck> reportedChecks(List<CheckRun> checkRuns) {
    return checkRuns.stream()
        .filter(run -> run.checkSuite() != null)
        .map(run -> new SuiteCheck(run.checkSuite().id(), run.name()))
        .collect(Collectors.toSet());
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
      CheckRun run, Set<SuiteCheck> reported, Map<Long, CommitRun> replacements) {
    var replacement = isCancelled(run) ? replacements.get(run.checkSuite().id()) : null;
    if (replacement == null) {
      return Stream.of(run);
    }
    if (replacement.succeededOrFailed()
        || reported.contains(new SuiteCheck(replacement.checkSuiteId(), run.name()))) {
      return Stream.empty();
    }
    return Stream.of(replacement.completed() ? run : pending(run));
  }

  private static CheckRun pending(CheckRun run) {
    return new CheckRun(run.id(), run.name(), "queued", null, run.app(), null, run.checkSuite());
  }
}
