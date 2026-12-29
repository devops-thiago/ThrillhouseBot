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

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import dev.thiagogonzaga.thrillhousebot.review.DegradationReason;
import dev.thiagogonzaga.thrillhousebot.review.FindingFeedback;
import dev.thiagogonzaga.thrillhousebot.review.FindingFeedbackService;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearning;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearningService;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPEndpoint;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestHTTPEndpoint(DashboardResource.class)
class DashboardResourceTest extends ReviewSessionTestSupport {

  private static final String COOKIE_NAME = "thrillhouse_session";
  private static final String VALID_TOKEN = "valid-session-token";
  private static final String COLLAB_TOKEN = "collaborator-session-token";

  /** The account owner's scope: every repository these tests persist, except private/repo. */
  private static final RepositoryScope OWNER_SCOPE =
      TestScopes.readable(
          true,
          "owner/repo",
          "repo/a",
          "repo/b",
          "repo/x",
          "repo/y",
          "repo/oldest",
          "repo/newest",
          "repo/middle",
          "test/repo",
          "allowed/repo");

  /** A collaborator on acme/allowed only, in an installation that also has acme/secret. */
  private static final RepositoryScope COLLAB_SCOPE = TestScopes.readable(false, "acme/allowed");

  @InjectMock DashboardSessionValidator sessionValidator;

  @Inject FindingFeedbackService findingFeedbackService;

  @Inject ReviewLearningService reviewLearningService;

  @BeforeEach
  void setUp() {
    when(sessionValidator.isValidSession(anyString())).thenReturn(true);
    when(sessionValidator.isValidSession(isNull())).thenReturn(false);
    when(sessionValidator.repositoryScope(anyString())).thenReturn(OWNER_SCOPE);
    when(sessionValidator.repositoryScope(COLLAB_TOKEN)).thenReturn(COLLAB_SCOPE);
  }

  @AfterEach
  void cleanupFeedback() throws Exception {
    tx.begin();
    FindingFeedback.deleteAll();
    ReviewLearning.deleteAll();
    tx.commit();
  }

  /** Two installations: acme (id 4242, installation-wide) and globex (id 4343, not). */
  private static final RepositoryScope TWO_INSTALLATIONS =
      new RepositoryScope(
          Map.of(
              4242L,
              new RepositoryScope.Installation(
                  4242L, "acme", true, Map.of(TestScopes.repositoryId("acme/app"), "acme/app")),
              4343L,
              new RepositoryScope.Installation(
                  4343L,
                  "globex",
                  false,
                  Map.of(TestScopes.repositoryId("globex/app"), "globex/app"))));

  private static final String TWO_TOKEN = "two-installations-token";
  private static final String EMPTY_TOKEN = "empty-scope-token";

  @Inject dev.thiagogonzaga.thrillhousebot.review.ReviewSkipEmitter skipEmitter;

  private void stubTwoInstallations() {
    when(sessionValidator.repositoryScope(TWO_TOKEN)).thenReturn(TWO_INSTALLATIONS);
  }

  private ReviewSession persistIn(long installationId, String repo, int prNumber) throws Exception {
    tx.begin();
    var s =
        ReviewSession.create(
            new RepoScope(installationId, TestScopes.repositoryId(repo)),
            repo,
            prNumber,
            "PR",
            "sha");
    s.setStatus(ReviewSession.STATUS_COMPLETED);
    s.setModel("deepseek-chat");
    s.setCost(1.0);
    s.persist();
    tx.commit();
    return s;
  }

  @Test
  void aLoginThatMayReadNothingSeesNothingOnAnyEndpoint() throws Exception {
    when(sessionValidator.repositoryScope(EMPTY_TOKEN)).thenReturn(RepositoryScope.NONE);
    persistIn(TestScopes.INSTALLATION_ID, "owner/repo", 1);

    for (var path : List.of("/sessions", "/summary", "/costs", "/tokens", "/feedback")) {
      var body = given().cookie(COOKIE_NAME, EMPTY_TOKEN).when().get(path).then().statusCode(200);
      switch (path) {
        case "/sessions" -> body.body("total", equalTo(0)).body("sessions", hasSize(0));
        case "/summary" ->
            body.body("totalReviews", equalTo(0)).body("skippedReviewsByReason", anEmptyMap());
        case "/feedback" -> body.body("repositories", hasSize(0));
        default -> body.body("byModel", hasSize(0));
      }
    }
    given()
        .cookie(COOKIE_NAME, EMPTY_TOKEN)
        .when()
        .get("/installations")
        .then()
        .statusCode(200)
        .body("installations", hasSize(0));
    given()
        .cookie(COOKIE_NAME, EMPTY_TOKEN)
        .queryParam("repository", "owner/repo")
        .when()
        .get("/learnings")
        .then()
        .statusCode(403);
  }

