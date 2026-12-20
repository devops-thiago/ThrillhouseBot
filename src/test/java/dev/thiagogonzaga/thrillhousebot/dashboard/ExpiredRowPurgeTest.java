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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Statement;
import jakarta.persistence.TypedQuery;
import java.time.Instant;
import java.util.List;
import org.hibernate.jpa.SpecHints;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The purge both login tables share reads the expired keys, then deletes only those, each statement
 * with the store's timeout; the real statements run against H2 in {@code DashboardSessionStoreTest}
 * and {@code DashboardSessionQueryTimeoutTest}.
 */
@ExtendWith(MockitoExtension.class)
class ExpiredRowPurgeTest {

  private static final Instant NOW = Instant.parse("2100-01-01T00:00:00Z");
  private static final ExpiredRowPurge PURGE = new ExpiredRowPurge("select keys", "delete keys");

  @Mock EntityManager em;

  @Mock(answer = Answers.RETURNS_SELF)
  TypedQuery<String> select;

  @Mock(answer = Answers.RETURNS_SELF)
  Statement delete;

  @Test
  void deletesTheExpiredKeysItReadWithinTheLimit() {
    when(em.createQuery("select keys", String.class)).thenReturn(select);
    when(select.getResultList()).thenReturn(List.of("a", "b"));
    when(em.createStatement("delete keys")).thenReturn(delete);
    when(delete.execute()).thenReturn(2);

    assertEquals(2, PURGE.purge(em, NOW, 10));

    verify(select).setParameter(1, NOW);
    verify(select).setMaxResults(10);
    verify(select)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, DashboardSessionRepository.QUERY_TIMEOUT_MS);
    verify(delete).setParameter(1, List.of("a", "b"));
    verify(delete).setParameter(2, NOW);
    verify(delete)
        .setHint(SpecHints.HINT_SPEC_QUERY_TIMEOUT, DashboardSessionRepository.QUERY_TIMEOUT_MS);
  }

  @Test
  void runsNoDeleteWhenNothingExpired() {
    when(em.createQuery("select keys", String.class)).thenReturn(select);
    when(select.getResultList()).thenReturn(List.of());

    assertEquals(0, PURGE.purge(em, NOW, 10));

    verify(em, never()).createStatement(anyString());
  }
}
