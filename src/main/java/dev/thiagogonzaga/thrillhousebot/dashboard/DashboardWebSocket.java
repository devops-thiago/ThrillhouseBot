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

import io.quarkus.runtime.annotations.RegisterForReflection;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.websocket.CloseReason;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpoint;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@ServerEndpoint("/ws/dashboard")
@RegisterForReflection
@ApplicationScoped
public class DashboardWebSocket {

  private static final Logger log = LoggerFactory.getLogger(DashboardWebSocket.class);

  /** Query parameter carrying the ticket from {@code POST /api/auth/socket-ticket}. */
  static final String TICKET_PARAMETER = "ticket";

  /**
   * Handshakes waiting for their worker task or running in it; once this many are in the set, new
   * sockets are refused at once. Approximate: concurrent opens can pass it by at most the number of
   * IO threads, since the count-and-add is not atomic across them.
   */
  static final int MAX_PENDING_HANDSHAKES = 256;

  static final Duration WARNING_INTERVAL = Duration.ofSeconds(30);

  private final SessionEventBroadcaster broadcaster;

  private final DashboardSessionValidator sessionValidator;

  /** Runs the handshake's database work off the event loop; failures come back through it. */
  private final HandshakeRunner handshakeRunner;

  private final WarningRateLimit refreshFailureWarning;
  private final WarningRateLimit handshakeBacklogWarning;

  /**
   * The sockets whose handshake is queued or running, closed or not. A socket is registered before
   * any worker task and removed by exactly one of: the handshake admitting it, the handshake
   * failing or refusing it, or {@link #onClose}. Every close is guarded by the remove, so a socket
   * is closed at most once here.
   */
  private final Set<Session> authenticating = ConcurrentHashMap.newKeySet();

  /**
   * Visible for tests: runs the handshake off the event loop; onFailure sees a refusal or an Error.
   */
  interface HandshakeRunner {
    void run(Runnable task, Consumer<Throwable> onFailure);
  }

  @Inject
  public DashboardWebSocket(
      SessionEventBroadcaster broadcaster,
      DashboardSessionValidator sessionValidator,
      Vertx vertx) {
    this(
        broadcaster,
        sessionValidator,
        // Vert.x never throws on a refused task; it fails the future instead, and turns a
        // Throwable from the task into a failed future too.
        (task, onFailure) ->
            vertx
                .executeBlocking(
                    () -> {
                      task.run();
                      return null;
                    },
                    false)
                .onFailure(onFailure::accept),
        new WarningRateLimit(WARNING_INTERVAL, System::nanoTime),
        new WarningRateLimit(WARNING_INTERVAL, System::nanoTime));
  }

  /**
   * Visible for tests: where the handshake runs, and fresh warning limiters on a controlled clock.
   */
  DashboardWebSocket(
      SessionEventBroadcaster broadcaster,
      DashboardSessionValidator sessionValidator,
      HandshakeRunner handshakeRunner,
      WarningRateLimit refreshFailureWarning,
      WarningRateLimit handshakeBacklogWarning) {
    this.broadcaster = broadcaster;
    this.sessionValidator = sessionValidator;
    this.handshakeRunner = handshakeRunner;
    this.refreshFailureWarning = refreshFailureWarning;
    this.handshakeBacklogWarning = handshakeBacklogWarning;
  }

  @OnOpen
  public void onOpen(Session session) {
    // The query string belongs to this connection alone, so reading it never touches the database
    // and stays on the event loop. A socket that cannot authenticate is closed right here: no
    // worker task, no database work.
    var ticket = extractTicketParameter(session);
    if (ticket == null
        || ticket.isBlank()
        || ticket.length() > DashboardSessionStore.MAX_TOKEN_LENGTH) {
      log.warn("WebSocket connection rejected: missing, reused or expired ticket");
      closeUnauthorized(session);
      return;
    }
    if (authenticating.size() >= MAX_PENDING_HANDSHAKES) {
      if (handshakeBacklogWarning.allow()) {
        log.warn(
            "{} or more dashboard WebSocket handshakes are waiting to authenticate;"
                + " refusing new ones",
            MAX_PENDING_HANDSHAKES);
      }
      closeUnauthorized(session);
      return;
    }
    authenticating.add(session);
    try {
      handshakeRunner.run(() -> authenticate(session, ticket), t -> handshakeFailed(session, t));
    } catch (RuntimeException e) {
      // A runner that cannot even be invoked: the task never ran.
      handshakeFailed(session, e);
    }
  }

  /**
   * The handshake never ran (the runner refused it) or ended with an {@link Error}: the socket is
   * still registered, so close it once and take it off the set.
   */
  private void handshakeFailed(Session session, Throwable t) {
    if (t instanceof Error) {
      log.error("Dashboard WebSocket authentication failed; closing it", t);
    } else {
      var causes = DashboardSessionStoreExceptionMapper.causeChain(t);
      log.warn("Dashboard WebSocket authentication could not run; closing it: {}", causes);
      log.debug("Dashboard WebSocket authentication could not run", t);
    }
    if (authenticating.remove(session)) {
      closeUnauthorized(session);
    }
  }