  @Test
  void theInstallationFilterNarrowsEveryViewToOneInstallation() throws Exception {
    stubTwoInstallations();
    persistIn(4242L, "acme/app", 1);
    var globex = persistIn(4343L, "globex/app", 2);

    given()
        .cookie(COOKIE_NAME, TWO_TOKEN)
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("total", equalTo(2));
    given()
        .cookie(COOKIE_NAME, TWO_TOKEN)
        .queryParam("installation", 4343)
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("total", equalTo(1))
        .body("sessions[0].id", equalTo(globex.id.intValue()));
    given()
        .cookie(COOKIE_NAME, TWO_TOKEN)
        .queryParam("installation", 4343)
        .when()
        .get("/summary")
        .then()
        .statusCode(200)
        .body("totalReviews", equalTo(1));
    given()
        .cookie(COOKIE_NAME, TWO_TOKEN)
        .queryParam("installation", 4343)
        .when()
        .get("/costs")
        .then()
        .statusCode(200)
        .body("totalCost", is(1.0f));
    given()
        .cookie(COOKIE_NAME, TWO_TOKEN)
        .queryParam("installation", 9999)
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("total", equalTo(0));
    given()
        .cookie(COOKIE_NAME, TWO_TOKEN)
        .queryParam("installation", 4242)
        .queryParam("repository", "globex/app")
        .when()
        .get("/sessions")
        .then()
        .statusCode(403);
  }

  @Test
  void theInstallationsAreListedForTheFilter() {
    stubTwoInstallations();

    given()
        .cookie(COOKIE_NAME, TWO_TOKEN)
        .when()
        .get("/installations")
        .then()
        .statusCode(200)
        .body("installations", hasSize(2))
        .body("installations[0].id", equalTo(4242))
        .body("installations[0].account", equalTo("acme"))
        .body("installations[0].repositories", equalTo(1))
        .body("installations[0].installationWide", equalTo(true))
        .body("installations[1].account", equalTo("globex"))
        .body("installations[1].installationWide", equalTo(false));
    given().when().get("/installations").then().statusCode(401);
  }

  @Test
  void skipCountersShowOnlyInstallationsWhoseWideViewsTheLoginMaySee() {
    stubTwoInstallations();
    skipEmitter.recordSkip(
        dev.thiagogonzaga.thrillhousebot.review.ReviewSkipReason.DRAFT,
        4242L,
        "acme",
        "app",
        1,
        "d");
    skipEmitter.recordSkip(
        dev.thiagogonzaga.thrillhousebot.review.ReviewSkipReason.PAUSED,
        4343L,
        "globex",
        "app",
        1,
        "p");

    given()
        .cookie(COOKIE_NAME, TWO_TOKEN)
        .when()
        .get("/summary")
        .then()
        .statusCode(200)
        .body("skippedReviewsByReason.DRAFT", equalTo(1))
        .body("skippedReviewsByReason.PAUSED", nullValue());
  }

  @Test
  void feedbackFromSeveralInstallationsIsListedMostFirst() {
    stubTwoInstallations();
    for (var i = 0; i < 2; i++) {
      findingFeedbackService.recordFeedback(
          new FindingFeedbackService.FeedbackInput(
              new RepoScope(4343L, TestScopes.repositoryId("globex/app")),
              "globex/app",
              1,
              500L + i,
              1,
              FindingFeedback.SIGNAL_USEFUL,
              FindingFeedback.SOURCE_REACTION,
              "u" + i,
              900L + i));
    }
    findingFeedbackService.recordFeedback(
        new FindingFeedbackService.FeedbackInput(
            new RepoScope(4242L, TestScopes.repositoryId("acme/app")),
            "acme/app",
            1,
            600L,
            1,
            FindingFeedback.SIGNAL_NOT_USEFUL,
            FindingFeedback.SOURCE_REACTION,
            "u9",
            950L));

    given()
        .cookie(COOKIE_NAME, TWO_TOKEN)
        .when()
        .get("/feedback")
        .then()
        .statusCode(200)
        .body("repositories", hasSize(2))
        .body("repositories[0].repository", equalTo("globex/app"))
        .body("repositories[0].totalEvents", equalTo(2))
        .body("repositories[1].repository", equalTo("acme/app"));
  }

