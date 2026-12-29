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

import static dev.thiagogonzaga.thrillhousebot.review.FollowUpRounds.finding;
import static dev.thiagogonzaga.thrillhousebot.review.FollowUpRounds.key;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.FINDING;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.FIXED;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.PR_TITLE;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.REPLY;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.STALE;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.body;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.prText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1701 over rounds: the #1647 description finding raised in a round older than the one the next
 * review reports on. A later round raised a finding of its own, so the description finding is no
 * longer the effective round's; it is numbered for a status once the PR text no longer holds what
 * it quotes, and the model's {@code resolved} closes it, answered on its thread or not.
 */
class DescriptionFindingAcrossRoundsTest {

  /** A plain code finding a later round raises, which makes that round the effective one. */
  private static final ReviewResponse.Finding CODE =
      finding(
          "medium",
          "high",
          "src/main/java/Foo.java",
          10,
          "Null check missing",
          "parse(input) dereferences input before checking it for null.");

  /** A finding on a file a push changes, raised beside the description finding. */
  private static final ReviewResponse.Finding GUARD =
      finding(
          "medium",
          "high",
          "src/main/java/Guard.java",
          4,
          "Input is passed on without a guard",
          "handle(input) passes input on unchecked.");

  /** The model reports each listed finding whose key is in {@code keys} with {@code status}. */
  private static UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> answering(
      String status, List<String> keys) {
    return statuses ->
        statuses.stream()
            .map(
                s ->
                    keys.contains(s.key())
                        ? new ReviewResponse.PreviousFindingStatus(
                            s.id(), status, "The description now reads 2026-12-08.", s.key())
                        : s)
            .toList();
  }

  /**
   * Round 1 raises the description finding while the description dates the release 2026-12-04, and
   * round 2 raises {@link #CODE}; a maintainer replies on the finding's thread, or does not. Each
   * test then sets the PR text and the answer of the review after them.
   */
  private static FollowUpRounds afterACodeRound(boolean replied) {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.prText = prText(STALE);
    rounds.round(List.of(FINDING));
    rounds.round(List.of(CODE));
    if (replied) {
      rounds.reply(FINDING, REPLY);
    }
    return rounds;
  }

  /** The status the round gave the description finding as an earlier round's. */
  private static ReviewResult.PreviousFindingStatus descriptionFindingStatus(ReviewResult result) {
    return result.previousStatuses().stream()
        .filter(s -> s.fromEarlierRound() && FINDING.equals(s.earlierRound().finding()))
        .findFirst()
        .orElseThrow(() -> new AssertionError(result.previousStatuses().toString()));
  }

  private static List<String> openTitles(FollowUpRounds rounds) {
    return rounds.open().stream().map(Finding::title).toList();
  }

  @Test
  void aPr1647DescriptionFindingFromAnOlderRoundClosesOnceTheDescriptionDropsTheDate() {
    var rounds = afterACodeRound(false);
    rounds.prText = prText(FIXED);
    rounds.answer = answering("resolved", List.of(key(FINDING)));
    var ctx = rounds.context(List.of());

    var third = rounds.round(List.of());

    assertEquals(
        List.of(CODE, FINDING),
        FollowUpAnalyzer.priorListing(ctx, ctx::lineResolver, FollowUpRounds.BOT, prText(FIXED))
            .findings(),
        "the effective round's finding, then the description finding numbered after it");
    assertEquals(
        FollowUpAnalyzer.priorListing(
            ctx.priorAiResponses(),
            ctx::lineResolver,
            ctx.inlineComments(),
            FollowUpRounds.BOT,
            ctx.verifiedWriters(),
            prText(FIXED)),
        FollowUpAnalyzer.priorListing(ctx, ctx::lineResolver, FollowUpRounds.BOT, prText(FIXED)),
        "the context's listing is the rounds' listing");
    var status = descriptionFindingStatus(third);
    assertEquals("resolved", status.status());
    assertEquals(FollowUpAnalyzer.MODEL_RESOLVED_NOTE, status.note());
    assertNotNull(status.earlierRound().threadRootId(), "its own thread is resolved");
    assertEquals(List.of(FINDING), third.earlierRoundCloses("resolved"));
    assertEquals(1, third.resolvedPreviousCount());
    assertEquals(List.of(CODE.title()), openTitles(rounds));
    var closed =
        ClosedThisRound.render(third, ctx.previousFindingsList(), "c62c224f8", FollowUpRounds.BOT);
    assertTrue(
        closed.contains("✓ Resolved: Raised in an earlier review; reported resolved"), closed);
    assertFalse(closed.contains("file that changed"), "the file did not change: " + closed);
  }

