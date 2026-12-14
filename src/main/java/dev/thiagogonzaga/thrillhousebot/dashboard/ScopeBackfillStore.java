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

import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.webhook.PausedPrRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.Query;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * The database side of {@link ScopeBackfill}: finds the repositories that still have rows without
 * an installation or repository id, the commits their sessions reviewed, and fills those rows once
 * a repository is matched and the commits are found in it. Short transactions only; the GitHub
 * calls happen outside them.
 */
@ApplicationScoped
public class ScopeBackfillStore {

  /**
   * The row's pull request (same name and number, {@code ?3} and {@code r.prNumber}) has a session
   * filled with the scope ({@code ?1}, {@code ?2}) stored at or before the row, and no session
   * outside the scope, unscoped included, stored at or before it or at an unknown time.
   */
  private static final String PULL_REQUEST_ONLY_IN_SCOPE =
      " and exists (select 1 from ReviewSession s where s.installationId = ?1"
          + " and s.repositoryId = ?2 and lower(s.repository) = ?3 and s.prNumber = r.prNumber"
          + " and s.timestamp <= r.createdAt) and not exists (select 1 from ReviewSession u"
          + " where lower(u.repository) = ?3 and u.prNumber = r.prNumber"
          + " and (u.repositoryId is null or u.repositoryId <> ?2)"
          + " and (u.timestamp is null or u.timestamp <= r.createdAt))";

  /** {@link #PULL_REQUEST_ONLY_IN_SCOPE} for a learning, whose number is {@code sourcePrNumber}. */
  private static final String SOURCE_PULL_REQUEST_ONLY_IN_SCOPE =
      " and exists (select 1 from ReviewSession s where s.installationId = ?1"
          + " and s.repositoryId = ?2 and lower(s.repository) = ?3"
          + " and s.prNumber = r.sourcePrNumber and s.timestamp <= r.createdAt)"
          + " and not exists (select 1 from ReviewSession u where lower(u.repository) = ?3"
          + " and u.prNumber = r.sourcePrNumber"
          + " and (u.repositoryId is null or u.repositoryId <> ?2)"
          + " and (u.timestamp is null or u.timestamp <= r.createdAt))";

  private final ReviewSessionRepository sessions;
  private final PausedPrRepository pauses;

  @Inject
  public ScopeBackfillStore(ReviewSessionRepository sessions, PausedPrRepository pauses) {
    this.sessions = sessions;
    this.pauses = pauses;
  }

  /** Lower-cased {@code owner/repo} names that still have rows without a scope, in any table. */
  @Transactional
  public Set<String> unscopedRepositories() {
    var names = new TreeSet<String>();
    var em = sessions.getEntityManager();
    for (var query :
        new String[] {
          "select distinct lower(s.repository) from ReviewSession s"
              + " where s.installationId is null and s.repository is not null",
          "select distinct lower(p.repository) from PausedPr p where p.installationId is null",
          "select distinct lower(f.repository) from FindingFeedback f"
              + " where f.installationId is null",
          "select distinct lower(l.repository) from ReviewLearning l where l.repositoryId is null"
        }) {
      names.addAll(em.createQuery(query, String.class).getResultList());
    }
    return names;
  }

  /**
   * The distinct commits reviewed by the unscoped sessions of {@code repository} (lower-cased)
   * stored at or after {@code since}.
   */
  @Transactional
  public List<String> unscopedCommits(String repository, Instant since) {
    return sessions
        .getEntityManager()
        .createQuery(
            "select distinct s.commitSha from ReviewSession s where s.installationId is null"
                + " and lower(s.repository) = ?1 and s.timestamp >= ?2"
                + " and s.commitSha is not null",
            String.class)
        .setParameter(1, repository)
        .setParameter(2, since)
        .getResultList();
  }

  /**
   * Gives the matched scope to the unscoped rows of {@code repository} (any casing) that belong to
   * it, and returns how many rows changed. Only rows stored at or after {@code createdAt} are
   * considered, and with no {@code createdAt} no review, feedback or learning row is filled.
   *
   * <p>A session is filled when the commit it reviewed is one of {@code verifiedCommits}, the
   * commits found in the matched repository. Feedback and learnings name only a pull request
   * number, which an earlier repository of the same name may also have used, so each is filled only
   * when every session of its pull request stored at or before it is filled with this scope, and
   * there is at least one. A session of that number still unscoped (one of a deleted repository, or
   * one whose commit was not found or not yet looked up) or scoped elsewhere hides it. That also
   * hides a genuine row whose pull request number an earlier repository of the name used; hidden is
   * the side chosen, since learnings feed later reviews. A learning already names its installation,
   * so it is filled only when that matches too.
   *
   * <p>A legacy pause whose pull request is already paused under the scope is removed rather than
   * duplicated. Pauses follow the name alone: they hold no content and no time, the dashboard does
   * not show them, and {@code PrPauseService} already honors an unscoped pause by its name, so
   * filling one changes what it applies to only through a rename, where a maintainer lifts it with
   * {@code /resume}.
   */
  @Transactional
  public int apply(
      String repository, RepoScope scope, Instant createdAt, Set<String> verifiedCommits) {
    var name = repository.strip().toLowerCase(Locale.ROOT);
    var installationId = scope.installationId();
    var repositoryId = scope.repositoryId();
    var changed = createdAt == null ? 0 : fillVerified(name, scope, createdAt, verifiedCommits);
    for (var pause : pauses.list("installationId is null and lower(repository) = ?1", name)) {
      var alreadyPaused =
          pauses.count(
                  "installationId = ?1 and repositoryId = ?2 and prNumber = ?3",
                  installationId,
                  repositoryId,
                  pause.prNumber)
              > 0;
      if (alreadyPaused) {
        pauses.delete(pause);
      } else {
        pause.installationId = installationId;
        pause.repositoryId = repositoryId;
        pauses.flush();
      }
      changed++;
    }
    return changed;
  }

  private int fillVerified(String name, RepoScope scope, Instant since, Set<String> verified) {
    var changed =
        verified.isEmpty()
            ? 0
            : update(
                    "update ReviewSession set installationId = ?1, repositoryId = ?2"
                        + " where installationId is null and lower(repository) = ?3"
                        + " and timestamp >= ?4 and commitSha in ?5",
                    name,
                    scope,
                    since)
                .setParameter(5, verified)
                .executeUpdate();
    changed +=
        update(
                "update FindingFeedback r set r.installationId = ?1, r.repositoryId = ?2"
                    + " where r.installationId is null and lower(r.repository) = ?3"
                    + " and r.createdAt >= ?4"
                    + PULL_REQUEST_ONLY_IN_SCOPE,
                name,
                scope,
                since)
            .executeUpdate();
    changed +=
        update(
                "update ReviewLearning r set r.repositoryId = ?2"
                    + " where r.repositoryId is null and r.installationId = ?1"
                    + " and lower(r.repository) = ?3 and r.createdAt >= ?4"
                    + SOURCE_PULL_REQUEST_ONLY_IN_SCOPE,
                name,
                scope,
                since)
            .executeUpdate();
    return changed;
  }

  /** An update taking the scope as {@code ?1} and {@code ?2}, the name and the time as ?3, ?4. */
  private Query update(String statement, String name, RepoScope scope, Instant since) {
    return sessions
        .getEntityManager()
        .createQuery(statement)
        .setParameter(1, scope.installationId())
        .setParameter(2, scope.repositoryId())
        .setParameter(3, name)
        .setParameter(4, since);
  }
}
