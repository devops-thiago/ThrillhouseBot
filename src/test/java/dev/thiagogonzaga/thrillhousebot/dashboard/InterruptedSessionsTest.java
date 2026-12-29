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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions.Interrupted;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import dev.thiagogonzaga.thrillhousebot.review.InterruptedReviewRerun;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.ObserverMethod;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Which stored sessions count as interrupted, and that one of them is run again once (#1879). */
@QuarkusTest
class InterruptedSessionsTest extends ReviewSessionTestSupport {

  private static final String REPOSITORY = "owner/repo";
  private static final RepoScope SCOPE = TestScopes.scope(REPOSITORY);
  private static final int PR = 7;

  /** Whole milliseconds: the timestamp column keeps no nanoseconds, which Linux clocks have. */
  private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);

  private static final Instant DAY_AGO = NOW.minus(Duration.ofDays(1));

  @Inject InterruptedSessions sessions;

  @Inject ReviewSessionPersistence persistence;

  @Inject BeanManager beans;

  private static ReviewSession session(RepoScope scope, int prNumber) {
    return ReviewSession.create(scope, REPOSITORY, prNumber, "Title", "head");
  }

  private ReviewSession store(ReviewSession session, Consumer<ReviewSession> state)
      throws Exception {
    tx.begin();
    state.accept(session);
    session.persistAndFlush();
    tx.commit();
    return session;
  }

  private ReviewSession store(Consumer<ReviewSession> state) throws Exception {
    return store(session(SCOPE, PR), state);
  }

  private static void interrupted(ReviewSession session) {
    failed(session, FailureCategory.INTERRUPTED_SHUTDOWN);
    session.setStartedBy(ReviewStart.EVENT);
  }

  private static void failed(ReviewSession session, FailureCategory category) {
    session.setStatus(ReviewSession.STATUS_FAILED);
    session.setFailureCategory(category);
  }

  private static void completed(ReviewSession session) {
    session.setStatus(ReviewSession.STATUS_COMPLETED);
    session.setAiResponseJson("{}");
  }

  private static List<Long> ids(List<Interrupted> found) {
    return found.stream().map(Interrupted::id).toList();
  }

  @Test
  void theSessionsLeftInProgressAreMarkedBeforeTheRerunsLookForThem() {
    var observers =
        beans.resolveObserverMethods(new StartupEvent()).stream()
            .map(ObserverMethod::getBeanClass)
            .toList();

    var marked = observers.indexOf(InterruptedSessionReconciler.class);
    assertTrue(marked >= 0);
    assertTrue(observers.indexOf(InterruptedReviewRerun.class) > marked, observers::toString);
  }

  @Test
  void onlyInterruptedSessionsAreFoundNewestFirst() throws Exception {
    var first = store(InterruptedSessionsTest::interrupted);
    var posted = store(s -> failed(s, FailureCategory.INTERRUPTED_AFTER_POSTING));
    store(s -> failed(s, FailureCategory.AI_ERROR));
    store(s -> failed(s, FailureCategory.GITHUB_API));
    store(InterruptedSessionsTest::completed);
    store(s -> {});

    assertEquals(List.of(posted.id, first.id), ids(sessions.since(DAY_AGO, 10)));
  }

  @Test
  void anOldSessionIsNotFoundAndTheNewestAreTakenFirst() throws Exception {
    store(
        s -> {
          interrupted(s);
          s.setTimestamp(DAY_AGO.minusSeconds(1));
        });
    store(InterruptedSessionsTest::interrupted);
    var newest = store(InterruptedSessionsTest::interrupted);

    assertEquals(2, sessions.since(DAY_AGO, 10).size());
    assertEquals(List.of(newest.id), ids(sessions.since(DAY_AGO, 1)));
  }

  @Test
  void aRowWithNoIdsIsLeftOut() throws Exception {
    store(
        s -> {
          interrupted(s);
          s.setPublicId(null);
        });
    store(
        s -> {
          interrupted(s);
          s.installationId = null;
        });
    store(
        s -> {
          interrupted(s);
          s.repositoryId = null;
        });

    assertEquals(List.of(), sessions.since(DAY_AGO, 10));
  }

  @Test
  void aSessionIsReadWithWhatNamesItsReview() throws Exception {
    var stored =
        store(
            s -> {
              interrupted(s);
              s.setStartedBy(ReviewStart.COMMAND);
              s.setAiResponseJson("{\"findings\":[]}");
            });

    var found = sessions.since(DAY_AGO, 10).getFirst();

    assertEquals("owner", found.owner());
    assertEquals("repo", found.repo());
    assertEquals(PR, found.prNumber());
    assertEquals(SCOPE, found.scope());
    assertEquals("head", found.commitSha());
    assertEquals(stored.getPublicId(), found.publicId());
    assertEquals("{\"findings\":[]}", found.aiResponseJson());
    assertTrue(found.byCommand());
    assertFalse(found.isRerun());
  }

  @Test
  void aCommandInterruptedBeforeItReadTheHeadHasABlankOne() throws Exception {
    store(
        s -> {
          failed(s, FailureCategory.INTERRUPTED_SHUTDOWN);
          s.setCommitSha(null);
        });

    var found = sessions.since(DAY_AGO, 10).getFirst();

    assertEquals("", found.commitSha());
    assertNull(found.startedBy());
    assertFalse(found.byCommand());
  }

  @Test
  void aSessionIsUnsettledUntilALaterRoundFinishes() throws Exception {
    store(InterruptedSessionsTest::interrupted);
    store(InterruptedSessionsTest::completed);
    var first = store(InterruptedSessionsTest::interrupted);
    store(s -> failed(s, FailureCategory.AI_ERROR));
    var second = store(InterruptedSessionsTest::interrupted);
    store(session(SCOPE, PR + 1), InterruptedSessionsTest::interrupted);
    store(
        session(new RepoScope(2L, SCOPE.repositoryId()), PR), InterruptedSessionsTest::interrupted);

    assertEquals(List.of(first.id, second.id), ids(sessions.unsettled(SCOPE, PR)));

    store(
        s -> {
          completed(s);
          s.setStatus(ReviewSession.STATUS_COMPLETED_DEGRADED);
        });
    assertEquals(List.of(), sessions.unsettled(SCOPE, PR));
  }

  @Test
  void theNextReviewOfThePullRequestIsTheOneThatCounts() throws Exception {
    store(InterruptedSessionsTest::interrupted);
    var session = sessions.since(DAY_AGO, 1).getFirst();
    store(session(SCOPE, PR + 1), InterruptedSessionsTest::completed);
    assertTrue(sessions.nextStart(session).isEmpty());

    var next = store(InterruptedSessionsTest::completed);
    store(InterruptedSessionsTest::completed);

    assertEquals(
        next.getTimestamp().toEpochMilli(), sessions.nextStart(session).get().toEpochMilli());
  }

  @Test
  void theNextReviewThatEndedBoundsASession() throws Exception {
    store(InterruptedSessionsTest::interrupted);
    var session = sessions.since(DAY_AGO, 1).getFirst();

    store(s -> {});
    assertTrue(sessions.nextEndedStart(session).isEmpty());

    var next = store(InterruptedSessionsTest::completed);
    assertEquals(
        next.getTimestamp().toEpochMilli(), sessions.nextEndedStart(session).get().toEpochMilli());
  }

  @Test
  void theSessionsOfThisProcessOnAHeadAreFoundByItsOwnClock() throws Exception {
    store(s -> s.setTimestamp(NOW.minusSeconds(1)));
    store(s -> s.setCommitSha("other"));
    store(session(new RepoScope(2L, SCOPE.repositoryId()), PR), s -> {});
    store(session(new RepoScope(SCOPE.installationId(), 9L), PR), s -> {});
    var running = store(session(SCOPE, PR + 1), s -> s.setTimestamp(NOW));

    assertEquals(List.of(running.getPublicId()), sessions.createdSince(SCOPE, "head", NOW));
  }

  @Test
  void anInterruptedReviewIsRunAgainOnceHoweverOftenItIsAsked() throws Exception {
    var interrupted = store(InterruptedSessionsTest::interrupted);
    var rerun = session(SCOPE, PR);

    assertTrue(sessions.claim(rerun, interrupted.getPublicId()));
    assertFalse(sessions.claim(session(SCOPE, PR), interrupted.getPublicId()));

    ReviewSession stored = ReviewSession.findById(rerun.id);
    assertEquals(ReviewSession.STATUS_IN_PROGRESS, stored.getStatus());
    assertEquals(ReviewStart.RESTART.wireName(), stored.getStartedBy());
    assertNotEquals(interrupted.getPublicId(), stored.getPublicId());
    assertEquals(36, stored.getPublicId().length());

    // The re-run is interrupted in its turn: it is told from a first run.
    tx.begin();
    ReviewSession.<ReviewSession>findById(rerun.id)
        .setFailureCategory(FailureCategory.INTERRUPTED_SHUTDOWN);
    tx.commit();
    assertTrue(sessions.since(DAY_AGO, 1).getFirst().isRerun());
  }

  @Test
  void aSecondClaimThatDidNotSeeTheFirstIsStoppedByTheDatabase() throws Exception {
    var interrupted = store(InterruptedSessionsTest::interrupted);
    // What two processes would do at once: both found no later review.
    var other = session(SCOPE, PR);
    other.setPublicId(InterruptedSessions.rerunId(interrupted.getPublicId()));
    store(other, s -> s.setPrNumber(PR + 1));

    var late = session(SCOPE, PR);
    var interruptedId = interrupted.getPublicId();

    assertThrows(RuntimeException.class, () -> sessions.claim(late, interruptedId));
    assertEquals(2, ReviewSession.count());
  }

  @Test
  void anUnknownSessionIsNotRunAgain() {
    assertFalse(sessions.claim(session(SCOPE, PR), "gone"));
    assertEquals(0, ReviewSession.count());
  }

  @Test
  void whatReachedThePullRequestIsAnEarlierRoundOfTheNextReview() throws Exception {
    var interrupted =
        store(
            s -> {
              interrupted(s);
              s.setAiResponseJson("{\"all\":1}");
            });
    assertEquals(List.of(), persistence.findAllPriorAiResponseJsons(SCOPE, PR, -1));

    sessions.recordPosted(interrupted.id, "{\"posted\":1}");

    assertEquals(List.of("{\"posted\":1}"), persistence.findAllPriorAiResponseJsons(SCOPE, PR, -1));
    assertEquals(List.of("head"), persistence.findAllPriorCommitShas(SCOPE, PR, -1));
    assertEquals(List.of(interrupted.id), persistence.findAllPriorIds(SCOPE, PR, -1));
    ReviewSession stored = ReviewSession.findById(interrupted.id);
    assertEquals(ReviewSession.STATUS_FAILED, stored.getStatus());
    assertEquals(FailureCategory.INTERRUPTED_AFTER_POSTING.wireName(), stored.getFailureCategory());
    assertEquals(InterruptedSessions.POSTED_ERROR_MESSAGE, stored.getErrorMessage());
    assertEquals(List.of(), sessions.unsettled(SCOPE, PR));
  }
}
