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

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.UserTransaction;
import java.time.Instant;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The HQL inserts of both repositories (#23) still fail on a duplicate primary key, as the {@code
 * persist} they replaced did, and the failed insert leaves the first row as it was: a colliding
 * hash can never overwrite another login's session or ticket.
 *
 * <p>The clock starts in 2100 so the real {@link DashboardSessionPurge} never sees these rows as
 * expired.
 */
@QuarkusTest
class DashboardSessionDuplicateKeyTest {

  private static final Instant START = Instant.parse("2100-01-01T00:00:00Z");
  private static final String HASH = "d".repeat(64);

  @Inject DashboardSessionRepository sessions;
  @Inject DashboardSocketTicketRepository tickets;
  @Inject UserTransaction tx;

  @AfterEach
  void cleanup() throws Exception {
    tx.begin();
    DashboardSessionRow.deleteById(HASH);
    DashboardSocketTicketRow.deleteById(HASH);
    tx.commit();
  }

  @Test
  void aSecondSessionWithTheSameHashFailsAndLeavesTheFirstRow() {
    var expires = START.plusSeconds(3600);
    sessions.store(HASH, "first", "v1:first-token", "first-avatar", "First", START, expires);
    var secondCreated = START.plusSeconds(1);
    var secondExpires = START.plusSeconds(7200);

    var thrown =
        assertThrows(
            RuntimeException.class,
            () ->
                sessions.store(
                    HASH,
                    "second",
                    "v1:second-token",
                    "second-avatar",
                    "Second",
                    secondCreated,
                    secondExpires));
    assertConstraintViolation(thrown);

    var row = sessions.find(HASH);
    assertNotNull(row);
    assertEquals("first", row.login);
    assertEquals("v1:first-token", row.accessToken);
    assertEquals("first-avatar", row.avatarUrl);
    assertEquals("First", row.displayName);
    assertEquals(START, row.createdAt);
    assertEquals(expires, row.expiresAt);
  }

  @Test
  void aSecondTicketWithTheSameHashFailsAndLeavesTheFirstRow() throws Exception {
    var expires = START.plusSeconds(60);
    tickets.store(HASH, "v1:first-session", expires);
    var secondExpires = START.plusSeconds(120);

    var thrown =
        assertThrows(
            RuntimeException.class, () -> tickets.store(HASH, "v1:second-session", secondExpires));
    assertConstraintViolation(thrown);

    tx.begin();
    try {
      DashboardSocketTicketRow row = DashboardSocketTicketRow.findById(HASH);
      assertNotNull(row);
      assertEquals("v1:first-session", row.sessionId);
      assertEquals(expires, row.expiresAt);
    } finally {
      tx.commit();
    }
  }

  /** The failure is the database's primary-key violation, not some unrelated error. */
  private static void assertConstraintViolation(Throwable thrown) {
    for (var t = thrown; t != null; t = t.getCause()) {
      if (t instanceof ConstraintViolationException) {
        return;
      }
    }
    fail("expected a ConstraintViolationException in the cause chain", thrown);
  }
}
