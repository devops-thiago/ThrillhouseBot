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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
                .recordedResponse(new ReviewResponse(raised, List.of(), null))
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

    assertSame(given, FollowUpAnalyzer.asTheModelMayGive(given));
    assertNull(FollowUpAnalyzer.asTheModelMayGive(null));
    var read = FollowUpAnalyzer.asTheModelMayGive(mixed);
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
            new ReviewResponse(
                raised,
                List.of(
                    new ReviewResponse.PreviousFindingStatus(
                        1, "superseded", "The handler was rewritten.", null)),
                null));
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
  void aSupersededTheBotWroteStaysAClose() throws JsonProcessingException {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.round(List.of(BLOCKER));
    rounds.pushWithout(SERVER);

    var second = rounds.round(List.of());

    assertEquals(1, second.previousCount("superseded"), second.previousStatuses().toString());
    var stored = second.recordedResponse(new ReviewResponse(List.of(), List.of(), null));
    var mapper = new ObjectMapper();
    var read = mapper.readValue(mapper.writeValueAsString(stored), ReviewResponse.class);
    assertEquals(FollowUpAnalyzer.SUPERSEDED_NOTE, read.previousFindingsStatus().get(0).note());
    var first = new ReviewResponse(List.of(BLOCKER), List.of(), null);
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
        new ReviewResponse(
            List.of(),
            List.of(
                new ReviewResponse.PreviousFindingStatus(
                    1, "superseded", "The handler was rewritten.", null)),
            null));
    rounds.pushWithout(SERVER);
    rounds.modelReports = false;

    var first = rounds.round(List.of());
    var second = rounds.round(List.of());

    assertEquals(1, first.previousCount("superseded"), first.previousStatuses().toString());
    assertTrue(rounds.open().isEmpty());
    assertEquals(0, second.previousCount("superseded"), second.previousStatuses().toString());
    assertEquals(ReviewState.APPROVE, second.reviewState());
  }

  /** The prompt hides a finding a newer round settled; a model-written superseded settles none. */
  @Test
  void aModelWrittenSupersededSettlesNothing() {
    var first = new ReviewResponse(List.of(BLOCKER), List.of(), null);
    var second =
        new ReviewResponse(
            List.of(),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "superseded", "It moved.", null),
                new ReviewResponse.PreviousFindingStatus(2, "Superseded", null, null)),
            null);

    assertEquals(Set.of(), FollowUpAnalyzer.settledPreviousIds(List.of(second, first)));
  }
}
