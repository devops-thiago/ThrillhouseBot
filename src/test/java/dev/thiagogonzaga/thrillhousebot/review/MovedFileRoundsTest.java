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

import static dev.thiagogonzaga.thrillhousebot.review.FollowUpRounds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A finding on a file a later push moves: in the pull request's own listing, or only between two of
 * its heads, as when the pull request adds the file or had moved it before. The finding stays under
 * the name the file had when it was raised.
 */
class MovedFileRoundsTest {

  private static final String BASE = "src/pay/Orders.java";
  private static final String FIRST = "src/billing/Orders.java";
  private static final String SECOND = "src/ledger/Orders.java";
  private static final String QUOTE = "count = count + 1;";
  private static final String FIXED = "count.incrementAndGet();";
  private static final String UNRELATED = "@@ -0,0 +10,1 @@\n+export(orders);";

  /** What the pull request does with the file. */
  enum Move {
    /** It adds the file, and a later push moves it. */
    ADDED_THEN_MOVED,
    /** The base branch has the file, and a later push moves it. */
    MOVED,
    /** It moves the file, and a later push moves it again. */
    MOVED_TWICE,
    /** It moves the file, and a later push moves it back. */
    MOVED_BACK,
    /**
     * It moves the file the base branch has at that name and adds another there, the one the
     * finding is on, and a later push moves that one: by its listing the first move is the only
     * one.
     */
    ADDED_AT_AN_OLD_NAME,
    /** It writes the file anew, so its listing shows no rename: one removed and one added. */
    WRITTEN_ANEW_THEN_MOVED,
    /** A later push gives the file another's name, and that one its own. */
    TRADED(true),
    /** A later push moves the file and leaves another at its name. */
    ANOTHER_LEFT_BEHIND(true),
    /** It adds the file, and a force-push moves it. */
    FORCE_PUSHED(true);

    /** Whether no comparison lists the move, so that only the file's blob tells of it. */
    private final boolean toldByItsBlobAlone;

    Move() {
      this(false);
    }

    Move(boolean toldByItsBlobAlone) {
      this.toldByItsBlobAlone = toldByItsBlobAlone;
    }
  }

  /** How GitHub lists the file after the push. */
  enum Listed {
    WITH_PATCH,
    TOO_LARGE,
    BINARY
  }

  enum Model {
    SILENT,
    UNRESOLVED,
    RESOLVED
  }

  /**
   * @param older whether a round on another defect comes between the finding and the move
   * @param rows whether the finding's row was written, with the blob its file had
   */
  record Case(Move move, Listed listed, Model model, boolean older, boolean rows) {

    /** Whether anything tells where the file went. */
    boolean isTraced(boolean edited) {
      return !move.toldByItsBlobAlone || (rows && !edited);
    }
  }

  static Stream<Case> cases() {
    var cases = new ArrayList<Case>();
    for (var move : Move.values()) {
      for (var listed : Listed.values()) {
        for (var model : Model.values()) {
          for (var older : List.of(false, true)) {
            cases.add(new Case(move, listed, model, older, true));
            cases.add(new Case(move, listed, model, older, false));
          }
        }
      }
    }
    return cases.stream();
  }

  private static ReviewResponse.Finding finding(String file, int line, String title, String quote) {
    return ReviewResponse.Finding.builder()
        .risk("critical")
        .confidence("high")
        .file(file)
        .line(line)
        .title(title)
        // It names its own file, which is no other file once that has a new name.
        .description(
            "What " + file.substring(file.lastIndexOf('/') + 1) + " does goes wrong at " + line)
        .suggestionOld(quote)
        .build();
  }

  private static final ReviewResponse.Finding OTHER =
      finding("src/Pool.java", 60, "The connection is never closed", "open();");

  /** The pull request up to the push that moves the file, and the finding raised before it. */
  private record Moved(FollowUpRounds pr, ReviewResponse.Finding race) {

