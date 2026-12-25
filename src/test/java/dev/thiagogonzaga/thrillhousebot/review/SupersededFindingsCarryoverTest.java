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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.PullRequestClosure;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** #806: the hand-off from a run that stood down for HEAD_MOVED to the run that replaces it. */
class SupersededFindingsCarryoverTest {

  private static final String SUPERSEDED = "23e277100000000000000000000000000000abcd";
  private static final String SUPERSEDING = "c957198000000000000000000000000000000abcd";

  private final SupersededFindingsCarryover carryover = new SupersededFindingsCarryover();

  private static ReviewResponse.Finding finding(String title) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file("src/Main.java")
        .line(10)
        .title(title)
        .description("d")
        .suggestionOld("guard(x)")
        .suggestionNew("guard(x, y)")
        .build();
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
  void aRunThatVerifiedNothingLeavesNothingBehind() {
    var logged =
        capturing(
            () ->
                carryover.stash(
                    new SupersededFindingsCarryover.Supersession(
                        SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING),
                    List.of(),
                    List.of(),
                    SupersededFindingsCarryover.Carried.NONE));

    assertTrue(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).isEmpty());
    assertEquals(List.of(), logged);
  }

  @Test
  void aLaterAbandonOfTheSamePullRequestReplacesTheEntry() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING),
        List.of(finding("First")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, SUPERSEDING, "69d7bd6"),
        List.of(finding("Second")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    var carried = carryover.take(SCOPE, "owner", "repo", 18, "69d7bd6");

    assertEquals(SUPERSEDING, carried.verified().getFirst().head());
    assertEquals(List.of(finding("Second")), findingsOf(carried));
  }

  @Test
  void theCountCarriedIsLoggedAtWarnWithoutAnyFindingText() {
    var logged =
        capturing(
            () ->
                carryover.stash(
                    new SupersededFindingsCarryover.Supersession(
                        SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING),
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
                    new SupersededFindingsCarryover.Supersession(
                        SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING),
                    over,
                    List.of(),
                    SupersededFindingsCarryover.Carried.NONE));

    var carried = carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING);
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
          new SupersededFindingsCarryover.Supersession(
              SCOPE, "owner", "repo", pr, SUPERSEDED, SUPERSEDING),
          List.of(finding("Lost")),
          List.of(),
          SupersededFindingsCarryover.Carried.NONE);
    }

    assertTrue(carryover.take(SCOPE, "owner", "repo", 1, SUPERSEDING).isEmpty());
    assertFalse(carryover.take(SCOPE, "owner", "repo", 2, SUPERSEDING).isEmpty());
    assertFalse(carryover.take(SCOPE, "owner", "repo", cap + 1, SUPERSEDING).isEmpty());
  }

  private static ReviewResponse.Finding quoting(String file, String quote) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file(file)
        .line(2)
        .title("Quotes " + quote)
        .description("d")
        .suggestionOld(quote)
        .suggestionNew("")
        .build();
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
    return GitHubPullRequestClient.FileDiff.builder(name)
        .status("modified")
        .additions(3)
        .deletions(2)
        .changes(5)
        .patch(patch)
        .build();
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
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file(file)
        .line(line)
        .title("Quotes " + quote)
        .description("d")
        .suggestionOld(quote)
        .suggestionNew("fix")
        .build();
  }

  private static SupersededFindingsCarryover.Sent sent(
      String text, GitHubPullRequestClient.FileDiff... files) {
    return new SupersededFindingsCarryover.Sent(List.of(files), text);
  }

  /** A record of {@code finding} as verified on {@code head}, with the identity that gives. */
  private static SupersededFindingsCarryover.Verified verifiedRecord(
      ReviewResponse.Finding finding, String fileSha, String head) {
    return new SupersededFindingsCarryover.Verified(
        finding, fileSha, head, SupersededFindingsCarryover.idOf(finding));
  }

  private static SupersededFindingsCarryover.Placed unchanged(ReviewResponse.Finding finding) {
    return placed(verifiedRecord(finding, "sha", "head-one"), true);
  }

  private static SupersededFindingsCarryover.Placed changed(ReviewResponse.Finding finding) {
    return placed(verifiedRecord(finding, "sha", "head-one"), false);
  }

  /** {@code verified} as a review places it: its finding under the record's identity. */
  private static SupersededFindingsCarryover.Placed placed(
      SupersededFindingsCarryover.Verified verified, boolean unchanged) {
    return new SupersededFindingsCarryover.Placed(
        verified.finding().carriedAs(verified.id()), unchanged, verified);
  }

  /** The last step of a review: the carried findings none of {@code calls} got join its own. */
  private static ReviewResponse joinedWithNoCall(
      ReviewResponse response,
      List<SupersededFindingsCarryover.Placed> carried,
      List<SupersededFindingsCarryover.Sent> calls,
      DiffLineResolver resolver,
      SupersededFindingsCarryover.NotGot notGot) {
    return SupersededFindingsCarryover.joinedUnscreened(
        response,
        carried,
        SupersededFindingsCarryover.gotByNoCall(carried, calls, resolver),
        notGot);
  }

  /** {@code placed} as {@link #unchanged} and {@link #changed} build it: its record aside. */
  private static List<SupersededFindingsCarryover.Placed> recordsAside(
      List<SupersededFindingsCarryover.Placed> placed) {
    return placed.stream()
        .map(p -> p.unchanged() ? unchanged(p.finding()) : changed(p.finding()))
        .toList();
  }

  /** {@link SupersededFindingsCarryover#joinedUnscreened}, with nowhere to note what it posts. */
  private static ReviewResponse unscreened(
      ReviewResponse response,
      List<SupersededFindingsCarryover.Placed> carried,
      List<SupersededFindingsCarryover.Sent> calls,
      DiffLineResolver resolver) {
    return joinedWithNoCall(
        response, carried, calls, resolver, new SupersededFindingsCarryover.NotGot());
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
            Stream.of(added, removed, rewritten)
                .map(SupersededFindingsCarryoverTest::verifiedEarlier)
                .toList());

    var kept =
        SupersededFindingsCarryover.stillInDiff(
            carried, resolver, Map.of("Old.java", "New.java"), List.of());

    assertEquals(
        List.of(changed(quoting("New.java", "added();")), changed(removed)),
        recordsAside(kept),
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
            Stream.of(elsewhere).map(SupersededFindingsCarryoverTest::verifiedEarlier).toList());

    var kept = SupersededFindingsCarryover.stillInDiff(carried, resolver, Map.of(), List.of());

    assertTrue(kept.isEmpty());
  }

  @Test
  void aFindingOnAFileListedWithoutAPatchIsKeptUnlessTheHeadFileLacksItsCode() {
    var head = Map.of("Held.java", List.of("code();"), "Fixed.java", List.of("other();"));
    var files = List.of("Held.java", "Fixed.java", "Unread.java");
    var resolver =
        new DiffLineResolver(
            Map.of(),
            files,
            files,
            path -> Optional.ofNullable(head.get(path)),
            DiffLineResolver.RoundChanges.NONE);
    var carried =
        new SupersededFindingsCarryover.Carried(
            files.stream().map(file -> verifiedEarlier(quoting(file, "code();"))).toList());

    var kept = SupersededFindingsCarryover.stillInDiff(carried, resolver, Map.of(), List.of());

    assertEquals(
        List.of("Held.java", "Unread.java"),
        kept.stream().map(placed -> placed.finding().file()).toList());

    var beforeTheRename =
        new SupersededFindingsCarryover.Carried(
            List.of(verifiedEarlier(quoting("Before.java", "code();"))));
    var moved =
        VerdictBuilder.renameTargets(
            List.of(
                GitHubPullRequestClient.FileDiff.builder("Held.java")
                    .status("renamed")
                    .previousFilename("Before.java")
                    .build()));
    assertEquals(
        List.of("Held.java"),
        SupersededFindingsCarryover.stillInDiff(beforeTheRename, resolver, moved, List.of())
            .stream()
            .map(placed -> placed.finding().file())
            .toList(),
        "a rename listed without changes");
  }

  @Test
  void aCarriedFindingFollowsTheContentItWasVerifiedAgainst() {
    var resolver =
        new DiffLineResolver(
            Map.of("New.java", lines("code();"), "Renamed.java", lines("other();")));
    var carried =
        new SupersededFindingsCarryover.Carried(
            List.of(verifiedRecord(quoting("Old.java", "code();"), "sha-1", SUPERSEDED)));
    var files =
        List.of(
            GitHubPullRequestClient.FileDiff.builder("Renamed.java")
                .status("renamed")
                .previousFilename("Old.java")
                .sha("sha-2")
                .build(),
            GitHubPullRequestClient.FileDiff.builder("New.java")
                .status("added")
                .sha("sha-1")
                .build());

    var kept =
        SupersededFindingsCarryover.stillInDiff(
            carried, resolver, VerdictBuilder.renameTargets(files), files);

    assertEquals(
        List.of("New.java"), kept.stream().map(placed -> placed.finding().file()).toList());
    assertTrue(kept.getFirst().unchanged());
  }

  private static String lines(String... lines) {
    return "@@ -0,0 +1," + lines.length + " @@\n+" + String.join("\n+", lines);
  }

  private static GitHubPullRequestClient.FileDiff blob(String name, String patch, String sha) {
    return GitHubPullRequestClient.FileDiff.builder(name)
        .status("modified")
        .additions(1)
        .changes(1)
        .patch(patch)
        .sha(sha)
        .build();
  }

  /** What the replacement finds of {@code finding}, stashed by a run that reviewed {@code then}. */
  private List<SupersededFindingsCarryover.Placed> placedAfter(
      ReviewResponse.Finding finding,
      List<GitHubPullRequestClient.FileDiff> then,
      List<GitHubPullRequestClient.FileDiff> now,
      Map<String, String> renames) {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 9, SUPERSEDED, SUPERSEDING),
        List.of(finding),
        then,
        SupersededFindingsCarryover.Carried.NONE);
    return recordsAside(
        SupersededFindingsCarryover.stillInDiff(
            carryover.take(SCOPE, "owner", "repo", 9, SUPERSEDING),
            new DiffLineResolver(
                now.stream()
                    .collect(
                        Collectors.toMap(
                            GitHubPullRequestClient.FileDiff::filename,
                            GitHubPullRequestClient.FileDiff::patch))),
            renames,
            now));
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
    return ReviewResponse.Finding.builder()
        .risk(finding.risk())
        .confidence("low")
        .file(finding.file())
        .line(finding.line() + 5)
        .title(finding.title())
        .description(finding.description())
        .suggestionOld(finding.suggestionOld())
        .build();
  }

  /**
   * What a superseded run hands on, sentence by sentence. A finding it posted without a call that
   * got its code is handed on as it was verified, standing or demoted, and two such findings of one
   * title on one file keep their own records. A finding a call of this run got is handed on as this
   * run left it, also one its screen lowered and one that shares a title and file with a record. A
   * record this run's verifier turned down is not handed on, and one record is handed on once.
   */
  @Test
  void aRunThatIsSupersededHandsOnWhatItDidNotGetAsVerifiedAndTheRestAsItLeftIt() {
    var patch = lines("a();", "flagged();", "b();");
    var first = verifiedRecord(at(A, 2, "flagged();"), "sha-a1", "head-one");
    var second =
        verifiedRecord(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file(A)
                .line(30)
                .title("Quotes flagged();")
                .description("d")
                .suggestionOld("flagged();\nmore();")
                .suggestionNew("fix")
                .build(),
            "sha-a1",
            "head-one");
    assertEquals(first.finding().title(), second.finding().title(), "one title, one file");
    var screenedHere = verifiedRecord(at("src/D.java", 4, "d();"), "sha-d1", "head-one");
    var rejectedHere = verifiedRecord(at("src/R.java", 4, "r();"), "sha-r1", "head-one");
    var carriedIn =
        new SupersededFindingsCarryover.Carried(List.of(first, second, screenedHere, rejectedHere));
    // What this run posted of the two it did not get: one unable to block, one standing, moved.
    var firstAsPosted = demoted(first.finding()).carriedAs(first.id());
    var secondAsPosted =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file(A)
            .line(35)
            .title("Quotes flagged();")
            .description("d")
            .suggestionOld("flagged();\nmore();")
            .suggestionNew("fix")
            .build()
            .carriedAs(second.id());
    carriedIn
        .notGot()
        .postedUnscreened(
            new SupersededFindingsCarryover.Placed(firstAsPosted, false, first), firstAsPosted);
    carriedIn
        .notGot()
        .postedUnscreened(
            new SupersededFindingsCarryover.Placed(secondAsPosted, true, second), secondAsPosted);
    // A call got this one, and its quote screen lowered it: this run's to answer for now.
    var loweredHere =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("low")
            .file("src/D.java")
            .line(4)
            .title("Quotes d();")
            .description("d")
            .suggestionOld("d();")
            .build()
            .carriedAs(screenedHere.id());
    var own = at("src/B.java", 1, "a();");
    var ownOnTheFirstsFile = at(A, 60, "flagged();");

    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 9, SUPERSEDED, SUPERSEDING),
        List.of(
            firstAsPosted, secondAsPosted, loweredHere, own, ownOnTheFirstsFile, secondAsPosted),
        List.of(
            blob(A, patch, "sha-a2"),
            blob("src/B.java", patch, "sha-b2"),
            blob("src/D.java", patch, "sha-d2"),
            blob("src/R.java", patch, "sha-r2")),
        carriedIn);

    assertEquals(
        List.of(
            first,
            second,
            verifiedRecord(loweredHere, "sha-d2", SUPERSEDED),
            verifiedRecord(own, "sha-b2", SUPERSEDED),
            // The title and file of a record, but a finding of this run: this run's record.
            verifiedRecord(ownOnTheFirstsFile, "sha-a2", SUPERSEDED),
            // Posted twice alike: the record goes once, the other is what this run left.
            verifiedRecord(secondAsPosted, "sha-a2", SUPERSEDED)),
        carryover.take(SCOPE, "owner", "repo", 9, SUPERSEDING).verified());
    assertNotEquals(first.id(), second.id(), "told apart by line and quote");
  }

  /** A finding whose file the listing gives no blob for is handed on with none. */
  @Test
  void aFindingOnAFileWithNoKnownBlobIsHandedOnWithNone() {
    var finding = at("src/C.java", 2, "flagged();");

    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 9, SUPERSEDED, SUPERSEDING),
        List.of(finding),
        List.of(blob("src/C.java", lines("flagged();"), null)),
        SupersededFindingsCarryover.Carried.NONE);

    assertEquals(
        List.of(verifiedRecord(finding, "", SUPERSEDED)),
        carryover.take(SCOPE, "owner", "repo", 9, SUPERSEDING).verified());
  }

  @Test
  void aReviewOfAnyHeadIsHandedEachFindingAsItWasVerified() {
    var patch = lines("a();", "flagged();", "b();");
    var finding = at(A, 2, "flagged();");
    var files = List.of(blob(A, patch, "sha-a1"));
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 9, SUPERSEDED, "stopped0"),
        List.of(finding),
        files,
        SupersededFindingsCarryover.Carried.NONE);

    assertEquals(
        List.of(verifiedRecord(finding, "sha-a1", SUPERSEDED)),
        carryover.take(SCOPE, "owner", "repo", 9, SUPERSEDING).verified());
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
            sent("", GitHubPullRequestClient.FileDiff.builder(A).status("modified").build()),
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
    var response = ReviewResponse.builder().findings(List.of(own)).build();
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
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file(file)
        .line(line)
        .title("Null dereference in lookup")
        .description("d")
        .suggestionOld(quote)
        .suggestionNew("fix")
        .build();
  }

  @Test
  void aCarriedFindingTheCallRaisesAgainIsNotJoinedEvenWhenItsCodeMoved() {
    var file = diff(A, A_PATCH);
    var resolver = new DiffLineResolver(Map.of(A, A_PATCH));
    var carried = nullDereference(A, 3, "var name = lookup(id).name();");
    var again =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file(A)
            .line(42)
            .title("Lookup result may be null")
            .description("d")
            .suggestionOld("var name = lookup(id).name();")
            .suggestionNew("")
            .build();
    var response = ReviewResponse.builder().findings(List.of(again)).build();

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
    var response = ReviewResponse.builder().findings(List.of(elsewhere)).build();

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
    var response = ReviewResponse.builder().build();
    var elsewhere = at("src/Unsent.java", 7, "elsewhere();");
    var carried = List.of(unchanged(IN_FIRST_HUNK), unchanged(IN_SECOND_HUNK), changed(elsewhere));

    var joined = unscreened(response, carried, List.of(sent(cut(file, 6), file)), resolver);

    assertEquals(
        List.of(
            IN_SECOND_HUNK,
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("low")
                .file("src/Unsent.java")
                .line(7)
                .title("Quotes elsewhere();")
                .description("d")
                .suggestionOld("elsewhere();")
                .build()),
        joined.findings(),
        "the first hunk's finding was the call's: the verifier turned it down, and it stays out");
    assertEquals(
        List.of(),
        unscreened(
                response,
                List.of(unchanged(IN_FIRST_HUNK), unchanged(IN_SECOND_HUNK)),
                List.of(sent("", file), sent(whole(file), file)),
                resolver)
            .findings(),
        "got by the second of two calls");
    assertEquals(
        List.of(IN_FIRST_HUNK, IN_SECOND_HUNK),
        unscreened(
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
    var response = ReviewResponse.builder().findings(List.of(sameName, twin)).build();

    var joined =
        unscreened(
            response, List.of(unchanged(carried)), List.of(sent(cut(file, 6), file)), resolver);

    assertEquals(List.of(carried, sameName, twin), joined.findings());
  }

  private static final String EIGHT_LINES =
      "@@ -0,0 +1,8 @@\n+l1();\n+l2();\n+l3();\n+l4();\n+l5();\n+l6();\n+l7();\n+l8();";

  private static ReviewResponse.Finding graded(String confidence, int line, String quote) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence(confidence)
        .file(A)
        .line(line)
        .title("Null dereference in lookup")
        .description("raised here")
        .suggestionOld(quote)
        .suggestionNew("fix")
        .build();
  }

  /** The findings posted when {@code carried}, on line 5 that no call got, meets {@code own}. */
  private static List<ReviewResponse.Finding> postedWith(
      SupersededFindingsCarryover.Placed carried, ReviewResponse.Finding... own) {
    var file = diff(A, EIGHT_LINES);
    // The hunk header and the first two lines: line 5 was not sent.
    var calls = List.of(sent(cut(file, 3), file));
    assertFalse(calls.get(0).text().contains("l3();"));
    return unscreened(
            ReviewResponse.builder().findings(List.of(own)).build(),
            List.of(carried),
            calls,
            new DiffLineResolver(Map.of(A, EIGHT_LINES)))
        .findings();
  }

  /**
   * A finding of this run has passed this run's screens and verifier with its code in hand, so it
   * stays. Where it is the same defect on the same lines as a carried finding no call got, one of
   * the two is posted: the carried one only when it stands on an unchanged file and the run's own
   * is at low confidence. Whether the run's own quotes code is not asked: by this step its quote
   * has been placed wherever its line has text in the diff. A carried finding that could only be
   * posted at low confidence never takes the place of one this run verified.
   */
  @Test
  void aFindingOfThisRunStaysAndACarriedOneOnItsLinesIsPostedOnlyWhenItIsTheStrongerOfTheTwo() {
    var carried = graded("high", 5, "l5();");
    var lowered =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("low")
            .file(A)
            .line(5)
            .title("Null dereference in lookup")
            .description("raised here")
            .suggestionOld("l5();")
            .build();
    // Three lines off: the most the deduplicator takes as one place.
    var high = graded("high", 2, "l2();");
    var low = graded("low", 2, "l2();");
    var unquoted = graded("high", 2, null);
    var blank = graded("high", 2, " ");

    assertEquals(List.of(high), postedWith(unchanged(carried), high));
    assertEquals(List.of(carried), postedWith(unchanged(carried), low));
    assertEquals(List.of(unquoted), postedWith(unchanged(carried), unquoted));
    assertEquals(List.of(blank), postedWith(unchanged(carried), blank));
    assertEquals(List.of(high), postedWith(changed(carried), high));
    assertEquals(List.of(low), postedWith(changed(carried), low));
    assertEquals(List.of(unquoted), postedWith(changed(carried), unquoted));
    // One strong statement among this run's is enough: the carried one is left out, all stay.
    assertEquals(List.of(low, high), postedWith(unchanged(carried), low, high));
    assertEquals(List.of(low, unquoted), postedWith(unchanged(carried), low, unquoted));
    // What this run raised elsewhere stays beside the carried one that took the weak one's place.
    var fourOff = graded("high", 1, "l1();");
    assertEquals(List.of(carried, fourOff), postedWith(unchanged(carried), low, fourOff));
    // Nothing of this run on its lines: posted as it stands, or unable to block.
    assertEquals(List.of(carried), postedWith(unchanged(carried)));
    assertEquals(List.of(lowered), postedWith(changed(carried)));
  }

  /** Four lines off, another defect, or another file is another finding: both are posted. */
  @Test
  void aFindingOfThisRunThatIsNotOnTheCarriedOnesLinesIsPostedBesideIt() {
    var carried = graded("high", 5, "l5();");
    var fourOff = graded("high", 1, "l1();");
    var otherDefect =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file(A)
            .line(2)
            .title("SQL injection through other")
            .description("d")
            .suggestionOld("l2();")
            .build();
    var otherFile =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/B.java")
            .line(5)
            .title("Null dereference in lookup")
            .description("d")
            .suggestionOld("l5();")
            .build();

    assertEquals(
        List.of(carried, fourOff, otherDefect, otherFile),
        postedWith(unchanged(carried), fourOff, otherDefect, otherFile));
  }

  /**
   * The same with a carried finding no call got because its quote fits two places: the whole file
   * was sent, the file changed, and this run verified a finding two lines from where the carried
   * one cites. This run's finding is the one posted.
   */
  @Test
  void aFindingOfThisRunStaysBesideACarriedOneWhoseQuoteFitsNoSinglePlace() {
    var patch = lines("dup();", "a();", "b();", "c();", "d();", "e();", "f();", "g();", "dup();");
    var file = diff(A, patch);
    var carried = graded("high", 5, "dup();");
    var own = graded("high", 7, "f();");

    var posted =
        unscreened(
                ReviewResponse.builder().findings(List.of(own)).build(),
                List.of(changed(carried)),
                List.of(sent(whole(file), file)),
                new DiffLineResolver(Map.of(A, patch)))
            .findings();

    assertEquals(List.of(own), posted);
  }

  /**
   * Each carried finding posted without a call that got it is noted under the finding as posted, so
   * the run can hand it on as it was verified. One that was left out is not noted.
   */
  @Test
  void theCarriedFindingsPostedWithoutACallThatGotThemAreNotedForTheHandOn() {
    var file = diff(A, EIGHT_LINES);
    var calls = List.of(sent(cut(file, 3), file));
    var resolver = new DiffLineResolver(Map.of(A, EIGHT_LINES));
    var stands = unchanged(graded("high", 5, "l5();"));
    var demotedOne =
        changed(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file(A)
                .line(8)
                .title("Leak of handle")
                .description("d")
                .suggestionOld("l8();")
                .suggestionNew("x")
                .build());
    var leftOut =
        changed(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file(A)
                .line(7)
                .title("Race on counter")
                .description("d")
                .suggestionOld("l7();")
                .suggestionNew("x")
                .build());
    var raisedHere =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file(A)
            .line(7)
            .title("Race on counter")
            .description("d")
            .suggestionOld("l2();")
            .suggestionNew("x")
            .build();
    var notGot = new SupersededFindingsCarryover.NotGot();

    var joined =
        joinedWithNoCall(
            ReviewResponse.builder().findings(List.of(raisedHere)).build(),
            List.of(stands, demotedOne, leftOut),
            calls,
            resolver,
            notGot);

    assertEquals(3, joined.findings().size());
    assertEquals(Optional.of(stands.verified()), notGot.recordOf(joined.findings().get(0)));
    assertEquals("low", joined.findings().get(1).confidence());
    assertEquals(Optional.of(demotedOne.verified()), notGot.recordOf(joined.findings().get(1)));
    assertEquals(Optional.empty(), notGot.recordOf(raisedHere), "this run's own");
    assertEquals(
        Optional.empty(),
        notGot.recordOf(graded("high", 6, "l5();")),
        "another line is another finding");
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
        unscreened(
                ReviewResponse.builder().findings(List.of(again)).build(),
                List.of(changed(unquoted), changed(blank)),
                calls,
                resolver)
            .findings());
    assertEquals(
        List.of(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("low")
                .file(A)
                .line(3)
                .title("Null dereference in lookup")
                .description("d")
                .build()),
        unscreened(ReviewResponse.builder().build(), List.of(changed(unquoted)), calls, resolver)
            .findings(),
        "nothing raised again: posted, unable to block");
  }

  private static List<ReviewResponse.Finding> findingsOf(
      SupersededFindingsCarryover.Carried carried) {
    return carried.verified().stream().map(SupersededFindingsCarryover.Verified::finding).toList();
  }

  private static SupersededFindingsCarryover.Verified verifiedEarlier(
      ReviewResponse.Finding finding) {
    return verifiedRecord(finding, "", "23e277100000000");
  }

  private static final RepoScope SCOPE =
      new RepoScope(TestScopes.INSTALLATION_ID, TestScopes.REPOSITORY_ID);
  private static final RepoScope OTHER_REPOSITORY =
      new RepoScope(TestScopes.INSTALLATION_ID, TestScopes.REPOSITORY_ID + 1);
  private static final RepoScope OTHER_INSTALLATION =
      new RepoScope(TestScopes.INSTALLATION_ID + 1, TestScopes.REPOSITORY_ID);

  @Test
  void whatTheSupersededRunLeftStaysUntilAReviewOfThePullRequestIsPosted() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    var carried = carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING);

    assertEquals(SUPERSEDED, carried.verified().getFirst().head());
    assertEquals(List.of(finding("Lost")), findingsOf(carried));
    // The run that took it may still fail or stand down: the next one finds it again.
    assertEquals(
        carried.verified(), carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).verified());

    carryover.posted(SCOPE, 18);

    // On the pull request now: a later push must not be shown findings a review already posted.
    assertTrue(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).isEmpty());
  }

  @Test
  void aPostedReviewUsesUpOnlyItsOwnPullRequestsEntry() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    carryover.posted(SCOPE, 19);
    carryover.posted(OTHER_REPOSITORY, 18);
    carryover.posted(OTHER_INSTALLATION, 18);

    assertEquals(1, findingsOf(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING)).size());
  }

  @Test
  void nothingIsCarriedAcrossPullRequestsRepositoriesOrInstallations() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    assertTrue(carryover.take(SCOPE, "owner", "repo", 19, SUPERSEDING).isEmpty());
    assertTrue(carryover.take(OTHER_REPOSITORY, "owner", "repo", 18, SUPERSEDING).isEmpty());
    assertTrue(carryover.take(OTHER_INSTALLATION, "owner", "repo", 18, SUPERSEDING).isEmpty());
    // The entry for #18 is untouched by the misses.
    assertEquals(1, findingsOf(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING)).size());
  }

  /** A repository is known by the ids of the signed payload, whatever it is called. */
  @Test
  void aRenamedRepositoryKeepsItsEntry() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    var carried = carryover.take(SCOPE, "new-owner", "renamed", 18, SUPERSEDING);

    assertEquals(List.of(finding("Lost")), findingsOf(carried));
  }

  /** The old name can be given to a new repository, whose pull requests start at 1 again. */
  @Test
  void aRepositoryMadeLaterUnderTheOldNameGetsNothingOfTheOldOne() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    assertTrue(carryover.take(OTHER_REPOSITORY, "owner", "repo", 18, SUPERSEDING).isEmpty());
    assertTrue(carryover.take(OTHER_REPOSITORY, "owner", "repo", 18, "ffff000").isEmpty());
  }

  @Test
  void closingThePullRequestDropsItsEntryAndReopeningItDoesNot() {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(
            SCOPE, "owner", "repo", 18, SUPERSEDED, SUPERSEDING),
        List.of(finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    carryover.onClosure(new PullRequestClosure(SCOPE, 18, false));
    carryover.onClosure(new PullRequestClosure(SCOPE, 19, true));
    carryover.onClosure(new PullRequestClosure(OTHER_REPOSITORY, 18, true));
    assertFalse(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).isEmpty());

    carryover.onClosure(new PullRequestClosure(SCOPE, 18, true));
    assertTrue(carryover.take(SCOPE, "owner", "repo", 18, SUPERSEDING).isEmpty());
  }

  // --- One rule: the entry, each run's own copy of it, and what the summary says of it ---

  private static final String PUT_THROUGH =
      "put through the checks this review makes of its own findings, and posted";
  private static final String STANDS =
      "posted as the earlier review left it, its file being unchanged since";
  private static final String UNCONFIRMED =
      "listed at low confidence and without a suggested fix: no review call read its code, and its"
          + " file changed or could not be compared, or a claim like it was rejected since it was"
          + " verified";
  private static final String REGRADED =
      "posted with a grade a later step of this review set, no review call having read its code";
  private static final String LEFT_OUT =
      "left out, because this review raised the same defect itself, its checks rejected it or it"
          + " was already answered on the pull request";
  private static final String NOT_IN_DIFF =
      "dropped, because the diff no longer holds the code it flagged";

  private static final ReviewResponse NOTHING_RAISED = ReviewResponse.builder().build();

  /** What the scope note says became of the carried findings: its part after the colon. */
  private static String became(
      SupersededFindingsCarryover.Carried carried, List<ReviewResponse.Finding> endedWith) {
    var note = SupersededFindingsCarryover.formatScopeNote(carried, endedWith);
    return note.substring(note.indexOf(": ") + 2);
  }

  /**
   * A doubt cast by a run is written to what is kept for the pull request at once, and nothing else
   * of the run is: the doubted record loses its file SHA, every other record stays as it was, and
   * none is added or dropped. A run whose entry is gone by then writes nothing.
   */
  @Test
  void aDoubtIsWrittenToTheKeptEntryAtOnceAndNothingElseOfTheRunIs() {
    var doubted = finding("Doubted");
    var other = finding("Other");
    stashedBy(
        SUPERSEDED,
        List.of(doubted, other),
        List.of(
            GitHubPullRequestClient.FileDiff.builder("src/Main.java")
                .status("modified")
                .additions(1)
                .changes(1)
                .patch("")
                .sha("blob")
                .build()),
        SupersededFindingsCarryover.Carried.NONE);
    var took = takenFor(SUPERSEDING);
    var placed = allPlaced(took);
    var doubtedPlaced = placed.getFirst();

    var after =
        SupersededFindingsCarryover.unconfirmedWhere(
            placed, List.of(doubtedPlaced.finding()), took.notGot());

    assertFalse(after.getFirst().unchanged());
    assertTrue(after.getLast().unchanged());
    var kept = takenFor("head-c").verified();
    assertEquals(2, kept.size());
    assertEquals("", kept.getFirst().fileSha());
    assertEquals(doubtedPlaced.verified().id(), kept.getFirst().id());
    assertEquals(took.verified().getLast(), kept.getLast());

    // Nothing doubted writes nothing; an entry that is gone stays gone.
    SupersededFindingsCarryover.unconfirmedWhere(placed, List.of(), took.notGot());
    assertEquals(kept, takenFor("head-c").verified());
    carryover.posted(SCOPE, 9);
    SupersededFindingsCarryover.unconfirmedWhere(
        placed, List.of(placed.getLast().finding()), took.notGot());
    assertTrue(takenFor("head-d").isEmpty());
  }

  /**
   * Records built by hand, with no entry behind them, keep their notes nowhere: a doubt cast on
   * them still marks the findings, and nothing is written for the pull request or fails.
   */
  @Test
  void aRunWhoseRecordsAreKeptNowhereCanDoubtThemWithNothingWritten() {
    var doubted = verifiedRecord(finding("Doubted"), "sha", "head-one");
    var carried = new SupersededFindingsCarryover.Carried(List.of(doubted));
    var placed = List.of(placed(doubted, true));

    var after =
        SupersededFindingsCarryover.unconfirmedWhere(
            placed, List.of(placed.getFirst().finding()), carried.notGot());

    assertFalse(after.getFirst().unchanged());
    assertEquals("", after.getFirst().verified().fileSha());
    assertEquals(List.of(doubted), carried.verified());
    assertTrue(takenFor(SUPERSEDING).isEmpty());
  }

  private SupersededFindingsCarryover.Carried takenFor(String head) {
    return carryover.take(SCOPE, "owner", "repo", 9, head);
  }

  private void stashedBy(
      String head,
      List<ReviewResponse.Finding> findings,
      List<GitHubPullRequestClient.FileDiff> files,
      SupersededFindingsCarryover.Carried took) {
    carryover.stash(
        new SupersededFindingsCarryover.Supersession(SCOPE, "owner", "repo", 9, head, "next0000"),
        findings,
        files,
        took);
  }

  /** Every record of {@code took}, placed on a diff that still holds its code, file unchanged. */
  private static List<SupersededFindingsCarryover.Placed> allPlaced(
      SupersededFindingsCarryover.Carried took) {
    return took.verified().stream().map(r -> placed(r, true)).toList();
  }

  /**
   * The last step of a review that placed every record of {@code took} and whose calls got all but
   * {@code noCallGot}: those are posted as they were left.
   *
   * @return the findings the step leaves, the carried ones under their records' identities
   */
  private static List<ReviewResponse.Finding> endOfAReview(
      SupersededFindingsCarryover.Carried took, SupersededFindingsCarryover.Verified... noCallGot) {
    return SupersededFindingsCarryover.joinedUnscreened(
            NOTHING_RAISED,
            allPlaced(took),
            Stream.of(noCallGot).map(r -> placed(r, true)).toList(),
            took.notGot())
        .findings();
  }

  /**
   * The entry is kept until a review is posted, so two runs can take it one after the other. Each
   * gets its own copy: what the first noted of the findings it posted is not there for the second,
   * whose note and hand-on are decided by what the second did alone.
   */
  @Test
  void whatARunNotedOfTheEntryDoesNotReachTheRunThatTakesItNext() {
    var patch = lines("a();", "flagged();", "b();");
    var lost = at(A, 2, "flagged();");
    stashedBy(
        SUPERSEDED,
        List.of(lost),
        List.of(blob(A, patch, "sha-a1")),
        SupersededFindingsCarryover.Carried.NONE);
    // The first run posts it as it was left, no call having got it, and fails before posting.
    var first = takenFor(SUPERSEDING);
    var endOfFirst = endOfAReview(first, first.verified().getFirst());
    assertEquals("1 " + STANDS, became(first, endOfFirst));

    var second = takenFor("newer000");

    assertEquals(first.verified(), second.verified());
    assertNotSame(first.notGot(), second.notGot());
    // A call of the second got the code and kept the finding: it answers for it now.
    endOfAReview(second);
    var keptByTheSecond = allPlaced(second).getFirst().finding();
    assertEquals("1 " + PUT_THROUGH, became(second, List.of(keptByTheSecond)));
    stashedBy("newer000", List.of(keptByTheSecond), List.of(blob(A, patch, "sha-a2")), second);
    assertEquals(
        List.of(verifiedRecord(lost, "sha-a2", "newer000")), takenFor("newest00").verified());
  }

  /**
   * A run that stands down replaces the entry: what it took and still posted goes on as it was
   * verified, beside its own findings, and what it took and did not keep is gone.
   */
  @Test
  void aRunThatStandsDownReplacesTheEntryWithWhatItKeptOfItAndItsOwn() {
    var patch = lines("a();", "flagged();", "b();");
    var kept = at(A, 2, "flagged();");
    var notKept = at("src/B.java", 2, "flagged();");
    stashedBy(
        SUPERSEDED,
        List.of(kept, notKept),
        List.of(blob(A, patch, "sha-a1"), blob("src/B.java", patch, "sha-b1")),
        SupersededFindingsCarryover.Carried.NONE);
    var took = takenFor(SUPERSEDING);
    var posted = endOfAReview(took, took.verified().getFirst());
    var own = at("src/C.java", 1, "a();");

    stashedBy(
        SUPERSEDING,
        List.of(posted.getFirst(), own),
        List.of(blob(A, patch, "sha-a2"), blob("src/C.java", patch, "sha-c2")),
        took);

    assertEquals(
        List.of(
            verifiedRecord(kept, "sha-a1", SUPERSEDED), verifiedRecord(own, "sha-c2", SUPERSEDING)),
        takenFor("newer000").verified());
  }

  /** A run that stands down with no finding left hands nothing on, also of what it took. */
  @Test
  void aRunThatStandsDownWithNoFindingLeavesNothingOfWhatItTook() {
    stashedBy(
        SUPERSEDED, List.of(finding("Lost")), List.of(), SupersededFindingsCarryover.Carried.NONE);
    var took = takenFor(SUPERSEDING);

    stashedBy(SUPERSEDING, List.of(), List.of(), took);

    assertTrue(takenFor("newer000").isEmpty());
  }

  /** A finding handed on carries no identity of its own: the next run gives it its record's. */
  @Test
  void aRecordHoldsItsFindingWithoutTheIdentityOfTheRunBefore() {
    var took = new SupersededFindingsCarryover.Carried(List.of(verifiedEarlier(finding("Lost"))));
    var kept = allPlaced(took).getFirst().finding();
    assertEquals(took.verified().getFirst().id(), kept.carriedId());
    endOfAReview(took);

    stashedBy(SUPERSEDING, List.of(kept), List.of(), took);

    assertNull(takenFor("newer000").verified().getFirst().finding().carriedId());
  }

  // --- The summary's note ---

  @Test
  void theScopeNoteNamesTheCountAndTheHeadsTheFindingsWereVerifiedOn() {
    var one = new SupersededFindingsCarryover.Carried(List.of(verifiedEarlier(finding("Lost"))));
    // Handed on from an earlier superseded run: each head once, in the order first met.
    var three =
        new SupersededFindingsCarryover.Carried(
            List.of(
                verifiedRecord(finding("Older"), "", "0a1b2c3d4e5f"),
                verifiedRecord(finding("Lost"), "", SUPERSEDED),
                verifiedRecord(finding("Also"), "", "0a1b2c3d4e5f")));

    assertEquals(
        "",
        SupersededFindingsCarryover.formatScopeNote(
            SupersededFindingsCarryover.Carried.NONE, List.of(finding("Lost"))));
    assertEquals(
        "1 finding from the review of superseded head `23e2771`, abandoned when the pull request"
            + " head moved, was carried into this review: 1 "
            + NOT_IN_DIFF,
        SupersededFindingsCarryover.formatScopeNote(one, List.of()));
    assertEquals(
        "3 findings from the reviews of superseded heads `0a1b2c3`, `23e2771`, abandoned when the"
            + " pull request head moved, were carried into this review: 3 "
            + NOT_IN_DIFF,
        SupersededFindingsCarryover.formatScopeNote(three, List.of()));
  }

  private static ReviewResponse.Finding with(ReviewResponse.Finding finding, String confidence) {
    return finding.with(
        finding.risk(),
        confidence,
        finding.file(),
        finding.line(),
        finding.title(),
        finding.description(),
        finding.suggestionOld(),
        finding.suggestionNew());
  }

  /**
   * Each record is counted once, by the finding the review ended with for it and by nothing a step
   * changed of that finding on the way: the counts add up to the findings carried.
   */
  @Test
  void theScopeNoteCountsEachCarriedFindingByWhatTheReviewEndedWith() {
    var records =
        Stream.of("Checked", "Stands", "Stands too", "Changed", "Lifted", "Rejected", "Gone")
            .map(title -> verifiedEarlier(finding(title)))
            .toList();
    var carried = new SupersededFindingsCarryover.Carried(records);
    var placed =
        List.of(
            placed(records.get(0), true),
            placed(records.get(1), true),
            placed(records.get(2), true),
            placed(records.get(3), false),
            placed(records.get(4), false),
            placed(records.get(5), true));
    // No call got the code of the second to the fifth: they are posted without one.
    var joined =
        SupersededFindingsCarryover.joinedUnscreened(
                NOTHING_RAISED,
                placed,
                SupersededFindingsCarryover.gotByNoCall(
                    placed.subList(1, 5), List.of(), new DiffLineResolver(Map.of())),
                carried.notGot())
            .findings();
    assertEquals(List.of("high", "high", "low", "low"), confidences(joined));
    // A later step gives the title of one its issue number, and lifts the confidence of another.
    var stands = joined.get(0);
    var retitled =
        stands.with(
            stands.risk(),
            stands.confidence(),
            stands.file(),
            stands.line(),
            "Stands (#228)",
            stands.description(),
            stands.suggestionOld(),
            stands.suggestionNew());
    var endedWith =
        List.of(
            placed.get(0).finding(),
            retitled,
            joined.get(1),
            joined.get(2),
            with(joined.get(3), "medium"),
            // This review's own, in the words of the one its verifier turned down.
            finding("Rejected"));

    assertEquals(
        String.join(
            "; ",
            "1 " + PUT_THROUGH,
            "2 " + STANDS,
            "1 " + UNCONFIRMED,
            "1 " + REGRADED,
            "1 " + LEFT_OUT,
            "1 " + NOT_IN_DIFF),
        became(carried, endedWith));
    // A finding a later guard of the review dropped was left out as well.
    assertEquals("6 " + LEFT_OUT + "; 1 " + NOT_IN_DIFF, became(carried, List.of()));
    // One posted twice alike is still one record.
    assertEquals(
        "1 " + PUT_THROUGH + "; 5 " + LEFT_OUT + "; 1 " + NOT_IN_DIFF,
        became(carried, List.of(placed.get(0).finding(), placed.get(0).finding())));

    // Handed on: each record no call got as it was verified, the one a call got as this run's.
    stashedBy(SUPERSEDING, endedWith, List.of(), carried);
    assertEquals(
        List.of(
            verifiedRecord(finding("Checked"), "", SUPERSEDING),
            records.get(1),
            records.get(2),
            records.get(3),
            records.get(4),
            verifiedRecord(finding("Rejected"), "", SUPERSEDING)),
        takenFor("newer000").verified());
  }

  private static List<String> confidences(List<ReviewResponse.Finding> findings) {
    return findings.stream().map(ReviewResponse.Finding::confidence).toList();
  }

  /**
   * Two records on one file, line and title, told apart by their quotes: a call got both, kept one
   * and turned the other down. Each is counted for itself, and one is handed on.
   */
  @Test
  void twoRecordsOfOneFileLineAndTitleAreCountedAndHandedOnEachForItself() {
    var one =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file(A)
            .line(7)
            .title("Race on counter")
            .description("d")
            .suggestionOld("l7();")
            .suggestionNew("x")
            .build();
    var other =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file(A)
            .line(7)
            .title("Race on counter")
            .description("d")
            .suggestionOld("l8();")
            .suggestionNew("x")
            .build();
    var carried =
        new SupersededFindingsCarryover.Carried(
            List.of(
                verifiedRecord(one, "sha", "head-one"), verifiedRecord(other, "sha", "head-one")));
    assertNotEquals(carried.verified().get(0).id(), carried.verified().get(1).id());
    endOfAReview(carried);
    var keptByItsCall = allPlaced(carried).get(1).finding();

    assertEquals("1 " + PUT_THROUGH + "; 1 " + LEFT_OUT, became(carried, List.of(keptByItsCall)));
    stashedBy(SUPERSEDING, List.of(keptByItsCall), List.of(), carried);
    assertEquals(List.of(verifiedRecord(other, "", SUPERSEDING)), takenFor("newer000").verified());
  }

  /** Two findings a run ended with that are one in file, line, title and quote are one record. */
  @Test
  void twoFindingsAlikeAreHandedOnAsOneRecord() {
    stashedBy(
        SUPERSEDED,
        List.of(finding("Lost"), finding("Lost")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    assertEquals(
        List.of(verifiedRecord(finding("Lost"), "", SUPERSEDED)), takenFor("newer000").verified());
  }

  /**
   * A record no call got, posted twice alike: it is handed on as it was verified, and the second
   * copy, of the same grade, does not take its place as a finding of this run.
   */
  @Test
  void aRecordPostedTwiceAlikeIsHandedOnAsItWasVerified() {
    var took = new SupersededFindingsCarryover.Carried(List.of(verifiedEarlier(finding("Lost"))));
    var posted = endOfAReview(took, took.verified().getFirst()).getFirst();

    stashedBy(SUPERSEDING, List.of(posted, posted), List.of(), took);

    assertEquals(took.verified(), takenFor("newer000").verified());
  }

  private static ReviewResponse.Finding graded(String risk, String confidence, String title) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file("src/Main.java")
        .line(10)
        .title(title)
        .description("d")
        .suggestionOld("guard(x)")
        .suggestionNew("guard(x, y)")
        .build();
  }

  /**
   * Of two findings that are one in file, line, title and quote, the one of the higher risk is
   * handed on, then the one of the higher confidence, then the first, in the first one's place.
   */
  @Test
  void ofTwoFindingsAlikeTheStrongerIsHandedOn() {
    stashedBy(
        SUPERSEDED,
        List.of(
            graded("low", "high", "By risk"),
            graded("medium", "low", "By confidence"),
            graded("critical", "low", "By risk"),
            graded("medium", "high", "By confidence"),
            graded("high", "medium", "The first of two alike"),
            graded("high", "medium", "The first of two alike"),
            graded("critical", "high", "Weaker later"),
            graded("high", "high", "Weaker later"),
            graded("critical", "low", "Weaker later")),
        List.of(),
        SupersededFindingsCarryover.Carried.NONE);

    assertEquals(
        List.of(
            graded("critical", "low", "By risk"),
            graded("medium", "high", "By confidence"),
            graded("high", "medium", "The first of two alike"),
            graded("critical", "high", "Weaker later")),
        findingsOf(takenFor("newer000")));
  }

  /**
   * A finding no call got is posted at the confidence it was left with. The note says a later step
   * set its confidence only when the confidence differs, in more than its letter case.
   */
  @Test
  void aFindingNoCallGotIsRegradedOnlyWhenItsConfidenceDiffersInTheEnd() {
    var ungraded =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("src/Main.java")
            .line(10)
            .title("Ungraded")
            .description("d")
            .suggestionOld("q")
            .suggestionNew("x")
            .build();
    var carried =
        new SupersededFindingsCarryover.Carried(
            List.of(verifiedEarlier(finding("Lost")), verifiedEarlier(ungraded)));
    var posted = endOfAReview(carried, carried.verified().get(0), carried.verified().get(1));

    assertEquals("2 " + STANDS, became(carried, posted));
    assertEquals(
        "2 " + STANDS, became(carried, List.of(with(posted.get(0), "HIGH"), posted.get(1))));
    assertEquals(
        "1 " + STANDS + "; 1 " + REGRADED,
        became(carried, List.of(with(posted.get(0), "medium"), posted.get(1))));
    assertEquals(
        "1 " + STANDS + "; 1 " + REGRADED,
        became(carried, List.of(posted.get(0), with(posted.get(1), "low"))));
    assertEquals(
        "1 " + STANDS + "; 1 " + REGRADED,
        became(carried, List.of(with(posted.get(0), null), posted.get(1))));
    // Another risk at the same confidence is another grade too.
    var riskier =
        posted
            .get(0)
            .with("critical", "high", "src/Main.java", 10, "Lost", "d", "guard(x)", "guard(x, y)");
    assertEquals(
        "1 " + STANDS + "; 1 " + REGRADED, became(carried, List.of(riskier, posted.get(1))));
    // A title, a description, a quote or the letter case of a grade is no other grade.
    var reworded =
        posted.get(0).with("HIGH", "high", "src/Main.java", 10, "Other title", "e", "q", null);
    assertEquals("2 " + STANDS, became(carried, List.of(reworded, posted.get(1))));
    // Posted twice, the second time with another confidence: counted once, as first posted.
    assertEquals(
        "2 " + STANDS,
        became(carried, List.of(posted.get(0), posted.get(1), with(posted.get(0), "medium"))));
  }

  /** A finding a call got is counted as posted only while it is among the findings at the end. */
  @Test
  void aFindingACallGotIsLeftOutWhenTheReviewEndsWithoutIt() {
    var carried =
        new SupersededFindingsCarryover.Carried(List.of(verifiedEarlier(finding("Lost"))));
    endOfAReview(carried);

    assertEquals("1 " + LEFT_OUT, became(carried, List.of(finding("Lost"))), "the review's own");
    assertEquals(
        "1 " + PUT_THROUGH, became(carried, List.of(allPlaced(carried).getFirst().finding())));
  }

  /**
   * The carried findings no call got: one on an unchanged file as it was left, one on a changed
   * file at low confidence and without its suggestion, and none that a call did get.
   */
  @Test
  void theFindingsNoCallGotAreTheOnesNoAnsweredCallWasSentTheCodeOf() {
    var file = diff(A, EIGHT_LINES);
    var resolver = new DiffLineResolver(Map.of(A, EIGHT_LINES));
    // The hunk header and the first two lines: lines 5 and 8 were not sent.
    var calls = List.of(sent(cut(file, 3), file));
    var got = unchanged(at(A, 2, "l2();"));
    var stands = unchanged(graded("high", 5, "l5();"));
    var onAChangedFile =
        changed(
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file(A)
                .line(8)
                .title("Leak of handle")
                .description("d")
                .suggestionOld("l8();")
                .suggestionNew("x")
                .build());

    var noCallGot =
        SupersededFindingsCarryover.gotByNoCall(
            List.of(got, stands, onAChangedFile), calls, resolver);

    // Each as it was verified: what was already said of a finding is asked of it at that grade.
    assertEquals(List.of(stands, onAChangedFile), noCallGot);
    assertSame(onAChangedFile, noCallGot.get(1));
    // Lowered only when it joins the review's findings.
    var joined =
        SupersededFindingsCarryover.joinedUnscreened(
                NOTHING_RAISED,
                List.of(got, stands, onAChangedFile),
                noCallGot,
                new SupersededFindingsCarryover.NotGot())
            .findings();
    assertEquals(List.of("high", "low"), confidences(joined));
    assertNull(joined.get(1).suggestionNew());
    assertEquals(onAChangedFile.verified().id(), joined.get(1).carriedId());
    // With no call answered, every one of them is a finding no call got.
    assertEquals(
        3,
        SupersededFindingsCarryover.gotByNoCall(
                List.of(got, stands, onAChangedFile), List.of(), resolver)
            .size());
  }

  /** What a filter left of the candidates, by the record each finding was carried as. */
  @Test
  void theCandidatesAFilterKeptAreFoundByTheirRecords() {
    var kept = unchanged(finding("Kept"));
    var dropped = unchanged(finding("Dropped"));
    var retitled =
        kept.finding()
            .with("high", "high", "src/Main.java", 10, "Kept (#228)", "d", "guard(x)", "fix");

    assertEquals(
        List.of(kept),
        SupersededFindingsCarryover.among(
            List.of(kept, dropped),
            // A finding of the same words that is not the carried one stands in for nothing.
            ReviewResponse.builder().findings(List.of(retitled, finding("Dropped"))).build()));
  }

  /**
   * Which carried findings a call got is read from the part of each file's patch the call was sent.
   * That part is the same for every finding of the call, so it is read once a call, not once a
   * finding: the file's patch is read as often for fifty carried findings as for one.
   */
  @Test
  void whatACallWasSentIsReadOnceForAllTheCarriedFindings() {
    assertEquals(patchReadsFor(1), patchReadsFor(50));
  }

  /** How often one call's file has its patch read while {@code findings} carried ones are asked. */
  private static long patchReadsFor(int findings) {
    var patch = new StringBuilder("@@ -0,0 +1,200 @@");
    for (var line = 1; line <= 200; line++) {
      patch.append("\n+call").append(line).append("();");
    }
    var real = diff(A, patch.toString());
    // The file as the call got it, with each read of its patch recorded.
    var file = spy(real);
    var calls = List.of(sent(whole(real), file));
    var carried = new ArrayList<SupersededFindingsCarryover.Placed>();
    for (var line = 1; line <= findings; line++) {
      carried.add(unchanged(at(A, line * 4, "call" + line * 4 + "();")));
    }

    var noCallGot =
        SupersededFindingsCarryover.gotByNoCall(
            carried, calls, new DiffLineResolver(Map.of(A, real.patch())));

    assertEquals(List.of(), noCallGot);
    return mockingDetails(file).getInvocations().stream()
        .filter(call -> call.getMethod().getName().equals("patch"))
        .count();
  }
}
