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

import static org.junit.jupiter.api.Assertions.*;

import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.RaisedAnchor;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.Side;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StoredRoundChangesTest {

  private static final String FILE = "src/A.java";
  private static final String OTHER = "src/B.java";
  private static final String HEAD_1 = "AAAA111";
  private static final String HEAD_2 = "bbbb222";

  /** Answers every question the rows cannot with {@link FileChange#CHANGED}, so it shows. */
  private static final DiffLineResolver.RoundChanges FALLBACK = (round, path) -> FileChange.CHANGED;

  private static FindingLedger.Row row(
      String key, String file, String raisedHead, String blob, RaisedAnchor anchor) {
    return new FindingLedger.Row(
        key,
        new FindingLedger.Subject(file, 3, "high", "high", "t", "x();"),
        anchor,
        blob,
        new FindingLedger.Status(FindingLedger.OPEN, raisedHead, raisedHead, null),
        FindingLedger.Thread.NONE);
  }

  @Test
  void theSameBlobAtTheRaisingRoundAndNowIsUnchangedAndAnotherIsChanged() {
    var changes =
        new StoredRoundChanges(
            List.of(row("k1", FILE, HEAD_1, "blob-1", null), row("k2", OTHER, HEAD_1, "b-1", null)),
            List.of(HEAD_2, HEAD_1),
            Map.of(FILE, "BLOB-1", OTHER, "b-2"),
            FALLBACK);

    assertEquals(FileChange.UNCHANGED, changes.since(1, FILE), "the SHA case does not matter");
    assertEquals(FileChange.CHANGED, changes.since(1, OTHER));
  }

  @Test
  void noLineOfAFileWithTheSameBlobWasAddedAndAnyOtherFileIsTheFallbacksAnswer() {
    var fallback =
        new DiffLineResolver.RoundChanges() {
          @Override
          public FileChange since(int round, String path) {
            return FileChange.CHANGED;
          }

          @Override
          public Optional<Set<Integer>> addedLinesSince(int round, String path) {
            return Optional.of(Set.of(7));
          }
        };
    var changes =
        new StoredRoundChanges(
            List.of(row("k1", FILE, HEAD_1, "blob-1", null), row("k2", OTHER, HEAD_1, "b-1", null)),
            List.of(HEAD_2, HEAD_1),
            Map.of(FILE, "blob-1", OTHER, "b-2"),
            fallback);

    assertEquals(Optional.of(Set.of()), changes.addedLinesSince(1, FILE));
    assertEquals(Optional.of(Set.of(7)), changes.addedLinesSince(1, OTHER));
    assertEquals(
        Optional.empty(),
        DiffLineResolver.RoundChanges.NONE.addedLinesSince(0, FILE),
        "nothing is known without a comparison");
  }

  @Test
  void whatTheRowsDoNotKnowIsTheFallbacksAnswer() {
    var changes =
        new StoredRoundChanges(
            List.of(
                row("k1", FILE, HEAD_1, "blob-1", null),
                row("k2", OTHER, null, "b", null),
                row("k3", null, HEAD_1, "b", null),
                row("k4", "src/C.java", HEAD_1, null, null)),
            Arrays.asList(null, HEAD_1),
            Map.of(OTHER, "b"),
            FALLBACK);

    assertEquals(FileChange.CHANGED, changes.since(1, FILE), "the file left this head's listing");
    assertEquals(FileChange.CHANGED, changes.since(0, FILE), "a round with no recorded head");
    assertEquals(FileChange.CHANGED, changes.since(2, FILE), "past the rounds");
    assertEquals(FileChange.CHANGED, changes.since(-1, FILE));
    assertEquals(FileChange.CHANGED, changes.since(1, OTHER), "raised at no known head");
    assertEquals(FileChange.CHANGED, changes.since(1, null));
    assertEquals(FileChange.CHANGED, changes.since(1, "src/C.java"), "no blob stored");
  }

  @Test
  void theRowsTellHowEachFindingWasAnchoredWhenRaised() {
    var left = new RaisedAnchor(Side.LEFT, false);
    var changes =
        new StoredRoundChanges(
            List.of(row("k1", FILE, HEAD_1, "b", left), row("k2", FILE, HEAD_1, "b", null)),
            List.of(),
            Map.of(),
            DiffLineResolver.RoundChanges.NONE);

    assertEquals(Optional.of(left), changes.raisedAnchor("k1"));
    assertEquals(Optional.empty(), changes.raisedAnchor("k2"));
    assertEquals(Optional.empty(), DiffLineResolver.RoundChanges.NONE.raisedAnchor("k1"));
  }

  @Test
  void onlyFilesWithABlobShaAreListedAtTheHead() {
    var files =
        List.of(
            dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff.builder(FILE)
                .status("modified")
                .additions(1)
                .deletions(1)
                .changes(2)
                .patch("")
                .sha("sha-a")
                .build(),
            dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff.builder(OTHER)
                .status("modified")
                .additions(1)
                .deletions(1)
                .changes(2)
                .patch("")
                .build(),
            dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff.builder(null)
                .status("modified")
                .additions(1)
                .deletions(1)
                .changes(2)
                .patch("")
                .sha("sha-c")
                .build());

    assertEquals(Map.of(FILE, "sha-a"), FindingStates.headBlobs(files));
  }

  @Test
  void aRenamedFilesBlobIsKnownUnderItsOldNameToo() {
    var files =
        List.of(
            dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff.builder(
                    "b/New.java")
                .status("renamed")
                .previousFilename(FILE)
                .sha("sha-a")
                .build(),
            dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff.builder(
                    "b/Copy.java")
                .status("renamed")
                .previousFilename(OTHER)
                .sha("sha-b")
                .build(),
            dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff.builder(OTHER)
                .status("modified")
                .sha("sha-c")
                .build(),
            dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff.builder(
                    "b/Unknown.java")
                .status("renamed")
                .previousFilename("a/Unknown.java")
                .build());

    assertEquals(
        Map.of("b/New.java", "sha-a", FILE, "sha-a", "b/Copy.java", "sha-b", OTHER, "sha-c"),
        FindingStates.headBlobsByEveryName(files),
        "a file listed under the old name is that name's own");
  }

  @Test
  void theStatesReadARenamedFilesBlobUnderItsOldName() {
    var states =
        new InMemoryFindingStates(
            dev.thiagogonzaga.thrillhousebot.config.BotIdentity.from(List.of("bot[bot]")));
    states.rows.put("k", row("k", FILE, HEAD_1, "sha-a", null));
    var renamed =
        dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff.builder(
                "b/New.java")
            .status("renamed")
            .previousFilename(FILE)
            .sha("sha-a")
            .build();

    var changes = states.roundChanges(request(), List.of(HEAD_1), List.of(renamed), FALLBACK);

    assertEquals(FileChange.UNCHANGED, changes.since(0, FILE));
  }

  @Test
  void aFileOnlyTheComparisonShowsAsRenamedIsReadByTheBlobItGives() {
    for (var now : Arrays.asList("SHA-A", "sha-b", null)) {
      var renamed = new DiffLineResolver.Renamed("b/New.java", now, false);
      var comparison =
          new DiffLineResolver.RoundChanges() {
            @Override
            public FileChange since(int round, String path) {
              return FileChange.UNKNOWN;
            }

            @Override
            public Optional<DiffLineResolver.Renamed> renamedSince(int round, String path) {
              return FILE.equals(path) ? Optional.of(renamed) : Optional.empty();
            }
          };
      var changes =
          new StoredRoundChanges(
              List.of(row("k", FILE, HEAD_1, "sha-a", null)),
              List.of(HEAD_1),
              Map.of("b/New.java", "sha-a"),
              comparison);

      var expected =
          Map.of("SHA-A", FileChange.UNCHANGED, "sha-b", FileChange.CHANGED)
              .getOrDefault(String.valueOf(now), FileChange.UNKNOWN);
      assertEquals(expected, changes.since(0, FILE), "now " + now);
      assertEquals(Optional.of(renamed), changes.renamedSince(0, FILE));
    }
  }

  @Test
  void rowsThatCannotBeReadLeaveTheFallbackToAnswer() {
    // Outside the application there is no database, so reading the rows fails.
    var states =
        new FindingStates(
            dev.thiagogonzaga.thrillhousebot.config.BotIdentity.from(List.of("bot[bot]")));

    assertSame(FALLBACK, states.roundChanges(request(), List.of(), List.of(), FALLBACK));
  }

  private static ReviewOrchestrator.ReviewRequest request() {
    return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 1)
        .commitSha("head")
        .prTitle("t")
        .prDescription("b")
        .baseSha("base")
        .defaultBranch("main")
        .installationId(1L)
        .repositoryId(2L)
        .baseRef("main")
        .build();
  }

  /** The #1318 shape: a quote that runs past the patch, in a file the next round left alone. */
  private static final String PATCH = "@@ -5,2 +5,2 @@\n context();\n-old();\n+new();\n";

  private static ReviewResponse.Finding finding(String quote) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .file(FILE)
        .line(6)
        .title("Title")
        .description("d")
        .suggestionOld(quote)
        .build();
  }

  private static DiffLineResolver resolver(String key, RaisedAnchor anchor) {
    var rows =
        anchor == null
            ? List.<FindingLedger.Row>of()
            : List.of(row(key, FILE, HEAD_1, "b", anchor));
    return new DiffLineResolver(
        Map.of(FILE, PATCH),
        List.of(FILE),
        DiffLineResolver.HeadFiles.NONE,
        new StoredRoundChanges(rows, List.of(), Map.of(), DiffLineResolver.RoundChanges.NONE));
  }

  private static String keyOf(ReviewResponse.Finding finding) {
    return SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title());
  }

  @Test
  void aQuoteThatDidNotMatchInItsOwnRoundIsNotReadAsGoneOnlyBecauseItStillDoesNot() {
    var finding = finding("before();\ncontext();");

    assertTrue(
        resolver(keyOf(finding), new RaisedAnchor(Side.RIGHT, false))
            .isFindingStillPresent(finding, FILE));
    assertFalse(
        resolver(keyOf(finding), new RaisedAnchor(Side.RIGHT, true))
            .isFindingStillPresent(finding, FILE),
        "a quote that matched then and is gone now is gone");
    assertFalse(resolver(keyOf(finding), null).isFindingStillPresent(finding, FILE));
    assertFalse(
        resolver(keyOf(finding), new RaisedAnchor(Side.RIGHT, false))
            .isFindingStillPresent(finding, "src/Gone.java"),
        "a file that left the pull request takes the finding with it");
  }

  @Test
  void aFindingAboutRemovedCodeIsLookedForOnTheSideItWasRaisedOn() {
    var finding = finding("old();");

    assertTrue(
        resolver(keyOf(finding), new RaisedAnchor(Side.LEFT, true))
            .isFindingStillPresent(finding, FILE),
        "the patch still removes it");
    assertFalse(
        resolver(keyOf(finding), null).isFindingStillPresent(finding, FILE),
        "with nothing stored it is looked for on the head side, where it is not");
  }
}