  @Test
  void shouldReturnUnauthorizedForGetSessionWithoutCookie() {
    given().when().get("/sessions/99999").then().statusCode(401);
  }

  @Test
  void shouldReturnSessionForValidId() throws Exception {
    var session = createPersistedSession("owner/repo", 1, "Test PR", "abc123");

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/sessions/" + session.id)
        .then()
        .statusCode(200)
        .body("repository", equalTo("owner/repo"))
        .body("prNumber", equalTo(1))
        .body("prTitle", equalTo("Test PR"))
        .body("commitSha", equalTo("abc123"))
        .body("status", equalTo(ReviewSession.STATUS_IN_PROGRESS))
        .body("id", instanceOf(Number.class));
  }

  @Test
  void shouldReturn404ForNonExistentSessionId() {
    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/sessions/999999")
        .then()
        .statusCode(404)
        .body("error", equalTo("Session not found"));
  }

  @Test
  void shouldReturnUnauthorizedForListSessionsWithoutCookie() {
    given().when().get("/sessions").then().statusCode(401);
  }

  @Test
  void shouldReturnUnauthorizedForFeedbackWithoutCookie() {
    given().when().get("/feedback").then().statusCode(401);
  }

  @Test
  void shouldReturnFeedbackAggregates() {
    findingFeedbackService.recordFeedback(
        new FindingFeedbackService.FeedbackInput(
            TestScopes.scope("owner/repo"),
            "owner/repo",
            1,
            10L,
            1,
            FindingFeedback.SIGNAL_USEFUL,
            FindingFeedback.SOURCE_REACTION,
            "octocat",
            101L));
    findingFeedbackService.recordFeedback(
        new FindingFeedbackService.FeedbackInput(
            TestScopes.scope("owner/repo"),
            "owner/repo",
            1,
            10L,
            1,
            FindingFeedback.SIGNAL_NOT_USEFUL,
            FindingFeedback.SOURCE_REACTION,
            "alice",
            102L));

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("repository", "owner/repo")
        .when()
        .get("/feedback")
        .then()
        .statusCode(200)
        .body("repositories[0].repository", equalTo("owner/repo"))
        .body("repositories[0].usefulCount", equalTo(1))
        .body("repositories[0].notUsefulCount", equalTo(1))
        .body("repositories[0].totalEvents", equalTo(2))
        .body("recent", hasSize(2));

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/feedback")
        .then()
        .statusCode(200)
        .body("repositories", not(empty()));

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("repository", "   ")
        .when()
        .get("/feedback")
        .then()
        .statusCode(200)
        .body("repositories", not(empty()));
  }

  @Test
  void learningsNeedASessionARepositoryAndAccessToIt() {
    given().when().get("/learnings").then().statusCode(401);
    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/learnings")
        .then()
        .statusCode(400)
        .body("error", equalTo("repository is required"));
    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("repository", " ")
        .when()
        .get("/learnings")
        .then()
        .statusCode(400);
    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("repository", "private/repo")
        .when()
        .get("/learnings")
        .then()
        .statusCode(403);
  }

  @Test
  void learningsListEveryLearningWithItsSourceIncludingRetractedOnes() {
    reviewLearningService.save(
        new ReviewLearningService.LearningInput(
            TestScopes.scope("owner/repo"),
            "owner/repo",
            ReviewLearning.KIND_DECLINE,
            "renderThread misses deeper nested replies",
            "medium",
            "src/A.java",
            "GitHub PR review threads are flat.",
            159,
            "https://github.com/owner/repo/pull/159#discussion_r1",
            "maintainer"),
        10);
    var id = reviewLearningService.listActive(TestScopes.scope("owner/repo"), 10).get(0).id();
    reviewLearningService.retract(TestScopes.scope("owner/repo"), id, "admin");

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("repository", "owner/repo")
        .when()
        .get("/learnings")
        .then()
        .statusCode(200)
        .body("repository", equalTo("owner/repo"))
        .body("learnings", hasSize(1))
        .body("learnings[0].text", equalTo("GitHub PR review threads are flat."))
        .body(
            "learnings[0].sourceUrl",
            equalTo("https://github.com/owner/repo/pull/159#discussion_r1"))
        .body("learnings[0].active", equalTo(false))
        .body("learnings[0].retractedBy", equalTo("admin"));
  }

