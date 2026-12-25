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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.CommentBodyLimit;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import jakarta.ws.rs.WebApplicationException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * #1813: a round with no new finding, nothing open and CI green, held only because part of the diff
 * was not reviewed, says so in its review body in the check run's own sentence.
 */
class PartialReviewHoldTest {

  private static final BotIdentity BOT = BotIdentity.from(BotIdentity.DEFAULT_LOGINS);
  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);
  private static final List<ReviewResult.CiCheck> PENDING =
      List.of(new ReviewResult.CiCheck("build", "check-run", "pending", null));
  private static final String STATUS = ReadBackMarkers.STATUS + "\n";
  private static final String BELOW = "the findings and verdict below";
  private static final ReviewResponse.Finding CLOSED =
      FollowUpRounds.finding("medium", "high", "src/Closed.java", 12, "Closed bug", "details");
  private static final List<ReviewResult.PreviousFindingStatus> RESOLVED =
      List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "fixed"));
  private static final ReviewResult.TruncationDetail ONE_WITHOUT_A_DIFF =
      ReviewResult.TruncationDetail.builder().patchlessFileNames(List.of("a.java")).build();

  private final GitHubReviewClient reviews = mock(GitHubReviewClient.class);
  private final GitHubCommentClient comments = mock(GitHubCommentClient.class);
  private final ThrillhouseConfig config = mock(ThrillhouseConfig.class);
  private final ReviewPublisher publisher =
      new ReviewPublisher(
          reviews,
          comments,
          mock(ReviewThreadService.class),
          new SuggestionFormatter(),
          mock(FollowUpAnalyzer.class),
          mock(PrLabeler.class),
          config,
          BOT,
          new PendingReviewGuard(),
          new StrandedThreads(reviews, BOT, new WithdrawalTiming()));

  @BeforeEach
  void configured() {
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    var delta = mock(ThrillhouseConfig.FollowUpSummaryConfig.class);
    when(config.review()).thenReturn(review);
    when(config.github()).thenReturn(github);
    when(review.followUpSummary()).thenReturn(delta);
    when(delta.enabled()).thenReturn(true);
    when(review.maxReviewComments()).thenReturn(20);
    when(github.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
    when(reviews.createPullRequestComment(
            anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
        .thenReturn(new GitHubReviewClient.PullRequestCommentResponse(1L, "f", "src/New.java", 1));
  }

  /** The sentence the check run gives a round held for its coverage alone. */
  private static String held(String brief) {
    return "No new issues found, but the diff was too large to review in full ("
        + brief
        + ") — this is a partial review, so approval is held.";
  }

  private static DiffBudgetPlanner.BudgetPlan plan(
      boolean budgeted, List<String> omitted, List<String> clipped, List<String> patchless) {
    return DiffBudgetPlanner.BudgetPlan.builder(List.of(), budgeted)
        .omittedFiles(omitted)
        .clippedFiles(clipped)
        .patchlessFiles(patchless)
        .build();
  }

  private static DiffBudgetPlanner.BudgetPlan during(
      Consumer<DiffBudgetPlanner.BudgetPlan> recorded) {
    var plan = plan(true, List.of(), List.of(), List.of());
    recorded.accept(plan);
    return plan;
  }

  static Stream<Arguments> causes() {
    var none = List.<String>of();
    var file = List.of("a.java");
    return Stream.of(
        Arguments.of(
            "no diff content",
            plan(true, none, none, file),
            0,
            "1 file(s) could not be reviewed because GitHub provided no diff content for them"
                + " — binary files, or text diffs too large to display (`a.java`)",
            "1 file(s) without diff content from GitHub"),
        Arguments.of(
            "over the budget",
            plan(true, file, none, none),
            0,
            "1 file(s) were omitted entirely (`a.java`) because the diff exceeded the review"
                + " budget",
            "1 file(s) omitted"),
        Arguments.of(
            "clipped",
            plan(true, none, file, none),
            0,
            "1 file(s) were only partially analyzed (`a.java`) because the diff exceeded the"
                + " review budget",
            "1 file(s) partially analyzed"),
        Arguments.of(
            "response cut off",
            during(plan -> plan.recordResponseCutFiles(file)),
            0,
            "1 file(s) were only partially reviewed because the model's response was cut at its"
                + " length cap (max-output-tokens) — findings up to the cut were kept (`a.java`)",
            "1 file(s) partially reviewed (response cut at the length cap)"),
        Arguments.of(
            "failed call",
            during(plan -> plan.recordUncoveredFiles(file, "timed out")),
            0,
            "1 file(s) were not reviewed because the review call for them did not complete: timed"
                + " out (`a.java`)",
            "1 file(s) not reviewed (review call did not complete)"),
        Arguments.of(
            "token ceiling",
            during(plan -> plan.recordSpendCeilingSkippedFiles(file)),
            0,
            "1 file(s) were not reviewed because the review's token spend ceiling"
                + " (REVIEW_MAX_TOKENS_PER_REVIEW) was reached (`a.java`)",
            "1 file(s) skipped at the token spend ceiling"),
        Arguments.of(
            "line cap",
            plan(false, none, none, none),
            7,
            "7 file(s) were omitted because the diff exceeded the size budget",
            "7 file(s) omitted"),
        Arguments.of(
            "summary shortened as well",
            during(
                plan -> {
                  plan.recordResponseCutFiles(file);
                  plan.recordSummaryDegradation(SummaryDegradation.SUMMARY_FAILED);
                }),
            0,
            "1 file(s) were only partially reviewed because the model's response was cut at its"
                + " length cap (max-output-tokens) — findings up to the cut were kept (`a.java`),"
                + " and the summary was not generated because the summary call failed after its"
                + " retries — the findings themselves are complete",
            "1 file(s) partially reviewed (response cut at the length cap), summary not generated"
                + " (summary call failed after its retries)"));
  }

  /** A second round with nothing new, over a stored first one that raised nothing. */
  private static ReviewResult secondRound(
      DiffBudgetPlanner.BudgetPlan plan, int lineCapOmitted, BlockingStrictness mode) {
    var rounds = new FollowUpRounds(mode);
    rounds.alreadyStored(List.of());
    var verdicts =
        new VerdictBuilder(
            new PrSummaryGenerator(false), new FollowUpAnalyzer(TestMappers.strict()), BOT, mode);
    return verdicts.build(
        rounds.context(List.of()).toBuilder().omittedFiles(lineCapOmitted).build(),
        ReviewResponse.builder().build(),
        CI_CLEAR,
        plan,
        new VerdictBuilder.RoundSources(
            "",
            CiFailureCitations.NONE,
            new VerdictBuilder.LinkedIssueContext("", BaseCodeCitations.NONE),
            null,
            null));
  }

  /** A follow-up at COMMENT with one file unreviewed, changed by {@code more}. */
  private static ReviewResult partial(Consumer<ReviewResult.Builder> more) {
    return partial(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT), more);
  }

  private static ReviewResult partial(
      List<Finding> findings, ReviewResult.Verdict verdict, Consumer<ReviewResult.Builder> more) {
    var builder =
        ReviewResult.builder(findings, verdict).omittedFiles(1).truncation(ONE_WITHOUT_A_DIFF);
    more.accept(builder);
    return builder.build();
  }

  private ReviewPublisher.PostReviewRequest.Builder request(ReviewResult result) {
    return ReviewPublisher.PostReviewRequest.builder("o", "r", 7)
        .auth("auth")
        .commitSha("sha")
        .result(result)
        .lineResolver(new DiffLineResolver(Map.of("src/New.java", "@@ -0,0 +1 @@\n+newCode\n")))
        .previousFindings(List.of(CLOSED));
  }

  private String body(ReviewPublisher.PostReviewRequest request) {
    publisher.postReview(request);
    var posted = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviews)
        .createReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), posted.capture());
    assertEquals("COMMENT", posted.getValue().event());
    return posted.getValue().body();
  }

  private static String unmarked(String body) {
    return body.replace(STATUS, "");
  }

  private static String oldBanner() {
    return ReviewResult.truncationNotice(1, ONE_WITHOUT_A_DIFF).strip();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("causes")
  void theBodySaysTheReviewIsHeldInTheCheckRunsSentence(
      String cause,
      DiffBudgetPlanner.BudgetPlan plan,
      int lineCapOmitted,
      String clause,
      String brief) {
    var result = secondRound(plan, lineCapOmitted, BlockingStrictness.BALANCED);

    var body = body(request(result).build());

    assertEquals(ReviewState.COMMENT, result.reviewState(), cause);
    assertEquals(
        held(brief)
            + "\n\n> ⚠️ **Large PR — partial coverage.** "
            + clause
            + ", so this covers only part of the diff.",
        unmarked(body));
    assertEquals(held(brief), CheckSummaries.of(result));
    assertFalse(body.contains(BELOW), body);
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(body), body);
  }

  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void everyBlockingModeSaysIt(BlockingStrictness mode) {
    var result = secondRound(plan(true, List.of(), List.of(), List.of("a.java")), 0, mode);

    var body = body(request(result).build());

    assertTrue(unmarked(body).startsWith(CheckSummaries.of(result) + "\n\n"), body);
  }

  /** The first review of a pull request says it too, whether its summary was posted or not. */
  @ParameterizedTest(name = "summary posted: {0}")
  @ValueSource(booleans = {true, false})
  void aFirstReviewThatFoundNothingSaysIt(boolean summaryPosted) {
    var result = partial(b -> b.firstReview(true));

    var body = body(request(result).summaryPosted(summaryPosted).build());

    assertEquals(
        CheckSummaries.of(result) + ReviewResult.truncationDisclosure(1, ONE_WITHOUT_A_DIFF),
        unmarked(body));
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(body), body);
  }

  /** The delta's own coverage line never said that approval is held for it. */
  @Test
  void aRoundThatClosedTheLastFindingSaysItAboveItsCounts() {
    var result = partial(b -> b.previousStatuses(RESOLVED));
    var delta =
        publisher.followUpDeltaSection(
            result, false, List.of(CLOSED), new DiffLineResolver(Map.of()));

    var body = body(request(result).followUpDeltaSection(delta).build());

    assertTrue(delta.contains("**Previous findings resolved:** 1"), delta);
    assertEquals(CheckSummaries.of(result) + "\n\n" + delta.strip(), unmarked(body));
    assertFalse(body.contains(BELOW), body);
  }

  @Test
  void aRoundThatOnlyNamesWhatItClosedSaysItAboveTheNames() {
    var result = partial(b -> b.previousStatuses(RESOLVED));

    var body = body(request(result).build());

    assertTrue(unmarked(body).startsWith(CheckSummaries.of(result) + "\n\n"), body);
    assertTrue(body.contains(CLOSED.title()), body);
    assertFalse(body.contains(BELOW), body);
  }

  /**
   * {@code /review} and {@code /summary} on the same head post a summary; the body still says it.
   */
  @Test
  void aRepeatedReviewOfTheSameHeadSaysItBesideASummary() {
    var result = partial(b -> {});

    var body = body(request(result).summaryPosted(true).summaryNotUpdated(true).build());

    assertEquals(
        CheckSummaries.of(result)
            + ReviewResult.truncationDisclosure(1, ONE_WITHOUT_A_DIFF)
            + "\n\n"
            + ReviewPublisher.SUMMARY_NOT_UPDATED_NOTICE.strip(),
        unmarked(body));
  }

  @Test
  void aReviewGitHubRefusesSaysItInItsComment() {
    when(reviews.createReview(anyString(), anyString(), anyString(), anyString(), anyInt(), any()))
        .thenThrow(new WebApplicationException(422));
    var result = partial(b -> {});

    publisher.postReview(request(result).build());

    var posted = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(comments)
        .createComment(
            anyString(), anyString(), anyString(), anyString(), anyInt(), posted.capture());
    assertTrue(ReadBackMarkers.isRefusedReview(posted.getValue().body()));
    assertTrue(posted.getValue().body().contains(CheckSummaries.of(result)));
  }

  /** Both lists the body names are bounded, so GitHub's length limit never cuts the sentence. */
  @Test
  void theLongestBodyFitsGitHubsLimit() {
    var ids = IntStream.rangeClosed(1, 900).boxed().toList();
    var names = ids.stream().map(id -> "src/" + "d/".repeat(120) + id + ".java").toList();
    var detail =
        ReviewResult.TruncationDetail.builder()
            .omittedFileNames(names)
            .clippedFileNames(names)
            .patchlessFileNames(names)
            .spendCeilingSkippedFileNames(names)
            .responseCutFileNames(names)
            .callFailedFileNames(names)
            .build();
    var result =
        partial(
            b ->
                b.omittedFiles(detail.namedFileGaps())
                    .truncation(detail)
                    .previousStatuses(
                        ids.stream()
                            .map(id -> new ReviewResult.PreviousFindingStatus(id, "resolved", ""))
                            .toList()));
    var closed =
        names.stream()
            .map(name -> FollowUpRounds.finding("low", "high", name, 1, "x".repeat(300), "d"))
            .toList();

    var body = body(request(result).previousFindings(closed).build());

    assertTrue(body.length() < CommentBodyLimit.MAX_LENGTH / 2, "length " + body.length());
    assertTrue(body.startsWith(STATUS + CheckSummaries.of(result) + "\n\n"), body);
  }

  /** What a later round reads back: none of it, whichever release posted the body. */
  @Test
  void aLaterRoundReadsNeitherTheNewBodyNorTheEarlierOne() {
    var body = body(request(partial(b -> {})).build());

    for (var stored : List.of(body, STATUS + oldBanner(), oldBanner())) {
      assertEquals(
          "",
          new FollowUpAnalyzer(TestMappers.strict())
              .buildPreviousFindingsContext(
                  List.of(
                      GitHubReviewClient.ReviewResponse.builder(1)
                          .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"))
                          .state("COMMENTED")
                          .body(stored)
                          .build()),
                  BOT),
          stored);
    }
  }

  static Stream<Arguments> otherHolds() {
    var unread =
        new ReviewResult.Verdict(ReviewState.COMMENT, true, ReviewResult.CheckRunSettings.DEFAULT);
    var comment = ReviewResult.Verdict.of(ReviewState.COMMENT);
    var pending = "ThrillhouseBot found no issues in this PR, but some checks are still pending";
    var unreadable = "ThrillhouseBot found no issues in this PR, but the CI status could not be";
    var open = List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still"));
    return Stream.of(
        other(
            "a first review and checks",
            comment,
            b -> b.firstReview(true).offendingCiChecks(PENDING),
            pending),
        other(
            "a first review and unreadable CI",
            comment,
            b -> b.firstReview(true).ciUnreadable(true),
            unreadable),
        other(
            "a first review and an unreadable round",
            unread,
            b -> b.firstReview(true),
            oldBanner()),
        other("pending checks", comment, b -> b.offendingCiChecks(PENDING), pending),
        other("unreadable CI", comment, b -> b.ciUnreadable(true), unreadable),
        other("an unreadable round", unread, b -> {}, oldBanner()),
        other("an unreadable round and checks", unread, b -> b.offendingCiChecks(PENDING), pending),
        other(
            "an open finding",
            comment,
            b -> b.previousStatuses(open),
            ReviewResult.unresolvedPreviousMessage(1)),
        other(
            "an open finding and checks",
            comment,
            b -> b.previousStatuses(open).offendingCiChecks(PENDING),
            ReviewResult.unresolvedPreviousMessage(1)));
  }

  private static Arguments other(
      String hold,
      ReviewResult.Verdict verdict,
      Consumer<ReviewResult.Builder> more,
      String opening) {
    return Arguments.of(hold, partial(List.of(), verdict, more), opening);
  }

  /** A round something else holds keeps its own opening, and the banner as it was. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("otherHolds")
  void aRoundHeldByAnythingElseReadsAsBefore(String hold, ReviewResult result, String opening) {
    var body = unmarked(body(request(result).build()));

    assertTrue(body.startsWith(opening), hold + ": " + body);
    assertTrue(body.contains(oldBanner()), body);
    assertFalse(body.contains("this is a partial review, so approval is held"), body);
    assertEquals(
        result.priorRoundsUnreadable(),
        body.endsWith(ReviewResult.PRIOR_ROUNDS_UNREADABLE_NOTICE.strip()),
        body);
  }

  @ParameterizedTest(name = "first review: {0}")
  @ValueSource(booleans = {true, false})
  void aPartialRoundWithFindingsReadsAsBefore(boolean firstReview) {
    var finding =
        new Finding(
            RiskLevel.MEDIUM, Confidence.HIGH, "src/New.java", 1, "Race", "It races", null, null);
    var result =
        partial(
            List.of(finding),
            ReviewResult.Verdict.of(ReviewState.COMMENT),
            b -> b.firstReview(firstReview).mediumCount(1).highestRisk(RiskLevel.MEDIUM));

    var body = unmarked(body(request(result).build()));

    assertTrue(body.endsWith(oldBanner()), body);
    assertFalse(body.contains("approval is held"), body);
  }

  /** The verdict line of the summary comment names the hold, as it names a hold on CI. */
  @Test
  void theVerdictLineOfTheSummaryNamesTheHold() {
    var held = partial(b -> {});
    var first = partial(b -> b.firstReview(true));
    var onCi = partial(b -> b.firstReview(true).offendingCiChecks(PENDING));

    assertEquals("**Comment** · partial review", SummaryRibbon.verdict(held, held, 0));
    assertEquals("**Comment** · partial review", SummaryRibbon.verdict(first, first, 0));
    assertEquals("**Comment**", SummaryRibbon.verdict(onCi, onCi, 0));
  }
}
