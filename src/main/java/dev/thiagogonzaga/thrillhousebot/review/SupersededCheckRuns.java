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
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Judges the check runs that a newer check run of the same name replaced on the same commit, as
 * happens when {@code cancel-in-progress} stops a workflow run (#1575) or a workflow is started
 * again after a failure (#1578).
 *
 * <p>One rule decides which result for a check is current: a check that completed without passing
 * is judged by the newest check run of its name that ran after it, among the other workflow runs of
 * its group. What is newer or older is the check run, not the workflow run: a run started again
 * with "Re-run failed jobs" starts later than every other run while the jobs it did not run again
 * keep the check runs of its first attempt, and those clear nothing. Where the rule has a choice,
 * or a time that would decide is missing or tied, it holds the approval.
 *
 * <ul>
 *   <li><b>The group.</b> Runs of the same workflow, event, head repository and head branch. A run
 *       the listing gave no event name, head repository, head branch or start time for belongs to
 *       no group; a run from a fork that has since been deleted is one, since GitHub then gives no
 *       head repository. A run GitHub starts itself (CodeQL default setup, Dependabot updates)
 *       belongs to none either: its event is always {@code dynamic}, which hides whether a push or
 *       a schedule was behind it. A check is never judged by another check of its own run.
 *   <li><b>Which run is later.</b> The one that last started later; of two that started at the same
 *       moment, the one created later; with that missing or tied too, neither.
 *   <li><b>A check that failed</b> has its real start time, and only a check of its name that
 *       started after it counts. It is left out only when every such check, in the run that holds
 *       the newest one, ran it again to a result: it succeeded, or it failed and counts in its
 *       place. While one is still running the check is pending. One that was skipped, ended neutral
 *       or was cancelled leaves the failure standing.
 *   <li><b>A cancelled check</b> never ran to a result, so any check of its name that ran after it
 *       replaces it. A job that never started is stamped when it was cancelled, which can be after
 *       the job that replaced it started, so "after it" is also true of a check that a
 *       later-started run ran in its own attempt: one that started at or after that run's own
 *       start. A check that started before its run's start was carried over from an attempt before
 *       the run was started again, and replaces nothing.
 *   <li><b>A run still going on</b> that started after the check's own run, and at or after the
 *       newest check that counts, and has no check of that name may yet report one, so the check is
 *       pending.
 *   <li><b>With no check that counts</b> a failed check stands, and a cancelled one is left out
 *       when no later-started run holds a check of its name at all and those that started last
 *       ended in success or failure: a job stopped before its matrix expanded or its called
 *       workflow started has no namesake in the run that replaced it ({@code native-build} against
 *       {@code native-build (ubuntu-latest, amd64)}), under whatever name the workflow gives the
 *       expanded jobs. A later run that holds a carried-over check of the name has not run it
 *       since, so the cancelled check stands. A required check dropped this way is still awaited,
 *       since the gate adds a required check that never reported as pending.
 * </ul>
 *
 * <p>Every other check run stands as GitHub reports it: one that passed or is still running, and
 * one that nothing newer replaced.
 *
 * <p>Two things are left as GitHub's own by-name gate has them. Two jobs with the same name in one
 * run are told apart by nothing here, and the gate downstream counts the name as failing when
 * either did not pass. And a cancelled check is replaced by a newer check of its name that was
 * skipped or ended neutral, which passes, as it does for a required check on GitHub.
 *
 * <p>Two limits come from what the workflow-run listing tells. It names no pull request a run was
 * started for, so two pull requests from one branch into two bases, on the same commit, are one
 * group here. And a check that is not a GitHub Actions job belongs to no workflow run and is never
 * judged.
 */
final class SupersededCheckRuns {

  /**
   * What two runs share when a check of one can replace a check of the other: the workflow, the
   * event, and the repository and branch they were started for. The last two keep a run of another
   * pull request on the same commit apart, as far as the listing tells ({@link CommitRun}).
   */
  private record Trigger(long workflowId, String event, String headRepository, String headBranch) {
    /** GitHub's event for a run it starts itself; hub4j's name for it is in upper case. */
    private static final String DYNAMIC_EVENT = "dynamic";

    static Trigger of(CommitRun run) {
      return new Trigger(run.workflowId(), run.event(), run.headRepository(), run.headBranch());
    }

    /**
     * Whether the listing told enough of {@code run} to place it: its event, its head repository
     * and branch, and when it started. A run it left any of these out for belongs to no group, and
     * neither does one whose event hides what started it.
     */
    static boolean known(CommitRun run) {
      return !CommitRun.UNKNOWN_EVENT.equals(run.event())
          && !DYNAMIC_EVENT.equalsIgnoreCase(run.event())
          && !run.headRepository().isBlank()
          && !run.headBranch().isBlank()
          && run.startedAt() > 0;
    }
  }

  /** The workflow run a check suite belongs to and the other runs of its group. */
  private record Group(CommitRun own, List<CommitRun> others) {
    static final Group NONE = new Group(null, List.of());

    /**
     * The runs of the group that started after this one. Two that started at the same moment are
     * ordered by when they were created; with that missing or tied too, neither is the later one.
     */
    List<CommitRun> later() {
      return others.stream().filter(other -> startedAfter(other, own)).toList();
    }

    private static boolean startedAfter(CommitRun other, CommitRun own) {
      if (other.startedAt() != own.startedAt()) {
        return other.startedAt() > own.startedAt();
      }
      return own.createdAt() > 0 && other.createdAt() > own.createdAt();
    }
  }

  /** A check run of another workflow run of the group, with when it started. */
  private record Namesake(CheckRun check, long startedAt) {}

  private SupersededCheckRuns() {}

  /**
   * Whether {@code run} completed without passing under a name and names the check suite it belongs
   * to, so that a newer check may have replaced it.
   */
  static boolean didNotPass(CheckRun run) {
    return run.checkSuite() != null && run.name() != null && CiStatusEvaluator.failed(run);
  }

  static List<CheckRun> judge(List<CheckRun> checkRuns, List<CommitRun> commitRuns) {
    var groups = groupsBySuite(commitRuns);
    var reported = reportedChecks(checkRuns);
    return checkRuns.stream().flatMap(run -> judged(run, reported, groups)).toList();
  }

  /** The named checks each check suite reports, by name. */
  private static Map<Long, Map<String, List<CheckRun>>> reportedChecks(List<CheckRun> checkRuns) {
    return checkRuns.stream()
        .filter(run -> run.checkSuite() != null && run.name() != null)
        .collect(
            Collectors.groupingBy(
                run -> run.checkSuite().id(), Collectors.groupingBy(CheckRun::name)));
  }

  /**
   * Its run and the other runs of the group, for the check suite of each run that can be placed.
   */
  private static Map<Long, Group> groupsBySuite(List<CommitRun> commitRuns) {
    var triggers =
        commitRuns.stream().filter(Trigger::known).collect(Collectors.groupingBy(Trigger::of));
    var groups = new HashMap<Long, Group>();
    for (var runs : triggers.values()) {
      for (CommitRun run : runs) {
        groups.putIfAbsent(
            run.checkSuiteId(),
            new Group(
                run,
                runs.stream()
                    .filter(other -> other.checkSuiteId() != run.checkSuiteId())
                    .toList()));
      }
    }
    return groups;
  }

  private static Stream<CheckRun> judged(
      CheckRun run, Map<Long, Map<String, List<CheckRun>>> reported, Map<Long, Group> groups) {
    long started = didNotPass(run) ? startOf(run) : 0L;
    var group = started > 0 ? groups.getOrDefault(run.checkSuite().id(), Group.NONE) : Group.NONE;
    var later = group.later();
    boolean cancelled = isCancelled(run);
    var newer = new ArrayList<Namesake>();
    for (CommitRun other : group.others()) {
      boolean ranAfter = cancelled && later.contains(other);
      namesakes(reported, other, run.name()).stream()
          .map(check -> new Namesake(check, startOf(check)))
          .filter(
              namesake ->
                  namesake.startedAt() > started
                      || (ranAfter && namesake.startedAt() >= other.startedAt()))
          .forEach(newer::add);
    }
    long newest = newer.stream().mapToLong(Namesake::startedAt).max().orElse(0L);
    boolean awaited =
        later.stream()
            .anyMatch(
                other ->
                    !other.completed()
                        && other.startedAt() >= newest
                        && namesakes(reported, other, run.name()).isEmpty());
    if (awaited) {
      return Stream.of(pending(run));
    }
    if (newer.isEmpty()) {
      boolean replacedUnnamed = cancelled && endedWellWithout(later, reported, run.name());
      return replacedUnnamed ? Stream.empty() : Stream.of(run);
    }
    // The runs that hold a newest check of the name decide, with every newer check of it they hold.
    var deciding =
        newer.stream()
            .filter(namesake -> namesake.startedAt() == newest)
            .map(namesake -> namesake.check().checkSuite().id())
            .collect(Collectors.toSet());
    return againstNamesakes(
        run,
        newer.stream()
            .map(Namesake::check)
            .filter(check -> deciding.contains(check.checkSuite().id()))
            .toList());
  }

  private static List<CheckRun> namesakes(
      Map<Long, Map<String, List<CheckRun>>> reported, CommitRun run, String name) {
    return reported.getOrDefault(run.checkSuiteId(), Map.of()).getOrDefault(name, List.of());
  }

  /**
   * Whether none of the {@code later} runs holds a check called {@code name} and those of them that
   * started last all ended in success or failure. Two that started together and ended differently
   * settle nothing. A later run that holds a check of the name did not run it in its own attempt,
   * or that check would have replaced the cancelled one: it was carried over when the run was
   * started again, so nothing has run the check since. Only runs that never reported the name can
   * stand for a job whose expanded names differ.
   */
  private static boolean endedWellWithout(
      List<CommitRun> later, Map<Long, Map<String, List<CheckRun>>> reported, String name) {
    long last = later.stream().mapToLong(CommitRun::startedAt).max().orElse(0L);
    return !later.isEmpty()
        && later.stream().allMatch(other -> namesakes(reported, other, name).isEmpty())
        && later.stream()
            .filter(other -> other.startedAt() == last)
            .allMatch(CommitRun::succeededOrFailed);
  }

  /**
   * When {@code run} started, in epoch milliseconds, or zero when GitHub gave no time, one that
   * cannot be read, or one too far off to count.
   */
  private static long startOf(CheckRun run) {
    try {
      return run.startedAt() == null ? 0L : Instant.parse(run.startedAt()).toEpochMilli();
    } catch (DateTimeParseException | ArithmeticException _) {
      return 0L;
    }
  }

  /**
   * {@code run} judged by the newer checks of its name in the run that holds the newest one. A
   * cancelled check never ran to a result, so any namesake replaces it. A check that failed is
   * replaced only when every namesake ran the check again to a result of its own: it succeeded, or
   * it failed and now counts in its place. While one is still running the check is pending, and a
   * namesake that was skipped, ended neutral or was cancelled leaves the failure standing, since
   * nothing has shown it gone.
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
    return run.toBuilder().status("queued").conclusion(null).output(null).build();
  }
}