  @Test
  void shouldRejectFeedbackForAnInaccessibleRepository() {

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("repository", "private/repo")
        .when()
        .get("/feedback")
        .then()
        .statusCode(403)
        .body("error", equalTo("Repository access denied"));
  }

  @Test
  void shouldReturnFeedbackLabelledWithTheRepositorysCurrentNameWhenCasingDiffers() {
    findingFeedbackService.recordFeedback(
        new FindingFeedbackService.FeedbackInput(
            TestScopes.scope("Owner/Repo"),
            "Owner/Repo",
            1,
            10L,
            1,
            FindingFeedback.SIGNAL_USEFUL,
            FindingFeedback.SOURCE_REACTION,
            "octocat",
            301L));

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("repository", "owner/repo")
        .when()
        .get("/feedback")
        .then()
        .statusCode(200)
        .body("repositories[0].repository", equalTo("owner/repo"))
        .body("repositories[0].usefulCount", equalTo(1))
        .body("repositories[0].totalEvents", equalTo(1))
        .body("recent", hasSize(1));
  }

  @Test
  void shouldFilterInaccessibleRepositoriesFromFeedbackAggregates() {
    findingFeedbackService.recordFeedback(
        new FindingFeedbackService.FeedbackInput(
            TestScopes.scope("allowed/repo"),
            "allowed/repo",
            1,
            10L,
            1,
            FindingFeedback.SIGNAL_USEFUL,
            FindingFeedback.SOURCE_REACTION,
            "octocat",
            201L));
    findingFeedbackService.recordFeedback(
        new FindingFeedbackService.FeedbackInput(
            TestScopes.scope("private/repo"),
            "private/repo",
            2,
            20L,
            1,
            FindingFeedback.SIGNAL_NOT_USEFUL,
            FindingFeedback.SOURCE_REACTION,
            "alice",
            202L));

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/feedback")
        .then()
        .statusCode(200)
        .body("repositories", hasSize(1))
        .body("repositories[0].repository", equalTo("allowed/repo"));
  }

  @Test
  void shouldListSessionsWithPagination() throws Exception {
    createPersistedSession("repo/a", 1, "PR 1", "sha1");
    createPersistedSession("repo/b", 2, "PR 2", "sha2");

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("page", 0)
        .queryParam("size", 10)
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("sessions", hasSize(2))
        .body(
            "sessions.pullRequestUrl",
            containsInAnyOrder(
                "https://github.com/repo/a/pull/1", "https://github.com/repo/b/pull/2"))
        .body("total", equalTo(2))
        .body("page", equalTo(0))
        .body("size", equalTo(10));
  }

  @Test
  void shouldListSessionsNewestFirst() throws Exception {
    // Fixed base: /sessions orders by timestamp with no now-relative filter
    Instant base = Instant.parse("2025-06-01T12:00:00Z");
    createPersistedSessionAt("repo/oldest", 1, base.minus(2, ChronoUnit.HOURS));
    createPersistedSessionAt("repo/newest", 2, base);
    createPersistedSessionAt("repo/middle", 3, base.minus(1, ChronoUnit.HOURS));

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("sessions[0].repository", equalTo("repo/newest"))
        .body("sessions[1].repository", equalTo("repo/middle"))
        .body("sessions[2].repository", equalTo("repo/oldest"));
  }

  @Test
  void shouldClampOversizedPageParameters() throws Exception {
    createPersistedSession("repo/a", 1, "PR 1", "sha1");

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("size", 5_000_000)
        .queryParam("page", -3)
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("size", equalTo(DashboardResource.MAX_PAGE_SIZE))
        .body("page", equalTo(0));
  }

  @Test
  void shouldClampNonPositivePageSizeToOne() throws Exception {
    createPersistedSession("repo/a", 1, "PR 1", "sha1");
    createPersistedSession("repo/b", 2, "PR 2", "sha2");

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("size", 0)
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("size", equalTo(1))
        .body("sessions", hasSize(1));
  }

  @Test
  void shouldFilterSessionsByRepository() throws Exception {
    createPersistedSession("repo/x", 1, "X PR", "sha1");
    createPersistedSession("repo/y", 2, "Y PR", "sha2");

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("repository", "repo/x")
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("sessions", hasSize(1))
        .body("sessions[0].repository", equalTo("repo/x"))
        .body("total", equalTo(1));
  }

  @Test
  void shouldReturnUnauthorizedForCostsWithoutCookie() {
    given().when().get("/costs").then().statusCode(401);
  }

