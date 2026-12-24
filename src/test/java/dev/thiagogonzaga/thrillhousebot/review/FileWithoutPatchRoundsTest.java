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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A finding on a file GitHub returns without a diff: a text diff too large to display (lines
 * counted, no patch) or a file it treats as binary (nothing counted, no patch). The finding stays
 * open while its code is in the file at the head, and while that file cannot be read.
 */
class FileWithoutPatchRoundsTest {

  private static final String FILE = "src/Orders.java";
  private static final String QUOTE = "count = count + 1;";
  private static final String PATCH =
      "@@ -0,0 +10,1 @@\n+" + QUOTE + "\n@@ -0,0 +60,1 @@\n+open();";
  private static final String PATCH_WITHOUT =
      "@@ -0,0 +10,1 @@\n+count.incrementAndGet();\n@@ -0,0 +60,1 @@\n+open();";
  private static final List<String> WITH_CODE = List.of("class Orders {", QUOTE, "open();", "}");
  private static final List<String> WITHOUT_CODE =
      List.of("class Orders {", "count.incrementAndGet();", "open();", "}");

  private static final ReviewResponse.Finding RACE =
      finding("critical", 10, "The order counter is not atomic", QUOTE);
  private static final ReviewResponse.Finding LEAK =
      finding("medium", 60, "The connection is never closed", "open();");

