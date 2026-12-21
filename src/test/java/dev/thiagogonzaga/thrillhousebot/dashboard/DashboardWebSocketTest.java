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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import jakarta.websocket.CloseReason;
import jakarta.websocket.Session;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatchers;

/**
 * The WebSocket handshake (#1223, #23): only a redeemable ticket for a live session opens a socket,
 * the handshake's database work runs off the event loop and fails closed, a socket is registered
 * before the work and closed at most once whatever the order of a close and the work, and a refresh
 * that cannot read the store keeps the connection on its last known scope.
 */
class DashboardWebSocketTest {

  private static final String TICKET_PREFIX = "ticket-for-";

  private DashboardWebSocket webSocket;
  private SessionEventBroadcaster broadcaster;
  private DashboardSessionValidator sessionValidator;
  private final List<Runnable> queued = new ArrayList<>();

  /**
   * Monotonic time for the warning limiters: they measure with System.nanoTime()-style values, so
   * the tests drive them with a strictly increasing fake.
   */
  private final java.util.concurrent.atomic.AtomicLong nanos =
      new java.util.concurrent.atomic.AtomicLong(0);

  @BeforeEach
  void setUp() {
    broadcaster = new SessionEventBroadcaster(TestMappers.strict());
    sessionValidator = mock(DashboardSessionValidator.class);
    when(sessionValidator.isValidSession(anyString()))
        .thenAnswer(
            inv -> {
              String token = inv.getArgument(0);
              return token != null && !token.isBlank();
            });
    when(sessionValidator.repositoryScope(anyString())).thenReturn(RepositoryScope.NONE);
    when(sessionValidator.trackLive(anyString())).thenReturn(true);
    // A ticket "ticket-for-<token>" redeems to <token>; anything else redeems to nothing.
    when(sessionValidator.redeemSocketTicket(any()))
        .thenAnswer(
            inv -> {
              String ticket = inv.getArgument(0);
              return ticket != null && ticket.startsWith(TICKET_PREFIX)
                  ? Optional.of(ticket.substring(TICKET_PREFIX.length()))
                  : Optional.empty();
            });
    webSocket = webSocketWith(DashboardWebSocketTest::inline);
  }

  /** The handshake runs inline, like Vert.x does for a task that finishes without failing. */
  private static void inline(Runnable task, java.util.function.Consumer<Throwable> onFailure) {
    task.run();
  }

  /** Vert.x turns a Throwable from the task into a failed future, so it reaches onFailure. */
  private static void inlineFailing(
      Runnable task, java.util.function.Consumer<Throwable> onFailure) {
    try {
      task.run();
    } catch (Throwable t) {
      onFailure.accept(t);
    }
  }

  /** Queues the task without running it: the handshake waits for a worker that never comes. */
  private void queueOnly(Runnable task, java.util.function.Consumer<Throwable> onFailure) {
    queued.add(task);
  }