  @Test
  void shouldReturnCostsWithDayPeriod() throws Exception {
    createPersistedCompletedSession("deepseek-chat", 100, 200, 0.05);

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("period", "day")
        .when()
        .get("/costs")
        .then()
        .statusCode(200)
        .body("period", equalTo("day"))
        .body("totalCost", instanceOf(Number.class))
        .body("byModel", hasSize(greaterThanOrEqualTo(0)))
        .body("since", instanceOf(String.class));
  }

  @Test
  void shouldReturnCostsWithWeekPeriod() throws Exception {
    createPersistedCompletedSession("gpt-4", 50, 100, 0.03);

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("period", "week")
        .when()
        .get("/costs")
        .then()
        .statusCode(200)
        .body("period", equalTo("week"))
        .body("byModel", hasSize(greaterThanOrEqualTo(1)));
  }

  @Test
  void shouldReturnCostsWithYearPeriod() throws Exception {
    createPersistedCompletedSession("claude", 300, 500, 0.10);

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("period", "year")
        .when()
        .get("/costs")
        .then()
        .statusCode(200)
        .body("period", equalTo("year"))
        .body("byModel", hasSize(greaterThanOrEqualTo(1)));
  }

  @Test
  void shouldReturnCostsWithDefaultMonthPeriod() throws Exception {
    createPersistedCompletedSession("deepseek-chat", 100, 200, 0.01);

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/costs")
        .then()
        .statusCode(200)
        .body("period", equalTo("month"))
        .body("totalCost", instanceOf(Number.class));
  }

  @Test
  void shouldReturnUnauthorizedForTokensWithoutCookie() {
    given().when().get("/tokens").then().statusCode(401);
  }

  @Test
  void shouldReturnTokensWithDayPeriod() throws Exception {
    createPersistedCompletedSession("deepseek-chat", 100, 200, 0.05);

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("period", "day")
        .when()
        .get("/tokens")
        .then()
        .statusCode(200)
        .body("period", equalTo("day"))
        .body("totalTokens", instanceOf(Number.class))
        .body("byModel", hasSize(greaterThanOrEqualTo(0)))
        .body("since", instanceOf(String.class));
  }

  @Test
  void shouldReturnTokensWithWeekPeriod() throws Exception {
    createPersistedCompletedSession("gpt-4", 30, 60, 0.01);

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .queryParam("period", "week")
        .when()
        .get("/tokens")
        .then()
        .statusCode(200)
        .body("period", equalTo("week"))
        .body("totalTokens", instanceOf(Number.class));
  }

  @Test
  void shouldReturnTokensWithDefaultMonthPeriod() throws Exception {
    createPersistedCompletedSession("deepseek-chat", 10, 20, 0.001);

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/tokens")
        .then()
        .statusCode(200)
        .body("period", equalTo("month"))
        .body("totalTokens", instanceOf(Number.class));
  }

  @Test
  void shouldReturnUnauthorizedForSummaryWithoutCookie() {
    given().when().get("/summary").then().statusCode(401);
  }

  @Test
  void shouldReturnSummaryWithEmptyDatabase() {
    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/summary")
        .then()
        .statusCode(200)
        .body("totalReviews", equalTo(0))
        .body("completedReviews", equalTo(0))
        .body("failedReviews", equalTo(0))
        .body("totalCost", is(0.0f))
        .body("topModel", equalTo("N/A"))
        .body("skippedReviewsByReason", instanceOf(Map.class))
        .body("since", instanceOf(String.class));
  }

  @Test
  void shouldReturnSummaryWithCompletedAndFailedReviews() throws Exception {
    createPersistedCompletedSession("deepseek-chat", 100, 200, 0.05);
    createPersistedFailedSession("gpt-4", 50, 100, 0.02, "timeout");

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/summary")
        .then()
        .statusCode(200)
        .body("totalReviews", equalTo(2))
        .body("completedReviews", equalTo(1))
        .body("failedReviews", equalTo(1))
        .body("totalCost", instanceOf(Number.class))
        .body("since", instanceOf(String.class));
  }

