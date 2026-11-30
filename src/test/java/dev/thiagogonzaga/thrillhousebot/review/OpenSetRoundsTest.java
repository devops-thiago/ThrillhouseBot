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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Rounds fed forward ({@link FollowUpRounds}): what one defect raised again and again costs in
 * threads, what one maintainer reply settles, what happens to a double-check item when the thread
 * raised for it never lands, and how long a verdict takes on a large pull request.
 */
class OpenSetRoundsTest {

  private static final String SERVER = "src/server.js";

  /** One defect, the missing body check in createUser, in six wordings. */
  private static final String[] TITLES = {
    "req.body is dereferenced without a null check in createUser",
    "Handler crashes when the request body is missing",
    "Missing body validation lets an empty POST throw a TypeError",
    "POST /users throws on requests without a JSON body",
    "No guard for an undefined request body before reading user.id",
    "createUser reads user.id from a body that may be undefined",
  };

  private static final String[] DESCRIPTIONS = {
    "createUser reads req.body.user.id on line 32 with no check that req.body exists. A POST with"
        + " no JSON body, or with a content type the body parser skips, leaves req.body undefined"
        + " and the handler throws a TypeError, which Express turns into a 500.",
    "When a client sends POST /users without a body the body parser leaves req.body undefined."
        + " createUser then evaluates req.body.user.id and throws a TypeError, so the request ends"
        + " in a 500 instead of a 400 validation error.",
    "Nothing validates the request body before createUser uses it. An empty POST makes req.body"
        + " undefined, and reading req.body.user.id throws a TypeError. The handler should reject"
        + " the request with a 400 when the body is missing.",
    "A request to POST /users that carries no JSON body reaches createUser with req.body"
        + " undefined. The first property access, req.body.user.id, throws a TypeError and the"
        + " server answers 500. Validate the body and return 400.",
    "createUser assumes the body parser always sets req.body. For an empty POST it is undefined,"
        + " so req.body.user.id throws a TypeError before any validation runs and the caller gets"
        + " a 500.",
    "The handler dereferences req.body.user.id although req.body may be undefined when the POST"
        + " has no JSON body. The TypeError propagates to Express and becomes a 500; a guard"
        + " returning 400 is missing.",
  };

  /** The line each wording is anchored on: within a re-raise's drift, and well beyond it. */
  private static final int[] NEAR = {32, 34, 31, 33, 35, 32};

  private static final int[] FAR = {32, 38, 27, 44, 21, 50};

  private static ReviewResponse.Finding wording(int k, int[] lines) {
    return finding("medium", "high", SERVER, lines[k], TITLES[k], DESCRIPTIONS[k]);
  }

  /**
   * Threads per defect do not grow round over round. The model raises one defect again in each of
   * six rounds, reworded every time, a line or two away or far from the first anchor. The guard
   * cannot recognize every rewording of a far copy without also dropping other defects, so the
   * ceiling is not one; it is pinned here, and two silent rounds after the last raise add nothing.
   * Judged by the anchored test alone the same six rounds posted five threads.
   */
  @ParameterizedTest
  @CsvSource({"true, 2", "false, 3"})
  void aDefectRaisedAgainEveryRoundStopsGettingNewThreads(boolean near, int ceiling) {
    var lines = near ? NEAR : FAR;
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    var threads = new ArrayList<Long>();
    for (var k = 0; k < TITLES.length; k++) {
      rounds.round(List.of(wording(k, lines)));
      threads.add(rounds.threadsOn(SERVER));
    }
    rounds.round(List.of());
    rounds.round(List.of());

    assertEquals(ceiling, rounds.threadsOn(SERVER), "threads after each round: " + threads);
    assertEquals(ceiling, rounds.open().size());
  }

  /**
   * The maintainer answers once. A reply on the defect's thread settles that thread, and a copy the
   * model raises afterwards in other words is dropped before it is posted, so there is no second
   * thread to answer.
   */
  @Test
  void aDefectAnsweredOnItsThreadIsNotPostedAgainInOtherWords() {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.modelReports = false;
    rounds.round(List.of(wording(0, NEAR)));
    rounds.reply(wording(0, NEAR), "Declining: the body parser always sets req.body, see app.js.");
    var again =
        IntStream.range(1, TITLES.length)
            .mapToObj(k -> wording(k, NEAR))
            .filter(copy -> FollowUpAnalyzer.isRepeat(copy, wording(0, NEAR)))
            .findFirst()
            .orElseThrow();

    var result = rounds.round(List.of(again));

    assertEquals(1, rounds.threadsOn(SERVER));
    assertTrue(result.findings().isEmpty());
    assertTrue(rounds.open().isEmpty());
    assertEquals(1, result.previousCount("justified"));
  }

