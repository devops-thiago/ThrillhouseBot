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

import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.FINDING;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.FIXED;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.REPLY;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.STALE;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.TITLE;
import static dev.thiagogonzaga.thrillhousebot.review.Pr1647Fixture.prText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #1701: the review keeps a finding open after a maintainer replied on its thread, and the review
 * body's note on it ({@link RebuttalContradiction#unsettledReplyNote}) names what settles it. Each
 * exit the note names is taken here on rounds fed forward over the #1647 finding, whose file never
 * changes unless a round pushes it, and is shown to settle the finding: the status that closes it,
 * the open set and the verdict.
 */
class KeptFindingExitsTest {

  private static final String MENTION = FollowUpRounds.BOT.primaryMention();

  /** Why the round after the reply keeps the finding open. */
  enum Hold {
    /** The model reported it resolved and the content check held it: its file is unchanged. */
    CODE(null, resolved()),
    /** The same, read as a finding about the PR description while the description holds it. */
    DESCRIPTION(prText(STALE), resolved()),
    /** The model weighed the reply and kept the finding open, on its own reason. */
    MODEL(null, answered("unresolved", "The release date in pom.xml still differs."));

    /** The PR text the review reads. */
    final String prText;

    /** What the model answers for the listed finding. */
    final UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> answer;

    Hold(String prText, UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> answer) {
      this.prText = prText;
      this.answer = answer;
    }
  }

  private static UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> resolved() {
    return answered("resolved", "The description now dates the release 2026-12-08.");
  }

  private static UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> answered(
      String status, String note) {
    return statuses ->
        statuses.stream()
            .map(s -> new ReviewResponse.PreviousFindingStatus(s.id(), status, note, s.key()))
            .toList();
  }

  /** The rounds that raised the #1647 finding and kept it open, and the note it was kept under. */
  private record Held(FollowUpRounds rounds, String note) {}

  /**
   * The #1647 finding raised, replied to at 16:16:41Z, and kept open by the next round for {@code
   * hold}, on a head where no file changed: the finding stays open, the round does not approve, and
   * the note under the reply's lead-in is returned.
   */
  private static Held held(Hold hold) {
    var rounds = new FollowUpRounds(BlockingStrictness.BALANCED);
    rounds.round(List.of(FINDING));
    rounds.reply(FINDING, REPLY);
    rounds.prText = hold.prText;
    rounds.answer = hold.answer;

    var kept = rounds.round(List.of());

    var status = kept.previousStatuses().get(0);
    assertEquals("unresolved", status.status(), kept.previousStatuses().toString());
    assertEquals(List.of(TITLE), rounds.open().stream().map(Finding::title).toList());
    assertNotEquals(ReviewState.APPROVE, kept.reviewState());
    assertTrue(RebuttalContradiction.explainsKeptFinding(status.note()), status.note());
    return new Held(rounds, status.note());
  }

  /**
   * The round after the exit: the finding is closed under {@code status} and the round approves.
   * The round after that, the model answering as before, still lists nothing open and approves.
   * Returns the note the finding was closed under.
   */
  private static String settled(FollowUpRounds rounds, String status) {
    var settled = rounds.round(List.of());

    var statuses = settled.previousStatuses();
    assertEquals(1, statuses.size(), statuses.toString());
    assertEquals(status, statuses.get(0).status(), statuses.toString());
    assertEquals(0, settled.unresolvedPreviousCount(), statuses.toString());
    assertTrue(settled.openPreviousFindings().isEmpty(), statuses.toString());
    assertTrue(rounds.open().isEmpty());
    assertEquals(ReviewState.APPROVE, settled.reviewState(), statuses.toString());

    var next = rounds.round(List.of());

    assertEquals(0, next.unresolvedPreviousCount(), next.previousStatuses().toString());
    assertTrue(rounds.open().isEmpty(), next.previousStatuses().toString());
    assertEquals(ReviewState.APPROVE, next.reviewState(), next.previousStatuses().toString());
    return statuses.get(0).note();
  }

  @ParameterizedTest
  @EnumSource(Hold.class)
  void changingTheCodeSettlesIt(Hold hold) {
    var held = held(hold);
    assertTrue(held.note().contains(" change the code,"), held.note());

    held.rounds().push(FINDING.file());
    held.rounds().answer = resolved();

    settled(held.rounds(), "resolved");
  }

  @Test
  void editingTheDescriptionSettlesAFindingAboutIt() {
    var held = held(Hold.DESCRIPTION);
    assertTrue(held.note().contains(" To settle it, edit the description,"), held.note());

    held.rounds().prText = prText(FIXED);

    settled(held.rounds(), "resolved");
  }

  /**
   * The model answers as it did in the round that held the finding and the file is unchanged, so
   * the directive is what closes it.
   */
  @ParameterizedTest
  @EnumSource(Hold.class)
  void aResolvedReplyOnItsThreadSettlesIt(Hold hold) {
    var held = held(hold);
    var directive = "@" + MENTION + " resolved";
    assertTrue(held.note().contains(" reply `" + directive + "` on its thread,"), held.note());

    held.rounds().reply(FINDING, directive);

    assertEquals(
        FollowUpAnalyzer.threadClearedNote(FollowUpRounds.BOT), settled(held.rounds(), "resolved"));
  }

  /**
   * The model answers as it did in the round that held the finding and the file is unchanged, so
   * the directive is what closes it.
   */
  @ParameterizedTest
  @EnumSource(Hold.class)
  void aDeclineOnThePrConversationSettlesIt(Hold hold) {
    var held = held(hold);
    var directive = "@" + MENTION + " declined";
    assertTrue(
        held.note()
            .contains(
                " decline it on the PR conversation with `"
                    + directive
                    + " <path>:<line> — <title>` and the reason on the next line."),
        held.note());

    held.rounds()
        .say(
            directive
                + " pom.xml:20 — "
                + TITLE
                + "\n\nNothing to change in the code: the stale date was in the PR description.");

    assertEquals(
        FollowUpAnalyzer.conversationDeclinedNote(FollowUpRounds.BOT),
        settled(held.rounds(), "justified"));
  }
}
