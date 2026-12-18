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

import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.Statement;
import jakarta.persistence.TypedQuery;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.List;
import org.hibernate.jpa.SpecHints;

/**
 * The stored WebSocket tickets (#1223, #23), shared by every instance on the database. {@link
 * #redeem} is the single-use decision: in one short transaction it reads the row and deletes it,
 * and only the caller whose delete removed the row wins, so two sockets (or two replicas)
 * presenting the same ticket cannot both get the session.
 *
 * <p>Every read, delete and insert is built with the session repository's client-side timeout. The
 * timeout is a client-side timer that cancels the statement: it bounds a slow or locked database,
 * not a dropped network connection.
 */
@ApplicationScoped
public class DashboardSocketTicketRepository
    implements PanacheRepositoryBase<DashboardSocketTicketRow, String> {

  /**
   * Client-side timeout, in milliseconds, for every statement of this store's tables, set through
   * the JPA hint for the reason given on {@link DashboardSessionRepository#QUERY_TIMEOUT_MS}.
   */
  static final int QUERY_TIMEOUT_MS = DashboardSessionRepository.QUERY_TIMEOUT_MS;

  /**
   * Writes one ticket row. The insert runs as one HQL statement with the store's timeout, so a
   * locked table cannot hang the socket-ticket POST: a {@code persist} runs the INSERT only at
   * flush, with no statement timeout. A duplicate primary key still fails the statement.
   */
  @Transactional
  public void store(String ticketHash, String encryptedSessionId, Instant expiresAt) {
    insertQuery(ticketHash, encryptedSessionId, expiresAt).execute();
  }

  /**
   * The insert behind {@link #store}, with the store's timeout. Visible for tests. The fields are
   * the entity's Java names; no lifecycle callback is skipped, because {@link
   * DashboardSocketTicketRow} has none.
   */
  Statement insertQuery(String ticketHash, String encryptedSessionId, Instant expiresAt) {
    return getEntityManager()
        .createStatement(
            "insert into DashboardSocketTicketRow (ticketHash, sessionId, expiresAt)"
                + " values (:hash, :session, :expiresAt)")
        .setParameter("hash", ticketHash)
        .setParameter("session", encryptedSessionId)
        .setParameter("expiresAt", expiresAt)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, QUERY_TIMEOUT_MS);
  }

  /**
   * Consumes the ticket of {@code ticketHash}, once.
   *
   * @param now the current time, from the store's clock
   * @return the row's encrypted session id when this call won the ticket; {@link Redemption#LOST}
   *     when there is no row, it is expired (the row is removed), or another caller deleted it
   *     first
   */
  @Transactional
  public Redemption redeem(String ticketHash, Instant now) {
    var row = findQuery(ticketHash).getSingleResultOrNull();
    if (row == null) {
      return Redemption.LOST;
    }
    if (!row.expiresAt.isAfter(now)) {
      deleteRow(ticketHash);
      return Redemption.LOST;
    }
    var deleted = deleteRow(ticketHash);
    return deleted ? new Redemption(row.sessionId) : Redemption.LOST;
  }

  /** The read behind {@link #redeem}, with the store's timeout. Visible for tests. */
  TypedQuery<DashboardSocketTicketRow> findQuery(String ticketHash) {
    return getEntityManager()
        .createQuery(
            "select t from DashboardSocketTicketRow t where t.ticketHash = :hash",
            DashboardSocketTicketRow.class)
        .setParameter("hash", ticketHash)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, QUERY_TIMEOUT_MS);
  }

  /**
   * Deletes up to {@code limit} rows expired at {@code now}, oldest first.
   *
   * @return how many rows it deleted
   */
  @Transactional
  public int purgeExpired(Instant now, int limit) {
    return deleteExpired(expiredHashes(now, limit), now);
  }

  /** Up to {@code limit} hashes expired at {@code now}, oldest first. */
  List<String> expiredHashes(Instant now, int limit) {
    return expiredHashesQuery(now, limit).getResultList();
  }

  /** The read behind {@link #expiredHashes}, with the store's timeout. Visible for tests. */
  TypedQuery<String> expiredHashesQuery(Instant now, int limit) {
    return getEntityManager()
        .createQuery(
            "select t.ticketHash from DashboardSocketTicketRow t where t.expiresAt <= ?1"
                + " order by t.expiresAt",
            String.class)
        .setParameter(1, now)
        .setMaxResults(limit)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, QUERY_TIMEOUT_MS);
  }

  /**
   * Deletes the rows of {@code hashes} that are still expired at {@code now}. The expiry is checked
   * again in the delete itself, so a row that became live between the select and the delete stays.
   */
  @Transactional
  int deleteExpired(List<String> hashes, Instant now) {
    if (hashes.isEmpty()) {
      return 0;
    }
    return deleteExpiredQuery(hashes, now).execute();
  }

  /** The delete behind {@link #deleteExpired}, its only caller, with the store's timeout. */
  Statement deleteExpiredQuery(List<String> hashes, Instant now) {
    return getEntityManager()
        .createStatement(
            "delete from DashboardSocketTicketRow t where t.ticketHash in ?1"
                + " and t.expiresAt <= ?2")
        .setParameter(1, hashes)
        .setParameter(2, now)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, QUERY_TIMEOUT_MS);
  }

  /** Deletes one ticket row by statement, never by stale entity, with the store's timeout. */
  private boolean deleteRow(String ticketHash) {
    return deleteRowQuery(ticketHash).execute() > 0;
  }

  /** The delete behind {@link #redeem}, its only caller, with the store's timeout. */
  Statement deleteRowQuery(String ticketHash) {
    return getEntityManager()
        .createStatement("delete from DashboardSocketTicketRow t where t.ticketHash = ?1")
        .setParameter(1, ticketHash)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, QUERY_TIMEOUT_MS);
  }

  /**
   * The outcome of one ticket redemption. {@code encryptedSessionId} is the row's value, which
   * {@code DashboardSessionStore} decrypts with the row's hash as its AAD.
   */
  record Redemption(String encryptedSessionId) {
    static final Redemption LOST = new Redemption(null);

    /** Whether this call consumed the ticket. */
    boolean won() {
      return encryptedSessionId != null;
    }
  }
}
