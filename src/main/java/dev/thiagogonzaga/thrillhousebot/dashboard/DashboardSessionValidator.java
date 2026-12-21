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

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;

/**
 * Says what a dashboard session may read, and whether it is still open. The session itself lives in
 * the database ({@link DashboardSessionStore}, #23) and is read per request; what the login may
 * read is GitHub's answer for the login's own token, served from {@link DashboardAccessChecker}'s
 * cache, so GitHub is asked again only once that answer expires.
 */
@ApplicationScoped
public class DashboardSessionValidator {

  private final DashboardSessionStore sessionStore;
  private final DashboardAccessChecker accessChecker;

  @Inject
  public DashboardSessionValidator(
      DashboardSessionStore sessionStore, DashboardAccessChecker accessChecker) {
    this.sessionStore = sessionStore;
    this.accessChecker = accessChecker;
  }

  public boolean isValidSession(String sessionId) {
    return resolveLogin(sessionId).isPresent();
  }

  /**
   * Whether the session still exists (not logged out or expired), without re-running the GitHub
   * access check and without a database read: the store answers from the entries a live handshake
   * recorded, re-confirmed by its own re-check loop. This is the per-event check of an open
   * connection, so it never blocks; see {@link DashboardSessionStore#isLive}.
   */
  public boolean isSessionOpen(String sessionId) {
    return sessionStore.isLive(sessionId);
  }

  /**
   * Whether the session is live in the database, recording it as a live entry so it can receive
   * events; a WebSocket handshake calls this once, so only sessions that opened a live socket are
   * tracked. Never call on an event-loop thread.
   */
  public boolean trackLive(String sessionId) {
    return sessionStore.trackLive(sessionId);
  }

  /**
   * The session a WebSocket ticket was issued for, consuming the ticket; empty for an unknown,
   * reused or expired ticket (#1223).
   */
  public Optional<String> redeemSocketTicket(String ticket) {
    return sessionStore.redeemSocketTicket(ticket);
  }

  public Optional<String> resolveLogin(String sessionId) {
    return resolve(sessionId)
        .filter(r -> r.resolution().decision() == DashboardAccessChecker.AccessDecision.ALLOWED)
        .map(Resolved::login);
  }

  /**
   * The repositories this session's login may read, resolved once so a request can filter its
   * queries by them; {@link RepositoryScope#NONE} for an unknown or expired session.
   */
  public RepositoryScope repositoryScope(String sessionId) {
    return resolve(sessionId).map(r -> r.resolution().scope()).orElse(RepositoryScope.NONE);
  }

  /**
   * The session's current scope for an open live connection: {@link RepositoryScope#NONE} once the
   * session is gone, its login may read nothing, or GitHub rejected its token; empty when GitHub
   * could not be asked, so the caller keeps the scope it already had rather than dropping a
   * connection over a transient outage, the same way a REST request answers 503 and keeps the
   * session.
   */
  public Optional<RepositoryScope> refreshedScope(String sessionId) {
    var resolved = resolve(sessionId);
    if (resolved.isPresent()
        && resolved.get().resolution().decision()
            == DashboardAccessChecker.AccessDecision.UNAVAILABLE) {
      return Optional.empty();
    }
    return Optional.of(resolved.map(r -> r.resolution().scope()).orElse(RepositoryScope.NONE));
  }

  /** A session's login and what it may read. */
  private record Resolved(String login, DashboardAccessChecker.Resolution resolution) {}

  /**
   * Resolves the session's access with its login's own GitHub token. A token GitHub rejects
   * (expired or revoked) ends the session through {@link DashboardSessionStore#endRejected}, so the
   * dashboard asks the user to sign in again instead of showing an empty page. The token is dead
   * whatever the database did, so the rejection is answered even when the row cannot be deleted at
   * that moment:
   *
   * <ul>
   *   <li>access is refused on every path that saw the rejection: REST answers 401, and the socket
   *       closes at its access re-check;
   *   <li>on the same replica, the session's other sockets stop receiving events at once;
   *   <li>the row stays until a later check of that session deletes it, or until it expires and is
   *       purged. There is no automatic retry;
   *   <li>another replica learns of the rejection only when its own cached answer from GitHub
   *       expires: within {@link DashboardAccessChecker#SCOPE_CACHE_TTL} (5 min), or, while GitHub
   *       cannot be reached, up to {@link DashboardAccessChecker#STALE_SCOPE_LIMIT} (30 min) after
   *       GitHub last answered plus one {@link DashboardAccessChecker#RETRY_AFTER_ERROR} (1 min),
   *       so 31 min at most. That is the same bound as for detecting a revoked token at all.
   * </ul>
   */
  private Optional<Resolved> resolve(String sessionId) {
    return sessionStore
        .findSession(sessionId)
        .map(
            session -> {
              var resolution = accessChecker.resolve(session.login(), session.accessToken());
              if (resolution.decision() == DashboardAccessChecker.AccessDecision.TOKEN_REJECTED) {
                sessionStore.endRejected(sessionId);
              }
              return new Resolved(session.login(), resolution);
            });
  }
}
