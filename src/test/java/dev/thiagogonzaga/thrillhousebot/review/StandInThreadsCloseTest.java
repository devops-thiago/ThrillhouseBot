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

import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.ANGULAR;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.ANGULAR_LINES;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.BOT;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.KOTLIN_CI;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.KOTLIN_CI_LINES;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.MODELS;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.NODE_CI;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.NODE_CI_LINES;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.NOTE;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.OTHER;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.RAIL_TOKEN;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.REACT_CI;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.REACT_CI_LINES;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.REGISTRY_SECRET;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.REPORTS;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.REPORT_SECRET;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.RUST;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.RUST_LINES;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.SILENT;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.UNEXPANDED;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.VET_BOARD_TOKEN;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.added;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertClosed;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertClosesNothing;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertOpen;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.key;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.withLine;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.StandInThreads.PullRequest;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1631, a finding carried open from an earlier round and the stand-in rule ({@link
 * StandInThreads}): which carried findings on stand-ins are closed, by their id or by the backstop,
 * the same whether the model reports them or not and with the scan off, and closed once across
 * rounds.
 */
class StandInThreadsCloseTest {

  private final FakeCredentials fake = new FakeCredentials(1631);

  // --- Criterion 1: ThrillhouseBot-test#301 ---

  @Test
  void anOlderRoundsFindingOnAnEnvLineCopyingTheVariableItsTitleNamesIsClosed() {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, true);

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, true);
    }
  }

  @Test
  void theReportedRoundsFindingOnAnEnvLineCopyingTheVariableItsTitleNamesIsClosed() {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, false);

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, false);
    }
  }

  // --- Criteria 2 and 3: ThrillhouseBot-test#296, #294 and #300 ---

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnABareBuildArgumentWhoseStageCopiesItIntoEnvIsClosed(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(RUST, RUST_LINES).carried(RAIL_TOKEN, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), RAIL_TOKEN, earlierRound);
    }
  }

  /** #1806: ThrillhouseBot-test#306's title says the value is persistent, not persisted. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnABareBuildArgumentSayingTheValueIsPersistentIsClosed(boolean earlierRound) {
    var persistent =
        ReviewResponse.Finding.builder()
            .risk(RAIL_TOKEN.risk())
            .confidence(RAIL_TOKEN.confidence())
            .file(RUST)
            .line(8)
            .title("Build-arg token is promoted to a persistent ENV in the runtime image")
            .description(RAIL_TOKEN.description())
            .build();
    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(RUST, RUST_LINES).carried(persistent, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), persistent, earlierRound);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnAJobLevelEnvBlockOfOnlyASecretsReferenceIsClosed(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(KOTLIN_CI, KOTLIN_CI_LINES).carried(REGISTRY_SECRET, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), REGISTRY_SECRET, earlierRound);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnAStepLevelEnvBlockOfOnlyASecretsReferenceIsClosed(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(REACT_CI, REACT_CI_LINES).carried(REPORT_SECRET, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), REPORT_SECRET, earlierRound);
    }
  }

  // --- Criteria 4 and 5: what stays open ---

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theClaimThatActionsDoesNotExpandAShellVariableStaysOpenAsANewAndAsACarriedFinding(
      boolean earlierRound) {
    var asNew =
        SecurityScan.disabled()
            .withoutStandInSecrets(
                ReviewResponse.builder().findings(List.of(UNEXPANDED)).build(),
                new DiffLineResolver(Map.of(NODE_CI, added(NODE_CI_LINES))));
    assertEquals(List.of(UNEXPANDED), asNew.findings());

    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(NODE_CI, NODE_CI_LINES).carried(UNEXPANDED, earlierRound);

      assertOpen(pullRequest.next(model), UNEXPANDED);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnALineHoldingAWrittenOutValueStaysOpen(boolean earlierRound) {
    var lines = withLine(ANGULAR_LINES, 10, "ENV VET_BOARD_API_TOKEN=" + fake.genericSecret(32));
    var hardcoded =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file(ANGULAR)
            .line(10)
            .title("Hardcoded API token is baked into the image")
            .description("The ENV line writes the credential out.")
            .build();

    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(ANGULAR, lines).carried(hardcoded, earlierRound);

      assertOpen(pullRequest.next(model), hardcoded);
    }
  }

  // --- The outcome does not depend on the model or the scan ---

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theOutcomeIsTheSameWhetherTheModelReportsTheFindingOrSaysNothing(boolean earlierRound) {
    var reported =
        new PullRequest()
            .adds(ANGULAR, ANGULAR_LINES)
            .carried(VET_BOARD_TOKEN, earlierRound)
            .next(REPORTS);
    var silent =
        new PullRequest()
            .adds(ANGULAR, ANGULAR_LINES)
            .carried(VET_BOARD_TOKEN, earlierRound)
            .next(SILENT);

    assertEquals(reported.statusOf(VET_BOARD_TOKEN), silent.statusOf(VET_BOARD_TOKEN));
    assertEquals(
        OpenSetInvariants.openSet(reported.result(), BlockingStrictness.BALANCED),
        OpenSetInvariants.openSet(silent.result(), BlockingStrictness.BALANCED));
    assertEquals(
        reported.result().resolvedPreviousCount(), silent.result().resolvedPreviousCount());
  }

  /**
   * A single-call answer that lists the finding twice as unresolved, under its key (#934's shape),
   * closes it once: one status, counted once and named once in the summary's closed list.
   */
  @Test
  void aFindingTheModelReportsTwiceIsClosedOnce() {
    var pullRequest =
        new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, false);

    var replayed = pullRequest.next(statuses -> List.of(statuses.get(0), statuses.get(0)));

    assertClosed(pullRequest, replayed, VET_BOARD_TOKEN, false);
    assertEquals(
        1,
        ClosedThisRound.render(replayed.result(), replayed.previous(), "abc1234", BOT)
            .lines()
            .filter(line -> line.contains("(`angular/Dockerfile:10`)"))
            .count());
  }

  /**
   * The rule is always on, and it only closes: with the scan off ({@link SecurityScan#disabled},
   * whose entropy bar no value reaches) the finding is closed as with the scan on, and no finding
   * and no other status is added.
   */
  @Test
  void theCloseRunsWithTheScanOffAndAddsNothing() {
    for (var scan :
        List.of(SecurityScan.disabled(), new SecurityScan(true, true, 3.5, List.of()))) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, true);
      pullRequest.scan = scan;

      var replayed = pullRequest.next(REPORTS);

      assertClosed(pullRequest, replayed, VET_BOARD_TOKEN, true);
      assertTrue(replayed.result().findings().isEmpty(), "no finding is added");
      assertEquals(2, replayed.result().previousStatuses().size(), "the close and the other one");
      assertEquals("unresolved", replayed.statusOf(OTHER).status());
    }
  }

  // --- The rounds after a close ---

  /**
   * Round one raises the finding, round two closes it by its id, and round three neither closes,
   * counts nor names it again; once its file leaves the diff, round four does not supersede it.
   * {@link FollowUpRounds} checks {@link OpenSetInvariants} between every two rounds.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void theReportedRoundsCloseIsMadeOnce(BlockingStrictness mode) {
    for (var reports : List.of(true, false)) {
      var rounds = new FollowUpRounds(mode);
      rounds.modelReports = reports;
      rounds.patches.put(ANGULAR, added(ANGULAR_LINES));
      rounds.round(List.of(VET_BOARD_TOKEN));

      var closing = rounds.round(List.of());

      assertEquals(1, closing.resolvedPreviousCount(), mode + " " + reports);
      assertEquals(
          List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", NOTE)),
          closing.previousStatuses());
      assertTrue(rounds.open().isEmpty());

      // A finding a newer round closed is not shown to the model again (#470).
      rounds.answer =
          statuses -> statuses.stream().filter(s -> !key(VET_BOARD_TOKEN).equals(s.key())).toList();
      assertClosesNothing(rounds.round(List.of()));
      rounds.pushWithout(ANGULAR);
      assertClosesNothing(rounds.round(List.of()));
    }
  }

  /**
   * Round one raises the finding while the diff shows none of its lines, round two another finding,
   * so the first is an older round's from then on; round three, which shows its lines, closes it
   * through the backstop, and the rounds after neither close, count, name nor supersede it.
   */
  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void anOlderRoundsCloseIsMadeOnce(BlockingStrictness mode) {
    for (var reports : List.of(true, false)) {
      var rounds = new FollowUpRounds(mode);
      rounds.modelReports = reports;
      rounds.round(List.of(VET_BOARD_TOKEN));
      rounds.round(List.of(OTHER));
      rounds.patches.put(ANGULAR, added(ANGULAR_LINES));

      var closing = rounds.round(List.of());

      assertEquals(1, closing.resolvedPreviousCount(), mode + " " + reports);
      assertEquals(List.of(VET_BOARD_TOKEN), closing.earlierRoundClosedMembers());
      assertEquals(
          NOTE,
          closing.earlierRoundClosingStatuses("resolved").get(0).note(),
          mode + " " + reports);
      assertEquals(List.of(OTHER.title()), rounds.open().stream().map(Finding::title).toList());

      assertClosesNothing(rounds.round(List.of()));
      rounds.pushWithout(ANGULAR);
      assertClosesNothing(rounds.round(List.of()));
      assertEquals(List.of(OTHER.title()), rounds.open().stream().map(Finding::title).toList());
    }
  }
}