  @Test
  void whileTheDescriptionStillDatesTheReleaseTheOlderFindingIsHeldWithoutAsking() {
    var rounds = afterACodeRound(false);
    rounds.answer = answering("resolved", List.of(key(FINDING)));
    var ctx = rounds.context(List.of());

    var third = rounds.round(List.of());

    assertEquals(
        List.of(CODE),
        FollowUpAnalyzer.priorListing(ctx, ctx::lineResolver, FollowUpRounds.BOT, prText(STALE))
            .findings());
    var status = descriptionFindingStatus(third);
    assertEquals("unresolved", status.status());
    assertEquals(FollowUpAnalyzer.HELD_NOTE, status.note());
    assertEquals(2, openTitles(rounds).size(), openTitles(rounds).toString());
    assertTrue(openTitles(rounds).containsAll(List.of(FINDING.title(), CODE.title())));
  }

  @Test
  void aWritersReplyDoesNotTurnTheFixedDescriptionFindingIntoADecline() {
    var rounds = afterACodeRound(true);
    rounds.prText = prText(FIXED);
    rounds.answer = answering("resolved", List.of(key(FINDING)));

    var third = rounds.round(List.of());

    var status = descriptionFindingStatus(third);
    assertEquals("resolved", status.status());
    assertEquals(FollowUpAnalyzer.MODEL_RESOLVED_NOTE, status.note());
    assertEquals(0, third.previousCount("justified"), third.previousStatuses().toString());
    assertEquals(List.of(CODE.title()), openTitles(rounds));
  }

  /**
   * Without the model's {@code resolved} the reply settles the finding as before: a model {@code
   * justified} on the listed older finding is dropped, so the standing decline closes it.
   */
  @ParameterizedTest
  @ValueSource(strings = {"unresolved", "justified"})
  void withoutTheModelsResolvedTheReplyStillSettlesItAsBefore(String answer) {
    var rounds = afterACodeRound(true);
    rounds.prText = prText(FIXED);
    rounds.answer = answering(answer, List.of(key(FINDING)));

    var third = rounds.round(List.of());

    var status = descriptionFindingStatus(third);
    assertEquals("justified", status.status());
    assertEquals(FollowUpAnalyzer.STANDING_DECLINE_NOTE, status.note());
    assertEquals(List.of(CODE.title()), openTitles(rounds));
  }

  /** A closed description finding stays closed when the description goes back to the old claim. */
  @Test
  void aClosedFindingStaysClosedWhenTheDescriptionGoesBack() {
    var rounds = afterACodeRound(false);
    rounds.prText = prText(FIXED);
    rounds.answer = answering("resolved", List.of(key(FINDING)));
    rounds.round(List.of());
    rounds.prText = prText(STALE);
    rounds.answer = statuses -> statuses;
    var ctx = rounds.context(List.of());

    var fourth = rounds.round(List.of());

    assertFalse(
        FollowUpAnalyzer.priorListing(ctx, ctx::lineResolver, FollowUpRounds.BOT, prText(STALE))
            .findings()
            .contains(FINDING));
    assertTrue(fourth.previousStatuses().stream().noneMatch(s -> s.fromEarlierRound()));
    assertEquals(List.of(CODE.title()), openTitles(rounds));
  }

