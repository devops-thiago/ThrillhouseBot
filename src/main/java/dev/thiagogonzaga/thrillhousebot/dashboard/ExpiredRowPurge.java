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

import jakarta.persistence.EntityManager;
import jakarta.persistence.Statement;
import jakarta.persistence.TypedQuery;
import java.time.Instant;
import java.util.List;
import org.hibernate.jpa.SpecHints;

/**
 * The batch purge of expired rows that the dashboard login tables share: select up to a limit of
 * expired keys, oldest first, then delete those still expired. Both statements carry {@link
 * DashboardSessionRepository#QUERY_TIMEOUT_MS}.
 *
 * @param select the HQL read of the expired keys: {@code ?1} is the time, ordered by expiry
 * @param delete the HQL delete: {@code ?1} is the keys, {@code ?2} the time, and it checks the
 *     expiry again, so a row that became live between the select and the delete stays
 */
record ExpiredRowPurge(String select, String delete) {

  /**
   * Deletes up to {@code limit} rows expired at {@code now}, oldest first. The caller holds the
   * transaction.
   *
   * @return how many rows it deleted
   */
  int purge(EntityManager em, Instant now, int limit) {
    return delete(em, expired(em, now, limit), now);
  }

  /** Up to {@code limit} keys expired at {@code now}, oldest first. */
  List<String> expired(EntityManager em, Instant now, int limit) {
    return selectQuery(em, now, limit).getResultList();
  }

  /** Deletes the rows of {@code keys} still expired at {@code now}; none runs no statement. */
  int delete(EntityManager em, List<String> keys, Instant now) {
    if (keys.isEmpty()) {
      return 0;
    }
    return deleteStatement(em, keys, now).execute();
  }

  /** The read behind {@link #expired}, with the store's timeout. */
  TypedQuery<String> selectQuery(EntityManager em, Instant now, int limit) {
    return em.createQuery(select, String.class)
        .setParameter(1, now)
        .setMaxResults(limit)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, DashboardSessionRepository.QUERY_TIMEOUT_MS);
  }

  /** The delete behind {@link #delete}, with the store's timeout. */
  Statement deleteStatement(EntityManager em, List<String> keys, Instant now) {
    return em.createStatement(delete)
        .setParameter(1, keys)
        .setParameter(2, now)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, DashboardSessionRepository.QUERY_TIMEOUT_MS);
  }
}
