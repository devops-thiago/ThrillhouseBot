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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The thread of a finding whose code left the diff, over rounds fed what the one before left
 * (#1761): resolved in the round that closes the finding, whichever round raised it, and never
 * where the finding is open.
 */
class SupersededThreadsTest {

  private static final String FILE = "src/Orders.java";

  private static final ReviewResponse.Finding RACE =
      finding(10, "The order counter is not atomic", "count = count + 1;");
  private static final ReviewResponse.Finding LEAK =
      finding(60, "The connection is never closed", "open();");

  private final FollowUpRounds pr = new FollowUpRounds(BlockingStrictness.BALANCED);

  private static ReviewResponse.Finding finding(int line, String title, String quote) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file(FILE)
        .line(line)
        .title(title)
        .description("What goes wrong at line " + line + ".")
        .suggestionOld(quote)
        .build();
  }

  /** A push after which the file holds the code {@code shown} quote and nothing else. */
  private void pushShowing(ReviewResponse.Finding... shown) {
    pr.push(FILE);
    var patch = new StringBuilder("@@ -0,0 +1,1 @@\n+package orders;");
    for (var finding : shown) {
      patch
          .append("\n@@ -0,0 +")
          .append(finding.line())
          .append(",1 @@\n+")
          .append(finding.suggestionOld());
    }
    pr.patches.put(FILE, patch.toString());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theThreadIsResolvedInTheRoundAfterItsCodeLeftTheDiff(boolean modelReports) {
    pushShowing(RACE, LEAK);
    pr.round(List.of(RACE, LEAK));
    pr.modelReports = modelReports;
    pushShowing(LEAK);

    pr.round(List.of());

    assertEquals(FindingLedger.SUPERSEDED, pr.states.statusOf(key(RACE)));
    assertEquals(Set.of(), pr.openThreadsOf(RACE));
    assertEquals(Set.copyOf(pr.threadsOf(LEAK)), pr.openThreadsOf(LEAK), "still open");
  }

  @Test
  void anOlderRoundsThreadIsResolvedAsTheNewestRoundsIs() {
    pushShowing(RACE, LEAK);
    pr.round(List.of(RACE));
    pr.round(List.of(LEAK));
    pushShowing();

    pr.round(List.of());

    assertEquals(Set.of(), pr.openThreadsOf(RACE));
    assertEquals(Set.of(), pr.openThreadsOf(LEAK));
  }

  /** Declined on the conversation, a finding's thread is resolved whichever round raised it. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theThreadOfAFindingDeclinedOnTheConversationIsResolved(boolean older) {
    pushShowing(RACE, LEAK);
    pr.round(List.of(RACE));
    if (older) {
      pr.round(List.of(LEAK));
    }
    pr.say(
        "@thrillhousebot declined "
            + RACE.file()
            + ":"
            + RACE.line()
            + " — "
            + RACE.title()
            + "\nAccepted for this release.");

    pr.round(List.of());

    assertEquals(Set.of(), pr.openThreadsOf(RACE));
    assertEquals(older ? 1 : 0, pr.openThreadsOf(LEAK).size());
  }

  @Test
  void aThreadGitHubDidNotResolveIsTriedAgainByTheNextRound() {
    pushShowing(RACE);
    pr.round(List.of(RACE));
    pushShowing();
    pr.unresolvedThreads = Set.of(key(RACE));
    pr.round(List.of());
    assertEquals(1, pr.openThreadsOf(RACE).size());

    pr.unresolvedThreads = Set.of();
    pr.round(List.of());

    assertEquals(Set.of(), pr.openThreadsOf(RACE));
  }

  /** The finding is closed for the code that left and raised for the code it is on now. */
  @Test
  void theThreadOfACopyRaisedInTheSameRoundStaysOpen() {
    pushShowing(RACE);
    pr.round(List.of(RACE));
    var again = RACE.toBuilder().suggestionOld("total = total + 1;").build();
    pushShowing(again);

    pr.round(List.of(again));

    var threads = pr.threadsOf(RACE);
    assertEquals(2, threads.size());
    assertEquals(Set.of(threads.getLast()), pr.openThreadsOf(RACE));
    assertEquals(Set.of(key(RACE)), pr.states.openKeys());
  }

  @Test
  void theThreadOfACopyRaisedALineAwayStaysOpen() {
    pushShowing(RACE);
    pr.round(List.of(RACE));
    var moved = finding(11, RACE.title(), "total = total + 1;");
    pushShowing(moved);

    pr.round(List.of(moved));

    assertEquals(Set.of(), pr.openThreadsOf(RACE));
    assertEquals(1, pr.openThreadsOf(moved).size());
  }

  /** The code comes back: the finding is raised on a thread of its own, and that one is open. */
  @Test
  void theThreadOfAFindingThatComesBackIsANewOne() {
    pushShowing(RACE);
    pr.round(List.of(RACE));
    pushShowing();
    pr.round(List.of());
    pushShowing(RACE);

    pr.round(List.of(RACE));
    pr.round(List.of());

    assertEquals(Set.of(pr.threadsOf(RACE).getLast()), pr.openThreadsOf(RACE));
  }

  /** A question asks nothing of the code that left: its thread is resolved like the others. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aThreadWithAMaintainersQuestionIsResolvedToo(boolean raisedByTheNewestRound) {
    pushShowing(RACE, LEAK);
    pr.round(List.of(RACE));
    if (!raisedByTheNewestRound) {
      pr.round(List.of(LEAK));
    }
    pr.reply(RACE, "Is this still a problem when there is one writer?");
    pushShowing(LEAK);

    pr.round(List.of());

    assertEquals(FindingLedger.SUPERSEDED, pr.states.statusOf(key(RACE)));
    assertEquals(Set.of(), pr.openThreadsOf(RACE));
  }
}
