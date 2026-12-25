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
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.MODELS;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.NOTE;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.REPORTS;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.SILENT;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.VET_BOARD_TOKEN;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertClosed;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertOpen;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.key;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.withQuote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.StandInThreads.PullRequest;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1631, a finding carried open from an earlier round and the stand-in rule ({@link
 * StandInThreads}): what a maintainer said on a thread or in the conversation keeps its weight, and
 * a reply or a read the round cannot weigh holds the close.
 */
class StandInThreadsHoldTest {

  // --- What a maintainer said keeps its weight ---

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingAMaintainerAnsweredOnItsThreadKeepsTheStateTheAnswerGivesIt(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .reply(VET_BOARD_TOKEN, "We pass this at deploy time, so it stays as it is.");

      var status = pullRequest.next(model).statusOf(VET_BOARD_TOKEN);

      // The model, which reads the reply, keeps the effective round's finding open; with nothing
      // from the model the backstop weighs the reply as a decline that stands.
      var expected = !earlierRound && model == REPORTS ? "unresolved" : "justified";
      assertEquals(expected, status.status(), status.toString());
      assertNotEquals(NOTE, status.note());
    }
  }

  @Test
  void aFindingTheModelReportsJustifiedOnAMaintainersReplyStaysJustified() {
    var pullRequest =
        new PullRequest()
            .adds(ANGULAR, ANGULAR_LINES)
            .carried(VET_BOARD_TOKEN, false)
            .reply(VET_BOARD_TOKEN, "Accepted: the value comes from the deploy pipeline.");

    var status =
        pullRequest
            .next(
                statuses ->
                    List.of(
                        new ReviewResponse.PreviousFindingStatus(
                            1, "justified", "the maintainer accepts it", key(VET_BOARD_TOKEN))))
            .statusOf(VET_BOARD_TOKEN);

    assertEquals("justified", status.status());
    assertEquals("the maintainer accepts it", status.note());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aConversationDeclineStands(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .say(
                  "@thrillhousebot declined `angular/Dockerfile:10` — "
                      + VET_BOARD_TOKEN.title()
                      + "\nThe value comes from the deploy pipeline.");

      var status = pullRequest.next(model).statusOf(VET_BOARD_TOKEN);

      assertEquals("justified", status.status(), status.toString());
      assertEquals(FollowUpAnalyzer.conversationDeclinedNote(BOT), status.note());
    }
  }

  /**
   * A decline the reviewed code contradicts keeps its finding open for one more round, as it does
   * on any finding: the stand-in rule does not close what the decline's re-check reopened.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aConversationDeclineTheCodeContradictsKeepsTheFindingOpen(boolean earlierRound) {
    var racing =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(ANGULAR)
            .line(10)
            .title("API token in the image is read by concurrent requests without a lock")
            .description("d")
            .build();
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(racing, earlierRound)
              .say(
                  "@thrillhousebot declined `angular/Dockerfile:10` — "
                      + racing.title()
                      + "\nThe server is single-threaded.");
      pullRequest.reviewedDiff =
          """
          diff --git a/srv/Pool.java b/srv/Pool.java
          +++ b/srv/Pool.java
          @@ -0,0 +1 @@
          +var pool = Executors.newCachedThreadPool();
          """;

      var status = pullRequest.next(model).statusOf(racing);

      assertEquals("unresolved", status.status(), status.toString());
      assertNotEquals(NOTE, status.note());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aConversationClearKeepsItsOwnNote(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .say("@thrillhousebot resolved `angular/Dockerfile:10` — " + VET_BOARD_TOKEN.title());

      var status = pullRequest.next(model).statusOf(VET_BOARD_TOKEN);

      assertEquals("resolved", status.status(), status.toString());
      assertEquals(FollowUpAnalyzer.conversationClearedNote(BOT), status.note());
    }
  }

  /**
   * A clear keeps the stand-in rule from closing the finding whenever it was written and whoever
   * wrote it, and whether or not the reviews that tell when the finding appeared can be listed.
   * Only a confirmed writer's, known to be later than the finding, closes it.
   */
  @ParameterizedTest
  @CsvSource({
    "true, true, true", "true, true, false", "true, false, true", "true, false, false",
    "false, true, true", "false, true, false", "false, false, true", "false, false, false"
  })
  void aClearHoldsTheRuleOffWhateverIsKnownOfIt(boolean later, boolean read, boolean confirmed) {
    for (var earlierRound : List.of(true, false)) {
      for (var model : MODELS) {
        var pullRequest =
            new PullRequest()
                .adds(ANGULAR, ANGULAR_LINES)
                .carried(VET_BOARD_TOKEN, earlierRound)
                .say(
                    "@thrillhousebot resolved `angular/Dockerfile:10` — "
                        + VET_BOARD_TOKEN.title());
        pullRequest.roundsStarted =
            Instant.parse(later ? "2026-11-01T00:00:00Z" : "2026-12-02T00:00:00Z");
        pullRequest.reviewsRead = read;
        pullRequest.writers = confirmed ? KnownWriters.ALL : VerifiedWriters.none();

        var replayed = pullRequest.next(model);

        var status = replayed.statusOf(VET_BOARD_TOKEN);
        if (later && read && confirmed) {
          assertEquals(FollowUpAnalyzer.conversationClearedNote(BOT), status.note());
        } else {
          assertEquals("unresolved", status.status(), status.toString());
          assertNotEquals(ReviewState.APPROVE, replayed.result().reviewState());
        }
      }
    }
  }

  /**
   * A directive names no finding whose posted locator another finding of the stored rounds shares
   * (a path with a zero-width space in it posts as the path without it): the decline below names
   * neither finding, as before, so it does not keep the one the stand-in rule closes open.
   */
  @Test
  void aDeclineThatCannotTellTwoFindingsApartNamesNeither() {
    var lookalike =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file("angular/Docker\u200Bfile")
            .line(10)
            .title("Base image is unpinned")
            .description("d")
            .build();
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .round(VET_BOARD_TOKEN, lookalike)
              .say(
                  "@thrillhousebot declined `angular/Dockerfile:10` — "
                      + VET_BOARD_TOKEN.title()
                      + "\nThe value comes from the deploy pipeline.");

      var replayed = pullRequest.next(model);

      assertClosed(pullRequest, replayed, VET_BOARD_TOKEN, false);
      assertEquals("unresolved", replayed.statusOf(lookalike).status());
    }
  }

  /**
   * A clear replied on the finding's own thread closes it under the thread-clear note, once, on
   * either path: the model's {@code unresolved} rewritten by the conversation pass, or the
   * backstop's clear arm when the model says nothing or the finding is an older round's.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aClearRepliedOnTheFindingsOwnThreadClosesItUnderItsOwnNoteOnce(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .reply(VET_BOARD_TOKEN, "@thrillhousebot resolved");

      var replayed = pullRequest.next(model);

      var status = replayed.statusOf(VET_BOARD_TOKEN);
      assertEquals("resolved", status.status(), status.toString());
      assertEquals(FollowUpAnalyzer.threadClearedNote(BOT), status.note());
      assertEquals(1, replayed.result().resolvedPreviousCount());
    }
  }

  /**
   * A lone decline replied on the finding's own thread that the reviewed code contradicts keeps it
   * open, whether the model reports it unresolved, says nothing, or reports it justified: the
   * stand-in rule does not close what the re-check reopened.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aLoneThreadDeclineTheReviewedCodeContradictsKeepsTheFindingOpen(boolean earlierRound) {
    var racing =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(ANGULAR)
            .line(10)
            .title("API token in the image is read by concurrent requests without a lock")
            .description("d")
            .build();
    UnaryOperator<List<ReviewResponse.PreviousFindingStatus>> justified =
        statuses ->
            statuses.stream()
                .map(
                    status ->
                        new ReviewResponse.PreviousFindingStatus(
                            status.id(), "justified", "the reply explains it", status.key()))
                .toList();
    for (var model : List.of(REPORTS, SILENT, justified)) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(racing, earlierRound)
              .reply(racing, "The server is single-threaded.");
      pullRequest.reviewedDiff =
          """
          diff --git a/srv/Pool.java b/srv/Pool.java
          +++ b/srv/Pool.java
          @@ -0,0 +1 @@
          +var pool = Executors.newCachedThreadPool();
          """;

      var replayed = pullRequest.next(model);

      assertOpen(replayed, racing);
      assertNotEquals(NOTE, replayed.statusOf(racing).note());
    }
  }

  /**
   * A model {@code resolved} the status screen lets stand, on a file that changed since the round
   * that raised the finding, keeps its status and the model's note: the stand-in rule closes only a
   * finding the round reports {@code unresolved} or not at all.
   */
  @Test
  void aModelResolvedTheScreenLetsStandKeepsItsStatusAndNote() {
    var quoted = withQuote(VET_BOARD_TOKEN, "ENV VET_BOARD_API_TOKEN=${API_TOKEN}");
    var pullRequest = new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(quoted, false);
    pullRequest.changes = (round, path) -> FileChange.CHANGED;

    var replayed =
        pullRequest.next(
            statuses ->
                List.of(
                    new ReviewResponse.PreviousFindingStatus(
                        1, "resolved", "fixed in the push", key(quoted))));

    assertEquals(
        List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "fixed in the push")),
        replayed.result().previousStatuses());
    assertEquals(1, replayed.result().resolvedPreviousCount());
  }

  /**
   * A finding whose quoted code left its changed file is superseded, as before, whatever the model
   * reports: the stand-in rule leaves a status that already closed it as it is.
   */
  @Test
  void aSupersededFindingStaysSuperseded() {
    var gone = withQuote(VET_BOARD_TOKEN, "ENV VET_BOARD_API_TOKEN=${OLD_API_TOKEN}");
    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(gone, false);
      pullRequest.changes = (round, path) -> FileChange.CHANGED;

      var status = pullRequest.next(model).statusOf(gone);

      assertEquals("superseded", status.status(), status.toString());
      assertEquals(FollowUpAnalyzer.SUPERSEDED_NOTE, status.note());
    }
  }

  // --- A reply or a read the round cannot weigh holds the close ---

  /**
   * The write-access lookup failed this round, so it confirmed nobody, and an owner asks on the
   * finding's own thread to keep it open. An author whose association could hold write access
   * answers a finding for the stand-in rule whether or not the lookup confirmed them, so neither
   * writer closes it: holding is the safe direction.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aReplyTheLookupCouldNotConfirmFromAPossibleMaintainerHoldsTheFinding(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .reply(
                  VET_BOARD_TOKEN,
                  "Please keep this open: CI passes the production token into this build arg.");
      pullRequest.writers = VerifiedWriters.none();

      assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
    }
  }

  /**
   * The same with a clear or decline directive on the conversation the lookup could not confirm.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aDirectiveTheLookupCouldNotConfirmFromAPossibleMaintainerHoldsTheFinding(
      boolean earlierRound) {
    for (var directive : List.of("declined", "resolved")) {
      for (var model : MODELS) {
        var pullRequest =
            new PullRequest()
                .adds(ANGULAR, ANGULAR_LINES)
                .carried(VET_BOARD_TOKEN, earlierRound)
                .say(
                    "@thrillhousebot "
                        + directive
                        + " `angular/Dockerfile:10` — "
                        + VET_BOARD_TOKEN.title()
                        + "\nThe value comes from the deploy pipeline.");
        pullRequest.writers = VerifiedWriters.none();

        assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
      }
    }
  }

  /** A reply from an author whose association cannot hold write access answers nothing. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aReplyFromAnAuthorWhoCannotHoldWriteAccessDoesNotHoldTheClose(boolean earlierRound) {
    var contributor = new GitHubReviewClient.ReviewResponse.User("passer-by");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(ANGULAR, ANGULAR_LINES)
              .carried(VET_BOARD_TOKEN, earlierRound)
              .reply(VET_BOARD_TOKEN, "This should stay open.", contributor, "CONTRIBUTOR");
      pullRequest.writers = VerifiedWriters.none();

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, earlierRound);
    }
  }

  /**
   * A read of the inline comments that failed, or that stopped at the page limit, may have missed
   * the reply that answers a finding: neither writer closes anything on it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void noFindingIsClosedOnAReadOfTheThreadsThatIsNotComplete(boolean earlierRound) {
    for (var failed : List.of(true, false)) {
      for (var model : MODELS) {
        var pullRequest =
            new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, earlierRound);
        pullRequest.inlineRead =
            read -> failed ? InlineComments.UNREAD : new InlineComments(read.comments(), false);

        assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
      }
    }
  }
}