  /**
   * The handshake's database work, off the event loop. Fails closed: any rejection, failure or race
   * with {@link #onClose} ends in the socket removed from the broadcaster, and closed at most once
   * — by whoever took it off {@link #authenticating}.
   */
  private void authenticate(Session session, String ticket) {
    if (!authenticating.contains(session)) {
      // Closed while queued: no database work for a socket nobody waits for.
      return;
    }
    var admitted = false;
    try {
      var sessionToken = sessionValidator.redeemSocketTicket(ticket).orElse(null);
      if (sessionToken == null || !sessionValidator.isValidSession(sessionToken)) {
        log.warn("WebSocket connection rejected: missing, reused or expired ticket");
        return;
      }
      if (!sessionValidator.trackLive(sessionToken)) {
        log.warn("WebSocket connection rejected: the session is gone");
        return;
      }

      // Live events are scoped like the REST endpoints: only repositories this login can read, and
      // nothing once the dashboard session is logged out or expires.
      broadcaster.addSession(
          session, new ScopedReader(sessionToken, sessionValidator, refreshFailureWarning));
      admitted = true;
      if (!authenticating.remove(session)) {
        // onClose ran first and owns the socket: it removed the reader already, so undo the add.
        broadcaster.removeSession(session);
        return;
      }
      log.info(
          "Dashboard WebSocket connected: {} (total: {})",
          session.getId(),
          broadcaster.getConnectedCount());
    } catch (RuntimeException e) {
      log.warn(
          "Could not authenticate a dashboard WebSocket; closing it: {}",
          DashboardSessionStoreExceptionMapper.causeChain(e));
      log.debug("Could not authenticate a dashboard WebSocket", e);
    } finally {
      if (!admitted) {
        broadcaster.removeSession(session);
        if (authenticating.remove(session)) {
          closeUnauthorized(session);
        }
      }
    }
  }

  private void closeUnauthorized(Session session) {
    try {
      session.close(
          new CloseReason(CloseReason.CloseCodes.VIOLATED_POLICY, "Authentication required"));
    } catch (Exception e) {
      log.error("Failed to close unauthorized WebSocket", e);
    }
  }

  /** The ticket value in this connection's query string, without consuming it. */
  private String extractTicketParameter(Session session) {
    var tickets = session.getRequestParameterMap().get(TICKET_PARAMETER);
    if (tickets == null || tickets.size() != 1) {
      return null;
    }
    return tickets.getFirst();
  }

  /**
   * One connection's view of what its login may read. The scope is read from memory on every event;
   * {@link #refresh} re-resolves it on the keepalive worker (#1221), which asks GitHub only once
   * the cached scope has expired, so lost access stops live events within that lifetime.
   */
  static final class ScopedReader implements SessionEventBroadcaster.RepositoryReader {
    private final String sessionToken;
    private final DashboardSessionValidator sessionValidator;
    private final WarningRateLimit refreshFailureWarning;
    private final java.util.concurrent.atomic.AtomicReference<RepositoryScope> scope;

    ScopedReader(
        String sessionToken,
        DashboardSessionValidator sessionValidator,
        WarningRateLimit refreshFailureWarning) {
      this.sessionToken = sessionToken;
      this.sessionValidator = sessionValidator;
      this.refreshFailureWarning = refreshFailureWarning;
      this.scope =
          new java.util.concurrent.atomic.AtomicReference<>(
              sessionValidator.repositoryScope(sessionToken));
    }

    @Override
    public boolean canRead(Long installationId, Long repositoryId) {
      return scope.get().allows(installationId, repositoryId)
          && sessionValidator.isSessionOpen(sessionToken);
    }

    /**
     * Re-resolves the scope, and folds the session check in: a session the store no longer holds
     * answers {@link RepositoryScope#NONE}, so the connection is dropped at the next refresh
     * without a second read. A readable scope is not enough on its own: the session must also be
     * live, or a socket whose session holds a local tombstone (a rejection whose row delete failed)
     * would stay open while {@link #canRead} answers false forever. That check reads memory only:
     * {@code refreshedScope} has just re-confirmed an open entry, so a false answer there means a
     * tombstone or a missing entry, never an outage. A store the refresh cannot read is not a
     * session that ended — the last known scope is kept, so a transient outage never closes a
     * connection whose session survives it (the same way a REST request answers 503 and keeps the
     * session).
     */
    @Override
    public boolean refresh() {
      try {
        var current = sessionValidator.refreshedScope(sessionToken).orElseGet(scope::get);
        scope.set(current);
        return !current.isEmpty() && sessionValidator.isSessionOpen(sessionToken);
      } catch (RuntimeException e) {
        // The session store could not be read: keep the last scope. Never the token or message in
        // the WARN log.
        if (refreshFailureWarning.allow()) {
          log.warn(
              "Could not refresh a dashboard connection's scope; keeping the last known one: {}",
              DashboardSessionStoreExceptionMapper.causeChain(e));
        }
        log.debug("Could not refresh a dashboard connection's scope", e);
        return !scope.get().isEmpty();
      }
    }
  }

  @OnClose
  public void onClose(Session session) {
    authenticating.remove(session);
    broadcaster.removeSession(session);
    log.info(
        "Dashboard WebSocket disconnected: {} (total: {})",
        session.getId(),
        broadcaster.getConnectedCount());
  }
}
