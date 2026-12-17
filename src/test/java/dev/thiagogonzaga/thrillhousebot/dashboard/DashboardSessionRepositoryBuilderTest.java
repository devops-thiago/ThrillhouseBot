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

import jakarta.persistence.Query;
import jakarta.persistence.TypedQuery;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Every public method of {@link DashboardSessionRepository} runs its statement through the
 * package-private builder that {@link DashboardSessionQueryTimeoutTest} checks for the timeout
 * (#23): a method that went back to {@code persist} or an inline query would skip the timeout, and
 * these tests would fail because the builder's query is never executed.
 */
class DashboardSessionRepositoryBuilderTest {

  private static final Instant NOW = Instant.parse("2100-01-01T00:00:00Z");

  private final DashboardSessionRepository repo = spy(new DashboardSessionRepository());

  @Test
  void storeExecutesTheInsertBuilder() {
    var query = mock(Query.class);
    var expires = NOW.plusSeconds(60);
    doReturn(query)
        .when(repo)
        .insertQuery("h", "octocat", "v1:token", "avatar", "Octocat", NOW, expires);

    repo.store("h", "octocat", "v1:token", "avatar", "Octocat", NOW, expires);

    verify(query).executeUpdate();
  }

  @Test
  void findReadsThroughTheFindBuilder() {
    @SuppressWarnings("unchecked")
    TypedQuery<DashboardSessionRow> query = mock(TypedQuery.class);
    var row = new DashboardSessionRow();
    doReturn(query).when(repo).findQuery("h");
    when(query.getSingleResultOrNull()).thenReturn(row);

    assertSame(row, repo.find("h"));
    verify(query).getSingleResultOrNull();
  }

  @Test
  void deleteByHashExecutesTheDeleteBuilder() {
    var query = mock(Query.class);
    doReturn(query).when(repo).deleteByHashQuery("h");
    when(query.executeUpdate()).thenReturn(1, 0);

    assertTrue(repo.deleteByHash("h"), "one row deleted");
    assertFalse(repo.deleteByHash("h"), "no row deleted");
    verify(query, times(2)).executeUpdate();
  }

  @Test
  void liveExpiriesReadsThroughItsBuilder() {
    @SuppressWarnings("unchecked")
    TypedQuery<Object[]> query = mock(TypedQuery.class);
    var hashes = Set.of("a", "b");
    var expiry = NOW.plusSeconds(60);
    doReturn(query).when(repo).liveExpiriesQuery(hashes, NOW);
    when(query.getResultList()).thenReturn(List.<Object[]>of(new Object[] {"a", expiry}));

    assertEquals(Map.of("a", expiry), repo.liveExpiries(hashes, NOW));
    verify(query).getResultList();
  }

  @Test
  void purgeExpiredReadsAndDeletesThroughTheirBuilders() {
    @SuppressWarnings("unchecked")
    TypedQuery<String> select = mock(TypedQuery.class);
    var delete = mock(Query.class);
    doReturn(select).when(repo).expiredHashesQuery(NOW, 10);
    when(select.getResultList()).thenReturn(List.of("a", "b"));
    doReturn(delete).when(repo).deleteExpiredQuery(List.of("a", "b"), NOW);
    when(delete.executeUpdate()).thenReturn(2);

    assertEquals(2, repo.purgeExpired(NOW, 10));
    verify(select).getResultList();
    verify(delete).executeUpdate();
  }

  @Test
  void purgeExpiredWithNothingExpiredRunsNoDelete() {
    @SuppressWarnings("unchecked")
    TypedQuery<String> select = mock(TypedQuery.class);
    doReturn(select).when(repo).expiredHashesQuery(NOW, 10);
    when(select.getResultList()).thenReturn(List.of());

    assertEquals(0, repo.purgeExpired(NOW, 10));
    verify(repo, never()).deleteExpiredQuery(any(), any());
  }
}
