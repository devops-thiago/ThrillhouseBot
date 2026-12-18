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
import org.junit.jupiter.api.Test;

/**
 * Every public method of {@link DashboardSocketTicketRepository} runs its statements through the
 * package-private builders that {@link DashboardSessionQueryTimeoutTest} checks for the timeout
 * (#23): a method that went back to {@code persist} or an inline query would skip the timeout, and
 * these tests would fail because the builder's query is never executed.
 */
class DashboardSocketTicketRepositoryBuilderTest {

  private static final Instant NOW = Instant.parse("2100-01-01T00:00:00Z");

  private final DashboardSocketTicketRepository repo = spy(new DashboardSocketTicketRepository());

  @SuppressWarnings("unchecked")
  private final TypedQuery<DashboardSocketTicketRow> find = mock(TypedQuery.class);

  private final Query delete = mock(Query.class);

  private static DashboardSocketTicketRow row(Instant expiresAt) {
    var row = new DashboardSocketTicketRow();
    row.ticketHash = "t";
    row.sessionId = "v1:session";
    row.expiresAt = expiresAt;
    return row;
  }

  @Test
  void storeExecutesTheInsertBuilder() {
    var query = mock(Query.class);
    var expires = NOW.plusSeconds(60);
    doReturn(query).when(repo).insertQuery("t", "v1:session", expires);

    repo.store("t", "v1:session", expires);

    verify(query).executeUpdate();
  }

  @Test
  void redeemWinsThroughTheFindAndDeleteBuilders() {
    doReturn(find).when(repo).findQuery("t");
    doReturn(delete).when(repo).deleteRowQuery("t");
    when(find.getSingleResultOrNull()).thenReturn(row(NOW.plusSeconds(60)));
    when(delete.executeUpdate()).thenReturn(1);

    var redemption = repo.redeem("t", NOW);

    assertTrue(redemption.won());
    assertEquals("v1:session", redemption.encryptedSessionId());
    verify(find).getSingleResultOrNull();
    verify(delete).executeUpdate();
  }

  @Test
  void redeemLosesWhenAnotherCallerDeletedTheRowFirst() {
    doReturn(find).when(repo).findQuery("t");
    doReturn(delete).when(repo).deleteRowQuery("t");
    when(find.getSingleResultOrNull()).thenReturn(row(NOW.plusSeconds(60)));
    when(delete.executeUpdate()).thenReturn(0);

    assertFalse(repo.redeem("t", NOW).won());
    verify(delete).executeUpdate();
  }

  @Test
  void redeemOfAnExpiredTicketDeletesItThroughTheDeleteBuilder() {
    doReturn(find).when(repo).findQuery("t");
    doReturn(delete).when(repo).deleteRowQuery("t");
    when(find.getSingleResultOrNull()).thenReturn(row(NOW));
    when(delete.executeUpdate()).thenReturn(1);

    assertFalse(repo.redeem("t", NOW).won());
    verify(delete).executeUpdate();
  }

  @Test
  void redeemWithNoRowRunsNoDelete() {
    doReturn(find).when(repo).findQuery("t");
    when(find.getSingleResultOrNull()).thenReturn(null);

    assertFalse(repo.redeem("t", NOW).won());
    verify(find).getSingleResultOrNull();
    verify(repo, never()).deleteRowQuery(any());
  }

  @Test
  void purgeExpiredReadsAndDeletesThroughTheirBuilders() {
    @SuppressWarnings("unchecked")
    TypedQuery<String> select = mock(TypedQuery.class);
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