  @Test
  void summaryAndSessionsSeparateDegradedSupersededSkippedAndExposeFailureCategory()
      throws Exception {
    createPersistedCompletedSession("deepseek-chat", 100, 200, 0.05);

    tx.begin();
    var degraded =
        ReviewSession.create(
            TestScopes.scope("test/repo"), "test/repo", 100, "Degraded PR", "deg1");
    degraded.setModel("deepseek-chat");
    degraded.setInputTokens(200);
    degraded.setOutputTokens(100);
    degraded.setCost(0.03);
    degraded.setStatus(ReviewSession.STATUS_COMPLETED_DEGRADED);
    degraded.setDegradedReasons(
        List.of(DegradationReason.VERIFIER_FAILED_OPEN, DegradationReason.SUMMARY_DEGRADED));
    degraded.persist();

    var failed =
        ReviewSession.create(
            TestScopes.scope("test/repo"), "test/repo", 101, "Bad Key PR", "fail1");
    failed.setModel("gpt-4");
    failed.setStatus(ReviewSession.STATUS_FAILED);
    failed.setFailureCategory(FailureCategory.PROVIDER_KEY_REJECTED);
    failed.setErrorMessage("The AI provider rejected the API key");
    failed.persist();

    var superseded =
        ReviewSession.create(TestScopes.scope("test/repo"), "test/repo", 102, "Moved PR", "sup1");
    superseded.setStatus(ReviewSession.STATUS_SUPERSEDED);
    superseded.setFailureCategory(FailureCategory.SUPERSEDED);
    superseded.persist();

    var skipped =
        ReviewSession.create(
            TestScopes.scope("test/repo"), "test/repo", 103, "Skipped PR", "skip1");
    skipped.setStatus(ReviewSession.STATUS_SKIPPED);
    skipped.persist();
    tx.commit();

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/summary")
        .then()
        .statusCode(200)
        .body("totalReviews", equalTo(5))
        .body("completedReviews", equalTo(2))
        .body("degradedReviews", equalTo(1))
        .body("failedReviews", equalTo(1))
        .body("supersededReviews", equalTo(1))
        .body("skippedReviews", equalTo(1))
        .body("totalCost", is(0.08f));

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/sessions/" + degraded.id)
        .then()
        .statusCode(200)
        .body("status", equalTo("completed_degraded"))
        .body("degradedReasons", contains("verifier_failed_open", "summary_degraded"));

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/sessions/" + failed.id)
        .then()
        .statusCode(200)
        .body("status", equalTo("failed"))
        .body("failureCategory", equalTo("provider_key_rejected"));
  }

  @Test
  void shouldReturnTopModelFromSummary() throws Exception {
    createPersistedCompletedSession("deepseek-chat", 50, 100, 0.01);
    createPersistedCompletedSession("gpt-4", 100, 200, 0.02);
    createPersistedCompletedSession("deepseek-chat", 30, 80, 0.005);

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/summary")
        .then()
        .statusCode(200)
        .body("topModel", anyOf(equalTo("deepseek-chat"), equalTo("gpt-4")));
  }

  @Test
  void topModelIgnoresSessionsWithoutAModel() throws Exception {
    tx.begin();
    for (int i = 1; i <= 2; i++) {
      var superseded =
          ReviewSession.create(
              TestScopes.scope("test/repo"), "test/repo", 200 + i, "Moved PR " + i, "m" + i);
      superseded.setStatus(ReviewSession.STATUS_SUPERSEDED);
      superseded.persist();
    }
    var skipped =
        ReviewSession.create(TestScopes.scope("test/repo"), "test/repo", 203, "Skipped PR", "m3");
    skipped.setStatus(ReviewSession.STATUS_SKIPPED);
    skipped.persist();
    tx.commit();

    createPersistedCompletedSession("deepseek-chat", 50, 100, 0.01);

    given()
        .cookie(COOKIE_NAME, VALID_TOKEN)
        .when()
        .get("/summary")
        .then()
        .statusCode(200)
        .body("topModel", equalTo("deepseek-chat"));
  }

  @Test
  void shouldRejectBlankCookieForListSessions() {
    given().cookie(COOKIE_NAME, "").when().get("/sessions").then().statusCode(401);
  }

  @Test
  void shouldRejectBlankCookieForCosts() {
    given().cookie(COOKIE_NAME, "   ").when().get("/costs").then().statusCode(401);
  }

  @Test
  void sessionListShowsACollaboratorOnlyTheirRepositoriesWithAMatchingTotal() throws Exception {
    var base = Instant.now();
    createPersistedSessionAt("acme/allowed", 1, base.minus(3, ChronoUnit.MINUTES));
    createPersistedSessionAt("acme/secret", 2, base.minus(2, ChronoUnit.MINUTES));
    createPersistedSessionAt("ACME/Allowed", 3, base.minus(1, ChronoUnit.MINUTES));
    createPersistedSessionAt("acme/secret", 4, base);

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .queryParam("size", 1)
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("total", equalTo(2))
        .body("sessions", hasSize(1))
        .body("sessions[0].prNumber", equalTo(3));

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("total", equalTo(2))
        .body("sessions.prNumber", contains(3, 1))
        .body("sessions.repository", not(hasItem("acme/secret")));
  }

