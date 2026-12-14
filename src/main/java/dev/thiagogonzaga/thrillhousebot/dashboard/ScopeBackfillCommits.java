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

import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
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
 * keeps a repository's creation date through both. A commit of the deleted repository is not in the
 * one that took its name.
 *
 * <p>Each distinct pair of repository and commit is looked up once, against the repository's
 * current name with the installation token that listed it. Only a commit GitHub returns under the
 * same SHA counts as present. A 404 counts as absent; any other failure is counted apart, and both
 * leave the session unscoped, so the next start looks again.
 *
 * <p>At most {@value #MAX_LOOKUPS_PER_START} lookups run per start; the rest wait for a later one.
 * Nothing records a commit found absent, so the pairs are taken in a new random order on every
 * start: a fixed order would spend the whole allowance on the same absent commits each time and
 * never reach the pairs behind them.
 *
 * <p>A limit stated rather than closed: GitHub serves a commit of any repository in a fork network
 * under the name of every other member, including a member deleted since. A session of a deleted
 * repository therefore still verifies against a repository of its fork network that took its name.
 * The code of such a commit is readable through GitHub to that repository's readers at the same
 * address; the stored review of it is the part they gain.
 */
@ApplicationScoped
public class ScopeBackfillCommits {

  /** GitHub calls one start may spend on commit lookups, across every installation. */
  static final int MAX_LOOKUPS_PER_START = 500;

  private static final Logger log = LoggerFactory.getLogger(ScopeBackfillCommits.class);
  private static final String ACCEPT = "application/vnd.github+json";
  private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");

  private final GitHubGitDataClient client;
  private final int maxLookups;
  private final RandomGenerator random;

  @Inject
  public ScopeBackfillCommits(@RestClient GitHubGitDataClient client) {
    this(client, MAX_LOOKUPS_PER_START, RandomGenerator.getDefault());
  }

  ScopeBackfillCommits(GitHubGitDataClient client, int maxLookups, RandomGenerator random) {
    this.client = client;
    this.maxLookups = maxLookups;
    this.random = random;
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
    FAILED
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
    Collections.shuffle(order, random);
    var present = new HashSet<Lookup>();
    int absent = 0;
    int failed = 0;
    int checked = Math.min(order.size(), maxLookups);
    for (var lookup : order.subList(0, checked)) {
      var outcome = lookUp(lookup, lookups.get(lookup));
      if (outcome == Outcome.PRESENT) {
        present.add(lookup);
      } else if (outcome == Outcome.ABSENT) {
        absent++;
      } else {
        failed++;
      }
    }
    return new Checked(present, absent, failed, order.size() - checked);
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
      return failed(lookup, target, e);
    } catch (RuntimeException e) {
      return failed(lookup, target, e);
    }
  }

  private static Outcome failed(Lookup lookup, Target target, RuntimeException e) {
    log.debug(
        "Scope backfill could not look up commit {} in {}: {}",
        lookup.sha(),
        target.fullName(),
        e.getMessage());
    return Outcome.FAILED;
  }
}
