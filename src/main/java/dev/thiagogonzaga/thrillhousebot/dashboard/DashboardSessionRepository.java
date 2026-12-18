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
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.hibernate.jpa.SpecHints;

/**
 * The stored dashboard login sessions (#23), shared by every instance on the database. {@code
 * DashboardSessionStore} decides with them; rows are written once and deleted on logout, on expiry,
 * or when GitHub rejects the token — a row whose token does not decrypt stays until it expires, so
 * a replica holding the wrong key during a rotation cannot delete every session for all replicas.
 *
 * <p>Every read, delete and insert is built with the {@link #QUERY_TIMEOUT_MS} timeout. The timeout
 * is a client-side timer that cancels the statement: it bounds a slow or locked database, not a
 * dropped network connection, which only a JDBC socket timeout bounds and which is not set here —
 * the commit itself is not bounded by it either.
 */
@ApplicationScoped
public class DashboardSessionRepository
    implements PanacheRepositoryBase<DashboardSessionRow, String> {

  /**
   * Client-side timeout, in milliseconds, for every statement of this store's tables. It is set
   * through the JPA hint {@link SpecHints#HINT_SPEC_QUERY_TIMEOUT} on purpose: Hibernate's {@code
   * Query.setTimeout(Integer)} takes the number as seconds, while the hint is read as milliseconds.
   * JDBC applies it in whole seconds.
   */
  static final int QUERY_TIMEOUT_MS = 5_000;

  /**
   * The most session hashes one {@link #liveExpiries} query takes; the primary-key index serves the
   * {@code IN}, and the cap keeps one query's parse and plan bounded.
   */
  static final int MAX_LIVE_HASHES = 500;

  /**
   * Writes one session row. The insert runs as one HQL statement with the store's timeout, so a
   * locked table cannot hang the OAuth callback: a {@code persist} runs the INSERT only at flush,
   * with no statement timeout. A duplicate primary key still fails the statement.
   */
  @Transactional
  public void store(
      String sessionHash,
      String login,
      String encryptedToken,
      String avatarUrl,
      String displayName,
      Instant createdAt,
      Instant expiresAt) {
    insertQuery(sessionHash, login, encryptedToken, avatarUrl, displayName, createdAt, expiresAt)
        .execute();
  }

  /**
   * The insert behind {@link #store}, with the store's timeout. Visible for tests. The fields are
   * the entity's Java names; no lifecycle callback is skipped, because {@link DashboardSessionRow}
   * has none.
   */
  Statement insertQuery(
      String sessionHash,
      String login,
      String encryptedToken,
      String avatarUrl,
      String displayName,
      Instant createdAt,
      Instant expiresAt) {
    return getEntityManager()
        .createStatement(
            "insert into DashboardSessionRow (sessionHash, login, accessToken, avatarUrl,"
                + " displayName, createdAt, expiresAt)"
                + " values (:hash, :login, :token, :avatar, :name, :createdAt, :expiresAt)")
        .setParameter("hash", sessionHash)
        .setParameter("login", login)
        .setParameter("token", encryptedToken)
        .setParameter("avatar", avatarUrl)
        .setParameter("name", displayName)
        .setParameter("createdAt", createdAt)
        .setParameter("expiresAt", expiresAt)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, QUERY_TIMEOUT_MS);
  }

  /**
   * The row of {@code sessionHash} whatever its expiry; the store judges the expiry. In a
   * transaction so a reused thread's session cannot answer from its first-level cache: a session
   * another replica just invalidated (or logged out) must not read as present.
   */
  @Transactional
  public DashboardSessionRow find(String sessionHash) {
    return findQuery(sessionHash).getSingleResultOrNull();
  }

  /** The read behind {@link #find}, with the store's timeout. Visible for tests. */
  TypedQuery<DashboardSessionRow> findQuery(String sessionHash) {
    return getEntityManager()
        .createQuery(
            "select r from DashboardSessionRow r where r.sessionHash = :hash",
            DashboardSessionRow.class)
        .setParameter("hash", sessionHash)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, QUERY_TIMEOUT_MS);
  }

  /**
   * Deletes the row of {@code sessionHash} in one bulk statement, so two concurrent deletes of the
   * same id cannot trip over a stale entity.
   *
   * @return whether a row was deleted
   */
  @Transactional
  public boolean deleteByHash(String sessionHash) {
    return deleteByHashQuery(sessionHash).execute() > 0;
  }

  /** The bulk delete behind {@link #deleteByHash}, its only caller, with the store's timeout. */
  Statement deleteByHashQuery(String sessionHash) {
    return getEntityManager()
        .createStatement("delete from DashboardSessionRow r where r.sessionHash = :hash")
        .setParameter("hash", sessionHash)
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
            "select s.sessionHash from DashboardSessionRow s where s.expiresAt <= ?1"
                + " order by s.expiresAt",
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
            "delete from DashboardSessionRow r where r.sessionHash in ?1"
                + " and r.expiresAt <= ?2")
        .setParameter(1, hashes)
        .setParameter(2, now)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, QUERY_TIMEOUT_MS);
  }

  /**
   * The expiry of each of {@code hashes} whose row is still live at {@code now}; the re-check loop
   * of {@code DashboardSessionStore} judges what is missing. The primary-key index serves the
   * {@code IN}; the {@link #MAX_LIVE_HASHES} cap keeps one query's parse and plan bounded.
   */
  @Transactional
  public Map<String, Instant> liveExpiries(Collection<String> hashes, Instant now) {
    if (hashes.isEmpty()) {
      return Map.of();
    }
    if (hashes.size() > MAX_LIVE_HASHES) {
      throw new IllegalArgumentException(
          "at most " + MAX_LIVE_HASHES + " session hashes per query, got " + hashes.size());
    }
    List<?> rows = liveExpiriesQuery(hashes, now).getResultList();
    var result = HashMap.<String, Instant>newHashMap(rows.size());
    for (var row : rows) {
      Object[] parts = (Object[]) row;
      result.put((String) parts[0], (Instant) parts[1]);
    }
    return result;
  }

  /** The read behind {@link #liveExpiries}, with the store's timeout. Visible for tests. */
  TypedQuery<Object[]> liveExpiriesQuery(Collection<String> hashes, Instant now) {
    return getEntityManager()
        .createQuery(
            "select r.sessionHash, r.expiresAt from DashboardSessionRow r"
                + " where r.sessionHash in :hashes and r.expiresAt > :now",
            Object[].class)
        .setParameter("hashes", hashes)
        .setParameter("now", now)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, QUERY_TIMEOUT_MS);
  }
}