  @Test
  void sessionListFilteredToAnInaccessibleRepositoryIsForbidden() throws Exception {
    createPersistedSession("acme/allowed", 1, "Allowed", "sha1");
    createPersistedSession("acme/secret", 2, "Secret", "sha2");

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .queryParam("repository", "acme/secret")
        .when()
        .get("/sessions")
        .then()
        .statusCode(403)
        .body("error", equalTo("Repository access denied"));

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .queryParam("repository", "ACME/allowed")
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("total", equalTo(1))
        .body("sessions[0].prTitle", equalTo("Allowed"));
  }

  @Test
  void aBlankRepositoryFilterListsTheWholeScope() throws Exception {
    createPersistedSession("acme/allowed", 1, "Allowed", "sha1");
    createPersistedSession("acme/secret", 2, "Secret", "sha2");

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .queryParam("repository", "  ")
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("total", equalTo(1))
        .body("sessions[0].repository", equalTo("acme/allowed"));
  }

  @Test
  void sessionDetailOfAnotherRepositoryAnswersLikeAMissingSession() throws Exception {
    var allowed = createPersistedSession("acme/allowed", 1, "Allowed", "sha1");
    var secret = createPersistedSession("acme/secret", 2, "Secret", "sha2");

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .when()
        .get("/sessions/" + secret.id)
        .then()
        .statusCode(404)
        .body("error", equalTo("Session not found"))
        .body(not(containsString("acme/secret")));

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .when()
        .get("/sessions/" + allowed.id)
        .then()
        .statusCode(200)
        .body("repository", equalTo("acme/allowed"));
  }

  @Test
  void theSameNameUnderAnotherInstallationAndAnUnmatchedRowAreNeverServed() throws Exception {
    var ours = createPersistedSession("acme/allowed", 1, "Ours", "sha1");
    var theirs = createPersistedSession("acme/allowed", 2, "Theirs", "sha2");
    var unmatched = createPersistedSession("acme/allowed", 3, "Unmatched", "sha3");
    tx.begin();
    var other = TestScopes.scope("acme/allowed");
    ReviewSession.<ReviewSession>findById(theirs.id)
        .setScope(new RepoScope(other.installationId() + 1, other.repositoryId()));
    ReviewSession unscoped = ReviewSession.findById(unmatched.id);
    unscoped.installationId = null;
    unscoped.repositoryId = null;
    tx.commit();

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("total", equalTo(1))
        .body("sessions[0].id", equalTo(ours.id.intValue()));
    for (var hidden : List.of(theirs.id, unmatched.id)) {
      given()
          .cookie(COOKIE_NAME, COLLAB_TOKEN)
          .when()
          .get("/sessions/" + hidden)
          .then()
          .statusCode(404);
    }
    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .when()
        .get("/summary")
        .then()
        .statusCode(200)
        .body("totalReviews", equalTo(1));
  }

  @Test
  void costsAndTokensAggregateOnlyTheCollaboratorsRepositories() throws Exception {
    createCompletedSessionIn("acme/allowed", "deepseek-chat", 100, 200, 0.25);
    createCompletedSessionIn("acme/secret", "deepseek-chat", 1000, 2000, 4.0);
    createCompletedSessionIn("acme/secret", "secret-model", 5000, 5000, 8.0);

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .when()
        .get("/costs")
        .then()
        .statusCode(200)
        .body("totalCost", is(0.25f))
        .body("byModel", hasSize(1))
        .body("byModel[0].model", equalTo("deepseek-chat"))
        .body("byModel[0].count", equalTo(1));

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .when()
        .get("/tokens")
        .then()
        .statusCode(200)
        .body("totalTokens", equalTo(300))
        .body("byModel", hasSize(1))
        .body("byModel[0].inputTokens", equalTo(100));
  }