  private DashboardWebSocket webSocketWith(DashboardWebSocket.HandshakeRunner handshakeRunner) {
    return new DashboardWebSocket(
        broadcaster,
        sessionValidator,
        handshakeRunner,
        new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet),
        new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));
  }

  private static Session sessionWithParameters(String id, Map<String, List<String>> parameters) {
    var session = mock(Session.class);
    when(session.getId()).thenReturn(id);
    when(session.getRequestParameterMap()).thenReturn(parameters);
    when(session.isOpen()).thenReturn(true);
    return session;
  }

  private static Session sessionWithTicket(String id, String sessionToken) {
    return sessionWithParameters(
        id, Map.of(DashboardWebSocket.TICKET_PARAMETER, List.of(TICKET_PREFIX + sessionToken)));
  }

  @Test
  void onOpenShouldAddSessionForARedeemedTicket() throws Exception {
    var session = sessionWithTicket("ws-session-1", "valid-token");

    webSocket.onOpen(session);

    assertEquals(1, broadcaster.getConnectedCount());
    verify(sessionValidator).redeemSocketTicket(TICKET_PREFIX + "valid-token");
    verify(sessionValidator).trackLive("valid-token");
    verify(session, never()).close(any(CloseReason.class));
  }

  @Test
  void onCloseShouldRemoveSession() {
    var session = sessionWithTicket("ws-session-3", "valid-token");

    webSocket.onOpen(session);
    assertEquals(1, broadcaster.getConnectedCount());

    webSocket.onClose(session);
    assertEquals(0, broadcaster.getConnectedCount());
  }

  @Test
  void onCloseShouldHandleSessionNotInBroadcaster() {
    var session = mock(Session.class);
    when(session.getId()).thenReturn("ws-session-unknown");

    assertDoesNotThrow(() -> webSocket.onClose(session));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  /**
   * Nothing but a redeemable ticket opens a socket: no parameters, an unknown ticket, two tickets,
   * and the session cookie passed as a query parameter, which used to be accepted (#1223).
   */
  static Stream<Arguments> unauthenticatedParameters() {
    return Stream.of(
        Arguments.of(Map.of()),
        Arguments.of(Map.of(DashboardWebSocket.TICKET_PARAMETER, List.of("forged"))),
        Arguments.of(
            Map.of(
                DashboardWebSocket.TICKET_PARAMETER,
                List.of(TICKET_PREFIX + "valid-token", TICKET_PREFIX + "other-token"))),
        Arguments.of(Map.of("Cookie", List.of("thrillhouse_session=valid-token"))));
  }

  @ParameterizedTest
  @MethodSource("unauthenticatedParameters")
  void onOpenShouldCloseSessionWithoutARedeemableTicket(Map<String, List<String>> parameters)
      throws Exception {
    var session = sessionWithParameters("ws-close-test", parameters);

    webSocket.onOpen(session);

    verify(session, times(1))
        .close(
            argThat((CloseReason r) -> r.getCloseCode() == CloseReason.CloseCodes.VIOLATED_POLICY));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  /** A socket that cannot authenticate is closed on the spot: no runner call, no database work. */
  @ParameterizedTest
  @MethodSource("handshakesThatCannotAuthenticate")
  void aSocketWithoutOneUsableTicketIsClosedAtOnceWithoutARunnerCall(
      Map<String, List<String>> parameters) throws Exception {
    var runnerCalls = new java.util.concurrent.atomic.AtomicInteger();
    var counting = webSocketWith((task, onFailure) -> runnerCalls.incrementAndGet());
    var session = sessionWithParameters("ws-bad-ticket", parameters);

    counting.onOpen(session);

    assertEquals(
        0, runnerCalls.get(), "no runner call at all for a handshake that cannot authenticate");
    verify(session, times(1)).close(any(CloseReason.class));
    verify(sessionValidator, never()).redeemSocketTicket(any());
  }

  /**
   * Every handshake without exactly one usable ticket parameter is refused before any work: no
   * parameters, a blank ticket, an oversized one, two tickets, and the session cookie passed as a
   * query parameter, which used to be accepted (#1223).
   */
  static Stream<Arguments> handshakesThatCannotAuthenticate() {
    return Stream.of(
        Arguments.of(Map.of()),
        Arguments.of(Map.of(DashboardWebSocket.TICKET_PARAMETER, List.of(" "))),
        Arguments.of(Map.of(DashboardWebSocket.TICKET_PARAMETER, List.of("x".repeat(129)))),
        Arguments.of(
            Map.of(
                DashboardWebSocket.TICKET_PARAMETER,
                List.of(TICKET_PREFIX + "valid-token", TICKET_PREFIX + "other-token"))),
        Arguments.of(Map.of("Cookie", List.of("thrillhouse_session=valid-token"))));
  }

  @Test
  void onOpenShouldNotThrowWhenSessionCloseFails() throws Exception {
    var session = sessionWithParameters("ws-close-fails", Map.of());
    doThrow(new RuntimeException("close failed")).when(session).close(any(CloseReason.class));

    assertDoesNotThrow(() -> webSocket.onOpen(session));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  @Test
  void onOpenShouldNeverReadTheSharedUserProperties() {
    var session = sessionWithParameters("ws-user-properties", Map.of());
    when(session.getUserProperties())
        .thenReturn(Map.of("Cookie", (Object) "thrillhouse_session=valid-token"));

    webSocket.onOpen(session);

    assertEquals(0, broadcaster.getConnectedCount());
    verify(session, never()).getUserProperties();
  }

  /** Handshakes waiting past the cap are refused at once, one warning per interval. */
  @Test
  void aBacklogAtTheCapClosesNewSocketsWithOneWarning() throws Exception {
    var waiting = webSocketWith(this::queueOnly);
    for (var i = 0; i < DashboardWebSocket.MAX_PENDING_HANDSHAKES; i++) {
      waiting.onOpen(sessionWithTicket("ws-backlog-" + i, "token-" + i));
    }
    assertEquals(DashboardWebSocket.MAX_PENDING_HANDSHAKES, queued.size());

    var refusals = new ArrayList<Session>();
    var logs = new ArrayList<String>();
    for (var i = 0; i < 3; i++) {
      var refused = sessionWithTicket("ws-refused-" + i, "late-token");
      refusals.add(refused);
      capturing(DashboardWebSocket.class, logs, () -> waiting.onOpen(refused));
    }

    for (var refused : refusals) {
      verify(refused, times(1)).close(any(CloseReason.class));
    }
    assertEquals(DashboardWebSocket.MAX_PENDING_HANDSHAKES, queued.size());
    assertEquals(
        1, logs.stream().filter(line -> line.startsWith("WARN ")).count(), String.join("\n", logs));
  }

  @Test
  void onCloseBeforeTheDeferredAuthenticateRunsStopsTheHandshake() throws Exception {
    var session = sessionWithTicket("ws-closed-queued", "valid-token");
    var waiting = webSocketWith(this::queueOnly);

    waiting.onOpen(session);
    assertEquals(1, queued.size());
    waiting.onClose(session);
    queued.getFirst().run();

    verify(sessionValidator, never()).redeemSocketTicket(any());
    verify(session, never()).close(any(CloseReason.class));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  @Test
  void aValidSessionRecordIsRequiredEvenWhenTheTicketRedeems() throws Exception {
    when(sessionValidator.redeemSocketTicket(any())).thenReturn(Optional.of("not-a-live-session"));
    when(sessionValidator.isValidSession("not-a-live-session")).thenReturn(false);
    var session = sessionWithTicket("ws-invalid-session", "anything");

    webSocket.onOpen(session);

    verify(session, times(1)).close(any(CloseReason.class));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  /** The ticket is consumed and the session checks pass, but the socket is gone: undo the add. */
  @Test
  void onCloseAfterTrackLiveButBeforeTheAddLeavesTheSocketAlone() throws Exception {
    var session = sessionWithTicket("ws-closed-midway", "valid-token");
    doAnswer(
            inv -> {
              webSocket.onClose(session);
              return true;
            })
        .when(sessionValidator)
        .trackLive("valid-token");

    webSocket.onOpen(session);

    verify(sessionValidator).redeemSocketTicket(any());
    verify(session, never()).close(any(CloseReason.class));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  /**
   * An Error out of the handshake reaches the runner's failure callback, is logged at ERROR, and
   * the socket is closed exactly once: the finally of the handshake closed it already.
   */
  @Test
  void anErrorDuringTheHandshakeIsLoggedAndClosesTheSocketExactlyOnce() throws Exception {
    var broadcasterMock = mock(SessionEventBroadcaster.class);
    doThrow(new OutOfMemoryError("boom")).when(broadcasterMock).addSession(any(), any());
    var failing =
        new DashboardWebSocket(
            broadcasterMock,
            sessionValidator,
            DashboardWebSocketTest::inlineFailing,
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet),
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));
    var session = sessionWithTicket("ws-error", "valid-token");
    var logs = new ArrayList<String>();

    capturing(DashboardWebSocket.class, logs, () -> failing.onOpen(session));

    verify(session, times(1)).close(any(CloseReason.class));
    verify(broadcasterMock, times(1)).removeSession(session);
    assertEquals(
        1,
        logs.stream().filter(line -> line.startsWith("ERROR ")).count(),
        String.join("\n", logs));
    assertTrue(logs.stream().noneMatch(line -> line.startsWith("WARN ")), String.join("\n", logs));
  }

  /** A handshake whose worker task is refused fails closed, without running the task. */
  @Test
  void aRefusedHandshakeTaskClosesTheSocketOnce() throws Exception {
    var taskRuns = new java.util.concurrent.atomic.AtomicInteger();
    var refuse = new java.util.concurrent.atomic.AtomicBoolean(true);
    var refusing =
        webSocketWith(
            (task, onFailure) -> {
              if (refuse.compareAndSet(true, false)) {
                onFailure.accept(new RejectedExecutionException("shutting down"));
                return;
              }
              taskRuns.incrementAndGet();
              task.run();
            });
    var session = sessionWithTicket("ws-refused-task", "valid-token");
    var logs = new ArrayList<String>();

    capturing(DashboardWebSocket.class, logs, () -> refusing.onOpen(session));

    assertEquals(0, taskRuns.get(), "the refused task never ran");
    verify(sessionValidator, never()).redeemSocketTicket(any());
    verify(session, times(1)).close(any(CloseReason.class));
    assertEquals(
        1, logs.stream().filter(line -> line.startsWith("WARN ")).count(), String.join("\n", logs));
    assertTrue(logs.getFirst().contains("could not run"), String.join("\n", logs));
  }

  /** A runner that cannot even be invoked fails closed the same way. */
  @Test
  void aRunnerThatThrowsSynchronouslyClosesTheSocketOnce() throws Exception {
    var throwing =
        webSocketWith(
            (task, onFailure) -> {
              throw new RejectedExecutionException("shutting down");
            });
    var session = sessionWithTicket("ws-throwing-runner", "valid-token");

    assertDoesNotThrow(() -> throwing.onOpen(session));

    verify(session, times(1)).close(any(CloseReason.class));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  /** A failure of the handshake's own work (the reader could not even be added) closes once. */
  @Test
  void aFailingAddSessionClosesTheSocketAndRemovesTheReader() throws Exception {
    var broadcasterMock = mock(SessionEventBroadcaster.class);
    doThrow(new IllegalStateException("no reader")).when(broadcasterMock).addSession(any(), any());
    var failing =
        new DashboardWebSocket(
            broadcasterMock,
            sessionValidator,
            DashboardWebSocketTest::inline,
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet),
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));
    var session = sessionWithTicket("ws-add-fails", "valid-token");

    failing.onOpen(session);

    verify(session, times(1)).close(any(CloseReason.class));
    verify(broadcasterMock).removeSession(session);
  }

  @Test
  void aSessionThatEndedWhileTheHandshakeCheckedItClosesTheSocketOnce() throws Exception {
    when(sessionValidator.trackLive("gone-token")).thenReturn(false);
    var session = sessionWithTicket("ws-gone-midway", "gone-token");

    webSocket.onOpen(session);

    verify(session, times(1)).close(any(CloseReason.class));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  /** The socket closes itself while the handshake is still checking it: nobody closes it twice. */
  @Test
  void onCloseDuringTheChecksLeavesTheClosingToOnClose() throws Exception {
    var session = sessionWithTicket("ws-closed-in-checks", "valid-token");
    doAnswer(
            inv -> {
              webSocket.onClose(session);
              return false;
            })
        .when(sessionValidator)
        .isValidSession("valid-token");

    webSocket.onOpen(session);

    verify(sessionValidator).redeemSocketTicket(any());
    verify(session, never()).close(any(CloseReason.class));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  /**
   * The @Inject runner: Vert.x runs the callable on the ordered lane, and the future says the rest.
   */
  @Test
  void theInjectedRunnerAdmitsTheSocketWhenVertxRunsTheHandshake() throws Exception {
    var vertx = mock(Vertx.class);
    when(vertx.executeBlocking(ArgumentMatchers.<Callable<Object>>any(), eq(false)))
        .thenAnswer(
            inv -> {
              inv.<Callable<Object>>getArgument(0).call();
              return Future.succeededFuture();
            });
    var injected = new DashboardWebSocket(broadcaster, sessionValidator, vertx);
    var session = sessionWithTicket("ws-injected", "valid-token");

    injected.onOpen(session);

    assertEquals(1, broadcaster.getConnectedCount());
    verify(vertx).executeBlocking(ArgumentMatchers.<Callable<Object>>any(), eq(false));
    verify(session, never()).close(any(CloseReason.class));
  }

  @Test
  void theInjectedRunnerClosesTheSocketWhenVertxFailsTheHandshake() throws Exception {
    var vertx = mock(Vertx.class);
    when(vertx.executeBlocking(ArgumentMatchers.<Callable<Object>>any(), eq(false)))
        .thenReturn(Future.failedFuture(new RejectedExecutionException("shutting down")));
    var injected = new DashboardWebSocket(broadcaster, sessionValidator, vertx);
    var session = sessionWithTicket("ws-injected-failed", "valid-token");

    injected.onOpen(session);

    verify(session, times(1)).close(any(CloseReason.class));
    verify(vertx).executeBlocking(ArgumentMatchers.<Callable<Object>>any(), eq(false));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  @Test
  void liveEventsReachAConnectionOnlyForItsReadableRepositoriesWhileTheSessionIsOpen() {
    when(sessionValidator.repositoryScope("scoped-token"))
        .thenReturn(TestScopes.readable(false, "acme/allowed"));
    when(sessionValidator.isSessionOpen("scoped-token")).thenReturn(true);
    var remote = mock(jakarta.websocket.RemoteEndpoint.Async.class);
    var session = sessionWithTicket("ws-scoped", "scoped-token");
    when(session.getAsyncRemote()).thenReturn(remote);
    webSocket.onOpen(session);

    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.started(review(1L, "acme/secret")));
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.started(review(2L, "Acme/Allowed")));
    when(sessionValidator.isSessionOpen("scoped-token")).thenReturn(false);
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.started(review(3L, "acme/allowed")));

    var payload = org.mockito.ArgumentCaptor.forClass(String.class);
    verify(remote).sendText(payload.capture(), any());
    assertTrue(payload.getValue().contains("\"sessionId\":2"));
  }

  @Test
  void aConnectionFollowsItsLoginsAccessAndClosesOnceItIsGone() throws Exception {
    when(sessionValidator.repositoryScope("moving-token"))
        .thenReturn(TestScopes.readable(false, "acme/allowed"));
    when(sessionValidator.refreshedScope("moving-token"))
        .thenReturn(Optional.of(TestScopes.readable(false, "acme/secret")))
        .thenReturn(Optional.of(RepositoryScope.NONE));
    when(sessionValidator.isSessionOpen("moving-token")).thenReturn(true);
    var remote = mock(jakarta.websocket.RemoteEndpoint.Async.class);
    var session = sessionWithTicket("ws-moving", "moving-token");
    when(session.getAsyncRemote()).thenReturn(remote);
    webSocket.onOpen(session);

    // The refresh runs on the keepalive worker; a broadcast only reads the scope it left.
    broadcaster.refreshReaders();
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.started(review(1L, "acme/allowed")));
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.started(review(2L, "acme/secret")));
    var payload = org.mockito.ArgumentCaptor.forClass(String.class);
    verify(remote).sendText(payload.capture(), any());
    assertTrue(payload.getValue().contains("\"sessionId\":2"));

    broadcaster.refreshReaders();
    verify(session).close(any(CloseReason.class));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  /** A session the store no longer holds is dropped at the next refresh. */
  @Test
  void aLoggedOutSessionIsDroppedAtTheNextRefresh() throws Exception {
    when(sessionValidator.repositoryScope("gone-token"))
        .thenReturn(TestScopes.readable(false, "acme/allowed"));
    when(sessionValidator.refreshedScope("gone-token"))
        .thenReturn(Optional.of(RepositoryScope.NONE));
    var session = sessionWithTicket("ws-gone", "gone-token");
    when(session.isOpen()).thenReturn(true);
    webSocket.onOpen(session);

    broadcaster.refreshReaders();

    verify(session).close(any(CloseReason.class));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  @Test
  void aGitHubOutageKeepsTheConnectionOnItsLastKnownScope() throws Exception {
    when(sessionValidator.repositoryScope("outage-token"))
        .thenReturn(TestScopes.readable(false, "acme/allowed"));
    when(sessionValidator.refreshedScope("outage-token")).thenReturn(Optional.empty());
    when(sessionValidator.isSessionOpen("outage-token")).thenReturn(true);
    var remote = mock(jakarta.websocket.RemoteEndpoint.Async.class);
    var session = sessionWithTicket("ws-outage", "outage-token");
    when(session.getAsyncRemote()).thenReturn(remote);
    webSocket.onOpen(session);

    broadcaster.refreshReaders();
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.started(review(4L, "acme/allowed")));

    verify(session, never()).close(any(CloseReason.class));
    verify(remote).sendText(anyString(), any());
  }

  @Test
  void aCloseThatFailsStillDropsTheConnection() throws Exception {
    when(sessionValidator.repositoryScope("broken-token")).thenReturn(RepositoryScope.NONE);
    when(sessionValidator.refreshedScope("broken-token"))
        .thenReturn(Optional.of(RepositoryScope.NONE));
    when(sessionValidator.isSessionOpen("broken-token")).thenReturn(true);
    var session = sessionWithTicket("ws-broken", "broken-token");
    webSocket.onOpen(session);
    doThrow(new java.io.IOException("gone")).when(session).close(any(CloseReason.class));

    assertDoesNotThrow(() -> broadcaster.refreshReaders());
    assertEquals(0, broadcaster.getConnectedCount());
  }

  /**
   * A session store the refresh cannot read is not a session that ended: the keepalive keeps the
   * connection on its last known scope instead of closing it over an outage (#23). While the store
   * is unreadable the connection receives no event; when it recovers, events flow again.
   */
  @Test
  void aStoreOutageAtTheRefreshKeepsTheConnectionOnItsLastKnownScope() throws Exception {
    when(sessionValidator.repositoryScope("store-outage-token"))
        .thenReturn(TestScopes.readable(false, "acme/allowed"));
    when(sessionValidator.refreshedScope("store-outage-token"))
        .thenThrow(new DashboardSessionStoreException(new IllegalStateException("db down")));
    when(sessionValidator.isSessionOpen("store-outage-token")).thenReturn(false);
    var remote = mock(jakarta.websocket.RemoteEndpoint.Async.class);
    var session = sessionWithTicket("ws-store-outage", "store-outage-token");
    when(session.getAsyncRemote()).thenReturn(remote);
    webSocket.onOpen(session);

    broadcaster.refreshReaders();
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.started(review(5L, "acme/allowed")));

    verify(session, never()).close(any(CloseReason.class));
    verify(remote, never()).sendText(anyString(), any());

    when(sessionValidator.isSessionOpen("store-outage-token")).thenReturn(true);
    broadcaster.broadcast(SessionEventBroadcaster.SessionEvent.started(review(6L, "acme/allowed")));
    verify(remote).sendText(anyString(), any());
  }

  /**
   * A store failure at the refreshed scope keeps the last known scope and reports it, dropping the
   * connection only once that scope is empty; one warning per interval, and never the token.
   */
  @Test
  void aStoreFailureAtTheRefreshedScopeKeepsTheLastKnownScopeWithOneWarning() {
    var token = "refresh-failure-token";
    when(sessionValidator.repositoryScope(token))
        .thenReturn(TestScopes.readable(false, "acme/allowed"));
    when(sessionValidator.isSessionOpen(token)).thenReturn(true);
    when(sessionValidator.refreshedScope(token))
        .thenThrow(new IllegalStateException("database unavailable"));
    var reader =
        new DashboardWebSocket.ScopedReader(
            token,
            sessionValidator,
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));
    var logs = new ArrayList<String>();

    var first = new ArrayList<Boolean>();
    var second = new ArrayList<Boolean>();
    capturing(
        DashboardWebSocket.class,
        logs,
        () -> {
          first.add(reader.refresh());
          second.add(reader.refresh());
        });

    assertTrue(first.getFirst(), "the last known scope is kept and reported");
    assertTrue(second.getFirst(), "the warning is rate-limited, not the scope");
    assertTrue(reader.canRead(TestScopes.INSTALLATION_ID, TestScopes.repositoryId("acme/allowed")));
    assertEquals(
        1, logs.stream().filter(line -> line.startsWith("WARN ")).count(), String.join("\n", logs));
    assertTrue(logs.stream().noneMatch(line -> line.contains(token)), String.join("\n", logs));

    var empty =
        new DashboardWebSocket.ScopedReader(
            "empty-scope-token",
            sessionValidator,
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));
    when(sessionValidator.repositoryScope("empty-scope-token")).thenReturn(RepositoryScope.NONE);
    when(sessionValidator.refreshedScope("empty-scope-token"))
        .thenThrow(new IllegalStateException("database unavailable"));

    assertFalse(empty.refresh(), "an empty last known scope reports nothing readable");
    assertFalse(empty.canRead(TestScopes.INSTALLATION_ID, TestScopes.repositoryId("acme/allowed")));
  }

  /** An unreadable store with nothing yet known to read keeps the connection off the events. */
  @Test
  void aStoreOutageWithAnEmptyLastKnownScopeReportsNothingReadable() {
    when(sessionValidator.repositoryScope("never-scoped-token")).thenReturn(RepositoryScope.NONE);
    when(sessionValidator.refreshedScope("never-scoped-token"))
        .thenThrow(new DashboardSessionStoreException(new IllegalStateException("db down")));
    var reader =
        new DashboardWebSocket.ScopedReader(
            "never-scoped-token",
            sessionValidator,
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));

    assertFalse(reader.refresh());
    assertFalse(
        reader.canRead(TestScopes.INSTALLATION_ID, TestScopes.repositoryId("acme/allowed")));
  }

  /**
   * A session that is no longer live (a local tombstone left by a rejection whose row delete
   * failed) closes the socket at the refresh even when GitHub answers a readable scope again, so
   * the socket never stays open while {@code canRead} answers false forever.
   */
  @Test
  void aReadableScopeOnASessionThatIsNoLongerLiveClosesTheSocketAtTheRefresh() {
    var sessionStore = mock(DashboardSessionStore.class);
    var accessChecker = mock(DashboardAccessChecker.class);
    var realValidator = new DashboardSessionValidator(sessionStore, accessChecker);
    var session =
        new DashboardSessionStore.DashboardSession(
            "octocat", "gho_live", "", "Octocat", java.time.Instant.now().plusSeconds(3600));
    when(sessionStore.findSession("tombstoned-token")).thenReturn(Optional.of(session));
    when(sessionStore.isLive("tombstoned-token")).thenReturn(false);
    when(accessChecker.resolve("octocat", "gho_live"))
        .thenReturn(
            new DashboardAccessChecker.Resolution(
                DashboardAccessChecker.AccessDecision.ALLOWED,
                TestScopes.readable(false, "acme/allowed")));
    var reader =
        new DashboardWebSocket.ScopedReader(
            "tombstoned-token",
            realValidator,
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));

    assertFalse(reader.refresh(), "a session that is not live closes the socket");
    verify(sessionStore).isLive("tombstoned-token");
  }

  /**
   * A store failure at the refresh keeps the last known non-empty scope without asking whether the
   * session is live: the outage path never closes a connection.
   */
  @Test
  void aStoreFailureAtTheRefreshDoesNotConsultTheLiveCheck() {
    var token = "outage-live-token";
    when(sessionValidator.repositoryScope(token))
        .thenReturn(TestScopes.readable(false, "acme/allowed"));
    when(sessionValidator.refreshedScope(token))
        .thenThrow(new DashboardSessionStoreException(new IllegalStateException("db down")));
    var reader =
        new DashboardWebSocket.ScopedReader(
            token,
            sessionValidator,
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));

    assertTrue(reader.refresh(), "the last known scope is kept");
    verify(sessionValidator, never()).isSessionOpen(token);
  }

  /**
   * A token GitHub rejects after the socket opened ends the connection at its access re-check: a
   * real validator over mocks first answers a readable scope, then the rejection, and the reader
   * stops reading at once. The store's {@code endRejected} is what ends the session, whatever its
   * database did, and the session stays open in the store's memory here, so only the dropped scope
   * can make {@code canRead} false.
   */
  @Test
  void aTokenRejectedAfterTheSocketOpenedEndsTheConnectionAtItsAccessRecheck() {
    var sessionStore = mock(DashboardSessionStore.class);
    var accessChecker = mock(DashboardAccessChecker.class);
    var realValidator = new DashboardSessionValidator(sessionStore, accessChecker);
    var session =
        new DashboardSessionStore.DashboardSession(
            "octocat", "gho_revoked", "", "Octocat", java.time.Instant.now().plusSeconds(3600));
    when(sessionStore.findSession("dead-token")).thenReturn(Optional.of(session));
    when(sessionStore.isLive("dead-token")).thenReturn(true);
    when(accessChecker.resolve("octocat", "gho_revoked"))
        .thenReturn(
            new DashboardAccessChecker.Resolution(
                DashboardAccessChecker.AccessDecision.ALLOWED,
                TestScopes.readable(false, "acme/allowed")),
            new DashboardAccessChecker.Resolution(
                DashboardAccessChecker.AccessDecision.TOKEN_REJECTED, RepositoryScope.NONE));

    var reader =
        new DashboardWebSocket.ScopedReader(
            "dead-token",
            realValidator,
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));

    assertTrue(
        reader.canRead(TestScopes.INSTALLATION_ID, TestScopes.repositoryId("acme/allowed")),
        "the scope GitHub first answered is readable");
    verify(sessionStore, never()).endRejected(any());

    assertFalse(reader.refresh(), "the access re-check reads the rejection and closes the socket");
    assertFalse(
        reader.canRead(TestScopes.INSTALLATION_ID, TestScopes.repositoryId("acme/allowed")),
        "nothing is readable once the token is rejected");
    verify(sessionStore).endRejected("dead-token");
    verify(sessionStore, never()).invalidate(any());
  }

  /** The database work of a handshake fails closed: the socket is closed, not left half-open. */
  @Test
  void aStoreFailureDuringTheHandshakeClosesTheSocket() throws Exception {
    when(sessionValidator.redeemSocketTicket(any()))
        .thenThrow(new IllegalStateException("database unavailable"));
    var session = sessionWithTicket("ws-store-failure", "valid-token");

    webSocket.onOpen(session);

    verify(session)
        .close(
            argThat((CloseReason r) -> r.getCloseCode() == CloseReason.CloseCodes.VIOLATED_POLICY));
    assertEquals(0, broadcaster.getConnectedCount());
  }

  private static ReviewSession review(long id, String repository) {
    var review = ReviewSession.create(TestScopes.scope(repository), repository, 7, "PR", "sha");
    review.id = id;
    return review;
  }

  @Test
  void storeAndRunnerFailureWarningsOmitExceptionMessagesAndLogDetailAtDebug() {
    var runnerFailure = new RejectedExecutionException("ws-runner-secret");
    var refusingWs =
        new DashboardWebSocket(
            broadcaster,
            sessionValidator,
            (task, onFailure) -> onFailure.accept(runnerFailure),
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet),
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));
    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardWebSocket.class)) {
      refusingWs.onOpen(sessionWithTicket("ws-runner-err", "valid-token"));

      var warns = log.recordsAt(Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", log.at(Level.WARNING)));
      assertNull(warns.getFirst().getThrown());
      var text = log.at(Level.WARNING).getFirst();
      assertTrue(text.contains("RejectedExecutionException"), text);
      assertFalse(text.contains("ws-runner-secret"), text);
      assertTrue(log.recordsAt(Level.FINE).stream().anyMatch(r -> r.getThrown() == runnerFailure));
    }

    var authFailure =
        new DashboardSessionStoreException(new java.sql.SQLException("ws-auth-secret", "57P01"));
    when(sessionValidator.redeemSocketTicket("failing-ticket")).thenThrow(authFailure);
    var authSession = mock(Session.class);
    when(authSession.getId()).thenReturn("ws-auth-err");
    when(authSession.getRequestParameterMap())
        .thenReturn(Map.of(DashboardWebSocket.TICKET_PARAMETER, List.of("failing-ticket")));
    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardWebSocket.class)) {
      webSocket.onOpen(authSession);

      var warns = log.recordsAt(Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", log.at(Level.WARNING)));
      assertNull(warns.getFirst().getThrown());
      var text = log.at(Level.WARNING).getFirst();
      assertTrue(text.contains("java.sql.SQLException (SQLState 57P01)"), text);
      assertFalse(text.contains("ws-auth-secret"), text);
      assertTrue(log.recordsAt(Level.FINE).stream().anyMatch(r -> r.getThrown() == authFailure));
    }

    var refreshFailure =
        new DashboardSessionStoreException(new java.sql.SQLException("ws-refresh-secret", "08001"));
    when(sessionValidator.repositoryScope("refresh-secret-token"))
        .thenReturn(TestScopes.readable(false, "acme/allowed"));
    when(sessionValidator.refreshedScope("refresh-secret-token")).thenThrow(refreshFailure);
    var reader =
        new DashboardWebSocket.ScopedReader(
            "refresh-secret-token",
            sessionValidator,
            new WarningRateLimit(Duration.ofSeconds(30), nanos::incrementAndGet));
    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardWebSocket.class)) {
      assertTrue(reader.refresh());

      var warns = log.recordsAt(Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", log.at(Level.WARNING)));
      assertNull(warns.getFirst().getThrown());
      var text = log.at(Level.WARNING).getFirst();
      assertTrue(text.contains("java.sql.SQLException (SQLState 08001)"), text);
      assertFalse(text.contains("ws-refresh-secret"), text);
      assertTrue(log.recordsAt(Level.FINE).stream().anyMatch(r -> r.getThrown() == refreshFailure));
    }
  }

  /** Every line a class logged while {@code body} ran, as the log manager would render it. */
  private static void capturing(Class<?> source, List<String> into, Runnable body) {
    var records = new CopyOnWriteArrayList<LogRecord>();
    var handler =
        new java.util.logging.Handler() {
          @Override
          public void publish(LogRecord logRecord) {
            records.add(logRecord);
          }

          @Override
          public void flush() {
            // Nothing is buffered.
          }

          @Override
          public void close() {
            // Nothing to release.
          }
        };
    var logger = org.jboss.logmanager.LogContext.getLogContext().getLogger(source.getName());
    var previousLevel = logger.getLevel();
    logger.addHandler(handler);
    logger.setLevel(Level.ALL);
    try {
      body.run();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previousLevel);
    }
    records.forEach(
        r ->
            into.add(
                r.getLevel()
                    + " "
                    + (r.getParameters() != null && r.getParameters().length > 0
                        ? String.format(r.getMessage(), r.getParameters())
                        : r.getMessage())));
  }
}
