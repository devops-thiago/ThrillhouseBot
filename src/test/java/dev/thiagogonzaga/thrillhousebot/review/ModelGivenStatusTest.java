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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.JacksonException;

/**
 * The status of a previous finding is free text from the model. Only {@code resolved}, {@code
 * justified} and {@code unresolved} are the model's to give; {@code superseded} is the bot's own
 * conclusion that the flagged code left the diff. A model that answered it for a blocker whose file
 * no push touched had the answer stored, and every later round read the stored round as a close.
 */
class ModelGivenStatusTest {

  private static final String SERVER = "src/server.js";

  private static final ReviewResponse.Finding BLOCKER =
      finding(
          "critical",
          "high",
          SERVER,
          32,
          "req.body is dereferenced without a null check in createUser",
          "createUser reads req.body.user.id with no check that req.body exists, so a POST with no"
              + " JSON body throws a TypeError and the server answers 500.");

  private static final ReviewResponse.Finding ELSEWHERE =
      finding(
          "low",
          "high",
          "src/other.js",
          5,
          "Unused import of lodash",
          "The module imports lodash and never uses it, which adds 70 kB to the bundle.");

  private static final ReviewResponse.Finding SAME_FILE =
      finding(
          "medium",
          "high",
          SERVER,
          92,
          "Shutdown hook never closes the database pool",
          "process.on('SIGTERM') exits without awaiting pool.end(), so in-flight queries are cut.");

  private static UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> all(String status) {
    return statuses ->
        statuses.stream()
            .map(
                s ->
                    new ReviewResponse.PreviousFindingStatus(
                        s.id(), status, "The handler was rewritten.", s.key()))
            .toList();
  }

  /** What round two raises beside its answer, and how the model spells the answer. */
  static Stream<Arguments> secondRounds() {
    var shapes = List.of(List.<ReviewResponse.Finding>of(), List.of(ELSEWHERE), List.of(SAME_FILE));
    var spellings =
        Arrays.asList("superseded", "SUPERSEDED", " superseded ", "obsolete", " resolved ", null);
    var cases = new ArrayList<Arguments>();
    for (var raised : shapes) {
      for (var spelling : spellings) {
        cases.add(Arguments.of(raised, spelling));
      }
    }
    return cases.stream();
  }

