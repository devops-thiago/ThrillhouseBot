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
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

/**
 * The memory side of the dashboard session store (#23): only a live handshake records an entry, the
 * per-event check never touches the database, the 5 s re-check keeps entries honest and closes them
 * when the row goes, a round past its deadline is interrupted, and an invalidate leaves a tombstone
 * no later read can reopen. The repository is a mock; the database behavior lives in {@link
 * DashboardSessionStoreTest}.
 */
class DashboardSessionStoreMemoryTest {

  private static final Instant START = Instant.parse("2026-06-09T12:00:00Z");

  /** One second in nanos, the unit of the fake monotonic clock's steps in these tests. */
  private static final long SECOND = 1_000_000_000L;

  private final AtomicReference<Instant> now = new AtomicReference<>(START);
  private final AtomicLong nanos = new AtomicLong(SECOND);

  private DashboardSessionRepository sessions;
  private DashboardSocketTicketRepository tickets;
  private SessionCipher cipher;

  /** Every {@link #threadExecutor} of the running test. */
  private final List<ExecutorService> executors = new ArrayList<>();

  /**
   * Stops the workers of the test and waits for them. A round this interrupts still logs its
   * failure, and every test here captures the same logger, so a worker that outlived its test would
   * log into a later test's capture (#1822).
   */
  @AfterEach
  void stopWorkers() throws InterruptedException {
    executors.forEach(ExecutorService::shutdownNow);
    for (var executor : executors) {
      assertTrue(
          executor.awaitTermination(10, TimeUnit.SECONDS),
          "a worker of this test still runs 10 s after its interrupt, so it could log into a later"
              + " test's capture");
    }
  }

  private void setUpStore() {
    sessions = mock(DashboardSessionRepository.class);
    tickets = mock(DashboardSocketTicketRepository.class);
    cipher = SessionCipher.forKey(key());
  }

  private DashboardSessionStore store(java.util.concurrent.Executor executor) {
    return new DashboardSessionStore(
        cipher, sessions, tickets, mock(Vertx.class), now::get, nanos::get, executor);
  }

  private DashboardSessionStore store() {
    return store(Runnable::run);
  }

  private static byte[] key() {
    var key = new byte[SessionCipher.KEY_LENGTH];
    new java.security.SecureRandom().nextBytes(key);
    return key;
  }

  /** A live row in the mocked database, with a token the cipher can read back. */
  private DashboardSessionRow liveRow(String sessionHash, Instant expiresAt) {
    var row = new DashboardSessionRow();
    row.sessionHash = sessionHash;
    row.login = "octocat";
    row.accessToken = cipher.encrypt(sessionHash, "gho_" + java.util.UUID.randomUUID());
    row.avatarUrl = "";
    row.displayName = "Octocat";
    row.createdAt = now.get();
    row.expiresAt = expiresAt;
    return row;
  }

  private String hashOf(String id) {
    return DashboardSessionStore.hashOf(id);
  }

  /** The store finds this id until the test changes the answer. */
  private void theRowExists(String sessionId) {
    theRowExists(sessionId, now.get().plus(DashboardSessionStore.SESSION_TTL));
  }

  private void theRowExists(String sessionId, Instant expiresAt) {
    var hash = hashOf(sessionId);
    when(sessions.find(hash)).thenAnswer(inv -> liveRow(hash, expiresAt));
  }

  /** Every confirmed candidate stays confirmed. */
  private void everyCandidateIsConfirmed() {
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenAnswer(
            inv -> {
              var m = new HashMap<String, Instant>();
              for (var hash : (Collection<String>) inv.getArgument(0)) {
                m.put(hash, now.get().plus(DashboardSessionStore.SESSION_TTL));
              }
              return m;
            });
  }

  /** Every candidate reads as gone from the database. */
  private void everyCandidateIsGone() {
    when(sessions.liveExpiries(anyCollection(), any())).thenReturn(Map.of());
  }

  // ---------------------------------------------------------------- isLive

  @Test
  void isLiveRefusesNullBlankOversizedAndUnknownIds() {
    setUpStore();
    var store = store();

    assertFalse(store.isLive(null));
    assertFalse(store.isLive("   "));
    assertFalse(store.isLive("x".repeat(DashboardSessionStore.MAX_TOKEN_LENGTH + 1)));
    assertFalse(store.isLive("never-tracked"));
    assertEquals(0, store.liveCount());
  }

