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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.CompareResponse;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.Whereabouts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import org.junit.jupiter.api.Test;

/** Which files changed since each prior round's head (#1319), from one comparison per head. */
class RoundFileChangesTest {

  private static final String HEAD = "headsha1";
  private static final String ROUND = "roundsha";

  private final GitHubPullRequestClient prClient = mock(GitHubPullRequestClient.class);

  private DiffLineResolver.RoundChanges changes(String... heads) {
    return RoundFileChanges.of(
        prClient,
        "auth",
        "o",
        "r",
        HEAD,
        new RoundFileChanges.Rounds(Arrays.asList(heads), heads.length));
  }

  private void compares(String base, CompareResponse response) {
    when(prClient.compareCommits(anyString(), anyString(), eq("o"), eq("r"), eq(base), eq(HEAD)))
        .thenReturn(response);
  }

  private static FileDiff file(String name) {
    return FileDiff.builder(name)
        .status("modified")
        .additions(1)
        .deletions(1)
        .changes(2)
        .patch("@@ -1 +1 @@\n-a\n+b")
        .build();
  }

  @Test
  void aListedFileChangedAndAnyOtherIsUnchangedFromOneComparison() {
    compares(ROUND, new CompareResponse(1, List.of(file("src/A.java")), "ahead"));
    var changes = changes(ROUND);

    assertEquals(FileChange.CHANGED, changes.since(0, "src/A.java"));
    assertEquals(FileChange.CHANGED, changes.since(0, "repo/src/A.java"));
    assertEquals(FileChange.UNCHANGED, changes.since(0, "src/B.java"));
    verify(prClient, times(1))
        .compareCommits(anyString(), anyString(), eq("o"), eq("r"), eq(ROUND), eq(HEAD));
  }

  @Test
  void aRenamedFileChangedUnderBothNamesUnlessItsContentDidNot() {
    compares(
        ROUND,
        new CompareResponse(
            1,
            List.of(
                FileDiff.builder("src/New.java")
                    .status("renamed")
                    .additions(1)
                    .changes(1)
                    .patch("")
                    .previousFilename("src/Old.java")
                    .build(),
                FileDiff.builder("src/Moved.java")
                    .status("renamed")
                    .previousFilename("src/Was.java")
                    .build()),
            "identical"));
    var changes = changes(ROUND);

    assertEquals(FileChange.CHANGED, changes.since(0, "src/Old.java"));
    assertEquals(FileChange.CHANGED, changes.since(0, "src/New.java"));
    assertEquals(FileChange.UNCHANGED, changes.since(0, "src/Was.java"));
  }

  @Test
  void aRenamedFilesNewNameIsTheComparisons() {
    compares(
        ROUND,
        new CompareResponse(
            1,
            List.of(
                FileDiff.builder("src/New.java")
                    .status("renamed")
                    .additions(1)
                    .changes(1)
                    .previousFilename("src/Old.java")
                    .sha("s1")
                    .build(),
                FileDiff.builder("src/Moved.java")
                    .status("renamed")
                    .previousFilename("src/Was.java")
                    .build(),
                FileDiff.builder("src/Copy.java")
                    .status("copied")
                    .previousFilename("src/Source.java")
                    .build(),
                FileDiff.builder("src/Gone.java").status("removed").deletions(3).changes(3).build(),
                FileDiff.builder("src/NoPrevious.java").status("renamed").build()),
            "ahead"));
    var changes = changes(ROUND, HEAD, null, " ");

    assertEquals(
        new Whereabouts(FileChange.CHANGED, "src/New.java", "s1", true),
        changes.whereabouts(0, "src/Old.java"));
    assertEquals(
        new Whereabouts(FileChange.UNCHANGED, "src/Moved.java", null, false),
        changes.whereabouts(0, "src/Was.java"));
    assertEquals(
        new Whereabouts(FileChange.CHANGED, null, null, true),
        changes.whereabouts(0, "src/Gone.java"),
        "removed, and nothing says where to");
    assertEquals(
        new Whereabouts(FileChange.UNCHANGED, "src/Other.java", null, true),
        changes.whereabouts(0, "src/Other.java"));
    assertEquals(
        new Whereabouts(FileChange.UNCHANGED, "src/Old.java", null, true),
        changes.whereabouts(1, "src/Old.java"),
        "the head itself");
    for (var round : List.of(-1, 2, 3, 4)) {
      assertEquals(
          new Whereabouts(FileChange.UNKNOWN, null, null, true),
          changes.whereabouts(round, "src/Old.java"),
          "at " + round);
    }
  }