  private static ReviewResponse.Finding finding(String risk, int line, String title, String quote) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence("high")
        .file(FILE)
        .line(line)
        .title(title)
        .description("Goes wrong at line " + line + ".")
        .suggestionOld(quote)
        .build();
  }

  /** How GitHub lists the file whose patch it leaves out. */
  enum Listed {
    TOO_LARGE,
    BINARY
  }

  /** What the model says of the findings the prompt lists. */
  enum Model {
    SILENT,
    UNRESOLVED,
    RESOLVED
  }

  /**
   * One pull request: the finding is raised, a round on another defect follows when {@code older},
   * and then a push after which GitHub lists the file without a patch.
   */
  record Case(BlockingStrictness mode, Listed listed, boolean older, Model model) {

    /** The pull request, up to the round after the push. */
    FollowUpRounds rounds() {
      return rounds(RACE);
    }

    FollowUpRounds rounds(ReviewResponse.Finding raised) {
      var pr = new FollowUpRounds(mode);
      pr.modelReports = model != Model.SILENT;
      pr.patches.put(FILE, PATCH);
      pr.push(FILE);
      pr.round(List.of(raised));
      if (older) {
        pr.round(List.of(LEAK));
      }
      if (model == Model.RESOLVED) {
        pr.answer = statuses -> statuses.stream().map(s -> answered(s, raised)).toList();
      }
      pr.push(FILE);
      (listed == Listed.BINARY ? pr.binary : pr.tooLarge).add(FILE);
      return pr;
    }

    private static ReviewResponse.PreviousFindingStatus answered(
        ReviewResponse.PreviousFindingStatus status, ReviewResponse.Finding raised) {
      var value = key(raised).equals(status.key()) ? "resolved" : "unresolved";
      return new ReviewResponse.PreviousFindingStatus(status.id(), value, "n", status.key());
    }
  }

  static Stream<Case> cases() {
    var cases = new ArrayList<Case>();
    for (var mode : BlockingStrictness.values()) {
      for (var listed : Listed.values()) {
        for (var model : Model.values()) {
          cases.add(new Case(mode, listed, false, model));
          cases.add(new Case(mode, listed, true, model));
        }
      }
    }
    return cases.stream();
  }

  /** The status {@code result} gives the finding, whichever round raised it. */
  private static String statusOf(
      FollowUpRounds pr, ReviewResult result, ReviewResponse.Finding finding) {
    return result.previousStatuses().stream()
        .filter(
            status ->
                key(finding)
                    .equals(
                        key(
                            status.fromEarlierRound()
                                ? status.earlierRound().finding()
                                : pr.lastPrevious.get(status.id() - 1))))
        .map(ReviewResult.PreviousFindingStatus::status)
        .findFirst()
        .orElse("none");
  }

  private static void assertOpen(FollowUpRounds pr, ReviewResult result, String at) {
    assertOpen(pr, result, RACE, at);
  }

  private static void assertOpen(
      FollowUpRounds pr, ReviewResult result, ReviewResponse.Finding finding, String at) {
    assertEquals("unresolved", statusOf(pr, result, finding), at);
    assertNotEquals(ReviewState.APPROVE, result.reviewState(), at);
    assertFalse(result.heldOnCiOnly(), at);
    assertTrue(pr.states.openKeys().contains(key(finding)), at);
    assertTrue(result.summaryMarkdown().contains(finding.title()), result.summaryMarkdown());
    assertFalse(result.summaryMarkdown().contains("left the diff"), result.summaryMarkdown());
  }

  private static void assertClosed(
      FollowUpRounds pr, ReviewResult result, String status, String at) {
    assertEquals(status, statusOf(pr, result, RACE), at);
    assertFalse(pr.states.openKeys().contains(key(RACE)), at);
  }

  /** The patch is back, on a push of its own that leaves the file at {@code head}. */
  private static ReviewResult patchBack(FollowUpRounds pr, String patch, List<String> head) {
    pr.headFiles = path -> Optional.of(head);
    pr.tooLarge.clear();
    pr.binary.clear();
    pr.patches.put(FILE, patch);
    pr.push(FILE);
    pr.modelReports = false;
    return pr.round(List.of());
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFindingWhoseCodeIsInTheHeadFileStaysOpenUntilTheCodeGoes(Case at) {
    var pr = at.rounds();
    pr.headFiles = path -> Optional.of(WITH_CODE);

    assertOpen(pr, pr.round(List.of()), "without a patch");
    assertOpen(pr, patchBack(pr, PATCH, WITH_CODE), "the patch back, with the code");
    assertClosed(
        pr, patchBack(pr, PATCH_WITHOUT, WITHOUT_CODE), "superseded", "the patch back, code gone");
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFindingWhoseCodeIsNotInTheHeadFileIsClosed(Case at) {
    var pr = at.rounds();
    pr.headFiles = path -> Optional.of(WITHOUT_CODE);

    var result = pr.round(List.of());

    assertClosed(
        pr, result, at.model() == Model.RESOLVED ? "resolved" : "superseded", "without a patch");
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFindingStaysOpenWhileTheHeadFileCannotBeRead(Case at) {
    var pr = at.rounds();

    assertOpen(pr, pr.round(List.of()), "without a patch");
    assertOpen(pr, patchBack(pr, PATCH, WITH_CODE), "the patch back, with the code");
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFileThatIsNotTextShowsTheCodeAndNeverThatItIsGone(Case at) {
    for (var line : List.of("a\0b", "a�b")) {
      var pr = at.rounds();
      pr.headFiles = path -> Optional.of(List.of(line, QUOTE));
      assertOpen(pr, pr.round(List.of()), "with the code");

      pr = at.rounds();
      pr.headFiles = path -> Optional.of(List.of(line));
      assertOpen(pr, pr.round(List.of()), "with nothing that reads as the code");
    }
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFindingOnAFileThePullRequestRemovesIsClosed(Case at) {
    var pr = at.rounds();
    pr.removed.add(FILE);

    var result = pr.round(List.of());

    assertClosed(pr, result, at.model() == Model.RESOLVED ? "resolved" : "superseded", "removed");
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFindingThatQuotesNoCodeStaysOpen(Case at) {
    var unquoted = RACE.toBuilder().suggestionOld(null).build();
    var pr = at.rounds(unquoted);
    pr.headFiles = path -> Optional.of(WITHOUT_CODE);

    assertOpen(pr, pr.round(List.of()), unquoted, "without a patch");
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aMaintainerCanCloseTheFinding(Case at) {
    var pr = at.rounds();
    pr.reply(RACE, "@thrillhousebot resolved");
    assertClosed(pr, pr.round(List.of()), "resolved", "cleared on its thread");

    pr = at.rounds();
    pr.say("@thrillhousebot resolved " + FILE + ":10 — " + RACE.title());
    assertClosed(pr, pr.round(List.of()), "resolved", "cleared on the conversation");

    pr = at.rounds();
    pr.say("@thrillhousebot declined " + FILE + ":10 — " + RACE.title() + "\nWe accept this.");
    assertClosed(pr, pr.round(List.of()), "justified", "declined on the conversation");
  }

  /** The note the round gives the finding, whichever round raised it. */
  private static String noteOf(ReviewResult result) {
    return result.previousStatuses().stream()
        .filter(status -> status.fromEarlierRound())
        .map(ReviewResult.PreviousFindingStatus::note)
        .findFirst()
        .orElseThrow();
  }

  @Test
  void theNoteOfAHoldSaysWhetherTheCodeWasSeen() {
    var older = new Case(BlockingStrictness.BALANCED, Listed.BINARY, true, Model.SILENT);

    assertEquals(FollowUpAnalyzer.HELD_UNREAD_NOTE, noteOf(older.rounds().round(List.of())));

    var read = older.rounds();
    read.headFiles = path -> Optional.of(WITH_CODE);
    assertEquals(FollowUpAnalyzer.HELD_NOTE, noteOf(read.round(List.of())));

    // On the head the finding was raised on, its code is known to be there without a read.
    var same = new FollowUpRounds(BlockingStrictness.BALANCED);
    same.modelReports = false;
    same.binary.add(FILE);
    same.round(List.of(RACE));
    assertEquals(FollowUpAnalyzer.HELD_NOTE, noteOf(same.round(List.of())));
  }

  @Test
  void aResolvedNothingElseShowsIsHeldUnderANoteOfItsOwn() {
    var pr =
        new Case(BlockingStrictness.BALANCED, Listed.TOO_LARGE, false, Model.RESOLVED).rounds();

    var result = pr.round(List.of());

    assertEquals(
        List.of(ModelStatusScreen.NO_DIFF_HELD_NOTE),
        result.previousStatuses().stream().map(ReviewResult.PreviousFindingStatus::note).toList());
  }

  @Test
  void theHeadFileIsFetchedOnceForEveryFindingOnIt() {
    var client = mock(GitHubPullRequestClient.class);
    var text = String.join("\n", WITH_CODE).getBytes(StandardCharsets.UTF_8);
    when(client.getFileContent(any(), any(), any(), any(), any(), any()))
        .thenReturn(
            new GitHubPullRequestClient.FileContent(
                "Orders.java", FILE, Base64.getEncoder().encodeToString(text), "base64", 60));
    var pr = new Case(BlockingStrictness.BALANCED, Listed.BINARY, true, Model.UNRESOLVED).rounds();
    pr.headFiles = new HeadFileLines(client, "auth", "owner", "repo", "head");

    var result = pr.round(List.of());

    assertEquals(2, result.unresolvedPreviousCount());
    verify(client, times(1)).getFileContent(any(), any(), any(), any(), any(), any());
  }

  /**
   * The finding enters while its file has no patch and cannot be read, a round on another defect
   * follows when {@code older}, and the next push leaves the file without a patch still.
   */
  private static FollowUpRounds raisedUnread(Case at) {
    var pr = new FollowUpRounds(at.mode());
    pr.modelReports = at.model() != Model.SILENT;
    (at.listed() == Listed.BINARY ? pr.binary : pr.tooLarge).add(FILE);
    pr.push(FILE);
    pr.round(List.of(RACE));
    if (at.older()) {
      pr.round(List.of(LEAK));
    }
    if (at.model() == Model.RESOLVED) {
      pr.answer = statuses -> statuses.stream().map(s -> Case.answered(s, RACE)).toList();
    }
    pr.push(FILE);
    return pr;
  }

  @ParameterizedTest
  @MethodSource("cases")
  void aFindingRaisedWhileItsFileCouldNotBeReadFollowsTheFileOnceItCan(Case at) {
    var pr = raisedUnread(at);
    pr.headFiles = path -> Optional.of(WITH_CODE);
    assertOpen(pr, pr.round(List.of()), "read, with the code");

    pr = raisedUnread(at);
    pr.headFiles = path -> Optional.of(WITHOUT_CODE);
    assertClosed(
        pr,
        pr.round(List.of()),
        at.model() == Model.RESOLVED ? "resolved" : "superseded",
        "read, the code gone");

    pr = raisedUnread(at);
    assertOpen(pr, pr.round(List.of()), "still not read");
  }

  /** The modes, rounds and model answers of {@link #cases}, once each. */
  static Stream<Case> renames() {
    return cases().filter(at -> at.listed() == Listed.BINARY);
  }

  /** The finding raised under the old name, then the file listed as renamed with no change. */
  private static FollowUpRounds renamed(Case at, boolean changed) {
    var pr = at.rounds();
    pr.binary.clear();
    pr.renamed.put(FILE, "lib/Orders.java");
    if (!changed) {
      pr.checkOut(pr.lastHead);
    }
    return pr;
  }

  @ParameterizedTest
  @MethodSource("renames")
  void aFindingUnderTheOldNameOfARenameListedWithoutChangesFollowsTheFileThatChanged(Case at) {
    var pr = renamed(at, true);
    pr.headFiles =
        path -> path.equals("lib/Orders.java") ? Optional.of(WITH_CODE) : Optional.empty();
    assertOpen(pr, pr.round(List.of()), "the code is there");

    pr = renamed(at, true);
    pr.headFiles =
        path -> path.equals("lib/Orders.java") ? Optional.of(WITHOUT_CODE) : Optional.empty();
    assertClosed(
        pr,
        pr.round(List.of()),
        at.model() == Model.RESOLVED ? "resolved" : "superseded",
        "the code is gone");

    pr = renamed(at, true);
    assertOpen(pr, pr.round(List.of()), "the file cannot be read");
  }

  @ParameterizedTest
  @MethodSource("renames")
  void aFindingOnARenamedFileKnownUnchangedStaysOpenWithoutAReadOfTheFile(Case at) {
    var pr = renamed(at, false);
    pr.headFiles =
        path -> {
          throw new AssertionError("reads " + path);
        };

    var result = pr.round(List.of());

    assertOpen(pr, result, "unchanged");
    if (!at.older() && at.model() == Model.SILENT) {
      assertTrue(
          result.previousStatuses().getFirst().note().contains("renamed without content changes"));
    }
  }
}
