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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import io.quarkus.logging.Log;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Server-side store for opaque dashboard sessions. GitHub tokens never leave the server, and here
 * they never reach the database in the clear either (#23): a session row is keyed by the SHA-256 of
 * its id, and its token is AES-256-GCM encrypted with {@code DASHBOARD_SESSION_KEY} ({@link
 * SessionCipher}) bound to that hash. The rows live in the database ({@link
 * DashboardSessionRepository}, {@link DashboardSocketTicketRepository}), so a restart keeps logins
 * and a request or socket can land on any replica sharing the database.
 *
 * <p>Kept from the in-memory store: opaque ids from {@link SecureRandom}, the 8 h session TTL, the
 * 30 s socket-ticket TTL, expiry read as missing, and a single-use ticket redeem (now {@link
 * DashboardSocketTicketRepository#redeem}, one short transaction, one delete wins). What changed on
 * this store: {@link #isLive} and {@link #trackLive} are new public methods; every call that reads
 * or writes the database can throw {@link DashboardSessionStoreException} ({@link #isLive} and
 * {@link #endRejected} never do); an id over {@link #MAX_TOKEN_LENGTH} reads as missing; and a
 * display name or avatar URL longer than its column is replaced.
 *
 * <p>Hot path: every dashboard event asks {@code DashboardSessionValidator.isSessionOpen} for every
 * open connection. That check is {@link #isLive}: memory only, never a database read, so a database
 * hang can never stall a broadcast. Only a live WebSocket handshake ({@link #trackLive}) creates an
 * entry, and the entry holds no token and no raw id — the hash, the expiry and when the database
 * last confirmed the session. {@link #findSession} (REST, handshake, keepalive) always reads the
 * database, so a logout on any replica ends REST access at once; it keeps entries it finds current
 * and tombstones the ones the database no longer holds, but never creates one.
 *
 * <p>Entries are re-confirmed against the database every {@link #RECONFIRM_INTERVAL} (5 s), in
 * batched queries ({@link DashboardSessionRepository#liveExpiries}, at most {@link
 * #RECONFIRM_BATCH} hashes per query and {@link #MAX_RECONFIRM_BATCHES} queries per round) on a
 * virtual thread of this store's own executor, independent of GitHub. That bounds a cross-replica
 * logout for live events to about 5 s. A round that has not finished within {@link #ROUND_DEADLINE}
 * (30 s) is interrupted, so one hung JDBC read cannot freeze live events until a restart. If the
 * database cannot be read for {@link #LIVE_STALENESS_LIMIT} (30 s), entries stop answering live and
 * events stop; they resume once it answers, and the events sent in between are not replayed — the
 * page must be reloaded.
 *
 * <p>Snap decisions a replica makes alone: a tombstone (invalidate, row gone) never lets a session
 * back in; a closed session never reopens, because ids are random and a deleted row never comes
 * back; a {@code trackLive} that read the row just before another replica deleted it can show live
 * for at most one {@link #RECONFIRM_INTERVAL}, the same bound as any cross-replica logout.
 *
 * <p>Threads: callers run on REST worker threads and on the review executor; {@link #isLive} runs
 * wherever a broadcast runs and never blocks. {@link #findSession} and {@link #trackLive} block on
 * JDBC with a 5 s query timeout ({@link DashboardSessionRepository#QUERY_TIMEOUT_MS}); never call
 * them on an event-loop thread. The WebSocket handshake's ticket redeem runs on a worker thread for
 * the same reason.
 *
 * <p>Database failures are never read as "no session" silently: on a caller's own thread the store
 * throws {@link DashboardSessionStoreException}, which REST paths map to a 503 without the cause's
 * detail ({@link DashboardSessionStoreExceptionMapper}), and a value that cannot be decrypted
 * (wrong or rotated key, tampering) reads as signed out while the row stays until it expires — one
 * replica holding the wrong key must not delete every session for all replicas. A failed re-check
 * is not an instant stop: live events keep flowing for up to {@link #LIVE_STALENESS_LIMIT} past the
 * last confirmation, then stop until a round succeeds, with one warning per interval.
 */
@ApplicationScoped
public class DashboardSessionStore {

  static final Duration SESSION_TTL = Duration.ofHours(8);
  static final int SESSION_MAX_AGE_SECONDS = (int) SESSION_TTL.toSeconds();

  /**
   * How long a WebSocket ticket can wait for its socket. The dashboard opens the socket right after
   * fetching the ticket, so this only has to cover one round trip (#1223) — on any replica now.
   */
  static final Duration SOCKET_TICKET_TTL = Duration.ofSeconds(30);

  /**
   * How old a database confirmation an entry may serve live events on: past this, the entry stops
   * delivering events until the next re-check answers. Also the deadline for one re-check round.
   */
  static final Duration LIVE_STALENESS_LIMIT = Duration.ofSeconds(30);

  /** How often the re-check loop re-confirms its open entries against the database. */
  static final Duration RECONFIRM_INTERVAL = Duration.ofSeconds(5);

  /** A tombstone is swept once nothing has confirmed the id for this long. */
  static final Duration TOMBSTONE_TTL = Duration.ofMinutes(10);

  /**
   * Session hashes per re-check query, the cap {@link DashboardSessionRepository#liveExpiries}
   * takes.
   */
  static final int RECONFIRM_BATCH = DashboardSessionRepository.MAX_LIVE_HASHES;

  /**
   * Re-check queries per round. Entries past the product are confirmed only by their connections'
   * 25 s access re-check, which also stops them receiving events once it falls behind.
   */
  static final int MAX_RECONFIRM_BATCHES = 20;

  /** A re-check round that has not finished within this is interrupted. Same as the staleness. */
  static final Duration ROUND_DEADLINE = LIVE_STALENESS_LIMIT;

  /**
   * An id or ticket longer than this is refused as missing before it is hashed: real ones are 43
   * characters, so anything longer cannot be one of ours and needs no database round trip.
   */
  static final int MAX_TOKEN_LENGTH = 128;

  // A holder class with a static SecureRandom must be listed under
  // --initialize-at-run-time (see quarkus.native.additional-build-args).
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  /**
   * One live map entry. {@code checkedNanos} is monotonic time ({@link #nanoClock}) of the last
   * database confirmation, so a wall-clock step cannot make a stale entry look fresh; {@code
   * expiresAt} is judged by the wall clock ({@link #clock}), as the rows are.
   */
  private record CacheEntry(boolean closed, Instant expiresAt, long checkedNanos) {
    static CacheEntry open(Instant expiresAt, long checkedNanos) {
      return new CacheEntry(false, expiresAt, checkedNanos);
    }

    static CacheEntry tombstone(long nowNanos) {
      return new CacheEntry(true, Instant.EPOCH, nowNanos);
    }

    /**
     * {@code current} re-opened until {@code expiresAt} after a database read at {@code readNanos};
     * a tombstone stays one, and the later of the two confirmations is kept. With no entry yet the
     * read is the only confirmation.
     */
    static CacheEntry confirmed(CacheEntry current, Instant expiresAt, long readNanos) {
      if (current == null) {
        return open(expiresAt, readNanos);
      }
      if (current.closed()) {
        return current;
      }
      return open(expiresAt, Math.max(current.checkedNanos(), readNanos));
    }
  }

  /** The key of {@link #live}: the SHA-256 of the session id; no token, no raw id. */
  private final ConcurrentHashMap<String, CacheEntry> live = new ConcurrentHashMap<>();

  record DashboardSession(
      String login, String accessToken, String avatarUrl, String name, Instant expiresAt) {}

  private final DashboardSessionRepository sessions;
  private final DashboardSocketTicketRepository tickets;
  private final SessionCipher cipher;
  private final Vertx vertx;
  private final Supplier<Instant> clock;
  private final LongSupplier nanoClock;
  private final Executor reconfirmExecutor;

  /** What a database read of a session row found, with when the read started. */
  private record Loaded(DashboardSession session, long readNanos) {}

  private final AtomicBoolean warnedNoKey = new AtomicBoolean();
  private final AtomicBoolean stopped = new AtomicBoolean();
  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicReference<Round> round = new AtomicReference<>();
  private volatile long timerId = -1;

  /** One re-check round in flight, for the watchdog to interrupt. */
  private record Round(Thread thread, long startedNanos) {}

  // The store's own monotonic clock, so every warning is testable and one per interval.
  private final WarningRateLimit reconfirmFailureWarning;
  private final WarningRateLimit undecryptableWarning;
  private final WarningRateLimit stuckWarning;
  private final WarningRateLimit tooManyWarning;
  private final WarningRateLimit rejectedTokenWarning;

  @Inject
  public DashboardSessionStore(
      SessionCipher cipher,
      DashboardSessionRepository sessions,
      DashboardSocketTicketRepository tickets,
      Vertx vertx) {
    this(
        cipher,
        sessions,
        tickets,
        vertx,
        Instant::now,
        System::nanoTime,
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("dashboard-session-reconfirm-", 0).factory()));
  }

  /** Visible for tests: controlled clocks and where the re-check rounds run. */
  DashboardSessionStore(
      SessionCipher cipher,
      DashboardSessionRepository sessions,
      DashboardSocketTicketRepository tickets,
      Vertx vertx,
      Supplier<Instant> clock,
      LongSupplier nanoClock,
      Executor reconfirmExecutor) {
    this.cipher = cipher;
    this.sessions = sessions;
    this.tickets = tickets;
    this.vertx = vertx;
    this.clock = clock;
    this.nanoClock = nanoClock;
    this.reconfirmExecutor = reconfirmExecutor;
    var warningInterval = Duration.ofSeconds(30);
    this.reconfirmFailureWarning = new WarningRateLimit(warningInterval, nanoClock);
    this.undecryptableWarning = new WarningRateLimit(warningInterval, nanoClock);
    this.stuckWarning = new WarningRateLimit(warningInterval, nanoClock);
    this.tooManyWarning = new WarningRateLimit(warningInterval, nanoClock);
    this.rejectedTokenWarning = new WarningRateLimit(warningInterval, nanoClock);
  }

  void onStart(@Observes StartupEvent event) {
    timerId = vertx.setPeriodic(RECONFIRM_INTERVAL.toMillis(), id -> scheduleReconfirm());
  }

  void onStop(@Observes ShutdownEvent event) {
    if (timerId >= 0) {
      vertx.cancelTimer(timerId);
    }
    stopped.set(true);
    if (reconfirmExecutor instanceof ExecutorService service) {
      service.shutdownNow();
    }
  }

  /** Creates a session and answers its opaque id; this row stores only its hash. */
  public String createSession(
      String login, String accessToken, String avatarUrl, String displayName) {
    var sessionId = randomToken();
    var sessionHash = hashOf(sessionId);
    var now = clock.get();
    // The columns bound what a row holds; anything that does not fit is replaced rather than
    // failing the login.
    String safeAvatar = avatarUrl != null && avatarUrl.length() <= 512 ? avatarUrl : "";
    String safeName =
        displayName != null && !displayName.isBlank() && displayName.length() <= 255
            ? displayName
            : login;
    storeCall(
        () ->
            sessions.store(
                sessionHash,
                login,
                cipher.encrypt(sessionHash, accessToken),
                safeAvatar,
                safeName,
                now,
                now.plus(SESSION_TTL)));
    return sessionId;
  }

  /**
   * The live session of {@code sessionId}, or empty when it is unknown, expired, logged out, or
   * unreadable with the configured key. Always reads the database: a logout on any replica ends
   * REST access at once. It never creates a {@link #live} entry; it only keeps one current or
   * tombstones it. Never call on an event-loop thread.
   */
  public Optional<DashboardSession> findSession(String sessionId) {
    var loaded = loadFromDatabase(sessionId);
    if (loaded == null) {
      return Optional.empty();
    }
    return Optional.of(loaded.session());
  }

  /**
   * Reads the session of {@code sessionId} from the database and refreshes or tombstones its live
   * entry; null without touching the database when the id is null, blank or longer than {@link
   * #MAX_TOKEN_LENGTH}, or when no valid key is configured, and null when the row is missing,
   * expired or unreadable. Shared by {@link #findSession} and {@link #trackLive}.
   */
  private Loaded loadFromDatabase(String sessionId) {
    if (sessionId == null || sessionId.isBlank() || sessionId.length() > MAX_TOKEN_LENGTH) {
      return null;
    }
    if (!cipher.hasKey()) {
      if (warnedNoKey.compareAndSet(false, true)) {
        Log.warn(
            "DASHBOARD_SESSION_KEY is not configured or not valid, so no dashboard session can be"
                + " read; every lookup answers no session");
      }
      return null;
    }
    var sessionHash = hashOf(sessionId);
    var readNanos = nanoClock.getAsLong();
    var row = storeCall(() -> sessions.find(sessionHash));
    if (row == null || !row.expiresAt.isAfter(clock.get())) {
      // An expired row reads as missing (as today); the purge deletes it.
      live.computeIfPresent(sessionHash, (k, cur) -> CacheEntry.tombstone(nanoClock.getAsLong()));
      return null;
    }
    var token = storeCall(() -> cipher.decrypt(sessionHash, row.accessToken));
    if (token.isEmpty()) {
      // Undecryptable (wrong or rotated key, tampered row): reads as signed out, but the row is
      // NOT deleted — during a rolling key rotation a replica holding the wrong key would
      // otherwise delete every session it reads, for all replicas. The purge removes the row when
      // it expires.
      live.computeIfPresent(sessionHash, (k, cur) -> CacheEntry.tombstone(nanoClock.getAsLong()));
      if (undecryptableWarning.allow()) {
        Log.warn(
            "A dashboard session could not be decrypted with DASHBOARD_SESSION_KEY (wrong or"
                + " rotated key, or a tampered row); it reads as signed out");
      }
      return null;
    }
    var session =
        new DashboardSession(row.login, token.get(), row.avatarUrl, row.displayName, row.expiresAt);
    live.computeIfPresent(
        sessionHash,
        (k, cur) ->
            cur.closed()
                ? cur
                : CacheEntry.open(cur.expiresAt(), Math.max(cur.checkedNanos(), readNanos)));
    return new Loaded(session, readNanos);
  }

  /**
   * Whether the session of {@code sessionId} is live in the database, and — if a socket is about to
   * open for it — records it as a live entry. Only this call creates an entry, so the re-check work
   * is bounded by the sessions that opened a live socket on this replica. A tombstone another
   * {@link #invalidate} wrote while the database read was in flight stands: the compute keeps it
   * and the answer is false. Never call on an event-loop thread.
   *
   * <p>Bounded order: a tombstone written after the compute has already admitted the socket. That
   * socket receives nothing ({@link #isLive} is false on the tombstone) and the next keepalive pass
   * closes it.
   */
  public boolean trackLive(String sessionId) {
    var loaded = loadFromDatabase(sessionId);
    if (loaded == null) {
      return false;
    }
    var sessionHash = hashOf(sessionId);
    var entry =
        live.compute(
            sessionHash,
            (k, cur) ->
                CacheEntry.confirmed(cur, loaded.session().expiresAt(), loaded.readNanos()));
    return !entry.closed();
  }

  /**
   * Whether the session of {@code sessionId} may receive an event, memory only: an entry a live
   * handshake recorded, confirmed by the database within {@link #LIVE_STALENESS_LIMIT} and not
   * expired or tombstoned. Nothing here blocks, so a database hang can never stall a broadcast.
   */
  public boolean isLive(String sessionId) {
    if (sessionId == null || sessionId.isBlank() || sessionId.length() > MAX_TOKEN_LENGTH) {
      return false;
    }
    var entry = live.get(hashOf(sessionId));
    if (entry == null || entry.closed() || !entry.expiresAt().isAfter(clock.get())) {
      return false;
    }
    return nanoClock.getAsLong() - entry.checkedNanos() < LIVE_STALENESS_LIMIT.toNanos();
  }

  /**
   * Issues a single-use ticket for the WebSocket handshake of a live session. A browser cannot set
   * headers on a WebSocket, and the endpoint configuration is shared by every handshake, so the
   * socket proves its session with this ticket in its query string instead of a cookie copied
   * through shared state (#1223). The caller has found the session; the socket checks it again when
   * it redeems the ticket, so a session that ends in between opens nothing.
   */
  public String issueSocketTicket(String sessionId) {
    var ticket = randomToken();
    var ticketHash = hashOf(ticket);
    storeCall(
        () ->
            tickets.store(
                ticketHash,
                cipher.encrypt(ticketHash, sessionId),
                clock.get().plus(SOCKET_TICKET_TTL)));
    return ticket;
  }

  /**
   * Redeems a ticket for the session that requested it. The ticket is consumed on first use
   * wherever it lands, so a second socket presenting it gets nothing — in this process or on
   * another replica — and an expired ticket is refused.
   */
  public Optional<String> redeemSocketTicket(String ticket) {
    if (ticket == null || ticket.isBlank() || ticket.length() > MAX_TOKEN_LENGTH) {
      return Optional.empty();
    }
    if (!cipher.hasKey()) {
      return Optional.empty();
    }
    var ticketHash = hashOf(ticket);
    var redemption = storeCall(() -> tickets.redeem(ticketHash, clock.get()));
    if (!redemption.won()) {
      return Optional.empty();
    }
    var sessionId = storeCall(() -> cipher.decrypt(ticketHash, redemption.encryptedSessionId()));
    if (sessionId.isEmpty()) {
      if (undecryptableWarning.allow()) {
        Log.warn(
            "A WebSocket ticket could not be decrypted with DASHBOARD_SESSION_KEY (wrong or"
                + " rotated key, or a tampered row); it reads as unissued");
      }
      // The redeem already deleted the row when it won, so there is nothing to remove.
      return Optional.empty();
    }
    return sessionId;
  }

  /**
   * Ends the session: the row goes at once, and this replica's live entry becomes a tombstone that
   * the re-check never opens again. When the delete fails, an open entry is marked unconfirmed —
   * {@link #isLive} answers false at once, and the next re-check decides from the row — while a
   * tombstone stays a tombstone.
   */
  public void invalidate(String sessionId) {
    if (sessionId == null || sessionId.isBlank() || sessionId.length() > MAX_TOKEN_LENGTH) {
      return;
    }
    var sessionHash = hashOf(sessionId);
    boolean deleted;
    try {
      deleted = storeCall(() -> sessions.deleteByHash(sessionHash));
    } catch (DashboardSessionStoreException e) {
      // Mark the open entries unconfirmed and keep any tombstone: isLive answers false at once,
      // and the next re-check re-opens the entry when the row survived, or tombstones it when the
      // row is gone. Removing the entry here would silence a socket that is already open — nothing
      // recreates its entry until a handshake — and could erase another invalidate's tombstone.
      live.computeIfPresent(
          sessionHash,
          (k, cur) ->
              cur.closed()
                  ? cur
                  : CacheEntry.open(
                      cur.expiresAt(), nanoClock.getAsLong() - LIVE_STALENESS_LIMIT.toNanos()));
      throw e;
    }
    var nowNanos = nanoClock.getAsLong();
    if (deleted) {
      // Also covers a trackLive still in flight with a row that no longer exists.
      live.put(sessionHash, CacheEntry.tombstone(nowNanos));
    } else {
      // Unknown ids never create entries.
      live.computeIfPresent(sessionHash, (k, cur) -> CacheEntry.tombstone(nowNanos));
    }
  }

  /**
   * Ends a session whose token GitHub rejected. Never throws for a store failure: the token is dead
   * whatever the database did. When the delete works, this is {@link #invalidate}. When it fails:
   *
   * <ul>
   *   <li>access is refused on every path that saw the rejection: REST answers 401, and the socket
   *       closes at its access re-check;
   *   <li>on this replica, the session's other sockets stop receiving events at once: its live
   *       entry becomes a tombstone, which {@link #findSession}, {@link #trackLive} and the
   *       re-check never reopen, swept after {@link #TOMBSTONE_TTL} like any other;
   *   <li>the row stays until a later check of that session deletes it, or until it expires and is
   *       purged. There is no automatic retry;
   *   <li>another replica learns of the rejection only when its own cached answer from GitHub
   *       expires: within {@link DashboardAccessChecker#SCOPE_CACHE_TTL} (5 min), or, while GitHub
   *       cannot be reached, up to {@link DashboardAccessChecker#STALE_SCOPE_LIMIT} (30 min) after
   *       GitHub last answered plus one {@link DashboardAccessChecker#RETRY_AFTER_ERROR} (1 min),
   *       so 31 min at most. That is the same bound as for detecting a revoked token at all.
   * </ul>
   *
   * <p>A failure logs one WARN per 30 s, with neither the session id nor the exception's message
   * and no throwable; the exception goes to DEBUG only. {@link #invalidate} returns early for a
   * null, blank or oversized id before it can throw, so the catch always has a valid id.
   */
  public void endRejected(String sessionId) {
    try {
      invalidate(sessionId);
    } catch (DashboardSessionStoreException e) {
      var nowNanos = nanoClock.getAsLong();
      live.computeIfPresent(hashOf(sessionId), (k, cur) -> CacheEntry.tombstone(nowNanos));
      if (rejectedTokenWarning.allow()) {
        Log.warn(
            "A dashboard session's row could not be deleted after GitHub rejected its token;"
                + " access is refused anyway, and the row stays until a later check deletes it or"
                + " it expires");
      }
      Log.debug("A dashboard session's row could not be deleted after its token was rejected", e);
    }
  }

  /** How many entries the live map holds. Visible for tests that assert it stays bounded. */
  int liveCount() {
    return live.size();
  }

  /**
   * Re-confirms the open entries against the database in batches, on a virtual thread. With no
   * candidates, no query is sent. A candidate the query does not answer (its row was deleted
   * between the candidate list and the query) becomes a tombstone, so the whole body is inside the
   * catch and nothing escapes to the virtual thread's uncaught handler.
   */
  void reconfirm() {
    try {
      var candidates = reconfirmCandidates(clock.get());
      for (var start = 0; start < candidates.size(); start += RECONFIRM_BATCH) {
        reconfirmBatch(
            candidates.subList(start, Math.min(start + RECONFIRM_BATCH, candidates.size())));
      }
    } catch (RuntimeException e) {
      reconfirmFailed(e);
    } finally {
      sweep();
    }
  }

  /**
   * The hashes of the open entries not expired at {@code now}, at most {@link
   * #MAX_RECONFIRM_BATCHES} batches of them; a longer list is cut, with a rate-limited warning.
   */
  private List<String> reconfirmCandidates(Instant now) {
    var candidates =
        live.entrySet().stream()
            .filter(e -> !e.getValue().closed() && e.getValue().expiresAt().isAfter(now))
            .map(Map.Entry::getKey)
            .toList();
    var limit = MAX_RECONFIRM_BATCHES * RECONFIRM_BATCH;
    if (candidates.size() <= limit) {
      return candidates;
    }
    if (tooManyWarning.allow()) {
      Log.warnf(
          "%d dashboard sessions are waiting to be re-checked on this replica; only %d are"
              + " checked by the re-check loop, and the rest are confirmed only by their"
              + " connections' 25 s access re-check, which also stops them receiving events"
              + " once it falls behind",
          candidates.size(), limit);
    }
    return candidates.subList(0, limit);
  }

  /**
   * Re-confirms one batch with one query: an entry the query answers is confirmed as of the time
   * the read started, one it does not answer becomes a tombstone, and a tombstone stays one.
   */
  private void reconfirmBatch(List<String> chunk) {
    var readNanos = nanoClock.getAsLong();
    var found = storeCall(() -> sessions.liveExpiries(chunk, clock.get()));
    for (var hash : chunk) {
      live.computeIfPresent(
          hash,
          (k, cur) -> {
            if (cur.closed()) {
              return cur;
            }
            return found.containsKey(k)
                ? CacheEntry.confirmed(cur, cur.expiresAt(), readNanos)
                : CacheEntry.tombstone(nanoClock.getAsLong());
          });
    }
  }

  /**
   * Logs a failed re-check round: at DEBUG once the store has stopped, else a rate-limited WARN.
   */
  private void reconfirmFailed(RuntimeException e) {
    if (stopped.get()) {
      Log.debugf(
          "The dashboard session re-check failed after shutdown: %s",
          LogSafe.oneLine(e.toString()));
      return;
    }
    if (reconfirmFailureWarning.allow()) {
      Log.warnf(
          "The dashboard session re-check failed; live events keep flowing for up to 30 s past"
              + " the last confirmation, then stop until a round succeeds: %s",
          DashboardSessionStoreExceptionMapper.causeChain(e));
    }
    Log.debug("The dashboard session re-check failed", e);
  }

  /**
   * The re-check tick. One round runs at a time; a round that has run past {@link #ROUND_DEADLINE}
   * is interrupted, so a hung JDBC read cannot hold the replica's live events for longer than the
   * staleness limit. A task the executor refuses only resets the flag: the next tick tries again,
   * logging at DEBUG once the store has stopped. An {@link Error} out of the executor propagates,
   * and the flag is released so the next tick tries again.
   */
  void scheduleReconfirm() {
    if (!running.compareAndSet(false, true)) {
      var current = round.get();
      if (current != null
          && nanoClock.getAsLong() - current.startedNanos() >= ROUND_DEADLINE.toNanos()) {
        if (stuckWarning.allow()) {
          Log.warn("The dashboard session re-check has run for over 30 s; interrupting it");
        }
        current.thread().interrupt();
      }
      return;
    }
    var submitted = false;
    try {
      reconfirmExecutor.execute(
          () -> {
            round.set(new Round(Thread.currentThread(), nanoClock.getAsLong()));
            try {
              reconfirm();
            } finally {
              round.set(null);
              running.set(false);
            }
          });
      submitted = true;
    } catch (RuntimeException e) {
      if (stopped.get()) {
        Log.debugf(
            "The dashboard session re-check could not be scheduled after shutdown: %s",
            LogSafe.oneLine(e.toString()));
      } else {
        if (reconfirmFailureWarning.allow()) {
          Log.warnf(
              "The dashboard session re-check could not be scheduled; the next tick tries again:"
                  + " %s",
              DashboardSessionStoreExceptionMapper.causeChain(e));
        }
        Log.debug("The dashboard session re-check could not be scheduled", e);
      }
    } finally {
      // An Error from the executor is not caught: release the flag whatever happened, so the next
      // tick can try again.
      if (!submitted) {
        running.set(false);
      }
    }
  }

  /**
   * Drops tombstones nothing has confirmed for {@link #TOMBSTONE_TTL} and open entries past their
   * own expiry. {@code entrySet().removeIf} removes an entry only if it is unchanged, so it never
   * drops a tombstone written a moment earlier.
   */
  private void sweep() {
    var nowNanos = nanoClock.getAsLong();
    var now = clock.get();
    live.entrySet()
        .removeIf(
            e ->
                (e.getValue().closed()
                        && nowNanos - e.getValue().checkedNanos() >= TOMBSTONE_TTL.toNanos())
                    || (!e.getValue().closed() && !e.getValue().expiresAt().isAfter(now)));
  }

  private static String randomToken() {
    byte[] bytes = new byte[32];
    SECURE_RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /**
   * Wraps a database operation of this store so a failure answers {@link
   * DashboardSessionStoreException}: REST paths map it to a 503 without the cause's detail, and the
   * re-check round and the 25 s access re-check (which keeps the last scope) read it as "could not
   * check". The cause is kept.
   */
  private static <T> T storeCall(java.util.function.Supplier<T> operation) {
    try {
      return operation.get();
    } catch (RuntimeException e) {
      throw e instanceof DashboardSessionStoreException storeException
          ? storeException
          : new DashboardSessionStoreException(e);
    }
  }

  private static void storeCall(Runnable operation) {
    storeCall(
        () -> {
          operation.run();
          return null;
        });
  }

  /** Hex SHA-256 of an id or ticket; the raw value is never stored in the clear. */
  static String hashOf(String token) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }
}