  /**
   * Round one posts a CRITICAL on a thread nobody answers. A push changes another file, and round
   * two's model answers a status it may not give. The blocker stays open and the review keeps
   * requesting changes, in round two and in the rounds after it, whether the model then reports it
   * or says nothing: the stored round carries {@code unresolved}.
   */
  @ParameterizedTest
  @MethodSource("secondRounds")
  void aStatusTheModelMayNotGiveNeverClosesABlocker(
      List<ReviewResponse.Finding> raised, String spelling) {
    for (var mode : BlockingStrictness.values()) {
      for (var reports : List.of(true, false)) {
        var at = mode + " " + reports + " " + spelling + " " + raised.size();
        var rounds = new FollowUpRounds(mode);
        rounds.round(List.of(BLOCKER));
        rounds.push("README.md");
        rounds.answer = all(spelling);

        var second = rounds.round(raised);

        assertEquals(ReviewState.REQUEST_CHANGES, second.reviewState(), at);
        assertEquals(1, second.previousCount("unresolved"), at + second.previousStatuses());
        assertEquals(0, second.previousCount("superseded"), at);
        assertEquals(
            List.of("unresolved"),
            second
                .recordedResponse(ReviewResponse.builder().findings(raised).build())
                .previousFindingsStatus()
                .stream()
                .map(ReviewResponse.PreviousFindingStatus::status)
                .toList(),
            at);
        rounds.answer = statuses -> statuses;
        rounds.modelReports = reports;
        for (var later = 0; later < 3; later++) {
          var result = rounds.round(List.of());

          assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState(), at + " +" + later);
          assertTrue(
              rounds.open().stream().anyMatch(f -> f.title().equals(BLOCKER.title())),
              at + " +" + later);
        }
      }
    }
  }

  /** The note of a declined finding is written only by the bot itself; the rest is kept. */
  @Test
  void aStatusGivenUnderTheNoteOfADeclineLosesThatNoteAlone() {
    var note = FollowUpAnalyzer.conversationDeclinedNote(FollowUpRounds.BOT);
    var other = new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there", null);

    assertEquals(
        List.of(other, new ReviewResponse.PreviousFindingStatus(2, "justified", null, "aaaaaaaa")),
        FollowUpAnalyzer.asTheModelMayGive(
            List.of(
                other, new ReviewResponse.PreviousFindingStatus(2, "justified", note, "aaaaaaaa")),
            FollowUpRounds.BOT));
  }

  /** The model's note is kept with the status read as unresolved, and the echoed key with it. */
  @Test
  void onlyTheThreeStatusesAreReadAsGiven() {
    var given =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "Resolved", "fixed", "aaaaaaaa"),
            new ReviewResponse.PreviousFindingStatus(2, "JUSTIFIED", "declined", null),
            new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still there", null));
    var mixed = new ArrayList<>(given);
    mixed.add(new ReviewResponse.PreviousFindingStatus(4, "superseded", "moved", "bbbbbbbb"));

    assertSame(given, FollowUpAnalyzer.asTheModelMayGive(given, FollowUpRounds.BOT));
    assertNull(FollowUpAnalyzer.asTheModelMayGive(null, FollowUpRounds.BOT));
    var read = FollowUpAnalyzer.asTheModelMayGive(mixed, FollowUpRounds.BOT);
    assertEquals(given, read.subList(0, 3));
    assertEquals(
        new ReviewResponse.PreviousFindingStatus(4, "unresolved", "moved", "bbbbbbbb"),
        read.get(3));
  }

  /**
   * A round an earlier release stored with the model's {@code superseded} in it, for a finding
   * whose code never left the diff: the blocker is open again on the next round, in every mode,
   * whatever the stored round raised and whether the model now reports it.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void aSupersededTheModelWroteInAStoredRoundDoesNotCloseABlocker(BlockingStrictness mode) {
    for (var raised : List.of(List.<ReviewResponse.Finding>of(), List.of(ELSEWHERE))) {
      for (var reports : List.of(true, false)) {
        var at = mode + " " + reports + " " + raised.size();
        var rounds = new FollowUpRounds(mode);
        rounds.alreadyStored(List.of(BLOCKER));
        rounds.alreadyStored(
            ReviewResponse.builder()
                .findings(raised)
                .previousFindingsStatus(
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(
                            1, "superseded", "The handler was rewritten.", null)))
                .build());
        rounds.modelReports = reports;
        for (var later = 0; later < 2; later++) {
          var result = rounds.round(List.of());

          assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState(), at + " +" + later);
          assertTrue(
              rounds.open().stream().anyMatch(f -> f.title().equals(BLOCKER.title())),
              at + " +" + later);
        }
      }
    }
  }

  /**
   * The bot's own {@code superseded} still closes for good. The file leaves the diff, round two
   * counts the finding superseded once, and the rounds after neither hold nor count it again: the
   * stored status carries the bot's note through the stored JSON.
   */
  @Test
  void aSupersededTheBotWroteStaysAClose() throws JacksonException {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.round(List.of(BLOCKER));
    rounds.pushWithout(SERVER);

    var second = rounds.round(List.of());

    assertEquals(1, second.previousCount("superseded"), second.previousStatuses().toString());
    var stored = second.recordedResponse(ReviewResponse.builder().build());
    var mapper = TestMappers.strict();
    var read = mapper.readValue(mapper.writeValueAsString(stored), ReviewResponse.class);
    assertEquals(FollowUpAnalyzer.SUPERSEDED_NOTE, read.previousFindingsStatus().get(0).note());
    var first = ReviewResponse.builder().findings(List.of(BLOCKER)).build();
    assertEquals(Set.of(1), FollowUpAnalyzer.settledPreviousIds(List.of(read, first)));
    // The model says nothing about the finding in the rounds after.
    rounds.modelReports = false;
    for (var later = 0; later < 2; later++) {
      var result = rounds.round(List.of());

      assertEquals(ReviewState.APPROVE, result.reviewState());
      assertEquals(0, result.previousCount("superseded"));
      assertTrue(rounds.open().isEmpty());
    }
  }

  /**
   * A round an earlier release stored with the model's {@code superseded}, for a finding whose code
   * has since really left the diff: the bot's own check closes it, counts it superseded once, and
   * the round after neither holds nor counts it again.
   */
  @Test
  void aModelWrittenSupersededInAStoredRoundClosesOnceTheCodeReallyLeft() {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.alreadyStored(List.of(BLOCKER));
    rounds.alreadyStored(
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(
                        1, "superseded", "The handler was rewritten.", null)))
            .build());
    rounds.pushWithout(SERVER);
    rounds.modelReports = false;

    var first = rounds.round(List.of());
    var second = rounds.round(List.of());

    assertEquals(1, first.previousCount("superseded"), first.previousStatuses().toString());
    assertTrue(rounds.open().isEmpty());
    assertEquals(0, second.previousCount("superseded"), second.previousStatuses().toString());
    assertEquals(ReviewState.APPROVE, second.reviewState());
  }

  /**
   * One id answered twice. The entry that can be read is the model's answer; a second entry for the
   * id that cannot is dropped, wherever it sits, and does not come back as an {@code unresolved}
   * that outvotes it. Two entries that cannot be read are one {@code unresolved}.
   */
  @Test
  void anUnreadableSecondAnswerForAnIdIsDropped() {
    var resolved = new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed", "aaaaaaaa");
    var held = new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there", null);

    for (var word : Arrays.asList("superseded", " resolved ", "fixed", null)) {
      var again = new ReviewResponse.PreviousFindingStatus(1, word, "see above", "aaaaaaaa");
      var other = new ReviewResponse.PreviousFindingStatus(3, word, "first", null);
      var otherAgain = new ReviewResponse.PreviousFindingStatus(3, word, "second", null);

      assertEquals(
          List.of(resolved, held),
          FollowUpAnalyzer.asTheModelMayGive(List.of(resolved, again, held), FollowUpRounds.BOT),
          String.valueOf(word));
      assertEquals(
          List.of(resolved, held),
          FollowUpAnalyzer.asTheModelMayGive(List.of(again, resolved, held), FollowUpRounds.BOT),
          String.valueOf(word));
      assertEquals(
          List.of(new ReviewResponse.PreviousFindingStatus(3, "unresolved", "first", null)),
          FollowUpAnalyzer.asTheModelMayGive(List.of(other, otherAgain), FollowUpRounds.BOT),
          String.valueOf(word));
    }
  }

  /**
   * The same through the pipeline: the file is pushed, the model answers the blocker resolved and
   * adds a second entry for it that is not a status. The finding is resolved, once, the round
   * approves, and one status is stored. The second entry used to hold it open for a round as an
   * unresolved beside the resolved.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void aSecondUnreadableAnswerDoesNotHoldAFindingTheModelResolved(BlockingStrictness mode) {
    for (var word : List.of("superseded", " resolved ", "fixed")) {
      var rounds = new FollowUpRounds(mode);
      rounds.round(List.of(BLOCKER));
      rounds.push(SERVER);
      rounds.answer =
          statuses -> {
            var twice = new ArrayList<ReviewResponse.PreviousFindingStatus>();
            for (var s : statuses) {
              twice.add(
                  new ReviewResponse.PreviousFindingStatus(s.id(), "resolved", "fixed", s.key()));
              twice.add(new ReviewResponse.PreviousFindingStatus(s.id(), word, "moved", s.key()));
            }
            return twice;
          };

      var second = rounds.round(List.of());

      assertEquals(ReviewState.APPROVE, second.reviewState(), mode + " " + word);
      assertEquals(1, second.previousCount("resolved"), second.previousStatuses().toString());
      assertEquals(0, second.previousCount("unresolved"), second.previousStatuses().toString());
      assertEquals(
          List.of("resolved"),
          second
              .recordedResponse(ReviewResponse.builder().build())
              .previousFindingsStatus()
              .stream()
              .map(ReviewResponse.PreviousFindingStatus::status)
              .toList());
    }
  }

  /**
   * The note the bot writes with its own {@code superseded} is a contract with stored data since
   * v0.9.3: it is what tells a close the bot stored from a status the model wrote. If this text is
   * ever reworded, every round stored under the old text stops closing its findings and they are
   * all open again on the next review, so a change here has to keep reading the old text too.
   * Blanks around the stored note do not matter.
   */
  @Test
  void theBotsSupersededNoteIsTheStoredRoundsContract() {
    var note =
        "The code this finding targeted is no longer in this revision's diff (removed by a"
            + " force-push or a later commit) \u2014 superseded.";
    assertEquals(FollowUpAnalyzer.SUPERSEDED_NOTE, note);
    var first = ReviewResponse.builder().findings(List.of(BLOCKER)).build();

    for (var stored : List.of(note, note + " ", "\n" + note + "\n")) {
      var second =
          ReviewResponse.builder()
              .previousFindingsStatus(
                  List.of(new ReviewResponse.PreviousFindingStatus(1, "Superseded", stored, null)))
              .build();

      assertEquals(Set.of(1), FollowUpAnalyzer.settledPreviousIds(List.of(second, first)));
    }
    var reworded =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(
                        1, "superseded", note + " Gone.", null)))
            .build();
    assertEquals(Set.of(), FollowUpAnalyzer.settledPreviousIds(List.of(reworded, first)));
  }

  /** The prompt hides a finding a newer round settled; a model-written superseded settles none. */
  @Test
  void aModelWrittenSupersededSettlesNothing() {
    var first = ReviewResponse.builder().findings(List.of(BLOCKER)).build();
    var second =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "superseded", "It moved.", null),
                    new ReviewResponse.PreviousFindingStatus(2, "Superseded", null, null)))
            .build();

    assertEquals(Set.of(), FollowUpAnalyzer.settledPreviousIds(List.of(second, first)));
  }
}
