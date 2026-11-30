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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.PullRequestClosure;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.Test;

/** #806: the hand-off from a run that stood down for HEAD_MOVED to the run that replaces it. */
class SupersededFindingsCarryoverTest {

  private static final String SUPERSEDED = "23e277100000000000000000000000000000abcd";
  private static final String SUPERSEDING = "c957198000000000000000000000000000000abcd";

  private static final RepoScope SCOPE =
      new RepoScope(TestScopes.INSTALLATION_ID, TestScopes.REPOSITORY_ID);
  private static final RepoScope OTHER_REPOSITORY =
      new RepoScope(TestScopes.INSTALLATION_ID, TestScopes.REPOSITORY_ID + 1);
  private static final RepoScope OTHER_INSTALLATION =
      new RepoScope(TestScopes.INSTALLATION_ID + 1, TestScopes.REPOSITORY_ID);

  private final SupersededFindingsCarryover carryover = new SupersededFindingsCarryover();

  private static ReviewResponse.Finding finding(String title) {
    return new ReviewResponse.Finding(
        "high", "high", "src/Main.java", 10, title, "d", "guard(x)", "guard(x, y)");
  }

  private static List<ReviewResponse.Finding> findings(int count) {
    var list = new ArrayList<ReviewResponse.Finding>();
    for (var i = 0; i < count; i++) {
      list.add(finding("Finding " + i));
    }
    return list;
  }

  /** Every line the carry-over logged, formatted the way the log manager would render it. */
  private static List<String> capturing(Runnable action) {
    var records = new CopyOnWriteArrayList<LogRecord>();
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord logRecord) {
            records.add(logRecord);
          }

          @Override
          public void flush() {
            // Nothing buffered.
          }

