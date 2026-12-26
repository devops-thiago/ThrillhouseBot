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

import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.Optional;
import org.junit.jupiter.api.Test;

@QuarkusTest
class ReviewSessionPersistenceTest extends ReviewSessionTestSupport {

  @Inject ReviewSessionPersistence persistence;

  @Test
  void shouldCreateSessionInTransaction() throws Exception {
    ReviewSession session =
        ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 7, "Title", "sha1");
    session.setStatus(ReviewSession.STATUS_IN_PROGRESS);

    tx.begin();
    persistence.create(session);
    tx.commit();

    ReviewSession loaded = ReviewSession.findById(session.id);
    assertNotNull(loaded);
    assertEquals("owner/repo", loaded.getRepository());
    assertEquals(7, loaded.getPrNumber());
    assertEquals(ReviewSession.STATUS_IN_PROGRESS, loaded.getStatus());
    // create() must assign the unguessable public id used in GitHub-facing links
    assertNotNull(loaded.getPublicId());
    assertEquals(36, loaded.getPublicId().length());
  }

  @Test
  void shouldNoOpUpdateWhenSessionDoesNotExist() {
    assertDoesNotThrow(
        () ->
            persistence.update(
                999_999L, managed -> managed.setStatus(ReviewSession.STATUS_FAILED)));

    // No session may be created as a side effect of updating a missing ID
    assertEquals(0, ReviewSession.count());
  }

  @Test
  void shouldUpdateDetachedSessionById() throws Exception {
    var session = persistSession();
    session.setStatus(ReviewSession.STATUS_COMPLETED);
    session.setCriticalFindings(2);

    persistence.update(
        session.id,
        managed -> {
          managed.setStatus(session.getStatus());
          managed.setCriticalFindings(session.getCriticalFindings());
        });

    ReviewSession loaded = ReviewSession.findById(session.id);
    assertEquals(ReviewSession.STATUS_COMPLETED, loaded.getStatus());
    assertEquals(2, loaded.getCriticalFindings());
  }

  @Test
  void shouldFindLatestPreviousAiResponseForSamePr() throws Exception {
    persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, "{\"v\":1}");
    persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, "{\"v\":2}");
    persistSessionWith("owner/repo", 3, ReviewSession.STATUS_FAILED, "{\"v\":3}");
    persistSessionWith("owner/repo", 4, ReviewSession.STATUS_COMPLETED, "{\"v\":4}");
    var current = persistSessionWith("owner/repo", 3, ReviewSession.STATUS_IN_PROGRESS, null);

    var json =
        persistence.findPreviousAiResponseJson(TestScopes.scope("owner/repo"), 3, current.id);

    assertEquals(Optional.of("{\"v\":2}"), json);
  }

  @Test
  void shouldNotReturnAiResponseOfCurrentSession() throws Exception {
    var current = persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, "{\"v\":1}");

    assertTrue(
        persistence
            .findPreviousAiResponseJson(TestScopes.scope("owner/repo"), 3, current.id)
            .isEmpty());
  }

  @Test
  void shouldReturnEmptyWhenPreviousSessionsHaveNoAiResponse() throws Exception {
    persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, null);
    var current = persistSessionWith("owner/repo", 3, ReviewSession.STATUS_IN_PROGRESS, null);

    assertTrue(
        persistence
            .findPreviousAiResponseJson(TestScopes.scope("owner/repo"), 3, current.id)
            .isEmpty());
  }

  @Test
  void shouldReturnAllPriorAiResponsesNewestFirst() throws Exception {
    persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, "{\"v\":1}");
    persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, "{\"v\":2}");
    persistSessionWith("owner/repo", 3, ReviewSession.STATUS_FAILED, "{\"v\":3}");
    persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, null);
    persistSessionWith("owner/repo", 4, ReviewSession.STATUS_COMPLETED, "{\"v\":4}");
    var current = persistSessionWith("owner/repo", 3, ReviewSession.STATUS_IN_PROGRESS, null);

    var jsons =
        persistence.findAllPriorAiResponseJsons(TestScopes.scope("owner/repo"), 3, current.id);

    assertEquals(java.util.List.of("{\"v\":2}", "{\"v\":1}"), jsons);
  }

  @Test
  void shouldReturnEachPriorRoundsHeadAlignedWithItsResponse() throws Exception {
    var first =
        persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, "{\"v\":1}", "sha-one");
    persistSessionWith("owner/repo", 3, ReviewSession.STATUS_FAILED, "{\"v\":2}", "sha-failed");
    persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, null, "sha-no-response");
    persistSessionWith("owner/repo", 4, ReviewSession.STATUS_COMPLETED, "{\"v\":3}", "sha-other");
    var second =
        persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, "{\"v\":4}", "sha-two");
    var current =
        persistSessionWith("owner/repo", 3, ReviewSession.STATUS_IN_PROGRESS, null, "sha-now");

    assertEquals(
        java.util.List.of("{\"v\":4}", "{\"v\":1}"),
        persistence.findAllPriorAiResponseJsons(TestScopes.scope("owner/repo"), 3, current.id));
    assertEquals(
        java.util.List.of("sha-two", "sha-one"),
        persistence.findAllPriorCommitShas(TestScopes.scope("owner/repo"), 3, current.id));
    assertEquals(
        java.util.List.of(startedAt(second), startedAt(first)),
        persistence.findAllPriorStartTimes(TestScopes.scope("owner/repo"), 3, current.id));
    assertEquals(
        java.util.List.of(second.id, first.id),
        persistence.findAllPriorIds(TestScopes.scope("owner/repo"), 3, current.id));
  }

  /**
   * A session that stored no response has its start too: its findings' rows may name it (#1897).
   */
  @Test
  void aSessionsStartIsKnownWhateverBecameOfIt() throws Exception {
    var failed =
        persistSessionWith("owner/repo", 3, ReviewSession.STATUS_FAILED, null, "sha-failed");

    assertEquals(startedAt(failed), persistence.findStartTime(failed.id));
    assertNull(persistence.findStartTime(failed.id + 1000));
  }

  @Test
  void completedDegradedRoundsStayInPriorHistoryWhileSupersededAndSkippedStayOut()
      throws Exception {
    persistSessionWith(
        "owner/repo", 9, ReviewSession.STATUS_COMPLETED_DEGRADED, "{\"v\":10}", "sha-deg");
    persistSessionWith("owner/repo", 9, ReviewSession.STATUS_SUPERSEDED, "{\"v\":11}", "sha-sup");
    persistSessionWith("owner/repo", 9, ReviewSession.STATUS_SKIPPED, "{\"v\":12}", "sha-skip");
    var current =
        persistSessionWith("owner/repo", 9, ReviewSession.STATUS_IN_PROGRESS, null, "sha-now");

    assertEquals(
        Optional.of("{\"v\":10}"),
        persistence.findPreviousAiResponseJson(TestScopes.scope("owner/repo"), 9, current.id));
    assertEquals(
        java.util.List.of("{\"v\":10}"),
        persistence.findAllPriorAiResponseJsons(TestScopes.scope("owner/repo"), 9, current.id));
  }

  /**
   * A round ended its duration after it started, and no later than the next review of the pull
   * request started, whatever became of that one (#1916).
   */
  @Test
  void aRoundsEndIsItsDurationAfterItsStartAndNoLaterThanTheNextReview() throws Exception {
    var start = java.time.Instant.parse("2026-01-01T12:00:00Z");
    persistTimed(3, ReviewSession.STATUS_COMPLETED, "{}", start, 60_000);
    persistTimed(3, ReviewSession.STATUS_COMPLETED, "{}", start.plusSeconds(600), 90_000);
    persistTimed(4, ReviewSession.STATUS_FAILED, null, start.plusSeconds(610), 0);
    persistTimed(3, ReviewSession.STATUS_FAILED, null, start.plusSeconds(630), 0);
    persistTimed(3, ReviewSession.STATUS_COMPLETED, "{}", start.plusSeconds(900), 0);
    persistTimed(3, ReviewSession.STATUS_COMPLETED, "{}", null, 60_000);
    var current =
        persistTimed(3, ReviewSession.STATUS_IN_PROGRESS, null, start.plusSeconds(1200), 0);

    assertEquals(
        java.util.Arrays.asList(null, null, start.plusSeconds(630), start.plusSeconds(60)),
        persistence.findAllPriorEndTimes(TestScopes.scope("owner/repo"), 3, current.id));
  }

  private ReviewSession persistTimed(
      int prNumber, String status, String json, java.time.Instant start, long durationMs)
      throws Exception {
    var session = persistSessionWith("owner/repo", prNumber, status, json);
    tx.begin();
    ReviewSession stored = ReviewSession.findById(session.id);
    stored.setTimestamp(start);
    stored.setDurationMs(durationMs);
    tx.commit();
    return session;
  }

  /** The start time as the database holds it, which may be coarser than the one set. */
  private static java.time.Instant startedAt(ReviewSession session) {
    ReviewSession stored = ReviewSession.findById(session.id);
    return stored.getTimestamp();
  }

  @Test
  void shouldReturnEmptyListWhenNoPriorSessions() throws Exception {
    var current = persistSessionWith("owner/repo", 3, ReviewSession.STATUS_COMPLETED, "{\"v\":1}");

    assertTrue(
        persistence
            .findAllPriorAiResponseJsons(TestScopes.scope("owner/repo"), 3, current.id)
            .isEmpty());
  }

  @Test
  void priorRoundsFollowTheRepositoryIdNotItsName() throws Exception {
    var scope = TestScopes.scope("owner/repo");
    persistSessionIn(scope, "owner/old-name", ReviewSession.STATUS_COMPLETED, "{\"v\":1}");
    persistSessionIn(
        new RepoScope(2L, scope.repositoryId()),
        "owner/repo",
        ReviewSession.STATUS_COMPLETED,
        "{\"other installation\":1}");
    persistSessionIn(null, "owner/repo", ReviewSession.STATUS_COMPLETED, "{\"unmatched\":1}");
    var current = persistSessionIn(scope, "owner/repo", ReviewSession.STATUS_IN_PROGRESS, null);

    assertEquals(
        java.util.List.of("{\"v\":1}"),
        persistence.findAllPriorAiResponseJsons(scope, 3, current.id),
        "a rename keeps the history; another installation and an unmatched row never join it");
  }

  /** A session of PR 3 stored under {@code scope}, or with no scope at all when it is null. */
  private ReviewSession persistSessionIn(
      RepoScope scope, String repository, String status, String aiResponseJson) throws Exception {
    tx.begin();
    var session = ReviewSession.create(TestScopes.scope(repository), repository, 3, "PR", "abc");
    if (scope == null) {
      session.installationId = null;
      session.repositoryId = null;
    } else {
      session.setScope(scope);
    }
    session.setStatus(status);
    session.setAiResponseJson(aiResponseJson);
    session.persist();
    session.flush();
    tx.commit();
    return session;
  }

  private ReviewSession persistSession() throws Exception {
    tx.begin();
    ReviewSession session =
        ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 3, "PR", "abc");
    session.persist();
    session.flush();
    tx.commit();
    return session;
  }

  private ReviewSession persistSessionWith(
      String repository, int prNumber, String status, String aiResponseJson) throws Exception {
    return persistSessionWith(repository, prNumber, status, aiResponseJson, "abc");
  }

  private ReviewSession persistSessionWith(
      String repository, int prNumber, String status, String aiResponseJson, String commitSha)
      throws Exception {
    tx.begin();
    ReviewSession session =
        ReviewSession.create(TestScopes.scope(repository), repository, prNumber, "PR", commitSha);
    session.setStatus(status);
    session.setAiResponseJson(aiResponseJson);
    session.persist();
    session.flush();
    tx.commit();
    return session;
  }
}