  @Test
  void aFreshTrackedEntryIsLive() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);

    assertTrue(store.trackLive(id));
    assertTrue(store.isLive(id));
    assertEquals(1, store.liveCount());
    // A second handshake for the same session keeps one entry, confirmed at the newer read.
    nanos.set(100 * SECOND);
    assertTrue(store.trackLive(id));
    assertEquals(1, store.liveCount());
    nanos.set(129 * SECOND);
    assertTrue(store.isLive(id), "confirmed at 100 s, not at the first track");
    nanos.set(130 * SECOND);
    assertFalse(store.isLive(id));
  }

  @Test
  void aTombstonedEntryIsNotLive() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));

    store.invalidate(id);

    assertFalse(store.isLive(id), "a tombstone never lets a session back in");
    assertEquals(1, store.liveCount(), "the tombstone stays until the sweep");
  }

  @Test
  void anExpiredEntryIsNotLive() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    now.set(now.get().plus(DashboardSessionStore.SESSION_TTL).plusSeconds(1));

    assertFalse(store.isLive(id));
  }

  @Test
  void anEntryIsLiveTwentyNineSecondsAfterItsLastConfirmationButNotThirty() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));

    nanos.set(SECOND + 29 * SECOND);
    assertTrue(store.isLive(id), "29 s after the track is still live");
    nanos.set(SECOND + 30 * SECOND);
    assertFalse(store.isLive(id), "30 s without a confirmation stops the events");
  }

  // ------------------------------------------------- trackLive and findSession

  @Test
  void trackLiveOnAMissingRowIsFalseAndRecordsNothing() {
    setUpStore();
    var store = store();

    assertFalse(store.trackLive("unknown"));
    assertEquals(0, store.liveCount());
  }

  @Test
  void trackLiveRefusesNullBlankOversizedAndMissingKeyWithoutTouchingTheDatabase() {
    setUpStore();
    var store = store();

    assertFalse(store.trackLive(null));
    assertFalse(store.trackLive("   "));
    assertFalse(store.trackLive("x".repeat(DashboardSessionStore.MAX_TOKEN_LENGTH + 1)));
    assertEquals(0, store.liveCount());

    cipher = new SessionCipher(java.util.Optional.empty());
    var keylessStore = store();
    assertFalse(keylessStore.trackLive("valid-session-id"));
    assertEquals(0, keylessStore.liveCount());

    verify(sessions, never()).find(any());
  }

  @Test
  void findSessionNeverCreatesAnEntry() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);

    assertTrue(store.findSession(id).isPresent());
    assertTrue(store.findSession(id).isPresent());
    assertEquals(0, store.liveCount(), "REST and keepalive lookups never record an entry");
    assertTrue(store.findSession("never-created").isEmpty());
    assertEquals(0, store.liveCount());
  }

  @Test
  void findSessionRefreshesAnEntryForwardAndNeverBackwards() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    nanos.set(100 * SECOND);
    assertTrue(store.findSession(id).isPresent(), "the read at 100 s refreshes the entry");

    nanos.set(50 * SECOND);
    assertTrue(store.findSession(id).isPresent(), "an older read cannot move it backwards");

    nanos.set(129 * SECOND);
    assertTrue(store.isLive(id), "the entry stands at its newest confirmation (100 s)");
    nanos.set(130 * SECOND);
    assertFalse(store.isLive(id), "30 s past that newest confirmation it stops");
  }

  @Test
  void aRowDeletedBehindTheStoreReadsAsGoneAndTombstonesTheEntry() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    when(sessions.find(hashOf(id))).thenReturn(null);

    assertTrue(store.findSession(id).isEmpty());
    assertFalse(store.isLive(id), "the entry is a tombstone now");
  }

  @Test
  void findSessionOnATombstonedIdLeavesItTombstoned() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    store.invalidate(id);
    // The row came back (as no deleted row ever does; the guard is pinned anyway).
    theRowExists(id);

    assertTrue(store.findSession(id).isPresent(), "the row is there, so the read answers it");
    assertFalse(store.isLive(id), "a closed session never reopens");
    assertFalse(
        store.trackLive(id),
        "a read that finds the row cannot reopen it either: the compute keeps the tombstone");
  }

  // ---------------------------------------------------------------- reconfirm

  @Test
  void reconfirmWithNoCandidatesSendsNoQuery() {
    setUpStore();
    var store = store();

    store.reconfirm();

    verify(sessions, never()).liveExpiries(anyCollection(), any());
  }

  @Test
  void reconfirmLeavesOutTombstonedAndExpiredEntries() {
    setUpStore();
    var store = store();
    var live = "session-live";
    var tombstoned = "session-tombstoned";
    var expired = "session-expired";
    theRowExists(live);
    theRowExists(tombstoned);
    assertTrue(store.trackLive(live));
    assertTrue(store.trackLive(tombstoned));
    store.invalidate(tombstoned);
    theRowExists(expired, START.plusSeconds(60));
    assertTrue(store.trackLive(expired));
    now.set(START.plusSeconds(61));

    var queried = new ArrayList<List<String>>();
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenAnswer(
            inv -> {
              queried.add(List.copyOf(inv.getArgument(0)));
              return Map.of();
            });

    store.reconfirm();

    assertEquals(List.of(List.of(hashOf(live))), queried);
    assertFalse(store.isLive(live), "the stub answered nothing, so the entry is closed");
  }

  @Test
  void aConfirmedCandidateStaysLivePastThirtySeconds() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    nanos.set(100 * SECOND);
    assertFalse(store.isLive(id), "past the staleness limit before the re-check");
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenReturn(Map.of(hashOf(id), now.get().plus(DashboardSessionStore.SESSION_TTL)));

    store.reconfirm();

    assertTrue(store.isLive(id), "the re-check confirmed it at 100 s");
    nanos.set(129 * SECOND);
    assertTrue(store.isLive(id));
    nanos.set(130 * SECOND);
    assertFalse(store.isLive(id), "the next confirmation is due 30 s later");
  }

  @Test
  void aCandidateTheQueryDoesNotAnswerBecomesATombstone() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    everyCandidateIsGone();

    store.reconfirm();

    assertFalse(store.isLive(id), "the row is gone on the database, so the entry is closed");
    assertEquals(1, store.liveCount(), "the tombstone waits for the sweep");
  }

  @Test
  void moreThanFiveHundredCandidatesRunInTwoChunks() {
    setUpStore();
    var store = store();
    for (var i = 0; i < DashboardSessionStore.RECONFIRM_BATCH + 1; i++) {
      var id = "session-" + i;
      theRowExists(id);
      assertTrue(store.trackLive(id));
    }
    var chunkSizes = new ArrayList<Integer>();
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenAnswer(
            inv -> {
              chunkSizes.add(((Collection<?>) inv.getArgument(0)).size());
              return Map.of();
            });

    store.reconfirm();

    assertEquals(
        List.of(DashboardSessionStore.RECONFIRM_BATCH, 1), chunkSizes, "500 and the remainder");
  }

  @Test
  void moreThanTenThousandCandidatesAreCutWithOneWarning() {
    setUpStore();
    var store = store();
    var total =
        DashboardSessionStore.MAX_RECONFIRM_BATCHES * DashboardSessionStore.RECONFIRM_BATCH + 1;
    for (var i = 0; i < total; i++) {
      var id = "session-" + i;
      theRowExists(id);
      assertTrue(store.trackLive(id));
    }
    var chunkSizes = new ArrayList<Integer>();
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenAnswer(
            inv -> {
              chunkSizes.add(((Collection<?>) inv.getArgument(0)).size());
              var confirmed = new HashMap<String, Instant>();
              for (var hash : (Collection<String>) inv.getArgument(0)) {
                confirmed.put(hash, now.get().plus(DashboardSessionStore.SESSION_TTL));
              }
              return confirmed;
            });
    var logs = new ArrayList<String>();

    capturing(
        DashboardSessionStore.class,
        logs,
        () -> {
          store.reconfirm();
          store.reconfirm();
        });

    assertEquals(
        2 * DashboardSessionStore.MAX_RECONFIRM_BATCHES,
        chunkSizes.size(),
        "20 queries of 500, per round");
    assertEquals(
        2 * DashboardSessionStore.MAX_RECONFIRM_BATCHES * DashboardSessionStore.RECONFIRM_BATCH,
        chunkSizes.stream().mapToInt(Integer::intValue).sum(),
        "only 10,000 are queried per round; the rest age out");
    assertEquals(
        1,
        logs.stream().filter(line -> line.startsWith("WARN ")).count(),
        "the second round within the interval logs nothing new\n" + String.join("\n", logs));
    assertTrue(logs.getFirst().contains(String.valueOf(total)), String.join("\n", logs));
  }

  @Test
  void aFailedReconfirmChangesNothingLogsOnceAndStillSweeps() {
    setUpStore();
    var store = store();
    var fresh = "session-fresh";
    var staleTombstone = "session-stale-tombstone";
    theRowExists(staleTombstone);
    assertTrue(store.trackLive(staleTombstone));
    store.invalidate(staleTombstone);
    nanos.set(SECOND + DashboardSessionStore.TOMBSTONE_TTL.plusSeconds(60).toNanos());
    theRowExists(fresh);
    assertTrue(store.trackLive(fresh));
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenThrow(new jakarta.persistence.QueryTimeoutException("the read timed out"));
    var logs = new ArrayList<String>();

    capturing(
        DashboardSessionStore.class,
        logs,
        () -> {
          store.reconfirm();
          store.reconfirm();
        });

    assertTrue(store.isLive(fresh), "the entry is unchanged within the staleness limit");
    assertEquals(1, store.liveCount(), "the old tombstone was swept anyway");
    nanos.set(nanos.get() + 30 * SECOND);
    assertFalse(store.isLive(fresh), "30 s past the last confirmation it stops");
    assertEquals(
        1,
        logs.stream().filter(line -> line.startsWith("WARN ")).count(),
        "the second failure within 30 s logs nothing\n" + String.join("\n", logs));
  }

  @Test
  void aFailureAfterStopIsLoggedAtDebugOnly() {
    setUpStore();
    var store = store(Runnable::run);
    theRowExists("session-1");
    assertTrue(store.trackLive("session-1"));
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenThrow(new IllegalStateException("database unavailable"));
    store.onStop(new ShutdownEvent());
    var logs = new ArrayList<String>();

    capturing(DashboardSessionStore.class, logs, store::reconfirm);

    assertTrue(logs.stream().noneMatch(line -> line.startsWith("WARN ")), String.join("\n", logs));
    assertTrue(logs.stream().anyMatch(line -> line.startsWith("DEBUG ")), String.join("\n", logs));
  }

  /** B3 on the reconfirm path: an invalidate inside the round is never undone by its own answer. */
  @Test
  void anInvalidateDuringTheQueryIsNotUndoneByTheRound() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenAnswer(
            inv -> {
              store.invalidate(id);
              return Map.of(hashOf(id), now.get().plus(DashboardSessionStore.SESSION_TTL));
            });

    store.reconfirm();

    assertFalse(store.isLive(id), "the tombstone written mid-round stands");
    assertEquals(1, store.liveCount(), "the tombstone is still there");
    theRowExists(id);
    assertFalse(
        store.trackLive(id), "a tombstone never reopens, not even on a read that finds the row");
    assertFalse(store.isLive(id));
  }

  /**
   * An undecryptable ticket is deleted by the redeem alone: the store makes no other call on the
   * ticket repository, so any extra delete it grew back would show up as an interaction.
   */
  @Test
  void anUndecryptableTicketIsTouchedByTheRedeemAlone() {
    setUpStore();
    when(tickets.redeem(any(), any()))
        .thenReturn(
            new DashboardSocketTicketRepository.Redemption(
                "v1:" + java.util.Base64.getEncoder().encodeToString(new byte[32])));

    assertTrue(store().redeemSocketTicket("ticket-1").isEmpty());

    verify(tickets, times(1)).redeem(any(), any());
    verifyNoMoreInteractions(tickets);
  }

  // ---------------------------------------------------------------- sweep

  @Test
  void theSweepKeepsFreshEntriesAndYoungTombstonesAndDropsTheRest() {
    setUpStore();
    var store = store();
    var fresh = "session-fresh";
    var youngTombstone = "session-young";
    var oldTombstone = "session-old";
    var expiredOpen = "session-expired";
    theRowExists(fresh);
    theRowExists(youngTombstone);
    theRowExists(oldTombstone);
    assertTrue(store.trackLive(oldTombstone));
    store.invalidate(oldTombstone);
    nanos.set(SECOND + DashboardSessionStore.TOMBSTONE_TTL.plusSeconds(1).toNanos());
    theRowExists(expiredOpen, START.plusSeconds(60));
    assertTrue(store.trackLive(fresh));
    assertTrue(store.trackLive(youngTombstone));
    store.invalidate(youngTombstone);
    assertTrue(store.trackLive(expiredOpen));
    now.set(START.plusSeconds(61));
    everyCandidateIsConfirmed();

    store.reconfirm();

    assertEquals(2, store.liveCount(), "the fresh entry and the young tombstone stay");
    assertTrue(store.isLive(fresh));
    assertFalse(store.isLive(youngTombstone));
    assertFalse(store.isLive(expiredOpen), "its expired entry was swept");
  }

  // ---------------------------------------------------------------- invalidate (B3)

  @Test
  void anInvalidateRacingATrackLiveOrAFindSessionLeavesTheTombstoneStanding() {
    setUpStore();
    var store = store();
    var id = "session-1";
    var hash = hashOf(id);
    when(sessions.deleteByHash(hash)).thenReturn(true);
    // The invalidate fires on the find of both a trackLive and a findSession, so the race is
    // exercised twice: the compute that runs after the mid-read tombstone must keep it closed.
    when(sessions.find(hash))
        .thenAnswer(
            inv -> {
              store.invalidate(id);
              return liveRow(hash, now.get().plus(DashboardSessionStore.SESSION_TTL));
            });

    assertFalse(
        store.trackLive(id), "the compute kept the tombstone the invalidate wrote mid-read");
    assertFalse(store.isLive(id), "the tombstone stands");

    assertTrue(store.findSession(id).isPresent(), "the row is still in the database");
    assertFalse(store.isLive(id), "and the same for a findSession in flight");
    assertFalse(store.trackLive(id), "and for a trackLive whose read raced a second invalidate");
  }

  /**
   * A failed delete marks the open entry unconfirmed and propagates: {@code isLive} answers false
   * at once, the socket stays counted, and the next re-check re-opens the entry when the row
   * survived.
   */
  @Test
  void anInvalidateWhoseDeleteFailsMarksTheEntryUnconfirmedAndPropagates() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    when(sessions.deleteByHash(hashOf(id))).thenThrow(new IllegalStateException("db down"));

    assertThrows(DashboardSessionStoreException.class, () -> store.invalidate(id));
    assertFalse(store.isLive(id), "the entry is unconfirmed, so no event is delivered");
    assertEquals(1, store.liveCount(), "the entry is marked, not removed");

    // A stub that throws cannot be re-stubbed through when(): the call would throw again.
    doReturn(true).when(sessions).deleteByHash(hashOf(id));
    everyCandidateIsConfirmed();
    store.reconfirm();
    assertTrue(store.isLive(id), "the re-check found the row, so the entry is live again");
  }

  /** A tombstone a previous invalidate wrote stays when a later invalidate's delete throws. */
  @Test
  void aFailedDeleteKeepsAnExistingTombstone() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    store.invalidate(id);
    when(sessions.deleteByHash(hashOf(id))).thenThrow(new IllegalStateException("db down"));

    assertThrows(DashboardSessionStoreException.class, () -> store.invalidate(id));

    assertFalse(store.isLive(id), "still a tombstone");
    assertEquals(1, store.liveCount(), "the tombstone was not re-opened");

    // The row is there, but a read cannot reopen the tombstone, and the re-check cannot either:
    // the catch marks open entries unconfirmed without touching a tombstone.
    theRowExists(id);
    assertFalse(store.trackLive(id), "a read that finds the row keeps the tombstone closed");
    everyCandidateIsConfirmed();
    store.reconfirm();
    assertFalse(store.isLive(id), "the re-check keeps the tombstone closed");
    assertEquals(1, store.liveCount(), "and the tombstone is not swept away by the round");
  }

  @Test
  void anInvalidateOfATrackedIdWhoseRowIsAlreadyGoneTombstones() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    when(sessions.deleteByHash(hashOf(id))).thenReturn(false);

    store.invalidate(id);

    assertFalse(store.isLive(id));
    assertEquals(1, store.liveCount(), "a tombstone, not a removal");
  }

  @Test
  void invalidateIgnoresNullBlankAndOversizedIdsWithoutTouchingTheDatabase() {
    setUpStore();
    var store = store();

    store.invalidate(null);
    store.invalidate("   ");
    store.invalidate("x".repeat(DashboardSessionStore.MAX_TOKEN_LENGTH + 1));

    verify(sessions, never()).deleteByHash(any());
    assertEquals(0, store.liveCount());
  }

  @Test
  void invalidateOfAnUnknownIdRecordsNothing() {
    setUpStore();
    var store = store();

    store.invalidate("never-tracked");

    verify(sessions).deleteByHash(hashOf("never-tracked"));
    assertEquals(0, store.liveCount());
  }

  // ---------------------------------------------------------------- endRejected (E2)

  /** A failure the delete throws; its message must never reach the WARN. */
  private static DashboardSessionStoreException deleteFailure() {
    return new DashboardSessionStoreException(new IllegalStateException("db down: secret detail"));
  }

  /**
   * A rejected token whose row cannot be deleted: no throw, and the entry becomes a tombstone that
   * neither the re-check nor a later handshake reopens, though the row is still there.
   */
  @Test
  void endRejectedWhoseDeleteFailsDoesNotThrowAndTombstonesTheEntry() {
    setUpStore();
    var store = store();
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    assertTrue(store.isLive(id));
    when(sessions.deleteByHash(hashOf(id))).thenThrow(deleteFailure());

    assertDoesNotThrow(() -> store.endRejected(id));
    assertFalse(store.isLive(id), "the other sockets of the session stop receiving at once");

    everyCandidateIsConfirmed();
    store.reconfirm();
    assertFalse(store.isLive(id), "the re-check does not reopen it, though the row survived");

    theRowExists(id);
    assertFalse(store.trackLive(id), "nor does a handshake that finds the row");
    assertEquals(1, store.liveCount(), "one tombstone, swept like any other");
  }

  /**
   * Two failing calls log one WARN, with neither the session id nor the exception's message and no
   * throwable; each failure goes to DEBUG with the exception itself.
   */
  @Test
  void endRejectedFailuresLogOneWarnWithoutDetailAndTheThrowableAtDebug() {
    setUpStore();
    var store = store();
    var id = "session-id-never-logged";
    var failure = deleteFailure();
    when(sessions.deleteByHash(hashOf(id))).thenThrow(failure);

    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardSessionStore.class)) {
      store.endRejected(id);
      store.endRejected(id);
      assertEquals(0, store.liveCount(), "an unknown id leaves no entry");

      var warns = log.recordsAt(Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", log.at(Level.WARNING)));
      var warn = warns.getFirst();
      assertNull(warn.getThrown(), "the WARN carries no throwable");
      var text = log.at(Level.WARNING).getFirst();
      assertTrue(text.contains("could not be deleted"), text);
      assertFalse(text.contains(id), text);
      assertFalse(text.contains("secret detail"), text);

      var debugs = log.recordsAt(Level.FINE);
      assertEquals(2, debugs.size(), "every failure reaches DEBUG");
      for (var debug : debugs) {
        assertSame(failure, debug.getThrown(), "the DEBUG record carries the exception itself");
      }
    }
  }

  /** The WARN interval is 30 s on the store's monotonic clock: 29.999 s is silent, 30 s is not. */
  @Test
  void endRejectedWarnsAgainAfterExactlyThirtySeconds() {
    setUpStore();
    var store = store();
    var id = "session-1";
    when(sessions.deleteByHash(hashOf(id))).thenThrow(deleteFailure());

    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardSessionStore.class)) {
      nanos.set(10 * SECOND);
      store.endRejected(id);
      assertEquals(1, log.recordsAt(Level.WARNING).size());

      nanos.set(10 * SECOND + 30 * SECOND - 1_000_000);
      store.endRejected(id);
      assertEquals(1, log.recordsAt(Level.WARNING).size(), "29.999 s after the first: silent");

      nanos.set(10 * SECOND + 30 * SECOND);
      store.endRejected(id);
      assertEquals(2, log.recordsAt(Level.WARNING).size(), "exactly 30 s after: the second WARN");
    }
  }

  /** When the delete works, endRejected is invalidate: a tombstone, and nothing logged. */
  @Test
  void endRejectedWhoseDeleteWorksTombstonesLikeInvalidate() {
    setUpStore();
    var store = store();
    var tracked = "session-1";
    var untracked = "session-2";
    theRowExists(tracked);
    assertTrue(store.trackLive(tracked));
    when(sessions.deleteByHash(hashOf(tracked))).thenReturn(true);
    when(sessions.deleteByHash(hashOf(untracked))).thenReturn(true);

    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardSessionStore.class)) {
      store.endRejected(tracked);
      store.endRejected(untracked);

      assertTrue(log.recordsAt(Level.WARNING).isEmpty());
      assertTrue(log.recordsAt(Level.FINE).isEmpty());
    }
    verify(sessions).deleteByHash(hashOf(tracked));
    verify(sessions).deleteByHash(hashOf(untracked));
    assertFalse(store.isLive(tracked));
    assertEquals(2, store.liveCount(), "a deleted row leaves a tombstone, tracked or not");
    theRowExists(untracked);
    assertFalse(store.trackLive(untracked), "the tombstone of a deleted row stands");
  }

  @Test
  void endRejectedIgnoresNullBlankAndOversizedIdsWithoutTouchingTheDatabase() {
    setUpStore();
    var store = store();

    assertDoesNotThrow(() -> store.endRejected(null));
    assertDoesNotThrow(() -> store.endRejected("   "));
    assertDoesNotThrow(
        () -> store.endRejected("x".repeat(DashboardSessionStore.MAX_TOKEN_LENGTH + 1)));

    verifyNoInteractions(sessions);
    assertEquals(0, store.liveCount());
  }

  // ---------------------------------------------------------------- scheduling

  /** The tick schedules a round, and stop cancels the timer (the DashboardSessionPurge pattern). */
  @Test
  void theTimerTickSchedulesARoundAndStopCancelsTheTimer() {
    setUpStore();
    var vertx = mock(Vertx.class);
    var timer = new AtomicReference<Handler<Long>>();
    when(vertx.setPeriodic(
            eq(DashboardSessionStore.RECONFIRM_INTERVAL.toMillis()),
            ArgumentMatchers.<Handler<Long>>any()))
        .thenAnswer(
            inv -> {
              timer.set(inv.getArgument(1));
              return 7L;
            });
    var queued = new ArrayList<Runnable>();
    var store =
        new DashboardSessionStore(
            cipher, sessions, tickets, vertx, now::get, nanos::get, queued::add);

    store.onStart(new StartupEvent());
    timer.get().handle(1L);
    assertEquals(1, queued.size(), "the tick queued a round");

    store.onStop(new ShutdownEvent());
    verify(vertx).cancelTimer(7L);
  }

  @Test
  void overlappingScheduleCallsRunOneRound() {
    setUpStore();
    var queued = new ArrayList<Runnable>();
    var store = store(queued::add);

    store.scheduleReconfirm();
    store.scheduleReconfirm();
    store.scheduleReconfirm();

    assertEquals(1, queued.size());
  }

  @Test
  void aQueuedRoundThatHasNotStartedIsNotInterrupted() {
    setUpStore();
    var queued = new ArrayList<Runnable>();
    var store = store(queued::add);
    store.scheduleReconfirm();
    nanos.set(SECOND + DashboardSessionStore.ROUND_DEADLINE.plusSeconds(60).toNanos());

    store.scheduleReconfirm();

    assertEquals(1, queued.size(), "the second call found no round to interrupt");
    queued.getFirst().run();
    queued.clear();
    store.scheduleReconfirm();
    assertEquals(1, queued.size(), "the flag was released, so the next tick starts a round");
  }

  @Test
  void aRunningRoundYoungerThanTheDeadlineIsNotInterrupted() throws Exception {
    setUpStore();
    var executor = threadExecutor();
    var store = store(executor);
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    var roundStarted = new CountDownLatch(1);
    var roundDone = new CountDownLatch(1);
    var interrupted = new AtomicBoolean(false);
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenAnswer(
            inv -> {
              roundStarted.countDown();
              try {
                if (!roundDone.await(10, TimeUnit.SECONDS)) {
                  throw new IllegalStateException("the read never finished");
                }
              } catch (InterruptedException e) {
                interrupted.set(true);
                roundDone.countDown();
                throw new IllegalStateException("the read was interrupted", e);
              }
              return Map.of();
            });

    store.scheduleReconfirm();
    assertTrue(roundStarted.await(10, TimeUnit.SECONDS));
    var logs = new ArrayList<String>();
    capturing(DashboardSessionStore.class, logs, store::scheduleReconfirm);

    assertTrue(
        logs.stream().noneMatch(line -> line.contains("interrupting it")), String.join("\n", logs));
    roundDone.countDown();
    assertTrue(roundDone.await(10, TimeUnit.SECONDS));
    assertFalse(interrupted.get(), "the round was not interrupted");
    verify(sessions, times(1)).liveExpiries(anyCollection(), any());
  }

  /** A round at 29 s past its start is not interrupted; the deadline is at 30 s. */
  @Test
  void aRoundTwentyNineSecondsInIsNotInterrupted() throws Exception {
    setUpStore();
    var executor = threadExecutor();
    var store = store(executor);
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    var roundStarted = new CountDownLatch(1);
    var roundDone = new CountDownLatch(1);
    var interrupted = new AtomicBoolean(false);
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenAnswer(
            inv -> {
              roundStarted.countDown();
              try {
                if (!roundDone.await(10, TimeUnit.SECONDS)) {
                  throw new IllegalStateException("the read never finished");
                }
              } catch (InterruptedException e) {
                interrupted.set(true);
                roundDone.countDown();
                throw new IllegalStateException("the read was interrupted", e);
              }
              return Map.of();
            });

    store.scheduleReconfirm();
    assertTrue(roundStarted.await(10, TimeUnit.SECONDS));
    nanos.set(SECOND + 29 * SECOND);
    var logs = new ArrayList<String>();
    capturing(DashboardSessionStore.class, logs, store::scheduleReconfirm);

    assertTrue(
        logs.stream().noneMatch(line -> line.contains("interrupting it")), String.join("\n", logs));
    roundDone.countDown();
    assertTrue(roundDone.await(10, TimeUnit.SECONDS));
    assertFalse(interrupted.get(), "the round was not interrupted");
  }

  /** A round at exactly the 30 s deadline is interrupted, and the next tick runs a fresh round. */
  @Test
  void aRoundAtExactlyTheDeadlineIsInterrupted() throws Exception {
    setUpStore();
    var executor = threadExecutor();
    var store = store(executor);
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    var calls = new AtomicLong();
    var roundStarted = new CountDownLatch(1);
    var roundEnded = new CountDownLatch(1);
    var freshRound = new CountDownLatch(1);
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenAnswer(
            inv -> {
              if (calls.incrementAndGet() > 1) {
                freshRound.countDown();
                return Map.of();
              }
              roundStarted.countDown();
              try {
                roundEnded.await(10, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                roundEnded.countDown();
                throw new IllegalStateException("the read was interrupted", e);
              }
              return Map.of();
            });
    var logs = new ArrayList<String>();

    store.scheduleReconfirm();
    assertTrue(roundStarted.await(10, TimeUnit.SECONDS));
    nanos.set(SECOND + DashboardSessionStore.ROUND_DEADLINE.toNanos());
    capturing(DashboardSessionStore.class, logs, store::scheduleReconfirm);
    assertTrue(roundEnded.await(10, TimeUnit.SECONDS), "the interrupt ended the round");
    assertEquals(
        1,
        logs.stream().filter(line -> line.contains("interrupting it")).count(),
        String.join("\n", logs));

    // The flag was released, so the next tick starts a fresh round, which answers at once.
    var deadline = System.currentTimeMillis() + 10_000;
    do {
      store.scheduleReconfirm();
    } while (!freshRound.await(10, TimeUnit.MILLISECONDS) && System.currentTimeMillis() < deadline);
    assertEquals(2, calls.get(), "the next scheduleReconfirm started a new round");
  }

  /**
   * A round past its deadline is interrupted: the blocked read fails, the round ends, and the next
   * tick starts a fresh one.
   */
  @Test
  void aRoundPastItsDeadlineIsInterruptedAndTheNextTickRunsAFreshOne() throws Exception {
    setUpStore();
    var executor = threadExecutor();
    var store = store(executor);
    var id = "session-1";
    theRowExists(id);
    assertTrue(store.trackLive(id));
    var roundStarted = new CountDownLatch(1);
    var roundEnded = new CountDownLatch(1);
    var reArmed = new CountDownLatch(1);
    var freshRound = new CountDownLatch(1);
    var calls = new AtomicLong();
    var interrupts = new AtomicLong();
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenAnswer(
            inv -> {
              if (calls.incrementAndGet() > 1) {
                freshRound.countDown();
                return Map.of();
              }
              roundStarted.countDown();
              try {
                roundEnded.await(10, TimeUnit.SECONDS);
              } catch (InterruptedException _) {
                interrupts.incrementAndGet();
                try {
                  // The round survives the first interrupt, so the next tick is watched too.
                  reArmed.countDown();
                  roundEnded.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                  interrupts.incrementAndGet();
                }
              } finally {
                roundEnded.countDown();
              }
              throw new IllegalStateException("the read was interrupted");
            });
    var logs = new ArrayList<String>();
    var secondTickLogs = new ArrayList<String>();

    store.scheduleReconfirm();
    assertTrue(roundStarted.await(10, TimeUnit.SECONDS));
    nanos.set(SECOND + DashboardSessionStore.ROUND_DEADLINE.plusSeconds(5).toNanos());
    capturing(DashboardSessionStore.class, logs, store::scheduleReconfirm);
    assertTrue(reArmed.await(10, TimeUnit.SECONDS), "the round survived the first interrupt");
    capturing(DashboardSessionStore.class, secondTickLogs, store::scheduleReconfirm);
    assertTrue(roundEnded.await(10, TimeUnit.SECONDS));
    assertEquals(2, interrupts.get(), "the watchdog interrupted the hung read twice");

    // The next tick starts a fresh round, which answers at once.
    var deadline = System.currentTimeMillis() + 10_000;
    do {
      store.scheduleReconfirm();
    } while (!freshRound.await(10, TimeUnit.MILLISECONDS) && System.currentTimeMillis() < deadline);
    assertEquals(2, calls.get(), "the next scheduleReconfirm started a new round");
    assertEquals(
        1,
        logs.stream().filter(line -> line.contains("interrupting it")).count(),
        String.join("\n", logs));
    assertTrue(
        secondTickLogs.stream().noneMatch(line -> line.contains("interrupting it")),
        "the second interrupt within the interval logs nothing new\n"
            + String.join("\n", secondTickLogs));
  }

  /** The end of a test waits for a round it interrupts, so the round's WARN stays in that test. */
  @Test
  void stoppingTheWorkersWaitsUntilTheInterruptedRoundHasLogged() throws Exception {
    setUpStore();
    var executor = threadExecutor();
    var store = store(executor);
    theRowExists("session-1");
    assertTrue(store.trackLive("session-1"));
    var roundStarted = new CountDownLatch(1);
    when(sessions.liveExpiries(anyCollection(), any()))
        .thenAnswer(
            inv -> {
              roundStarted.countDown();
              try {
                assertFalse(new CountDownLatch(1).await(10, TimeUnit.SECONDS));
              } catch (InterruptedException e) {
                throw new IllegalStateException("the read was interrupted", e);
              }
              return Map.of();
            });
    store.scheduleReconfirm();
    assertTrue(roundStarted.await(10, TimeUnit.SECONDS));

    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardSessionStore.class)) {
      stopWorkers();

      assertTrue(executor.isTerminated(), "no worker is left running");
      var warns = log.at(Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", warns));
      assertTrue(warns.getFirst().contains("java.lang.InterruptedException"), warns.getFirst());
    }
  }

  @Test
  void aRefusedTaskResetsTheFlagAndLogsWarnBeforeStopAndDebugAfter() {
    setUpStore();
    var store =
        store(
            task -> {
              throw new java.util.concurrent.RejectedExecutionException("shutting down");
            });
    var logs = new ArrayList<String>();

    capturing(
        DashboardSessionStore.class,
        logs,
        () -> {
          store.scheduleReconfirm();
          store.scheduleReconfirm();
          store.onStop(new ShutdownEvent());
          store.scheduleReconfirm();
        });

    assertEquals(
        1,
        logs.stream().filter(line -> line.startsWith("WARN ")).count(),
        "the second refusal within the interval logs nothing new\n" + String.join("\n", logs));
    assertTrue(logs.stream().anyMatch(line -> line.startsWith("DEBUG ")), String.join("\n", logs));
  }

  /**
   * An {@link Error} out of the executor is not caught: it propagates, and the flag is released so
   * the next tick submits again.
   */
  @Test
  void anErrorFromTheExecutorPropagatesAndReleasesTheFlag() {
    setUpStore();
    var queued = new ArrayList<Runnable>();
    var refused = new AtomicBoolean(true);
    var store =
        store(
            task -> {
              if (refused.compareAndSet(true, false)) {
                throw new OutOfMemoryError("test");
              }
              queued.add(task);
            });

    assertThrows(OutOfMemoryError.class, store::scheduleReconfirm);

    store.scheduleReconfirm();
    assertEquals(1, queued.size(), "the flag was released, so the next tick submits again");
    queued.getFirst().run();
  }

  /** Stop shuts the executor down with {@code shutdownNow}, never the softer {@code shutdown}. */
  @Test
  void onStopShutsItsExecutorServiceDownWithShutdownNow() {
    setUpStore();
    var executor = mock(java.util.concurrent.ExecutorService.class);
    var store =
        new DashboardSessionStore(
            cipher, sessions, tickets, mock(Vertx.class), now::get, nanos::get, executor);

    store.onStop(new ShutdownEvent());

    verify(executor).shutdownNow();
    verify(executor, never()).shutdown();
  }

  @Test
  void onStopWithoutAStartCancelsNothing() {
    setUpStore();
    var vertx = mock(Vertx.class);
    var store =
        new DashboardSessionStore(
            cipher, sessions, tickets, vertx, now::get, nanos::get, Runnable::run);

    assertDoesNotThrow(() -> store.onStop(new ShutdownEvent()));
    verify(vertx, never()).cancelTimer(anyLong());
  }

  @Test
  void onStopShutsDownAnExecutorService() {
    setUpStore();
    var executor = threadExecutor();
    var store = store(executor);

    store.onStop(new ShutdownEvent());

    assertTrue(executor.isShutdown());
  }

  @Test
  void onStopWithAPlainExecutorChangesNothing() {
    setUpStore();
    var store = store(Runnable::run);
    theRowExists("session-1");
    assertTrue(store.trackLive("session-1"));

    store.onStop(new ShutdownEvent());

    assertTrue(store.isLive("session-1"), "the entries are left as they are");
  }

  @Test
  void reconfirmAndScheduleFailuresWarnWithCauseChainOnlyAndLogDetailAtDebug() {
    setUpStore();
    var store = store();
    theRowExists("session-1");
    assertTrue(store.trackLive("session-1"));
    var sqlFailure =
        new DashboardSessionStoreException(
            new java.sql.SQLException("bound-value-secret", "08006"));
    when(sessions.liveExpiries(anyCollection(), any())).thenThrow(sqlFailure);

    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardSessionStore.class)) {
      store.reconfirm();

      var warns = log.recordsAt(Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", log.at(Level.WARNING)));
      assertNull(warns.getFirst().getThrown(), "the reconfirm WARN carries no throwable");
      var warnText = log.at(Level.WARNING).getFirst();
      assertTrue(warnText.contains("java.sql.SQLException (SQLState 08006)"), warnText);
      assertFalse(warnText.contains("bound-value-secret"), warnText);

      var debugs = log.recordsAt(Level.FINE);
      assertTrue(
          debugs.stream().anyMatch(r -> r.getThrown() == sqlFailure),
          "the reconfirm DEBUG record carries the throwable");
    }

    var schedFailure =
        new java.util.concurrent.RejectedExecutionException("executor-secret-detail");
    var refusingStore =
        store(
            task -> {
              throw schedFailure;
            });
    try (var log = dev.thiagogonzaga.thrillhousebot.CapturedLog.of(DashboardSessionStore.class)) {
      refusingStore.scheduleReconfirm();

      var warns = log.recordsAt(Level.WARNING);
      assertEquals(1, warns.size(), String.join("\n", log.at(Level.WARNING)));
      assertNull(warns.getFirst().getThrown(), "the schedule WARN carries no throwable");
      var warnText = log.at(Level.WARNING).getFirst();
      assertTrue(warnText.contains("RejectedExecutionException"), warnText);
      assertFalse(warnText.contains("executor-secret-detail"), warnText);

      var debugs = log.recordsAt(Level.FINE);
      assertTrue(
          debugs.stream().anyMatch(r -> r.getThrown() == schedFailure),
          "the schedule DEBUG record carries the throwable");
    }
  }

  /** An executor of real threads for the store's rounds, stopped by {@link #stopWorkers}. */
  private ExecutorService threadExecutor() {
    var executor =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("store-memory-test-", 0).factory());
    executors.add(executor);
    return executor;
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
