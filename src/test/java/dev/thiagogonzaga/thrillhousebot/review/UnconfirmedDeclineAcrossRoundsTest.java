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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

/**
 * Follow-up rounds on a pull request whose only open finding was answered on its thread by someone
 * who cannot decline it, with the model reading that reply as a decline. Each round runs the
 * verdict over the rounds before it and stores its response as the orchestrator does ({@link
 * ReviewResult#recordedResponse}), so what one round decides is what the next one replays.
 */
class UnconfirmedDeclineAcrossRoundsTest {

  private static final ObjectMapper MAPPER = TestMappers.strict();
  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));
  private static final String FILE = "src/main/java/app/Ledger.java";
  private static final String PATCH =
      """
      @@ -10,0 +10,1 @@
      +long credit = account.balance() - amount;\
      """;

  private static final ReviewResponse.Finding OPEN =
      ReviewResponse.Finding.builder()
          .risk("high")
          .confidence("high")
          .file(FILE)
          .line(10)
          .title("Credit subtracts the amount twice")
          .description("The amount is already deducted by the caller.")
          .suggestionOld("long credit = account.balance() - amount;")
          .build();

  private static final ReviewResponse ROUND_ONE =
      ReviewResponse.builder().findings(List.of(OPEN)).build();

  /** The only login GitHub confirmed write access for in these reviews. */
  private static final VerifiedWriters WRITERS = VerifiedWriters.of(List.of("maintainer"));

  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);

  private static final DiffBudgetPlanner.BudgetPlan PLAN =
      DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

  private final VerdictBuilder builder =
      new VerdictBuilder(
          new PrSummaryGenerator(false),
          new FollowUpAnalyzer(MAPPER),
          BOT,
          BlockingStrictness.BALANCED);

  private record Round(ReviewResult result, ReviewResponse stored) {}

  private static GitHubReviewClient.PullRequestComment root() {
    return GitHubReviewClient.PullRequestComment.builder(1000L)
        .path(FILE)
        .body(
            "**"
                + OPEN.title()
                + "**\n\n"
                + SuggestionFormatter.findingMarker(1, OPEN.file(), OPEN.line(), OPEN.title()))
        .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"))
        .build();
  }

  private static GitHubReviewClient.PullRequestComment reply(
      long id, String login, String association, String body) {
    return GitHubReviewClient.PullRequestComment.builder(id)
        .inReplyToId(1000L)
        .path(FILE)
        .body(body)
        .user(new GitHubReviewClient.ReviewResponse.User(login))
        .authorAssociation(association)
        .build();
  }

  private static ReviewContextLoader.ReviewContext context(
      List<ReviewResponse> priorRounds, List<GitHubReviewClient.PullRequestComment> replies) {
    var jsons = priorRounds.stream().map(round -> MAPPER.valueToTree(round).toString()).toList();
    return context(jsons, priorRounds, replies);
  }

  private static ReviewContextLoader.ReviewContext context(
      List<String> jsons,
      List<ReviewResponse> priorRounds,
      List<GitHubReviewClient.PullRequestComment> replies) {
    var files =
        List.of(
            FileDiff.builder(FILE).status("modified").additions(1).changes(1).patch(PATCH).build());
    var comments = new ArrayList<GitHubReviewClient.PullRequestComment>();
    comments.add(root());
    comments.addAll(replies);
    return ReviewContextLoader.ReviewContext.builder(
            files, () -> new DiffLineResolver(Map.of(FILE, PATCH)))
        .priorAiResponseJsons(jsons)
        .priorAiResponses(priorRounds)
        .firstVisibleReview(false)
        .hasContext(!jsons.isEmpty())
        .previousAiResponseJson(jsons.isEmpty() ? null : jsons.get(0))
        .inlineComments(comments)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .build()
        .withVerifiedWriters(WRITERS);
  }

  /** A round that raises nothing new and reports the open finding declined, as the model did. */
  private Round roundReportingTheFindingDeclined(
      List<ReviewResponse> priorRounds, List<GitHubReviewClient.PullRequestComment> replies) {
    var ctx = context(priorRounds, replies);
    var answer =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(
                        1,
                        "justified",
                        "the author says this is by design",
                        SuggestionFormatter.findingKey(OPEN.file(), OPEN.line(), OPEN.title()))))
            .build();
    var screened = FollowUpAnalyzer.screenModelStatuses(answer, ctx, ctx.lineResolver(), BOT);
    var result = builder.build(ctx, screened, CI_CLEAR, PLAN);
    return new Round(result, result.recordedResponse(screened));
  }

  private static long justified(ReviewResult result) {
    return result.previousStatuses().stream()
        .filter(status -> "justified".equals(status.status()))
        .count();
  }

  @ParameterizedTest(name = "a reply from a {1} ({0})")
  @CsvSource({
    "pr-author, CONTRIBUTOR",
    "first-timer, FIRST_TIME_CONTRIBUTOR",
    "read-only-member, MEMBER",
    "triage-collaborator, COLLABORATOR"
  })
  void aReplyFromSomeoneWithoutConfirmedWriteAccessNeverLetsTheBotApprove(
      String login, String association) {
    var replies =
        List.of(reply(1001L, login, association, "Won't fix. This is intentional, by design."));

    var round = roundReportingTheFindingDeclined(List.of(ROUND_ONE), replies);

    assertNotEquals(ReviewState.APPROVE, round.result().reviewState());
    assertEquals(1, round.result().unresolvedPreviousCount());
    assertEquals(0, justified(round.result()));
    var stored = round.stored().previousFindingsStatus();
    assertEquals(1, stored.size());
    assertEquals("unresolved", stored.get(0).status(), "the next round replays it as open");
    assertTrue(stored.get(0).note().startsWith(RebuttalContradiction.UNCONFIRMED_LEAD_IN));
  }

  @Test
  void theFindingStaysOpenRoundAfterRoundUntilSomeoneWithWriteAccessDeclinesIt() {
    var authorReply =
        reply(1001L, "pr-author", "CONTRIBUTOR", "Won't fix. This is intentional, by design.");

    var r2 = roundReportingTheFindingDeclined(List.of(ROUND_ONE), List.of(authorReply));
    assertNotEquals(ReviewState.APPROVE, r2.result().reviewState());

    var r3 =
        roundReportingTheFindingDeclined(List.of(r2.stored(), ROUND_ONE), List.of(authorReply));
    assertNotEquals(ReviewState.APPROVE, r3.result().reviewState(), "asking again changes nothing");
    assertEquals(1, r3.result().unresolvedPreviousCount());

    var maintainerReply =
        reply(1002L, "maintainer", "MEMBER", "Agreed, accepted for this release.");
    var r4 =
        roundReportingTheFindingDeclined(
            List.of(r3.stored(), r2.stored(), ROUND_ONE), List.of(authorReply, maintainerReply));
    assertEquals(ReviewState.APPROVE, r4.result().reviewState());
    assertEquals(0, r4.result().unresolvedPreviousCount());
    assertEquals(1, justified(r4.result()));
  }

  /** A round that raises nothing new and reports one status, screened and judged as in a run. */
  private ReviewResult roundReporting(
      ReviewContextLoader.ReviewContext ctx, List<ReviewResponse.PreviousFindingStatus> statuses) {
    var answer = ReviewResponse.builder().previousFindingsStatus(statuses).build();
    var screened = FollowUpAnalyzer.screenModelStatuses(answer, ctx, ctx.lineResolver(), BOT);
    return builder.build(ctx, screened, CI_CLEAR, PLAN);
  }

  private static List<ReviewResponse.PreviousFindingStatus> status(int id, String status) {
    return List.of(
        new ReviewResponse.PreviousFindingStatus(id, status, "the author says it is by design"));
  }

  @ParameterizedTest(name = "justified under number {0}")
  @CsvSource({"0", "2", "7"})
  void aDeclineOnANumberOutsideThePreviousRoundClosesAndCountsNothing(int id) {
    var replies =
        List.of(reply(1001L, "pr-author", "CONTRIBUTOR", "Won't fix. This is intentional."));
    var ctx = context(List.of(ROUND_ONE), replies);

    var result = roundReporting(ctx, status(id, "justified"));

    assertNotEquals(ReviewState.APPROVE, result.reviewState());
    assertEquals(1, result.unresolvedPreviousCount(), "the finding it did not name stays held");
    assertEquals(0, justified(result));
  }

  @Test
  void aDeclineReportedWhenNoStoredRoundCanBeReadNamesNothingAndChangesNothing() {
    // Every stored response is unreadable, so there is no previous round to number: the bot's
    // thread is still open and someone without write access answered it.
    var unreadable = new FollowUpAnalyzer(MAPPER).parsePreviousResponses(List.of("{not json"));
    var replies =
        List.of(reply(1001L, "pr-author", "CONTRIBUTOR", "Won't fix. This is intentional."));
    var ctx = context(List.of("{not json"), unreadable, replies);
    assertTrue(ctx.previousFindingsList().isEmpty());

    var declined = roundReporting(ctx, status(1, "justified"));
    var stillOpen = roundReporting(ctx, status(1, "unresolved"));
    var silent = roundReporting(ctx, List.of());

    // The status screen drops a status that names no listed finding before the verdict reads it,
    // so a "justified" here is the same as saying nothing: it is not counted and it closes nothing
    // an "unresolved" would have held.
    assertTrue(declined.previousStatuses().isEmpty(), declined.previousStatuses().toString());
    assertEquals(0, justified(declined));
    assertEquals(ReviewState.COMMENT, declined.reviewState(), "nothing was confirmed closed");
    assertEquals(silent.reviewState(), declined.reviewState());
    assertEquals(stillOpen.reviewState(), declined.reviewState());
    assertEquals(stillOpen.previousStatuses(), declined.previousStatuses());
  }

  /** The stored rounds as the loader reads them, each JSON parsed once, newest first. */
  private static ReviewContextLoader.ReviewContext storedContext(List<String> jsons) {
    return context(jsons, new FollowUpAnalyzer(MAPPER).parsePreviousResponses(jsons), List.of());
  }

  private static String json(ReviewResponse round) {
    return MAPPER.valueToTree(round).toString();
  }

  @Test
  void aCleanRoundIsHeldAtCommentWhenNoStoredRoundCanBeRead() {
    var ctx = storedContext(List.of("{not json", " "));
    assertTrue(ctx.priorRoundsUnreadable());

    var result = roundReporting(ctx, List.of());

    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(result.priorRoundsUnreadable());
    assertEquals(0, result.unresolvedPreviousCount());
    var summary = result.summaryMarkdown();
    assertTrue(summary.startsWith(ReviewResult.PRIOR_ROUNDS_UNREADABLE_NOTICE), summary);
    assertTrue(summary.contains("No new issues found in this round."), summary);
    assertFalse(summary.contains(PrSummaryGenerator.ZERO_ISSUES_MESSAGE), summary);
    assertEquals(
        "No new issues found. " + ReviewResult.PRIOR_ROUNDS_UNREADABLE_BRIEF,
        CheckSummaries.of(result));
  }

  private static final String CLEAN_ROUND = json(ReviewResponse.builder().build());

  @Test
  void aCleanRoundIsHeldWhenTheNewestStoredRoundCannotBeReadWhateverTheOlderOnesAre() {
    // Newest first. What the newest round raised is listed nowhere, so nothing shows it closed.
    for (var stored :
        List.of(
            List.of("{not json", CLEAN_ROUND),
            List.of(" ", CLEAN_ROUND),
            List.of("null", CLEAN_ROUND, CLEAN_ROUND),
            List.of("{not json", CLEAN_ROUND, "{not json"),
            List.of("{not json", " "))) {
      var ctx = storedContext(stored);
      assertTrue(ctx.priorRoundsUnreadable(), stored.toString());

      var result = roundReporting(ctx, List.of());

      assertEquals(ReviewState.COMMENT, result.reviewState(), stored.toString());
      assertTrue(result.priorRoundsUnreadable(), stored.toString());
      assertTrue(
          result.summaryMarkdown().startsWith(ReviewResult.PRIOR_ROUNDS_UNREADABLE_NOTICE),
          result.summaryMarkdown());
    }
  }

  @Test
  // A guard of the way out: one held round ends the hold, so an unreadable row cannot hold a pull
  // request for good. It passes where no round is held past the first readable one as well.
  void theHoldEndsOnceACleanRoundWasHeldForTheUnreadableOne() {
    // The round that was held is stored as held, so an unreadable row does not hold the pull
    // request for good.
    for (var unreadable : List.of(List.of("{not json"), List.of("{not json", " "))) {
      var held = roundOver(unreadable, List.of());
      assertEquals(ReviewState.COMMENT, held.result().reviewState());
      var stored = new ArrayList<String>(List.of(json(held.stored())));
      stored.addAll(unreadable);
      var ctx = storedContext(stored);
      assertFalse(ctx.priorRoundsUnreadable(), stored.toString());

      var result = roundReporting(ctx, List.of());

      assertEquals(ReviewState.APPROVE, result.reviewState(), stored.toString());
      assertFalse(result.priorRoundsUnreadable(), stored.toString());
    }
  }

  @Test
  void aReadableRoundThatWasNotHeldDoesNotEndTheHoldForAnOlderUnreadableOne() {
    // Nothing says a clean round was ever held for the unreadable one: this one is.
    for (var stored :
        List.of(
            List.of(CLEAN_ROUND, "{not json"),
            List.of(CLEAN_ROUND, CLEAN_ROUND, "{not json"),
            List.of(CLEAN_ROUND, "{not json", CLEAN_ROUND))) {
      var ctx = storedContext(stored);
      assertTrue(ctx.priorRoundsUnreadable(), stored.toString());

      assertEquals(ReviewState.COMMENT, roundReporting(ctx, List.of()).reviewState());
    }
  }

  /** A round over stored rounds, newest first, that reports the open finding declined. */
  private Round roundOver(
      List<String> stored, List<GitHubReviewClient.PullRequestComment> replies) {
    var ctx = context(stored, new FollowUpAnalyzer(MAPPER).parsePreviousResponses(stored), replies);
    var answer =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(
                        1,
                        "justified",
                        "the author says this is by design",
                        SuggestionFormatter.findingKey(OPEN.file(), OPEN.line(), OPEN.title()))))
            .build();
    var screened = FollowUpAnalyzer.screenModelStatuses(answer, ctx, ctx.lineResolver(), BOT);
    var result = builder.build(ctx, screened, CI_CLEAR, PLAN);
    return new Round(result, result.recordedResponse(screened));
  }

  @Test
  void theHoldFollowsAnUnreadableRoundUntilACleanRoundWasHeldForIt() {
    var authorReply =
        reply(1001L, "pr-author", "CONTRIBUTOR", "Won't fix. This is intentional, by design.");
    var maintainerReply =
        reply(1002L, "maintainer", "MEMBER", "Agreed, accepted for this release.");
    var roundOne = json(ROUND_ONE);
    var roundTwo = "{not json";

    // Round three does not approve for a reason of its own, the finding of round one: it is not
    // held for the unreadable round two and carries no notice of it.
    var three = roundOver(List.of(roundTwo, roundOne), List.of(authorReply));
    assertNotEquals(ReviewState.APPROVE, three.result().reviewState());
    assertFalse(three.result().priorRoundsUnreadable());

    // Round four closes that finding. What round two raised was still never confirmed closed.
    var four =
        roundOver(
            List.of(json(three.stored()), roundTwo, roundOne),
            List.of(authorReply, maintainerReply));
    assertEquals(1, justified(four.result()));
    assertEquals(ReviewState.COMMENT, four.result().reviewState());
    assertTrue(four.result().priorRoundsUnreadable());
    assertTrue(
        four.result().summaryMarkdown().startsWith(ReviewResult.PRIOR_ROUNDS_UNREADABLE_NOTICE),
        four.result().summaryMarkdown());

    // That was the hold for round two. It was given once, so round five approves.
    var five =
        roundOver(
            List.of(json(four.stored()), json(three.stored()), roundTwo, roundOne),
            List.of(authorReply, maintainerReply));
    assertEquals(ReviewState.APPROVE, five.result().reviewState());
    assertFalse(five.result().priorRoundsUnreadable());
  }

  @Test
  void aRoundThatBecomesUnreadableAfterAHoldIsHeldForAgain() {
    var held = roundOver(List.of("{not json"), List.of());
    assertTrue(held.result().priorRoundsUnreadable());

    var ctx = storedContext(List.of(" ", json(held.stored()), "{not json"));

    assertTrue(ctx.priorRoundsUnreadable(), "the newest unreadable round has had no hold yet");
  }

  @Test
  void aStatusReportedWhenNoStoredRoundCanBeReadDoesNotLiftTheHold() {
    var ctx = storedContext(List.of("{not json"));

    assertEquals(ReviewState.COMMENT, roundReporting(ctx, status(1, "resolved")).reviewState());
    assertEquals(ReviewState.COMMENT, roundReporting(ctx, status(1, "justified")).reviewState());
  }

  @Test
  void aCleanFirstReviewStillApproves() {
    var ctx = storedContext(List.of());
    assertFalse(ctx.priorRoundsUnreadable());

    var result = roundReporting(ctx, List.of());

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertFalse(result.priorRoundsUnreadable());
    assertFalse(
        result.summaryMarkdown().contains(ReviewResult.PRIOR_ROUNDS_UNREADABLE_LEAD_IN),
        result.summaryMarkdown());
  }

  @Test
  void aCleanRoundAfterAReadableRoundThatRaisedNothingStillApproves() {
    var ctx = storedContext(List.of(json(ReviewResponse.builder().build())));
    assertFalse(ctx.priorRoundsUnreadable());

    var result = roundReporting(ctx, List.of());

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertFalse(result.priorRoundsUnreadable());
  }

  @Test
  void oneReadableRoundBesideAnUnreadableOneIsJudgedOnTheReadableRoundAlone() {
    // The readable round's open finding is held by the backstop, as before. The newest round is
    // unreadable, which the context says; the result names what held the verdict, the finding.
    var open = storedContext(List.of("{not json", json(ROUND_ONE)));
    assertTrue(open.priorRoundsUnreadable());
    var held = roundReporting(open, List.of());
    assertNotEquals(ReviewState.APPROVE, held.reviewState());
    assertEquals(1, held.unresolvedPreviousCount());
    assertFalse(held.priorRoundsUnreadable());

    // A readable round that raised nothing leaves nothing of its own to hold. The unreadable one
    // behind it has had no clean round held for it, so this clean round is the one.
    var clean = storedContext(List.of(json(ReviewResponse.builder().build()), "{not json"));
    var heldOnce = roundReporting(clean, List.of());
    assertEquals(ReviewState.COMMENT, heldOnce.reviewState());
    assertTrue(heldOnce.priorRoundsUnreadable());
  }

  @Test
  void aRoundHeldOnCiAndOnUnreadableRoundsIsNotLeftForCiAloneToApprove() {
    var ctx = storedContext(List.of("{not json"));
    var pending =
        new CiStatusEvaluator.CiEvaluation(
            List.of(new ReviewResult.CiCheck("build", "check-run", "pending", null)), false);
    var screened =
        FollowUpAnalyzer.screenModelStatuses(
            ReviewResponse.builder().build(), ctx, ctx.lineResolver(), BOT);

    var result = builder.build(ctx, screened, pending, PLAN);

    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(result.ciHoldsApproval());
    assertTrue(result.priorRoundsUnreadable());
    // The CI revisit posts the approval a round held on CI alone earned; this one earned none.
    assertFalse(result.heldOnCiOnly());
    var checkSummary = CheckSummaries.of(result);
    assertTrue(checkSummary.startsWith("No new issues found, but 1 "), checkSummary);
    assertTrue(checkSummary.endsWith(ReviewResult.PRIOR_ROUNDS_UNREADABLE_BRIEF), checkSummary);
    assertTrue(
        result.summaryMarkdown().startsWith(ReviewResult.PRIOR_ROUNDS_UNREADABLE_NOTICE),
        result.summaryMarkdown());
  }

  @Test
  void aPartialReviewHeldOnUnreadableRoundsNamesBothOnTheCheckRun() {
    var partial =
        ReviewResult.builder(
                List.of(),
                new ReviewResult.Verdict(
                    ReviewState.COMMENT, true, ReviewResult.CheckRunSettings.DEFAULT))
            .omittedFiles(2)
            .build();

    var checkSummary = CheckSummaries.of(partial);

    assertTrue(
        checkSummary.contains("this is a partial review, so approval is held."), checkSummary);
    assertTrue(checkSummary.endsWith(ReviewResult.PRIOR_ROUNDS_UNREADABLE_BRIEF), checkSummary);
  }
}