  /**
   * A listed description finding the model reports nothing on stays open, as one the
   * previous-findings section left out to fit its token share does.
   */
  @Test
  void aListedFindingTheModelLeavesUnreportedStaysOpen() {
    var rounds = afterACodeRound(false);
    rounds.prText = prText(FIXED);
    rounds.answer =
        statuses -> statuses.stream().filter(s -> !key(FINDING).equals(s.key())).toList();

    rounds.round(List.of());

    assertEquals(List.of(CODE.title(), FINDING.title()), openTitles(rounds));
  }

  /** A listing reads the PR text once, however many older description findings it weighs. */
  @Test
  void aListingReadsThePrTextOnceForEveryOlderDescriptionFinding() {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.prText = prText(STALE);
    var older = List.of(FINDING, onLine(21), onLine(22));
    rounds.round(older);
    rounds.round(List.of(CODE));
    var ctx = rounds.context(List.of());
    var before = DescriptionClaims.TEXT_READS.get();

    var listing =
        FollowUpAnalyzer.priorListing(ctx, ctx::lineResolver, FollowUpRounds.BOT, prText(FIXED));

    assertEquals(List.of(CODE, FINDING, older.get(1), older.get(2)), listing.findings());
    assertEquals(1, DescriptionClaims.TEXT_READS.get() - before);
  }

  /**
   * A whole round, its listings, its screens and its verdict, reads the PR text as often for three
   * older description findings as for one: once per listing or screen, never per finding.
   */
  @Test
  void aRoundReadsThePrTextAsOftenForThreeDescriptionFindingsAsForOne() {
    assertEquals(textReadsInARoundClosing(1), textReadsInARoundClosing(3));
  }

  /**
   * The PR text reads a round makes in which the model reports resolved each of {@code count} older
   * description findings, the description fixed; each closes.
   */
  private static long textReadsInARoundClosing(int count) {
    var older = new ArrayList<ReviewResponse.Finding>(List.of(FINDING));
    for (var line = 21; older.size() < count; line++) {
      older.add(onLine(line));
    }
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.prText = prText(STALE);
    rounds.round(older);
    rounds.round(List.of(CODE));
    rounds.prText = prText(FIXED);
    rounds.answer = answering("resolved", older.stream().map(FollowUpRounds::key).toList());
    var before = DescriptionClaims.TEXT_READS.get();

    rounds.round(List.of());

    assertEquals(List.of(CODE.title()), openTitles(rounds), "every description finding closed");
    return DescriptionClaims.TEXT_READS.get() - before;
  }

  /** The #1647 finding raised again, on {@code line}, under a title of its own. */
  private static ReviewResponse.Finding onLine(int line) {
    return ReviewResponse.Finding.builder()
        .risk(FINDING.risk())
        .confidence(FINDING.confidence())
        .file(FINDING.file())
        .line(line)
        .title(FINDING.title() + " on line " + line)
        .description(FINDING.description())
        .build();
  }

  /** What the model answers on the two older findings: which it resolves, and under whose ids. */
  private record OlderAnswer(String name, boolean swapped, List<ReviewResponse.Finding> resolved) {}