  @Test
  void theLinesAddedSinceARoundAreThoseOfTheComparisonsPatch() {
    compares(
        ROUND,
        new CompareResponse(
            1,
            List.of(
                FileDiff.builder("src/A.java")
                    .status("modified")
                    .additions(2)
                    .deletions(1)
                    .changes(3)
                    .patch("@@ -4,3 +4,4 @@\n a\n-b\n+c\n+d\n e")
                    .build(),
                FileDiff.builder("src/Big.bin").status("modified").build(),
                FileDiff.builder("src/New.java")
                    .status("renamed")
                    .additions(1)
                    .changes(1)
                    .patch("@@ -1 +1,2 @@\n a\n+b")
                    .previousFilename("Old.java")
                    .build()),
            "ahead"));
    var changes = changes(ROUND, HEAD, "diverged");

    assertEquals(Optional.of(Set.of(5, 6)), changes.addedLinesSince(0, "src/A.java"));
    assertEquals(Optional.of(Set.of(5, 6)), changes.addedLinesSince(0, "repo/src/A.java"));
    assertEquals(Optional.of(Set.of(2)), changes.addedLinesSince(0, "src/New.java"));
    assertEquals(
        Optional.of(Set.of()), changes.addedLinesSince(0, "src/B.java"), "an unchanged file");
    assertEquals(Optional.of(Set.of()), changes.addedLinesSince(1, "src/A.java"), "the same head");
    assertEquals(Optional.empty(), changes.addedLinesSince(0, "src/Big.bin"), "no patch to read");
    assertEquals(Optional.empty(), changes.addedLinesSince(0, "Old.java"), "the name it had");
    assertEquals(Optional.empty(), changes.addedLinesSince(2, "src/A.java"), "no comparison");
    assertEquals(Optional.empty(), changes.addedLinesSince(3, "src/A.java"), "past the rounds");
  }

  @Test
  void aPathVariantThatFitsTwoComparedFilesHasNoKnownAddedLines() {
    compares(
        ROUND,
        new CompareResponse(
            1,
            List.of(
                FileDiff.builder("src/A.java")
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("@@ -1 +1,2 @@\n a\n+b")
                    .build(),
                FileDiff.builder("app/src/A.java")
                    .status("modified")
                    .additions(1)
                    .changes(1)
                    .patch("@@ -7 +7,2 @@\n a\n+b")
                    .build()),
            "ahead"));
    var changes = changes(ROUND);

    assertEquals(Optional.of(Set.of(2)), changes.addedLinesSince(0, "src/A.java"), "its own name");
    assertEquals(Optional.of(Set.of(8)), changes.addedLinesSince(0, "app/src/A.java"));
    assertEquals(Optional.empty(), changes.addedLinesSince(0, "repo/app/src/A.java"));
  }

  private static final String PROPERTIES = "src/main/resources/application.properties";
  private static final String MODULE_PROPERTIES = "module/" + PROPERTIES;

  private static FileDiff patched(String name, String patch) {
    return FileDiff.builder(name).status("modified").additions(1).changes(1).patch(patch).build();
  }

  /** A file the comparison lists and gives no patch for: binary, or too large to diff. */
  private static FileDiff patchless(String name) {
    return FileDiff.builder(name).status("modified").build();
  }

  /**
   * #1553: a file listed with no patch has no known added lines, whatever other file's name ends
   * like its own. The same file in another module is a different file.
   */
  @Test
  void aFileListedWithNoPatchIsNotAnsweredFromItsPathVariantTwin() {
    compares(
        ROUND,
        new CompareResponse(
            1,
            List.of(patchless(PROPERTIES), patched(MODULE_PROPERTIES, "@@ -7 +7,2 @@\n a\n+b")),
            "ahead"));
    var changes = changes(ROUND);

    assertEquals(FileChange.CHANGED, changes.since(0, PROPERTIES));
    assertEquals(Optional.empty(), changes.addedLinesSince(0, PROPERTIES), "no patch of its own");
    assertEquals(
        Optional.of(Set.of(8)), changes.addedLinesSince(0, MODULE_PROPERTIES), "its own patch");
  }

  @Test
  void aFileListedWithNoPatchIsNotAnsweredFromTheTwinListedBeforeOrAfterIt() {
    compares(
        ROUND,
        new CompareResponse(
            1,
            List.of(patched(MODULE_PROPERTIES, "@@ -7 +7,2 @@\n a\n+b"), patchless(PROPERTIES)),
            "ahead"));

    assertEquals(Optional.empty(), changes(ROUND).addedLinesSince(0, PROPERTIES));
  }

  /** Two listed files fit the path; that one of them has no patch does not single out the other. */
  @Test
  void aPathVariantThatFitsAPatchedFileAndAPatchlessOneHasNoKnownAddedLines() {
    compares(
        ROUND,
        new CompareResponse(
            1,
            List.of(patched("src/A.java", "@@ -1 +1,2 @@\n a\n+b"), patchless("app/src/A.java")),
            "ahead"));
    var changes = changes(ROUND);

    assertEquals(Optional.empty(), changes.addedLinesSince(0, "repo/app/src/A.java"));
    assertEquals(Optional.of(Set.of(2)), changes.addedLinesSince(0, "src/A.java"), "its own name");
    assertEquals(Optional.empty(), changes.addedLinesSince(0, "app/src/A.java"), "its own name");
  }

