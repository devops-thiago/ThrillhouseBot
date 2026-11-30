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
import java.util.stream.Stream;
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
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    var carried = carryover.take("owner", "repo", 18, SUPERSEDING);

    assertEquals(SUPERSEDED, carried.supersededSha());
    assertEquals(SUPERSEDING, carried.supersedingSha());
    assertEquals(List.of(finding("Lost")), findingsOf(carried));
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
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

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
                    List.of(),
                    SupersededFindingsCarryover.Carried.NONE));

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
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    assertTrue(carryover.take("owner", "repo", 19, SUPERSEDING).isEmpty());
    assertTrue(carryover.take("owner", "other", 18, SUPERSEDING).isEmpty());
    assertTrue(carryover.take("someone", "repo", 18, SUPERSEDING).isEmpty());
    // The entry for #18 is untouched by the misses.
    assertEquals(1, carryover.take("owner", "repo", 18, SUPERSEDING).verified().size());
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
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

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
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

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
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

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
    assertEquals(List.of(finding("Lost")), findingsOf(carried));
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
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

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
    assertEquals(1, carryover.take("owner", "repo", 18, SUPERSEDING).verified().size());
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
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);
    carryover.stash(
        "owner",
        "repo",
        18,
        SUPERSEDING,
        "69d7bd6",
        List.of(finding("Second")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    var carried = carryover.take("owner", "repo", 18, "69d7bd6");

    assertEquals(SUPERSEDING, carried.supersededSha());
    assertEquals(List.of(finding("Second")), findingsOf(carried));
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
                    List.of(),
                    SupersededFindingsCarryover.Carried.NONE));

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
                    List.of(),
                    SupersededFindingsCarryover.Carried.NONE));

    var carried = carryover.take("owner", "repo", 18, SUPERSEDING);
    assertEquals(SupersededFindingsCarryover.MAX_FINDINGS, findingsOf(carried).size());
    assertEquals(over.subList(0, SupersededFindingsCarryover.MAX_FINDINGS), findingsOf(carried));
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
          List.of(),
          SupersededFindingsCarryover.Carried.NONE);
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
            SUPERSEDED,
            SUPERSEDING,
            Stream.of(added, removed, rewritten)
                .map(SupersededFindingsCarryoverTest::verifiedEarlier)
                .toList());

    var kept =
        SupersededFindingsCarryover.stillInDiff(
            carried, resolver, Map.of("Old.java", "New.java"), List.of());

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
        new SupersededFindingsCarryover.Carried(
            SUPERSEDED,
            SUPERSEDING,
            Stream.of(elsewhere).map(SupersededFindingsCarryoverTest::verifiedEarlier).toList());

    var kept = SupersededFindingsCarryover.stillInDiff(carried, resolver, Map.of(), List.of());

    assertTrue(kept.isEmpty());
  }

  private static String lines(String... lines) {
    return "@@ -0,0 +1," + lines.length + " @@\n+" + String.join("\n+", lines);
  }

  private static GitHubPullRequestClient.FileDiff blob(String name, String patch, String sha) {
    return new GitHubPullRequestClient.FileDiff(name, "modified", 1, 0, 1, patch, null, sha);
  }

  /** What the replacement finds of {@code finding}, stashed by a run that reviewed {@code then}. */
  private List<SupersededFindingsCarryover.Placed> placedAfter(
      ReviewResponse.Finding finding,
      List<GitHubPullRequestClient.FileDiff> then,
      List<GitHubPullRequestClient.FileDiff> now,
      Map<String, String> renames) {
    carryover.stash(
        "owner",
        "repo",
        9,
        SUPERSEDED,
        SUPERSEDING,
        List.of(finding),
        then,
        SupersededFindingsCarryover.Carried.NONE);
    return SupersededFindingsCarryover.stillInDiff(
        carryover.take("owner", "repo", 9, SUPERSEDING),
        new DiffLineResolver(
            now.stream()
                .collect(
                    java.util.stream.Collectors.toMap(
                        GitHubPullRequestClient.FileDiff::filename,
                        GitHubPullRequestClient.FileDiff::patch))),
        renames,
        now);
  }

  /**
   * A carried finding's file is unchanged while it is byte for byte the file the run that verified
   * the finding reviewed: the same blob SHA. Any change to the file ends that, wherever in it; a
   * change to another file does not.
   */
  @Test
  void aFindingsFileIsUnchangedWhileItsBlobIsTheOneThatWasReviewed() {
    var patch = lines("a();", "flagged();", "b();");
    var finding = at(A, 2, "flagged();");
    var then = List.of(blob(A, patch, "sha-a1"), blob("src/B.java", patch, "sha-b1"));

    assertEquals(List.of(unchanged(finding)), placedAfter(finding, then, then, Map.of()));
    assertEquals(
        List.of(unchanged(finding)),
        placedAfter(
            finding,
            then,
            List.of(blob(A, patch, "sha-a1"), blob("src/B.java", patch, "sha-b2")),
            Map.of()),
        "another file changed");
    assertEquals(
        List.of(changed(finding)),
        placedAfter(
            finding,
            then,
            List.of(blob(A, lines("a();", "flagged();", "b();", "far();"), "sha-a2")),
            Map.of()),
        "the file changed, far from the finding");
    assertEquals(
        List.of(changed(finding)),
        placedAfter(finding, then, List.of(blob(A, patch, "sha-b1")), Map.of()),
        "the blob of another file as it was");
  }

  @Test
  void aFileWhoseBlobIsNotKnownOnEitherSideIsNeverUnchanged() {
    var patch = lines("a();", "flagged();", "b();");
    var finding = at(A, 2, "flagged();");
    var known = List.of(blob(A, patch, "sha-a1"));
    var unknown = List.of(blob(A, patch, null));

    assertEquals(List.of(changed(finding)), placedAfter(finding, unknown, known, Map.of()));
    assertEquals(List.of(changed(finding)), placedAfter(finding, known, unknown, Map.of()));
    assertEquals(List.of(changed(finding)), placedAfter(finding, unknown, unknown, Map.of()));
    assertEquals(
        List.of(changed(finding)),
        placedAfter(finding, List.of(blob("src/B.java", patch, "sha-a1")), known, Map.of()),
        "stashed with the finding's file not among the files");
  }

  /** A file that was only renamed keeps its blob, so its finding is still as it was verified. */
  @Test
  void aRenamedFileWithTheSameBlobIsUnchanged() {
    var patch = lines("a();", "flagged();", "b();");
    var finding = at("src/Old.java", 2, "flagged();");

    var placed =
        placedAfter(
            finding,
            List.of(blob("src/Old.java", patch, "sha-a1")),
            List.of(blob("src/New.java", patch, "sha-a1")),
            Map.of("src/Old.java", "src/New.java"));

    assertEquals(List.of(unchanged(at("src/New.java", 2, "flagged();"))), placed);
  }

  private static ReviewResponse.Finding demoted(ReviewResponse.Finding finding) {
    return new ReviewResponse.Finding(
        finding.risk(),
        "low",
        finding.file(),
        finding.line() + 5,
        finding.title(),
        finding.description(),
        finding.suggestionOld(),
        null);
  }

  /**
   * A run that carried a finding and could only post it unable to block hands on the finding as it
   * was verified: its grade, its suggestion, the blob it was verified against and the head that
   * was. What the run verified itself is handed on as it left it, with this head's blob.
   */
  @Test
  void aRunThatIsSupersededHandsOnACarriedFindingAsItWasVerified() {
    var patch = lines("a();", "flagged();", "b();");
    var verified = at(A, 2, "flagged();");
    var own = at("src/B.java", 1, "a();");
    var loweredByThisRun =
        new ReviewResponse.Finding(
            "high", "low", "src/B.java", 3, "Low all along", "d", "b();", null);
    var verifiedAgain = at("src/D.java", 4, "d();");
    var stoodOnTheSameBlob = at("src/E.java", 4, "e();");
    var blobNeverKnown = at("src/F.java", 4, "f();");
    var carriedIn =
        new SupersededFindingsCarryover.Carried(
            "head-one",
            SUPERSEDED,
            List.of(
                new SupersededFindingsCarryover.Verified(
                    at(A, 9, "another finding on the file"), "sha-a0", "head-zero"),
                new SupersededFindingsCarryover.Verified(verifiedAgain, "sha-d1", "head-one"),
                new SupersededFindingsCarryover.Verified(stoodOnTheSameBlob, "sha-e1", "head-one"),
                new SupersededFindingsCarryover.Verified(blobNeverKnown, "", "head-one"),
                new SupersededFindingsCarryover.Verified(verified, "sha-a1", "head-one"),
                new SupersededFindingsCarryover.Verified(loweredByThisRun, "sha-b0", "head-one")));

    carryover.stash(
        "owner",
        "repo",
        9,
        SUPERSEDED,
        SUPERSEDING,
        List.of(
            demoted(verified),
            own,
            loweredByThisRun,
            demoted(at("src/C.java", 2, "flagged();")),
            verifiedAgain,
            stoodOnTheSameBlob,
            blobNeverKnown),
        List.of(
            blob(A, patch, "sha-a2"),
            blob("src/B.java", patch, "sha-b2"),
            blob("src/D.java", patch, "sha-d2"),
            blob("src/E.java", patch, "sha-e1")),
        carriedIn);

    assertEquals(
        List.of(
            new SupersededFindingsCarryover.Verified(verified, "sha-a1", "head-one"),
            new SupersededFindingsCarryover.Verified(own, "sha-b2", SUPERSEDED),
            new SupersededFindingsCarryover.Verified(loweredByThisRun, "sha-b2", SUPERSEDED),
            new SupersededFindingsCarryover.Verified(
                demoted(at("src/C.java", 2, "flagged();")), "", SUPERSEDED),
            // Verified anew by this run: its record is this run's, not the one it came in with.
            new SupersededFindingsCarryover.Verified(verifiedAgain, "sha-d2", SUPERSEDED),
            // Its file is the blob it was verified against: the record keeps the head that was.
            new SupersededFindingsCarryover.Verified(stoodOnTheSameBlob, "sha-e1", "head-one"),
            // No blob known then or now says nothing of the file: this run's record.
            new SupersededFindingsCarryover.Verified(blobNeverKnown, "", SUPERSEDED)),
        carryover.take("owner", "repo", 9, SUPERSEDING).verified());
  }

  @Test
  void anEntryPointedAtANewerHeadKeepsWhatEachFindingWasVerifiedAgainst() {
    var patch = lines("a();", "flagged();", "b();");
    var finding = at(A, 2, "flagged();");
    var files = List.of(blob(A, patch, "sha-a1"));
    carryover.stash(
        "owner",
        "repo",
        9,
        SUPERSEDED,
        "stopped0",
        List.of(finding),
        files,
        SupersededFindingsCarryover.Carried.NONE);
    carryover.retarget("owner", "repo", 9, "stopped0", SUPERSEDING);

    assertEquals(
        List.of(new SupersededFindingsCarryover.Verified(finding, "sha-a1", SUPERSEDED)),
        carryover.take("owner", "repo", 9, SUPERSEDING).verified());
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

  /**
   * A finding that quotes nothing is got only with the whole patch. One whose quote is not placed,
   * because it fits two places and cites neither, is not got even then: nothing says which lines it
   * is about, so no call answers for it.
   */
  @Test
  void aFindingWithNoQuoteIsGotOnlyWithTheWholePatchAndOneThatFitsNoSinglePlaceNever() {
    var patch = lines("same();", "a();", "b();", "c();", "d();", "e();", "f();", "g();", "same();");
    var file = diff(A, patch);
    var resolver = new DiffLineResolver(Map.of(A, patch));
    var part = sent(cut(file, 3), file);
    var all = sent(whole(file), file);
    var unquoted = at(A, 1, null);
    var blank = at(A, 1, " ");
    var twoPlaces = at(A, 5, "same();");

    assertFalse(SupersededFindingsCarryover.received(unquoted, part, resolver));
    assertTrue(SupersededFindingsCarryover.received(unquoted, all, resolver));
    assertTrue(SupersededFindingsCarryover.received(blank, all, resolver));
    assertFalse(SupersededFindingsCarryover.received(twoPlaces, part, resolver));
    assertFalse(SupersededFindingsCarryover.received(twoPlaces, all, resolver));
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
   * A call that raises the same defect on the very lines of a carried finding it did not get raised
   * it without the code. The carried one was verified with it, so it is the one posted, as it was
   * verified. The same defect further off, another defect there, or the same lines of another file
   * is another finding.
   */
  @Test
  void aFindingACallRaisedOnTheLinesOfACarriedOneItDidNotGetGivesWayToIt() {
    var file = diff(A, A_PATCH);
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH));
    var calls = List.of(sent(cut(file, 6), file));
    var carried = nullDereference(A, 42, "var tail = lookup(other).tail();");
    var blind =
        new ReviewResponse.Finding(
            "medium", "low", A, 44, "Null dereference in lookup", "a longer account", null, null);
    var furtherOff =
        new ReviewResponse.Finding(
            "medium", "low", A, 46, "Null dereference in lookup", "four lines off", null, null);
    var otherDefect =
        new ReviewResponse.Finding(
            "high", "high", A, 42, "SQL injection through other", "d", null, null);
    var otherFile = nullDereference("src/B.java", 42, "var tail = lookup(other).tail();");
    var response =
        new ReviewResponse(List.of(blind, furtherOff, otherDefect, otherFile), List.of(), null);

    var joined =
        SupersededFindingsCarryover.joinedUnscreened(
            response, List.of(unchanged(carried)), calls, resolver);

    assertEquals(List.of(carried, furtherOff, otherDefect, otherFile), joined.findings());
    assertSame(
        response,
        SupersededFindingsCarryover.joinedUnscreened(response, List.of(), calls, resolver),
        "nothing joined, nothing dropped");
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
        new SupersededFindingsCarryover.Carried(
            SUPERSEDED,
            SUPERSEDING,
            Stream.of(finding("Lost"))
                .map(SupersededFindingsCarryoverTest::verifiedEarlier)
                .toList());
    var two =
        new SupersededFindingsCarryover.Carried(
            SUPERSEDED,
            SUPERSEDING,
            Stream.of(finding("Lost"), finding("Also"))
                .map(SupersededFindingsCarryoverTest::verifiedEarlier)
                .toList());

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

  private static List<ReviewResponse.Finding> findingsOf(
      SupersededFindingsCarryover.Carried carried) {
    return carried.verified().stream().map(SupersededFindingsCarryover.Verified::finding).toList();
  }

  private static SupersededFindingsCarryover.Verified verifiedEarlier(
      ReviewResponse.Finding finding) {
    return new SupersededFindingsCarryover.Verified(finding, "", "23e277100000000");
  }
}