  /**
   * {@link #GUARD} on a file a push changed is numbered 2 and the description finding 3. A {@code
   * resolved} closes the finding whose key it echoes, under its own number or the other's: never
   * the other finding.
   */
  @Test
  void eachResolvedClosesTheOlderFindingItsKeyNames() {
    var listedAt = Map.of(2, GUARD, 3, FINDING);
    var other = Map.of(GUARD, FINDING, FINDING, GUARD);
    for (var answer :
        List.of(
            new OlderAnswer("both under their own numbers", false, List.of(GUARD, FINDING)),
            new OlderAnswer("both under each other's numbers", true, List.of(GUARD, FINDING)),
            new OlderAnswer(
                "the description finding's under GUARD's number", true, List.of(FINDING)),
            new OlderAnswer(
                "GUARD's under the description finding's number", true, List.of(GUARD)))) {
      var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
      rounds.prText = prText(STALE);
      rounds.round(List.of(GUARD, FINDING));
      rounds.round(List.of(CODE));
      rounds.push(GUARD.file());
      rounds.prText = prText(FIXED);
      rounds.answer =
          statuses ->
              statuses.stream()
                  .map(
                      s -> {
                        var listed = listedAt.get(s.id());
                        if (listed == null) {
                          return s;
                        }
                        // A swapped answer writes each finding's key under the other's number.
                        var meant = answer.swapped() ? other.get(listed) : listed;
                        return new ReviewResponse.PreviousFindingStatus(
                            s.id(),
                            answer.resolved().contains(meant) ? "resolved" : "unresolved",
                            "fixed",
                            key(meant));
                      })
                  .toList();
      var ctx = rounds.context(List.of());

      var third = rounds.round(List.of());

      var at = answer.name() + ": " + third.previousStatuses();
      assertEquals(
          List.of(CODE, GUARD, FINDING),
          FollowUpAnalyzer.priorListing(ctx, ctx::lineResolver, FollowUpRounds.BOT, prText(FIXED))
              .findings(),
          at);
      assertEquals(answer.resolved(), third.earlierRoundCloses("resolved"), at);
      // GUARD's code reads as gone on the pushed file, so the backstop supersedes it when it is
      // not resolved; the description finding's is still there, so it stays open.
      assertEquals(
          !answer.resolved().contains(FINDING), openTitles(rounds).contains(FINDING.title()), at);
    }
  }

  /**
   * L3-V1-01 over rounds: a code defect an older round raised is not numbered for the PR text,
   * whatever it quotes: the model is not asked about it, and its {@code resolved} closes nothing.
   */
  @Test
  void anOlderCodeFindingThatQuotesSomethingElseIsHeldWithoutAsking() {
    for (var older :
        List.of(DescriptionClaimsTest.INPUT_DESCRIPTION, DescriptionClaimsTest.CODE_MESSAGE)) {
      var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
      rounds.round(List.of(older));
      rounds.round(List.of(CODE));
      rounds.prText = DescriptionClaimsTest.PR_TEXT;
      rounds.answer = answering("resolved", List.of(key(older)));
      var ctx = rounds.context(List.of());

      var third = rounds.round(List.of());

      var at = older.title() + ": " + third.previousStatuses();
      assertEquals(
          List.of(CODE),
          FollowUpAnalyzer.priorListing(
                  ctx, ctx::lineResolver, FollowUpRounds.BOT, DescriptionClaimsTest.PR_TEXT)
              .findings(),
          at);
      assertTrue(third.earlierRoundCloses().isEmpty(), at);
      assertTrue(openTitles(rounds).contains(older.title()), at);
    }
  }

  /**
   * L3-V1-02: a race an older round raised, which a maintainer answered on its thread by asserting
   * the premise the finding refutes. Its file is unchanged, and the model reports it resolved. The
   * reply is re-checked as before #1701 (#947): the finding is held under the re-check's note,
   * never closed by the model's word. For a finding about the PR text, the model's {@code resolved}
   * coming first is intended ({@link
   * #aWritersReplyDoesNotTurnTheFixedDescriptionFindingIntoADecline}).
   */
  @Test
  void anOlderCodeFindingAnsweredOnItsThreadKeepsTheDeclineReCheck() {
    var race = DescriptionClaimsTest.RACE;
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.prText = DescriptionClaimsTest.PR_TEXT;
    rounds.round(List.of(race));
    rounds.round(List.of(CODE));
    rounds.reply(race, "Handlers are single-threaded here, so there is no race.");
    rounds.answer = answering("resolved", List.of(key(race)));
    var ctx = rounds.context(List.of());
    var guarded = rounds.guarded(ctx, List.of());
    // The round reviewed the file the race is on, so the decline is weighed against that code.
    var plan =
        DiffBudgetPlanner.BudgetPlan.builder(
                List.of(
                    new DiffBudgetPlanner.DiffBatch(
                        "--- src/Server.java\n+    count++;\n",
                        List.of(
                            GitHubPullRequestClient.FileDiff.builder("src/Server.java")
                                .status("modified")
                                .additions(1)
                                .changes(1)
                                .patch("@@ -55 +55 @@\n+    count++;")
                                .build()),
                        10)),
                true)
            .build();

    var third =
        new VerdictBuilder(
                new PrSummaryGenerator(false),
                new FollowUpAnalyzer(TestMappers.strict()),
                FollowUpRounds.BOT,
                BlockingStrictness.BALANCED)
            .build(
                ctx,
                guarded,
                new CiStatusEvaluator.CiEvaluation(List.of(), false),
                plan,
                new VerdictBuilder.RoundSources(
                    "",
                    CiFailureCitations.NONE,
                    new VerdictBuilder.LinkedIssueContext("", BaseCodeCitations.NONE),
                    VerdictBuilder.CheckedInputs.EMPTY,
                    null,
                    null,
                    DescriptionClaimsTest.PR_TEXT));

    var status =
        third.previousStatuses().stream()
            .filter(s -> s.fromEarlierRound() && race.equals(s.earlierRound().finding()))
            .findFirst()
            .orElseThrow(() -> new AssertionError(third.previousStatuses().toString()));
    assertEquals("unresolved", status.status(), status.toString());
    assertTrue(status.note().startsWith(RebuttalContradiction.NOTE_LEAD_IN), status.note());
    assertTrue(third.earlierRoundCloses().isEmpty(), third.previousStatuses().toString());
  }

