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
package dev.thiagogonzaga.thrillhousebot.dashboard;

import dev.thiagogonzaga.thrillhousebot.github.GitHubApiError;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The evidence {@link ScopeBackfill} asks for before it gives a legacy review session a repository:
 * the commit the session reviewed exists in that repository. A name and a creation date cannot tell
 * a repository from a deleted one whose name it took later, by a rename or a transfer, since GitHub
 * keeps a repository's creation date through both. A repository that took the name does not, as a
 * rule, hold the deleted one's commits.
 *
 * <p>Each distinct pair of repository and commit is looked up once, against the repository's
 * current name with the installation token that listed it. Only a commit GitHub returns under the
 * same SHA counts as present. A 404 counts as absent; any other failure is counted apart, and both
 * leave the session unscoped, so the next start looks again.
 *
 * <p>At most {@value #MAX_LOOKUPS_PER_START} lookups run per start; the rest wait for a later one.
 * Nothing records a commit found absent, so every start spends its allowance again on the absent
 * pairs it draws; the allowance is kept small for that reason. The pairs are taken in a new random
 * order on every start: a fixed order would spend the whole allowance on the same absent commits
 * each time and never reach the pairs behind them.
 *
 * <p>The lookups run one after another on the startup thread, so they also stop early: at once when
 * GitHub throttles one, after {@value #MAX_FAILURES_IN_A_ROW} failures in a row, and, once {@link
 * #TIME_BUDGET} has passed since the first, no new lookup starts (the one in flight still runs to
 * its own timeout). What they leave waits for the next start, and the stop is logged with how many
 * pairs were left.
 *
 * <p>The evidence is the commit's presence, so a repository that shares that commit history counts
 * as holding it.
 */
@ApplicationScoped
public class ScopeBackfillCommits {

  /** GitHub calls one start may spend on commit lookups, across every installation. */
  static final int MAX_LOOKUPS_PER_START = 100;

  /** Failed lookups in a row after which the rest wait for the next start. */
  static final int MAX_FAILURES_IN_A_ROW = 5;

  /** How long the lookups of one start may run before the rest wait for the next start. */
  static final Duration TIME_BUDGET = Duration.ofSeconds(60);

  private static final Logger log = LoggerFactory.getLogger(ScopeBackfillCommits.class);
  private static final String ACCEPT = "application/vnd.github+json";
  private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");

  private final GitHubGitDataClient client;
  private final int maxLookups;
  private final Supplier<RandomGenerator> random;
  private final Clock clock;

  @Inject
  public ScopeBackfillCommits(@RestClient GitHubGitDataClient client) {
    this(client, MAX_LOOKUPS_PER_START, ThreadLocalRandom::current, Clock.systemUTC());
  }

  ScopeBackfillCommits(
      GitHubGitDataClient client, int maxLookups, Supplier<RandomGenerator> random, Clock clock) {
    this.client = client;
    this.maxLookups = maxLookups;
    this.random = random;
    this.clock = clock;
  }

  /** A commit to look for in the repository with this id. */
  public record Lookup(long repositoryId, String sha) {}

  /** Where to look: the token that listed the repository and the repository's current name. */
  public record Target(String auth, String fullName) {}

  /** What one start found: the pairs present, and how many were absent, failed or left over. */
  public record Checked(Set<Lookup> present, int absent, int failed, int deferred) {

    public Checked {
      present = Set.copyOf(present);
    }

    /** The commits found in the repository with this id. */
    public Set<String> present(long repositoryId) {
      return present.stream()
          .filter(lookup -> lookup.repositoryId() == repositoryId)
          .map(Lookup::sha)
          .collect(Collectors.toSet());
    }

    int checked() {
      return present.size() + absent + failed;
    }
  }

  private enum Outcome {
    PRESENT,
    ABSENT,
    FAILED,
    THROTTLED
  }

  /** The tally of one start's lookups, and whether they must stop before the next one. */
  private static final class Run {
    private final Set<Lookup> present = new HashSet<>();
    private final Instant deadline;
    private int absent;
    private int failed;
    private int failedInARow;
    private boolean throttled;

    Run(Instant deadline) {
      this.deadline = deadline;
    }

    void record(Lookup lookup, Outcome outcome) {
      switch (outcome) {
        case PRESENT -> {
          present.add(lookup);
          failedInARow = 0;
        }
        case ABSENT -> {
          absent++;
          failedInARow = 0;
        }
        default -> {
          failed++;
          failedInARow++;
          throttled |= outcome == Outcome.THROTTLED;
        }
      }
    }

    /** Why the lookups stop before {@code now}'s, or {@code null} to go on. */
    String stop(Instant now) {
      if (throttled) {
        return "GitHub is throttling them";
      }
      if (failedInARow >= MAX_FAILURES_IN_A_ROW) {
        return failedInARow + " failed in a row";
      }
      return now.isAfter(deadline) ? "they ran past " + TIME_BUDGET.toSeconds() + "s" : null;
    }

    int looked() {
      return present.size() + absent + failed;
    }
  }

  /**
   * Looks up as many of {@code lookups} as one start allows, in a random order. A value that is not
   * a full lower-case SHA is never looked up and never verifies.
   */
  public Checked check(Map<Lookup, Target> lookups) {
    var order = new ArrayList<Lookup>();
    for (var lookup : lookups.keySet()) {
      if (SHA.matcher(lookup.sha()).matches()) {
        order.add(lookup);
      }
    }
    Collections.shuffle(order, random.get());
    var run = new Run(clock.instant().plus(TIME_BUDGET));
    for (var lookup : order.subList(0, Math.min(order.size(), maxLookups))) {
      var stop = run.stop(clock.instant());
      if (stop != null) {
        log.warn(
            "Scope backfill stopped looking up reviewed commits after {}: {}; {} left for the next"
                + " start",
            run.looked(),
            stop,
            order.size() - run.looked());
        break;
      }
      run.record(lookup, lookUp(lookup, lookups.get(lookup)));
    }
    return new Checked(run.present, run.absent, run.failed, order.size() - run.looked());
  }

  private Outcome lookUp(Lookup lookup, Target target) {
    var slash = target.fullName().indexOf('/');
    try {
      var commit =
          client.getCommit(
              target.auth(),
              ACCEPT,
              target.fullName().substring(0, slash),
              target.fullName().substring(slash + 1),
              lookup.sha());
      return commit != null && lookup.sha().equals(commit.sha()) ? Outcome.PRESENT : Outcome.ABSENT;
    } catch (WebApplicationException e) {
      if (e.getResponse().getStatus() == 404) {
        return Outcome.ABSENT;
      }
      failed(lookup, target, e);
      return GitHubApiError.of(e).filter(GitHubApiError::isThrottled).isPresent()
          ? Outcome.THROTTLED
          : Outcome.FAILED;
    } catch (RuntimeException e) {
      failed(lookup, target, e);
      return Outcome.FAILED;
    }
  }

  private static void failed(Lookup lookup, Target target, RuntimeException e) {
    log.debug(
        "Scope backfill could not look up commit {} in {}: {}",
        lookup.sha(),
        target.fullName(),
        e.getMessage());
  }
}
