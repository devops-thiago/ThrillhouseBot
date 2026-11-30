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
  void theReplacementTakesWhatTheSupersededRunLeftExactlyOnce() {
    carryover.stash("owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    var carried = carryover.take("owner", "repo", 18, SUPERSEDING);

    assertEquals(SUPERSEDED, carried.supersededSha());
    assertEquals(SUPERSEDING, carried.supersedingSha());
    assertEquals(List.of(finding("Lost")), carried.findings());
    // Dropped once consumed: a third push must not be shown findings a replacement already took.
    assertTrue(carryover.take("owner", "repo", 18, SUPERSEDING).isEmpty());
  }

  @Test
  void theHeadThatSupersededTheRunIsMatchedCaseInsensitively() {
    carryover.stash("owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    assertFalse(carryover.take("owner", "repo", 18, SUPERSEDING.toUpperCase()).isEmpty());
  }

  @Test
  void aRunThatVerifiedNothingLeavesNothingBehind() {
    var logged =
        capturing(() -> carryover.stash("owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of()));

    assertTrue(carryover.take("owner", "repo", 18, SUPERSEDING).isEmpty());
    assertEquals(List.of(), logged);
  }

  @Test
  void nothingIsCarriedAcrossPullRequestsOrRepositories() {
    carryover.stash("owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    assertTrue(carryover.take("owner", "repo", 19, SUPERSEDING).isEmpty());
    assertTrue(carryover.take("owner", "other", 18, SUPERSEDING).isEmpty());
    assertTrue(carryover.take("someone", "repo", 18, SUPERSEDING).isEmpty());
    // The entry for #18 is untouched by the misses.
    assertEquals(1, carryover.take("owner", "repo", 18, SUPERSEDING).findings().size());
  }

  @Test
  void aReviewOfAnotherHeadIsNotTheReplacementAndDropsTheEntry() {
    carryover.stash("owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    var logged =
        capturing(() -> assertTrue(carryover.take("owner", "repo", 18, "ffff000").isEmpty()));

    assertTrue(
        logged.stream()
            .anyMatch(
                line ->
                    line.startsWith("WARN")
                        && line.contains("Dropping 1 findings carried from the superseded review")
                        && line.contains("owner/repo #18 on head 23e2771")
                        && line.contains("this review is of ffff000")
                        && line.contains("(c957198)")),
        logged::toString);
    // Dropped, not held for a review that may never come.
    assertTrue(carryover.take("owner", "repo", 18, SUPERSEDING).isEmpty());
  }

  @Test
  void aReviewWithNoHeadAtAllIsNotTheReplacementEither() {
    carryover.stash("owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    assertTrue(carryover.take("owner", "repo", 18, null).isEmpty());
  }

  @Test
  void anEntryWhoseReplacementEndedBeforeTakingItIsPointedAtTheNewerHead() {
    carryover.stash("owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    var logged =
        capturing(
            () -> carryover.retarget("owner", "repo", 18, SUPERSEDING.toUpperCase(), "69d7bd6f"));

    assertTrue(
        logged.stream()
            .anyMatch(
                line ->
                    line.startsWith("WARN")
                        && line.contains("owner/repo #18 on head C957198 was superseded by 69d7bd6")
                        && line.contains(
                            "the 1 findings carried from the superseded review of" + " 23e2771")),
        logged::toString);
    var carried = carryover.take("owner", "repo", 18, "69d7bd6f");
    // Still the findings of the head that was reviewed, now due to the review of the newer head.
    assertEquals(SUPERSEDED, carried.supersededSha());
    assertEquals("69d7bd6f", carried.supersedingSha());
    assertEquals(List.of(finding("Lost")), carried.findings());
  }

  @Test
  void anEntryWaitingForAnotherHeadIsNotRetargeted() {
    carryover.stash("owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));

    var logged =
        capturing(
            () -> {
              carryover.retarget("owner", "repo", 18, "ffff000", "69d7bd6f");
              carryover.retarget("owner", "repo", 19, SUPERSEDING, "69d7bd6f");
              carryover.retarget("owner", "repo", 18, null, "69d7bd6f");
              carryover.retarget("owner", "repo", 18, SUPERSEDING, null);
              carryover.retarget("owner", "repo", 18, SUPERSEDING, " ");
            });

    assertEquals(List.of(), logged);
    assertEquals(1, carryover.take("owner", "repo", 18, SUPERSEDING).findings().size());
  }

  @Test
  void aLaterAbandonOfTheSamePullRequestReplacesTheEntry() {
    carryover.stash("owner", "repo", 18, SUPERSEDED, SUPERSEDING, List.of(finding("First")));
    carryover.stash("owner", "repo", 18, SUPERSEDING, "69d7bd6", List.of(finding("Second")));

    var carried = carryover.take("owner", "repo", 18, "69d7bd6");

    assertEquals(SUPERSEDING, carried.supersededSha());
    assertEquals(List.of(finding("Second")), carried.findings());
  }

  @Test
  void theCountCarriedIsLoggedAtWarnWithoutAnyFindingText() {
    var logged =
        capturing(
            () ->
                carryover.stash(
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
        capturing(() -> carryover.stash("owner", "repo", 18, SUPERSEDED, SUPERSEDING, over));

    var carried = carryover.take("owner", "repo", 18, SUPERSEDING);
    assertEquals(SupersededFindingsCarryover.MAX_FINDINGS, carried.findings().size());
    assertEquals(over.subList(0, SupersededFindingsCarryover.MAX_FINDINGS), carried.findings());
    assertTrue(
        logged.get(0).contains("carrying 50 of its 51 verified findings"), () -> logged.get(0));
  }

  @Test
  void thePullRequestsHeldAreCappedByEvictingTheLeastRecentlyStashed() {
    var cap = SupersededFindingsCarryover.MAX_PULL_REQUESTS;
    for (var pr = 1; pr <= cap + 1; pr++) {
      carryover.stash("owner", "repo", pr, SUPERSEDED, SUPERSEDING, List.of(finding("Lost")));
    }

    assertTrue(carryover.take("owner", "repo", 1, SUPERSEDING).isEmpty());
    assertFalse(carryover.take("owner", "repo", 2, SUPERSEDING).isEmpty());
    assertFalse(carryover.take("owner", "repo", cap + 1, SUPERSEDING).isEmpty());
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

  /**
   * A carried finding on a file no call got whole stands as verified, unless a call raised it again
   * from the part of the file it did get: then the fresh one is the only one.
   */
  @Test
  void aCarriedFindingRaisedAgainIsNotLeftStandingBesideTheFreshOne() {
    var carried = quoting("A.java", "var name = lookup(id).name();");
    var again = quoting("A.java", "var name = lookup(id).name();");
    var other = quoting("B.java", "b");
    var response = new ReviewResponse(List.of(again), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joinedUnscreened(response, List.of(carried, other), List.of());

    assertEquals(List.of(other, again), joined.findings());
  }

  private static ReviewResponse.Finding nullDereference(String file, int line, String quote) {
    return new ReviewResponse.Finding(
        "high", "high", file, line, "Null dereference in lookup", "d", quote, "");
  }

  /**
   * On a file no call got whole, only a finding on the carried finding's own code stands in for it.
   * A call that raises a defect of the same name elsewhere in the part it got has said nothing of
   * the carried finding's code, which it never saw.
   */
  @Test
  void aFindingOfTheSameNameOnOtherCodeOfTheFileDoesNotStandInForTheCarriedOne() {
    var carried = nullDereference("A.java", 4_800, "var name = lookup(id).name();\n\nreturn name;");
    var elsewhere =
        nullDereference("A.java", 12, "var owner = lookup(other).owner();\n\nreturn owner;");
    var unquoted = nullDereference("A.java", 12, null);
    var response = new ReviewResponse(List.of(elsewhere, unquoted), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joinedUnscreened(response, List.of(carried), List.of());

    assertEquals(List.of(carried, elsewhere, unquoted), joined.findings());
  }

  /**
   * The same defect carried in two files whose paths end alike, one of them screened by the call
   * that got it whole: the other is a finding on another file and still stands.
   */
  @Test
  void theSameDefectScreenedInAFileOfTheSamePathEndingDoesNotStandInForTheCarriedOne() {
    var screened = nullDereference("src/A.java", 7, "var name = lookup(id).name();");
    var carried = nullDereference("app/src/A.java", 7, "var name = lookup(id).name();");
    var response = new ReviewResponse(List.of(screened), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joinedUnscreened(
            response, List.of(screened, carried), List.of(file("src/A.java")));

    assertEquals(List.of(carried, screened), joined.findings());
  }

  /** Another defect on the carried finding's own line is another finding: both are posted. */
  @Test
  void anotherDefectOnTheCarriedFindingsLineDoesNotStandInForIt() {
    var carried = nullDereference("A.java", 12, "var name = lookup(id).name();");
    var other =
        new ReviewResponse.Finding(
            "high",
            "high",
            "A.java",
            12,
            "SQL injection through id",
            "d",
            "var name = lookup(id).name();",
            "");
    var response = new ReviewResponse(List.of(other), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joinedUnscreened(response, List.of(carried), List.of());

    assertEquals(List.of(carried, other), joined.findings());
  }

  /** A fresh finding that quotes the carried finding's line among others still stands in for it. */
  @Test
  void aFreshFindingQuotingTheCarriedCodeAmongOtherLinesStandsInForIt() {
    var carried = nullDereference("A.java", 12, "var name = lookup(id).name();");
    var again =
        nullDereference("A.java", 11, "  var id = key();\n\n  var name = lookup(id).name();  ");
    var response = new ReviewResponse(List.of(again), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joinedUnscreened(response, List.of(carried), List.of());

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