  /**
   * What one reply does not settle: a copy that was already posted on its own thread before the
   * maintainer answered. It is another entry, and stays open until it is answered or fixed.
   */
  @Test
  void aCopyPostedBeforeTheReplyKeepsItsOwnThreadOpen() {
    var first = wording(0, FAR);
    var second = wording(1, FAR);
    assertFalse(FollowUpAnalyzer.isRepeat(second, first));
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.round(List.of(first));
    rounds.round(List.of(second));
    rounds.round(List.of(finding("low", "high", "src/util.js", 5, "Unused import", "Not used.")));
    rounds.reply(first, "Declining: the body parser always sets req.body, see app.js.");

    var result = rounds.round(List.of());

    assertEquals(1, result.previousCount("justified"));
    assertEquals(
        List.of("src/server.js:38", "src/util.js:5"),
        rounds.open().stream().map(f -> f.file() + ":" + f.line()).sorted().toList());
  }

  private static final ReviewResponse.Finding ITEM =
      finding(
          "medium",
          "low",
          "src/a.js",
          10,
          "Timeout value is never validated",
          "The timeout read from the request is passed to setTimeout with no bounds check.");

  /** The item raised again under its own file, line and title, rated for a thread and lower. */
  private static final ReviewResponse.Finding COPY =
      finding("low", "high", ITEM.file(), ITEM.line(), ITEM.title(), ITEM.description());

  private static final ReviewResponse.Finding OTHER =
      finding("low", "high", "src/util.js", 5, "Unused import", "The import is never used.");

  /**
   * A double-check item raised again with the same file, line and title, rated lower, and GitHub
   * refuses the thread. The copy and the item are one stored finding to every later round, and the
   * copy is the one a replay keeps, so the defect read LOW with no thread for good. It is listed as
   * the item it was, at its own grade, in every round after the post, whichever way the model
   * answers.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void anItemWhoseSameKeyCopyGotNoThreadComesBackAtItsOwnGrade(BlockingStrictness mode) {
    for (var reports : List.of(true, false)) {
      var rounds = new FollowUpRounds(mode);
      rounds.modelReports = reports;
      rounds.gitHubAccepts = f -> f != COPY;
      rounds.round(List.of(ITEM));
      rounds.round(List.of(OTHER));
      rounds.round(List.of(COPY));
      for (var later = 0; later < 3; later++) {
        rounds.round(List.of());

        var entry = rounds.open().stream().filter(f -> f.file().equals(ITEM.file())).toList();
        assertEquals(1, entry.size(), "reports=" + reports);
        assertEquals(RiskLevel.MEDIUM, entry.get(0).risk());
        assertFalse(entry.get(0).postsInline(), "listed as the item, which has no thread");
      }
    }
  }

  /** The same rounds with the thread posted: the thread carries the item, at the thread's grade. */
  @Test
  void anItemWhoseSameKeyCopyGotItsThreadIsListedAsTheThread() {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.round(List.of(ITEM));
    rounds.round(List.of(OTHER));
    rounds.round(List.of(COPY));
    rounds.round(List.of());

    var entry = rounds.open().stream().filter(f -> f.file().equals(ITEM.file())).toList();
    assertEquals(1, entry.size());
    assertEquals(RiskLevel.LOW, entry.get(0).risk());
    assertTrue(entry.get(0).postsInline());
  }

  /**
   * The comment cap is known when the verdict is built. A copy that falls past it is not set to get
   * a thread, so in the posting round itself it does not carry the item: the delta names no thread
   * as posted for an earlier item, and the item keeps its grade.
   */
  @Test
  void aCopyPastTheCommentCapDoesNotCarryTheItemInThePostingRound() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(review);
    when(review.ciGating()).thenReturn("strict");
    when(review.blockingStrictness()).thenReturn("balanced");
    when(review.maxReviewComments()).thenReturn(1);
    var capped =
        new VerdictBuilder(
            new PrSummaryGenerator(false),
            new FollowUpAnalyzer(new ObjectMapper()),
            FollowUpRounds.BOT,
            config);
    var copy =
        finding("low", "high", ITEM.file(), ITEM.line() + 1, ITEM.title(), ITEM.description());
    assertTrue(DefectIdentity.sameDefect(copy, ITEM));
    var rounds = new FollowUpRounds(capped);
    rounds.round(List.of(ITEM));
    var raised = List.of(OTHER, copy);
    var ctx = rounds.context(raised);