    /** The finding's status in {@code result}. */
    String statusIn(ReviewResult result) {
      return result.previousStatuses().stream()
          .filter(
              status ->
                  key(race)
                      .equals(
                          key(
                              status.fromEarlierRound()
                                  ? status.earlierRound().finding()
                                  : pr.lastPrevious.get(status.id() - 1))))
          .map(ReviewResult.PreviousFindingStatus::status)
          .findFirst()
          .orElse("none");
    }

    void assertOpen(ReviewResult result) {
      assertEquals("unresolved", statusIn(result));
      assertNotEquals(ReviewState.APPROVE, result.reviewState());
      assertTrue(result.summaryMarkdown().contains(race.title()), result.summaryMarkdown());
    }
  }

  private static Moved moved(Case at, boolean edited, String code) {
    var pr = new FollowUpRounds(BlockingStrictness.BALANCED);
    pr.modelReports = at.model() != Model.SILENT;
    pr.checksRounds = at.rows();
    switch (at.move()) {
      case ADDED_AT_AN_OLD_NAME ->
          pr.patches.put(pr.movedAwayBefore(BASE, "src/kept/Orders.java"), UNRELATED);
      case WRITTEN_ANEW_THEN_MOVED -> {
        pr.inBase.add(BASE);
        pr.rewrite(BASE);
      }
      case TRADED -> {
        pr.push(SECOND);
        pr.patches.put(SECOND, UNRELATED);
      }
      case MOVED, MOVED_TWICE, MOVED_BACK -> pr.inBase.add(BASE);
      case ADDED_THEN_MOVED, ANOTHER_LEFT_BEHIND, FORCE_PUSHED -> {}
    }
    var raisedOn = BASE;
    if (at.move() == Move.MOVED_TWICE || at.move() == Move.MOVED_BACK) {
      pr.move(BASE, FIRST);
      raisedOn = FIRST;
    }
    var race = finding(raisedOn, 10, "The order counter is not atomic", QUOTE);
    pr.patches.put(BASE, "@@ -0,0 +10,1 @@\n+" + QUOTE);
    pr.patches.put(OTHER.file(), "@@ -0,0 +60,1 @@\n+open();");
    pr.push(BASE);
    pr.states.losesWrites = !at.rows();
    pr.round(List.of(race));
    if (at.older()) {
      pr.round(List.of(OTHER));
    }
    pr.states.losesWrites = false;
    if (at.model() == Model.RESOLVED) {
      pr.answer =
          statuses ->
              statuses.stream()
                  .map(
                      s ->
                          new ReviewResponse.PreviousFindingStatus(
                              s.id(),
                              key(race).equals(s.key()) ? "resolved" : "unresolved",
                              "n",
                              s.key()))
                  .toList();
    }
    if (edited) {
      pr.push(BASE);
    }
    if (at.move() == Move.TRADED) {
      pr.swap(BASE, SECOND);
    } else {
      pr.move(raisedOn, at.move() == Move.MOVED_BACK ? BASE : SECOND);
    }
    if (at.move() == Move.ANOTHER_LEFT_BEHIND) {
      pr.patches.put(pr.create(BASE), UNRELATED);
    }
    if (at.move() == Move.FORCE_PUSHED) {
      pr.forcePush();
    }
    pr.patches.put(BASE, "@@ -0,0 +10,1 @@\n+" + code);
    if (at.listed() == Listed.TOO_LARGE) {
      pr.tooLarge.add(BASE);
    } else if (at.listed() == Listed.BINARY) {
      pr.binary.add(BASE);
    }
    var now = at.move() == Move.MOVED_BACK ? BASE : SECOND;
    pr.headFiles = path -> path.equals(now) ? Optional.of(List.of(code)) : Optional.empty();
    return new Moved(pr, race);
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFindingOnAMovedFileWithTheSameContentStaysOpen(Case at) {
    var moved = moved(at, false, QUOTE);

    var result = moved.pr().round(List.of());

    if (at.isTraced(false)) {
      moved.assertOpen(result);
    }
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFindingOnAMovedAndEditedFileStaysOpenWhileItsCodeIsThere(Case at) {
    var moved = moved(at, true, QUOTE);

    var result = moved.pr().round(List.of());

    if (at.model() == Model.RESOLVED && at.listed() == Listed.WITH_PATCH) {
      assertEquals("resolved", moved.statusIn(result), "the model was given the change");
    } else if (at.isTraced(true)) {
      moved.assertOpen(result);
    }
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFindingOnAMovedAndEditedFileIsClosedOnceItsCodeIsGone(Case at) {
    var moved = moved(at, true, FIXED);

    var result = moved.pr().round(List.of());

    if (at.listed() == Listed.BINARY && !at.rows() && !at.move().toldByItsBlobAlone) {
      // Its edit is listed as a move alone, and no blob is stored that would tell.
      moved.assertOpen(result);
      return;
    }
    assertEquals(at.model() == Model.RESOLVED ? "resolved" : "superseded", moved.statusIn(result));
    assertFalse(moved.pr().states.openKeys().contains(key(moved.race())));
  }

  /**
   * The base branch has the file as the move back leaves it, so the pull request does not list it.
   * The edit of a file GitHub takes for binary is listed as a move alone, and only its blob tells.
   */
  @ParameterizedTest
  @EnumSource(Model.class)
  void aFindingOnAFileMovedBackOutOfThePullRequestIsReadThere(Model model) {
    for (var older : List.of(false, true)) {
      for (var edited : List.of(false, true)) {
        var at = new Case(Move.MOVED_BACK, Listed.BINARY, model, older, true);

        var there = moved(at, edited, QUOTE);
        there.pr().leavesTheListing(BASE);
        there.assertOpen(there.pr().round(List.of()));

        var unread = moved(at, edited, QUOTE);
        unread.pr().leavesTheListing(BASE);
        unread.pr().headFiles = DiffLineResolver.HeadFiles.NONE;
        unread.assertOpen(unread.pr().round(List.of()));
      }
      var gone = moved(new Case(Move.MOVED_BACK, Listed.BINARY, model, older, true), true, FIXED);
      gone.pr().leavesTheListing(BASE);
      assertEquals(
          model == Model.RESOLVED ? "resolved" : "superseded",
          gone.statusIn(gone.pr().round(List.of())));
    }
  }

  @ParameterizedTest
  @EnumSource(Listed.class)
  void aMaintainersReplyOnAMovedFindingIsWeighed(Listed listed) {
    for (var move : Move.values()) {
      for (var rows : move.toldByItsBlobAlone ? List.of(true) : List.of(true, false)) {
        var moved = moved(new Case(move, listed, Model.SILENT, false, rows), false, QUOTE);
        moved.pr().reply(moved.race(), "We only call this from one thread, so we leave it.");

        var result = moved.pr().round(List.of());

        assertEquals("justified", moved.statusIn(result), move + " rows=" + rows);
      }
    }
  }

  /** The finding the model raises again on the file under its new name. */
  private static ReviewResponse.Finding raisedAgain(Moved moved, String title) {
    var now = moved.pr().headFiles.lines(SECOND).isPresent() ? SECOND : BASE;
    return moved.race().toBuilder().file(now).title(title).build();
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFindingRaisedAgainUnderTheNewNameIsCountedOnce(Case at) {
    if (at.model() == Model.RESOLVED) {
      return;
    }
    for (var edited : List.of(false, true)) {
      var moved = moved(at, edited, QUOTE);

      var result = moved.pr().round(List.of(raisedAgain(moved, moved.race().title())));

      var where = at + " edited=" + edited;
      assertNotEquals(ReviewState.APPROVE, result.reviewState(), where);
      assertEquals(
          1,
          moved.pr().open().stream().filter(f -> f.title().equals(moved.race().title())).count(),
          where);
      if (at.isTraced(edited)) {
        assertEquals(List.of(), result.findings(), where);
        moved.assertOpen(result);
      }
    }
  }

  @ParameterizedTest
  @EnumSource(Move.class)
  void aFindingAMaintainerAnsweredIsNotRaisedAgainUnderTheNewName(Move move) {
    var at = new Case(move, Listed.WITH_PATCH, Model.SILENT, false, true);
    var title = "The order counter is not atomic";

    var replied = moved(at, false, QUOTE);
    replied.pr().reply(replied.race(), "We only call this from one thread, so we leave it.");
    assertEquals(
        List.of(), replied.pr().round(List.of(raisedAgain(replied, title))).findings(), "replied");

    var cleared = moved(at, false, QUOTE);
    cleared
        .pr()
        .say(
            "@thrillhousebot resolved "
                + cleared.race().file()
                + ":10 — "
                + cleared.race().title());
    cleared.pr().round(List.of());
    assertEquals(
        List.of(), cleared.pr().round(List.of(raisedAgain(cleared, title))).findings(), "cleared");
  }

  @ParameterizedTest
  @EnumSource(
      value = Move.class,
      names = {"TRADED", "ANOTHER_LEFT_BEHIND"})
  void aFindingOnAnotherFileAtTheOldNameIsAnotherFinding(Move move) {
    var moved = moved(new Case(move, Listed.WITH_PATCH, Model.SILENT, false, true), false, QUOTE);
    var there = moved.race().toBuilder().line(12).build();

    var result = moved.pr().round(List.of(there));

    assertEquals(1, result.findings().size());
    moved.assertOpen(result);
  }

  /** The rounds know the two by one key, so the one that is counted stays the one known by it. */
  @ParameterizedTest
  @EnumSource(
      value = Move.class,
      names = {"TRADED", "ANOTHER_LEFT_BEHIND"})
  void theSameFileLineAndTitleIsTheFindingThatIsOpenUnderThem(Move move) {
    var moved = moved(new Case(move, Listed.WITH_PATCH, Model.SILENT, false, true), false, QUOTE);

    var result = moved.pr().round(List.of(moved.race().toBuilder().build()));

    assertEquals(List.of(), result.findings());
    moved.assertOpen(result);
  }

  @Test
  void aSummaryItemRaisedAgainUnderTheNewNameIsListedOnce() {
    var pr = new FollowUpRounds(BlockingStrictness.BALANCED);
    var low =
        finding(BASE, 10, "The pool size may be read before it is set", QUOTE).toBuilder()
            .risk("medium")
            .confidence("low")
            .build();
    pr.patches.put(low.file(), "@@ -0,0 +10,1 @@\n+" + QUOTE);
    pr.push(low.file());
    pr.round(List.of(low));
    pr.move(low.file(), SECOND);

    var result = pr.round(List.of(low.toBuilder().file(SECOND).build()));

    assertEquals(List.of(), result.findings());
    assertEquals(1, pr.open().size());
  }

  /** A text file moved back out of the pull request and edited holds what the base branch has. */
  @ParameterizedTest
  @EnumSource(Listed.class)
  void aFindingOnAFileEditedOutOfThePullRequestIsClosedAsOnAnyFileThatLeavesIt(Listed listed) {
    var moved = moved(new Case(Move.MOVED_BACK, listed, Model.SILENT, false, true), true, QUOTE);
    moved.pr().leavesTheListing(BASE);

    var result = moved.pr().round(List.of());

    // The comparison counts no line of a file GitHub takes for binary, so that one is read.
    assertEquals(listed == Listed.BINARY ? "unresolved" : "superseded", moved.statusIn(result));
  }

  @Test
  void aFileWhoseContentStandsUnderTwoOtherNamesHoldsTheFinding() {
    var moved =
        moved(
            new Case(Move.FORCE_PUSHED, Listed.WITH_PATCH, Model.UNRESOLVED, false, true),
            false,
            QUOTE);
    moved.pr().copy(SECOND, "src/copy/Orders.java");

    moved.assertOpen(moved.pr().round(List.of()));
  }
}