          @Override
          public void close() {
            // Nothing to release.
          }
        };
    var logger =
        org.jboss.logmanager.LogContext.getLogContext()
            .getLogger(SupersededFindingsCarryover.class.getName());
    var previousLevel = logger.getLevel();
    logger.addHandler(handler);
    logger.setLevel(Level.ALL);
    try {
      action.run();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previousLevel);
    }
    return records.stream()
        .map(
            r ->
                r.getLevel()
                    + " "
                    + (r.getParameters() != null && r.getParameters().length > 0
                        ? String.format(r.getMessage(), r.getParameters())
                        : r.getMessage()))
        .toList();
  }

  @Test
  void whatTheSupersededRunLeftStaysUntilAReviewOfThePullRequestIsPosted() {
    carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    var carried = carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING);

    assertEquals(SUPERSEDED, carried.supersededSha());
    assertEquals(SUPERSEDING, carried.supersedingSha());
    assertEquals(List.of(finding("Lost")), carried.findings());
    // The run that took it may still fail or stand down: the next one finds it again.
    assertEquals(carried, carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING));

    carryover.posted(SCOPE, 18);

    // On the pull request now: a later push must not be shown findings a review already posted.
    assertTrue(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).isEmpty());
  }

  @Test
  void aPostedReviewUsesUpOnlyItsOwnPullRequestsEntry() {
    carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    carryover.posted(SCOPE, 19);
    carryover.posted(OTHER_REPOSITORY, 18);
    carryover.posted(OTHER_INSTALLATION, 18);

    assertEquals(1, carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).findings().size());
  }

  @Test
  void theHeadThatSupersededTheRunIsMatchedCaseInsensitively() {
    carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    assertFalse(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING.toUpperCase()).isEmpty());
  }

  @Test
  void aRunThatVerifiedNothingLeavesNothingBehind() {
    var logged =
        capturing(
            () -> carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of()));

    assertTrue(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).isEmpty());
    assertEquals(List.of(), logged);
  }

  @Test
  void nothingIsCarriedAcrossPullRequestsRepositoriesOrInstallations() {
    carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    assertTrue(carryover.take(SCOPE, "owner", "repo", 19, SUPERSEDING).isEmpty());
    assertTrue(carryover.take(OTHER_REPOSITORY, "owner", "repo", 18, SUPERSEDING).isEmpty());
    assertTrue(carryover.take(OTHER_INSTALLATION, "owner", "repo", 18, SUPERSEDING).isEmpty());
    // The entry for #18 is untouched by the misses.
    assertEquals(1, carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).findings().size());
  }

  /** A repository is known by the ids of the signed payload, whatever it is called. */
  @Test
  void aRenamedRepositoryKeepsItsEntry() {
    carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    var carried = carryover.take(SCOPE, "new-owner", "renamed", 18, SUPERSEDING);

    assertEquals(List.of(finding("Lost")), carried.findings());
  }

  /** The old name can be given to a new repository, whose pull requests start at 1 again. */
  @Test
  void aRepositoryMadeLaterUnderTheOldNameGetsNothingOfTheOldOne() {
    carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    assertTrue(carryover.take(OTHER_REPOSITORY, "owner", "repo", 18, SUPERSEDING).isEmpty());
    assertTrue(carryover.take(OTHER_REPOSITORY, "owner", "repo", 18, "ffff000").isEmpty());
  }

  @Test
  void closingThePullRequestDropsItsEntryAndReopeningItDoesNot() {
    carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    carryover.onClosure(new PullRequestClosure(SCOPE, 18, false));
    carryover.onClosure(new PullRequestClosure(SCOPE, 19, true));
    carryover.onClosure(new PullRequestClosure(OTHER_REPOSITORY, 18, true));
    assertFalse(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).isEmpty());

    carryover.onClosure(new PullRequestClosure(SCOPE, 18, true));
    assertTrue(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).isEmpty());
  }

  @Test
  void whatIsTakenSaysWhetherTheReviewIsOfTheHeadThatSupersededTheRun() {
    carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    var followsTheRun = carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING.toUpperCase());
    var anotherHead = carryover.take(SCOPE, "owner", "repo", 18, "ffff000");
    var noHead = carryover.take(SCOPE, "owner", "repo", 18, null);

    assertTrue(followsTheRun.standUnjudged());
    assertFalse(anotherHead.standUnjudged());
    assertFalse(noHead.standUnjudged());
    // The same findings either way: what differs is where they may be used.
    assertEquals(followsTheRun.findings(), anotherHead.findings());
    assertEquals(SUPERSEDING, anotherHead.supersedingSha());
    // Nothing was carried: nothing is held back.
    assertTrue(SupersededFindingsCarryover.Carried.NONE.standUnjudged());
  }

  @Test
  void aLaterAbandonOfTheSamePullRequestReplacesTheEntry() {
    carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("First")));
    carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDING, "69d7bd6", List.of(finding("Second")));

    var carried = carryover.take(SCOPE, "owner", "repo", 18, "69d7bd6");

    assertEquals(SUPERSEDING, carried.supersededSha());
    assertEquals(List.of(finding("Second")), carried.findings());
  }

  @Test
  void theCountCarriedIsLoggedAtWarnWithoutAnyFindingText() {
    var logged =
        capturing(
            () ->
                carryover.stash(
                    SCOPE,
                    "owner",
                    "repo",
                    18,
                    SUPERSEDED,
                    SUPERSEDING,
                    List.of(finding("Lost <script>"), finding("Also lost"))));

    assertEquals(1, logged.size(), logged::toString);
    var line = logged.get(0);
    assertTrue(line.startsWith("WARN "), line);
    assertTrue(
        line.contains(
            "Review of owner/repo #18 on head 23e2771 was superseded by c957198 — carrying 2 of"
                + " its 2 verified findings into the replacement run"),
        line);
    assertFalse(line.contains("Lost"), line);
  }

  @Test
  void theFindingsCarriedPerRunAreCapped() {
    var over = findings(SupersededFindingsCarryover.MAX_FINDINGS + 1);

    var logged =
        capturing(() -> carryover.stash(SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING, over));

    var carried = carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING);
    assertEquals(SupersededFindingsCarryover.MAX_FINDINGS, carried.findings().size());
    assertEquals(over.subList(0, SupersededFindingsCarryover.MAX_FINDINGS), carried.findings());
    assertTrue(
        logged.get(0).contains("carrying 50 of its 51 verified findings"), () -> logged.get(0));
  }

  @Test
  void thePullRequestsHeldAreCappedByEvictingTheLeastRecentlyStashed() {
    var cap = SupersededFindingsCarryover.MAX_PULL_REQUESTS;
    for (var pr = 1; pr <= cap + 1; pr++) {
      carryover.stash(
          SCOPE, "owner", "repo", pr, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));
    }

    assertTrue(carryover.take(SCOPE, "owner", "repo", 1, SUPERSEDING).isEmpty());
    assertFalse(carryover.take(SCOPE, "owner", "repo", 2, SUPERSEDING).isEmpty());
    assertFalse(carryover.take(SCOPE, "owner", "repo", cap + 1, SUPERSEDING).isEmpty());
  }

  private static ReviewResponse.Finding quoting(String file, String quote) {
    return new ReviewResponse.Finding("high", "high", file, 2, "Quotes " + quote, "d", quote, "");
  }

  private static GitHubPullRequestClient.FileDiff file(String name) {
    return new GitHubPullRequestClient.FileDiff(name, "modified", 1, 1, 2, "@@ -1 +1 @@\n-a\n+b");
  }

  @Test
  void onlyFindingsWhoseCodeTheDiffStillHoldsStayOnTheirCurrentPath() {
    var resolver =
        new DiffLineResolver(
            Map.of("New.java", "@@ -1,3 +1,3 @@\n context();\n-removed();\n+added();\n tail();"));
    var added = quoting("Old.java", "added();");
    var removed = quoting("New.java", "removed();");
    var rewritten = quoting("New.java", "gone();");
    var carried =
        new SupersededFindingsCarryover.Carried(
            SUPERSEDED, SUPERSEDING, List.of(added, removed, rewritten));

    var kept =
        SupersededFindingsCarryover.stillInDiff(carried, resolver, Map.of("Old.java", "New.java"));

    assertEquals(List.of(quoting("New.java", "added();"), removed), kept);
  }

  @Test
  void aFindingOnAFileTheDiffDoesNotTouchIsLeftBehind() {
    var resolver =
        new DiffLineResolver(
            Map.of("New.java", "@@ -1,3 +1,3 @@\n context();\n-removed();\n+added();\n tail();"));
    var elsewhere = quoting("Other.java", "context();");
    var carried =
        new SupersededFindingsCarryover.Carried(SUPERSEDED, SUPERSEDING, List.of(elsewhere));

    var kept = SupersededFindingsCarryover.stillInDiff(carried, resolver, Map.of());

    assertTrue(kept.isEmpty());
  }

  @Test
  void aCallScreensTheCarriedFindingsOnItsFilesAheadOfItsOwnAndTheRestStand() {
    var seen = quoting("A.java", "a");
    var unseen = quoting("B.java", "b");
    var own = quoting("A.java", "own");
    var response = new ReviewResponse(List.of(own), List.of(), null);
    var files = List.of(file("A.java"));

    assertEquals(
        List.of(seen, own),
        SupersededFindingsCarryover.joined(response, List.of(seen, unseen), files).findings());
    assertEquals(
        List.of(unseen, own),
        SupersededFindingsCarryover.joinedUnscreened(response, List.of(seen, unseen), files)
            .findings());
    assertSame(response, SupersededFindingsCarryover.joined(response, List.of(unseen), files));
  }

  @Test
  void aCarriedFindingTheCallRaisesAgainIsNotJoinedEvenWhenItsCodeMoved() {
    var carried =
        new ReviewResponse.Finding(
            "high",
            "high",
            "A.java",
            10,
            "Null dereference in lookup",
            "d",
            "var name = lookup(id).name();",
            "");
    var again =
        new ReviewResponse.Finding(
            "medium",
            "high",
            "A.java",
            42,
            "Lookup result may be null",
            "d",
            "var name = lookup(id).name();",
            "");
    var response = new ReviewResponse(List.of(again), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joined(response, List.of(carried), List.of(file("A.java")));

    assertEquals(List.of(again), joined.findings());
  }

  @Test
  void theSameDefectRaisedOnAnotherFileDoesNotStandInForTheCarriedOne() {
    var carried = quoting("A.java", "var name = lookup(id).name();");
    var elsewhere = quoting("B.java", "var name = lookup(id).name();");
    var response = new ReviewResponse(List.of(elsewhere), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joined(response, List.of(carried), List.of(file("A.java")));

    assertEquals(List.of(carried, elsewhere), joined.findings());
  }

  @Test
  void theScopeNoteNamesTheCountAndTheSupersededHead() {
    var one =
        new SupersededFindingsCarryover.Carried(SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));
    var two =
        new SupersededFindingsCarryover.Carried(
            SUPERSEDED, SUPERSEDING, List.of(finding("Lost"), finding("Also")));

    assertEquals(
        "", SupersededFindingsCarryover.formatScopeNote(SupersededFindingsCarryover.Carried.NONE));
    assertEquals(
        "1 finding from the review of superseded head `23e2771`, abandoned when the pull request"
            + " head moved, was carried into this review and checked against the current head."
            + " What still holds is posted with this review's findings",
        SupersededFindingsCarryover.formatScopeNote(one));
    assertEquals(
        "2 findings from the review of superseded head `23e2771`, abandoned when the pull request"
            + " head moved, were carried into this review and checked against the current head."
            + " What still holds is posted with this review's findings",
        SupersededFindingsCarryover.formatScopeNote(two));
  }
}
