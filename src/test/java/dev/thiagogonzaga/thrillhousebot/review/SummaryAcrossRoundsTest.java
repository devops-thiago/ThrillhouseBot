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

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.IntFunction;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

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
      ReviewResponse.Finding.builder()
          .risk("critical")
          .confidence("high")
          .file(FILE)
          .line(10)
          .title("SQL injection through string concatenation")
          .description("The query concatenates request input into SQL text.")
          .suggestionOld("String sql = \"SELECT * FROM t WHERE id = \" + input;")
          .suggestionNew("use a prepared statement")
          .build();

  private static final ReviewResponse.Finding HIGH =
      ReviewResponse.Finding.builder()
          .risk("high")
          .confidence("high")
          .file(FILE)
          .line(20)
          .title("Integer overflow on order total")
          .description("Multiplying two ints can wrap for large carts.")
          .suggestionOld("int total = count * price;")
          .suggestionNew("long total = (long) count * price;")
          .build();

  /** Low confidence at medium risk: routed to "Things to double-check", never inline. */
  private static final ReviewResponse.Finding DOUBLE_CHECK =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("low")
          .file(FILE)
          .line(30)
          .title("Possible null user before logging")
          .description("The logger dereferences a user that may be absent on anonymous requests.")
          .suggestionOld("log(user.name());")
          .build();

  private static final ReviewResponse.Finding NEW_IN_ROUND_TWO =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("high")
          .file(FILE)
          .line(40)
          .title("Dead local variable")
          .description("The empty string is assigned and never read.")
          .suggestionOld("String unused = \"\";")
          .build();

  private static final ReviewResponse ROUND_ONE =
      ReviewResponse.builder().findings(List.of(CRITICAL, HIGH, DOUBLE_CHECK)).build();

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
      ReviewResponse.Finding.builder()
          .risk("high")
          .confidence("high")
          .file(REPO)
          .line(15)
          .title("SQL injection via unvalidated container id in findByContainer")
          .description(
              "The container id is interpolated into the SQL text of findByContainer without"
                  + " validation, so a crafted container id injects SQL.")
          .suggestionOld("sql\"SELECT * FROM events WHERE container = $containerId\"")
          .build();

  private static final ReviewResponse.Finding UNVALIDATED_ID =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("high")
          .file(REPO)
          .line(15)
          .title("Container id is not validated in findByContainer")
          .description(
              "findByContainer accepts any container id without validation before it reaches the SQL"
                  + " text.")
          .suggestionOld("sql\"SELECT * FROM events WHERE container = $containerId\"")
          .build();

  private static final ReviewResponse.Finding NULL_BODY =
      ReviewResponse.Finding.builder()
          .risk("critical")
          .confidence("high")
          .file(SERVER)
          .line(32)
          .title("Null request body crashes the server")
          .description(
              "req.body is dereferenced without a null check, so a request with no JSON body throws"
                  + " and crashes the server process.")
          .suggestionOld("const name = req.body.name;")
          .build();

  private static final ReviewResponse.Finding NULL_BODY_LOW =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("high")
          .file(SERVER)
          .line(32)
          .title("req.body.name read without a null check")
          .description(
              "req.body is dereferenced without a null check when a request has no JSON body.")
          .suggestionOld("const name = req.body.name;")
          .build();

  private static final ReviewResponse SHAPES_ROUND =
      ReviewResponse.builder()
          .findings(List.of(SQL_INJECTION, UNVALIDATED_ID, NULL_BODY, NULL_BODY_LOW))
          .build();

  private final ObjectMapper mapper = TestMappers.strict();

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
          new PendingReviewGuard(),
          new StrandedThreads(reviewClient, BOT, new WithdrawalTiming()));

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
      DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

  @Test
  void aReviewWithNoNewFindingsKeepsEveryStillOpenFindingInTheEditedSummary() {
    var first = publishFirstRound();
    assertRisk(first, 1, 1, 1, 0);

    // /review on the unchanged head: the model reports the two inline findings still open and
    // says nothing about the double-check one, which the backstop holds because its code is still
    // in the diff and nobody cleared it.
    var round =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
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
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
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
        ReviewResponse.builder()
            .findings(List.of(NEW_IN_ROUND_TWO))
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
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

  private static final String CLEARING =
      "comment `@thrillhousebot resolved <path>:<line> — <title>` on this pull request";

  private static int occurrences(String text, String part) {
    return text.split(Pattern.quote(part), -1).length - 1;
  }

  /**
   * ThrillhouseBot-test#303, #304, #305: a review that raised a finding listed the still-open ones,
   * some with no thread, and never said how to clear those. A later round must not read the
   * instruction back as a finding (#455).
   */
  @Test
  void aWithFindingsReviewSaysHowToClearTheListedItemsThatHaveNoThread() {
    publishFirstRound();
    var threads = List.of(rootComment(101L, CRITICAL, 1), rootComment(102L, HIGH, 2));
    var round =
        ReviewResponse.builder()
            .findings(List.of(NEW_IN_ROUND_TWO))
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
    var result = builder.build(followUp(List.of(ROUND_ONE), threads, PATCH), round, CI_CLEAR, plan);
    var delta = FollowUpDeltaSummary.DELTA_HEADING + "\n\n- **Previous findings still open:** 3";

    var body = postedReviewBody(threadingPublisher(), result, delta, threads);

    assertFalse(body.contains("not posted inline"), body);
    assertTrue(body.contains(DOUBLE_CHECK.title() + OpenFindingNames.DOUBLE_CHECK_MARK), body);
    assertEquals(1, occurrences(body, CLEARING), body);
    var instructionAt = body.indexOf(CLEARING);
    assertTrue(instructionAt > body.indexOf(OpenFindingNames.DOUBLE_CHECK_MARK), body);
    assertTrue(instructionAt < body.lastIndexOf(ReadBackMarkers.PREVIOUS_END), body);
    var context = priorContextFrom(body);
    assertFalse(context.contains("resolved <path>"), context);
  }

  /**
   * The same round when its new finding gets no thread either: the body lists it, gives the
   * instruction once for both lists, and a later round reads the finding back without it.
   */
  @Test
  void aBodyThatListsAnUnthreadedFindingAndOpenItemsGivesTheInstructionOnce() {
    publishFirstRound();
    var round =
        ReviewResponse.builder()
            .findings(List.of(NEW_IN_ROUND_TWO))
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
    var result = builder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);
    var delta = FollowUpDeltaSummary.DELTA_HEADING + "\n\n- **Previous findings still open:** 3";

    var body = postedReviewBody(result, delta, List.of());

    assertTrue(body.contains("not posted inline"), body);
    assertTrue(body.contains(OpenFindingNames.DOUBLE_CHECK_MARK), body);
    assertEquals(1, occurrences(body, CLEARING), body);
    assertTrue(body.indexOf(CLEARING) < body.indexOf(delta), body);
    var context = priorContextFrom(body);
    assertTrue(context.contains(NEW_IN_ROUND_TWO.title()), context);
    assertFalse(context.contains("resolved <path>"), context);
  }

  /**
   * A double-check item raised again at a grade that gets a thread: it has one now, so no surface
   * lists it as an item with no thread or tells the reader how to clear one.
   */
  @Test
  void aDoubleCheckItemRaisedAgainWithAThreadIsListedWithItsThread() {
    var onlyDoubt = ReviewResponse.builder().findings(List.of(DOUBLE_CHECK)).build();
    var again =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file(DOUBLE_CHECK.file())
            .line(DOUBLE_CHECK.line())
            .title(DOUBLE_CHECK.title())
            .description("The user is absent on anonymous requests.")
            .suggestionOld(DOUBLE_CHECK.suggestionOld())
            .build();
    var round =
        ReviewResponse.builder()
            .findings(List.of(again))
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
            .build();
    var result = builder.build(followUp(List.of(onlyDoubt), List.of()), round, CI_CLEAR, plan);

    var body =
        postedReviewBody(
            threadingPublisher(),
            result,
            FollowUpDeltaSummary.DELTA_HEADING + "\n\n- d",
            List.of());
    var summary = result.summaryMarkdown();

    assertTrue(body.contains(DOUBLE_CHECK.title() + OpenFindingNames.NEW_THREAD_MARK), body);
    assertFalse(body.contains(OpenFindingNames.DOUBLE_CHECK_MARK), body);
    assertFalse(body.contains("To clear an item that has no review thread"), body);
    assertFalse(summary.contains("### Things to double-check"), summary);
    assertFalse(summary.contains("Double-check 1"), summary);
    assertFalse(summary.contains("To clear an item that has no review thread"), summary);
    assertTrue(section(summary, "### Key Findings").contains(DOUBLE_CHECK.title()), summary);
  }

  /** The summary's blocking count is the one the review body and the check title give. */
  @Test
  void theSummaryTheReviewBodyAndTheCheckTitleGiveOneBlockingCount() {
    var first = publishFirstRound();
    var firstResult =
        builder.build(context(List.of(), List.of(), true, false), ROUND_ONE, CI_CLEAR, plan);
    var firstBody = postedReviewBody(firstResult, "", List.of());
    var round =
        ReviewResponse.builder()
            .findings(List.of(NEW_IN_ROUND_TWO))
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
    var result = builder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);
    var delta = FollowUpDeltaSummary.DELTA_HEADING + "\n\n- **Previous findings still open:** 3";

    var edited = publishFollowUp(result, first);
    var body = postedReviewBody(result, delta, List.of());

    assertTrue(
        first.contains("\n> **Request changes** · 2 blocking · 1 critical · 1 high\n"), first);
    assertTrue(
        firstBody.contains("**Changes requested: 2 findings block this merge.**"), firstBody);
    assertEquals("Changes requested: 2 blocking findings", builder.checkTitle(firstResult));
    assertTrue(
        edited.contains(
            """

            > [!CAUTION]
            > **Request changes** · 2 blocking · 1 critical · 1 high · 3 open from an earlier \
            review
            """),
        edited);
    assertTrue(body.contains("**Changes requested: 2 findings block this merge.**"), body);
    assertEquals("Changes requested: 2 blocking findings", builder.checkTitle(result));
  }

  // ---- One blocking count on every surface ----

  private static final List<String> RISKS = List.of("critical", "high", "medium", "low");

  private static final List<String> CONFIDENCES = List.of("high", "medium", "low");

  /**
   * What blocks, written out here and not read from the code under test: mode/severity/confidence.
   * Every expectation of the property below is derived from this table alone.
   */
  private static final Set<String> BLOCKS =
      Set.of(
          "STRICT/critical/high",
          "STRICT/critical/medium",
          "STRICT/critical/low",
          "STRICT/high/high",
          "STRICT/high/medium",
          "STRICT/high/low",
          "BALANCED/critical/high",
          "BALANCED/high/high",
          "LENIENT/critical/high");

  private static final Pattern TITLE_BLOCKING = Pattern.compile("(\\d+) blocking finding");

  private static final Pattern BODY_BLOCKING =
      Pattern.compile("\\*\\*Changes requested: (\\d+) findings? blocks? this merge\\.\\*\\*");

  private static final Pattern RIBBON_BLOCKING = Pattern.compile(" · (\\d+) blocking(?: ·|$)");

  private static final Pattern RIBBON_SEVERE =
      Pattern.compile("🔴 Critical (\\d+) · 🟠 High (\\d+) ");

  private static final Pattern NOT_BLOCKING =
      Pattern.compile(
          "(?m)^Not blocking: (?:(\\d+) at lower confidence \\([^)]*\\))?(?:; )?"
              + "(?:(\\d+) high below the severity this mode blocks on)?\\. ");

  private static final Pattern NOTICE =
      Pattern.compile(Pattern.quote("**Severity did not decide this verdict.** ") + "(\\d+) ");

  /** A severity and a confidence, as a review states them. */
  private record Grade(String risk, String confidence) {

    static List<Grade> all() {
      return RISKS.stream()
          .flatMap(risk -> CONFIDENCES.stream().map(confidence -> new Grade(risk, confidence)))
          .toList();
    }

    /** One grade from each corner of the table, for the scenarios that take three of them. */
    static List<Grade> corners() {
      return List.of(
          new Grade("critical", "medium"),
          new Grade("high", "high"),
          new Grade("medium", "low"),
          new Grade("low", "high"));
    }

    boolean blocks(BlockingStrictness mode) {
      return BLOCKS.contains(mode + "/" + risk + "/" + confidence);
    }

    ReviewResponse.Finding of(ReviewResponse.Finding base) {
      return of(base, base.description());
    }

    ReviewResponse.Finding of(ReviewResponse.Finding base, String description) {
      return ReviewResponse.Finding.builder()
          .risk(risk)
          .confidence(confidence)
          .file(base.file())
          .line(base.line())
          .title(base.title())
          .description(description)
          .suggestionOld(base.suggestionOld())
          .suggestionNew(base.suggestionNew())
          .build();
    }
  }

  /**
   * One round to review and what is open after it, as the scenario itself knows it.
   *
   * @param priors the earlier rounds, newest first
   * @param open the grades of every copy of each finding still open, one list per finding
   * @param exact whether the number of open findings is known, or only whether one blocks: how
   *     copies from more than one earlier round are grouped is not this test's subject
   */
  private record Scenario(
      String name,
      List<ReviewResponse> priors,
      ReviewResponse round,
      List<GitHubCommentClient.IssueComment> conversation,
      List<List<Grade>> open,
      boolean exact) {

    long blocking(BlockingStrictness mode) {
      return open.stream().filter(copies -> copies.stream().anyMatch(g -> g.blocks(mode))).count();
    }

    ReviewState state(BlockingStrictness mode, boolean ciFailing) {
      if (blocking(mode) > 0) {
        return ReviewState.REQUEST_CHANGES;
      }
      return open.isEmpty() && !ciFailing ? ReviewState.APPROVE : ReviewState.COMMENT;
    }
  }

  /** Whether the earlier finding has a thread, and whether this round's finding can get one. */
  private enum Threads {
    NONE_AND_CAPPED,
    NONE,
    EARLIER_THREADED
  }

  private static ReviewResponse response(
      List<ReviewResponse.Finding> findings, String... statuses) {
    var reported = new ArrayList<ReviewResponse.PreviousFindingStatus>();
    for (var id = 1; id <= statuses.length; id++) {
      reported.add(new ReviewResponse.PreviousFindingStatus(id, statuses[id - 1], "note"));
    }
    return ReviewResponse.builder().findings(findings).previousFindingsStatus(reported).build();
  }

  private static ReviewResponse.Finding at(
      ReviewResponse.Finding base, String file, int line, Grade grade) {
    return ReviewResponse.Finding.builder()
        .risk(grade.risk())
        .confidence(grade.confidence())
        .file(file)
        .line(line)
        .title(base.title())
        .description(base.description())
        .suggestionOld(base.suggestionOld())
        .suggestionNew(base.suggestionNew())
        .build();
  }

  private static List<Scenario> carriedScenarios() {
    return Grade.all().stream()
        .map(
            g ->
                new Scenario(
                    "carried " + g,
                    List.of(response(List.of(g.of(HIGH)))),
                    response(List.of(), "unresolved"),
                    List.of(),
                    List.of(List.of(g)),
                    true))
        .toList();
  }

  /** The same finding raised again, a double-check item promoted to a thread among them. */
  private static List<Scenario> raisedAgainScenarios(String description) {
    var scenarios = new ArrayList<Scenario>();
    for (var earlier : Grade.all()) {
      for (var again : Grade.all()) {
        scenarios.add(
            new Scenario(
                "raised again %s then %s (%s)".formatted(earlier, again, description),
                List.of(response(List.of(earlier.of(HIGH)))),
                response(List.of(again.of(HIGH, description)), "unresolved"),
                List.of(),
                List.of(List.of(earlier, again)),
                true));
      }
    }
    return scenarios;
  }

  /** A second finding that is not the first: another defect, or the same title somewhere else. */
  private static List<Scenario> twoFindingScenarios(
      String name, BiFunction<Grade, Grade, List<ReviewResponse>> rounds) {
    var scenarios = new ArrayList<Scenario>();
    for (var first : Grade.all()) {
      for (var second : Grade.all()) {
        var both = rounds.apply(first, second);
        scenarios.add(
            new Scenario(
                "%s %s and %s".formatted(name, first, second),
                List.of(both.get(0)),
                both.get(1),
                List.of(),
                List.of(List.of(first), List.of(second)),
                true));
      }
    }
    return scenarios;
  }

  private static List<Scenario> separateFindingScenarios() {
    var scenarios = new ArrayList<Scenario>();
    scenarios.addAll(
        twoFindingScenarios(
            "beside a new one",
            (a, b) ->
                List.of(
                    response(List.of(a.of(HIGH))),
                    response(List.of(b.of(CRITICAL)), "unresolved"))));
    scenarios.addAll(
        twoFindingScenarios(
            "two earlier",
            (a, b) ->
                List.of(
                    response(List.of(a.of(HIGH), b.of(CRITICAL))),
                    response(List.of(), "unresolved", "unresolved"))));
    scenarios.addAll(
        twoFindingScenarios(
            "same title on another line",
            (a, b) ->
                List.of(
                    response(List.of(a.of(HIGH))),
                    response(List.of(at(HIGH, FILE, 40, b)), "unresolved"))));
    scenarios.addAll(
        twoFindingScenarios(
            "same title in another file",
            (a, b) ->
                List.of(
                    response(List.of(a.of(HIGH))),
                    response(List.of(at(HIGH, REPO, HIGH.line(), b)), "unresolved"))));
    return scenarios;
  }

  /** The earlier finding is settled, by the review or by a maintainer, so it is not weighed. */
  private static List<Scenario> settledScenarios() {
    var scenarios = new ArrayList<Scenario>();
    for (var earlier : Grade.all()) {
      var prior = List.of(response(List.of(earlier.of(HIGH))));
      // "justified" as a status of the review's own is left out: the pipeline keeps such a finding
      // open until a maintainer declines it, which the conversation scenarios below do.
      for (var fresh : Grade.corners()) {
        scenarios.add(
            new Scenario(
                "resolved %s beside a new %s".formatted(earlier, fresh),
                prior,
                response(List.of(fresh.of(CRITICAL)), "resolved"),
                List.of(),
                List.of(List.of(fresh)),
                true));
      }
      for (var verb : List.of("resolved", "declined")) {
        var comment =
            IssueComments.of(
                900L,
                "@thrillhousebot %s `%s:%d` — %s".formatted(verb, FILE, HIGH.line(), HIGH.title())
                    + "\n\nThe cart is capped upstream.",
                new GitHubReviewClient.ReviewResponse.User("maintainer"),
                "MEMBER");
        scenarios.add(
            new Scenario(
                "%s in the conversation %s".formatted(verb, earlier),
                prior,
                response(List.of(), "unresolved"),
                List.of(comment),
                List.of(),
                true));
      }
    }
    return scenarios;
  }

  /**
   * Three rounds raise one finding three times, under one file, line and title, and nothing closes
   * it. The copy of the first round is weighed in the third with the other two: among the stored
   * findings the earlier copy stays the one listed while it blocks and the later one does not
   * ({@code FollowUpAnalyzer.listedAsEarlierCopy}), so a grade that blocks is carried across every
   * re-raise until the finding is closed.
   */
  private static List<Scenario> threeRoundScenarios() {
    var scenarios = new ArrayList<Scenario>();
    for (var first : Grade.corners()) {
      for (var second : Grade.corners()) {
        for (var third : Grade.all()) {
          scenarios.add(
              new Scenario(
                  "three rounds %s, %s, %s".formatted(first, second, third),
                  List.of(
                      response(List.of(second.of(HIGH, "Second wording.")), "unresolved"),
                      response(List.of(first.of(HIGH)))),
                  response(List.of(third.of(HIGH, "Third wording.")), "unresolved"),
                  List.of(),
                  List.of(List.of(first, second, third)),
                  true));
        }
      }
    }
    return scenarios;
  }

  private static List<Scenario> scenarios() {
    var all = new ArrayList<Scenario>();
    all.addAll(carriedScenarios());
    all.addAll(raisedAgainScenarios(HIGH.description()));
    all.addAll(raisedAgainScenarios("The product can overflow."));
    all.addAll(separateFindingScenarios());
    all.addAll(settledScenarios());
    all.addAll(threeRoundScenarios());
    return all;
  }

  private static ThrillhouseConfig summaryConfig(BlockingStrictness mode) {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    var ribbon = mock(ThrillhouseConfig.SummaryRibbonConfig.class);
    var confidence = mock(ThrillhouseConfig.ReviewConfidenceConfig.class);
    when(config.review()).thenReturn(review);
    when(config.github()).thenReturn(github);
    when(github.botLogins()).thenReturn(List.of("thrillhousebot[bot]"));
    when(github.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    var largePrNudge = mock(ThrillhouseConfig.LargePrNudgeConfig.class);
    var summaryCollapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    when(review.diagram()).thenReturn(diagram);
    when(review.largePrNudge()).thenReturn(largePrNudge);
    when(review.summaryCollapse()).thenReturn(summaryCollapse);
    when(review.summaryRibbon()).thenReturn(ribbon);
    when(ribbon.enabled()).thenReturn(true);
    when(review.reviewConfidence()).thenReturn(confidence);
    when(confidence.enabled()).thenReturn(true);
    when(review.blockingStrictness()).thenReturn(mode.name().toLowerCase(Locale.ROOT));
    var mergeRisk = mock(ThrillhouseConfig.MergeRiskConfig.class);
    when(review.mergeRisk()).thenReturn(mergeRisk);
    when(mergeRisk.enabled()).thenReturn(true);
    when(mergeRisk.minFiles()).thenReturn(2);
    return config;
  }

  private static long first(Pattern pattern, String text, int group) {
    var match = pattern.matcher(text);
    return match.find() && match.group(group) != null ? Long.parseLong(match.group(group)) : 0;
  }

  /** What one round put on each surface. */
  private record Surfaces(
      ReviewState state, String title, String body, String summary, String ribbon) {

    String verdictLine() {
      // The verdict is the first line of the alert card under the heading.
      return ribbon.lines().filter(line -> line.startsWith("> **")).findFirst().orElse("");
    }
  }

  /** {@code scenario} through the verdict, the summary and the posted review. */
  private Surfaces review(
      Scenario scenario, BlockingStrictness mode, Threads threads, boolean ciFailing) {
    var config = summaryConfig(mode);
    when(config.review().maxReviewComments())
        .thenReturn(threads == Threads.NONE_AND_CAPPED ? 0 : 10);
    var verdicts =
        new VerdictBuilder(new PrSummaryGenerator(config), new FollowUpAnalyzer(mapper), BOT, mode);
    var reviews = mock(GitHubReviewClient.class);
    var posting =
        new ReviewPublisher(
            reviews,
            mock(GitHubCommentClient.class),
            mock(ReviewThreadService.class),
            mock(SuggestionFormatter.class),
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            config,
            BOT,
            new PendingReviewGuard(),
            new StrandedThreads(reviews, BOT, new WithdrawalTiming()));
    var earliest = scenario.priors().get(scenario.priors().size() - 1).findings().get(0);
    var inline =
        threads == Threads.EARLIER_THREADED
            ? List.of(rootComment(101L, earliest, 1))
            : List.<GitHubReviewClient.PullRequestComment>of();
    var result =
        verdicts.build(
            context(scenario.priors(), scenario.conversation(), false, true, inline, PATCH),
            scenario.round(),
            ciFailing ? CI_FAILING : CI_CLEAR,
            plan);
    posting.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha")
            .result(result)
            .lineResolver(new DiffLineResolver(patches))
            .followUpDeltaSection(FollowUpDeltaSummary.DELTA_HEADING + "\n\n- delta")
            .basis(finding -> "")
            .inlineComments(new InlineComments(inline, true))
            .build());
    var captor = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviews, atLeastOnce())
        .createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), captor.capture());
    var body = captor.getValue().body();
    var summary = result.summaryMarkdown();
    var ribbon =
        summary.substring(
            PrSummaryGenerator.SUMMARY_HEADINGS.stream()
                .mapToInt(summary::indexOf)
                .filter(at -> at >= 0)
                .min()
                .orElseThrow(),
            summary.indexOf(SummaryRibbon.END));
    return new Surfaces(
        result.reviewState(),
        verdicts.checkTitle(result),
        body == null ? "" : body,
        summary,
        ribbon);
  }

  /** Where the surfaces differ from what the scenario's own grades say, by the table above. */
  private static List<String> againstTheTable(
      Scenario scenario, BlockingStrictness mode, boolean ciFailing, Surfaces seen) {
    var failures = new ArrayList<String>();
    var expected = scenario.blocking(mode);
    var inTitle = first(TITLE_BLOCKING, seen.title(), 1);
    if (seen.state() != scenario.state(mode, ciFailing)) {
      failures.add("state " + seen.state() + ", expected " + scenario.state(mode, ciFailing));
    }
    if (scenario.exact() ? inTitle != expected : inTitle > 0 != expected > 0) {
      failures.add("title counts " + inTitle + " blocking, expected " + expected);
    }
    return failures;
  }

  /** Where the surfaces of one round differ from each other. */
  private static List<String> amongThemselves(Surfaces seen) {
    var failures = new ArrayList<String>();
    var changes = seen.state() == ReviewState.REQUEST_CHANGES;
    var inTitle = first(TITLE_BLOCKING, seen.title(), 1);
    var inBody = first(BODY_BLOCKING, seen.body(), 1);
    var inRibbon = first(RIBBON_BLOCKING, seen.verdictLine(), 1);
    if (changes != inTitle > 0) {
      failures.add("state " + seen.state() + " but title: " + seen.title());
    }
    if (inBody != inTitle || inRibbon != inTitle) {
      failures.add("title " + inTitle + ", body " + inBody + ", ribbon " + inRibbon);
    }
    var named = seen.body().lines().filter(l -> l.startsWith("- **") && l.contains("** `")).count();
    if (named != inBody) {
      failures.add("the body names " + named + " blocking findings and counts " + inBody);
    }
    if (changes != seen.body().contains("**Changes requested")
        || (changes && seen.body().contains("**Nothing in this review blocks the merge.**"))) {
      failures.add("the body's opening does not match the state " + seen.state());
    }
    if (!changes
        && seen.title().contains("none blocking") != seen.verdictLine().contains("none blocking")) {
      failures.add("title [" + seen.title() + "] but ribbon [" + seen.verdictLine() + "]");
    }
    return failures;
  }

  /** Where the ribbon's own lines and the confidence notice do not add up. */
  private static List<String> inTheNotBlockingLine(Surfaces seen) {
    var failures = new ArrayList<String>();
    var changes = seen.state() == ReviewState.REQUEST_CHANGES;
    var blocking = first(RIBBON_BLOCKING, seen.verdictLine(), 1);
    var lowerConfidence = first(NOT_BLOCKING, seen.ribbon(), 1);
    var notBlocking = lowerConfidence + first(NOT_BLOCKING, seen.ribbon(), 2);
    var severe = first(RIBBON_SEVERE, seen.ribbon(), 1) + first(RIBBON_SEVERE, seen.ribbon(), 2);
    var noticed = first(NOTICE, seen.summary(), 1);
    if (blocking + notBlocking != severe) {
      failures.add(blocking + " blocking + " + notBlocking + " not blocking != " + severe);
    }
    if (seen.ribbon().contains("Not blocking:") != notBlocking > 0) {
      failures.add("a Not blocking line without a reason: " + seen.ribbon());
    }
    if (noticed != (changes ? 0 : lowerConfidence)) {
      failures.add("notice counts " + noticed + ", ribbon " + lowerConfidence);
    }
    return failures;
  }

  private List<String> failuresOf(
      Scenario scenario, BlockingStrictness mode, Threads threads, boolean ciFailing) {
    var seen = review(scenario, mode, threads, ciFailing);
    var failures = new ArrayList<String>();
    failures.addAll(againstTheTable(scenario, mode, ciFailing, seen));
    failures.addAll(amongThemselves(seen));
    failures.addAll(inTheNotBlockingLine(seen));
    return failures.stream()
        .map(
            f ->
                "%s, %s, %s, ci failing %s: %s"
                    .formatted(mode, scenario.name(), threads, ciFailing, f))
        .toList();
  }

  /**
   * The verdict, the check title, the review body, the ribbon, its "Not blocking" line and the
   * confidence notice give the state and the number that the scenario's own grades give by the
   * table written in this test, and so the same number as each other, however the round's findings
   * are graded, raised again, settled, threaded or held by CI, in every mode.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void everySurfaceGivesTheBlockingCountTheGradesGive(BlockingStrictness mode) {
    var scenarios = scenarios();
    var failures = new ArrayList<String>();
    for (var index = 0; index < scenarios.size(); index++) {
      var threads = Threads.values()[index % Threads.values().length];
      for (var ciFailing : List.of(true, false)) {
        failures.addAll(failuresOf(scenarios.get(index), mode, threads, ciFailing));
      }
    }
    assertTrue(scenarios.size() > 1000, "scenarios: " + scenarios.size());
    assertEquals(
        List.of(), failures.stream().limit(12).toList(), failures.size() + " failures in all");
  }

  private static final BotIdentity ACME = BotIdentity.from(List.of("acme-reviewer[bot]"));

  private static final String ACME_INSTRUCTION =
      "To clear an item that has no review thread, comment `@acme-reviewer resolved <path>:<line>"
          + " — <title>` on this pull request once it is fixed, or `@acme-reviewer declined"
          + " <path>:<line> — <title>` with the reason on the next line, using the item's own path,"
          + " line and title. Both need write access to the repository.";

  private static void assertInstructsOnceAsAcme(String posted) {
    assertEquals(1, occurrences(posted, ACME_INSTRUCTION), posted);
    assertEquals(1, occurrences(posted, " resolved <path>"), posted);
    assertEquals(1, occurrences(posted, " declined <path>"), posted);
    assertFalse(posted.contains("@thrillhousebot"), posted);
  }

  /**
   * A deployment under another login: every surface that lists an item with no thread gives the one
   * instruction, once, under that login, with both the comment that clears and the one that
   * declines, and nothing beside it says the item cannot be resolved.
   */
  @Test
  void everySurfaceGivesOneInstructionUnderTheLoginTheDeploymentAnswersTo() {
    var config = summaryConfig(BlockingStrictness.BALANCED);
    when(config.github().botLogins()).thenReturn(List.of("acme-reviewer[bot]"));
    var verdicts =
        new VerdictBuilder(
            new PrSummaryGenerator(config),
            new FollowUpAnalyzer(mapper),
            ACME,
            BlockingStrictness.BALANCED);
    var posting =
        new ReviewPublisher(
            reviewClient,
            commentClient,
            mock(ReviewThreadService.class),
            mock(SuggestionFormatter.class),
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            config,
            ACME,
            new PendingReviewGuard(),
            new StrandedThreads(reviewClient, ACME, new WithdrawalTiming()));
    var delta = FollowUpDeltaSummary.DELTA_HEADING + "\n\n- delta";
    var stillOpen =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"));
    var onlyDoubt = ReviewResponse.builder().findings(List.of(DOUBLE_CHECK)).build();

    var first =
        verdicts.build(context(List.of(), List.of(), true, false), ROUND_ONE, CI_CLEAR, plan);
    var nothingNew =
        verdicts.build(
            followUp(List.of(ROUND_ONE), List.of()),
            ReviewResponse.builder().previousFindingsStatus(stillOpen).build(),
            CI_CLEAR,
            plan);
    var nothingNewOverADoubt =
        verdicts.build(
            followUp(List.of(onlyDoubt), List.of()),
            ReviewResponse.builder().build(),
            CI_CLEAR,
            plan);
    var oneNew =
        verdicts.build(
            followUp(List.of(ROUND_ONE), List.of()),
            ReviewResponse.builder()
                .findings(List.of(NEW_IN_ROUND_TWO))
                .previousFindingsStatus(stillOpen)
                .build(),
            CI_CLEAR,
            plan);
    var oneNewOverADoubt =
        verdicts.build(
            followUp(List.of(onlyDoubt), List.of()),
            ReviewResponse.builder().findings(List.of(NEW_IN_ROUND_TWO)).build(),
            CI_CLEAR,
            plan);

    // The summary's double-check list.
    assertInstructsOnceAsAcme(first.summaryMarkdown());
    // A change request whose blocking findings have no thread, with the lists under it.
    assertInstructsOnceAsAcme(postedReviewBody(posting, first, "", List.of()));
    assertInstructsOnceAsAcme(postedReviewBody(posting, nothingNew, "", List.of()));
    assertInstructsOnceAsAcme(postedReviewBody(posting, oneNew, delta, List.of()));
    // A comment review: nothing blocks, and the open list or the listing carries it.
    assertEquals(ReviewState.COMMENT, nothingNewOverADoubt.reviewState());
    assertInstructsOnceAsAcme(postedReviewBody(posting, nothingNewOverADoubt, "", List.of()));
    assertInstructsOnceAsAcme(postedReviewBody(posting, oneNewOverADoubt, delta, List.of()));
  }

  /** The summary comment and the check-run summary one round left. */
  private record Summaries(String comment, String checkRun) {}

  /**
   * The summary and the check-run summary of a round with nothing new over round one's HIGH finding
   * at high confidence, which the model reports unresolved, on a pull request that carries {@code
   * threads}. The deployment posts no inline comment (a cap of 0).
   */
  private Summaries nothingNewOverTheHighFinding(
      List<GitHubReviewClient.PullRequestComment> threads) {
    var roundOne = ReviewResponse.builder().findings(List.of(HIGH)).build();
    return nothingNewOver(roundOne, new InlineComments(threads, true), "unresolved");
  }

  /**
   * What the round of {@link #nothingNewOver} and {@link #surfacesOver} raises; nothing unless set.
   */
  private List<ReviewResponse.Finding> raisedOverRoundOne = List.of();

  /**
   * The summary and the check-run summary of a round with nothing new over {@code roundOne}, whose
   * findings the model reports with {@code statuses}, on a pull request whose inline comments were
   * read as {@code read}. The deployment posts no inline comment (a cap of 0).
   */
  private Summaries nothingNewOver(
      ReviewResponse roundOne, InlineComments read, String... statuses) {
    var threads = read.comments();
    var config = configWithWriteBudget();
    when(config.review().maxReviewComments()).thenReturn(0);
    var comments = mock(GitHubCommentClient.class);
    var posting =
        new ReviewPublisher(
            mock(GitHubReviewClient.class),
            comments,
            mock(ReviewThreadService.class),
            mock(SuggestionFormatter.class),
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            config,
            BOT,
            new PendingReviewGuard(),
            new StrandedThreads(mock(GitHubReviewClient.class), BOT, new WithdrawalTiming()));
    var ctx = context(List.of(roundOne), List.of(), false, true, threads, PATCH);
    var result = builder.build(ctx, response(raisedOverRoundOne, statuses), CI_CLEAR, plan);
    assertEquals(
        roundOne.findings().stream().map(ReviewResponse.Finding::title).toList(),
        openTitles(result));

    posting.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            result,
            true,
            null,
            ctx.lineResolver(),
            "sha",
            ctx.previousFindingsList(),
            read));
    var captor = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(comments)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), captor.capture());
    return new Summaries(captor.getValue().body(), builder.checkSummary(result, read));
  }

  /** What one round with nothing new left on each surface that speaks of a finding's thread. */
  private record ThreadSurfaces(
      String summary, String summaryWithAgentSteps, String checkRun, String reviewBody) {

    List<String> all() {
      return List.of(summary, summaryWithAgentSteps, checkRun, reviewBody);
    }
  }

  private static final String RESOLVED_COMMAND = " resolved `" + FILE + ":";

  /** The Agent next steps line that says how to clear a finding when it lists none to clear. */
  private static final String GENERIC_CLEARING_HINT = "- To clear a finding:";

  /** The line of the block's fixed reference on the same command, which is always there. */
  private static final String CHEATSHEET_RESOLVED =
      " resolved <path>:<line> — <title>` — mark a finding settled when it has no inline thread";

  /**
   * Every surface of a round with nothing new over {@code roundOne}, all its findings reported
   * unresolved, on a pull request whose inline comments were read as {@code read}: the summary
   * comment without and with the Agent next steps block, the check-run summary and the review body.
   * The deployment posts no inline comment (a cap of 0).
   */
  private ThreadSurfaces surfacesOver(ReviewResponse roundOne, InlineComments read) {
    var statuses = new String[roundOne.findings().size()];
    Arrays.fill(statuses, "unresolved");
    var plain = nothingNewOver(roundOne, read, statuses);
    var ctx = context(List.of(roundOne), List.of(), false, true, read.comments(), PATCH);
    var result = builder.build(ctx, response(raisedOverRoundOne, statuses), CI_CLEAR, plan);

    var config = configWithWriteBudget();
    when(config.review().maxReviewComments()).thenReturn(0);
    var agentSteps = mock(ThrillhouseConfig.AgentNextStepsConfig.class);
    when(agentSteps.enabled()).thenReturn(true);
    when(config.review().agentNextSteps()).thenReturn(agentSteps);
    var comments = mock(GitHubCommentClient.class);
    var reviews = mock(GitHubReviewClient.class);
    var posting =
        new ReviewPublisher(
            reviews,
            comments,
            mock(ReviewThreadService.class),
            mock(SuggestionFormatter.class),
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            config,
            BOT,
            new PendingReviewGuard(),
            new StrandedThreads(reviews, BOT, new WithdrawalTiming()));
    posting.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth",
            "o",
            "r",
            1,
            result,
            true,
            null,
            ctx.lineResolver(),
            "sha",
            ctx.previousFindingsList(),
            read));
    var summary = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(comments)
        .createComment(anyString(), anyString(), eq("o"), eq("r"), eq(1), summary.capture());
    posting.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha")
            .result(result)
            .lineResolver(ctx.lineResolver())
            .previousFindings(ctx.previousFindingsList())
            .basis(finding -> "")
            .inlineComments(read)
            .build());
    var body = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviews).createReview(anyString(), anyString(), eq("o"), eq("r"), eq(1), body.capture());
    return new ThreadSurfaces(
        plain.comment(), summary.getValue().body(), plain.checkRun(), body.getValue().body());
  }

  /**
   * One rule on every surface, for a finding rated for a thread and carried into a round with
   * nothing new. Its thread found: every surface links or counts it and none says how to clear an
   * item without one. Not found in a complete read: the body says it has none, the manifest says
   * {@code false}, and every surface says how to clear it, once. Not known, the read having failed
   * or stopped at its limit: no surface says the finding has no thread, the manifest marks the
   * entry, and every surface still says how to clear an item that has none, since that sentence is
   * conditional and nothing else on the pull request would say it.
   */
  @Test
  void everySurfaceGivesOneAnswerForAThreadFoundNotFoundAndNotKnown() {
    var roundOne = ReviewResponse.builder().findings(List.of(HIGH)).build();
    var atTheLimit = new ArrayList<GitHubReviewClient.PullRequestComment>();
    for (long id = 1; id <= ReviewContextLoader.MAX_INLINE_COMMENTS; id++) {
      atTheLimit.add(maintainerReply(5_000 + id, 4_000L, "a reply on another thread"));
    }

    var found =
        surfacesOver(roundOne, new InlineComments(List.of(rootComment(101L, HIGH, 1)), true));
    for (var surface : found.all()) {
      assertEquals(0, occurrences(surface, CLEARING), surface);
      assertFalse(surface.contains(OpenFindingNames.NO_THREAD_MARK), surface);
      assertFalse(surface.contains(OpenFindingNames.THREADS_UNREAD_MARK), surface);
    }
    assertTrue(found.summary().contains("\"thread\":true"), found.summary());
    assertTrue(found.reviewBody().contains("#discussion_r101"), found.reviewBody());
    assertFalse(
        found.summaryWithAgentSteps().contains(RESOLVED_COMMAND), found.summaryWithAgentSteps());
    assertFalse(
        found.summaryWithAgentSteps().contains(GENERIC_CLEARING_HINT),
        found.summaryWithAgentSteps());
    assertTrue(
        found.summaryWithAgentSteps().contains(CHEATSHEET_RESOLVED),
        "the fixed reference lists every command, whatever is open");

    // A double-check item is no exception: with its thread found too, its list gives no sentence.
    var bothFound =
        surfacesOver(
            ReviewResponse.builder().findings(List.of(HIGH, DOUBLE_CHECK)).build(),
            new InlineComments(
                List.of(rootComment(101L, HIGH, 1), rootComment(102L, DOUBLE_CHECK, 2)), true));
    assertTrue(bothFound.summary().contains("### Things to double-check"), bothFound.summary());
    for (var surface : bothFound.all()) {
      assertEquals(0, occurrences(surface, CLEARING), surface);
    }
    assertFalse(
        bothFound.summaryWithAgentSteps().contains(GENERIC_CLEARING_HINT),
        bothFound.summaryWithAgentSteps());

    var notFound = surfacesOver(roundOne, InlineComments.NONE);
    assertTrue(
        notFound.reviewBody().contains(OpenFindingNames.NO_THREAD_MARK), notFound.reviewBody());
    assertTrue(notFound.summary().contains("\"thread\":false"), notFound.summary());
    assertFalse(notFound.summary().contains("threadRead"), notFound.summary());
    assertSaysHowToClear(notFound);

    for (var read : List.of(InlineComments.UNREAD, new InlineComments(atTheLimit, false))) {
      var notKnown = surfacesOver(roundOne, read);
      for (var surface : notKnown.all()) {
        assertFalse(surface.contains(OpenFindingNames.NO_THREAD_MARK), surface);
      }
      assertTrue(
          notKnown.reviewBody().contains(OpenFindingNames.THREADS_UNREAD_MARK),
          notKnown.reviewBody());
      assertTrue(notKnown.summary().contains("\"thread\":false,"), notKnown.summary());
      assertTrue(notKnown.summary().contains("\"threadRead\":false"), notKnown.summary());
      assertSaysHowToClear(notKnown);
    }
  }

  /** The sentence once on each surface; the Agent next steps block gives the command instead. */
  private static void assertSaysHowToClear(ThreadSurfaces surfaces) {
    assertEquals(1, occurrences(surfaces.summary(), CLEARING), surfaces.summary());
    assertEquals(1, occurrences(surfaces.checkRun(), CLEARING), surfaces.checkRun());
    assertEquals(1, occurrences(surfaces.reviewBody(), CLEARING), surfaces.reviewBody());
    assertEquals(
        1,
        occurrences(surfaces.summaryWithAgentSteps(), RESOLVED_COMMAND),
        surfaces.summaryWithAgentSteps());
  }

  /**
   * A finding this review raises and opens no thread for (the comment cap is 0) is known to have
   * none, on a round whose read of the inline comments failed too: its row in the verdict block
   * says so and its manifest entry is a plain {@code false}, while the finding carried beside it,
   * whose thread could not be looked for, is the one marked as unread.
   */
  @Test
  void aFindingThisReviewRaisedPastTheCapIsKnownToHaveNoThreadOnARoundWhoseReadFailed() {
    raisedOverRoundOne = List.of(CRITICAL);

    var seen =
        surfacesOver(
            ReviewResponse.builder().findings(List.of(DOUBLE_CHECK)).build(),
            InlineComments.UNREAD);

    assertTrue(
        seen.reviewBody().contains(CRITICAL.title() + OpenFindingNames.NO_THREAD_MARK),
        seen.reviewBody());
    assertFalse(
        seen.reviewBody().contains(OpenFindingNames.THREADS_UNREAD_MARK), seen.reviewBody());
    assertEquals(1, occurrences(seen.summary(), "\"threadRead\":false"), seen.summary());
    assertEquals(2, occurrences(seen.summary(), "\"thread\":false"), seen.summary());
  }

  /**
   * A double-check item carried beside it follows the same rule: with the read failed, its row says
   * the threads could not be read, and the summary's double-check list keeps its sentence.
   */
  @Test
  void aCarriedDoubleCheckItemWhoseThreadIsNotKnownKeepsTheClearingSentence() {
    var roundOne = ReviewResponse.builder().findings(List.of(HIGH, DOUBLE_CHECK)).build();

    var notKnown = surfacesOver(roundOne, InlineComments.UNREAD);

    assertTrue(notKnown.summary().contains("### Things to double-check"), notKnown.summary());
    assertEquals(2, occurrences(notKnown.summary(), "\"threadRead\":false"), notKnown.summary());
    assertTrue(
        notKnown.reviewBody().contains(DOUBLE_CHECK.title() + OpenFindingNames.THREADS_UNREAD_MARK),
        notKnown.reviewBody());
    assertFalse(
        notKnown.reviewBody().contains(OpenFindingNames.DOUBLE_CHECK_MARK), notKnown.reviewBody());
    assertEquals(1, occurrences(notKnown.summary(), CLEARING), notKnown.summary());
    assertEquals(1, occurrences(notKnown.checkRun(), CLEARING), notKnown.checkRun());
    assertEquals(1, occurrences(notKnown.reviewBody(), CLEARING), notKnown.reviewBody());
  }

  /**
   * A finding rated for a thread whose thread never reached the pull request (the comment cap was
   * 0, or GitHub refused it) is carried into a round with nothing new. It has no thread to reply
   * on, so the summary and the check-run summary say how to clear it, once each, and the manifest
   * says it has none. Its grade used to answer for it: rated for a thread, it counted as threaded.
   */
  @Test
  void aCarriedFindingWhoseThreadNeverLandedComesWithTheCommentThatClearsIt() {
    var instruction = OpenFindingNames.clearingInstruction(BOT);

    var seen = nothingNewOverTheHighFinding(List.of());

    assertEquals(1, occurrences(seen.comment(), instruction), seen.comment());
    assertTrue(seen.comment().contains("\"thread\":false"), seen.comment());
    assertFalse(seen.comment().contains("\"thread\":true"), seen.comment());
    assertTrue(seen.checkRun().endsWith(" " + instruction), seen.checkRun());
    assertEquals(1, occurrences(seen.checkRun(), instruction), seen.checkRun());
  }

  /** The other direction: the thread is on the pull request, so neither surface adds a word. */
  @Test
  void aCarriedFindingWhoseThreadIsOnThePullRequestGetsNoClearingInstruction() {
    var instruction = OpenFindingNames.clearingInstruction(BOT);

    var seen = nothingNewOverTheHighFinding(List.of(rootComment(101L, HIGH, 1)));

    assertEquals(0, occurrences(seen.comment(), instruction), seen.comment());
    assertTrue(seen.comment().contains("\"thread\":true"), seen.comment());
    assertFalse(seen.comment().contains("\"thread\":false"), seen.comment());
    assertEquals(0, occurrences(seen.checkRun(), instruction), seen.checkRun());
  }

  /** The instruction comes before the lists it serves, where a length cut cannot reach it. */
  @Test
  void theInstructionStandsAboveTheListsOfABodyThatCouldBeCut() {
    publishFirstRound();
    var round =
        ReviewResponse.builder()
            .findings(List.of(NEW_IN_ROUND_TWO))
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
    var result = builder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);

    var body = postedReviewBody(result, FollowUpDeltaSummary.DELTA_HEADING + "\n\n- d", List.of());

    var at = body.indexOf("To clear an item that has no review thread");
    assertTrue(at >= 0 && at < body.indexOf("not posted inline"), body);
    assertTrue(at < body.indexOf(OpenFindingNames.REVIEW_BODY_LEAD_IN), body);
    assertFalse(body.contains("For one with no thread"), body);
  }

  /** A body an earlier version posted still reads as the bot's own on a later round (#455). */
  @Test
  void aBodyWithTheEarlierWordingOfTheUnresolvedSentenceIsStillTheBotsOwn() {
    var earlier =
        "No new issues in this revision, but 2 previous finding(s) remain unresolved — fix them, or"
            + " reply on their review thread with why they are deferred. A finding listed only"
            + " under \"Things to double-check\" has no thread: clear it by commenting"
            + " `@thrillhousebot resolved <path>:<line> — <the finding's title>` on this PR, with"
            + " the path and line the summary prints for it.";

    assertTrue(ReviewResult.isUnresolvedPreviousMessage(earlier));
    assertEquals("", priorContextFrom(earlier));
    assertEquals("", priorContextFrom(ReadBackMarkers.STATUS + "\n" + earlier));
    assertTrue(ReviewResult.isUnresolvedPreviousMessage(ReviewResult.unresolvedPreviousMessage(2)));
  }

  /** The other direction: nothing is added when every listed finding has a thread. */
  @Test
  void aWithFindingsReviewWhoseOpenFindingsAllHaveThreadsAddsNoInstruction() {
    var twoThreaded = ReviewResponse.builder().findings(List.of(CRITICAL, HIGH)).build();
    publishFirstRound(twoThreaded);
    var threads = List.of(rootComment(101L, CRITICAL, 1), rootComment(102L, HIGH, 2));
    var round =
        ReviewResponse.builder()
            .findings(List.of(NEW_IN_ROUND_TWO))
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
    var result =
        builder.build(followUp(List.of(twoThreaded), threads, PATCH), round, CI_CLEAR, plan);
    var delta = FollowUpDeltaSummary.DELTA_HEADING + "\n\n- **Previous findings still open:** 2";

    var body = postedReviewBody(threadingPublisher(), result, delta, threads);

    assertTrue(body.contains(OpenFindingNames.REVIEW_BODY_LEAD_IN + "2 "), body);
    assertFalse(body.contains(" resolved <path>"), body);
  }

  /** A review with nothing new already gives the instruction in its opening sentence: once. */
  @Test
  void guardAReviewWithNothingNewGivesTheClearingInstructionOnlyOnce() {
    publishFirstRound();
    var round =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
    var result = builder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);

    var body = postedReviewBody(result, "", List.of());

    assertTrue(body.contains(OpenFindingNames.DOUBLE_CHECK_MARK), body);
    assertEquals(1, occurrences(body, " resolved <path>:<line>"), body);
  }

  /** A first review that threads nothing lists its items in the body, which have no thread. */
  @Test
  void aReviewBodyListingThisRoundsItemsWithNoThreadSaysHowToClearThem() {
    var onlyDoubleCheck = ReviewResponse.builder().findings(List.of(DOUBLE_CHECK)).build();
    var result =
        builder.build(context(List.of(), List.of(), true, false), onlyDoubleCheck, CI_CLEAR, plan);

    var body = postedReviewBody(result, "", List.of());

    assertTrue(body.contains("1 lower-confidence item(s)"), body);
    assertEquals(1, occurrences(body, CLEARING), body);
  }

  /** The summary's own list of the items with no thread says how to clear one. */
  @Test
  void theSummarysDoubleCheckListSaysHowToClearAnItem() {
    var summary = publishFirstRound();
    var clean = new PrSummaryGenerator(false).generate(1, 4, 0, List.of(), null, noFindings());

    var doubleCheck = section(summary, "### Things to double-check");
    assertTrue(doubleCheck.contains(DOUBLE_CHECK.title()), summary);
    assertEquals(1, occurrences(doubleCheck, CLEARING), summary);
    assertEquals(1, occurrences(summary, CLEARING), summary);
    assertFalse(clean.contains(" resolved <path>"), clean);
  }

  private static ReviewResult noFindings() {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
        .firstReview(true)
        .build();
  }

  /** The same on the path where the round's new finding opens no thread and the body lists it. */
  @Test
  void aReviewThatThreadsNothingStillListsTheStillOpenFindingsUnderItsDelta() {
    publishFirstRound();
    var speculative =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file(FILE)
            .line(40)
            .title("Unused value may hide a missing assignment")
            .description("The empty string may have been meant to hold the input.")
            .suggestionOld("String unused = \"\";")
            .build();
    var round =
        ReviewResponse.builder()
            .findings(List.of(speculative))
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
            .build();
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
        ReviewResponse.builder()
            .findings(List.of(NEW_IN_ROUND_TWO))
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
            .build();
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
            ReviewResponse.builder().previousFindingsStatus(unresolved).build(),
            CI_CLEAR,
            plan);
    var quietBody = reworded(postedReviewBody(quiet, "", List.of()));
    var busy =
        builder.build(
            followUp(List.of(ROUND_ONE), List.of()),
            ReviewResponse.builder()
                .findings(List.of(NEW_IN_ROUND_TWO))
                .previousFindingsStatus(unresolved)
                .build(),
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
    return new FollowUpAnalyzer(TestMappers.strict())
        .buildPreviousFindingsContext(
            List.of(
                GitHubReviewClient.ReviewResponse.builder(1L)
                    .body(body)
                    .state("COMMENTED")
                    .commitId("sha")
                    .user(BOT_USER)
                    .build()),
            BOT);
  }

  /** A publisher whose comment cap lets a round's new finding open a thread. */
  private ReviewPublisher threadingPublisher() {
    var config = configWithWriteBudget();
    when(config.review().maxReviewComments()).thenReturn(10);
    return new ReviewPublisher(
        reviewClient,
        commentClient,
        mock(ReviewThreadService.class),
        mock(SuggestionFormatter.class),
        mock(FollowUpAnalyzer.class),
        mock(PrLabeler.class),
        config,
        BOT,
        new PendingReviewGuard(),
        new StrandedThreads(reviewClient, BOT, new WithdrawalTiming()));
  }

  private String postedReviewBody(
      ReviewResult result,
      String delta,
      List<GitHubReviewClient.PullRequestComment> inlineComments) {
    return postedReviewBody(publisher, result, delta, inlineComments);
  }

  private String postedReviewBody(
      ReviewPublisher publisher,
      ReviewResult result,
      String delta,
      List<GitHubReviewClient.PullRequestComment> inlineComments) {
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha")
            .result(result)
            .lineResolver(new DiffLineResolver(Map.of(FILE, PATCH)))
            .followUpDeltaSection(delta)
            .basis(finding -> "")
            .inlineComments(new InlineComments(inlineComments, true))
            .build());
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
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file(FILE)
            .line(20)
            .title("Integer overflow on order total")
            .description(
                "Multiplying two ints wraps, and the test 'order total survives a large cart' fails on"
                    + " this commit.")
            .suggestionOld("int total = count * price;")
            .suggestionNew("long total = (long) count * price;")
            .build();
    var summary =
        ReviewResponse.Summary.builder()
            .overallAssessment("Request changes.")
            .prPurpose(
                "Adds order totals. CI on this commit fails the check 'test' (failing test 'order"
                    + " total survives a large cart'), which no finding among the three verified above"
                    + " explains.")
            .build();
    var round =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
            .summary(summary)
            .build();

    var result =
        builder.build(
            followUp(List.of(ReviewResponse.builder().findings(List.of(cited)).build()), List.of()),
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
            "Adds order totals. CI on this commit fails the check `test` (failing test `order"
                + " total survives a large cart`), which the finding \"Integer overflow on order"
                + " total\" explains."),
        purpose);
    assertFalse(purpose.contains("no finding"), purpose);
  }

  @Test
  void aFindingResolvedInRoundTwoLeavesTheSummaryAndANewOneJoinsIt() {
    var first = publishFirstRound();

    var round =
        ReviewResponse.builder()
            .findings(List.of(NEW_IN_ROUND_TWO))
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(
                        1, "resolved", "now a prepared statement"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still there")))
            .build();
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
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();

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
        IssueComments.of(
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
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();

    var result =
        nudgingBuilder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_FAILING, plan);
    var summary = publishFollowUp(result, first);
    var body = postedReviewBody(result);
    var checkSummary = CheckSummaries.of(result);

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
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "resolved", "prepared statement"),
                    new ReviewResponse.PreviousFindingStatus(2, "resolved", "widened to long"),
                    new ReviewResponse.PreviousFindingStatus(3, "resolved", "null-guarded")))
            .build();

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
    assertFalse(CheckSummaries.of(held).contains("remain unresolved"), CheckSummaries.of(held));

    var approved =
        nudgingBuilder.build(followUp(List.of(ROUND_ONE), List.of()), round, CI_CLEAR, plan);
    assertEquals(ReviewState.APPROVE, approved.reviewState());
    var approvedSummary = publishFollowUp(approved, heldSummary);
    assertTrue(approvedSummary.contains(PrSummaryGenerator.ZERO_ISSUES_MESSAGE), approvedSummary);
    assertTrue(approvedSummary.contains(LargePrNudge.NUDGE_HEADING), approvedSummary);
    assertEquals(PrSummaryGenerator.ZERO_ISSUES_MESSAGE, CheckSummaries.of(approved));
  }

  // #934: the carried set is the still-open set by identity.

  // #947 / #948: a round older than the effective previous one. Once round two raises anything,
  // round one's findings have no id this round's model reports on; only the backstop keeps them.

  private static final ReviewResponse.Finding RACE =
      ReviewResponse.Finding.builder()
          .risk("high")
          .confidence("high")
          .file(FILE)
          .line(11)
          .title("Concurrent requests race on the shared order total")
          .description(
              "Every request thread writes the shared total with no synchronization, so concurrent"
                  + " requests corrupt it.")
          .suggestionOld("int total = count * price;")
          .suggestionNew("guard the update with a lock")
          .build();

  private static final ReviewResponse.Finding LOW_NOTE =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("high")
          .file(FILE)
          .line(13)
          .title("Placeholder string has no explaining comment")
          .description("The empty placeholder is not explained.")
          .suggestionOld("String unused = \"\";")
          .build();

  /** Round one: CRITICAL (1), HIGH (2), a double-check item (3) and a concurrency HIGH (4). */
  private static final ReviewResponse ROUND_ONE_WITH_RACE =
      ReviewResponse.builder().findings(List.of(CRITICAL, HIGH, DOUBLE_CHECK, RACE)).build();

  /** Round two raised one finding and reported every round-one finding still open. */
  private static final ReviewResponse ROUND_TWO_RAISED_ONE =
      ReviewResponse.builder()
          .findings(List.of(NEW_IN_ROUND_TWO))
          .previousFindingsStatus(
              List.of(
                  new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                  new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"),
                  new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still there"),
                  new ReviewResponse.PreviousFindingStatus(4, "unresolved", "still there")))
          .build();

  /** Round three: one LOW finding, and round two's finding reported still open. */
  private static final ReviewResponse ROUND_THREE =
      ReviewResponse.builder()
          .findings(List.of(LOW_NOTE))
          .previousFindingsStatus(
              List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
          .build();

  private static final String WRONG_DECLINE =
      "Declining: this cannot run concurrently. Requests are handled one at a time, so there is"
          + " no race here.";

  /** The bot's root comment for round one's finding {@code id}, as it posts one. */
  private static GitHubReviewClient.PullRequestComment rootComment(
      long commentId, ReviewResponse.Finding finding, int id) {
    return GitHubReviewClient.PullRequestComment.builder(commentId)
        .path(finding.file())
        .body(
            "**🟠 "
                + finding.risk().toUpperCase(java.util.Locale.ROOT)
                + " — "
                + finding.title()
                + "**\n\n"
                + finding.description()
                + "\n\n"
                + SuggestionFormatter.findingMarker(id))
        .user(BOT_USER)
        .build();
  }

  private static GitHubReviewClient.PullRequestComment maintainerReply(
      long commentId, long rootId, String body) {
    return GitHubReviewClient.PullRequestComment.builder(commentId)
        .inReplyToId(rootId)
        .path(FILE)
        .body(body)
        .user(new GitHubReviewClient.ReviewResponse.User("maintainer"))
        .authorAssociation("OWNER")
        .build();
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
        ReviewResponse.builder()
            .findings(List.of(LOW_NOTE))
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(
                        4, "unresolved", "the decline is wrong")))
            .build();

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
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void anEarlierRoundDeclineThatStandsIsCountedJustifiedInTheRoundThatRecordsIt(boolean open) {
    var first = publishFirstRound(ROUND_ONE_WITH_RACE);
    var threads =
        List.of(
            rootComment(102L, HIGH, 2),
            maintainerReply(
                202L,
                102L,
                "Declining: the storefront caps a cart at 100 items, so this product stays far"
                    + " below the int range."));

    var result =
        builder.build(
            followUp(List.of(ROUND_TWO_RAISED_ONE, ROUND_ONE_WITH_RACE), threads, PATCH).toBuilder()
                .openBefore(open ? Set.of(FollowUpRounds.key(HIGH)) : Set.of())
                .build(),
            ROUND_THREE,
            CI_CLEAR,
            plan);
    var edited = publishFollowUp(result, first);

    assertEquals(4, result.unresolvedPreviousCount());
    assertEquals(1, statusCount(result, "justified"));
    assertOpenCount(edited, 4);
    // #1410: recorded by an earlier round, it is no close of this one and is not counted again.
    assertTrue(edited.contains("| 💬 Justified | " + (open ? 1 : 0) + " |"), edited);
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
    var roundOne = ReviewResponse.builder().findings(List.of(RACE)).build();
    var roundTwo =
        ReviewResponse.builder()
            .findings(List.of(NEW_IN_ROUND_TWO))
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
            .build();
    var roundThree =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "removed")))
            .build();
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
      ReviewResponse.builder()
          .previousFindingsStatus(
              List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
          .build();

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
          new PendingReviewGuard(),
          new StrandedThreads(reviewClient, BOT, new WithdrawalTiming()));

  private static final ReviewOrchestrator.ReviewRequest REQUEST =
      ReviewOrchestrator.ReviewRequest.builder("o", "r", 1)
          .commitSha("sha")
          .prTitle("t")
          .prDescription("")
          .baseSha("base")
          .defaultBranch("main")
          .installationId(9L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .build();

  /** Runs the post-review thread resolution for {@code result} over {@code threads}. */
  private void resolveThreads(
      ReviewResult result, List<GitHubReviewClient.PullRequestComment> threads) {
    resolvingPublisher.resolveAddressedThreads(
        "auth",
        REQUEST,
        new AddressedThreads.Closes(
            NEW_ROUND_TWO_ONLY,
            new InlineComments(threads, true),
            result.previousStatuses(),
            List.of(),
            Set.of()));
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
    var named = ClosedFindingNames.reviewBodySection(third, NEW_ROUND_TWO_ONLY, BOT);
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
    assertFalse(
        publisher.publishSummary(SummaryRequests.of("auth", "o", "r", 1, third, false)).standsIn());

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
    assertTrue(ClosedFindingNames.reviewBodySection(fourth, NEW_ROUND_TWO_ONLY, BOT).isEmpty());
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
        IssueComments.of(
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
        IssueComments.of(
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
        ClosedFindingNames.reviewBodySection(result, NEW_ROUND_TWO_ONLY, BOT)
            .contains(HIGH.title()));

    var storedThird = QUIET_ROUND_THREE.withClosedEarlierRound(result.earlierRoundCloses());
    var fourth =
        builder.build(
            followUp(
                List.of(storedThird, ROUND_TWO_RAISED_ONE, ROUND_ONE_WITH_RACE), List.of(clear)),
            QUIET_ROUND_THREE,
            CI_CLEAR,
            plan);
    assertEquals(0, fourth.resolvedPreviousCount());
    assertTrue(ClosedFindingNames.reviewBodySection(fourth, NEW_ROUND_TWO_ONLY, BOT).isEmpty());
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
    assertEquals("failure", result.checkRunConclusion());
  }

  // #951: a "Things to double-check" item raised again. Round one's DOUBLE_CHECK has no thread;
  // round two raised a new finding, so in round three round one's findings are the backstop's.

  /** DOUBLE_CHECK raised again, confident and higher-rated: it now posts inline. */
  private static final ReviewResponse.Finding PROMOTED =
      ReviewResponse.Finding.builder()
          .risk("high")
          .confidence("high")
          .file(FILE)
          .line(30)
          .title("Null user dereferenced before logging")
          .description(
              "The logger dereferences a user that may be absent on anonymous requests, so every"
                  + " anonymous request throws.")
          .suggestionOld("log(user.name());")
          .build();

  /** DOUBLE_CHECK reworded, still low confidence at the same rating: a second bullet. */
  private static final ReviewResponse.Finding RESTATED_BULLET =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("low")
          .file(FILE)
          .line(30)
          .title("Possible null user dereference before logging")
          .description("The logger dereferences a user that may be absent on anonymous requests.")
          .suggestionOld("log(user.name());")
          .build();

  private static final ReviewResponse ROUND_TWO_OVER_ROUND_ONE =
      allUnresolved(List.of(NEW_IN_ROUND_TWO), 3);

  /** Round three's response as the pipeline's guard leaves it, before the verdict. */
  private ReviewResponse guarded(ReviewResponse raw, List<ReviewResponse> priors) {
    return OpenThreadGuard.withoutOpenThreadDuplicates(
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
        ReviewResponse.builder()
            .findings(List.of(PROMOTED))
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
            .build();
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
            ReviewResponse.builder()
                .previousFindingsStatus(
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
                .build(),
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
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file(FILE)
            .line(30)
            .title("dedupeById is O(n^2) over a feed of 200,000 episodes")
            .description("Each episode is compared with every earlier one.")
            .suggestionOld("log(user.name());")
            .build();
    var inline =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file(FILE)
            .line(28)
            .title("dedupeById is O(n^2) over a feed of up to 200,000 episodes")
            .description(
                "Each episode is compared with every earlier one, so a full feed takes minutes.")
            .suggestionOld("log(user.name());")
            .build();
    var roundOne = ReviewResponse.builder().findings(List.of(CRITICAL, HIGH, item)).build();
    var priors = List.of(allUnresolved(List.of(NEW_IN_ROUND_TWO), 3), roundOne);
    var first = publishFirstRound(roundOne);

    var result =
        builder.build(
            followUp(priors, List.of()),
            ReviewResponse.builder()
                .findings(List.of(inline, LOW_NOTE))
                .previousFindingsStatus(
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
                .build(),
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
    var checkSummary = CheckSummaries.of(result);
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
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file(FILE)
            .line(38)
            .title("Quote-doubling SQL escaping is dialect-sensitive for untrusted zone values")
            .description(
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
                    + " sensor ids, a length-only check that is not the escaping mechanism.")
            .suggestionOld(query)
            .build();
    var inline =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("low")
            .file(FILE)
            .line(38)
            .title("history_for interpolates sensor_id unescaped into SQL, unlike record()")
            .description(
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
                    + " module knows how to avoid.")
            .suggestionOld(query)
            .build();
    var roundOne = ReviewResponse.builder().findings(List.of(CRITICAL, HIGH, item)).build();
    var priors = List.of(allUnresolved(List.of(NEW_IN_ROUND_TWO), 3), roundOne);
    var first = publishFirstRound(roundOne);

    var result =
        builder.build(
            followUp(priors, List.of()),
            ReviewResponse.builder()
                .findings(List.of(inline, LOW_NOTE))
                .previousFindingsStatus(
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
                .build(),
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
    var checkSummary = CheckSummaries.of(result);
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
            ReviewResponse.builder()
                .findings(List.of(RESTATED_BULLET))
                .previousFindingsStatus(
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
                .build(),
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
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file(FILE)
            .line(30)
            .title(DOUBLE_CHECK.title())
            .description(DOUBLE_CHECK.description())
            .suggestionOld(DOUBLE_CHECK.suggestionOld())
            .build();
    var roundOne = ReviewResponse.builder().findings(List.of(CRITICAL, HIGH, lowBullet)).build();
    var priors = List.of(allUnresolved(List.of(NEW_IN_ROUND_TWO), 3), roundOne);
    var roundThree =
        guarded(
            ReviewResponse.builder()
                .findings(List.of(RESTATED_BULLET))
                .previousFindingsStatus(
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
                .build(),
            priors);
    assertEquals(List.of(RESTATED_BULLET), roundThree.findings());

    var result = builder.build(followUp(priors, List.of()), roundThree, CI_CLEAR, plan);

    assertEquals(4, result.unresolvedPreviousCount());
    assertFalse(result.openPreviousFindings().stream().anyMatch(f -> f.risk() == RiskLevel.LOW));
    assertEquals(1, result.doubleCheckFindings().size());
  }

  /**
   * #1831, ThrillhouseBot-test#297: the round's only finding is a double-check item that replaces
   * an earlier one, and it gets no thread. It is still open since an earlier review, so the check
   * run counts it as not new, and the review body that lists it keeps the delta section, which says
   * the same and names it, and the list of the findings still open.
   */
  @Test
  void aReplacementWithNoThreadKeepsTheDeltaAndTheOpenListAndIsNotNew() {
    var lowBullet =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file(FILE)
            .line(30)
            .title(DOUBLE_CHECK.title())
            .description(DOUBLE_CHECK.description())
            .suggestionOld(DOUBLE_CHECK.suggestionOld())
            .build();
    var roundOne = ReviewResponse.builder().findings(List.of(CRITICAL, HIGH, lowBullet)).build();
    var priors = List.of(allUnresolved(List.of(NEW_IN_ROUND_TWO), 3), roundOne);
    var roundThree =
        guarded(
            ReviewResponse.builder()
                .findings(List.of(RESTATED_BULLET))
                .previousFindingsStatus(
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
                .build(),
            priors);
    var result = builder.build(followUp(priors, List.of()), roundThree, CI_CLEAR, plan);
    assertEquals(1, result.findings().size());
    assertFalse(result.findings().get(0).postsInline());
    assertTrue(
        result.previousStatuses().stream()
            .anyMatch(s -> FollowUpAnalyzer.REPLACED_NOTE.equals(s.note())),
        result.previousStatuses().toString());
    assertEquals(0, FollowUpDeltaSummary.newFindingCount(result));
    var checkSummary = CheckSummaries.of(result);
    assertTrue(checkSummary.startsWith("4 open findings: 0 new"), checkSummary);

    var delta =
        FollowUpDeltaSummary.render(result, List.of(NEW_IN_ROUND_TWO), Finding::postsInline)
            .orElse("");

    assertTrue(delta.contains("- **New findings this round:** 0\n"), delta);
    assertTrue(delta.contains("- **Previous findings still open:** 4\n"), delta);
    assertTrue(
        delta.contains("- **Earlier double-check items raised again with no thread:** 1\n"), delta);
    assertTrue(delta.contains(RESTATED_BULLET.title()), delta);
    var lines = delta.lines().toList();
    assertEquals(
        lines.indexOf(ReadBackMarkers.PREVIOUS_END),
        FollowUpDeltaSummary.endOfSection(lines, lines.indexOf(FollowUpDeltaSummary.DELTA_HEADING)),
        "the section is read back to its last count");
    var body = postedReviewBody(result, delta, List.of());
    assertTrue(body.contains(FollowUpDeltaSummary.DELTA_HEADING), body);
    assertTrue(body.contains(OpenFindingNames.REVIEW_BODY_LEAD_IN + "4 previous finding(s)"), body);
    // A later round reads the item back once, from the listing, not again from the delta.
    var context = priorContextFrom(body);
    assertEquals(1, occurrences(context, RESTATED_BULLET.title()), context);
  }

  // #961: ThrillhouseBot-test#176. Round one listed three double-check items; round two raised a
  // MEDIUM about another key on the next table row and the schema item's defect inline.

  private static final ReviewResponse.Finding FREE_DAYS =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("low")
          .file(DefectIdentityTest.DOC)
          .line(10)
          .title("FREE_DAYS default left blank though the code defaults to 5")
          .description(
              "The table renders \"FREE_DAYS | Days a container may stay before demurrage starts | |\""
                  + " with an empty default cell, but the definition in Config.scala applies a default.")
          .build();

  private static final ReviewResponse ROUND_ONE_176 =
      ReviewResponse.builder()
          .findings(List.of(DefectIdentityTest.POLL_INTERVAL, FREE_DAYS, DefectIdentityTest.SCHEMA))
          .build();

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
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file(DefectIdentityTest.DOC)
            .line(8)
            .title(DefectIdentityTest.TRACKED_PORTS.title())
            .description(DefectIdentityTest.TRACKED_PORTS.description())
            .build();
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
    return ReviewResponse.builder().findings(raised).previousFindingsStatus(statuses).build();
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
            ReviewResponse.builder().build(),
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
    var roundOne = ReviewResponse.builder().findings(List.of(NULL_BODY_LOW)).build();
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
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("high")
              .file(FILE)
              .line(100 + i)
              .title("Fresh high finding " + i)
              .description("A distinct defect raised this round, number " + i + ".")
              .build());
    }
    fresh.add(
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file(FILE)
            .line(200)
            .title("Fresh medium finding")
            .description("A medium one.")
            .build());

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
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "said again"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still there"),
                    new ReviewResponse.PreviousFindingStatus(9, "unresolved", "no such finding")))
            .build();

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
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file(FILE)
            .line(HIGH.line())
            .title(HIGH.title())
            .description("Reworded, same defect.")
            .suggestionOld(HIGH.suggestionOld())
            .build();
    var driftedReRaise =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file(FILE)
            .line(CRITICAL.line() + 1)
            .title("Query built by concatenating request input")
            .description("Request input is concatenated into the SQL string.")
            .suggestionOld(CRITICAL.suggestionOld())
            .build();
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
    assertTrue(
        publisher
            .publishSummary(SummaryRequests.of("auth", "o", "r", 1, result, false))
            .standsIn());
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
    var existing = IssueComments.of(55L, current, BOT_USER);
    when(commentClient.listComments(anyString(), anyString(), eq("o"), eq("r"), eq(1)))
        .thenReturn(List.of(existing));
    publisher.publishSummary(SummaryRequests.of("auth", "o", "r", 1, result, false));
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
        (path, patch) ->
            files.add(
                FileDiff.builder(path)
                    .status("modified")
                    .additions(4)
                    .changes(4)
                    .patch(patch)
                    .build()));
    return ReviewContextLoader.ReviewContext.builder(
            files, () -> new DiffLineResolver(roundPatches))
        .diff(reviewedDiff)
        .priorAiResponseJsons(jsons)
        .priorAiResponses(priorRounds)
        .firstVisibleReview(firstReview)
        .hasContext(hasContext)
        .previousAiResponseJson(jsons.isEmpty() ? null : jsons.get(0))
        .inlineComments(threads)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .conversationComments(Conversations.timed(conversation))
        .priorRoundStarts(Conversations.starts())
        .build()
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
        ReviewResponse.Finding.builder()
            .risk(CRITICAL.risk())
            .confidence(CRITICAL.confidence())
            .file(FILE)
            .line(11)
            .title(CRITICAL.title())
            .description(CRITICAL.description())
            .suggestionOld(CRITICAL.suggestionOld())
            .suggestionNew(CRITICAL.suggestionNew())
            .build();
    var roundOne = ReviewResponse.builder().findings(List.of(CRITICAL, HIGH)).build();
    var roundTwo =
        ReviewResponse.builder()
            .findings(List.of(drifted))
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
    var roundThree = ReviewResponse.builder().findings(List.of(NEW_IN_ROUND_TWO)).build();
    patches = CRITICAL_FIXED;
    var priors = List.of(roundThree, roundTwo, roundOne);
    var quiet =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
            .build();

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
    assertTrue(
        ClosedFindingNames.reviewBodySection(fifth, List.of(NEW_IN_ROUND_TWO), BOT).isEmpty());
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
        ReviewResponse.Finding.builder()
            .risk(CRITICAL.risk())
            .confidence(CRITICAL.confidence())
            .file(FILE)
            .line(11)
            .title(CRITICAL.title())
            .description(CRITICAL.description())
            .suggestionOld(CRITICAL.suggestionOld())
            .suggestionNew(CRITICAL.suggestionNew())
            .build();
    var roundOne = ReviewResponse.builder().findings(List.of(CRITICAL)).build();
    var roundTwo = ReviewResponse.builder().findings(List.of(drifted, HIGH)).build();
    patches = CRITICAL_FIXED;
    var round =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();

    var result =
        builder.build(followUp(List.of(roundTwo, roundOne), List.of()), round, CI_CLEAR, plan);

    assertEquals(2, result.resolvedPreviousCount() + result.supersededPreviousCount());
    assertEquals(List.of(CRITICAL), result.earlierRoundCloses());
    assertEquals(List.of(CRITICAL), result.earlierRoundClosedMembers());
    var named = ClosedFindingNames.reviewBodySection(result, List.of(drifted, HIGH), BOT);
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
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file(store)
            .line(38)
            .title("SQL injection: HTTP-supplied holder is concatenated into the SQL string")
            .description("d")
            .suggestionOld("var sql = \"WHERE holder = '\" + holder + \"'\";")
            .build();
    var passback =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file(doc)
            .line(9)
            .title("LIFTPASS_PASSBACK_WINDOW table row states no unit")
            .description("d")
            .suggestionOld("| `LIFTPASS_PASSBACK_WINDOW` | Passback window. | 120 |")
            .build();
    var gateUrlItem =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file(doc)
            .line(10)
            .title("LIFTPASS_GATE_API_URL table row shows no default although one exists")
            .description("d")
            .suggestionOld("| `LIFTPASS_GATE_API_URL` | Base URL of the gate controller API. | |")
            .build();
    var earlier =
        ReviewResponse.builder().findings(List.of(injection, passback, gateUrlItem)).build();
    var gateUrlThread =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file(doc)
            .line(10)
            .title("LIFTPASS_GATE_API_URL documentation row shows no default")
            .description("d")
            .suggestionOld("| `LIFTPASS_GATE_API_URL` | Base URL of the gate controller API. | |")
            .build();
    var likeMatch =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("medium")
            .file(store)
            .line(39)
            .title(
                "FindByHolder matches zones as a LIKE substring, returning passes for the wrong zone")
            .description("d")
            .suggestionOld("sql += \" AND zones LIKE '%\" + zone + \"%'\";")
            .build();
    var round =
        ReviewResponse.builder()
            .findings(List.of(likeMatch, gateUrlThread))
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "unresolved", "n"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "n"),
                    new ReviewResponse.PreviousFindingStatus(3, "unresolved", "n")))
            .build();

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
        CheckSummaries.of(result)
            .startsWith(
                "4 open findings: 1 new (0 critical, 0 high, 1 medium, 0 low), 3 still open"),
        CheckSummaries.of(result));
  }

  // The open set against the pull request's threads: every thread still open is listed once,
  // whatever another round's finding reads like; an entry is what is listed, counted and closed;
  // and nothing leaves the set without a status.

  /** NULL_BODY_LOW raised again in other words, at the rating a test gives it. */
  private static ReviewResponse.Finding nullBodyAgain(String risk, String confidence) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file(SERVER)
        .line(32)
        .title("Missing null check on req.body crashes the server")
        .description(NULL_BODY_LOW.description())
        .suggestionOld(NULL_BODY_LOW.suggestionOld())
        .build();
  }

  private static ReviewResponse.Finding nullBodyAgain(String risk) {
    return nullBodyAgain(risk, "high");
  }

  private static final ReviewResponse QUIET = ReviewResponse.builder().build();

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
              : context(priors, carries.conversation(), false, true, carries.threads(), "")
                  .toBuilder()
                  .openBefore(OpenSetInvariants.openSet(results.getLast(), mode).keySet())
                  .build();
      var previous = ctx.previousFindingsList();
      var reported = guardedRound(raised.get(round), previous.size(), priors, ctx);
      var result = verdicts.build(ctx, reported, CI_CLEAR, plan);
      if (round > 0) {
        var silent = guardedRound(raised.get(round), 0, priors, ctx);
        assertEquals(
            OpenSetInvariants.openSet(verdicts.build(ctx, silent, CI_CLEAR, plan), mode),
            OpenSetInvariants.openSet(result, mode),
            at + ": the open set does not depend on what the model reported");
        OpenSetInvariants.assertRoundFollows(results.get(round - 1), result, previous, mode, at);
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
    return OpenThreadGuard.withoutOpenThreadDuplicates(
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
    var roundOne = ReviewResponse.builder().findings(List.of(NULL_BODY_LOW)).build();
    var roundTwo = allUnresolved(List.of(later), 1);
    var threads = List.of(rootComment(501L, NULL_BODY_LOW, 1), rootComment(502L, later, 1));

    var result =
        builder.build(followUp(List.of(roundTwo, roundOne), threads, ""), QUIET, CI_CLEAR, plan);

    assertEquals(List.of(later.title(), NULL_BODY_LOW.title()), openTitles(result));
    assertEquals(2, result.unresolvedPreviousCount());
    var state = PrSummaryGenerator.currentState(result, BlockingStrictness.BALANCED);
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
    var roundOne = ReviewResponse.builder().findings(List.of(NULL_BODY_LOW)).build();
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
   * same defect in other words. The thread is listed in every round, and so is the earlier copy:
   * only a double-check item is replaced, and nothing merges two stored findings after the fact, so
   * neither can leave with nothing resolved.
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
          PrSummaryGenerator.currentState(result, mode).result().findings().stream()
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
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file(SERVER)
            .line(32)
            .title(NULL_BODY_LOW.title())
            .description(NULL_BODY_LOW.description())
            .suggestionOld(NULL_BODY_LOW.suggestionOld())
            .build();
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
        GitHubReviewClient.PullRequestComment.builder(602L)
            .inReplyToId(502L)
            .path(SERVER)
            .body(reply)
            .user(new GitHubReviewClient.ReviewResponse.User("maintainer"))
            .authorAssociation("OWNER")
            .build();
    var clear =
        IssueComments.of(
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

    assertEquals(3, OpenSetInvariants.openSet(results.get(2), BlockingStrictness.BALANCED).size());
    // The reply closes the LOW thread's entry, and only that one.
    var replied = results.get(3);
    assertEquals(
        List.of(NEW_IN_ROUND_TWO.title(), NULL_BODY.title()),
        PrSummaryGenerator.currentState(replied, BlockingStrictness.BALANCED)
            .result()
            .findings()
            .stream()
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
        PrSummaryGenerator.currentState(cleared, BlockingStrictness.BALANCED)
            .result()
            .findings()
            .stream()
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
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file(FILE)
            .line(36)
            .title("Anonymous requests throw in the audit logger")
            .description(DOUBLE_CHECK.description())
            .suggestionOld(DOUBLE_CHECK.suggestionOld())
            .build();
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
        results.stream().map(result -> OpenSetInvariants.openSet(result, mode).size()).toList());
  }

  /** DOUBLE_CHECK raised again with enough confidence to post inline, rated lower than the item. */
  private static final ReviewResponse.Finding DEMOTED =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("high")
          .file(FILE)
          .line(30)
          .title(PROMOTED.title())
          .description(PROMOTED.description())
          .suggestionOld(PROMOTED.suggestionOld())
          .build();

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
      assertEquals(4, OpenSetInvariants.openSet(result, mode).size());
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
      var open =
          PrSummaryGenerator.currentState(result, BlockingStrictness.BALANCED).result().findings();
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
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("app/" + FILE)
            .line(30)
            .title(PROMOTED.title())
            .description(PROMOTED.description())
            .suggestionOld(PROMOTED.suggestionOld())
            .build();
    assertTrue(DefectIdentity.sameDefect(offDiff, DOUBLE_CHECK));
    var priors = List.of(ROUND_TWO_OVER_ROUND_ONE, ROUND_ONE);
    var round = allUnresolved(List.of(offDiff), 1);

    var result = builder.build(followUp(priors, List.of()), round, CI_CLEAR, plan);

    assertTrue(lists(result, DOUBLE_CHECK));
    assertEquals(1, FollowUpDeltaSummary.newFindingCount(result));
  }

  /** ThrillhouseBot-test#303's {@code zig/src/store.zig}, the lines of {@code saveBucket}. */
  private static final String STORE_PATCH =
      """
      @@ -22,0 +22,7 @@
      +pub fn saveBucket(allocator: std.mem.Allocator, db_path: []const u8, b: Bucket) !void {
      +    const quoted_db = try shellQuote(allocator, db_path);
      +    defer allocator.free(quoted_db);
      +    const cmd = try std.fmt.allocPrint(
      +        allocator,
      +        "sqlite3 {s} \\"INSERT INTO buckets(hive_id,start_ts) VALUES ('{s}',{d});\\"",
      +        .{ quoted_db, b.hive_id, b.start },\
      """;

  /**
   * #1630: the missing buckets table, listed under "Things to double-check" on line 22 and posted
   * as a thread on line 27 two rounds later. From the round that posts it on, the thread is the one
   * entry of that defect on every surface. Both used to be listed and counted.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void aThreadFiveLinesBelowTheItemItRestatesIsCountedOnce(BlockingStrictness mode) {
    patches = Map.of(DefectIdentityTest.STORE, STORE_PATCH, FILE, PATCH);
    var item = DefectIdentityTest.BUCKETS_ITEM;
    var raised = DefectIdentityTest.BUCKETS_THREAD;
    var thread = rootComment(4_556_536_694L, raised, 1);

    var results =
        replay(
            mode,
            List.of(List.of(item), List.of(), List.of(raised), List.of(), List.of()),
            round -> round < 3 ? Posted.of() : Posted.of(thread));

    assertTrue(lists(results.get(1), item));
    for (var result : results.subList(2, results.size())) {
      assertEquals(1, OpenSetInvariants.openSet(result, mode).size());
      assertEquals(1, result.unresolvedPreviousCount());
      assertTrue(lists(result, raised));
      assertFalse(lists(result, item));
      var summary = new PrSummaryGenerator(false).generate(1, 1, 0, List.of(), null, result);
      assertRisk(summary, 0, 0, 1, 0);
      assertTrue(section(summary, "### Key Findings").contains(raised.title()), summary);
      assertFalse(summary.contains("### Things to double-check"), summary);
      assertFalse(summary.contains(item.title()), summary);
    }
    assertEquals(0, FollowUpDeltaSummary.newFindingCount(results.get(2)));
  }

  /**
   * #1630: a thread on the refund handler says the credit note and the late fee handlers have the
   * same gap, and cites their lines. The items on those two are other defects: they stay listed
   * beside the thread, and once the thread is resolved they are what is left, so the review does
   * not approve.
   */
  @Test
  void aThreadThatOnlyComparesTheItemsPlacesLeavesThemOpenAfterItIsResolved() {
    assertItemsOutliveTheThread(
        DefectIdentityTest.REFUND, DefectIdentityTest.CREDIT_NOTE, DefectIdentityTest.LATE_FEE);
  }

  /** #1630: the same for a thread that restates the item's defect in a sentence of its own. */
  @Test
  void aThreadThatRestatesTheItemsDefectBesideItsOwnLeavesItOpenAfterItIsResolved() {
    assertItemsOutliveTheThread(DefectIdentityTest.REPLICA, DefectIdentityTest.PRIMARY);
  }

  /** Raises {@code items}, then {@code raised} as a thread, then resolves the thread. */
  private void assertItemsOutliveTheThread(
      ReviewResponse.Finding raised, ReviewResponse.Finding... items) {
    var lines = IntStream.range(30, 98).mapToObj(n -> "+    line_" + n + " = load(" + n + ")");
    patches =
        Map.of(raised.file(), "@@ -30,0 +30,68 @@\n" + lines.collect(Collectors.joining("\n")));
    var listed = ReviewResponse.builder().findings(List.of(items)).build();
    var ctx = followUp(List.of(listed), List.of());
    var posting = guardedRound(List.of(raised), items.length, List.of(listed), ctx);

    var posted = builder.build(ctx, posting, CI_CLEAR, plan);

    assertEquals(
        items.length + 1, OpenSetInvariants.openSet(posted, BlockingStrictness.BALANCED).size());
    var priors = List.of(posted.recordedResponse(posting), listed);
    var next = followUp(priors, List.of(rootComment(22L, raised, 1)), "");
    assertEquals(raised.title(), next.previousFindingsList().get(0).title());
    var fixed =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "checked now")))
            .build();

    var result = builder.build(next, fixed, CI_CLEAR, plan);

    assertEquals(
        Stream.of(items).map(ReviewResponse.Finding::title).sorted().toList(), openTitles(result));
    assertEquals(1, result.resolvedPreviousCount());
    assertEquals(ReviewState.COMMENT, result.reviewState());
  }
}
