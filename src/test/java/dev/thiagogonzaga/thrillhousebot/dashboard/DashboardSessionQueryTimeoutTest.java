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

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.Query;
import jakarta.transaction.UserTransaction;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Every read, delete and insert of the dashboard session store's two repositories is built through
 * a package-private builder that carries the 5 s client-side timeout (#23): the timeout is asserted
 * on each builder inside a transaction, so every statement of these tables must go through one.
 */
@QuarkusTest
class DashboardSessionQueryTimeoutTest {

  private static final Instant START = Instant.parse("2100-01-01T00:00:00Z");

  @Inject DashboardSessionRepository sessions;
  @Inject DashboardSocketTicketRepository tickets;
  @Inject UserTransaction tx;

  @Test
  void everySessionRepositoryQueryCarriesTheTimeout() throws Exception {
    tx.begin();
    try {
      assertEquals(5000, hint(sessions.findQuery("any-hash")), "findQuery (sessions)");
      assertEquals(
          5000, hint(sessions.deleteByHashQuery("any-hash")), "deleteByHashQuery (sessions)");
      assertEquals(
          5000,
          hint(
              DashboardSessionRepository.EXPIRED.selectQuery(
                  sessions.getEntityManager(), START, 10)),
          "expired select (sessions)");
      assertEquals(
          5000,
          hint(
              DashboardSessionRepository.EXPIRED.deleteStatement(
                  sessions.getEntityManager(), List.of("any-hash"), START)),
          "expired delete (sessions)");
      assertEquals(
          5000,
          hint(sessions.liveExpiriesQuery(List.of("any-hash"), START)),
          "liveExpiriesQuery (sessions)");
      assertEquals(
          5000,
          hint(
              sessions.insertQuery(
                  "any-hash",
                  "octocat",
                  "v1:any-token",
                  "",
                  "Octocat",
                  START,
                  START.plusSeconds(60))),
          "insertQuery (sessions)");
    } finally {
      tx.commit();
    }
  }

  @Test
  void everyTicketRepositoryQueryCarriesTheTimeout() throws Exception {
    tx.begin();
    try {
      assertEquals(5000, hint(tickets.findQuery("any-hash")), "findQuery (tickets)");
      assertEquals(5000, hint(tickets.deleteRowQuery("any-hash")), "deleteRowQuery (tickets)");
      assertEquals(
          5000,
          hint(
              DashboardSocketTicketRepository.EXPIRED.selectQuery(
                  tickets.getEntityManager(), START, 10)),
          "expired select (tickets)");
      assertEquals(
          5000,
          hint(
              DashboardSocketTicketRepository.EXPIRED.deleteStatement(
                  tickets.getEntityManager(), List.of("any-hash"), START)),
          "expired delete (tickets)");
      assertEquals(
          5000,
          hint(tickets.insertQuery("any-hash", "v1:any-session-id", START.plusSeconds(60))),
          "insertQuery (tickets)");
    } finally {
      tx.commit();
    }
  }

  /** The JPA hint the repositories must set: Hibernate converts it from milliseconds. */
  private static Integer hint(Query query) {
    return (Integer) query.getHints().get("jakarta.persistence.query.timeout");
  }
}
