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
package dev.thiagogonzaga.thrillhousebot.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * The summary comment across rounds (#917): each round builds its verdict with the real {@link
 * VerdictBuilder}, {@link FollowUpAnalyzer} and {@link PrSummaryGenerator}, and publishes it
 * through {@link ReviewPublisher#publishSummary} — the first round creating the comment, every
 * later round editing it in place. The edited body must describe the pull request as it stands:
 * every earlier finding still open plus the round's new ones, in the risk counts, Key Findings and
 * "Things to double-check".
 */
class SummaryAcrossRoundsTest {

  private static final String FILE = "src/Main.java";

  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  private static final GitHubReviewClient.ReviewResponse.User BOT_USER =
      new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");

  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);

  /** The head every round reviews: each finding's anchor is still in it. */
  private static final String PATCH =
      """
      @@ -10,0 +10,4 @@
      +String sql = "SELECT * FROM t WHERE id = " + input;
      +int total = count * price;
      +log(user.name());
      +String unused = "";\
      """;

  private static final ReviewResponse.Finding CRITICAL =
      new ReviewResponse.Finding(
          "critical",
          "high",
          FILE,
          10,
          "SQL injection through string concatenation",
          "The query concatenates request input into SQL text.",
          "String sql = \"SELECT * FROM t WHERE id = \" + input;",
          "use a prepared statement");

  private static final ReviewResponse.Finding HIGH =
      new ReviewResponse.Finding(
          "high",
          "high",
          FILE,
          20,
          "Integer overflow on order total",
          "Multiplying two ints can wrap for large carts.",
          "int total = count * price;",
          "long total = (long) count * price;");

  /** Low confidence at medium risk: routed to "Things to double-check", never inline. */
  private static final ReviewResponse.Finding DOUBLE_CHECK =
      new ReviewResponse.Finding(
          "medium",
          "low",
          FILE,
          30,
          "Possible null user before logging",
          "The logger dereferences a user that may be absent on anonymous requests.",
          "log(user.name());",
          null);

  private static final ReviewResponse.Finding NEW_IN_ROUND_TWO =
      new ReviewResponse.Finding(
          "medium",
          "high",
          FILE,
          40,
          "Dead local variable",
          "The empty string is assigned and never read.",
          "String unused = \"\";",
          null);

  private static final ReviewResponse ROUND_ONE =
      new ReviewResponse(List.of(CRITICAL, HIGH, DOUBLE_CHECK), List.of(), null);

  // #934's shapes. ThrillhouseBot-test#139 (Scala): a HIGH SQL injection and a second finding on
  // the same line. #145 (Node): a null-body CRITICAL and a LOW whose text restates it, one line.

  private static final String REPO = "app/EventRepository.scala";

  private static final String REPO_PATCH =
      """
      @@ -15,0 +15,1 @@
      +sql"SELECT * FROM events WHERE container = $containerId"      """;

  private static final String SERVER = "api/server.js";

  private static final String SERVER_PATCH =
      """
      @@ -32,0 +32,1 @@
      +const name = req.body.name;      """;

  /** ThrillhouseBot-test#176 (#961): the config table's rows 7-10 and the events handler. */
  private static final String DOC_PATCH =
      """
      @@ -7,0 +7,4 @@
      +| `CARRIER_TOKEN` | Carrier API token | |
      +| `TRACKED_PORTS` | UN/LOCODE port list to keep events for, e.g. `NLRTM SGSIN` | empty |
      +| `POLL_INTERVAL` | How often the carrier feed is polled | 30 |
      +| `FREE_DAYS` | Days a container may stay before demurrage starts | |\
      """;

  private static final String MAIN_PATCH =
      """
      @@ -46,0 +46,1 @@
      +case ("GET", Some("events")) => reply(ex, 200, repo.findByContainer(id, q).mkString("\\n"))\
      """;

  private static final Map<String, String> PATCHES =
      Map.of(
          FILE,
          PATCH,
          REPO,
          REPO_PATCH,
          SERVER,
          SERVER_PATCH,
          DefectIdentityTest.DOC,
          DOC_PATCH,
          DefectIdentityTest.MAIN,
          MAIN_PATCH);

  private static final ReviewResponse.Finding SQL_INJECTION =
      new ReviewResponse.Finding(
          "high",
          "high",
          REPO,
          15,
          "SQL injection via unvalidated container id in findByContainer",
          "The container id is interpolated into the SQL text of findByContainer without"
              + " validation, so a crafted container id injects SQL.",
          "sql\"SELECT * FROM events WHERE container = $containerId\"",
          null);

  private static final ReviewResponse.Finding UNVALIDATED_ID =
      new ReviewResponse.Finding(
          "medium",
          "high",
          REPO,
          15,
          "Container id is not validated in findByContainer",
          "findByContainer accepts any container id without validation before it reaches the SQL"
              + " text.",
          "sql\"SELECT * FROM events WHERE container = $containerId\"",
          null);

  private static final ReviewResponse.Finding NULL_BODY =
      new ReviewResponse.Finding(
          "critical",
          "high",
          SERVER,
          32,
          "Null request body crashes the server",
          "req.body is dereferenced without a null check, so a request with no JSON body throws"
              + " and crashes the server process.",
          "const name = req.body.name;",
          null);

  private static final ReviewResponse.Finding NULL_BODY_LOW =
      new ReviewResponse.Finding(
          "low",
          "high",
          SERVER,
          32,
          "req.body.name read without a null check",
          "req.body is dereferenced without a null check when a request has no JSON body.",
          "const name = req.body.name;",
          null);

  private static final ReviewResponse SHAPES_ROUND =
      new ReviewResponse(
          List.of(SQL_INJECTION, UNVALIDATED_ID, NULL_BODY, NULL_BODY_LOW), List.of(), null);

  private final ObjectMapper mapper = new ObjectMapper();

  /** The diff every round's context reads; a test that moves the head replaces it. */
  private Map<String, String> patches = PATCHES;

  private final GitHubCommentClient commentClient = mock(GitHubCommentClient.class);

  private final VerdictBuilder builder =
      new VerdictBuilder(
          new PrSummaryGenerator(false),
          new FollowUpAnalyzer(mapper),
          BOT,
          BlockingStrictness.BALANCED);

  private final GitHubReviewClient reviewClient = mock(GitHubReviewClient.class);

  private final ReviewPublisher publisher =
      new ReviewPublisher(
          reviewClient,
          commentClient,
          mock(ReviewThreadService.class),
          mock(SuggestionFormatter.class),
          mock(FollowUpAnalyzer.class),
          mock(PrLabeler.class),
          configWithWriteBudget(),
          BOT,
          new PendingReviewGuard());

  /** A test PR (one file, +4) is over these thresholds, so only the #933 guard can silence it. */
  private final VerdictBuilder nudgingBuilder =
      new VerdictBuilder(
          new PrSummaryGenerator(false, new LargePrNudge(true, 1, 0)),
          new FollowUpAnalyzer(mapper),
          BOT,
          BlockingStrictness.BALANCED);

  private static final CiStatusEvaluator.CiEvaluation CI_FAILING =
      new CiStatusEvaluator.CiEvaluation(
          List.of(new ReviewResult.CiCheck("test", "check-run", "failing", "failure")), false);

  private final DiffBudgetPlanner.BudgetPlan plan =
      new DiffBudgetPlanner.BudgetPlan(
          List.of(), List.of(), List.of(), true, null, null, null, null);

  @Test
  void aReviewWithNoNewFindingsKeepsEveryStillOpenFindingInTheEditedSummary() {
    var first = publishFirstRound();
    assertRisk(first, 1, 1, 1, 0);

    // /review on the unchanged head: the model reports the two inline findings still open and
    // says nothing about the double-check one, which the backstop holds because its code is still
    // in the diff and nobody cleared it.
    var round =
        new ReviewResponse(
            List.of(),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")),
            null);
    var result = builder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);
    var edited = publishFollowUp(result, first);

    assertEquals(3, result.unresolvedPreviousCount());
    assertEquals(result.unresolvedPreviousCount(), result.openPreviousFindings().size());
    assertRisk(edited, 1, 1, 1, 0);
    var keyFindings = section(edited, "### Key Findings");
    assertTrue(keyFindings.contains(CRITICAL.title()), edited);
    assertTrue(keyFindings.contains(HIGH.title()), edited);
    assertTrue(keyFindings.contains(PrSummaryGenerator.CARRIED_NOTE), edited);
    assertTrue(section(edited, "### Things to double-check").contains(DOUBLE_CHECK.title()));
    assertTrue(edited.contains("| ⚠️ Still present | 3 |"), edited);
    assertTrue(edited.contains(PrSummaryGenerator.carriedCountNote(3)), edited);
    assertFalse(edited.contains(PrSummaryGenerator.ZERO_ISSUES_MESSAGE), edited);
  }

  /**
   * #1436: the review body states how many earlier findings are open, so it lists exactly those,
   * with a link to the thread where there is one. The rows are then fed to the review-body fallback
   * a later round uses when no response was persisted, which must not offer them as findings
   * (#455).
   */
  @Test
  void theReviewBodyListsExactlyTheFindingsItCountsAsStillOpen() {
    publishFirstRound();
    var threads = List.of(rootComment(101L, CRITICAL, 1), rootComment(102L, HIGH, 2));
    var round =
        new ReviewResponse(
            List.of(),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")),
            null);
    var result = builder.build(followUp(List.of(ROUND_ONE), threads, PATCH), round, CI_CLEAR, plan);

    var body = postedReviewBody(result, "", threads);

    var counted = VerdictDigest.without(body);
    var rows = counted.lines().filter(line -> line.startsWith("- ")).toList();
    assertEquals(3, result.unresolvedPreviousCount());
    assertEquals(result.unresolvedPreviousCount(), rows.size(), body);
    assertTrue(body.contains("**Changes requested: 2 findings block this merge.**"), body);
    assertTrue(
        counted.startsWith(
            ReadBackMarkers.STATUS + "\n" + ReviewResult.unresolvedPreviousMessage(3)),
        body);
    assertEquals(
        List.of(
            "- `src/Main.java:10` — "
                + CRITICAL.title()
                + " ([thread](https://github.com/o/r/pull/1#discussion_r101))",
            "- `src/Main.java:20` — "
                + HIGH.title()
                + " ([thread](https://github.com/o/r/pull/1#discussion_r102))",
            "- `src/Main.java:30` — " + DOUBLE_CHECK.title() + OpenFindingNames.DOUBLE_CHECK_MARK),
        rows);
    assertEquals("", priorContextFrom(body));
  }

  /**
   * #1436 with a finding raised in the same round: only the delta section states the open count
   * then, and the list under it names those findings, never the new one.
   */
  @Test
  void aWithFindingsReviewListsTheStillOpenOnesUnderItsDeltaAndALaterRoundSkipsThem() {
    publishFirstRound();
    var round =
        new ReviewResponse(
            List.of(NEW_IN_ROUND_TWO),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")),
            null);
    var result = builder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);
    var delta = FollowUpDeltaSummary.DELTA_HEADING + "\n\n- **Previous findings still open:** 3";

    var body = postedReviewBody(result, delta, List.of());

    var listAt = body.indexOf(OpenFindingNames.REVIEW_BODY_LEAD_IN);
    assertTrue(listAt > body.indexOf(delta), body);
    var rows = body.substring(listAt).lines().filter(line -> line.startsWith("- ")).toList();
    assertEquals(result.unresolvedPreviousCount(), rows.size(), body);
    assertFalse(body.substring(listAt).contains(NEW_IN_ROUND_TWO.title()), body);
    var context = priorContextFrom(body);
    assertFalse(context.contains(CRITICAL.title()), context);
    assertFalse(context.contains(DOUBLE_CHECK.title()), context);
    assertFalse(context.contains(OpenFindingNames.REVIEW_BODY_LEAD_IN), context);
  }

  /** The same on the path where the round's new finding opens no thread and the body lists it. */
  @Test
  void aReviewThatThreadsNothingStillListsTheStillOpenFindingsUnderItsDelta() {
    publishFirstRound();
    var speculative =
        new ReviewResponse.Finding(
            "medium",
            "low",
            FILE,
            40,
            "Unused value may hide a missing assignment",
            "The empty string may have been meant to hold the input.",
            "String unused = \"\";",
            null);
    var round =
        new ReviewResponse(
            List.of(speculative),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
            null);
    var result = builder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);

    var body =
        postedReviewBody(result, FollowUpDeltaSummary.DELTA_HEADING + "\n\n- delta", List.of());

    var listAt = body.indexOf(OpenFindingNames.REVIEW_BODY_LEAD_IN);
    assertTrue(listAt >= 0, body);
    var rows = body.substring(listAt).lines().filter(line -> line.startsWith("- ")).toList();
    assertEquals(result.unresolvedPreviousCount(), rows.size(), body);
    assertFalse(body.substring(listAt).contains(speculative.title()), body);
  }

  /** Without a delta section a with-findings body states no open count, so it lists nothing. */
  @Test
  void aWithFindingsReviewThatStatesNoOpenCountListsNothing() {
    publishFirstRound();
    var round =
        new ReviewResponse(
            List.of(NEW_IN_ROUND_TWO),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
            null);
    var result = builder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);

    var body = postedReviewBody(result, "", List.of());

    assertFalse(body.contains(OpenFindingNames.REVIEW_BODY_LEAD_IN), body);
  }

  @Test
  void aLaterRoundSkipsAReviewBodyWhoseWordingItDoesNotKnow() {
    publishFirstRound();
    var unresolved =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"));
    var quiet =
        builder.build(
            followUp(List.of(ROUND_ONE), List.of()),
            new ReviewResponse(List.of(), unresolved, null),
            CI_CLEAR,
            plan);
    var quietBody = reworded(postedReviewBody(quiet, "", List.of()));
    var busy =
        builder.build(
            followUp(List.of(ROUND_ONE), List.of()),
            new ReviewResponse(List.of(NEW_IN_ROUND_TWO), unresolved, null),
            CI_CLEAR,
            plan);
    var delta = FollowUpDeltaSummary.render(busy, List.of(), Finding::postsInline).orElseThrow();
    var busyBody = reworded(postedReviewBody(busy, delta, List.of()));

    assertTrue(quietBody.contains(CRITICAL.title()), quietBody);
    assertEquals("", priorContextFrom(quietBody));
    assertTrue(busyBody.contains(CRITICAL.title()), busyBody);
    var context = priorContextFrom(busyBody);
    assertFalse(context.contains(CRITICAL.title()), context);
    assertFalse(context.contains(DOUBLE_CHECK.title()), context);
  }

  /** {@code body} as a release that words its headings and lead-ins differently would post it. */
  private static String reworded(String body) {
    var other =
        body.replace(FollowUpDeltaSummary.DELTA_HEADING, "## Mudanças desde a última revisão")
            .replace(OpenFindingNames.REVIEW_BODY_LEAD_IN, "O ThrillhouseBot ainda lista ")
            .replace("No new issues in this revision, but", "Nada novo nesta revisão, mas")
            .replace("previous finding(s)", "achado(s) anterior(es)")
            .replace("Previous findings", "Achados anteriores");
    assertFalse(other.contains("previous finding"), other);
    return other;
  }

  /** What a later round with no persisted response reads out of the review {@code body}. */
  private static String priorContextFrom(String body) {
    return new FollowUpAnalyzer(new ObjectMapper())
        .buildPreviousFindingsContext(
            List.of(new GitHubReviewClient.ReviewResponse(1L, body, "COMMENTED", "sha", BOT_USER)),
            BOT);
  }

  private String postedReviewBody(
      ReviewResult result,
      String delta,
      List<GitHubReviewClient.PullRequestComment> inlineComments) {
    publisher.postReview(
        new ReviewPublisher.PostReviewRequest(
            "auth",
            "o",
            "r",
            1,
            "sha",
            result,
            new DiffLineResolver(Map.of(FILE, PATCH)),
            false,
            List.of(),
            delta,
            List.of(),
            finding -> "",
            false,
            inlineComments));
    var captor = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient, atLeastOnce())
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), captor.capture());
    var reviews = captor.getAllValues();
    return reviews.get(reviews.size() - 1).body();
  }

  /**
   * #1075 (ThrillhouseBot-test#254): round two raised nothing new, the finding that explains the
   * failing test is open since round one, and the summary call wrote that no finding explains the
   * failure. The overview's sentence is computed over every finding the summary lists, so it names
   * the carried finding instead.
   */
  @Test
  void theCiSentenceNamesTheFindingStillOpenFromAnEarlierRound() {
    var cited =
        new ReviewResponse.Finding(
            "high",
            "high",
            FILE,
            20,
            "Integer overflow on order total",
            "Multiplying two ints wraps, and the test 'order total survives a large cart' fails on"
                + " this commit.",
            "int total = count * price;",
            "long total = (long) count * price;");
    var summary =
        new ReviewResponse.Summary(
            0,
            0,
            0,
            0,
            0,
            "Request changes.",
            "Adds order totals. CI on this commit fails the check 'test' (failing test 'order"
                + " total survives a large cart'), which no finding among the three verified above"
                + " explains.",
            List.of(),
            List.of(),
            List.of(),
            null,
            List.of());
    var round =
        new ReviewResponse(
            List.of(),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
            summary);

    var result =
        builder.build(
            followUp(List.of(new ReviewResponse(List.of(cited), List.of(), null)), List.of()),
            round,
            CI_CLEAR,
            plan,
            "",
            CiFailureCitations.parse(
                """
                ### test (conclusion: failure)
                Failing tests named in the job log:
                - \u2716 order total survives a large cart (2.1ms)
                """));

    var purpose = section(result.summaryMarkdown(), "### What this PR does");
    assertTrue(
        purpose.contains(
            "Adds order totals. CI on this commit fails the check \"test\" (failing test \"order"
                + " total survives a large cart\"), which the finding \"Integer overflow on order"
                + " total\" explains."),
        purpose);
    assertFalse(purpose.contains("no finding"), purpose);
  }

  @Test
  void aFindingResolvedInRoundTwoLeavesTheSummaryAndANewOneJoinsIt() {
    var first = publishFirstRound();

    var round =
        new ReviewResponse(
            List.of(NEW_IN_ROUND_TWO),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "resolved", "now a prepared statement"),
                new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still there")),
            null);
    var result = builder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);
    var edited = publishFollowUp(result, first);

    assertRisk(edited, 0, 1, 2, 0);
    assertFalse(edited.contains(CRITICAL.title()), edited);
    var keyFindings = section(edited, "### Key Findings");
    assertTrue(keyFindings.contains(HIGH.title() + " (`" + FILE + ":20`) "), edited);
    // The round's own finding is not marked as carried; the earlier one is.
    assertTrue(keyFindings.contains(NEW_IN_ROUND_TWO.title() + " (`" + FILE + ":40`)\n"), edited);
    assertTrue(
        keyFindings.contains(
            HIGH.title() + " (`" + FILE + ":20`) " + PrSummaryGenerator.CARRIED_NOTE),
        edited);
    assertTrue(section(edited, "### Things to double-check").contains(DOUBLE_CHECK.title()));

    // The delta comment of the same round counts what the summary lists.
    var delta =
        FollowUpDeltaSummary.render(result, ROUND_ONE.findings(), Finding::postsInline)
            .orElseThrow();
    assertTrue(delta.contains("**New findings this round:** 1"), delta);
    assertTrue(delta.contains("**Previous findings resolved:** 1"), delta);
    assertTrue(
        delta.contains("**Previous findings still open:** " + result.openPreviousFindings().size()),
        delta);
  }

  @Test
  void aDoubleCheckItemSurvivesRoundsUntilAMaintainerClearsIt() {
    var first = publishFirstRound();
    var quietRound =
        new ReviewResponse(
            List.of(),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")),
            null);

    // Round two found nothing, so round three still reports on round one and the double-check
    // item comes from the backstop's replay of both rounds.
    var second = builder.build(followUp(List.of(ROUND_ONE), List.of()), quietRound, CI_CLEAR, plan);
    var secondBody = publishFollowUp(second, first);
    var third =
        builder.build(
            followUp(List.of(quietRound, ROUND_ONE), List.of()), quietRound, CI_CLEAR, plan);
    var thirdBody = publishFollowUp(third, secondBody);

    assertTrue(section(thirdBody, "### Things to double-check").contains(DOUBLE_CHECK.title()));
    assertRisk(thirdBody, 1, 1, 1, 0);

    var clear =
        new GitHubCommentClient.IssueComment(
            900L,
            "@thrillhousebot resolved `"
                + FILE
                + ":30` — "
                + DOUBLE_CHECK.title()
                + "\n\nAnonymous requests never reach this logger.",
            new GitHubReviewClient.ReviewResponse.User("maintainer"),
            "MEMBER");
    var cleared =
        builder.build(
            followUp(List.of(quietRound, ROUND_ONE), List.of(clear)), quietRound, CI_CLEAR, plan);
    var clearedBody = publishFollowUp(cleared, thirdBody);

    assertFalse(clearedBody.contains("### Things to double-check"), clearedBody);
    assertFalse(clearedBody.contains(DOUBLE_CHECK.title()), clearedBody);
    assertRisk(clearedBody, 1, 1, 0, 0);
  }

  /**
   * #933: a follow-up round that opened nothing new while earlier findings stay open. Seen on a
   * CI-held `/review` of an unchanged head: the summary carried the "Large PR — no inline findings"
   * note and the review body opened "found no issues in this PR" under CHANGES_REQUESTED. No
   * surface may claim the pull request is clean while anything is open.
   */
  @Test
  void aFollowUpWithNoNewFindingsNeverCallsThePrCleanWhileEarlierFindingsAreOpen() {
    var first = publishFirstRound();
    var round =
        new ReviewResponse(
            List.of(),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")),
            null);

    var result =
        nudgingBuilder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_FAILING, plan);
    var summary = publishFollowUp(result, first);
    var body = postedReviewBody(result);
    var checkSummary = VerdictBuilder.checkSummaryForResult(result);

    assertEquals(0, result.totalFindings());
    assertEquals(3, result.unresolvedPreviousCount());
    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
    assertFalse(summary.contains(LargePrNudge.NUDGE_HEADING), summary);
    assertFalse(summary.contains("opened no inline findings"), summary);
    assertFalse(summary.contains(PrSummaryGenerator.ZERO_ISSUES_MESSAGE), summary);
    assertTrue(body.startsWith(VerdictDigest.START + "\n**Changes requested: "), body);
    assertTrue(
        VerdictDigest.without(body)
            .startsWith(ReadBackMarkers.STATUS + "\n" + ReviewResult.unresolvedPreviousMessage(3)),
        body);
    assertTrue(body.contains(ReviewResult.CI_PENDING_ALSO_LEAD_IN), body);
    assertFalse(body.contains("found no issues"), body);
    assertTrue(checkSummary.contains("3 previous finding(s) remain unresolved"), checkSummary);
    // The delta comment (it posts only on a round that moved something) would count the same
    // set: its "still open" line is the same unresolvedPreviousCount the body states.
    assertEquals(result.unresolvedPreviousCount(), result.openPreviousFindings().size());
  }

  /** The other half of #933: with nothing earlier open, the clean wording is still right. */
  @Test
  void aFollowUpThatClosedEverythingKeepsTheCleanWording() {
    var first = publishFirstRound();
    var round =
        new ReviewResponse(
            List.of(),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "resolved", "prepared statement"),
                new ReviewResponse.PreviousFindingStatus(2, "resolved", "widened to long"),
                new ReviewResponse.PreviousFindingStatus(3, "resolved", "null-guarded")),
            null);

    var held =
        nudgingBuilder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_FAILING, plan);
    assertEquals(0, held.unresolvedPreviousCount());
    assertTrue(held.openPreviousFindings().isEmpty());
    var heldSummary = publishFollowUp(held, first);
    assertTrue(heldSummary.contains(LargePrNudge.NUDGE_HEADING), heldSummary);
    var heldBody = postedReviewBody(held);
    assertTrue(
        heldBody.startsWith(
            ReadBackMarkers.STATUS + "\n" + ReviewResult.NO_ISSUES_CI_PENDING_LEAD_IN),
        heldBody);
    assertFalse(heldBody.contains("remain unresolved"), heldBody);
    assertFalse(
        VerdictBuilder.checkSummaryForResult(held).contains("remain unresolved"),
        VerdictBuilder.checkSummaryForResult(held));

    var approved =
        nudgingBuilder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);
    assertEquals(ReviewState.APPROVE, approved.reviewState());
    var approvedSummary = publishFollowUp(approved, heldSummary);
    assertTrue(approvedSummary.contains(PrSummaryGenerator.ZERO_ISSUES_MESSAGE), approvedSummary);
    assertTrue(approvedSummary.contains(LargePrNudge.NUDGE_HEADING), approvedSummary);
    assertEquals(
        PrSummaryGenerator.ZERO_ISSUES_MESSAGE, VerdictBuilder.checkSummaryForResult(approved));
  }

  // #934: the carried set is the still-open set by identity.

  // #947 / #948: a round older than the effective previous one. Once round two raises anything,
  // round one's findings have no id this round's model reports on; only the backstop keeps them.

  private static final ReviewResponse.Finding RACE =
      new ReviewResponse.Finding(
          "high",
          "high",
          FILE,
          11,
          "Concurrent requests race on the shared order total",
          "Every request thread writes the shared total with no synchronization, so concurrent"
              + " requests corrupt it.",
          "int total = count * price;",
          "guard the update with a lock");

  private static final ReviewResponse.Finding LOW_NOTE =
      new ReviewResponse.Finding(
          "low",
          "high",
          FILE,
          13,
          "Placeholder string has no explaining comment",
          "The empty placeholder is not explained.",
          "String unused = \"\";",
          null);

  /** Round one: CRITICAL (1), HIGH (2), a double-check item (3) and a concurrency HIGH (4). */
  private static final ReviewResponse ROUND_ONE_WITH_RACE =
      new ReviewResponse(List.of(CRITICAL, HIGH, DOUBLE_CHECK, RACE), List.of(), null);

  /** Round two raised one finding and reported every round-one finding still open. */
  private static final ReviewResponse ROUND_TWO_RAISED_ONE =
      new ReviewResponse(
          List.of(NEW_IN_ROUND_TWO),
          List.of(
              new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
              new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"),
              new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still there"),
              new ReviewResponse.PreviousFindingStatus(4, "unresolved", "still there")),
          null);

  /** Round three: one LOW finding, and round two's finding reported still open. */
  private static final ReviewResponse ROUND_THREE =
      new ReviewResponse(
          List.of(LOW_NOTE),
          List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
          null);

  private static final String WRONG_DECLINE =
      "Declining: this cannot run concurrently. Requests are handled one at a time, so there is"
          + " no race here.";

  /** The bot's root comment for round one's finding {@code id}, as it posts one. */
  private static GitHubReviewClient.PullRequestComment rootComment(
      long commentId, ReviewResponse.Finding finding, int id) {
    return new GitHubReviewClient.PullRequestComment(
        commentId,
        null,
        finding.file(),
        "**🟠 "
            + finding.risk().toUpperCase(java.util.Locale.ROOT)
            + " — "
            + finding.title()
            + "**\n\n"
            + finding.description()
            + "\n\n"
            + SuggestionFormatter.findingMarker(id),
        BOT_USER,
        null);
  }

  private static GitHubReviewClient.PullRequestComment maintainerReply(
      long commentId, long rootId, String body) {
    return new GitHubReviewClient.PullRequestComment(
        commentId,
        rootId,
        FILE,
        body,
        new GitHubReviewClient.ReviewResponse.User("maintainer"),
        "OWNER");
  }

  private ReviewResult roundThree(
      List<GitHubReviewClient.PullRequestComment> threads, String diff) {
    return builder.build(
        followUp(List.of(ROUND_TWO_RAISED_ONE, ROUND_ONE_WITH_RACE), threads, diff),
        ROUND_THREE,
        CI_CLEAR,
        plan);
  }

  private static long statusCount(ReviewResult result, String status) {
    return result.previousStatuses().stream().filter(s -> status.equals(s.status())).count();
  }

  /**
   * #947: the evidence's exact shape. Round one raised a concurrency finding, round two raised
   * something new, a maintainer then declined the round-one finding on its thread with a premise
   * that is wrong, and round three ran. The finding used to leave the summary with no status at
   * all; the decline was not upheld, so it stays open in the counts, Key Findings and the verdict.
   */
  @Test
  void anEarlierRoundFindingWhoseDeclineIsNotUpheldStaysOpen() {
    var first = publishFirstRound(ROUND_ONE_WITH_RACE);
    var threads = List.of(rootComment(104L, RACE, 4), maintainerReply(204L, 104L, WRONG_DECLINE));

    var result = roundThree(threads, PATCH);
    var edited = publishFollowUp(result, first);

    // Carried in: round one's four and round two's one — all five still present.
    assertEquals(5, result.unresolvedPreviousCount());
    assertEquals(0, statusCount(result, "justified"));
    assertEquals(result.unresolvedPreviousCount(), result.openPreviousFindings().size());
    assertTrue(
        result.openPreviousFindings().stream().anyMatch(f -> RACE.title().equals(f.title())));
    assertOpenCount(edited, 5);
    assertTrue(edited.contains("| 💬 Justified | 0 |"), edited);
    assertRisk(edited, 1, 2, 2, 1);
    assertTrue(section(edited, "### Key Findings").contains(RACE.title()), edited);
    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
    // The review body carries every unresolved note that opens with the re-check's lead-in, as it
    // does for a decline on the previous round's finding: it says why the decline was not taken.
    var note =
        result.previousStatuses().stream()
            .filter(s -> "unresolved".equals(s.status()))
            .map(ReviewResult.PreviousFindingStatus::note)
            .filter(n -> n.startsWith(RebuttalContradiction.NOTE_LEAD_IN))
            .findFirst()
            .orElseThrow();
    assertTrue(note.contains("cannot run concurrently"), note);
    assertTrue(note.endsWith("Reply again to keep the decline."), note);
  }

  /**
   * The regression the change must not break: the same wrong decline on a finding of the effective
   * previous round (no round raised anything since), which the model weighs and reports unresolved
   * — rc3's behaviour. The finding is still present, and it counts the same as in the shape above.
   */
  @Test
  void aDeclineTheModelDidNotUpholdOnThePreviousRoundStaysOpen() {
    var first = publishFirstRound(ROUND_ONE_WITH_RACE);
    var threads = List.of(rootComment(104L, RACE, 4), maintainerReply(204L, 104L, WRONG_DECLINE));
    var round =
        new ReviewResponse(
            List.of(LOW_NOTE),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(4, "unresolved", "the decline is wrong")),
            null);

    var result =
        builder.build(
            followUp(List.of(ROUND_ONE_WITH_RACE), threads, PATCH), round, CI_CLEAR, plan);
    var edited = publishFollowUp(result, first);

    assertEquals(4, result.unresolvedPreviousCount());
    assertOpenCount(edited, 4);
    assertTrue(section(edited, "### Key Findings").contains(RACE.title()), edited);
    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
    // #963: the status the review body renders under the reply lead-in carries the model's reason,
    // as the backstop's does (ReviewPublisher shows every unresolved note that opens with either).
    assertTrue(
        result.previousStatuses().stream()
            .anyMatch(
                s ->
                    "unresolved".equals(s.status())
                        && s.note().startsWith(RebuttalContradiction.REPLY_LEAD_IN)
                        && s.note().contains("the decline is wrong")),
        result.previousStatuses().toString());
  }

  /**
   * #947's other half: a decline on an earlier round's finding that stands is reported justified,
   * so the summary's counts still add up to the findings carried in — and its status names no
   * finding of the previous round, so nothing keyed by id resolves or learns from the wrong one.
   */
  @Test
  void anEarlierRoundDeclineThatStandsIsCountedJustified() {
    var first = publishFirstRound(ROUND_ONE_WITH_RACE);
    var threads =
        List.of(
            rootComment(102L, HIGH, 2),
            maintainerReply(
                202L,
                102L,
                "Declining: the storefront caps a cart at 100 items, so this product stays far"
                    + " below the int range."));

    var result = roundThree(threads, PATCH);
    var edited = publishFollowUp(result, first);

    assertEquals(4, result.unresolvedPreviousCount());
    assertEquals(1, statusCount(result, "justified"));
    assertOpenCount(edited, 4);
    assertTrue(edited.contains("| 💬 Justified | 1 |"), edited);
    assertFalse(section(edited, "### Key Findings").contains(HIGH.title()), edited);
    var justified =
        result.previousStatuses().stream()
            .filter(s -> "justified".equals(s.status()))
            .findFirst()
            .orElseThrow();
    assertEquals(FollowUpAnalyzer.EARLIER_ROUND_ID, justified.id());
  }

  /** One push-back, then defer: a second reply keeps a decline the re-check would hold. */
  @Test
  void aSecondReplyKeepsAnEarlierRoundDecline() {
    var threads =
        List.of(
            rootComment(104L, RACE, 4),
            maintainerReply(204L, 104L, WRONG_DECLINE),
            maintainerReply(205L, 104L, "Still declining: the handler is behind a global lock."));

    var result = roundThree(threads, PATCH);

    assertEquals(4, result.unresolvedPreviousCount());
    assertEquals(1, statusCount(result, "justified"));
    assertTrue(
        result.openPreviousFindings().stream().noneMatch(f -> RACE.title().equals(f.title())));
  }

  /**
   * A standing decline's {@code justified} status names no finding, and it must not hold approval:
   * once everything else is closed, a pull request whose only earlier finding was validly declined
   * approves, with the decline still counted.
   */
  @Test
  void anEarlierRoundDeclineThatStandsDoesNotHoldApproval() {
    var roundOne = new ReviewResponse(List.of(RACE), List.of(), null);
    var roundTwo =
        new ReviewResponse(
            List.of(NEW_IN_ROUND_TWO),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
            null);
    var roundThree =
        new ReviewResponse(
            List.of(),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "removed")),
            null);
    var threads =
        List.of(
            rootComment(101L, RACE, 1),
            maintainerReply(201L, 101L, WRONG_DECLINE),
            maintainerReply(202L, 101L, "Still declining: the handler holds a global lock."));

    var result =
        builder.build(
            followUp(List.of(roundTwo, roundOne), threads, PATCH), roundThree, CI_CLEAR, plan);

    assertEquals(0, result.unresolvedPreviousCount());
    assertEquals(1, statusCount(result, "justified"));
    assertTrue(result.openPreviousFindings().isEmpty());
    assertEquals(ReviewState.APPROVE, result.reviewState());
  }

  // #957: an earlier round's finding whose code left the diff, or that a maintainer cleared from
  // the conversation, is counted, and recomputing it on a later round moves nothing.

  /** Round three over round two and round one, raising nothing new. */
  private static final ReviewResponse QUIET_ROUND_THREE =
      new ReviewResponse(
          List.of(),
          List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
          null);

  private static long tableCount(String body, String row) {
    var at = body.indexOf("| " + row + " | ");
    assertTrue(at >= 0, "missing row " + row + " in:\n" + body);
    var from = at + row.length() + 5;
    return Long.parseLong(body.substring(from, body.indexOf(" |", from)));
  }

  /** The summary's status table adds up to every finding carried into the round. */
  private static void assertTableAddsUpTo(String body, int carriedIn) {
    var counted =
        tableCount(body, "✅ Resolved")
            + tableCount(body, "⚠️ Still present")
            + tableCount(body, "💬 Justified")
            + (body.contains("| 🗂️ Superseded")
                ? tableCount(body, "🗂️ Superseded (targeted code left the diff)")
                : 0);
    assertEquals(carriedIn, counted, body);
  }

  /** The head after a push that removed the SQL line CRITICAL pointed at; the rest is there. */
  private static final Map<String, String> CRITICAL_FIXED =
      Map.of(
          FILE,
          """
          @@ -10,0 +10,3 @@
          +int total = count * price;
          +log(user.name());
          +String unused = "";\
          """);

  private final ReviewThreadService threadService = mock(ReviewThreadService.class);

  /** A publisher whose thread service is {@link #threadService}, to see which threads resolve. */
  private final ReviewPublisher resolvingPublisher =
      new ReviewPublisher(
          reviewClient,
          commentClient,
          threadService,
          mock(SuggestionFormatter.class),
          mock(FollowUpAnalyzer.class),
          mock(PrLabeler.class),
          configWithWriteBudget(),
          BOT,
          new PendingReviewGuard());

  private static final ReviewOrchestrator.ReviewRequest REQUEST =
      new ReviewOrchestrator.ReviewRequest(
          "o", "r", 1, "sha", "t", "", "base", "main", 9L, TestScopes.REPOSITORY_ID, false);

  /** Runs the post-review thread resolution for {@code result} over {@code threads}. */
  private void resolveThreads(
      ReviewResult result, List<GitHubReviewClient.PullRequestComment> threads) {
    resolvingPublisher.resolveAddressedThreads(
        "auth", REQUEST, NEW_ROUND_TWO_ONLY, threads, result.previousStatuses());
  }

  /**
   * #1066's four rounds. Round one raises CRITICAL on its own thread, round two raises something
   * new, a push removes CRITICAL's anchor, and round three runs: its thread is resolved and it is
   * named once under the round's closures. Round four, over round three's stored response, neither
   * resolves nor names it again, and nothing re-posts the summary.
   */
  @Test
  void anEarlierRoundFindingWhoseCodeLeftTheDiffIsResolvedOnItsThreadAndNamedOnce() {
    var first = publishFirstRound(ROUND_ONE_WITH_RACE);
    var threads = List.of(rootComment(101L, CRITICAL, 1));
    when(threadService.threadsByRootComment("auth", "o", "r", 1))
        .thenReturn(Map.of(101L, new ReviewThreadService.ThreadRef("T101", false)));
    when(threadService.resolve("auth", "T101")).thenReturn(true);
    patches = CRITICAL_FIXED;
    var priors = List.of(ROUND_TWO_RAISED_ONE, ROUND_ONE_WITH_RACE);

    var third = builder.build(followUp(priors, threads, PATCH), QUIET_ROUND_THREE, CI_CLEAR, plan);
    var edited = publishFollowUp(third, first);
    resolveThreads(third, threads);

    // Carried in: round one's four and round two's one.
    assertTableAddsUpTo(edited, 5);
    assertEquals(1, tableCount(edited, "🗂️ Superseded (targeted code left the diff)"));
    var superseded =
        third.previousStatuses().stream()
            .filter(ReviewResult.PreviousFindingStatus::closesEarlierRound)
            .toList();
    assertEquals(1, superseded.size());
    assertEquals("superseded", superseded.get(0).status());
    assertEquals(101L, superseded.get(0).earlierRound().threadRootId());
    verify(threadService).resolve("auth", "T101");
    assertEquals(List.of(CRITICAL), third.earlierRoundCloses());
    // #1318: a close because its code left is counted as superseded, never as a fix.
    assertEquals(0, third.resolvedPreviousCount());
    assertEquals(1, third.supersededPreviousCount());
    var named = ClosedFindingNames.reviewBodySection(third, NEW_ROUND_TWO_ONLY);
    assertTrue(
        named.startsWith(
            ReadBackMarkers.PREVIOUS_START + "\n" + "ThrillhouseBot closed 1 previous finding(s)"),
        named);
    assertTrue(named.contains("`" + FILE + ":10` — " + CRITICAL.title()), named);
    assertTrue(
        FollowUpDeltaSummary.render(third, NEW_ROUND_TWO_ONLY, Finding::postsInline)
            .orElseThrow()
            .contains(CRITICAL.title()));
    // An older round's close is not a reason to re-post the summary (#470).
    assertFalse(third.hasSupersededPrevious());
    assertFalse(publisher.publishSummary("auth", "o", "r", 1, third, false));

    // Round four reads round three as stored, with the close it recorded.
    var storedThird = QUIET_ROUND_THREE.withClosedEarlierRound(third.earlierRoundCloses());
    var fourth =
        builder.build(
            followUp(
                List.of(storedThird, ROUND_TWO_RAISED_ONE, ROUND_ONE_WITH_RACE), threads, PATCH),
            QUIET_ROUND_THREE,
            CI_CLEAR,
            plan);
    resolveThreads(fourth, threads);

    assertTrue(fourth.earlierRoundCloses().isEmpty());
    assertEquals(0, fourth.resolvedPreviousCount());
    assertTrue(ClosedFindingNames.reviewBodySection(fourth, NEW_ROUND_TWO_ONLY).isEmpty());
    assertTrue(
        FollowUpDeltaSummary.render(fourth, NEW_ROUND_TWO_ONLY, Finding::postsInline).isEmpty());
    assertFalse(fourth.hasSupersededPrevious());
    assertEquals(4, fourth.unresolvedPreviousCount());
    verify(threadService, times(1)).resolve(anyString(), anyString());
  }

  /**
   * A maintainer cleared an earlier round's finding from the conversation, and its code also left
   * the diff: the clear is not swallowed by the supersede, so the thread gets the reply that
   * records the clear and is resolved.
   */
  @Test
  void aConversationClearOnAnEarlierRoundFindingWhoseCodeLeftTheDiffResolvesItsThread() {
    var clear =
        new GitHubCommentClient.IssueComment(
            900L,
            "@thrillhousebot resolved `" + FILE + ":10` — " + CRITICAL.title(),
            new GitHubReviewClient.ReviewResponse.User("maintainer"),
            "MEMBER");
    var threads = List.of(rootComment(101L, CRITICAL, 1));
    when(threadService.threadsByRootComment("auth", "o", "r", 1))
        .thenReturn(Map.of(101L, new ReviewThreadService.ThreadRef("T101", false)));
    when(threadService.resolve("auth", "T101")).thenReturn(true);
    patches = CRITICAL_FIXED;
    var ctx =
        context(
            List.of(ROUND_TWO_RAISED_ONE, ROUND_ONE_WITH_RACE),
            List.of(clear),
            false,
            true,
            threads,
            PATCH);

    var result = builder.build(ctx, QUIET_ROUND_THREE, CI_CLEAR, plan);
    resolveThreads(result, threads);

    var cleared =
        result.previousStatuses().stream()
            .filter(ReviewResult.PreviousFindingStatus::closesEarlierRound)
            .findFirst()
            .orElseThrow();
    assertEquals("resolved", cleared.status());
    assertEquals(FollowUpAnalyzer.conversationClearedNote(BOT), cleared.note());
    assertEquals(101L, cleared.earlierRound().threadRootId());
    verify(reviewClient)
        .replyToReviewComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), eq(101L), any());
    verify(threadService).resolve("auth", "T101");
  }

  @Test
  void anEarlierRoundFindingClearedFromTheConversationIsNamedOnceAndNotAgain() {
    var first = publishFirstRound(ROUND_ONE_WITH_RACE);
    var clear =
        new GitHubCommentClient.IssueComment(
            900L,
            "@thrillhousebot resolved `" + FILE + ":20` — " + HIGH.title(),
            new GitHubReviewClient.ReviewResponse.User("maintainer"),
            "MEMBER");
    var priors = List.of(ROUND_TWO_RAISED_ONE, ROUND_ONE_WITH_RACE);

    var result = builder.build(followUp(priors, List.of(clear)), QUIET_ROUND_THREE, CI_CLEAR, plan);
    var edited = publishFollowUp(result, first);

    assertTableAddsUpTo(edited, 5);
    assertEquals(1, tableCount(edited, "✅ Resolved"));
    assertEquals(4, result.unresolvedPreviousCount());
    assertTrue(
        result.openPreviousFindings().stream().noneMatch(f -> HIGH.title().equals(f.title())));
    assertEquals(1, result.resolvedPreviousCount());
    assertTrue(
        ClosedFindingNames.reviewBodySection(result, NEW_ROUND_TWO_ONLY).contains(HIGH.title()));

    var storedThird = QUIET_ROUND_THREE.withClosedEarlierRound(result.earlierRoundCloses());
    var fourth =
        builder.build(
            followUp(
                List.of(storedThird, ROUND_TWO_RAISED_ONE, ROUND_ONE_WITH_RACE), List.of(clear)),
            QUIET_ROUND_THREE,
            CI_CLEAR,
            plan);
    assertEquals(0, fourth.resolvedPreviousCount());
    assertTrue(ClosedFindingNames.reviewBodySection(fourth, NEW_ROUND_TWO_ONLY).isEmpty());
    assertTrue(
        fourth.openPreviousFindings().stream().noneMatch(f -> HIGH.title().equals(f.title())));
  }

  /** The effective previous round's findings: round two raised one. */
  private static final List<ReviewResponse.Finding> NEW_ROUND_TWO_ONLY = List.of(NEW_IN_ROUND_TWO);

  /**
   * #948: a follow-up whose new findings are all below the blocking bar, while an earlier round's
   * CRITICAL is still open and listed as still present. The verdict is computed over the same open
   * set, so it requests changes rather than ending as a comment.
   */
  @Test
  void anEarlierCriticalStillOpenRequestsChangesWhenTheNewFindingsAreLow() {
    var first = publishFirstRound(ROUND_ONE_WITH_RACE);

    var result = roundThree(List.of(), PATCH);
    var edited = publishFollowUp(result, first);

    assertEquals(1, result.totalFindings());
    assertEquals(RiskLevel.LOW, result.highestRisk());
    assertTrue(
        result.openPreviousFindings().stream().anyMatch(f -> CRITICAL.title().equals(f.title())));
    assertRisk(edited, 1, 2, 2, 1);
    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
    assertEquals("failure", VerdictBuilder.conclusionForResult(result));
  }

  // #951: a "Things to double-check" item raised again. Round one's DOUBLE_CHECK has no thread;
  // round two raised a new finding, so in round three round one's findings are the backstop's.

  /** DOUBLE_CHECK raised again, confident and higher-rated: it now posts inline. */
  private static final ReviewResponse.Finding PROMOTED =
      new ReviewResponse.Finding(
          "high",
          "high",
          FILE,
          30,
          "Null user dereferenced before logging",
          "The logger dereferences a user that may be absent on anonymous requests, so every"
              + " anonymous request throws.",
          "log(user.name());",
          null);

  /** DOUBLE_CHECK reworded, still low confidence at the same rating: a second bullet. */
  private static final ReviewResponse.Finding RESTATED_BULLET =
      new ReviewResponse.Finding(
          "medium",
          "low",
          FILE,
          30,
          "Possible null user dereference before logging",
          "The logger dereferences a user that may be absent on anonymous requests.",
          "log(user.name());",
          null);

  private static final ReviewResponse ROUND_TWO_OVER_ROUND_ONE =
      allUnresolved(List.of(NEW_IN_ROUND_TWO), 3);

  /** Round three's response as the pipeline's guard leaves it, before the verdict. */
  private ReviewResponse guarded(ReviewResponse raw, List<ReviewResponse> priors) {
    return FollowUpAnalyzer.withoutOpenThreadDuplicates(
        raw, priors, List.of(), new DiffLineResolver(PATCHES), Map.of(), BOT);
  }

  private static boolean lists(ReviewResult result, ReviewResponse.Finding finding) {
    return result.openPreviousFindings().stream().anyMatch(f -> finding.title().equals(f.title()));
  }

  /**
   * ThrillhouseBot-test#156: a later round posts inline what an earlier round listed under "Things
   * to double-check". The inline copy replaces the listed one — counted once, in this round and the
   * next.
   */
  @Test
  void aDoubleCheckItemPromotedInlineReplacesTheEarlierCopy() {
    assertTrue(FollowUpAnalyzer.isSameFinding(PROMOTED, DOUBLE_CHECK));
    var first = publishFirstRound();
    var priors = List.of(ROUND_TWO_OVER_ROUND_ONE, ROUND_ONE);
    var raw =
        new ReviewResponse(
            List.of(PROMOTED),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
            null);
    var roundThree = guarded(raw, priors);
    assertEquals(List.of(PROMOTED), roundThree.findings());

    var result = builder.build(followUp(priors, List.of()), roundThree, CI_CLEAR, plan);
    var edited = publishFollowUp(result, first);

    // #969: carried in 4 (round one's three, round two's one), all still present; the replaced
    // item is carried by PROMOTED, listed once and marked open since an earlier review.
    assertEquals(4, result.unresolvedPreviousCount());
    assertFalse(lists(result, DOUBLE_CHECK));
    assertTrue(lists(result, PROMOTED));
    assertOpenCount(edited, 4);
    assertRisk(edited, 1, 2, 1, 0);
    assertTrue(
        section(edited, "### Key Findings")
            .lines()
            .anyMatch(
                l -> l.contains(PROMOTED.title()) && l.contains(PrSummaryGenerator.CARRIED_NOTE)),
        edited);
    assertEquals(0, FollowUpDeltaSummary.newFindingCount(result));
    assertFalse(edited.contains(DOUBLE_CHECK.title()), edited);
    assertFalse(edited.contains("### Things to double-check"), edited);

    // Round four says nothing new: the promoted finding is the one held, the listed copy is not.
    var roundFour =
        builder.build(
            followUp(List.of(roundThree, ROUND_TWO_OVER_ROUND_ONE, ROUND_ONE), List.of()),
            new ReviewResponse(
                List.of(),
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
                null),
            CI_CLEAR,
            plan);
    assertEquals(4, roundFour.unresolvedPreviousCount());
    assertTrue(lists(roundFour, PROMOTED));
    assertFalse(lists(roundFour, DOUBLE_CHECK));
  }

  /**
   * #969, ThrillhouseBot-test#192's shape: an open double-check item from round one raised inline
   * by round three. The status table counts it still present (carried by the inline finding), so
   * its buckets add up to the findings carried in; the inline finding is listed once, marked open
   * since an earlier review, and the delta does not report it as new.
   */
  @Test
  void aReplacedItemIsStillPresentAndItsReplacementIsNotNew() {
    var item =
        new ReviewResponse.Finding(
            "medium",
            "low",
            FILE,
            30,
            "dedupeById is O(n^2) over a feed of 200,000 episodes",
            "Each episode is compared with every earlier one.",
            "log(user.name());",
            null);
    var inline =
        new ReviewResponse.Finding(
            "medium",
            "high",
            FILE,
            28,
            "dedupeById is O(n^2) over a feed of up to 200,000 episodes",
            "Each episode is compared with every earlier one, so a full feed takes minutes.",
            "log(user.name());",
            null);
    var roundOne = new ReviewResponse(List.of(CRITICAL, HIGH, item), List.of(), null);
    var priors = List.of(allUnresolved(List.of(NEW_IN_ROUND_TWO), 3), roundOne);
    var first = publishFirstRound(roundOne);

    var result =
        builder.build(
            followUp(priors, List.of()),
            new ReviewResponse(
                List.of(inline, LOW_NOTE),
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
                null),
            CI_CLEAR,
            plan);
    var edited = publishFollowUp(result, first);

    // Carried in 4: round one's three and round two's one, all still present.
    assertEquals(4, result.unresolvedPreviousCount());
    assertTrue(edited.contains("| ⚠️ Still present | 4 |"), edited);
    assertTrue(
        result.previousStatuses().stream()
            .anyMatch(s -> FollowUpAnalyzer.REPLACED_NOTE.equals(s.note())),
        result.previousStatuses().toString());
    assertTrue(lists(result, inline));
    assertFalse(lists(result, item));
    // Listed once: risk counts are the round's two plus the three other carried findings.
    assertRisk(edited, 1, 1, 2, 1);
    assertTrue(
        section(edited, "### Key Findings")
            .lines()
            .anyMatch(
                l -> l.contains(inline.title()) && l.contains(PrSummaryGenerator.CARRIED_NOTE)),
        edited);
    assertEquals(1, FollowUpDeltaSummary.newFindingCount(result));
    var delta =
        FollowUpDeltaSummary.render(result, List.of(NEW_IN_ROUND_TWO), Finding::postsInline)
            .orElseThrow();
    assertTrue(delta.contains("- **New findings this round:** 1"), delta);
    assertTrue(delta.contains("- **Previous findings still open:** 4"), delta);
    // #1199: the check run counts the same five open, one of them new, not the replacement twice.
    var checkSummary = VerdictBuilder.checkSummaryForResult(result);
    assertTrue(
        checkSummary.startsWith(
            "5 open findings: 1 new (0 critical, 0 high, 0 medium, 1 low), 4 still open"),
        checkSummary);
  }

  /**
   * #1199, ThrillhouseBot-test#296 round 2: an inline finding on the line of round one's open
   * double-check item, about the same query. It replaces the item, as the summary and the delta
   * already counted it, and the check run now agrees: still open, not new.
   */
  @Test
  void theCheckRunCountsAReplacementAsTheSummaryAndTheDeltaDo() {
    // The file and quote are this test's diff, so the backstop holds the item as present.
    var query = "log(user.name());";
    var item =
        new ReviewResponse.Finding(
            "medium",
            "low",
            FILE,
            38,
            "Quote-doubling SQL escaping is dialect-sensitive for untrusted zone values",
            "escape_literal (lines 15-17, value.replace('\\'', \"''\")) doubles single quotes,"
                + " which is sufficient inside a standard SQL string literal. But line 38 still"
                + " builds the query by concatenation — \"SELECT temp_c FROM readings WHERE zone ="
                + " '{}' AND sensor_id = '{}' ...\" — from zone and sensor_id that arrive"
                + " unvalidated from unauthenticated TCP (parse_line checks only sensor_id length;"
                + " zone is unrestricted). Under MySQL's default backslash-escape mode, a zone"
                + " value ending in a backslash escapes the closing quote and breaks out of the"
                + " literal, since doubling quotes does not help. Please verify which dialect/mode"
                + " the backing database runs with (no driver is named anywhere in the diff — the"
                + " Db trait takes raw SQL strings), or switch to parameterized queries. Note the"
                + " in-diff comment on line 34 attributes safety to parse_line's validation of"
                + " sensor ids, a length-only check that is not the escaping mechanism.",
            query,
            null);
    var inline =
        new ReviewResponse.Finding(
            "high",
            "low",
            FILE,
            38,
            "history_for interpolates sensor_id unescaped into SQL, unlike record()",
            "record() escapes both fields before interpolation: line 26 `let zone ="
                + " escape_literal(zone);` and line 27 `let sensor = escape_literal(sensor_id);`."
                + " history_for escapes only the zone (line 37 `let zone = escape_literal(zone);`)"
                + " and interpolates sensor_id raw into `\"SELECT temp_c FROM readings WHERE zone ="
                + " '{}' AND sensor_id = '{}' ORDER BY epoch DESC LIMIT {}\"` on lines 38-40. The"
                + " value is unauthenticated network input: main.rs binds `0.0.0.0:8088` (main.rs"
                + " line 43) and feeds every connection to ingest_batch, which calls history_for"
                + " with `&r.sensor_id`. parse_line (rust/src/reading.rs lines 29-31) validates"
                + " only length and non-emptiness — `if sensor_id.is_empty() || sensor_id.len() >"
                + " 64 { return None; }` — so a sensor_id containing a single quote passes, e.g."
                + " the TCP body line `x' OR 1=1 -- ,north,70.0,1000` produces WHERE zone ="
                + " 'north' AND sensor_id = 'x' OR 1=1 -- ' ..., escaping the literal and"
                + " rewriting the query. The comment on line 35, 'Sensor ids are validated by"
                + " `parse_line` before they get here', points at a length-only check that is not"
                + " any escaping mechanism, and history_for performs no escaping at all on this"
                + " field. The only in-diff Db implementation (LogDb in main.rs) logs the string,"
                + " so whether a real database executes the attacker-controlled query depends on"
                + " the production Db implementation not shown in this diff — but the query string"
                + " itself is constructed from unescaped untrusted input, which record() shows the"
                + " module knows how to avoid.",
            query,
            null);
    var roundOne = new ReviewResponse(List.of(CRITICAL, HIGH, item), List.of(), null);
    var priors = List.of(allUnresolved(List.of(NEW_IN_ROUND_TWO), 3), roundOne);
    var first = publishFirstRound(roundOne);

    var result =
        builder.build(
            followUp(priors, List.of()),
            new ReviewResponse(
                List.of(inline, LOW_NOTE),
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
                null),
            CI_CLEAR,
            plan);
    var edited = publishFollowUp(result, first);

    // The chosen classification: the inline finding replaces the item and carries it.
    assertTrue(lists(result, inline));
    assertFalse(lists(result, item));
    assertEquals(4, result.unresolvedPreviousCount());
    // Summary: five listed (the round's two and three other carried), the item once, as `inline`.
    assertRisk(edited, 1, 2, 1, 1);
    assertTrue(edited.contains("| ⚠️ Still present | 4 |"), edited);
    // Delta: one new, four still open.
    var delta =
        FollowUpDeltaSummary.render(result, List.of(NEW_IN_ROUND_TWO), Finding::postsInline)
            .orElseThrow();
    assertTrue(delta.contains("- **New findings this round:** 1"), delta);
    assertTrue(delta.contains("- **Previous findings still open:** 4"), delta);
    // Check run: the same five open, one new (LOW_NOTE), four still open.
    var checkSummary = VerdictBuilder.checkSummaryForResult(result);
    assertTrue(
        checkSummary.startsWith(
            "5 open findings: 1 new (0 critical, 0 high, 0 medium, 1 low), 4 still open"),
        checkSummary);
  }

  /** The same promotion of an item the model still reports on by id: its status is not counted. */
  @Test
  void aDoubleCheckItemPromotedFromThePreviousRoundIsNotAlsoCountedStillPresent() {
    var result =
        builder.build(
            followUp(List.of(ROUND_ONE), List.of()),
            allUnresolved(List.of(PROMOTED), 3),
            CI_CLEAR,
            plan);

    assertEquals(3, result.unresolvedPreviousCount());
    assertEquals(3, result.openPreviousFindings().size());
    assertFalse(lists(result, DOUBLE_CHECK));
    assertTrue(lists(result, PROMOTED));
    assertEquals(1, result.totalFindings());
  }

  /**
   * ThrillhouseBot-test#151: a follow-up restates an open double-check item as a new double-check
   * item. The restatement is dropped, and the item is listed once, as open since an earlier review.
   */
  @Test
  void aDoubleCheckItemRestatedAsAnotherIsDroppedAndListedOnce() {
    var first = publishFirstRound();
    var priors = List.of(ROUND_TWO_OVER_ROUND_ONE, ROUND_ONE);
    var roundThree =
        guarded(
            new ReviewResponse(
                List.of(RESTATED_BULLET),
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
                null),
            priors);
    assertTrue(roundThree.findings().isEmpty());

    var result = builder.build(followUp(priors, List.of()), roundThree, CI_CLEAR, plan);
    var edited = publishFollowUp(result, first);

    assertEquals(4, result.unresolvedPreviousCount());
    var doubleCheck = section(edited, "### Things to double-check");
    assertTrue(doubleCheck.contains("1 lower-confidence finding<"), doubleCheck);
    assertTrue(doubleCheck.contains(DOUBLE_CHECK.title()), doubleCheck);
    assertFalse(doubleCheck.contains(RESTATED_BULLET.title()), doubleCheck);
  }

  /**
   * #151's re-rated doc items (a LOW bullet raised again as a MEDIUM one): a restatement rated
   * higher says more, so the guard keeps it, and it replaces the earlier bullet — one bullet, at
   * the higher rating.
   */
  @Test
  void aDoubleCheckItemRestatedAtAHigherRatingReplacesTheEarlierBullet() {
    var lowBullet =
        new ReviewResponse.Finding(
            "low",
            "low",
            FILE,
            30,
            DOUBLE_CHECK.title(),
            DOUBLE_CHECK.description(),
            DOUBLE_CHECK.suggestionOld(),
            null);
    var roundOne = new ReviewResponse(List.of(CRITICAL, HIGH, lowBullet), List.of(), null);
    var priors = List.of(allUnresolved(List.of(NEW_IN_ROUND_TWO), 3), roundOne);
    var roundThree =
        guarded(
            new ReviewResponse(
                List.of(RESTATED_BULLET),
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
                null),
            priors);
    assertEquals(List.of(RESTATED_BULLET), roundThree.findings());

    var result = builder.build(followUp(priors, List.of()), roundThree, CI_CLEAR, plan);

    assertEquals(4, result.unresolvedPreviousCount());
    assertFalse(result.openPreviousFindings().stream().anyMatch(f -> f.risk() == RiskLevel.LOW));
    assertEquals(1, result.doubleCheckFindings().size());
  }

  // #961: ThrillhouseBot-test#176. Round one listed three double-check items; round two raised a
  // MEDIUM about another key on the next table row and the schema item's defect inline.

  private static final ReviewResponse.Finding FREE_DAYS =
      new ReviewResponse.Finding(
          "low",
          "low",
          DefectIdentityTest.DOC,
          10,
          "FREE_DAYS default left blank though the code defaults to 5",
          "The table renders \"FREE_DAYS | Days a container may stay before demurrage starts | |\""
              + " with an empty default cell, but the definition in Config.scala applies a default.",
          null,
          null);

  private static final ReviewResponse ROUND_ONE_176 =
      new ReviewResponse(
          List.of(DefectIdentityTest.POLL_INTERVAL, FREE_DAYS, DefectIdentityTest.SCHEMA),
          List.of(),
          null);

  /**
   * The two #176 shapes in one round: the TRACKED_PORTS item on row 8 leaves the POLL_INTERVAL item
   * on row 9 open, and the events-table finding on Main.scala:46 replaces the schema item there.
   * Every item carried in is either still present or replaced.
   */
  @Test
  void aNearbyItemAboutAnotherKeyLeavesTheOpenItemAndTheSameLineDefectReplacesIt() {
    var priors = List.of(ROUND_ONE_176);
    var roundTwo =
        guarded(
            allUnresolved(
                List.of(DefectIdentityTest.TRACKED_PORTS, DefectIdentityTest.EVENTS_TABLE), 3),
            priors);
    assertEquals(2, roundTwo.findings().size());

    var result = builder.build(followUp(priors, List.of()), roundTwo, CI_CLEAR, plan);

    assertTrue(lists(result, DefectIdentityTest.POLL_INTERVAL));
    assertTrue(lists(result, FREE_DAYS));
    assertFalse(lists(result, DefectIdentityTest.SCHEMA));
    // Carried in 3, all still present: the schema item as the events-table finding (#969).
    assertEquals(3, result.unresolvedPreviousCount());
    assertEquals(3, result.openPreviousFindings().size());
    assertEquals(2, result.totalFindings());
  }

  /** A LOW restating another key's open item on a nearby row is a new item: the guard keeps it. */
  @Test
  void aLowItemAboutAnotherKeyOnTheNextRowIsNotDroppedAsARepeat() {
    var trackedPortsLow =
        new ReviewResponse.Finding(
            "low",
            "low",
            DefectIdentityTest.DOC,
            8,
            DefectIdentityTest.TRACKED_PORTS.title(),
            DefectIdentityTest.TRACKED_PORTS.description(),
            null,
            null);
    var roundTwo = guarded(allUnresolved(List.of(trackedPortsLow), 3), List.of(ROUND_ONE_176));
    assertEquals(List.of(trackedPortsLow), roundTwo.findings());

    var result =
        builder.build(followUp(List.of(ROUND_ONE_176), List.of()), roundTwo, CI_CLEAR, plan);
    assertEquals(3, result.unresolvedPreviousCount());
    assertTrue(lists(result, DefectIdentityTest.POLL_INTERVAL));
  }

  private static ReviewResponse allUnresolved(List<ReviewResponse.Finding> raised, int count) {
    var statuses = new ArrayList<ReviewResponse.PreviousFindingStatus>();
    for (var id = 1; id <= count; id++) {
      statuses.add(new ReviewResponse.PreviousFindingStatus(id, "unresolved", "still there"));
    }
    return new ReviewResponse(raised, statuses, null);
  }

  /** The Risk Assessment, "including N" line and "Still present" row all name {@code open}. */
  private static void assertOpenCount(String body, int open) {
    assertTrue(body.contains("| ⚠️ Still present | " + open + " |"), body);
    assertTrue(body.contains(PrSummaryGenerator.carriedCountNote(open)), body);
  }

  @Test
  void distinctFindingsOnOneLineAreBothCarriedWhenTheModelReportsThem() {
    // The precondition that made #917's dedupe fold them: they read as one defect.
    assertTrue(FollowUpAnalyzer.isSameFinding(UNVALIDATED_ID, SQL_INJECTION));
    assertTrue(FollowUpAnalyzer.isSameFinding(NULL_BODY_LOW, NULL_BODY));
    var first = publishFirstRound(SHAPES_ROUND);
    assertRisk(first, 1, 1, 1, 1);

    var result =
        builder.build(
            followUp(List.of(SHAPES_ROUND), List.of()),
            allUnresolved(List.of(), 4),
            CI_CLEAR,
            plan);
    var edited = publishFollowUp(result, first);

    assertEquals(4, result.unresolvedPreviousCount());
    assertEquals(result.unresolvedPreviousCount(), result.openPreviousFindings().size());
    assertRisk(edited, 1, 1, 1, 1);
    assertOpenCount(edited, 4);
    var keyFindings = section(edited, "### Key Findings");
    for (var finding : SHAPES_ROUND.findings()) {
      assertTrue(keyFindings.contains(finding.title()), edited);
    }
    assertTrue(
        keyFindings.contains(
            NULL_BODY.title() + " (`" + SERVER + ":32`) " + PrSummaryGenerator.CARRIED_NOTE),
        edited);
  }

  @Test
  void distinctFindingsOneRoundRaisedAreEachHeldWhenTheModelSaysNothing() {
    var first = publishFirstRound(SHAPES_ROUND);

    var result =
        builder.build(
            followUp(List.of(SHAPES_ROUND), List.of()),
            new ReviewResponse(List.of(), List.of(), null),
            CI_CLEAR,
            plan);
    var edited = publishFollowUp(result, first);

    // Two threads each: the backstop must not fold a round's own findings into one hold.
    assertEquals(4, result.unresolvedPreviousCount());
    // The held CRITICAL is listed as still present, so it blocks as the model's own would (#948).
    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
    assertRisk(edited, 1, 1, 1, 1);
    assertOpenCount(edited, 4);
    assertTrue(section(edited, "### Key Findings").contains(SQL_INJECTION.title()), edited);
    assertTrue(section(edited, "### Key Findings").contains(NULL_BODY.title()), edited);
  }

  /**
   * A LOW that a later round raised again, reworded, as a CRITICAL: round two lists both. Round
   * three says nothing about either and still lists both, the CRITICAL holding the verdict. The
   * backstop used to hold the pair as one, so the total fell from two to one with nothing resolved.
   */
  @Test
  void aReRaiseRatedHigherStaysListedBesideTheFindingItRestates() {
    var reRated = nullBodyAgain("critical");
    var roundOne = new ReviewResponse(List.of(NULL_BODY_LOW), List.of(), null);
    var roundTwo = allUnresolved(List.of(reRated), 1);
    var first = publishFirstRound(roundOne);
    var second =
        publishFollowUp(
            builder.build(followUp(List.of(roundOne), List.of()), roundTwo, CI_CLEAR, plan), first);
    assertRisk(second, 1, 0, 0, 1);

    var result =
        builder.build(followUp(List.of(roundTwo, roundOne), List.of()), QUIET, CI_CLEAR, plan);
    var third = publishFollowUp(result, second);

    assertEquals(2, result.unresolvedPreviousCount());
    assertRisk(third, 1, 0, 0, 1);
    assertOpenCount(third, 2);
    assertTrue(section(third, "### Key Findings").contains(reRated.title()), third);
    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
  }

  @Test
  void theKeyFindingsCapNeverCutsACarriedFindingForALowerOrEqualNewOne() {
    var first = publishFirstRound();
    var fresh = new ArrayList<ReviewResponse.Finding>();
    for (var i = 0; i < 6; i++) {
      fresh.add(
          new ReviewResponse.Finding(
              "high",
              "high",
              FILE,
              100 + i,
              "Fresh high finding " + i,
              "A distinct defect raised this round, number " + i + ".",
              null,
              null));
    }
    fresh.add(
        new ReviewResponse.Finding(
            "medium", "high", FILE, 200, "Fresh medium finding", "A medium one.", null, null));

    var result =
        builder.build(
            followUp(List.of(ROUND_ONE), List.of()), allUnresolved(fresh, 3), CI_CLEAR, plan);
    var edited = publishFollowUp(result, first);

    assertRisk(edited, 1, 7, 2, 0);
    assertOpenCount(edited, 3);
    var keyFindings = section(edited, "### Key Findings");
    // Five bullets, then the line counting the inline findings the cap left out (#964).
    assertEquals(ReviewResult.KEY_FINDINGS_COUNT + 1, keyFindings.split("\n- ").length - 1, edited);
    assertTrue(keyFindings.contains(PrSummaryGenerator.keyFindingsMoreLine(4)), edited);
    assertTrue(
        keyFindings.contains(
            CRITICAL.title() + " (`" + FILE + ":10`) " + PrSummaryGenerator.CARRIED_NOTE),
        edited);
    // At equal severity the carried high outranks the round's own.
    assertTrue(
        keyFindings.contains(
            HIGH.title() + " (`" + FILE + ":20`) " + PrSummaryGenerator.CARRIED_NOTE),
        edited);
    assertFalse(keyFindings.contains("Fresh medium finding"), edited);
    assertTrue(keyFindings.indexOf(HIGH.title()) < keyFindings.indexOf("Fresh high finding"));
  }

  @Test
  void anIdReportedTwiceOrNamingNoFindingIsNotCountedAsStillPresent() {
    var first = publishFirstRound();
    var round =
        new ReviewResponse(
            List.of(),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", "said again"),
                new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still there"),
                new ReviewResponse.PreviousFindingStatus(9, "unresolved", "no such finding")),
            null);

    var result = builder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);
    var edited = publishFollowUp(result, first);

    assertEquals(3, result.unresolvedPreviousCount());
    assertEquals(result.unresolvedPreviousCount(), result.openPreviousFindings().size());
    assertOpenCount(edited, 3);
    assertRisk(edited, 1, 1, 1, 0);
  }

  /**
   * ThrillhouseBot-test#146 (Rust), round three: the round re-raised findings still open from
   * earlier rounds, the summary kept the re-raises, dropped the originals, lost every "(open since
   * an earlier review)" tag and said "including 4" beside a larger "Still present".
   */
  @Test
  void threeRoundsKeepEveryCarriedFindingAndItsTagWhenTheRoundReRaisesThem() {
    var first = publishFirstRound();

    var roundTwo = allUnresolved(List.of(NEW_IN_ROUND_TWO), 3);
    var second = builder.build(followUp(List.of(ROUND_ONE), List.of()), roundTwo, CI_CLEAR, plan);
    var secondBody = publishFollowUp(second, first);
    assertRisk(secondBody, 1, 1, 2, 0);
    assertOpenCount(secondBody, 3);

    // Round three reports on round two, re-raises HIGH exactly (re-rated medium) and CRITICAL
    // reworded a line lower. Round one's findings are held by the backstop.
    var exactReRaise =
        new ReviewResponse.Finding(
            "medium",
            "high",
            FILE,
            HIGH.line(),
            HIGH.title(),
            "Reworded, same defect.",
            HIGH.suggestionOld(),
            null);
    var driftedReRaise =
        new ReviewResponse.Finding(
            "critical",
            "high",
            FILE,
            CRITICAL.line() + 1,
            "Query built by concatenating request input",
            "Request input is concatenated into the SQL string.",
            CRITICAL.suggestionOld(),
            null);
    var roundThree = allUnresolved(List.of(exactReRaise, driftedReRaise), 1);
    var third =
        builder.build(
            followUp(List.of(roundTwo, ROUND_ONE), List.of()), roundThree, CI_CLEAR, plan);
    var thirdBody = publishFollowUp(third, secondBody);

    assertEquals(4, third.unresolvedPreviousCount());
    assertEquals(third.unresolvedPreviousCount(), third.openPreviousFindings().size());
    assertOpenCount(thirdBody, 4);
    // Four still open plus two raised this round, one of which is the same finding again: five,
    // the exact re-raise listed once and at the higher of its two ratings.
    assertRisk(thirdBody, 2, 1, 2, 0);
    var keyFindings = section(thirdBody, "### Key Findings");
    assertTrue(
        keyFindings.contains(
            CRITICAL.title() + " (`" + FILE + ":10`) " + PrSummaryGenerator.CARRIED_NOTE),
        thirdBody);
    assertTrue(
        keyFindings.contains(
            "HIGH:** " + HIGH.title() + " (`" + FILE + ":20`) " + PrSummaryGenerator.CARRIED_NOTE),
        thirdBody);
    assertTrue(
        keyFindings.contains(
            NEW_IN_ROUND_TWO.title() + " (`" + FILE + ":40`) " + PrSummaryGenerator.CARRIED_NOTE),
        thirdBody);
    assertTrue(keyFindings.contains(driftedReRaise.title() + " (`" + FILE + ":11`)\n"), thirdBody);
    assertTrue(
        section(thirdBody, "### Things to double-check")
            .contains(DOUBLE_CHECK.title() + " (`" + FILE + ":30`) "),
        thirdBody);
    assertTrue(
        section(thirdBody, "### Things to double-check").contains(PrSummaryGenerator.CARRIED_NOTE),
        thirdBody);
  }

  /** The body of the review the publisher posts for {@code result}; the latest one posted. */
  private String postedReviewBody(ReviewResult result) {
    publisher.postReview(
        "auth", "o", "r", 1, "sha", result, new DiffLineResolver(Map.of(FILE, PATCH)));
    var captor = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient, atLeastOnce())
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), captor.capture());
    var reviews = captor.getAllValues();
    return reviews.get(reviews.size() - 1).body();
  }

  private static ThrillhouseConfig configWithWriteBudget() {
    var config = mock(ThrillhouseConfig.class);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(github);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(review);
    when(github.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    return config;
  }

  /** Round one: a first review, which creates the summary comment. Returns the posted body. */
  private String publishFirstRound() {
    return publishFirstRound(ROUND_ONE);
  }

  /** Round one raising {@code findings}. Returns the posted body. */
  private String publishFirstRound(ReviewResponse findings) {
    var ctx = context(List.of(), List.of(), true, false);
    var result = builder.build(ctx, findings, CI_CLEAR, plan);
    assertTrue(publisher.publishSummary("auth", "o", "r", 1, result, false));
    var captor = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), captor.capture());
    return captor.getValue().body();
  }

  /**
   * A follow-up round: the pull request carries the summary {@code current}, which the round must
   * edit in place rather than post again. Returns the edited body.
   */
  private String publishFollowUp(ReviewResult result, String current) {
    var existing = new GitHubCommentClient.IssueComment(55L, current, BOT_USER);
    when(commentClient.listComments(anyString(), anyString(), eq("o"), eq("r"), eq(1)))
        .thenReturn(List.of(existing));
    publisher.publishSummary("auth", "o", "r", 1, result, false);
    var captor = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient, atLeastOnce())
        .updateComment(anyString(), anyString(), eq("o"), eq("r"), eq(55L), captor.capture());
    // Only the first round creates the comment; no later round posts a second one.
    verify(commentClient, times(1))
        .createComment(anyString(), anyString(), eq("o"), eq("r"), anyInt(), any());
    var edits = captor.getAllValues();
    return edits.get(edits.size() - 1).body();
  }

  /** A follow-up context over {@code priorRounds} (newest first) and the PR conversation. */
  private ReviewContextLoader.ReviewContext followUp(
      List<ReviewResponse> priorRounds, List<GitHubCommentClient.IssueComment> conversation) {
    return context(priorRounds, conversation, false, true);
  }

  private ReviewContextLoader.ReviewContext context(
      List<ReviewResponse> priorRounds,
      List<GitHubCommentClient.IssueComment> conversation,
      boolean firstReview,
      boolean hasContext) {
    return context(priorRounds, conversation, firstReview, hasContext, List.of(), "");
  }

  /**
   * A follow-up context whose pull request carries the review threads {@code threads} and whose
   * review call saw {@code reviewedDiff} — the text a maintainer's decline is re-checked against.
   */
  private ReviewContextLoader.ReviewContext followUp(
      List<ReviewResponse> priorRounds,
      List<GitHubReviewClient.PullRequestComment> threads,
      String reviewedDiff) {
    return context(priorRounds, List.of(), false, true, threads, reviewedDiff);
  }

  private ReviewContextLoader.ReviewContext context(
      List<ReviewResponse> priorRounds,
      List<GitHubCommentClient.IssueComment> conversation,
      boolean firstReview,
      boolean hasContext,
      List<GitHubReviewClient.PullRequestComment> threads,
      String reviewedDiff) {
    var jsons = new ArrayList<String>();
    for (var round : priorRounds) {
      jsons.add(mapper.valueToTree(round).toString());
    }
    var files = new ArrayList<FileDiff>();
    var roundPatches = patches;
    roundPatches.forEach(
        (path, patch) -> files.add(new FileDiff(path, "modified", 4, 0, 4, patch)));
    return new ReviewContextLoader.ReviewContext(
            files,
            reviewedDiff,
            "",
            0,
            List.of(),
            jsons,
            priorRounds,
            firstReview,
            hasContext,
            jsons.isEmpty() ? null : jsons.get(0),
            threads,
            "",
            new InstructionsResolver.ResolvedInstructions("", ""),
            PathScopedInstructions.NONE,
            List.of(),
            "",
            "",
            "",
            "",
            files,
            () -> new DiffLineResolver(roundPatches),
            null,
            conversation,
            List.of())
        .withVerifiedWriters(KnownWriters.ALL);
  }

  private static void assertRisk(String body, int critical, int high, int medium, int low) {
    assertTrue(body.contains("| 🔴 Critical | " + critical + " |"), body);
    assertTrue(body.contains("| 🟠 High | " + high + " |"), body);
    assertTrue(body.contains("| 🟡 Medium | " + medium + " |"), body);
    assertTrue(body.contains("| 🔵 Low | " + low + " |"), body);
  }

  /** The body of one {@code ###} section, up to the next heading or the footer rule. */
  private static String section(String body, String heading) {
    var start = body.indexOf(heading);
    assertTrue(start >= 0, "missing " + heading + " in:\n" + body);
    var from = start + heading.length();
    var next = body.indexOf("\n### ", from);
    var end = next < 0 ? body.indexOf("\n---\n", from) : next;
    return body.substring(from, end < 0 ? body.length() : end);
  }

  /**
   * #1066: one defect raised in two older rounds is two stored findings, each closed on its own.
   * The round that closes them records both, so a later round carries neither copy and does not
   * close or name it again.
   */
  @Test
  void aDefectRaisedInTwoOlderRoundsIsClosedOnceForBothCopies() {
    var drifted =
        new ReviewResponse.Finding(
            CRITICAL.risk(),
            CRITICAL.confidence(),
            FILE,
            11,
            CRITICAL.title(),
            CRITICAL.description(),
            CRITICAL.suggestionOld(),
            CRITICAL.suggestionNew());
    var roundOne = new ReviewResponse(List.of(CRITICAL, HIGH), List.of(), null);
    var roundTwo =
        new ReviewResponse(
            List.of(drifted),
            List.of(new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")),
            null);
    var roundThree = new ReviewResponse(List.of(NEW_IN_ROUND_TWO), List.of(), null);
    patches = CRITICAL_FIXED;
    var priors = List.of(roundThree, roundTwo, roundOne);
    var quiet =
        new ReviewResponse(
            List.of(),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")),
            null);

    var fourth = builder.build(followUp(priors, List.of()), quiet, CI_CLEAR, plan);

    assertEquals(2, fourth.earlierRoundCloses().size());
    assertEquals(2, fourth.earlierRoundClosedMembers().size());
    var stored = quiet.withClosedEarlierRound(fourth.earlierRoundClosedMembers());
    var fifth =
        builder.build(
            followUp(List.of(stored, roundThree, roundTwo, roundOne), List.of()),
            quiet,
            CI_CLEAR,
            plan);

    assertTrue(fifth.earlierRoundCloses().isEmpty());
    assertEquals(0, fifth.resolvedPreviousCount());
    assertTrue(ClosedFindingNames.reviewBodySection(fifth, List.of(NEW_IN_ROUND_TWO)).isEmpty());
  }

  /**
   * #1066: the round reports the newer copy of a defect resolved and the backstop closes the older
   * copy, whose code left the diff: two findings left the open set, so two are counted, named and
   * recorded. The older copy used to go uncounted and unnamed as a repeat of the round's own close,
   * so the displayed counts were one short of the findings that left.
   */
  @Test
  void aDefectTheRoundResolvesAndItsOlderCopyAreBothCountedAndNamed() {
    var drifted =
        new ReviewResponse.Finding(
            CRITICAL.risk(),
            CRITICAL.confidence(),
            FILE,
            11,
            CRITICAL.title(),
            CRITICAL.description(),
            CRITICAL.suggestionOld(),
            CRITICAL.suggestionNew());
    var roundOne = new ReviewResponse(List.of(CRITICAL), List.of(), null);
    var roundTwo = new ReviewResponse(List.of(drifted, HIGH), List.of(), null);
    patches = CRITICAL_FIXED;
    var round =
        new ReviewResponse(
            List.of(),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"),
                new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")),
            null);

    var result =
        builder.build(followUp(List.of(roundTwo, roundOne), List.of()), round, CI_CLEAR, plan);

    assertEquals(2, result.resolvedPreviousCount() + result.supersededPreviousCount());
    assertEquals(List.of(CRITICAL), result.earlierRoundCloses());
    assertEquals(List.of(CRITICAL), result.earlierRoundClosedMembers());
    var named = ClosedFindingNames.reviewBodySection(result, List.of(drifted, HIGH));
    assertEquals(2, named.split(CRITICAL.title(), -1).length - 1, named);
  }

  /**
   * ThrillhouseBot-test#295 and #296 (#1319): a round posts two new threads while the delta comment
   * counts one new finding. One of the two is a double-check item the previous round listed, raised
   * again confidently enough to post inline: it is the same defect, open since an earlier review,
   * so it is counted under still open, not as new, and the open total grows by one. The summary,
   * the delta comment and the check run state the same counts.
   */
  @Test
  void aDoubleCheckItemPostedAsAThreadIsCountedAsStillOpenOnEverySurface() {
    var doc = "docs/CONFIG-CSHARP.md";
    var store = "csharp/src/LiftPassValidator/PassStore.cs";
    patches =
        Map.of(
            doc,
            """
            @@ -0,0 +9,2 @@
            +| `LIFTPASS_PASSBACK_WINDOW` | Passback window. | 120 |
            +| `LIFTPASS_GATE_API_URL` | Base URL of the gate controller API. | |\
            """,
            store,
            """
            @@ -0,0 +38,2 @@
            +var sql = "WHERE holder = '" + holder + "'";
            +sql += " AND zones LIKE '%" + zone + "%'";\
            """);
    var injection =
        new ReviewResponse.Finding(
            "critical",
            "high",
            store,
            38,
            "SQL injection: HTTP-supplied holder is concatenated into the SQL string",
            "d",
            "var sql = \"WHERE holder = '\" + holder + \"'\";",
            null);
    var passback =
        new ReviewResponse.Finding(
            "medium",
            "low",
            doc,
            9,
            "LIFTPASS_PASSBACK_WINDOW table row states no unit",
            "d",
            "| `LIFTPASS_PASSBACK_WINDOW` | Passback window. | 120 |",
            null);
    var gateUrlItem =
        new ReviewResponse.Finding(
            "low",
            "low",
            doc,
            10,
            "LIFTPASS_GATE_API_URL table row shows no default although one exists",
            "d",
            "| `LIFTPASS_GATE_API_URL` | Base URL of the gate controller API. | |",
            null);
    var earlier = new ReviewResponse(List.of(injection, passback, gateUrlItem), List.of(), null);
    var gateUrlThread =
        new ReviewResponse.Finding(
            "low",
            "high",
            doc,
            10,
            "LIFTPASS_GATE_API_URL documentation row shows no default",
            "d",
            "| `LIFTPASS_GATE_API_URL` | Base URL of the gate controller API. | |",
            null);
    var likeMatch =
        new ReviewResponse.Finding(
            "medium",
            "medium",
            store,
            39,
            "FindByHolder matches zones as a LIKE substring, returning passes for the wrong zone",
            "d",
            "sql += \" AND zones LIKE '%\" + zone + \"%'\";",
            null);
    var round =
        new ReviewResponse(
            List.of(likeMatch, gateUrlThread),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", "n"),
                new ReviewResponse.PreviousFindingStatus(2, "unresolved", "n"),
                new ReviewResponse.PreviousFindingStatus(3, "unresolved", "n")),
            null);

    var result = builder.build(followUp(List.of(earlier), List.of()), round, CI_CLEAR, plan);

    // Both new findings post a thread...
    assertTrue(result.findings().stream().allMatch(Finding::postsInline));
    // ...but the delta counts one new: the other carries the double-check item it replaced.
    var delta =
        FollowUpDeltaSummary.render(result, earlier.findings(), Finding::postsInline).orElseThrow();
    assertTrue(delta.contains("- **New findings this round:** 1\n"), delta);
    assertTrue(delta.contains("- **Previous findings still open:** 3\n"), delta);
    var summary = new PrSummaryGenerator(false).generate(1, 2, 0, List.of(), null, result);
    assertRisk(summary, 1, 0, 2, 1);
    assertTrue(summary.contains("| ⚠️ Still present | 3 |"), summary);
    assertTrue(
        VerdictBuilder.checkSummaryForResult(result)
            .startsWith(
                "4 open findings: 1 new (0 critical, 0 high, 1 medium, 0 low), 3 still open"),
        VerdictBuilder.checkSummaryForResult(result));
  }

  // The open set against the pull request's threads: every thread still open is listed once,
  // whatever another round's finding reads like; an entry is what is listed, counted and closed;
  // and nothing leaves the set without a status.

  /** NULL_BODY_LOW raised again in other words, at the rating a test gives it. */
  private static ReviewResponse.Finding nullBodyAgain(String risk, String confidence) {
    return new ReviewResponse.Finding(
        risk,
        confidence,
        SERVER,
        32,
        "Missing null check on req.body crashes the server",
        NULL_BODY_LOW.description(),
        NULL_BODY_LOW.suggestionOld(),
        null);
  }

  private static ReviewResponse.Finding nullBodyAgain(String risk) {
    return nullBodyAgain(risk, "high");
  }

  private static final ReviewResponse QUIET = new ReviewResponse(List.of(), List.of(), null);

  private static List<String> openTitles(ReviewResult result) {
    return result.openPreviousFindings().stream().map(Finding::title).sorted().toList();
  }

  /** What a pull request carries when a round runs: the bot's threads, replies, conversation. */
  private record Posted(
      List<GitHubReviewClient.PullRequestComment> threads,
      List<GitHubCommentClient.IssueComment> conversation) {

    static Posted of(GitHubReviewClient.PullRequestComment... threads) {
      return new Posted(List.of(threads), List.of());
    }
  }

  /**
   * Replays {@code raised}, one list of findings per round, oldest first, under {@code mode}: each
   * round runs the guard and the verdict over the rounds stored before it, as the pipeline does,
   * with what {@code posted} says the pull request carries by then. Between every two rounds it
   * checks {@link OpenSetInvariants}, and in every round that the open set is the same whether the
   * model reports each finding of the round before as unresolved or says nothing.
   */
  private List<ReviewResult> replay(
      BlockingStrictness mode,
      List<List<ReviewResponse.Finding>> raised,
      IntFunction<Posted> posted) {
    var verdicts =
        new VerdictBuilder(new PrSummaryGenerator(false), new FollowUpAnalyzer(mapper), BOT, mode);
    var stored = new ArrayList<ReviewResponse>();
    var results = new ArrayList<ReviewResult>();
    for (var round = 0; round < raised.size(); round++) {
      var at = mode + " round " + (round + 1);
      var carries = posted.apply(round);
      var priors = new ArrayList<>(stored).reversed();
      var ctx =
          round == 0
              ? context(List.of(), List.of(), true, false)
              : context(priors, carries.conversation(), false, true, carries.threads(), "");
      var previous = ctx.previousFindingsList();
      var reported = guardedRound(raised.get(round), previous.size(), priors, ctx);
      var result = verdicts.build(ctx, reported, CI_CLEAR, plan);
      if (round > 0) {
        var silent = guardedRound(raised.get(round), 0, priors, ctx);
        assertEquals(
            OpenSetInvariants.openSet(verdicts.build(ctx, silent, CI_CLEAR, plan)),
            OpenSetInvariants.openSet(result),
            at + ": the open set does not depend on what the model reported");
        OpenSetInvariants.assertRoundFollows(results.get(round - 1), result, previous, at);
      }
      stored.add(result.recordedResponse(reported));
      results.add(result);
    }
    return results;
  }

  /** A round's response after the guard, reporting the first {@code reported} ids unresolved. */
  private static ReviewResponse guardedRound(
      List<ReviewResponse.Finding> raised,
      int reported,
      List<ReviewResponse> priors,
      ReviewContextLoader.ReviewContext ctx) {
    return FollowUpAnalyzer.withoutOpenThreadDuplicates(
        allUnresolved(raised, reported),
        priors,
        ctx.inlineComments(),
        ctx.lineResolver(),
        Map.of(),
        BOT);
  }

  /**
   * Two rounds each posted a thread, and the two findings read as one defect. Both threads are open
   * on the pull request, so both are listed and counted; holding one of them took the other out of
   * the list, the manifest and the counts with nothing resolved (ThrillhouseBot-test#292).
   */
  @Test
  void twoThreadsThatReadAsOneDefectAreBothListed() {
    var later = nullBodyAgain("critical");
    assertTrue(FollowUpAnalyzer.isSameFinding(later, NULL_BODY_LOW));
    var roundOne = new ReviewResponse(List.of(NULL_BODY_LOW), List.of(), null);
    var roundTwo = allUnresolved(List.of(later), 1);
    var threads = List.of(rootComment(501L, NULL_BODY_LOW, 1), rootComment(502L, later, 1));

    var result =
        builder.build(followUp(List.of(roundTwo, roundOne), threads, ""), QUIET, CI_CLEAR, plan);

    assertEquals(List.of(later.title(), NULL_BODY_LOW.title()), openTitles(result));
    assertEquals(2, result.unresolvedPreviousCount());
    var state = PrSummaryGenerator.currentState(result);
    assertEquals(2, state.result().totalFindings());
    assertEquals(1, state.result().criticalCount());
    assertEquals(1, state.result().lowCount());
  }

  /**
   * A maintainer's reply settles the thread it was written on. The other thread, which reads as the
   * same defect, has no reply and stays open: here the reply on the LOW must not take the CRITICAL
   * out of the verdict.
   */
  @Test
  void aReplyOnOneThreadDoesNotSettleAnotherThreadThatReadsAlike() {
    var later = nullBodyAgain("critical");
    var roundOne = new ReviewResponse(List.of(NULL_BODY_LOW), List.of(), null);
    var roundTwo = allUnresolved(List.of(later), 1);
    var threads =
        List.of(
            rootComment(501L, NULL_BODY_LOW, 1),
            rootComment(502L, later, 1),
            maintainerReply(601L, 501L, "Declining: the body parser always sets req.body."));

    var result =
        builder.build(followUp(List.of(roundTwo, roundOne), threads, ""), QUIET, CI_CLEAR, plan);

    assertEquals(List.of(later.title()), openTitles(result));
    assertEquals(1, result.unresolvedPreviousCount());
    assertEquals(1, statusCount(result, "justified"));
    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
  }

  /**
   * A finding rated for a thread that never got one, and the thread a later round posted for the
   * same defect in other words (ThrillhouseBot-test#303, {@code zig/src/store.zig:27} beside the
   * item on line 22). The thread is listed in every round, and so is the earlier copy: nothing
   * merges two stored findings after the fact, so neither can leave with nothing resolved.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void aThreadAndAnEarlierCopyWithNoThreadAreBothListedInEveryRound(BlockingStrictness mode) {
    var later = nullBodyAgain("low");
    var thread = rootComment(502L, later, 1);

    var results =
        replay(
            mode,
            List.of(List.of(NULL_BODY_LOW), List.of(later), List.of(), List.of()),
            round -> round < 2 ? Posted.of() : Posted.of(thread));

    for (var result : results.subList(1, results.size())) {
      assertEquals(
          Set.of(later.title(), NULL_BODY_LOW.title()),
          PrSummaryGenerator.currentState(result).result().findings().stream()
              .map(Finding::title)
              .collect(Collectors.toSet()));
    }
  }

  /**
   * Folding one finding into another may never lower what blocks. Round one raises a HIGH at high
   * confidence whose thread never lands; round two posts a thread for the same defect, reworded, at
   * medium confidence; round three raises an unrelated LOW; round four raises nothing. Listed as
   * the thread alone, the pull request went from changes requested to a comment with nothing
   * resolved: under the default mode only the first copy blocks.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void aThreadAtLowerConfidenceDoesNotTakeTheBlockingCopyOutOfTheVerdict(BlockingStrictness mode) {
    var blocking =
        new ReviewResponse.Finding(
            "high",
            "high",
            SERVER,
            32,
            NULL_BODY_LOW.title(),
            NULL_BODY_LOW.description(),
            NULL_BODY_LOW.suggestionOld(),
            null);
    var hedged = nullBodyAgain("high", "medium");
    assertTrue(DefectIdentity.sameDefect(hedged, blocking));
    var thread = rootComment(502L, hedged, 1);

    var results =
        replay(
            mode,
            List.of(List.of(blocking), List.of(hedged), List.of(LOW_NOTE), List.of()),
            round -> round < 2 ? Posted.of() : Posted.of(thread));

    var first = results.get(0).reviewState();
    for (var result : results) {
      assertEquals(first, result.reviewState(), mode + ": nothing was resolved");
    }
    assertEquals(
        mode == BlockingStrictness.LENIENT ? ReviewState.COMMENT : ReviewState.REQUEST_CHANGES,
        first);
    assertTrue(lists(results.get(3), blocking));
    assertTrue(lists(results.get(3), hedged));
  }

  /**
   * An entry is what is listed, counted and closed. Round one raises a CRITICAL whose thread never
   * lands, round two posts a LOW thread that reads as the same defect, round three something else.
   * A maintainer then answers the LOW thread: that entry is settled, with a status, and the
   * CRITICAL stays open and keeps the verdict. It leaves only when it is cleared by its own {@code
   * resolved} comment. Closed as one, the reply on the LOW thread approved the pull request.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {"Declining: the body parser always sets req.body.", "@thrillhousebot resolved"})
  void aReplyOrAResolvedClosesExactlyTheEntryItAddresses(String reply) {
    var thread = rootComment(502L, NULL_BODY_LOW, 1);
    var other = rootComment(503L, NEW_IN_ROUND_TWO, 1);
    var answered =
        new GitHubReviewClient.PullRequestComment(
            602L,
            502L,
            SERVER,
            reply,
            new GitHubReviewClient.ReviewResponse.User("maintainer"),
            "OWNER");
    var clear =
        new GitHubCommentClient.IssueComment(
            900L,
            "@thrillhousebot resolved `" + SERVER + ":32` — " + NULL_BODY.title(),
            new GitHubReviewClient.ReviewResponse.User("maintainer"),
            "OWNER");

    var results =
        replay(
            BlockingStrictness.BALANCED,
            List.of(
                List.of(NULL_BODY),
                List.of(NULL_BODY_LOW),
                List.of(NEW_IN_ROUND_TWO),
                List.of(),
                List.of()),
            round ->
                switch (round) {
                  case 0, 1 -> Posted.of();
                  case 2 -> Posted.of(thread);
                  case 3 -> Posted.of(thread, other, answered);
                  default -> new Posted(List.of(thread, other, answered), List.of(clear));
                });

    assertEquals(3, OpenSetInvariants.openSet(results.get(2)).size());
    // The reply closes the LOW thread's entry, and only that one.
    var replied = results.get(3);
    assertEquals(
        List.of(NEW_IN_ROUND_TWO.title(), NULL_BODY.title()),
        PrSummaryGenerator.currentState(replied).result().findings().stream()
            .map(Finding::title)
            .sorted()
            .toList());
    assertEquals(
        1,
        replied.previousStatuses().stream().filter(s -> !"unresolved".equals(s.status())).count());
    assertEquals(ReviewState.REQUEST_CHANGES, replied.reviewState());
    // Its own resolved comment closes the CRITICAL, and only that one.
    var cleared = results.get(4);
    assertEquals(
        List.of(NEW_IN_ROUND_TWO.title()),
        PrSummaryGenerator.currentState(cleared).result().findings().stream()
            .map(Finding::title)
            .toList());
    assertEquals(1, cleared.resolvedPreviousCount());
  }

  /**
   * A double-check item and a later thread that read alike without being the same defect by the one
   * test that decides it: two entries, in the round that posts the thread and in every round after
   * it, whether or not the model reports on the thread. They used to be two entries while the model
   * reported the thread and one once it did not, the item gone with nothing resolved.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void anItemAndAThreadThatOnlyReadAlikeAreTwoEntriesInEveryRound(BlockingStrictness mode) {
    var later =
        new ReviewResponse.Finding(
            "low",
            "high",
            FILE,
            36,
            "Anonymous requests throw in the audit logger",
            DOUBLE_CHECK.description(),
            DOUBLE_CHECK.suggestionOld(),
            null);
    assertTrue(FollowUpAnalyzer.isSameFinding(later, DOUBLE_CHECK));
    assertFalse(DefectIdentity.sameDefect(later, DOUBLE_CHECK));
    var thread = rootComment(502L, later, 1);

    var results =
        replay(
            mode,
            List.of(List.of(DOUBLE_CHECK), List.of(later), List.of(), List.of(LOW_NOTE), List.of()),
            round -> round < 2 ? Posted.of() : Posted.of(thread));

    assertEquals(
        List.of(1, 2, 2, 3, 3),
        results.stream().map(result -> OpenSetInvariants.openSet(result).size()).toList());
  }

  /** DOUBLE_CHECK raised again with enough confidence to post inline, rated lower than the item. */
  private static final ReviewResponse.Finding DEMOTED =
      new ReviewResponse.Finding(
          "low",
          "high",
          FILE,
          30,
          PROMOTED.title(),
          PROMOTED.description(),
          PROMOTED.suggestionOld(),
          null);

  /**
   * ThrillhouseBot-test#303's {@code zig/Dockerfile:2}: a round posts a thread for an open
   * double-check item and rates it lower than the item was. It is the same defect, so the thread
   * replaces the item whatever the two ratings: listed once, counted once, open since an earlier
   * review and not new, in this round and the rounds after it. The item used to stay listed beside
   * the thread, marked "Same issue as" and counted a second time.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void aThreadRatedLowerThanTheDoubleCheckItemItRaisesAgainStillReplacesIt(
      BlockingStrictness mode) {
    assertTrue(DefectIdentity.sameDefect(DEMOTED, DOUBLE_CHECK));
    var thread = rootComment(504L, DEMOTED, 1);

    var results =
        replay(
            mode,
            List.of(
                ROUND_ONE.findings(),
                List.of(NEW_IN_ROUND_TWO),
                List.of(DEMOTED),
                List.of(),
                List.of()),
            round -> round < 3 ? Posted.of() : Posted.of(thread));

    var posting = results.get(2);
    assertEquals(4, posting.unresolvedPreviousCount());
    assertFalse(lists(posting, DOUBLE_CHECK));
    assertTrue(lists(posting, DEMOTED));
    assertEquals(0, FollowUpDeltaSummary.newFindingCount(posting));
    var summary = new PrSummaryGenerator(false).generate(1, 1, 0, List.of(), null, posting);
    assertFalse(summary.contains(PrSummaryGenerator.SAME_ISSUE_PREFIX), summary);
    assertFalse(summary.contains("### Things to double-check"), summary);
    for (var result : results.subList(2, results.size())) {
      assertEquals(4, OpenSetInvariants.openSet(result).size());
      assertFalse(lists(result, DOUBLE_CHECK));
    }
  }

  /**
   * The thread has to exist. The round that raises the lower-rated copy is set to post it, so the
   * item is carried by it there; when the thread never reaches the pull request (GitHub refused it,
   * or the comment cap was reached), the next round finds none and lists the item again at its own
   * rating. Keyed on the copy's rating alone, the item was gone for good and the defect read LOW
   * with no thread anywhere.
   */
  @Test
  void aLowerRatedCopyWhoseThreadNeverLandedLeavesTheItemListed() {
    var results =
        replay(
            BlockingStrictness.BALANCED,
            List.of(
                ROUND_ONE.findings(),
                List.of(NEW_IN_ROUND_TWO),
                List.of(DEMOTED),
                List.of(),
                List.of()),
            round -> Posted.of());

    for (var result : results.subList(3, results.size())) {
      var open = PrSummaryGenerator.currentState(result).result().findings();
      assertTrue(open.stream().anyMatch(f -> DOUBLE_CHECK.title().equals(f.title())));
      assertTrue(
          open.stream()
              .anyMatch(
                  f -> DOUBLE_CHECK.title().equals(f.title()) && f.risk() == RiskLevel.MEDIUM));
      assertEquals(5, open.size());
    }
  }

  /**
   * A copy rated for a thread is set to get one only on a file the pull request changes: GitHub
   * opens a thread nowhere else. Raised under a path that is not one of the changed files, it does
   * not carry the item it restates at a lower rating, which stays listed.
   */
  @Test
  void aLowerRatedCopyOnAPathThatGetsNoThreadDoesNotReplaceTheItem() {
    var offDiff =
        new ReviewResponse.Finding(
            "low",
            "high",
            "app/" + FILE,
            30,
            PROMOTED.title(),
            PROMOTED.description(),
            PROMOTED.suggestionOld(),
            null);
    assertTrue(DefectIdentity.sameDefect(offDiff, DOUBLE_CHECK));
    var priors = List.of(ROUND_TWO_OVER_ROUND_ONE, ROUND_ONE);
    var round = allUnresolved(List.of(offDiff), 1);

    var result = builder.build(followUp(priors, List.of()), round, CI_CLEAR, plan);

    assertTrue(lists(result, DOUBLE_CHECK));
    assertEquals(1, FollowUpDeltaSummary.newFindingCount(result));
  }
}
