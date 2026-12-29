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
package dev.thiagogonzaga.thrillhousebot.restart;

import static dev.thiagogonzaga.thrillhousebot.github.GitHubStub.json;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.restart.FakeGitHub.Hold;
import dev.thiagogonzaga.thrillhousebot.restart.FakeGitHub.Pull;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.h2.tools.Server;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

/**
 * Whole reviews through a burst of GitHub refusals and through restarts (#1879), judged by what
 * reached GitHub. The bot is the packaged application in a process of its own, driven by signed
 * webhooks, against a loopback GitHub and a loopback model. It runs three times on one database:
 *
 * <ol>
 *   <li>One review goes through 403 and 429 answers on reads and writes. Two more are in their
 *       model call when the process gets SIGTERM, and outlast the drain time.
 *   <li>The two are run again: one finishes, and the other waits for its model when the process is
 *       killed with SIGKILL, with six first reviews at different points of their work.
 *   <li>What the kill interrupted is run again, or not. Then a push to the pull request whose
 *       review was killed after its verdict is reviewed by a model that finds nothing.
 * </ol>
 *
 * <p>What it does not cover: PostgreSQL and the native image, which the packaged build here
 * replaces with H2 (served by this JVM, so it outlives the bot as a database server would) and a
 * JVM; and GitHub itself, whose rules are only as good as {@link FakeGitHub} states them.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RestartEndToEndTest {

  private static final Duration LIMIT = Duration.ofSeconds(90);
  private static final String THROTTLED =
      "{\"message\":\"You have exceeded a secondary rate limit.\"}";
  private static final String RETRY_AFTER = "Retry-After";

  private static final String CANCELLED = "cancelled";
  private static final String FAILURE = "failure";
  private static final String CHANGES_REQUESTED = "CHANGES_REQUESTED";
  private static final String FAILED = "failed";
  private static final String INTERRUPTED = "interrupted_shutdown";
  private static final String NEW_HEAD = "abcd".repeat(10);
  private static final String NEXT_HEAD = "dcba".repeat(10);

  private TestCertificate certificate;
  private FakeGitHub gitHub;
  private FakeModel model;
  private Server database;
  private Path jar;
  private Path log;

  private Pull throttled;
  private Pull stopped;
  private Pull stoppedThenKilled;
  private Pull killed;
  private Pull killedAfterItsVerdict;
  private Pull killedBetweenItsComments;
  private Pull killedBeforeSubmitting;
  private Pull killedThenClosed;
  private Pull killedThenPushed;

  @BeforeAll
  void runTheBotThreeTimes(@TempDir Path dir) throws Exception {
    certificate = TestCertificate.in(dir);
    gitHub = new FakeGitHub(certificate.serverContext());
    model = new FakeModel();
    database = Server.createTcpServer("-tcpPort", "0", "-ifNotExists").start();
    var target = Path.of("target", "restart-bot").toAbsolutePath();
    jar = PackagedBot.build(target);
    log = target.resolve("bot.log");
    Files.writeString(log, "");
    try {
      throttleOneReviewThenStop();
      runTheStoppedAgainThenKill();
      runTheKilledAgain();
    } catch (AssertionError e) {
      throw new AssertionError(e.getMessage() + "\n" + Files.readString(log), e);
    }
  }

  @AfterAll
  void close() {
    gitHub.close();
    model.close();
    database.stop();
  }

  private void throttleOneReviewThenStop() throws Exception {
    gitHub.refuseNext("POST", "/check-runs$", json(403, THROTTLED, RETRY_AFTER, "1"));
    gitHub.refuseNext("GET", "/pulls/1/files", json(429, THROTTLED, RETRY_AFTER, "1"));
    gitHub.refuseNext("GET", "/pulls/1/reviews", json(403, THROTTLED));
    gitHub.refuseNext("GET", "/issues/1/comments", json(429, THROTTLED));
    gitHub.refuseNext("POST", "/issues/1/comments", json(429, THROTTLED, RETRY_AFTER, "1"));
    gitHub.refuseNext("POST", "/graphql", json(403, THROTTLED, RETRY_AFTER, "1"));
    gitHub.refuseNext("POST", "/pulls/1/reviews/\\d+/events", json(429, THROTTLED));
    gitHub.refuseNext("PATCH", "/check-runs/", json(403, THROTTLED, RETRY_AFTER, "1"));
    try (var bot = start()) {
      throttled = open(bot, 1);
      Eventually.within(LIMIT, "the throttled review ends", () -> ended(throttled, 1));
      stopped = openAtItsModel(bot, 2);
      stoppedThenKilled = openAtItsModel(bot, 3);
      bot.stop();
    }
  }

  private void runTheStoppedAgainThenKill() throws Exception {
    model.release(title(2));
    try (var bot = start()) {
      Eventually.within(LIMIT, "the stopped review runs again", () -> ended(stopped, 2));
      Eventually.within(LIMIT, "the other waits again", () -> model.callsWith(title(3)) == 2);
      killed = openAtItsModel(bot, 4);
      killedThenClosed = openAtItsModel(bot, 8);
      killedThenPushed = openAtItsModel(bot, 9);
      // With no pending review to hold them, the comments go out one by one.
      gitHub.refuseNext("POST", "/pulls/6/reviews$", json(422, "{\"message\":\"refused\"}"));
      var secondComment = gitHub.hold("POST", "/pulls/6/comments$", 1);
      var submission = gitHub.hold("POST", "/pulls/7/reviews/\\d+/events", 0);
      killedBetweenItsComments = open(bot, 6);
      killedBeforeSubmitting = open(bot, 7);
      reached(secondComment);
      reached(submission);
      var conclusion = gitHub.hold("PATCH", "/check-runs/", 0);
      killedAfterItsVerdict = open(bot, 5);
      reached(conclusion);
      bot.kill();
      List.of(secondComment, submission, conclusion).forEach(gitHub::release);
    }
  }

  private void runTheKilledAgain() throws Exception {
    List.of(3, 4, 8, 9).forEach(number -> model.release(title(number)));
    killedThenClosed.state = "closed";
    killedThenPushed.head = NEW_HEAD;
    try (var bot = start()) {
      Eventually.within(
          LIMIT,
          "every killed review is dealt with",
          () ->
              ended(stoppedThenKilled, 2)
                  && ended(killed, 2)
                  && ended(killedAfterItsVerdict, 1)
                  && ended(killedBetweenItsComments, 2)
                  && ended(killedBeforeSubmitting, 2)
                  && ended(killedThenClosed, 1)
                  && ended(killedThenPushed, 2));
      model.findsNothing(title(5));
      killedAfterItsVerdict.head = NEXT_HEAD;
      bot.deliver("pull_request", gitHub.event("synchronize", killedAfterItsVerdict));
      Eventually.within(
          LIMIT, "the push after the kill is reviewed", () -> ended(killedAfterItsVerdict, 2));
      // Lets the reviews that posted last store their sessions.
      bot.stop();
    }
  }

  private PackagedBot start() throws Exception {
    return PackagedBot.start(
        jar,
        log,
        certificate,
        Map.ofEntries(
            Map.entry("GITHUB_API_URL", gitHub.url()),
            Map.entry("GITHUB_GRAPHQL_URL", gitHub.url() + "/graphql"),
            Map.entry("GITHUB_APP_ID", "12345"),
            Map.entry("GITHUB_PRIVATE_KEY", appKey()),
            Map.entry("GITHUB_WRITE_MIN_INTERVAL", "10ms"),
            Map.entry("AI_API_KEY", "restart-test"),
            Map.entry("AI_BASE_URL", model.url()),
            Map.entry("DASHBOARD_URL", "https://bot.example"),
            Map.entry("OTEL_SDK_DISABLED", "true"),
            Map.entry("REVIEW_VERIFIER_ENABLED", "false"),
            Map.entry("REVIEW_SHUTDOWN_DRAIN_TIMEOUT", "1s"),
            Map.entry("AUTO_REVIEW_MAX_CONCURRENT_PER_REPO", "10"),
            Map.entry("DATABASE_URL", databaseUrl())));
  }

  private String databaseUrl() {
    return "jdbc:h2:tcp://localhost:"
        + database.getPort()
        + "/mem:restart;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
        + "DEFAULT_NULL_ORDERING=HIGH";
  }

  /** The throwaway key the test configuration holds. */
  private static String appKey() throws Exception {
    var properties = new Properties();
    try (var in = RestartEndToEndTest.class.getResourceAsStream("/application.properties")) {
      properties.load(in);
    }
    return properties.getProperty("thrillhousebot.github.private-key");
  }

  private static String title(int number) {
    return "Change " + number;
  }

  /** Opens a pull request the model has two findings on, and tells the bot of it. */
  private Pull open(PackagedBot bot, int number) throws Exception {
    var pull = gitHub.open(number, title(number));
    assertEquals(200, bot.deliver("pull_request", gitHub.event("opened", pull)));
    return pull;
  }

  /** {@link #open}, returning once the review waits for an answer the model does not give. */
  private Pull openAtItsModel(PackagedBot bot, int number) throws Exception {
    model.hold(title(number));
    var pull = open(bot, number);
    Eventually.within(LIMIT, "the model is asked", () -> model.callsWith(title(number)) == 1);
    return pull;
  }

  private static void reached(Hold hold) throws InterruptedException {
    assertTrue(hold.reached().await(LIMIT.toSeconds(), TimeUnit.SECONDS), hold::toString);
  }

  private static boolean ended(Pull pull, int checkRuns) {
    return pull.checkRuns.size() == checkRuns && !pull.conclusions().contains("in_progress");
  }

  /** One summary, one verdict and one thread for each finding, whatever the review went through. */
  private static void assertReviewedOnce(Pull pull) {
    assertAll(
        () -> assertEquals(1, pull.summaries().size(), "summaries"),
        () -> assertEquals(List.of(CHANGES_REQUESTED), pull.verdicts(), "verdicts"),
        () -> assertEquals(List.of(5, 11), pull.threadLines(), "threads"),
        () -> assertTrue(pull.pending.isEmpty(), "a pending review was left behind"));
  }

  /** What the database holds of the pull request's reviews, oldest first. */
  private List<String> sessions(int number) throws Exception {
    var sessions = new ArrayList<String>();
    try (var connection = DriverManager.getConnection(databaseUrl());
        var query =
            connection.prepareStatement(
                "SELECT startedby, status, failurecategory FROM reviewsession WHERE prnumber = ?"
                    + " ORDER BY id")) {
      query.setInt(1, number);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          sessions.add(rows.getString(1) + " " + rows.getString(2) + " " + rows.getString(3));
        }
      }
    }
    return sessions;
  }

  @Test
  void aBurstOfRefusalsDelaysAReviewAndChangesNothingItPosts() throws Exception {
    assertTrue(gitHub.refusedAll(), "every refusal was met");
    assertReviewedOnce(throttled);
    assertEquals(List.of(FAILURE), throttled.conclusions());
    assertEquals(List.of("event completed null"), sessions(1));
  }

  @Test
  void aReviewStoppedPastTheDrainTimeIsRunAgain() throws Exception {
    assertReviewedOnce(stopped);
    assertEquals(List.of(FAILURE, FAILURE), stopped.conclusions());
    assertEquals(
        List.of("event " + FAILED + " " + INTERRUPTED, "restart completed null"), sessions(2));
  }

  @Test
  void aSecondInterruptionStartsNoThirdRun() throws Exception {
    assertEquals(2, model.callsWith(title(3)));
    assertEquals(List.of(), stoppedThenKilled.verdicts());
    assertEquals(List.of(FAILURE, CANCELLED), stoppedThenKilled.conclusions());
    assertEquals(
        List.of("event " + FAILED + " " + INTERRUPTED, "restart " + FAILED + " " + INTERRUPTED),
        sessions(3));
  }

  @Test
  void aReviewKilledInItsModelCallIsRunAgain() throws Exception {
    assertReviewedOnce(killed);
    assertEquals(List.of(CANCELLED, FAILURE), killed.conclusions());
    assertEquals(
        List.of("event " + FAILED + " " + INTERRUPTED, "restart completed null"), sessions(4));
  }

  @Test
  void aReviewKilledAfterItsVerdictIsNotRunAgainAndTheNextOneKnowsItsFindings() throws Exception {
    // The second verdict is the push's. It found nothing, and it does not approve over the threads.
    assertEquals(List.of(CHANGES_REQUESTED, CHANGES_REQUESTED), killedAfterItsVerdict.verdicts());
    assertEquals(List.of(FAILURE, FAILURE), killedAfterItsVerdict.conclusions());
    assertEquals(List.of(5, 11), killedAfterItsVerdict.threadLines());
    assertEquals(1, killedAfterItsVerdict.summaries().size());
    assertEquals(
        List.of("event failed interrupted_after_posting", "event completed null"), sessions(5));
  }

  @Test
  void aReviewKilledBetweenItsCommentsPostsOnlyWhatIsMissing() throws Exception {
    assertReviewedOnce(killedBetweenItsComments);
    assertEquals(List.of(CANCELLED, FAILURE), killedBetweenItsComments.conclusions());
    assertEquals(
        List.of("event failed interrupted_after_posting", "restart completed null"), sessions(6));
  }

  @Test
  void aReviewKilledBeforeSubmittingLeavesNoPendingReview() throws Exception {
    assertReviewedOnce(killedBeforeSubmitting);
    assertEquals(List.of(CANCELLED, FAILURE), killedBeforeSubmitting.conclusions());
    assertEquals(
        List.of("event " + FAILED + " " + INTERRUPTED, "restart completed null"), sessions(7));
  }

  @Test
  void aPullRequestClosedWhileTheBotWasDownIsLeftAloneButForItsCheckRun() throws Exception {
    assertEquals(1, model.callsWith(title(8)));
    assertEquals(List.of(), killedThenClosed.comments);
    assertEquals(List.of(CANCELLED), killedThenClosed.conclusions());
    assertEquals(List.of("event " + FAILED + " " + INTERRUPTED), sessions(8));
  }

  @Test
  void aHeadPushedWhileTheBotWasDownIsTheOneReviewed() {
    assertReviewedOnce(killedThenPushed);
    assertEquals(NEW_HEAD, killedThenPushed.checkRuns.getLast().get("head_sha"));
    assertEquals(NEW_HEAD, killedThenPushed.reviews.getLast().get("commit_id"));
  }
}