  @Test
  void summaryCountsOnlyTheCollaboratorsRepositoriesAndHidesInstallationWideSkips()
      throws Exception {
    createCompletedSessionIn("acme/allowed", "deepseek-chat", 100, 200, 0.25);
    createCompletedSessionIn("acme/secret", "secret-model", 1, 1, 4.0);
    createCompletedSessionIn("acme/secret", "secret-model", 1, 1, 4.0);
    createPersistedSession("acme/secret", 9, "Secret running", "sha9");

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .when()
        .get("/summary")
        .then()
        .statusCode(200)
        .body("totalReviews", equalTo(1))
        .body("completedReviews", equalTo(1))
        .body("failedReviews", equalTo(0))
        .body("totalCost", is(0.25f))
        .body("topModel", equalTo("deepseek-chat"))
        .body("skippedReviewsByReason", anEmptyMap());
  }

  @Test
  void aLoginWithNoReadableRepositorySeesNothing() throws Exception {
    when(sessionValidator.repositoryScope("nothing-token")).thenReturn(RepositoryScope.NONE);
    createCompletedSessionIn("acme/secret", "secret-model", 10, 10, 1.0);

    given()
        .cookie(COOKIE_NAME, "nothing-token")
        .when()
        .get("/sessions")
        .then()
        .statusCode(200)
        .body("total", equalTo(0))
        .body("sessions", empty());
    given()
        .cookie(COOKIE_NAME, "nothing-token")
        .when()
        .get("/costs")
        .then()
        .statusCode(200)
        .body("totalCost", is(0.0f))
        .body("byModel", empty());
    given()
        .cookie(COOKIE_NAME, "nothing-token")
        .when()
        .get("/summary")
        .then()
        .statusCode(200)
        .body("totalReviews", equalTo(0))
        .body("topModel", equalTo("N/A"));
  }

  @Test
  void feedbackAggregatesFollowTheRepositoryScope() {
    findingFeedbackService.recordFeedback(
        new FindingFeedbackService.FeedbackInput(
            TestScopes.scope("acme/secret"),
            "acme/secret",
            1,
            10L,
            1,
            FindingFeedback.SIGNAL_USEFUL,
            FindingFeedback.SOURCE_REACTION,
            "octocat",
            401L));

    given()
        .cookie(COOKIE_NAME, COLLAB_TOKEN)
        .when()
        .get("/feedback")
        .then()
        .statusCode(200)
        .body("repositories", empty());
  }

  private void createCompletedSessionIn(
      String repo, String model, int inputTokens, int outputTokens, double cost) throws Exception {
    tx.begin();
    ReviewSession s = ReviewSession.create(TestScopes.scope(repo), repo, 50, "Completed", "sha");
    s.setModel(model);
    s.setInputTokens(inputTokens);
    s.setOutputTokens(outputTokens);
    s.setCost(cost);
    s.setStatus(ReviewSession.STATUS_COMPLETED);
    s.persist();
    s.flush();
    tx.commit();
  }

  private ReviewSession createPersistedSession(String repo, int prNumber, String title, String sha)
      throws Exception {
    tx.begin();
    ReviewSession s = ReviewSession.create(TestScopes.scope(repo), repo, prNumber, title, sha);
    s.persist();
    s.flush();
    tx.commit();
    return s;
  }

  private ReviewSession createPersistedSessionAt(String repo, int prNumber, Instant timestamp)
      throws Exception {
    tx.begin();
    ReviewSession s =
        ReviewSession.create(
            TestScopes.scope(repo), repo, prNumber, "PR " + prNumber, "sha" + prNumber);
    s.setTimestamp(timestamp);
    s.persist();
    s.flush();
    tx.commit();
    return s;
  }

  private ReviewSession createPersistedCompletedSession(
      String model, int inputTokens, int outputTokens, double cost) throws Exception {
    tx.begin();
    ReviewSession s =
        ReviewSession.create(
            TestScopes.scope("test/repo"), "test/repo", 99, "Completed PR", "abc123");
    s.setModel(model);
    s.setInputTokens(inputTokens);
    s.setOutputTokens(outputTokens);
    s.setCost(cost);
    s.setStatus(ReviewSession.STATUS_COMPLETED);
    s.persist();
    s.flush();
    tx.commit();
    return s;
  }

  private ReviewSession createPersistedFailedSession(
      String model, int inputTokens, int outputTokens, double cost, String errorType)
      throws Exception {
    tx.begin();
    ReviewSession s =
        ReviewSession.create(TestScopes.scope("test/repo"), "test/repo", 98, "Failed PR", "def456");
    s.setModel(model);
    s.setInputTokens(inputTokens);
    s.setOutputTokens(outputTokens);
    s.setCost(cost);
    s.setStatus(ReviewSession.STATUS_FAILED);
    s.setErrorMessage(errorType);
    s.persist();
    s.flush();
    tx.commit();
    return s;
  }
}