    var result = rounds.round(raised);

    var setToPost = ManifestThreads.announced(result, ctx.lineResolver(), () -> 1);
    var delta =
        FollowUpDeltaSummary.render(result, ctx.previousFindingsList(), setToPost).orElseThrow();
    assertFalse(delta.contains("now posted as threads"), delta);
    assertTrue(
        rounds.open().stream()
            .anyMatch(f -> f.line() == ITEM.line() && f.risk() == RiskLevel.MEDIUM),
        rounds.open().toString());
    // Under a cap that leaves room, the same round carries the item and says so.
    var roomy = new FollowUpRounds(BlockingStrictness.BALANCED);
    roomy.round(List.of(ITEM));
    var carried = roomy.round(raised);
    assertTrue(
        FollowUpDeltaSummary.render(carried, List.of(ITEM), Finding::postsInline)
            .orElseThrow()
            .contains("- **Earlier double-check items now posted as threads:** 1"));
  }

  /**
   * The displayed counts are the statuses. Two entries that read as one defect leave in one round,
   * one declined on its thread and reported justified by the model, the other cleared by a {@code
   * resolved} on its own thread: one justified and one resolved. The resolved one used to go
   * uncounted, as a repeat of the other's close, so two findings left with one counted.
   */
  @Test
  void twoEntriesClosedInOneRoundAreBothCounted() {
    var description =
        "createUser reads req.body.user.id with no check that req.body exists, so an empty POST"
            + " throws a TypeError and the server answers 500.";
    var older = finding("low", "high", SERVER, 32, "Missing null check on req.body", description);
    var newer =
        finding(
            "critical",
            "high",
            SERVER,
            33,
            "Missing null check on req.body crashes the server",
            description);
    assertTrue(DefectIdentity.sameDefect(newer, older));
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.round(List.of(older));
    rounds.round(List.of(newer));
    rounds.round(List.of());
    rounds.reply(newer, "Declining: the body parser always sets req.body, see app.js.");
    rounds.reply(newer, "Still declining, same reason.");
    rounds.reply(older, "@thrillhousebot resolved");
    rounds.answer =
        statuses ->
            statuses.stream()
                .map(
                    s ->
                        s.id() == 1
                            ? new ReviewResponse.PreviousFindingStatus(
                                1, "justified", "maintainer declined", s.key())
                            : s)
                .toList();

    var result = rounds.round(List.of());

    assertTrue(rounds.open().isEmpty());
    assertEquals(1, result.previousCount("justified"));
    assertEquals(1, result.previousCount("resolved"));
  }

  private static ReviewResponse.Finding graded(String risk, String confidence) {
    return finding(risk, confidence, ITEM.file(), ITEM.line(), ITEM.title(), ITEM.description());
  }

  /**
   * A re-raise at a lower grade never erases an open blocker. Round one raises a HIGH at high
   * confidence, round two the same file, line and title as MEDIUM, round three as LOW, round four
   * nothing. No thread lands, so nothing stops the copies from being stored, and each is the one a
   * replay keeps: the verdict fell to a comment in round three with nothing resolved, declined or
   * changed. The grade that blocks is carried until a status closes the finding, here the
   * maintainer's own {@code resolved}.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void aBlockerRaisedAgainAtFallingGradesStillBlocksUntilItIsClosed(BlockingStrictness mode) {
    for (var reports : List.of(true, false)) {
      var rounds = new FollowUpRounds(mode);
      rounds.modelReports = reports;
      rounds.gitHubAccepts = f -> false;
      var first = rounds.round(List.of(graded("high", "high"))).reviewState();
      assertEquals(
          mode == BlockingStrictness.LENIENT ? ReviewState.COMMENT : ReviewState.REQUEST_CHANGES,
          first);
      for (var again : List.of(graded("medium", "low"), graded("low", "low"))) {
        assertEquals(first, rounds.round(List.of(again)).reviewState(), mode + " " + reports);
      }
      assertEquals(first, rounds.round(List.of()).reviewState(), mode + " " + reports);
      assertEquals(1, rounds.open().size());
      assertEquals(RiskLevel.HIGH, rounds.open().get(0).risk());

      rounds.say("@thrillhousebot resolved `" + ITEM.file() + ":10` — " + ITEM.title());
      var closed = rounds.round(List.of());

      assertTrue(rounds.open().isEmpty());
      assertEquals(1, closed.previousCount("resolved"));
    }
  }

  /**
   * The grade is carried only while the finding stays open. A blocker a round resolved and a later
   * round raised again at a lower grade is a new finding at that grade.
   */
  @Test
  void aBlockerThatWasClosedAndIsRaisedAgainLowerIsListedAtTheNewGrade() {
    var blocker = graded("high", "high");
    var again = graded("low", "high");
    var threads = new FollowUpAnalyzer.Threads(List.of(), FollowUpRounds.BOT, f -> false);
    var raised = new ReviewResponse(List.of(blocker), List.of(), null);
    var closed =
        new ReviewResponse(
            List.of(),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed")),
            null);
    var raisedAgain = new ReviewResponse(List.of(again), List.of(), null);

    assertTrue(
        FollowUpAnalyzer.listedAsEarlierCopy(List.of(raisedAgain, closed, raised), threads)
            .isEmpty());
    assertEquals(
        blocker,
        FollowUpAnalyzer.listedAsEarlierCopy(List.of(raisedAgain, raised), threads).get(again));
    assertTrue(FollowUpAnalyzer.listedAsEarlierCopy(null, threads).isEmpty());
    // A copy that blocks wherever the earlier one does is the one listed.
    var worse = new ReviewResponse(List.of(graded("critical", "high")), List.of(), null);
    assertTrue(FollowUpAnalyzer.listedAsEarlierCopy(List.of(worse, raised), threads).isEmpty());
  }

  /** The reverse: a re-raise at a higher grade is taken, and blocks from the round it is raised. */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void aFindingRaisedAgainAtAHigherGradeTakesThatGrade(BlockingStrictness mode) {
    var rounds = new FollowUpRounds(mode);
    rounds.gitHubAccepts = f -> false;
    rounds.round(List.of(graded("low", "low")));
    rounds.round(List.of(graded("medium", "low")));
    rounds.round(List.of(graded("critical", "high")));

    var result = rounds.round(List.of());

    assertEquals(1, rounds.open().size());
    assertEquals(RiskLevel.CRITICAL, rounds.open().get(0).risk());
    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
  }

  /**
   * Whether a later finding has a thread is asked only of the pairs that are the same defect, and
   * answered from the thread keys read once per verdict. On 200 stored findings, half of them
   * double-check items, with 500 review comments, working out which items were replaced reads the
   * comment list once. It used to read it for every item against every later finding, before
   * knowing the two were one defect, which more than doubled the time of a verdict of this size.
   */
  @Test
  void theCommentsAreReadOnceToDecideWhichItemsWereReplaced() {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    var filler = "x".repeat(900);
    for (var round = 0; round < 10; round++) {
      var findings = new ArrayList<ReviewResponse.Finding>();
      for (var i = 0; i < 20; i++) {
        var n = round * 20 + i;
        findings.add(
            finding(
                "medium",
                i < 10 ? "low" : "high",
                "src/f" + n + ".js",
                10 + n,
                "The " + NOUNS[n % NOUNS.length] + " entry number " + n + " fails under load",
                "Detail " + n + " " + filler));
      }
      rounds.alreadyStored(findings);
    }
    rounds.padCommentsTo(500, "Some discussion " + filler);
    var raised = List.of(finding("low", "high", "src/new.js", 3, "A new unrelated thing", "New."));
    var ctx = rounds.context(raised);
    var reads = new AtomicInteger();
    var comments =
        new AbstractList<GitHubReviewClient.PullRequestComment>() {
          @Override
          public GitHubReviewClient.PullRequestComment get(int index) {
            return ctx.inlineComments().get(index);
          }

          @Override
          public int size() {
            return ctx.inlineComments().size();
          }

          @Override
          public Stream<GitHubReviewClient.PullRequestComment> stream() {
            reads.incrementAndGet();
            return ctx.inlineComments().stream();
          }
        };
    assertEquals(500, comments.size());

    var threads = new FollowUpAnalyzer.Threads(comments, FollowUpRounds.BOT, f -> true);
    var replaced = FollowUpAnalyzer.replacedPriors(ctx.priorAiResponses(), raised, threads);
    var replacedNow = FollowUpAnalyzer.replacedThisRound(ctx.priorAiResponses(), raised, threads);

    assertTrue(replaced.isEmpty());
    assertTrue(replacedNow.isEmpty());
    assertEquals(1, reads.get());
  }

  private static final String[] NOUNS = {
    "cache", "queue", "router", "parser", "worker", "socket", "buffer", "ledger", "mapper", "loader"
  };
}
