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
import java.util.Set;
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
    carryover.stash(
        "owner",
        "repo",
        18,
        SUPERSEDED,
        SUPERSEDING,
        List.of(finding("Lost")),
        new DiffLineResolver(Map.of()));

    var carried = carryover.take("owner", "repo", 18, SUPERSEDING);

    assertEquals(SUPERSEDED, carried.supersededSha());
    assertEquals(SUPERSEDING, carried.supersedingSha());
    assertEquals(List.of(finding("Lost")), carried.findings());
    // Dropped once consumed: a third push must not be shown findings a replacement already took.
    assertTrue(carryover.take("owner", "repo", 18, SUPERSEDING).isEmpty());
  }

  @Test
  void theHeadThatSupersededTheRunIsMatchedCaseInsensitively() {
    carryover.stash(
        "owner",
        "repo",
        18,
        SUPERSEDED,
        SUPERSEDING,
        List.of(finding("Lost")),
        new DiffLineResolver(Map.of()));

    assertFalse(carryover.take("owner", "repo", 18, SUPERSEDING.toUpperCase()).isEmpty());
  }

  @Test
  void aRunThatVerifiedNothingLeavesNothingBehind() {
    var logged =
        capturing(
            () ->
                carryover.stash(
                    "owner",
                    "repo",
                    18,
                    SUPERSEDED,
                    SUPERSEDING,
                    List.of(),
                    new DiffLineResolver(Map.of())));

    assertTrue(carryover.take("owner", "repo", 18, SUPERSEDING).isEmpty());
    assertEquals(List.of(), logged);
  }

  @Test
  void nothingIsCarriedAcrossPullRequestsOrRepositories() {
    carryover.stash(
        "owner",
        "repo",
        18,
        SUPERSEDED,
        SUPERSEDING,
        List.of(finding("Lost")),
        new DiffLineResolver(Map.of()));

    assertTrue(carryover.take("owner", "repo", 19, SUPERSEDING).isEmpty());
    assertTrue(carryover.take("owner", "other", 18, SUPERSEDING).isEmpty());
    assertTrue(carryover.take("someone", "repo", 18, SUPERSEDING).isEmpty());
    // The entry for #18 is untouched by the misses.
    assertEquals(1, carryover.take("owner", "repo", 18, SUPERSEDING).findings().size());
  }

  @Test
  void aReviewOfAnotherHeadIsNotTheReplacementAndDropsTheEntry() {
    carryover.stash(
        "owner",
        "repo",
        18,
        SUPERSEDED,
        SUPERSEDING,
        List.of(finding("Lost")),
        new DiffLineResolver(Map.of()));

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
    carryover.stash(
        "owner",
        "repo",
        18,
        SUPERSEDED,
        SUPERSEDING,
        List.of(finding("Lost")),
        new DiffLineResolver(Map.of()));

    assertTrue(carryover.take("owner", "repo", 18, null).isEmpty());
  }

  @Test
  void anEntryWhoseReplacementEndedBeforeTakingItIsPointedAtTheNewerHead() {
    carryover.stash(
        "owner",
        "repo",
        18,
        SUPERSEDED,
        SUPERSEDING,
        List.of(finding("Lost")),
        new DiffLineResolver(Map.of()));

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
    carryover.stash(
        "owner",
        "repo",
        18,
        SUPERSEDED,
        SUPERSEDING,
        List.of(finding("Lost")),
        new DiffLineResolver(Map.of()));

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
    carryover.stash(
        "owner",
        "repo",
        18,
        SUPERSEDED,
        SUPERSEDING,
        List.of(finding("First")),
        new DiffLineResolver(Map.of()));
    carryover.stash(
        "owner",
        "repo",
        18,
        SUPERSEDING,
        "69d7bd6",
        List.of(finding("Second")),
        new DiffLineResolver(Map.of()));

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
                    List.of(finding("Lost <script>"), finding("Also lost")),
                    new DiffLineResolver(Map.of())));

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
        capturing(
            () ->
                carryover.stash(
                    "owner",
                    "repo",
                    18,
                    SUPERSEDED,
                    SUPERSEDING,
                    over,
                    new DiffLineResolver(Map.of())));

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
      carryover.stash(
          "owner",
          "repo",
          pr,
          SUPERSEDED,
          SUPERSEDING,
          List.of(finding("Lost")),
          new DiffLineResolver(Map.of()));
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

  private static final String A = "src/A.java";

  /** Two hunks: the first holds the flagged line and a removed one, the second another of each. */
  private static final String A_PATCH =
      String.join(
          "\n",
          "@@ -1,4 +1,5 @@",
          " one();",
          "-two();",
          "+three();",
          "+var name = lookup(id).name();",
          " four();",
          "@@ -40,4 +41,4 @@",
          " forty();",
          "-gone();",
          "+var tail = lookup(other).tail();",
          " last();",
          " end();");

  private static final ReviewDiffFormatter FORMATTER = new ReviewDiffFormatter(List.of(), 5000);

  private static GitHubPullRequestClient.FileDiff diff(String name, String patch) {
    return new GitHubPullRequestClient.FileDiff(name, "modified", 3, 2, 5, patch);
  }

  /** The file's section as a review call gets it whole. */
  private static String whole(GitHubPullRequestClient.FileDiff file) {
    return FORMATTER.formatFileSection(file, Set.of(file.filename()));
  }

  /** The file's section cut to its header, fence and {@code patchLines} lines of its patch. */
  private static String cut(GitHubPullRequestClient.FileDiff file, int patchLines) {
    return ReviewDiffFormatter.truncateSection(whole(file), patchLines + 4);
  }

  private static ReviewResponse.Finding at(String file, int line, String quote) {
    return new ReviewResponse.Finding(
        "high", "high", file, line, "Quotes " + quote, "d", quote, "fix");
  }

  private static SupersededFindingsCarryover.Sent sent(
      String text, GitHubPullRequestClient.FileDiff... files) {
    return new SupersededFindingsCarryover.Sent(List.of(files), text);
  }

  private static SupersededFindingsCarryover.Placed unchanged(ReviewResponse.Finding finding) {
    return new SupersededFindingsCarryover.Placed(finding, true);
  }

  private static SupersededFindingsCarryover.Placed changed(ReviewResponse.Finding finding) {
    return new SupersededFindingsCarryover.Placed(finding, false);
  }

  private static final ReviewResponse.Finding IN_FIRST_HUNK =
      at(A, 3, "var name = lookup(id).name();");
  private static final ReviewResponse.Finding IN_SECOND_HUNK =
      at(A, 42, "var tail = lookup(other).tail();");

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

    assertEquals(
        List.of(changed(quoting("New.java", "added();")), changed(removed)),
        kept,
        "carried with no mark of the code they were verified against");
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

  private static String lines(String... lines) {
    return "@@ -0,0 +1," + lines.length + " @@\n+" + String.join("\n+", lines);
  }

  /** Whether the finding stashed against {@code before} reads as unchanged in {@code after}. */
  private boolean unchangedFrom(String before, String after, ReviewResponse.Finding finding) {
    carryover.stash(
        "owner",
        "repo",
        9,
        SUPERSEDED,
        SUPERSEDING,
        List.of(finding),
        new DiffLineResolver(Map.of(finding.file(), before)));
    var kept =
        SupersededFindingsCarryover.stillInDiff(
            carryover.take("owner", "repo", 9, SUPERSEDING),
            new DiffLineResolver(Map.of(finding.file(), after)),
            Map.of());
    assertEquals(1, kept.size());
    return kept.get(0).unchanged();
  }

  /** A hunk of a file the pull request changes: its lines of the head file, from {@code start}. */
  private static String hunk(int start, String... lines) {
    return "@@ -"
        + start
        + ","
        + lines.length
        + " +"
        + start
        + ","
        + lines.length
        + " @@\n "
        + String.join("\n ", lines).replace("\n flagged();", "\n+flagged();");
  }

  /**
   * A carried finding's code is as the superseded run reviewed it while the hunk its quote is in
   * holds the same lines of the head file, wherever the push moved the hunk to. A change anywhere
   * in that hunk ends it, far from the quote too; a change in another hunk does not.
   */
  @Test
  void aFindingsCodeIsUnchangedWhileTheHunkItsQuoteIsInHoldsTheSameLines() {
    var finding = at(A, 54, "flagged();");
    var reviewed = hunk(50, "a();", "b();", "c();", "d();", "flagged();", "e();", "f();", "g();");

    assertTrue(unchangedFrom(reviewed, reviewed, finding));
    assertTrue(
        unchangedFrom(
            reviewed,
            "@@ -1,1 +1,3 @@\n top();\n+new1();\n+new2();\n"
                + reviewed.replace("+50,8", "+52,8")
                + "\n@@ -90,1 +92,2 @@\n ninety();\n+new3();",
            finding),
        "moved down by lines added in a hunk above, with another hunk changed below");
    assertFalse(
        unchangedFrom(
            reviewed,
            hunk(50, "a();", "b();", "c();", "d();", "flagged();", "e();", "f();", "G();"),
            finding),
        "the third line below rewritten");
    assertFalse(
        unchangedFrom(
            reviewed,
            hunk(50, "A();", "b();", "c();", "d();", "flagged();", "e();", "f();", "g();"),
            finding),
        "the fourth line above rewritten: the same hunk, far from the quote");
    assertFalse(
        unchangedFrom(
            reviewed,
            hunk(50, "a();", "b();", "c();", "d();", "flagged();", "e();", "f();"),
            finding),
        "the last line of the hunk removed");
    assertFalse(
        unchangedFrom(
            reviewed,
            hunk(
                49, "new();", "a();", "b();", "c();", "d();", "flagged();", "e();", "f();", "g();"),
            finding),
        "a line added at the top of the hunk");
  }

  @Test
  void aFindingWhoseQuoteIsNotOnLinesOfTheHeadFileIsNeverUnchanged() {
    var removedBefore = "@@ -1,3 +1,2 @@\n a();\n-flagged();\n b();";
    var finding = at(A, 2, "flagged();");

    assertFalse(unchangedFrom(removedBefore, removedBefore, finding), "only among removed lines");
    assertFalse(
        unchangedFrom(lines("a();", "flagged();"), removedBefore, finding), "removed by the push");
    assertFalse(
        unchangedFrom(
            lines(
                "flagged();", "a();", "b();", "c();", "d();", "e();", "f();", "g();", "flagged();"),
            lines(
                "flagged();", "a();", "b();", "c();", "d();", "e();", "f();", "g();", "flagged();"),
            at(A, 5, "flagged();")),
        "fits two places, neither the line it cites");
    assertFalse(unchangedFrom(lines("a();"), lines("a();"), at(A, 1, null)), "quotes nothing");
  }

  @Test
  void anEntryPointedAtANewerHeadKeepsTheMarksOfTheCodeItWasVerifiedAgainst() {
    var patch = lines("a();", "flagged();", "b();");
    var finding = at(A, 2, "flagged();");
    carryover.stash(
        "owner",
        "repo",
        9,
        SUPERSEDED,
        "stopped0",
        List.of(finding),
        new DiffLineResolver(Map.of(A, patch)));
    carryover.retarget("owner", "repo", 9, "stopped0", SUPERSEDING);

    var kept =
        SupersededFindingsCarryover.stillInDiff(
            carryover.take("owner", "repo", 9, SUPERSEDING),
            new DiffLineResolver(Map.of(A, patch)),
            Map.of());

    assertEquals(List.of(unchanged(finding)), kept);
  }

  /**
   * A call got a finding's code when the part of the file's patch its text carries holds every line
   * the quote sits on: asked of the finding, not of its file.
   */
  @Test
  void aCallGotTheCodeOfAFindingWhoseQuotedLinesItsTextCarries() {
    var file = diff(A, A_PATCH);
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH));
    var firstHunkOnly = sent(cut(file, 6), file);
    var all = sent(whole(file), file);

    assertTrue(SupersededFindingsCarryover.received(IN_FIRST_HUNK, firstHunkOnly, resolver));
    assertFalse(SupersededFindingsCarryover.received(IN_SECOND_HUNK, firstHunkOnly, resolver));
    assertTrue(SupersededFindingsCarryover.received(IN_SECOND_HUNK, all, resolver));
    // A quote among the removed lines is got with the hunk that removes it.
    assertTrue(SupersededFindingsCarryover.received(at(A, 2, "two();"), firstHunkOnly, resolver));
    assertFalse(
        SupersededFindingsCarryover.received(at(A, 41, "gone();"), firstHunkOnly, resolver));
    assertTrue(SupersededFindingsCarryover.received(at(A, 41, "gone();"), all, resolver));
    // Context lines count like added ones.
    assertTrue(SupersededFindingsCarryover.received(at(A, 4, "four();"), firstHunkOnly, resolver));
    assertFalse(
        SupersededFindingsCarryover.received(at(A, 43, "last();"), firstHunkOnly, resolver));
  }

  @Test
  void aQuoteThatStraddlesTheCutWasNotGot() {
    var patch = lines("a();", "b();", "c();", "d();", "e();", "f();");
    var file = diff(A, patch);
    var resolver = new DiffLineResolver(Map.of(A, patch));
    // The header line of the one hunk and its first three lines.
    var threeLines = sent(cut(file, 4), file);

    assertTrue(threeLines.text().contains("+c();") && !threeLines.text().contains("+d();"));
    assertTrue(SupersededFindingsCarryover.received(at(A, 2, "b();\nc();"), threeLines, resolver));
    assertFalse(SupersededFindingsCarryover.received(at(A, 3, "c();\nd();"), threeLines, resolver));
    assertFalse(SupersededFindingsCarryover.received(at(A, 4, "d();\ne();"), threeLines, resolver));
  }

  /**
   * A removed line carries the number the next line of the head file takes, and an added line the
   * number the next line of the base takes. Neither stands for that next line when the cut falls
   * between the two.
   */
  @Test
  void theLineBeforeTheCutDoesNotStandForTheLineOfTheSameNumberAfterIt() {
    var replaced = "@@ -1,2 +1,2 @@\n one();\n-two();\n+three();";
    var upToTheRemoval = sent(cut(diff(A, replaced), 3), diff(A, replaced));
    assertTrue(upToTheRemoval.text().contains("-two();"));
    assertFalse(upToTheRemoval.text().contains("+three();"));
    assertFalse(
        SupersededFindingsCarryover.received(
            at(A, 2, "three();"), upToTheRemoval, new DiffLineResolver(Map.of(A, replaced))),
        "the added line is past the cut");

    var addedFirst = "@@ -1,2 +1,2 @@\n one();\n+three();\n-two();";
    var upToTheAddition = sent(cut(diff(A, addedFirst), 3), diff(A, addedFirst));
    assertTrue(upToTheAddition.text().contains("+three();"));
    assertFalse(upToTheAddition.text().contains("-two();"));
    assertFalse(
        SupersededFindingsCarryover.received(
            at(A, 2, "two();"), upToTheAddition, new DiffLineResolver(Map.of(A, addedFirst))),
        "the removed line is past the cut");
    assertTrue(
        SupersededFindingsCarryover.received(
            at(A, 2, "two();"),
            sent(whole(diff(A, addedFirst)), diff(A, addedFirst)),
            new DiffLineResolver(Map.of(A, addedFirst))));
  }

  /** With no place to look for, only a call that got the whole patch got the finding's code. */
  @Test
  void aFindingWithNoQuoteOrOneThatFitsNoSinglePlaceIsGotOnlyWithTheWholePatch() {
    var patch = lines("same();", "a();", "b();", "c();", "d();", "e();", "f();", "g();", "same();");
    var file = diff(A, patch);
    var resolver = new DiffLineResolver(Map.of(A, patch));
    var part = sent(cut(file, 3), file);
    var all = sent(whole(file), file);
    var unquoted = at(A, 1, null);
    var twoPlaces = at(A, 5, "same();");

    assertFalse(SupersededFindingsCarryover.received(unquoted, part, resolver));
    assertTrue(SupersededFindingsCarryover.received(unquoted, all, resolver));
    assertFalse(SupersededFindingsCarryover.received(twoPlaces, part, resolver));
    assertTrue(SupersededFindingsCarryover.received(twoPlaces, all, resolver));
  }

  @Test
  void aCallGotNoCodeOfAFileItWasNotGivenOrThatItsTextLeavesOut() {
    var file = diff(A, A_PATCH);
    var other = diff("src/B.java", A_PATCH);
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH, "src/B.java", A_PATCH));

    assertFalse(
        SupersededFindingsCarryover.received(IN_FIRST_HUNK, sent(whole(file), other), resolver),
        "not among the call's files");
    assertFalse(
        SupersededFindingsCarryover.received(
            IN_FIRST_HUNK, sent(whole(other), file, other), resolver),
        "listed, but only the other file's section is in the text, with the same lines");
    assertFalse(
        SupersededFindingsCarryover.received(
            IN_FIRST_HUNK,
            sent("", new GitHubPullRequestClient.FileDiff(A, "modified", 0, 0, 0, null)),
            resolver),
        "no patch");
  }

  /**
   * A file name is text the pull request's author writes. One that holds a line break and another
   * file's section header neither adds to what a call got of that other file nor takes from it, and
   * a name with blanks around it is found like any other.
   */
  @Test
  void aFileNameThatHoldsAnotherFilesHeaderDoesNotChangeWhatACallGotOfThatFile() {
    var file = diff(A, A_PATCH);
    var crafted =
        diff(
            "zz\n### " + A + " (modified, +3 -2)\n```diff\n@@ -40,4 +41,4 @@",
            "@@ -40,4 +41,4 @@\n forty();\n-gone();\n+var tail = lookup(other).tail();\n last();");
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH, crafted.filename(), crafted.patch()));

    var clippedBesideCrafted = sent(whole(crafted) + cut(file, 6), crafted, file);
    assertTrue(SupersededFindingsCarryover.received(IN_FIRST_HUNK, clippedBesideCrafted, resolver));
    assertFalse(
        SupersededFindingsCarryover.received(IN_SECOND_HUNK, clippedBesideCrafted, resolver),
        "the crafted file's lines are not this file's patch from its first line");

    var wholeBesideCrafted = sent(whole(crafted) + whole(file), crafted, file);
    assertTrue(SupersededFindingsCarryover.received(IN_SECOND_HUNK, wholeBesideCrafted, resolver));

    var spaced = diff(" src/Spaced.java ", A_PATCH);
    assertTrue(
        SupersededFindingsCarryover.received(
            at(spaced.filename(), 42, "var tail = lookup(other).tail();"),
            sent(whole(spaced), spaced),
            new DiffLineResolver(Map.of(spaced.filename(), A_PATCH))));
  }

  @Test
  void aCallScreensTheCarriedFindingsWhoseCodeItGotAheadOfItsOwn() {
    var file = diff(A, A_PATCH);
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH));
    var own = at(A, 1, "one();");
    var response = new ReviewResponse(List.of(own), List.of(), null);
    var carried = List.of(unchanged(IN_FIRST_HUNK), unchanged(IN_SECOND_HUNK));

    assertEquals(
        List.of(IN_FIRST_HUNK, own),
        SupersededFindingsCarryover.joined(response, carried, sent(cut(file, 6), file), resolver)
            .findings());
    assertEquals(
        List.of(IN_FIRST_HUNK, IN_SECOND_HUNK, own),
        SupersededFindingsCarryover.joined(response, carried, sent(whole(file), file), resolver)
            .findings());
    assertSame(
        response,
        SupersededFindingsCarryover.joined(
            response, List.of(unchanged(IN_SECOND_HUNK)), sent(cut(file, 6), file), resolver));
    assertSame(
        response,
        SupersededFindingsCarryover.joined(response, List.of(), sent(whole(file), file), resolver));
  }

  private static ReviewResponse.Finding nullDereference(String file, int line, String quote) {
    return new ReviewResponse.Finding(
        "high", "high", file, line, "Null dereference in lookup", "d", quote, "fix");
  }

  @Test
  void aCarriedFindingTheCallRaisesAgainIsNotJoinedEvenWhenItsCodeMoved() {
    var file = diff(A, A_PATCH);
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH));
    var carried = nullDereference(A, 3, "var name = lookup(id).name();");
    var again =
        new ReviewResponse.Finding(
            "medium",
            "high",
            A,
            42,
            "Lookup result may be null",
            "d",
            "var name = lookup(id).name();",
            "");
    var response = new ReviewResponse(List.of(again), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joined(
            response, List.of(unchanged(carried)), sent(whole(file), file), resolver);

    assertEquals(List.of(again), joined.findings());
  }

  @Test
  void theSameDefectRaisedOnAnotherFileDoesNotStandInForTheCarriedOne() {
    var file = diff(A, A_PATCH);
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH));
    var carried = nullDereference(A, 3, "var name = lookup(id).name();");
    var elsewhere = nullDereference("src/B.java", 3, "var name = lookup(id).name();");
    var response = new ReviewResponse(List.of(elsewhere), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joined(
            response, List.of(unchanged(carried)), sent(whole(file), file), resolver);

    assertEquals(List.of(carried, elsewhere), joined.findings());
  }

  /**
   * What no call got the code of: it stands as verified while that code is as the superseded run
   * reviewed it, and otherwise is posted unable to block and without its proposed fix. What a call
   * did get is that call's to answer for, whatever its screens then left of it.
   */
  @Test
  void findingsNoCallGotStandOnlyWhileTheirCodeIsAsItWasReviewed() {
    var file = diff(A, A_PATCH);
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH));
    var response = new ReviewResponse(List.of(), List.of(), null);
    var elsewhere = at("src/Unsent.java", 7, "elsewhere();");
    var carried = List.of(unchanged(IN_FIRST_HUNK), unchanged(IN_SECOND_HUNK), changed(elsewhere));

    var joined =
        SupersededFindingsCarryover.joinedUnscreened(
            response, carried, List.of(sent(cut(file, 6), file)), resolver);

    assertEquals(
        List.of(
            IN_SECOND_HUNK,
            new ReviewResponse.Finding(
                "high",
                "low",
                "src/Unsent.java",
                7,
                "Quotes elsewhere();",
                "d",
                "elsewhere();",
                null)),
        joined.findings(),
        "the first hunk's finding was the call's: the verifier turned it down, and it stays out");
    assertEquals(
        List.of(),
        SupersededFindingsCarryover.joinedUnscreened(
                response,
                List.of(unchanged(IN_FIRST_HUNK), unchanged(IN_SECOND_HUNK)),
                List.of(sent("", file), sent(whole(file), file)),
                resolver)
            .findings(),
        "got by the second of two calls");
    assertEquals(
        List.of(IN_FIRST_HUNK, IN_SECOND_HUNK),
        SupersededFindingsCarryover.joinedUnscreened(
                response,
                List.of(unchanged(IN_FIRST_HUNK), unchanged(IN_SECOND_HUNK)),
                List.of(),
                resolver)
            .findings(),
        "no call answered");
  }

  /**
   * A carried finding that quotes code no call got is never left out for a finding a call raised:
   * that call did not see the code, so what it raised is about other lines, in the same file or one
   * whose path ends alike, whatever its title. Posting twice costs less than losing a verified
   * finding.
   */
  @Test
  void aFindingACallRaisedDoesNotStandInForACarriedOneWhoseCodeTheCallDidNotGet() {
    var file = diff(A, A_PATCH);
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH));
    var carried = nullDereference(A, 42, "var tail = lookup(other).tail();");
    var sameName = nullDereference(A, 3, "var name = lookup(id).name();");
    var twin = nullDereference("app/" + A, 42, "var tail = lookup(other).tail();");
    var response = new ReviewResponse(List.of(sameName, twin), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joinedUnscreened(
            response, List.of(unchanged(carried)), List.of(sent(cut(file, 6), file)), resolver);

    assertEquals(List.of(carried, sameName, twin), joined.findings());
  }

  /**
   * A carried finding that quotes nothing cannot be told from one a call raised on the part of the
   * file it got, so it gives way to the same defect there, as it does when a call screens it.
   */
  @Test
  void aCarriedFindingThatQuotesNothingGivesWayToTheSameDefectACallRaised() {
    var file = diff(A, A_PATCH);
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH));
    var unquoted = nullDereference(A, 3, null);
    var blank = nullDereference(A, 3, "  ");
    var again = nullDereference(A, 3, "var name = lookup(id).name();");
    var calls = List.of(sent(cut(file, 6), file));

    assertEquals(
        List.of(again),
        SupersededFindingsCarryover.joinedUnscreened(
                new ReviewResponse(List.of(again), List.of(), null),
                List.of(changed(unquoted), changed(blank)),
                calls,
                resolver)
            .findings());
    assertEquals(
        List.of(
            new ReviewResponse.Finding(
                "high", "low", A, 3, "Null dereference in lookup", "d", null, null)),
        SupersededFindingsCarryover.joinedUnscreened(
                new ReviewResponse(List.of(), List.of(), null),
                List.of(changed(unquoted)),
                calls,
                resolver)
            .findings(),
        "nothing raised again: posted, unable to block");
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
