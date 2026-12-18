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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient.GitCommit;
import dev.thiagogonzaga.thrillhousebot.github.GitHubInstallationClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads.InstallationRepository;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.review.FindingFeedback;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearning;
import dev.thiagogonzaga.thrillhousebot.webhook.PausedPr;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Fills the installation and repository id of rows stored before #1220, against the real schema.
 * GitHub is mocked: installation 10 belongs to {@code acme} and can access {@code acme/app} (id
 * 100); installation 20 belongs to {@code other}. Commit {@link #SHA} is in both repositories;
 * every other commit is absent.
 */
@QuarkusTest
class ScopeBackfillTest extends ReviewSessionTestSupport {

  private static final RepoScope ACME_APP = new RepoScope(10L, 100L);

  /** When the mocked repositories were created: before every row these tests store. */
  private static final Instant CREATED = Instant.parse("2020-01-01T00:00:00Z");

  /** A commit both mocked repositories hold. */
  private static final String SHA = sha('a');

  /** A commit of a deleted repository: in neither mocked repository. */
  private static final String DELETED_SHA = sha('d');

  @Inject ScopeBackfillStore store;
  @Inject EntityManager em;

  private final GitHubAuthClient authClient = mock(GitHubAuthClient.class);
  private final GitHubTokenReads tokenReads = mock(GitHubTokenReads.class);
  private final GitHubInstallationClient installationClient = mock(GitHubInstallationClient.class);
  private final GitHubGitDataClient gitData = mock(GitHubGitDataClient.class);
  private ScopeBackfill backfill;
  private long commentId;

  @BeforeEach
  void setUp() {
    backfill = backfill(ScopeBackfillCommits.MAX_LOOKUPS_PER_START);
    when(gitData.getCommit(anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenThrow(new NotFoundException());
    present("Bearer acme", "acme", "app", SHA);
    present("Bearer other", "other", "lib", SHA);
    when(authClient.getAuthHeader(10L)).thenReturn("Bearer acme");
    when(authClient.getAuthHeader(20L)).thenReturn("Bearer other");
    when(authClient.listInstallationIds()).thenReturn(List.of(10L, 20L));
    when(tokenReads.installationRepositories("Bearer acme"))
        .thenReturn(repositories(new Repo(100L, "acme", "app")));
    when(tokenReads.installationRepositories("Bearer other"))
        .thenReturn(repositories(new Repo(200L, "other", "lib")));
  }

  @AfterEach
  void cleanUp() throws Exception {
    tx.begin();
    PausedPr.deleteAll();
    FindingFeedback.deleteAll();
    ReviewLearning.deleteAll();
    tx.commit();
  }

  @Test
  void aMatchedRepositoryHasEveryUnscopedRowFilled() throws Exception {
    var session = legacySession("Acme/App");
    legacyPause("acme/app", 7);
    legacyFeedback("ACME/app");
    legacyLearning(10L, "acme/app");
    legacyLearning(99L, "acme/app");

    var result = backfill.backfill();

    assertEquals(new ScopeBackfill.Result(1, 0, 4), result);
    ReviewSession filled = ReviewSession.findById(session.id);
    assertEquals(10L, filled.getInstallationId());
    assertEquals(100L, filled.getRepositoryId());
    assertEquals(0, PausedPr.count("installationId is null"));
    assertEquals(1, PausedPr.count("installationId = 10 and repositoryId = 100"));
    assertEquals(0, FindingFeedback.count("installationId is null"));
    assertEquals(
        1,
        ReviewLearning.count("repositoryId is null"),
        "a learning of another installation is not moved into this one");
  }

  @Test
  void rowsOlderThanTheMatchedRepositoryBelongToADeletedOneAndStayHidden() throws Exception {
    // acme/app was deleted and created again under the same name after these rows were stored.
    var older = legacySession("acme/app");
    legacyPause("acme/app", 7);
    legacyFeedback("acme/app");
    legacyLearning(10L, "acme/app");
    when(tokenReads.installationRepositories("Bearer acme"))
        .thenReturn(repositories(new Repo(100L, "acme", "app", Instant.now().plusSeconds(60))));

    assertEquals(new ScopeBackfill.Result(1, 0, 1), backfill.backfill());
    ReviewSession hidden = ReviewSession.findById(older.id);
    assertNull(hidden.getInstallationId());
    assertNull(hidden.getRepositoryId());
    assertEquals(1, FindingFeedback.count("installationId is null"));
    assertEquals(1, ReviewLearning.count("repositoryId is null"));
    // A pause stores no time and only holds reviews back, so it still follows the name.
    assertEquals(1, PausedPr.count("installationId = 10 and repositoryId = 100"));
    verifyNoInteractions(gitData);
  }

  @Test
  void aRepositoryRenamedIntoADeletedOnesNameDoesNotTakeItsRows() throws Exception {
    // acme/app (a deleted repository) stored these rows; acme/other, created in 2020, was then
    // renamed to acme/app. Its creation date precedes the rows, but the reviewed commit is not
    // one of its own.
    var older = legacySession("acme/app", DELETED_SHA, 1, Instant.now());
    legacyFeedback("acme/app");
    legacyLearning(10L, "acme/app");
    when(tokenReads.installationRepositories("Bearer acme"))
        .thenReturn(repositories(new Repo(200L, "acme", "app")));

    assertEquals(new ScopeBackfill.Result(1, 0, 0), backfill.backfill());

    ReviewSession hidden = ReviewSession.findById(older.id);
    assertNull(hidden.getInstallationId());
    assertNull(hidden.getRepositoryId());
    assertEquals(1, FindingFeedback.count("installationId is null"));
    assertEquals(1, ReviewLearning.count("repositoryId is null"));
    verify(gitData).getCommit("Bearer acme", ACCEPT, "acme", "app", DELETED_SHA);
  }

  @Test
  void aRenamedRepositoryReachedThroughTheRedirectNeedsItsCommitToo() throws Exception {
    var deleted = legacySession("acme/old-name", DELETED_SHA, 1, Instant.now());
    var genuine = legacySession("acme/old-name");
    redirect("old-name", 100L);

    assertEquals(new ScopeBackfill.Result(1, 0, 1), backfill.backfill());
    assertNull(ReviewSession.<ReviewSession>findById(deleted.id).getRepositoryId());
    assertEquals(100L, ReviewSession.<ReviewSession>findById(genuine.id).getRepositoryId());
    // Looked up under the repository's current name, not the one the rows were stored under.
    verify(gitData).getCommit("Bearer acme", ACCEPT, "acme", "app", DELETED_SHA);
    verify(gitData, never())
        .getCommit(anyString(), anyString(), anyString(), eq("old-name"), anyString());
  }

  @Test
  void aCommitLookupFailureLeavesTheRowsHiddenUntilTheNextStart() throws Exception {
    var session = legacySession("acme/app");
    legacyFeedback("acme/app");
    doThrow(new WebApplicationException(503))
        .doThrow(new IllegalStateException("timeout"))
        .doReturn(new GitCommit(SHA, null))
        .when(gitData)
        .getCommit("Bearer acme", ACCEPT, "acme", "app", SHA);

    assertEquals(new ScopeBackfill.Result(1, 0, 0), backfill.backfill());
    assertEquals(new ScopeBackfill.Result(1, 0, 0), backfill.backfill());
    assertNull(ReviewSession.<ReviewSession>findById(session.id).getRepositoryId());
    assertEquals(1, FindingFeedback.count("installationId is null"));

    assertEquals(new ScopeBackfill.Result(1, 0, 2), backfill.backfill());
    assertEquals(1, ReviewSession.count("id = ?1 and repositoryId = 100", session.id));
  }

  @Test
  void aCommitGitHubReturnsUnderAnotherShaOrNoneDoesNotVerify() throws Exception {
    legacySession("acme/app", sha('b'), 1, Instant.now());
    legacySession("acme/app", sha('c'), 2, Instant.now());
    doReturn(new GitCommit(sha('e'), null))
        .when(gitData)
        .getCommit("Bearer acme", ACCEPT, "acme", "app", sha('b'));
    doReturn(null).when(gitData).getCommit("Bearer acme", ACCEPT, "acme", "app", sha('c'));

    assertEquals(new ScopeBackfill.Result(1, 0, 0), backfill.backfill());
    assertEquals(2, ReviewSession.count("installationId is null"));
  }

  @Test
  void aSessionWithoutAFullCommitShaIsNeverLookedUp() throws Exception {
    legacySession("acme/app", "sha", 1, Instant.now());
    legacySession("acme/app", SHA.toUpperCase(Locale.ROOT), 2, Instant.now());
    legacySession("acme/app", null, 3, Instant.now());

    assertEquals(new ScopeBackfill.Result(1, 0, 0), backfill.backfill());
    assertEquals(3, ReviewSession.count("installationId is null"));
    verifyNoInteractions(gitData);
  }

  @Test
  void theInjectedLookupLooksUpEveryCommitOfTwoRepositoriesWithinItsAllowance() throws Exception {
    backfill =
        new ScopeBackfill(
            store, authClient, tokenReads, installationClient, new ScopeBackfillCommits(gitData));
    legacySession("acme/app");
    legacySession("other/lib");

    assertEquals(new ScopeBackfill.Result(2, 0, 2), backfill.backfill());
    assertEquals(1, ReviewSession.count("installationId = 10 and repositoryId = 100"));
    assertEquals(1, ReviewSession.count("installationId = 20 and repositoryId = 200"));
  }

  @Test
  void eachRepositoryAndCommitIsLookedUpOnce() throws Exception {
    legacySession("acme/app");
    legacySession("Acme/App", SHA, 2, Instant.now());
    legacySession("acme/old-name");
    redirect("old-name", 100L);

    assertEquals(new ScopeBackfill.Result(2, 0, 3), backfill.backfill());
    verify(gitData, times(1))
        .getCommit(anyString(), anyString(), anyString(), anyString(), anyString());
  }

  @Test
  void theCommitLookupsOfOneStartAreCappedAndTheRestWait() throws Exception {
    backfill = backfill(2);
    for (var c : List.of('1', '2', '3')) {
      legacySession("acme/app", sha(c), 1, Instant.now());
      present("Bearer acme", "acme", "app", sha(c));
    }

    assertEquals(new ScopeBackfill.Result(1, 0, 2), backfill.backfill());
    verify(gitData, times(2))
        .getCommit(anyString(), anyString(), anyString(), anyString(), anyString());
    assertEquals(1, ReviewSession.count("installationId is null"));

    assertEquals(new ScopeBackfill.Result(1, 0, 1), backfill.backfill());
    verify(gitData, times(3))
        .getCommit(anyString(), anyString(), anyString(), anyString(), anyString());
    assertEquals(0, ReviewSession.count("installationId is null"));
  }

  @Test
  void lookupsStopAfterFiveFailuresInARow() throws Exception {
    for (var c : List.of('1', '2', '3', '4', '5', '6', '7', '8')) {
      legacySession("acme/app", sha(c), 1, Instant.now());
      doThrow(new WebApplicationException(503))
          .when(gitData)
          .getCommit("Bearer acme", ACCEPT, "acme", "app", sha(c));
    }

    assertEquals(new ScopeBackfill.Result(1, 0, 0), backfill.backfill());
    verify(gitData, times(5))
        .getCommit(anyString(), anyString(), anyString(), anyString(), anyString());
  }

  @Test
  void anAbsentCommitResetsTheFailuresInARow() throws Exception {
    assertEquals(9, lookupsWithAnAnswerAfterFourFailures(false));
  }

  @Test
  void aFoundCommitResetsTheFailuresInARow() throws Exception {
    assertEquals(9, lookupsWithAnAnswerAfterFourFailures(true));
  }

  /**
   * Nine pairs: four lookups fail (the first on a permission 403, which is a failure, not a
   * throttle), the fifth is answered (found or absent), and the last four fail. Never five failures
   * in a row, so all nine are looked up; returns how many were.
   */
  private int lookupsWithAnAnswerAfterFourFailures(boolean found) throws Exception {
    for (var c : List.of('1', '2', '3', '4', '5', '6', '7', '8', '9')) {
      legacySession("acme/app", sha(c), 1, Instant.now());
    }
    var answers = new AtomicInteger();
    doAnswer(
            call -> {
              var answer = answers.incrementAndGet();
              if (answer == 1) {
                throw new WebApplicationException(
                    Response.status(403)
                        .header("x-ratelimit-remaining", "4321")
                        .entity(
                            "{\"message\":\"Resource not accessible by integration\","
                                + "\"status\":\"403\"}")
                        .build());
              }
              if (answer == 5) {
                if (found) {
                  return new GitCommit(call.getArgument(4), null);
                }
                throw new NotFoundException();
              }
              throw new WebApplicationException(503);
            })
        .when(gitData)
        .getCommit(anyString(), anyString(), anyString(), anyString(), anyString());

    assertEquals(new ScopeBackfill.Result(1, 0, found ? 1 : 0), backfill.backfill());
    return answers.get();
  }

  @Test
  void aThrottledLookupStopsTheRest() throws Exception {
    for (var c : List.of('1', '2', '3')) {
      legacySession("acme/app", sha(c), 1, Instant.now());
      doThrow(new WebApplicationException(Response.status(429).build()))
          .when(gitData)
          .getCommit("Bearer acme", ACCEPT, "acme", "app", sha(c));
    }

    assertEquals(new ScopeBackfill.Result(1, 0, 0), backfill.backfill());
    verify(gitData, times(1))
        .getCommit(anyString(), anyString(), anyString(), anyString(), anyString());
  }

  @Test
  void lookupsStopOnceTheirTimeBudgetIsSpent() throws Exception {
    for (var c : List.of('1', '2', '3')) {
      legacySession("acme/app", sha(c), 1, Instant.now());
      present("Bearer acme", "acme", "app", sha(c));
    }
    var start = Instant.parse("2026-01-01T00:00:00Z");
    var clock = mock(Clock.class);
    when(clock.instant()).thenReturn(start, start, start.plusSeconds(61));
    backfill = backfill(ScopeBackfillCommits.MAX_LOOKUPS_PER_START, clock);

    assertEquals(new ScopeBackfill.Result(1, 0, 1), backfill.backfill());
    verify(gitData, times(1))
        .getCommit(anyString(), anyString(), anyString(), anyString(), anyString());
    assertEquals(2, ReviewSession.count("installationId is null"));
  }

  @Test
  void absentCommitsDoNotHoldTheOthersBackForever() throws Exception {
    backfill = backfill(1);
    for (var c : List.of('1', '2', '3', '4', '5')) {
      legacySession("acme/app", sha(c), 1, Instant.now());
    }
    var genuine = legacySession("acme/app");

    for (int start = 0; start < 50 && ReviewSession.count("repositoryId = 100") == 0; start++) {
      backfill.backfill();
    }

    assertEquals(100L, ReviewSession.<ReviewSession>findById(genuine.id).getRepositoryId());
    assertEquals(5, ReviewSession.count("installationId is null"));
  }

  @Test
  void feedbackAfterAnotherRepositorysSessionOfThePullRequestStaysHidden() throws Exception {
    // The deleted acme/app reviewed pull request 9; the repository now named acme/app has a
    // session of its own pull request 9 stored before the deleted one's feedback and learning.
    legacySession("acme/app", DELETED_SHA, 9, Instant.parse("2025-01-01T00:00:00Z"));
    legacySession("acme/app", SHA, 9, Instant.parse("2025-01-02T00:00:00Z"));
    legacyFeedback("acme/app", 9, Instant.parse("2025-01-03T00:00:00Z"));
    legacyLearning(10L, "acme/app", 9, Instant.parse("2025-01-03T00:00:00Z"));

    assertEquals(new ScopeBackfill.Result(1, 0, 1), backfill.backfill());
    assertEquals(1, FindingFeedback.count("installationId is null"));
    assertEquals(1, ReviewLearning.count("repositoryId is null"));
  }

  @Test
  void aSessionOfUnknownTimeOnThePullRequestKeepsItsFeedbackAndLearningsHidden() throws Exception {
    var t = Instant.parse("2025-06-01T00:00:00Z");
    legacySession("acme/app", DELETED_SHA, 3, null);
    legacySession("acme/app", SHA, 3, t);
    legacyFeedback("acme/app", 3, t.plusSeconds(60));
    legacyLearning(10L, "acme/app", 3, t.plusSeconds(60));

    assertEquals(new ScopeBackfill.Result(1, 0, 1), backfill.backfill());
    assertEquals(1, FindingFeedback.count("installationId is null"));
    assertEquals(1, ReviewLearning.count("repositoryId is null"));
  }

  @Test
  void feedbackAndLearningsNeedEveryEarlierSessionOfTheirPullRequestFilled() throws Exception {
    var t = Instant.parse("2025-06-01T00:00:00Z");
    // Pull request 4 has only sessions of this repository: its feedback and learning are filled.
    legacySession("acme/app", SHA, 4, t);
    legacyFeedback("acme/app", 4, t.plusSeconds(60));
    legacyLearning(10L, "acme/app", 4, t.plusSeconds(60));
    // A deleted acme/app also used number 5: its rows and this repository's stay hidden.
    legacySession("acme/app", DELETED_SHA, 5, t.minusSeconds(86_400));
    legacyFeedback("acme/app", 5, t.minusSeconds(3_600));
    legacySession("acme/app", SHA, 5, t);
    legacyFeedback("acme/app", 5, t.plusSeconds(60));
    legacyLearning(10L, "acme/app", 5, t.plusSeconds(60));
    // No session of pull request 6 at all, and pull request 7's only one is after the feedback.
    legacyFeedback("acme/app", 6, t.plusSeconds(60));
    legacyFeedback("acme/app", 7, t.plusSeconds(60));
    legacySession("acme/app", SHA, 7, t.plusSeconds(120));
    // Pull request 8's later session did not verify.
    legacySession("acme/app", SHA, 8, t);
    legacySession("acme/app", DELETED_SHA, 8, t.plusSeconds(30));
    legacyFeedback("acme/app", 8, t.plusSeconds(60));

    assertEquals(new ScopeBackfill.Result(1, 0, 6), backfill.backfill());
    assertEquals(1, FindingFeedback.count("repositoryId = 100 and prNumber = 4"));
    assertEquals(5, FindingFeedback.count("installationId is null"));
    assertEquals(1, ReviewLearning.count("repositoryId = 100 and sourcePrNumber = 4"));
    assertEquals(1, ReviewLearning.count("repositoryId is null"));
  }

  @Test
  void aRepositoryWithoutACreationDateFillsNoReviewRows() throws Exception {
    var session = legacySession("acme/app");
    legacyFeedback("acme/app");
    when(tokenReads.installationRepositories("Bearer acme"))
        .thenReturn(repositories(new Repo(100L, "acme", "app", null)));

    assertEquals(new ScopeBackfill.Result(1, 0, 0), backfill.backfill());
    ReviewSession hidden = ReviewSession.findById(session.id);
    assertNull(hidden.getInstallationId());
    assertEquals(1, FindingFeedback.count("installationId is null"));
  }

  @Test
  void aRenamedRepositoryIsMatchedThroughGitHubsRedirect() throws Exception {
    var session = legacySession("acme/old-name");
    redirect("old-name", 100L);

    assertEquals(new ScopeBackfill.Result(1, 0, 1), backfill.backfill());
    ReviewSession filled = ReviewSession.findById(session.id);
    assertEquals(ACME_APP.repositoryId(), filled.getRepositoryId());
  }

  @Test
  void anUnmatchedRepositoryKeepsItsRowsHidden() throws Exception {
    var deleted = legacySession("acme/deleted");
    var notFound = mock(Response.class);
    when(notFound.getStatus()).thenReturn(404);
    when(installationClient.getRepository("Bearer acme", ACCEPT, "acme", "deleted"))
        .thenReturn(notFound);
    var elsewhere = mock(Response.class);
    when(elsewhere.getStatus()).thenReturn(301);
    when(elsewhere.getHeaderString("Location"))
        .thenReturn("https://api.github.com/repositories/555");
    when(installationClient.getRepository("Bearer acme", ACCEPT, "acme", "moved-away"))
        .thenReturn(elsewhere);
    var movedAway = legacySession("acme/moved-away");
    var unknownOwner = legacySession("stranger/app");

    assertEquals(new ScopeBackfill.Result(0, 3, 0), backfill.backfill());
    for (var id : List.of(deleted.id, movedAway.id, unknownOwner.id)) {
      ReviewSession row = ReviewSession.findById(id);
      assertNull(row.getInstallationId());
      assertNull(row.getRepositoryId());
    }
  }

  @Test
  void aGitHubErrorWritesNothingAndTheNextStartTriesAgain() throws Exception {
    var session = legacySession("acme/app");
    when(authClient.listInstallationIds())
        .thenThrow(new IllegalStateException("GitHub is down"))
        .thenReturn(List.of(10L));

    assertDoesNotThrow(() -> backfill.onStart(mock(StartupEvent.class)));
    assertEquals(1, ReviewSession.count("installationId is null"));

    assertEquals(new ScopeBackfill.Result(1, 0, 1), backfill.backfill());
    assertEquals(1, ReviewSession.count("id = ?1 and installationId = 10", session.id));
  }

  @Test
  void anInstallationWhoseRepositoriesCannotBeListedMatchesNothing() throws Exception {
    legacySession("acme/app");
    legacySession("other/lib");
    when(tokenReads.installationRepositories("Bearer acme"))
        .thenThrow(new IllegalStateException("token revoked"));

    assertEquals(new ScopeBackfill.Result(1, 1, 1), backfill.backfill());
    assertEquals(1, ReviewSession.count("installationId = 20 and repositoryId = 200"));
    assertEquals(1, ReviewSession.count("installationId is null"));
  }

  @Test
  void aLookupFailureLeavesTheRepositoryForTheNextStart() throws Exception {
    legacySession("acme/old-name");
    when(installationClient.getRepository("Bearer acme", ACCEPT, "acme", "old-name"))
        .thenThrow(new IllegalStateException("timeout"));

    assertEquals(new ScopeBackfill.Result(0, 1, 0), backfill.backfill());
  }

  @Test
  void aLegacyPauseAlreadyPausedUnderTheScopeIsRemovedNotDuplicated() throws Exception {
    legacyPause("acme/app", 7);
    legacyPause("Acme/App", 7);
    legacyPause("acme/app", 8);

    assertEquals(new ScopeBackfill.Result(1, 0, 3), backfill.backfill());
    assertEquals(2, PausedPr.count());
    assertEquals(1, PausedPr.count("installationId = 10 and repositoryId = 100 and prNumber = 7"));
  }

  @Test
  void aStartWithWorkToDoFillsTheRows() throws Exception {
    legacySession("acme/app");

    backfill.onStart(mock(StartupEvent.class));

    assertEquals(1, ReviewSession.count("installationId = 10 and repositoryId = 100"));
  }

  @Test
  void incompleteRepositoryEntriesAreSkipped() throws Exception {
    legacySession("acme/app");
    when(tokenReads.installationRepositories("Bearer acme"))
        .thenReturn(
            List.of(
                new InstallationRepository(1L, null, CREATED),
                new InstallationRepository(2L, "app", CREATED),
                new InstallationRepository(3L, "/app", CREATED),
                new InstallationRepository(100L, "acme/app", CREATED),
                // Listed without an id: skipped, so it neither replaces the entry above nor
                // aborts the run with a scope that cannot exist.
                new InstallationRepository(0L, "acme/app", CREATED)));
    when(tokenReads.installationRepositories("Bearer other")).thenReturn(List.of());

    assertEquals(new ScopeBackfill.Result(1, 0, 1), backfill.backfill());
  }

  @Test
  void aRedirectThatNamesNoRepositoryOrAnAnswerThatIsNoRedirectMatchesNothing() throws Exception {
    legacySession("acme/no-location");
    legacySession("acme/elsewhere");
    legacySession("acme/still-here");
    legacySession("no-slash");
    var noLocation = mock(Response.class);
    when(noLocation.getStatus()).thenReturn(301);
    when(installationClient.getRepository("Bearer acme", ACCEPT, "acme", "no-location"))
        .thenReturn(noLocation);
    var elsewhere = mock(Response.class);
    when(elsewhere.getStatus()).thenReturn(301);
    when(elsewhere.getHeaderString("Location")).thenReturn("https://example.com/somewhere");
    when(installationClient.getRepository("Bearer acme", ACCEPT, "acme", "elsewhere"))
        .thenReturn(elsewhere);
    var ok = mock(Response.class);
    when(ok.getStatus()).thenReturn(200);
    when(installationClient.getRepository("Bearer acme", ACCEPT, "acme", "still-here"))
        .thenReturn(ok);

    assertEquals(new ScopeBackfill.Result(0, 4, 0), backfill.backfill());
    verify(noLocation).close();
    verify(ok).close();
  }

  @Test
  void nothingToFillMakesNoGitHubCall() {
    assertEquals(new ScopeBackfill.Result(0, 0, 0), backfill.backfill());
    assertDoesNotThrow(() -> backfill.onStart(mock(StartupEvent.class)));
    verifyNoInteractions(authClient, tokenReads, installationClient);
  }

  @Test
  void aScopedRowIsNeverLookedUpAgain() throws Exception {
    tx.begin();
    ReviewSession.create(ACME_APP, "acme/app", 1, "PR", "sha").persist();
    tx.commit();

    assertEquals(new ScopeBackfill.Result(0, 0, 0), backfill.backfill());
    verify(authClient, never()).listInstallationIds();
  }

  private static final String ACCEPT = "application/vnd.github+json";

  private record Repo(long id, String owner, String name, Instant createdAt) {
    Repo(long id, String owner, String name) {
      this(id, owner, name, CREATED);
    }
  }

  private static List<InstallationRepository> repositories(Repo... repos) {
    return Arrays.stream(repos)
        .map(r -> new InstallationRepository(r.id(), r.owner() + "/" + r.name(), r.createdAt()))
        .toList();
  }

  private ScopeBackfill backfill(int maxLookups) {
    return backfill(maxLookups, Clock.systemUTC());
  }

  private ScopeBackfill backfill(int maxLookups, Clock clock) {
    var random = new Random(7);
    return new ScopeBackfill(
        store,
        authClient,
        tokenReads,
        installationClient,
        new ScopeBackfillCommits(gitData, maxLookups, () -> random, clock));
  }

  private static String sha(char digit) {
    return String.valueOf(digit).repeat(40);
  }

  private void present(String auth, String owner, String repo, String sha) {
    doReturn(new GitCommit(sha, null)).when(gitData).getCommit(auth, ACCEPT, owner, repo, sha);
  }

  private void redirect(String oldName, long repositoryId) {
    var moved = mock(Response.class);
    when(moved.getStatus()).thenReturn(301);
    when(moved.getHeaderString("Location"))
        .thenReturn("https://api.github.com/repositories/" + repositoryId);
    when(installationClient.getRepository("Bearer acme", ACCEPT, "acme", oldName))
        .thenReturn(moved);
  }

  private ReviewSession legacySession(String repository) throws Exception {
    return legacySession(repository, SHA, 1, Instant.now());
  }

  private ReviewSession legacySession(String repository, String sha, int prNumber, Instant at)
      throws Exception {
    tx.begin();
    var session = ReviewSession.create(ACME_APP, repository, prNumber, "PR", sha);
    session.installationId = null;
    session.repositoryId = null;
    session.timestamp = at;
    session.persist();
    tx.commit();
    return session;
  }

  private void legacyPause(String repository, int prNumber) throws Exception {
    tx.begin();
    em.createNativeQuery(
            "insert into pausedpr (id, prnumber, repository) values (nextval('pausedpr_seq'), ?1,"
                + " ?2)")
        .setParameter(1, prNumber)
        .setParameter(2, repository)
        .executeUpdate();
    tx.commit();
  }

  private void legacyFeedback(String repository) throws Exception {
    legacyFeedback(repository, 1, Instant.now());
  }

  private void legacyFeedback(String repository, int prNumber, Instant at) throws Exception {
    tx.begin();
    em.createNativeQuery(
            "insert into finding_feedback (id, createdat, githubcommentid, prnumber, reactorlogin,"
                + " repository, signal, source) values (nextval('finding_feedback_seq'),"
                + " ?1, ?4, ?2, 'u', ?3, 'useful', 'reaction')")
        .setParameter(1, at)
        .setParameter(2, prNumber)
        .setParameter(3, repository)
        .setParameter(4, ++commentId)
        .executeUpdate();
    tx.commit();
  }

  private void legacyLearning(long installationId, String repository) throws Exception {
    legacyLearning(installationId, repository, 1, Instant.now());
  }

  private void legacyLearning(long installationId, String repository, int prNumber, Instant at)
      throws Exception {
    tx.begin();
    em.createNativeQuery(
            "insert into review_learning (id, active, author, createdat, dedupkey, installationid,"
                + " kind, repository, sourceprnumber, sourceurl, text) values"
                + " (nextval('review_learning_seq'), true, 'm', ?1, ?2, ?3,"
                + " 'convention', ?4, ?5, 'u', 't')")
        .setParameter(1, at)
        .setParameter(2, "key-" + installationId + repository + prNumber + at)
        .setParameter(3, installationId)
        .setParameter(4, repository)
        .setParameter(5, prNumber)
        .executeUpdate();
    tx.commit();
  }
}
