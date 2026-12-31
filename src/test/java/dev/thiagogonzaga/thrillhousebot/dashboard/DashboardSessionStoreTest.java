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
import static org.mockito.Mockito.*;

import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.jboss.logmanager.LogContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Dashboard sessions and WebSocket tickets kept in the database (#23): a session created by one
 * store instance is found by another on the same database and survives a restart, the database
 * never holds the raw id, ticket or GitHub token, expiry reads as missing, every lookup reads the
 * database so a logout ends access at once, a row that fails to decrypt reads as signed out and
 * stays until it expires, ticket redemption is single-use across racing callers, and the live map
 * only ever holds what a WebSocket handshake tracked. The re-check loop and the live map's guards
 * are tested without a database in {@link DashboardSessionStoreMemoryTest}.
 *
 * <p>The clock starts in 2100 so the real {@link DashboardSessionPurge} bean running in this same
 * test application never sees the test rows as expired: every offset below is relative to it.
 */
@QuarkusTest
class DashboardSessionStoreTest {

  private static final Instant START = Instant.parse("2100-01-01T00:00:00Z");

  @Inject DashboardSessionRepository sessions;
  @Inject DashboardSocketTicketRepository tickets;
  @Inject UserTransaction tx;

  private final AtomicReference<Instant> now = new AtomicReference<>(START);
  private final AtomicLong nanos = new AtomicLong(0);

  /**
   * One key shared by the replicas of a test; a different one is built where rotation is tested.
   */
  private final byte[] key = key();

  /**
   * Runs before each test as well as after it: other tests on the same H2 database (such as {@code
   * DashboardWebSocketHandshakeTest}) can leave session and ticket rows behind, and the purge
   * counts below assume both tables start empty.
   */
  @BeforeEach
  @AfterEach
  void cleanup() throws Exception {
    tx.begin();
    DashboardSessionRow.deleteAll();
    DashboardSocketTicketRow.deleteAll();
    tx.commit();
  }

  /** A store of its own: its own live map and clock, over the shared tables. */
  private DashboardSessionStore store() {
    return new DashboardSessionStore(
        SessionCipher.forKey(key),
        sessions,
        tickets,
        mock(Vertx.class),
        now::get,
        nanos::incrementAndGet,
        Runnable::run);
  }

  /** A store that cannot decrypt what this test's stores wrote, as after a key rotation. */
  private DashboardSessionStore storeWithOtherKey() {
    return new DashboardSessionStore(
        SessionCipher.forKey(key()),
        sessions,
        tickets,
        mock(Vertx.class),
        now::get,
        nanos::incrementAndGet,
        Runnable::run);
  }

  private DashboardSessionStore storeWith(SessionCipher cipher) {
    return new DashboardSessionStore(
        cipher,
        sessions,
        tickets,
        mock(Vertx.class),
        now::get,
        nanos::incrementAndGet,
        Runnable::run);
  }

  private static byte[] key() {
    var key = new byte[SessionCipher.KEY_LENGTH];
    new SecureRandom().nextBytes(key);
    return key;
  }

  /** A throwaway GitHub-shaped token, built at run time so no credential is a source literal. */
  private static String token() {
    var bytes = new byte[20];
    new SecureRandom().nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private String createSession(DashboardSessionStore store) {
    return store.createSession("octocat", token(), "https://a.co", "Octocat");
  }

  private String createSession(DashboardSessionStore store, String accessToken) {
    return store.createSession("octocat", accessToken, "https://a.co", "Octocat");
  }

  private String hash(String value) {
    return DashboardSessionStore.hashOf(value);
  }

  /**
   * A fresh read of a session row: outside a transaction on the test thread, Panache reads go
   * through a session that lives longer than one assertion and would answer from its cache.
   */
  private DashboardSessionRow sessionRow(String sessionHash) {
    return inTransactionReturning(
        () -> (DashboardSessionRow) DashboardSessionRow.findById(sessionHash));
  }

  private DashboardSocketTicketRow ticketRow(String ticketHash) {
    return inTransactionReturning(
        () -> (DashboardSocketTicketRow) DashboardSocketTicketRow.findById(ticketHash));
  }

  private <T> T inTransactionReturning(Supplier<T> action) {
    try {
      tx.begin();
      var result = action.get();
      tx.commit();
      return result;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void aSessionCreatedByOneStoreInstanceIsFoundByAnotherOnTheSameDatabase() {
    var first = store();
    var second = store();

    var sessionId = createSession(first);

    var found = second.findSession(sessionId).orElseThrow();
    assertEquals("octocat", found.login());
    assertEquals("https://a.co", found.avatarUrl());
    assertEquals("Octocat", found.name());
    assertEquals(first.findSession(sessionId).orElseThrow().accessToken(), found.accessToken());
    assertEquals(0, second.liveCount(), "a REST lookup never records an entry");
  }

  @Test
  void aSessionSurvivesANewStoreInstanceAsARestartDoes() {
    var before = store();
    var sessionId = createSession(before);
    var expiresAt = before.findSession(sessionId).orElseThrow().expiresAt();

    var restarted = store();

    assertEquals(expiresAt, restarted.findSession(sessionId).orElseThrow().expiresAt());
  }

  @Test
  void theDatabaseNeverHoldsTheRawSessionIdOrToken() {
    var store = store();
    var sessionId = createSession(store);

    var row = sessionRow(hash(sessionId));
    assertNotNull(row, "the row is keyed by the hash of the id, not the id");
    assertTrue(row.accessToken.startsWith("v1:"));
  }

  @Test
  void theDatabaseNeverHoldsTheRawTicketOrTheSessionIdInsideIt() {
    var store = store();
    var sessionId = createSession(store);
    var ticket = store.issueSocketTicket(sessionId);

    var row = ticketRow(hash(ticket));
    assertNotNull(row);
    assertNotEquals(sessionId, row.sessionId);
    assertTrue(row.sessionId.startsWith("v1:"));
  }

  @Test
  void anExpiredSessionReadsAsMissing() {
    var store = store();
    var sessionId = createSession(store);
    now.set(now.get().plus(DashboardSessionStore.SESSION_TTL).plusMillis(1));

    assertTrue(store.findSession(sessionId).isEmpty());
    assertTrue(store.findSession(sessionId).isEmpty());
  }

  @Test
  void anExpiredSocketTicketIsRefusedAndItsRowIsRemoved() {
    var store = store();
    var sessionId = createSession(store);
    var ticket = store.issueSocketTicket(sessionId);
    now.set(now.get().plus(DashboardSessionStore.SOCKET_TICKET_TTL).plusMillis(1));

    assertTrue(store.redeemSocketTicket(ticket).isEmpty());
    assertNull(ticketRow(hash(ticket)));
  }

  /** A ticket redeemed at exactly its TTL is refused, with no millisecond of grace. */
  @Test
  void aTicketRedeemedAtExactlyItsTtlIsRefused() {
    var store = store();
    var sessionId = createSession(store);
    var ticket = store.issueSocketTicket(sessionId);
    now.set(now.get().plus(DashboardSessionStore.SOCKET_TICKET_TTL));

    assertTrue(store.redeemSocketTicket(ticket).isEmpty());
    assertNull(ticketRow(hash(ticket)), "the expired row is removed by the redeem");
  }

  /**
   * Only a live WebSocket handshake records an entry: tracking answers true, isLive follows, and a
   * row that is not there records nothing.
   */
  @Test
  void trackLiveRecordsALiveEntryAndAMissingRowRecordsNothing() {
    var store = store();
    var sessionId = createSession(store);

    assertTrue(store.trackLive(sessionId));
    assertTrue(store.isLive(sessionId));
    assertEquals(1, store.liveCount());
    assertFalse(store.trackLive("never-created"));
    assertEquals(1, store.liveCount());
  }

  /** Every lookup reads the database (B8): two lookups are two reads, even back to back. */
  @Test
  void theDatabaseIsReadForEveryLookup() {
    var spy = spy(sessions);
    var store =
        new DashboardSessionStore(
            SessionCipher.forKey(key),
            spy,
            tickets,
            mock(Vertx.class),
            now::get,
            nanos::incrementAndGet,
            Runnable::run);
    var sessionId = createSession(store);

    assertTrue(store.findSession(sessionId).isPresent());
    assertTrue(store.findSession(sessionId).isPresent());
    verify(spy, times(2)).find(hash(sessionId));
    assertEquals(0, store.liveCount());
  }

  /** A logout on another replica ends this replica's live entry at its next re-check. */
  @Test
  void aLogoutOnAnotherReplicaStopsThisReplicaLiveEntryAtItsNextRecheck() {
    var first = store();
    var second = store();
    var sessionId = createSession(first);
    assertTrue(second.trackLive(sessionId));
    assertTrue(second.isLive(sessionId));

    first.invalidate(sessionId);

    assertTrue(
        second.isLive(sessionId),
        "the entry stands until the database re-checks it, within one interval");
    second.reconfirm();
    assertFalse(second.isLive(sessionId), "the re-check closed it");
  }

  /** A logout on another replica ends this replica's REST access at once. */
  @Test
  void aLogoutOnAnotherReplicaEndsThisReplicasRestAccessAtOnce() {
    var first = store();
    var second = store();
    var sessionId = createSession(first);
    assertTrue(second.trackLive(sessionId));

    first.invalidate(sessionId);

    assertTrue(second.findSession(sessionId).isEmpty(), "the database is read, not the memory");
    assertFalse(second.isLive(sessionId), "and the read tombstoned the live entry");
  }

  /** An unknown id reaches the bulk delete, which deletes nothing. */
  @Test
  void invalidateOfAnUnknownIdDeletesNothing() {
    var store = store();
    var sessionId = createSession(store);
    assertTrue(store.trackLive(sessionId));

    store.invalidate("never-created");

    assertNotNull(sessionRow(hash(sessionId)), "the live row was untouched");
    assertTrue(store.isLive(sessionId));
    assertEquals(1, store.liveCount());
  }

  @Test
  void anUndecryptableRowReadsAsSignedOutAndItsRowStays() {
    var store = store();
    var sessionId = createSession(store);
    assertNotNull(store.findSession(sessionId).orElse(null));
    var rotated = storeWithOtherKey();
    var logs = new ArrayList<String>();

    capturing(
        DashboardSessionStore.class,
        logs,
        () -> {
          assertTrue(rotated.findSession(sessionId).isEmpty(), "a rotated key reads as no session");
          assertFalse(rotated.trackLive(sessionId), "and records no live entry");
          assertTrue(rotated.findSession(sessionId).isEmpty(), "a second look is the same");
        });

    assertNotNull(sessionRow(hash(sessionId)), "the row is kept until it expires");
    assertEquals(
        1,
        logs.stream().filter(line -> line.startsWith("WARN ")).count(),
        "one warning per interval\n" + String.join("\n", logs));
    assertFalse(logs.getFirst().contains(sessionId), String.join("\n", logs));
    assertFalse(logs.getFirst().contains(hash(sessionId)), String.join("\n", logs));
  }

  @Test
  void aRowWhoseCiphertextWasTamperedWithReadsAsSignedOutAndItsRowStays() {
    var store = store();
    var sessionId = createSession(store);
    tamperWithToken(hash(sessionId), c -> c + "x");

    assertTrue(store.findSession(sessionId).isEmpty());
    assertNotNull(sessionRow(hash(sessionId)), "the purge removes the row, not a failed read");
  }

  /** B3 on the undecryptable path: a tracked entry is tombstoned, and never reopened. */
  @Test
  void aTrackedRowThatStopsDecryptingIsTombstonedAndItsRowStays() {
    var store = store();
    var sessionId = createSession(store);
    assertTrue(store.trackLive(sessionId));
    assertTrue(store.isLive(sessionId));
    tamperWithToken(hash(sessionId), c -> c + "x");

    assertTrue(store.findSession(sessionId).isEmpty());
    assertFalse(store.isLive(sessionId), "the tracked entry is a tombstone now");
    assertNotNull(sessionRow(hash(sessionId)), "the row is kept until it expires");
    store.reconfirm();
    assertFalse(store.isLive(sessionId), "the re-check keeps the tombstone");
  }

  /** A failure the repository already wrapped is passed on unchanged, never wrapped twice. */
  @Test
  void aStoreExceptionFromTheRepositoryIsPassedOnUnchanged() {
    var spy = spy(sessions);
    var store =
        new DashboardSessionStore(
            SessionCipher.forKey(key),
            spy,
            tickets,
            mock(Vertx.class),
            now::get,
            nanos::incrementAndGet,
            Runnable::run);
    var sessionId = createSession(store);
    var storeException =
        new DashboardSessionStoreException(new IllegalStateException("database unavailable"));
    doThrow(storeException).when(spy).find(any(String.class));

    var thrown =
        assertThrows(DashboardSessionStoreException.class, () -> store.findSession(sessionId));
    assertSame(storeException, thrown, "the original exception, not a copy of it");
  }

  @Test
  void aCiphertextCopiedIntoAnotherRowDoesNotDecryptThere() {
    var store = store();
    var first = createSession(store);
    var second = createSession(store);
    var firstRow = sessionRow(hash(first));
    copyToken(hash(second), firstRow.accessToken);

    assertTrue(store.findSession(second).isEmpty(), "the AAD binds the row's own hash");
    assertNotNull(sessionRow(hash(second)));
    assertTrue(store.findSession(first).isPresent(), "its own row still decrypts");
  }

  @Test
  void aTokenStoredInAnotherFormatReadsAsSignedOut() {
    var store = store();
    var sessionId = createSession(store);
    tamperWithToken(hash(sessionId), c -> "plain-" + c);

    assertTrue(store.findSession(sessionId).isEmpty());
    assertNotNull(sessionRow(hash(sessionId)));
  }

  @Test
  void aSocketTicketRedeemsOnceForTheSessionThatRequestedIt() {
    var store = store();
    var sessionId = createSession(store);
    var ticket = store.issueSocketTicket(sessionId);

    assertNotEquals(sessionId, ticket);
    assertEquals(Optional.of(sessionId), store.redeemSocketTicket(ticket));
    assertTrue(store.redeemSocketTicket(ticket).isEmpty());
    assertNull(ticketRow(hash(ticket)));
  }

  /** A ticket whose value cannot be decrypted reads as unissued; the redeem already deleted it. */
  @Test
  void aSocketTicketWhoseSessionIdDoesNotDecryptIsGoneAndItsRowDeletedOnce() {
    var store = store();
    var sessionId = createSession(store);
    var ticket = store.issueSocketTicket(sessionId);
    tamperWithTicketRow(hash(ticket), c -> c + "x");
    var secondTicket = store.issueSocketTicket(sessionId);
    tamperWithTicketRow(hash(secondTicket), c -> c + "x");
    var logs = new ArrayList<String>();

    capturing(
        DashboardSessionStore.class,
        logs,
        () -> {
          assertTrue(store.redeemSocketTicket(ticket).isEmpty());
          assertTrue(
              store.redeemSocketTicket(secondTicket).isEmpty(),
              "a second unreadable ticket within the interval logs nothing new");
        });

    assertNull(ticketRow(hash(ticket)));
    assertNull(ticketRow(hash(secondTicket)), "each redeem deleted its own row");
    assertEquals(
        1, logs.stream().filter(line -> line.startsWith("WARN ")).count(), String.join("\n", logs));
  }

  @Test
  void aTicketRedeemedOnAnotherInstanceIsSpentForThisOne() {
    var first = store();
    var second = store();
    var sessionId = createSession(first);
    var ticket = first.issueSocketTicket(sessionId);

    assertEquals(Optional.of(sessionId), second.redeemSocketTicket(ticket));
    assertTrue(first.redeemSocketTicket(ticket).isEmpty());
  }

  /**
   * Two sockets presenting the same ticket at once — on one replica or across two — cannot both get
   * the session: only the caller whose delete removed the row wins.
   */
  @Test
  void racingRedemptionsOfOneTicketHaveExactlyOneWinner() throws Exception {
    var store = store();
    var sessionId = createSession(store);
    var winners = new ArrayList<Integer>();
    var error = new AtomicReference<Throwable>();
    var rounds = 5;
    var pool = Executors.newFixedThreadPool(2);
    try {
      for (var round = 0; round < rounds; round++) {
        var ticket = store.issueSocketTicket(sessionId);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(2);
        List.of(1, 2)
            .forEach(
                index ->
                    pool.submit(
                        () -> {
                          try {
                            start.await();
                            if (store.redeemSocketTicket(ticket).isPresent()) {
                              synchronized (winners) {
                                winners.add(index);
                              }
                            }
                          } catch (Throwable t) {
                            error.compareAndSet(null, t);
                          } finally {
                            done.countDown();
                          }
                        }));
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS));
      }
    } finally {
      pool.shutdown();
      assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
    }
    assertNull(error.get());
    assertEquals(rounds, winners.size(), "one winner per ticket, every round");
  }

  @Test
  void aBlankOrUnknownOrOversizedTicketIsRefusedWithoutTouchingTheDatabase() {
    var spy = spy(tickets);
    var store =
        new DashboardSessionStore(
            SessionCipher.forKey(key),
            sessions,
            spy,
            mock(Vertx.class),
            now::get,
            nanos::incrementAndGet,
            Runnable::run);

    assertTrue(store.redeemSocketTicket(null).isEmpty());
    assertTrue(store.redeemSocketTicket(" ").isEmpty());
    assertTrue(
        store.redeemSocketTicket("x".repeat(DashboardSessionStore.MAX_TOKEN_LENGTH + 1)).isEmpty());
    verify(spy, never()).redeem(any(), any());
    // An unknown but well-formed ticket is refused after one database look.
    assertTrue(store.redeemSocketTicket("unknown-ticket").isEmpty());
    verify(spy, times(1)).redeem(any(), any());
  }

  @Test
  void anUnknownOversizedOrNullSessionIdIsRefusedWithoutTouchingTheDatabase() {
    var spy = spy(sessions);
    var store =
        new DashboardSessionStore(
            SessionCipher.forKey(key),
            spy,
            tickets,
            mock(Vertx.class),
            now::get,
            nanos::incrementAndGet,
            Runnable::run);

    assertTrue(store.findSession(null).isEmpty());
    assertTrue(store.findSession("   ").isEmpty());
    assertTrue(store.findSession("x".repeat(DashboardSessionStore.MAX_TOKEN_LENGTH + 1)).isEmpty());
    verify(spy, never()).find(any());
  }

  /** The no-key warning is logged once, however many lookups follow. */
  @Test
  void theNoKeyWarningIsLoggedOncePerStore() {
    var spy = spy(sessions);
    var store =
        new DashboardSessionStore(
            new SessionCipher(Optional.empty()),
            spy,
            tickets,
            mock(Vertx.class),
            now::get,
            nanos::incrementAndGet,
            Runnable::run);
    var logs = new ArrayList<String>();

    capturing(
        DashboardSessionStore.class,
        logs,
        () -> {
          assertTrue(store.findSession("anything").isEmpty());
          assertTrue(store.findSession("anything").isEmpty());
          assertTrue(store.findSession("anything").isEmpty());
        });

    verify(spy, never()).find(any());
    assertEquals(
        1,
        logs.stream().filter(line -> line.startsWith("WARN ")).count(),
        "three lookups, one warning\n" + String.join("\n", logs));
  }

  @Test
  void aDatabaseFailureIsNeverReadAsASession() {
    var spy = spy(sessions);
    var store =
        new DashboardSessionStore(
            SessionCipher.forKey(key),
            spy,
            tickets,
            mock(Vertx.class),
            now::get,
            nanos::incrementAndGet,
            Runnable::run);
    var sessionId = createSession(store);
    doThrow(new IllegalStateException("database unavailable")).when(spy).find(any(String.class));

    assertThrows(DashboardSessionStoreException.class, () -> store.findSession(sessionId));
  }

  @Test
  void aStoreWithoutAKeyAnswersNoSessionAndStoresNone() {
    var spy = spy(sessions);
    var store =
        new DashboardSessionStore(
            new SessionCipher(Optional.empty()),
            spy,
            tickets,
            mock(Vertx.class),
            now::get,
            nanos::incrementAndGet,
            Runnable::run);

    var token = token();
    assertThrows(
        DashboardSessionStoreException.class,
        () -> store.createSession("octocat", token, null, null));
    assertTrue(store.findSession("anything").isEmpty());
    assertTrue(store.redeemSocketTicket("ticket").isEmpty());
    verify(spy, never()).find(any());
    verify(spy, never()).store(any(), any(), any(), any(), any(), any(), any());
  }

  /**
   * A cipher that cannot even build its AES-GCM machinery is an environment failure: the store
   * answers an error, never "session gone", and the row stays.
   */
  @Test
  void aCipherEnvironmentFailureIsAnErrorAndTheRowStays() {
    var store = store();
    var sessionId = createSession(store);
    var broken = mock(SessionCipher.class);
    when(broken.hasKey()).thenReturn(true);
    when(broken.decrypt(any(), any()))
        .thenThrow(new IllegalStateException("AES-GCM is not available"));
    var brokenStore = storeWith(broken);

    assertThrows(DashboardSessionStoreException.class, () -> brokenStore.findSession(sessionId));
    assertNotNull(sessionRow(hash(sessionId)), "the row stays");

    var ticket = store.issueSocketTicket(sessionId);
    assertThrows(
        DashboardSessionStoreException.class, () -> brokenStore.redeemSocketTicket(ticket));
  }

  /** B4: the token column holds 300 characters, once the encryption's overhead is added. */
  @Test
  void aLongTokenRoundTrips() {
    var store = store();
    var accessToken = token();
    accessToken = accessToken + "x".repeat(300 - accessToken.length());

    var sessionId = createSession(store, accessToken);

    assertEquals(accessToken, store.findSession(sessionId).orElseThrow().accessToken());
  }

  /** A value that does not fit its column is replaced rather than failing the login. */
  @Test
  void aDisplayNameOrAvatarUrlPastItsColumnIsReplaced() {
    var store = store();

    var sessionId =
        store.createSession("octocat", token(), "https://a.co/" + "x".repeat(600), "N".repeat(300));

    var found = store.findSession(sessionId).orElseThrow();
    assertEquals("octocat", found.name(), "a name past 255 characters falls back to the login");
    assertEquals("", found.avatarUrl(), "an avatar URL past 512 characters is dropped");
  }

  /** A null or blank name or avatar URL is replaced on the real store, as the columns demand. */
  @Test
  void aNullAvatarUrlAndANullOrBlankNameFallBack() {
    var store = store();

    var nullName = store.createSession("octocat", token(), null, null);

    var found = store.findSession(nullName).orElseThrow();
    assertEquals("", found.avatarUrl(), "a null avatar URL is stored as empty");
    assertEquals("octocat", found.name(), "a null name falls back to the login");

    var blankName = store.createSession("octocat", token(), null, "   ");
    assertEquals(
        "octocat",
        store.findSession(blankName).orElseThrow().name(),
        "a blank name falls back too");
  }

  @Test
  void thePurgeDeletesExpiredRowsOfBothTablesAndKeepsLiveOnes() {
    var store = store();
    var live = createSession(store);
    var expired = createSession(store);
    var liveTicket = store.issueSocketTicket(live);
    var expiredTicket = store.issueSocketTicket(expired);
    expireRow(hash(expired), START.minusSeconds(60));
    expireTicketRow(hash(expiredTicket), START.minusSeconds(60));

    var purge =
        new DashboardSessionPurge(sessions, tickets, mock(Vertx.class), now::get, Runnable::run);
    assertEquals(2, purge.purge());

    assertNull(sessionRow(hash(expired)));
    assertNull(ticketRow(hash(expiredTicket)));
    assertNotNull(sessionRow(hash(live)));
    assertNotNull(ticketRow(hash(liveTicket)));
    assertEquals(0, purge.purge());
  }

  @Test
  void thePurgeReChecksExpirySoARowThatBecameLiveIsKept() {
    var store = store();
    var sessionId = createSession(store);
    expireRow(hash(sessionId), START.minusSeconds(60));

    var purge = DashboardSessionRepository.EXPIRED;
    var selected = new ArrayList<String>();
    inTransaction(() -> selected.addAll(purge.expired(sessions.getEntityManager(), START, 10)));
    assertEquals(List.of(hash(sessionId)), selected);
    // The row became live again between the select and the delete.
    expireRow(hash(sessionId), START.plusSeconds(600));

    var deleted = new AtomicInteger(-1);
    inTransaction(() -> deleted.set(purge.delete(sessions.getEntityManager(), selected, START)));
    assertEquals(0, deleted.get());
    assertNotNull(sessionRow(hash(sessionId)));
  }

  @Test
  void thePurgeDeletesOldestFirstWithinItsLimit() {
    var store = store();
    var first = createSession(store);
    var second = createSession(store);
    var third = createSession(store);
    expireRow(hash(first), START.minusSeconds(90));
    expireRow(hash(second), START.minusSeconds(60));
    expireRow(hash(third), START.minusSeconds(30));

    assertEquals(2, sessions.purgeExpired(START, 2));

    assertNull(sessionRow(hash(first)));
    assertNull(sessionRow(hash(second)));
    assertNotNull(sessionRow(hash(third)));
  }

  /**
   * The re-check query answers what is still live, server-side bounded: an empty input sends no
   * query, an oversized input is refused with no hash named, expired rows are skipped, and the
   * answer is exactly the hash-to-expiry pairs of the live rows.
   */
  @Test
  void liveExpiriesAnswersTheLiveRowsWithinItsBounds() {
    var store = store();
    var live = createSession(store);
    var expired = createSession(store);
    expireRow(hash(expired), START.minusSeconds(60));

    assertSame(
        Map.of(),
        sessions.liveExpiries(List.of(), START),
        "the empty input is the Map.of() itself");

    var oversized = new ArrayList<String>();
    for (var i = 0; i < DashboardSessionRepository.MAX_LIVE_HASHES + 1; i++) {
      oversized.add(hash("session-" + i));
    }
    var tooMany =
        assertThrows(IllegalArgumentException.class, () -> sessions.liveExpiries(oversized, START));
    assertFalse(tooMany.getMessage().contains(oversized.getFirst()), tooMany.getMessage());
    assertFalse(tooMany.getMessage().contains(oversized.getLast()), tooMany.getMessage());

    // Exactly the cap, with one live hash among the padding, is not refused.
    var atTheCap = new ArrayList<String>();
    for (var i = 0; i < DashboardSessionRepository.MAX_LIVE_HASHES - 1; i++) {
      atTheCap.add(hash("pad-" + i));
    }
    atTheCap.add(hash(live));
    var answer = sessions.liveExpiries(atTheCap, START);
    assertEquals(Map.of(hash(live), store.findSession(live).orElseThrow().expiresAt()), answer);

    var pair = sessions.liveExpiries(List.of(hash(live), hash(expired)), START);
    assertEquals(Map.of(hash(live), store.findSession(live).orElseThrow().expiresAt()), pair);
  }

  /** Moves a session row's expiry, as time or another replica would. */
  private void expireRow(String sessionHash, Instant expiresAt) {
    inTransaction(
        () -> {
          var row = (DashboardSessionRow) DashboardSessionRow.findById(sessionHash);
          row.expiresAt = expiresAt;
        });
  }

  private void expireTicketRow(String ticketHash, Instant expiresAt) {
    inTransaction(
        () -> {
          var row = (DashboardSocketTicketRow) DashboardSocketTicketRow.findById(ticketHash);
          row.expiresAt = expiresAt;
        });
  }

  private void tamperWithTicketRow(String ticketHash, UnaryOperator<String> change) {
    inTransaction(
        () -> {
          var row = (DashboardSocketTicketRow) DashboardSocketTicketRow.findById(ticketHash);
          row.sessionId = change.apply(row.sessionId);
        });
  }

  private void tamperWithToken(String sessionHash, UnaryOperator<String> change) {
    inTransaction(
        () -> {
          var row = (DashboardSessionRow) DashboardSessionRow.findById(sessionHash);
          row.accessToken = change.apply(row.accessToken);
        });
  }

  private void copyToken(String sessionHash, String accessToken) {
    inTransaction(
        () -> {
          var row = (DashboardSessionRow) DashboardSessionRow.findById(sessionHash);
          row.accessToken = accessToken;
        });
  }

  private void inTransaction(Runnable action) {
    try {
      tx.begin();
      action.run();
      tx.commit();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** Every line a class logged while {@code body} ran, as the log manager would render it. */
  private static void capturing(Class<?> source, List<String> into, Runnable body) {
    var records = new CopyOnWriteArrayList<LogRecord>();
    var handler =
        new Handler() {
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
    var logger = LogContext.getLogContext().getLogger(source.getName());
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
