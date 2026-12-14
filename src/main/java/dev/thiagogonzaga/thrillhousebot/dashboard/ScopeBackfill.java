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

import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubInstallationClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fills the installation and repository id of rows stored before #1220, which were keyed by the
 * {@code owner/repo} name alone. Readers match both ids, so until a row is filled it is never
 * served.
 *
 * <p>Runs once at startup, and only when some row still lacks its ids. It lists the App's
 * installations and the repositories each can access, and matches every unscoped name (ignoring
 * case) to one of them. A name no installation lists may be a repository renamed since: GitHub
 * answers the old name with a redirect to the repository's id, which is matched when the
 * installation of that owner still has it. Everything else stays unmatched, and its rows keep a
 * null scope: a repository deleted, transferred to another account, or no longer installed.
 *
 * <p>A name alone cannot tell a repository from another that held the name before it, deleted or
 * moved since. Older rows are ruled out cheaply first: a match considers only rows stored after the
 * matched repository was created, and none of a repository whose creation date GitHub does not
 * give. That is not enough, since a rename or a transfer keeps a repository's creation date: a
 * repository created years ago and renamed to the name a deleted one had would pass it. So a review
 * session is filled only when the commit it reviewed is found in the matched repository ({@link
 * ScopeBackfillCommits}, which also bounds the lookups per start). Feedback and learnings name no
 * session, only the pull request number; one is filled when the latest session of that pull request
 * stored at or before it is one filled for the same repository, and stays hidden otherwise. A
 * legacy pause still follows the name alone ({@link ScopeBackfillStore#apply}).
 *
 * <p>Fails closed. When the installations cannot be listed nothing is written, and an installation
 * whose repositories cannot be listed matches nothing; the next start tries again, since unfilled
 * rows are looked up on every start.
 */
@ApplicationScoped
public class ScopeBackfill {

  private static final Logger log = LoggerFactory.getLogger(ScopeBackfill.class);
  private static final String ACCEPT = "application/vnd.github+json";
  private static final Pattern REPOSITORY_ID_LOCATION = Pattern.compile("/repositories/(\\d+)$");

  private final ScopeBackfillStore store;
  private final GitHubAuthClient authClient;
  private final GitHubTokenReads tokenReads;
  private final GitHubInstallationClient installationClient;
  private final ScopeBackfillCommits commits;

  @Inject
  public ScopeBackfill(
      ScopeBackfillStore store,
      GitHubAuthClient authClient,
      GitHubTokenReads tokenReads,
      @RestClient GitHubInstallationClient installationClient,
      ScopeBackfillCommits commits) {
    this.store = store;
    this.authClient = authClient;
    this.tokenReads = tokenReads;
    this.installationClient = installationClient;
    this.commits = commits;
  }

  /** How many repository names were matched and filled, and how many stay unmatched. */
  public record Result(int matched, int unmatched, int rows) {}

  void onStart(@Observes StartupEvent event) {
    try {
      var result = backfill();
      if (result.matched() + result.unmatched() > 0) {
        log.info(
            "Scope backfill: matched {} repository name(s) and filled {} row(s); {} name(s)"
                + " unmatched stay hidden",
            result.matched(),
            result.rows(),
            result.unmatched());
      }
    } catch (RuntimeException e) {
      log.warn(
          "Scope backfill failed; rows stored before installation scoping stay hidden until the"
              + " next start",
          e);
    }
  }

  public Result backfill() {
    var names = store.unscopedRepositories();
    if (names.isEmpty()) {
      return new Result(0, 0, 0);
    }
    var installationIds = authClient.listInstallationIds();
    var byName = new HashMap<String, Match>();
    var byOwner = new HashMap<String, Installed>();
    for (var installationId : installationIds) {
      installed(installationId).ifPresent(i -> index(i, byName, byOwner));
    }
    var matches = new LinkedHashMap<String, Match>();
    for (var name : names) {
      Optional.ofNullable(byName.get(name))
          .or(() -> renamed(name, byOwner))
          .ifPresent(match -> matches.put(name, match));
    }
    var checked = commits.check(lookups(matches));
    int rows = 0;
    for (var entry : matches.entrySet()) {
      var match = entry.getValue();
      rows +=
          store.apply(
              entry.getKey(),
              match.scope(),
              match.createdAt(),
              checked.present(match.scope().repositoryId()));
    }
    if (checked.checked() + checked.deferred() > 0) {
      log.info(
          "Scope backfill: looked up {} reviewed commit(s): {} found, {} absent, {} failed; {} left"
              + " for the next start",
          checked.checked(),
          checked.present().size(),
          checked.absent(),
          checked.failed(),
          checked.deferred());
    }
    return new Result(matches.size(), names.size() - matches.size(), rows);
  }

  /**
   * Every distinct pair of matched repository and commit reviewed by one of its unscoped sessions
   * that is not older than the repository.
   */
  private Map<ScopeBackfillCommits.Lookup, ScopeBackfillCommits.Target> lookups(
      Map<String, Match> matches) {
    var lookups = new LinkedHashMap<ScopeBackfillCommits.Lookup, ScopeBackfillCommits.Target>();
    matches.forEach(
        (name, match) -> {
          if (match.createdAt() != null) {
            for (var sha : store.unscopedCommits(name, match.createdAt())) {
              lookups.putIfAbsent(
                  new ScopeBackfillCommits.Lookup(match.scope().repositoryId(), sha),
                  match.target());
            }
          }
        });
    return lookups;
  }

  /** One installation's token and repositories, as {@code owner/repo} (lower-cased) to id. */
  private record Installed(
      long installationId,
      String auth,
      Map<String, Long> repositories,
      Map<Long, Instant> createdAt) {

    Match match(String fullName, long repositoryId) {
      return new Match(
          new RepoScope(installationId, repositoryId),
          createdAt.get(repositoryId),
          new ScopeBackfillCommits.Target(auth, fullName));
    }

    /** The repository with this id, under its current (lower-cased) name. */
    Optional<Match> match(long repositoryId) {
      return repositories.entrySet().stream()
          .filter(entry -> entry.getValue() == repositoryId)
          .findFirst()
          .map(entry -> match(entry.getKey(), repositoryId));
    }
  }

  /**
   * A matched repository, when it was created ({@code null} when GitHub did not say), and where its
   * commits are looked up.
   */
  private record Match(RepoScope scope, Instant createdAt, ScopeBackfillCommits.Target target) {}

  private Optional<Installed> installed(long installationId) {
    try {
      var auth = authClient.getAuthHeader(installationId);
      var repositories = new HashMap<String, Long>();
      var createdAt = new HashMap<Long, Instant>();
      for (var repo : tokenReads.installationRepositories(auth)) {
        if (repo.id() > 0 && namesAnOwner(repo.fullName())) {
          repositories.put(lower(repo.fullName()), repo.id());
          if (repo.createdAt() != null) {
            createdAt.put(repo.id(), repo.createdAt());
          }
        }
      }
      return Optional.of(new Installed(installationId, auth, repositories, createdAt));
    } catch (RuntimeException e) {
      log.warn(
          "Scope backfill could not list the repositories of installation {}; its rows stay"
              + " hidden until the next start: {}",
          installationId,
          e.getMessage());
      return Optional.empty();
    }
  }

  /** Whether {@code fullName} is {@code owner/repo} with an owner in front of the slash. */
  private static boolean namesAnOwner(String fullName) {
    return fullName != null && fullName.contains("/") && !fullName.startsWith("/");
  }

  private static void index(
      Installed installed, Map<String, Match> byName, Map<String, Installed> byOwner) {
    installed
        .repositories()
        .forEach(
            (name, id) -> {
              byName.put(name, installed.match(name, id));
              byOwner.put(name.substring(0, name.indexOf('/')), installed);
            });
  }

  /**
   * The scope of a repository renamed since its rows were stored: the old name redirects to the
   * repository's id, which must still be one the owner's installation can access.
   */
  private Optional<Match> renamed(String name, Map<String, Installed> byOwner) {
    var slash = name.indexOf('/');
    var installed = byOwner.get(name.substring(0, Math.max(slash, 0)));
    if (installed == null) {
      return Optional.empty();
    }
    Response response = null;
    try {
      response =
          installationClient.getRepository(
              installed.auth(), ACCEPT, name.substring(0, slash), name.substring(slash + 1));
      return movedTo(response).flatMap(installed::match);
    } catch (RuntimeException e) {
      log.warn(
          "Scope backfill could not look up {}; its rows stay hidden until the next start: {}",
          name,
          e.getMessage());
      return Optional.empty();
    } finally {
      if (response != null) {
        response.close();
      }
    }
  }

  /** The repository id a 301 for a renamed repository points to, if this is one. */
  private static Optional<Long> movedTo(Response response) {
    if (response.getStatus() != 301) {
      return Optional.empty();
    }
    var matcher =
        REPOSITORY_ID_LOCATION.matcher(String.valueOf(response.getHeaderString("Location")));
    return matcher.find() ? Optional.of(Long.parseLong(matcher.group(1))) : Optional.empty();
  }

  private static String lower(String value) {
    return value.toLowerCase(Locale.ROOT);
  }
}