  @Test
  void aPathVariantOfOneFileListedWithNoPatchHasNoKnownAddedLines() {
    compares(
        ROUND,
        new CompareResponse(
            1,
            List.of(patchless("src/Big.bin"), patched("src/A.java", "@@ -1 +1,2 @@\n a\n+b")),
            "ahead"));
    var changes = changes(ROUND);

    assertEquals(Optional.empty(), changes.addedLinesSince(0, "repo/src/Big.bin"));
    assertEquals(Optional.of(Set.of(2)), changes.addedLinesSince(0, "repo/src/A.java"));
  }

  /** The name a renamed file had is a listed name: a path that fits it and another fits two. */
  @Test
  void aPathVariantThatFitsAFilesFormerNameAndAnotherFileHasNoKnownAddedLines() {
    compares(
        ROUND,
        new CompareResponse(
            1,
            List.of(
                FileDiff.builder("lib/Renamed.java")
                    .status("renamed")
                    .additions(1)
                    .changes(1)
                    .patch("@@ -1 +1,2 @@\n a\n+b")
                    .previousFilename("src/A.java")
                    .build(),
                patched("app/src/A.java", "@@ -7 +7,2 @@\n a\n+b")),
            "ahead"));
    var changes = changes(ROUND);

    assertEquals(Optional.empty(), changes.addedLinesSince(0, "src/A.java"), "the name it had");
    assertEquals(Optional.empty(), changes.addedLinesSince(0, "repo/app/src/A.java"));
    assertEquals(Optional.of(Set.of(8)), changes.addedLinesSince(0, "app/src/A.java"));
    assertEquals(Optional.of(Set.of(2)), changes.addedLinesSince(0, "lib/Renamed.java"));
  }

  @Test
  void aFileListedWithABlankPatchHasNoKnownAddedLines() {
    compares(
        ROUND,
        new CompareResponse(
            1, List.of(patched(PROPERTIES, ""), patched("src/Blank.java", " \n")), "ahead"));
    var changes = changes(ROUND);

    assertEquals(FileChange.CHANGED, changes.since(0, PROPERTIES));
    assertEquals(Optional.empty(), changes.addedLinesSince(0, PROPERTIES));
    assertEquals(Optional.empty(), changes.addedLinesSince(0, "src/Blank.java"));
  }

  /**
   * What the patch decides (#1553): a quote on lines the comparison cannot speak for is not known
   * to be unchanged, so the finding that quotes it is kept.
   */
  @Test
  void aQuoteInAFileListedWithNoPatchIsNotKnownToBeUnchanged() {
    compares(
        ROUND,
        new CompareResponse(
            1,
            List.of(patchless(PROPERTIES), patched(MODULE_PROPERTIES, "@@ -1 +1,2 @@\n a\n+b")),
            "ahead"));
    var diff =
        Map.of(
            PROPERTIES, "@@ -6,2 +6,3 @@\n a\n+timeout=0\n c",
            MODULE_PROPERTIES, "@@ -6,2 +6,3 @@\n a\n+timeout=0\n c");
    var resolver =
        new DiffLineResolver(diff, List.of(), DiffLineResolver.HeadFiles.NONE, changes(ROUND));

    assertFalse(resolver.quotesOnlyLinesUnchangedSince(0, PROPERTIES, "timeout=0", 7));
    assertTrue(
        resolver.quotesOnlyLinesUnchangedSince(0, MODULE_PROPERTIES, "timeout=0", 7),
        "the twin's own patch added line 2 only");
  }