  /**
   * L3-V1-06: an older round also stored the description finding one line down, under the same
   * title. The answered list reads a finding by its file and title, so it listed that copy, with
   * the numbered finding's own thread replies, as answered and not to be reported on. A finding the
   * listing numbers leaves the answered list by that list's own identity.
   */
  @Test
  void aSameTitleCopyOfANumberedFindingIsNotListedAsAnswered() {
    var copy =
        ReviewResponse.Finding.builder()
            .risk(FINDING.risk())
            .confidence(FINDING.confidence())
            .file(FINDING.file())
            .line(21)
            .title(FINDING.title())
            .description(FINDING.description())
            .build();
    var older =
        List.of(
            ReviewResponse.builder().findings(List.of(copy)).build(),
            ReviewResponse.builder().findings(List.of(FINDING)).build());
    var listing = new PriorListing(List.of(CODE, FINDING), List.of(0, 2), 1);
    var root =
        GitHubReviewClient.PullRequestComment.builder(1L)
            .path(FINDING.file())
            .body(
                "**"
                    + FINDING.title()
                    + "**\n\n"
                    + SuggestionFormatter.findingMarker(
                        1, FINDING.file(), FINDING.line(), FINDING.title()))
            .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"))
            .build();
    var reply =
        GitHubReviewClient.PullRequestComment.builder(2L)
            .inReplyToId(1L)
            .path(FINDING.file())
            .body(REPLY)
            .user(new GitHubReviewClient.ReviewResponse.User("maintainer"))
            .authorAssociation("OWNER")
            .build();

    var text =
        new FollowUpAnalyzer(TestMappers.strict())
            .buildPreviousFindingsContext(
                List.of(CODE),
                true,
                List.of(),
                new FollowUpAnalyzer.ReplyThreads(
                    List.of(root, reply), FollowUpRounds.BOT, KnownWriters.ALL),
                FollowUpAnalyzer.withoutNumbered(older, listing),
                Set.of(),
                List.of());

    assertFalse(text.contains("Answered in earlier rounds"), text);
    var numbered = FollowUpAnalyzer.formatEarlierListed(listing);
    assertTrue(numbered.contains("pom.xml:20"));
    // The numbered finding is shown without the reply on its thread.
    var replied = REPLY.substring(0, REPLY.indexOf(':'));
    assertFalse(text.contains(replied), text);
    assertFalse(numbered.contains(replied), numbered);
  }

  /** The loader lists from the request's text and the pipeline from the fenced prompt's. */
  @Test
  void theLoaderAndThePipelineListFromTheSameText() {
    var text = PromptSections.prContext(PR_TITLE, body(FIXED));

    assertEquals(text, PromptTemplateEscaper.unfence(PromptTemplateEscaper.fence(text)));
  }
}
