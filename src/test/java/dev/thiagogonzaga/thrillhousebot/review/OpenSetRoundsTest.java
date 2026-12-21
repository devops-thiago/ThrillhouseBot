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

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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

  /** One defect, the missing body check in createUser, in ten wordings. */
  private static final String[] TITLES = {
    "req.body is dereferenced without a null check in createUser",
    "Handler crashes when the request body is missing",
    "Missing body validation lets an empty POST throw a TypeError",
    "POST /users throws on requests without a JSON body",
    "No guard for an undefined request body before reading user.id",
    "createUser reads user.id from a body that may be undefined",
    "Empty request body is not rejected before the id lookup",
    "TypeError on bodyless POST: user.id is read from undefined",
    "The users endpoint answers 500 instead of 400 when the payload is absent",
    "Body parser output is trusted without validation in the create route",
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
    "createUser looks up req.body.user.id straight away. With an empty POST the body parser leaves"
        + " req.body undefined, the lookup throws a TypeError and Express answers 500; reject the"
        + " request with a 400 first.",
    "A POST /users with no JSON body leaves req.body undefined, and createUser reads"
        + " req.body.user.id from it. The TypeError is not caught, so the server answers 500 where"
        + " a 400 is expected.",
    "When the payload is absent, req.body is undefined and createUser throws a TypeError on"
        + " req.body.user.id. Express turns that into a 500; the handler should validate the body"
        + " and answer 400.",
    "createUser trusts that the body parser set req.body. For a POST with no JSON body it did not,"
        + " and req.body.user.id throws a TypeError that Express reports as a 500 instead of a"
        + " 400.",
  };

  /** The line each wording is anchored on: within a re-raise's drift, and well beyond it. */
  private static final int[] NEAR = {32, 34, 31, 33, 35, 32, 33, 31, 34, 32};

  private static final int[] FAR = {32, 38, 27, 44, 21, 50, 56, 15, 62, 9};

  /** How many of the wordings the six-round tests raise. */
  private static final int SIX = 6;

  private static ReviewResponse.Finding wording(int k, int[] lines) {
    return wording(k, lines, "medium");
  }

  private static ReviewResponse.Finding wording(int k, int[] lines, String risk) {
    return finding(risk, "high", SERVER, lines[k], TITLES[k], DESCRIPTIONS[k]);
  }

  /** Every order of the first six wordings. */
  private static List<List<Integer>> orders() {
    var orders = new ArrayList<List<Integer>>();
    permute(new ArrayList<>(List.of(0, 1, 2, 3, 4, 5)), 0, orders);
    return orders;
  }

  private static void permute(List<Integer> items, int from, List<List<Integer>> out) {
    if (from == items.size()) {
      out.add(List.copyOf(items));
      return;
    }
    for (var i = from; i < items.size(); i++) {
      Collections.swap(items, from, i);
      permute(items, from + 1, out);
      Collections.swap(items, from, i);
    }
  }

  /**
   * How many threads one defect gets when the model raises it in six rounds, in the given wordings
   * in the given order: each round's copy goes through the open-thread guard over the copies kept
   * before it, each of which has its thread.
   */
  private static int threadsFor(List<Integer> order, int[] lines, String risk) {
    var kept = new ArrayList<ReviewResponse>();
    var threads = new ArrayList<GitHubReviewClient.PullRequestComment>();
    DiffLineResolver unchanged =
        new DiffLineResolver(
            Map.of(),
            List.of(SERVER),
            DiffLineResolver.HeadFiles.NONE,
            (round, path) -> DiffLineResolver.FileChange.UNCHANGED);
    for (var k : order) {
      var copy = wording(k, lines, risk);
      var response = ReviewResponse.builder().findings(List.of(copy)).build();
      var guarded =
          kept.isEmpty()
              ? response
              : FollowUpAnalyzer.withoutOpenThreadDuplicates(
                  response, kept.reversed(), threads, unchanged, Map.of(), FollowUpRounds.BOT);
      kept.add(guarded);
      if (!guarded.findings().isEmpty()) {
        threads.add(
            GitHubReviewClient.PullRequestComment.builder(1000L + threads.size())
                .path(SERVER)
                .body(
                    "**"
                        + copy.title()
                        + "**\n\n"
                        + SuggestionFormatter.findingMarker(1, SERVER, copy.line(), copy.title()))
                .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"))
                .build());
      }
    }
    return threads.size();
  }

  /**
   * How many threads one defect gets when the model raises it again in each of six rounds, reworded
   * every time, a line or two away or up to 18 lines from the first anchor: the most any of the 720
   * orders of the six wordings ends with. A MEDIUM copy is dropped on resemblance within the
   * window, so six wordings end as two or three threads (ten wordings far apart reach five). A HIGH
   * copy is dropped only by identity, and no two wordings are identical, so every wording gets its
   * thread: the count is the number of wordings. That is the accepted cost of never dropping a
   * finding that can block on resemblance.
   */
  @ParameterizedTest
  @CsvSource({"medium, true, 2", "medium, false, 3", "high, true, 6", "high, false, 6"})
  void aDefectRaisedAgainEveryRoundGetsAThreadPerWordingOnlyAtABlockingGrade(
      String risk, boolean near, int most) {
    var lines = near ? NEAR : FAR;

    var threads = orders().stream().mapToInt(order -> threadsFor(order, lines, risk)).max();

    assertEquals(720, orders().size());
    assertEquals(most, threads.orElseThrow());
  }

  /**
   * At a blocking grade the count grows with the number of wordings, whatever the order: six, eight
   * or ten wordings are six, eight or ten threads, near the first anchor or far from it.
   */
  @ParameterizedTest
  @CsvSource({"high, 6", "high, 8", "high, 10", "critical, 6", "critical, 8", "critical, 10"})
  void aBlockingDefectGetsAThreadForEveryWording(String risk, int wordings) {
    var written = IntStream.range(0, wordings).boxed().toList();
    for (var lines : List.of(NEAR, FAR)) {
      for (var order : List.of(written, written.reversed())) {
        assertEquals(wordings, threadsFor(order, lines, risk));
      }
    }
  }

  /** The same six rounds through the whole pipeline, in the order written: nothing leaves. */
  @ParameterizedTest
  @CsvSource({"medium, 2", "high, 6"})
  void theThreadsOfADefectRaisedAgainAllStayListed(String risk, int threads) {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    for (var k = 0; k < SIX; k++) {
      rounds.round(List.of(wording(k, NEAR, risk)));
    }
    rounds.round(List.of());
    rounds.round(List.of());

    assertEquals(threads, rounds.threadsOn(SERVER));
    assertEquals(threads, rounds.open().size());
  }

  /**
   * The window at its edge, for a MEDIUM copy that matches on shared content alone: a repeat one
   * line inside the window and on it, another finding one line beyond. A HIGH copy with the same
   * text is no repeat at any of the three distances.
   */
  @Test
  void aMediumCopyThatOnlySharesContentIsARepeatUpToTheWindowAndAHighOneNever() {
    var first = wording(0, NEAR);
    var other =
        IntStream.range(1, SIX)
            .filter(
                k ->
                    FollowUpAnalyzer.isSameFinding(wording(k, NEAR), first)
                        && !DefectIdentity.sameDefect(wording(k, NEAR), first))
            .findFirst()
            .orElseThrow();
    var window = FollowUpAnalyzer.REPEAT_WINDOW;
    assertEquals(9, window);
    for (var distance : List.of(window - 1, window, window + 1)) {
      var medium =
          finding(
              "medium",
              "high",
              SERVER,
              first.line() + distance,
              TITLES[other],
              DESCRIPTIONS[other]);
      var high =
          finding(
              "high", "high", SERVER, first.line() + distance, TITLES[other], DESCRIPTIONS[other]);
      assertTrue(FollowUpAnalyzer.isSameFinding(medium, first));
      assertFalse(DefectIdentity.sameDefect(medium, first));

      assertEquals(distance <= window, FollowUpAnalyzer.isRepeat(medium, first), "at " + distance);
      assertFalse(FollowUpAnalyzer.isRepeat(high, first), "at " + distance);
    }
    // A MEDIUM copy beyond the window is still a repeat when the anchored test confirms it.
    var restated =
        finding(
            "medium", "high", SERVER, first.line() + window + 30, first.title(), DESCRIPTIONS[0]);
    assertTrue(DefectIdentity.sameDefect(restated, first));
    assertTrue(FollowUpAnalyzer.isRepeat(restated, first));
  }

  /**
   * The maintainer answers once, for a MEDIUM or LOW finding. A reply on the defect's thread
   * settles that thread, and a copy the model raises afterwards in other words is dropped before it
   * is posted, so there is no second thread to answer. At HIGH or CRITICAL the reworded copy is
   * posted and has to be answered again: only the same title or the same quoted code is a repeat.
   */
  @Test
  void aDefectAnsweredOnItsThreadIsNotPostedAgainInOtherWords() {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.modelReports = false;
    rounds.round(List.of(wording(0, NEAR)));
    rounds.reply(wording(0, NEAR), "Declining: the body parser always sets req.body, see app.js.");
    var again =
        IntStream.range(1, SIX)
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
            new FollowUpAnalyzer(TestMappers.strict()),
            FollowUpRounds.BOT,
            config);
    var copy =
        finding("low", "high", ITEM.file(), ITEM.line() + 1, ITEM.title(), ITEM.description());
    assertTrue(DefectIdentity.sameDefect(copy, ITEM));
    var rounds = new FollowUpRounds(capped, BlockingStrictness.BALANCED);
    rounds.round(List.of(ITEM));
    var raised = List.of(OTHER, copy);
    var ctx = rounds.context(raised);

    var result = rounds.round(raised);

    var setToPost =
        ManifestThreads.announced(
            result,
            ctx.lineResolver(),
            () -> 1,
            finding -> ManifestThreads.Presence.of(finding.postsInline()));
    var delta =
        FollowUpDeltaSummary.render(
                result,
                ctx.previousFindingsList(),
                finding -> setToPost.apply(finding) == ManifestThreads.Presence.PRESENT)
            .orElseThrow();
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
   * The grade is carried only while the finding stays open. A blocker a round closed and a later
   * round raised again at a lower grade is a new finding at that grade, and so is one closed and
   * raised again in the same round: a round closes before it raises. Both ways a round closes an
   * earlier finding are covered, its own status and the earlier round's close it records.
   */
  @Test
  void aBlockerThatWasClosedAndIsRaisedAgainLowerIsListedAtTheNewGrade() {
    var blocker = graded("high", "high");
    var again = graded("low", "high");
    var threads = new FollowUpAnalyzer.Threads(List.of(), FollowUpRounds.BOT, f -> false);
    var raised = ReviewResponse.builder().findings(List.of(blocker)).build();
    var resolved = List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"));
    var closed = ReviewResponse.builder().previousFindingsStatus(resolved).build();
    var raisedAgain = ReviewResponse.builder().findings(List.of(again)).build();
    var closedAndRaisedAgain =
        ReviewResponse.builder().findings(List.of(again)).previousFindingsStatus(resolved).build();
    var other = ReviewResponse.builder().findings(List.of(OTHER)).build();
    var recordedClosedAndRaisedAgain = raisedAgain.withClosedEarlierRound(List.of(blocker));

    assertTrue(
        FollowUpAnalyzer.listedAsEarlierCopy(List.of(raisedAgain, closed, raised), threads)
            .isEmpty());
    assertTrue(
        FollowUpAnalyzer.listedAsEarlierCopy(List.of(closedAndRaisedAgain, raised), threads)
            .isEmpty(),
        "closed by the round's own status and raised again in it");
    assertTrue(
        FollowUpAnalyzer.listedAsEarlierCopy(
                List.of(recordedClosedAndRaisedAgain, other, raised), threads)
            .isEmpty(),
        "closed as an earlier round's finding and raised again in the same round");
    assertEquals(
        blocker,
        FollowUpAnalyzer.listedAsEarlierCopy(List.of(raisedAgain, raised), threads).get(again));
    assertTrue(FollowUpAnalyzer.listedAsEarlierCopy(null, threads).isEmpty());
    // A copy that blocks wherever the earlier one does is the one listed.
    var worse = ReviewResponse.builder().findings(List.of(graded("critical", "high"))).build();
    assertTrue(FollowUpAnalyzer.listedAsEarlierCopy(List.of(worse, raised), threads).isEmpty());
  }

  /**
   * The close of an earlier round's finding, through the pipeline. Round one raises a HIGH that
   * GitHub refuses a thread, round two another finding in another file, so the HIGH is an earlier
   * round's finding from then on. The file is pushed, and round three's model reports the HIGH
   * resolved and raises the same file, line and title again as LOW. One entry for it, LOW, in that
   * round and the rounds after: the round closed the blocker before it raised the copy.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void anEarlierRoundsBlockerResolvedAndRaisedAgainLowerStaysAtTheLowerGrade(
      BlockingStrictness mode) {
    for (var reports : List.of(true, false)) {
      var blocker = graded("high", "high");
      var again = graded("low", "high");
      var other =
          finding("low", "high", "src/b.js", 3, "Unused import of lodash", "Never referenced.");
      var rounds = new FollowUpRounds(mode);
      rounds.gitHubAccepts = f -> !f.equals(blocker);
      rounds.round(List.of(blocker));
      rounds.round(List.of(other));
      rounds.push(ITEM.file());
      rounds.answer =
          statuses ->
              statuses.stream()
                  .map(
                      s ->
                          FollowUpRounds.key(blocker).equals(s.key())
                              ? new ReviewResponse.PreviousFindingStatus(
                                  s.id(), "resolved", "fixed in the push", s.key())
                              : s)
                  .toList();
      var third = rounds.round(List.of(again));
      assertEquals(
          1, third.previousCount("resolved"), mode + " " + reports + third.previousStatuses());
      rounds.answer = statuses -> statuses;
      rounds.modelReports = reports;
      for (var later = 0; later < 2; later++) {
        rounds.round(List.of());

        var grades =
            rounds.open().stream()
                .filter(f -> f.title().equals(ITEM.title()))
                .map(Finding::risk)
                .toList();
        assertEquals(List.of(RiskLevel.LOW), grades, mode + " " + reports);
      }
    }
  }

  /**
   * The same through the pipeline: round one posts a HIGH, the file is pushed, and round two's
   * model reports it resolved and raises the same file, line and title again as LOW. One entry,
   * LOW, and it stays that in the rounds after: nothing brings back the grade a status closed.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void aBlockerResolvedAndRaisedAgainLowerInOneRoundStaysAtTheLowerGrade(BlockingStrictness mode) {
    for (var reports : List.of(true, false)) {
      var blocker = graded("high", "high");
      var again = graded("low", "high");
      var rounds = new FollowUpRounds(mode);
      rounds.round(List.of(blocker));
      rounds.push(ITEM.file());
      rounds.answer =
          statuses ->
              statuses.stream()
                  .map(
                      s ->
                          new ReviewResponse.PreviousFindingStatus(
                              s.id(), "resolved", "fixed in the push", s.key()))
                  .toList();
      var second = rounds.round(List.of(again));
      assertEquals(
          1, second.previousCount("resolved"), mode + " " + reports + second.previousStatuses());
      rounds.answer = statuses -> statuses;
      rounds.modelReports = reports;
      for (var later = 0; later < 2; later++) {
        var result = rounds.round(List.of());

        assertEquals(1, rounds.open().size(), mode + " " + reports);
        assertEquals(RiskLevel.LOW, rounds.open().get(0).risk(), mode + " " + reports);
        assertEquals(ReviewState.COMMENT, result.reviewState(), mode + " " + reports);
      }
    }
  }

  /**
   * "Blocks under some mode" is every mode, each of which blocks something the others do not, and
   * the double-check rule is for an item only.
   */
  @ParameterizedTest
  @CsvSource({
    "high, high, high, low, true", // blocks under BALANCED only before the re-raise
    "high, medium, medium, medium, true", // under STRICT only
    "critical, high, high, high, true", // under LENIENT only, of the two copies
    "medium, high, low, high, false", // rated for a thread, never an item: the later copy
    "medium, low, low, high, true", // an item whose lower copy got no thread
    "low, low, medium, high, false" // a re-raise at a higher rating
  })
  void theEarlierCopyIsListedOnlyWhenItBlocksOrIsTheItem(
      String risk, String confidence, String riskAgain, String confidenceAgain, boolean earlier) {
    var first = graded(risk, confidence);
    var again = graded(riskAgain, confidenceAgain);
    var threads = new FollowUpAnalyzer.Threads(List.of(), FollowUpRounds.BOT, f -> false);

    var listedAs =
        FollowUpAnalyzer.listedAsEarlierCopy(
            List.of(
                ReviewResponse.builder().findings(List.of(again)).build(),
                ReviewResponse.builder().findings(List.of(first)).build()),
            threads);

    assertEquals(earlier ? first : null, listedAs.get(again));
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