  @Test
  void theRoundsOwnHeadIsUnchangedWithoutAComparison() {
    var changes = changes("HEADSHA1");

    assertEquals(FileChange.UNCHANGED, changes.since(0, "src/A.java"));
    verify(prClient, never())
        .compareCommits(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
  }

  @Test
  void aDivergedOrUnknownComparisonTellsNothing() {
    compares("diverged", new CompareResponse(2, List.of(file("src/A.java")), "diverged"));
    compares("nostatus", new CompareResponse(1, List.of(file("src/A.java"))));
    var changes = changes("diverged", "nostatus");

    assertEquals(FileChange.UNKNOWN, changes.since(0, "src/B.java"));
    assertEquals(FileChange.UNKNOWN, changes.since(1, "src/B.java"));
  }

  /**
   * The line names GitHub's status as a word of its own (#1765): "the head is diverged it" read
   * only for "behind". A comparison without a status says so instead of leaving the word out.
   */
  @Test
  void theSkippedComparisonsLineReadsForEveryStatus() {
    compares("wentback", new CompareResponse(1, List.of(file("src/A.java")), "behind"));
    compares("forked", new CompareResponse(2, List.of(file("src/A.java")), "diverged"));
    compares("nostatus", new CompareResponse(1, List.of(file("src/A.java"))));
    compares("blank", new CompareResponse(1, List.of(file("src/A.java")), " "));

    try (var log = CapturedLog.of(RoundFileChanges.class)) {
      var changes = changes("wentback", "forked", "nostatus", "blank");
      for (int round = 0; round < 4; round++) {
        changes.since(round, "src/B.java");
      }

      assertEquals(
          List.of(
              "Not reading file changes since wentback: GitHub compares the head to it as behind,"
                  + " not ahead",
              "Not reading file changes since forked: GitHub compares the head to it as diverged,"
                  + " not ahead",
              "Not reading file changes since nostatus: GitHub's comparison carries no status",
              "Not reading file changes since blank: GitHub's comparison carries no status"),
          log.at(Level.INFO));
    }
  }

  @Test
  void aComparisonAtGitHubsFileCapTellsNothing() {
    var files = new ArrayList<FileDiff>();
    for (var i = 0; i < RoundFileChanges.MAX_LISTED_FILES; i++) {
      files.add(file("f" + i));
    }
    compares(ROUND, new CompareResponse(1, files, "ahead"));

    assertEquals(FileChange.UNKNOWN, changes(ROUND).since(0, "src/B.java"));
  }

  @Test
  void aFailedComparisonTellsNothingAndIsNotRetried() {
    when(prClient.compareCommits(
            anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenThrow(new IllegalStateException("boom"));
    var changes = changes(ROUND);

    assertEquals(FileChange.UNKNOWN, changes.since(0, "src/A.java"));
    assertEquals(FileChange.UNKNOWN, changes.since(0, "src/B.java"));
    verify(prClient, times(1))
        .compareCommits(anyString(), anyString(), eq("o"), eq("r"), eq(ROUND), eq(HEAD));
  }

  @Test
  void roundsPastTheComparisonCapTellNothing() {
    var heads = new String[RoundFileChanges.MAX_COMPARISONS + 1];
    for (var i = 0; i < heads.length; i++) {
      heads[i] = "round" + i;
      compares(heads[i], new CompareResponse(1, List.of(), "ahead"));
    }
    var changes = changes(heads);

    for (var i = 0; i < RoundFileChanges.MAX_COMPARISONS; i++) {
      assertEquals(FileChange.UNCHANGED, changes.since(i, "src/A.java"));
    }
    assertEquals(FileChange.UNKNOWN, changes.since(RoundFileChanges.MAX_COMPARISONS, "src/A.java"));
  }

  @Test
  void aRoundWithNoKnownHeadOrOutsideTheHistoryTellsNothing() {
    var changes = changes(ROUND, null, " ");

    assertEquals(FileChange.UNKNOWN, changes.since(-1, "src/A.java"));
    assertEquals(FileChange.UNKNOWN, changes.since(1, "src/A.java"));
    assertEquals(FileChange.UNKNOWN, changes.since(2, "src/A.java"));
    assertEquals(FileChange.UNKNOWN, changes.since(3, "src/A.java"));
  }

  @Test
  void aHistoryThatCannotBeAlignedKnowsNothing() {
    var heads = List.of(ROUND);
    var none = DiffLineResolver.RoundChanges.NONE;

    assertSame(
        none,
        RoundFileChanges.of(prClient, "a", "o", "r", HEAD, new RoundFileChanges.Rounds(heads, 2)));
    assertSame(
        none,
        RoundFileChanges.of(prClient, "a", "o", "r", null, new RoundFileChanges.Rounds(heads, 1)));
    assertSame(
        none,
        RoundFileChanges.of(prClient, "a", "o", "r", " ", new RoundFileChanges.Rounds(heads, 1)));
    assertEquals(FileChange.UNKNOWN, none.since(0, "src/A.java"));
  }

  @Test
  void theResolverAsksTheRoundChangesAndKnowsNothingOfANullFile() {
    var resolver =
        new DiffLineResolver(
            java.util.Map.of(),
            List.of(),
            DiffLineResolver.HeadFiles.NONE,
            (round, path) -> FileChange.CHANGED);

    assertEquals(FileChange.CHANGED, resolver.fileChangeSince(0, "src/A.java"));
    assertEquals(FileChange.UNKNOWN, resolver.fileChangeSince(0, null));
    assertEquals(
        FileChange.UNKNOWN, new DiffLineResolver(java.util.Map.of()).fileChangeSince(0, "a"));
  }
}
