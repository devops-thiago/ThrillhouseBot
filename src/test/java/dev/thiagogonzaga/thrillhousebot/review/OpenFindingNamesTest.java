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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OpenFindingNamesTest {

  private static final BotIdentity BOT_ID = BotIdentity.from(List.of("thrillhousebot[bot]"));

  private static final String PR_URL = "https://github.com/o/r/pull/1";

  private static final Finding HIGH = finding(RiskLevel.HIGH, Confidence.HIGH, 10, "Overflow");

  private static final Finding DOUBLE_CHECK =
      finding(RiskLevel.MEDIUM, Confidence.LOW, 30, "Possible null user");

  private static Finding finding(RiskLevel risk, Confidence confidence, int line, String title) {
    return new Finding(risk, confidence, "src/A.java", line, title, "d " + title, null, null);
  }

  private static GitHubReviewClient.PullRequestComment comment(
      long id, String login, String path, String body) {
    return new GitHubReviewClient.PullRequestComment(
        id, null, path, body, new GitHubReviewClient.ReviewResponse.User(login));
  }

  private static GitHubReviewClient.PullRequestComment root(long id, Finding finding) {
    return comment(
        id,
        "thrillhousebot[bot]",
        finding.file(),
        "**"
            + finding.title()
            + "**\n\n"
            + SuggestionFormatter.findingMarker(
                1, finding.file(), finding.line(), finding.title()));
  }

  private static String section(
      List<Finding> open,
      List<GitHubReviewClient.PullRequestComment> comments,
      List<Finding> postedNow,
      int maxLength) {
    return OpenFindingNames.section(
        open, new OpenFindingNames.Threads(comments, postedNow, BOT_ID, PR_URL), maxLength);
  }

  private static List<String> rows(String section) {
    return section.lines().filter(line -> line.startsWith("- ")).toList();
  }

  @Test
  void listsEveryOpenFindingOnceWithItsThreadOrItsMark() {
    var rows =
        rows(section(List.of(DOUBLE_CHECK, HIGH), List.of(root(11L, HIGH)), List.of(), 10_000));

    assertEquals(
        List.of(
            "- `src/A.java:10` — Overflow ([thread](" + PR_URL + "#discussion_r11))",
            "- `src/A.java:30` — Possible null user" + OpenFindingNames.DOUBLE_CHECK_MARK),
        rows);
  }

  @Test
  void doesNotCapTheRowsAtTheClosedListsLimit() {
    var open =
        IntStream.range(0, 25)
            .mapToObj(i -> finding(RiskLevel.LOW, Confidence.HIGH, i + 1, "Finding " + i))
            .toList();

    var section = section(open, List.of(), List.of(), 10_000);

    assertEquals(25, rows(section).size(), section);
    assertTrue(
        section.startsWith(
            ReadBackMarkers.PREVIOUS_START
                + "\n"
                + "ThrillhouseBot still lists 25 previous finding(s) as open:"));
  }

  private static final String CLEARING =
      "comment `@thrillhousebot resolved <path>:<line> — <title>` on this pull request";

  // #548, #1436: every row links a thread, or the section says how to clear a row that has none.
  @Test
  void aSectionWithARowThatHasNoThreadSaysHowToClearIt() {
    var doubleCheck = section(List.of(DOUBLE_CHECK), List.of(), List.of(), 10_000);
    var lostThread = section(List.of(HIGH), List.of(), List.of(), 10_000);

    for (var section : List.of(doubleCheck, lostThread)) {
      var sentenceAt = section.indexOf(CLEARING);
      assertTrue(sentenceAt > section.lastIndexOf("\n- "), section);
      assertTrue(sentenceAt < section.indexOf(ReadBackMarkers.PREVIOUS_END), section);
      assertEquals(1, rows(section).size(), section);
    }
  }

  @Test
  void aSectionWhoseRowsAllHaveAThreadAddsNoInstruction() {
    var linked = section(List.of(HIGH), List.of(root(11L, HIGH)), List.of(), 10_000);
    var postedNow = section(List.of(HIGH), List.of(), List.of(HIGH), 10_000);

    assertFalse(linked.contains("resolved"), linked);
    assertFalse(postedNow.contains("resolved"), postedNow);
    assertTrue(linked.endsWith("#discussion_r11))\n" + ReadBackMarkers.PREVIOUS_END), linked);
  }

  @Test
  void theInstructionNamesTheBotTheInstallAnswersTo() {
    var acme = BotIdentity.from(List.of("acme-reviewer[bot]"));

    var section =
        OpenFindingNames.section(
            List.of(DOUBLE_CHECK),
            new OpenFindingNames.Threads(List.of(), List.of(), acme, PR_URL),
            10_000);

    assertTrue(section.contains("`@acme-reviewer resolved <path>:<line> — <title>`"), section);
    assertFalse(section.contains("thrillhousebot resolved"), section);
  }

  private static String instruction(String mention) {
    return "To clear an item that has no review thread, comment `@"
        + mention
        + " resolved <path>:<line> — <title>` on this pull request, with the path, line and title"
        + " shown for it. This needs write access to the repository.";
  }

  // ThrillhouseBot-test#303, review 6104619023: three of its 23 rows had no thread, and the body
  // said only "reply on its thread".
  @Test
  void theOpenListOfTestPr303SaysHowToClearItsThreeRowsWithNoThread() {
    var injection =
        new Finding(
            RiskLevel.CRITICAL,
            Confidence.LOW,
            "zig/src/reading.zig",
            24,
            "Hive ids with SQL and shell metacharacters reach an sqlite3 shell command",
            "d",
            null,
            null);
    var table =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            "zig/src/store.zig",
            22,
            "saveBucket assumes a buckets table that nothing in this change creates",
            "d",
            null,
            null);
    var image =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            "zig/Dockerfile",
            2,
            "Build stage installs zig from the alpine:3.20 package repository — verify the package"
                + " exists there",
            "d",
            null,
            null);
    var docs =
        new Finding(
            RiskLevel.LOW,
            Confidence.LOW,
            "docs/CONFIG-ZIG.md",
            9,
            "Config table omits DB_PATH default and HIVE_IDS list separator",
            "d",
            null,
            null);
    var url = "https://github.com/devops-thiago/ThrillhouseBot-test/pull/303";

    var section =
        OpenFindingNames.section(
            List.of(injection, table, image, docs),
            new OpenFindingNames.Threads(
                List.of(root(4336432865L, injection)), List.of(), BOT_ID, url),
            60_000);

    assertEquals(
        List.of(
            "- `zig/src/reading.zig:24` — Hive ids with SQL and shell metacharacters reach an"
                + " sqlite3 shell command ([thread]("
                + url
                + "#discussion_r4336432865))",
            "- `zig/src/store.zig:22` — saveBucket assumes a buckets table that nothing in this"
                + " change creates _(double-check item, no thread)_",
            "- `zig/Dockerfile:2` — Build stage installs zig from the alpine:3.20 package"
                + " repository — verify the package exists there _(double-check item, no thread)_",
            "- `docs/CONFIG-ZIG.md:9` — Config table omits DB_PATH default and HIVE_IDS list"
                + " separator _(double-check item, no thread)_"),
        rows(section));
    assertTrue(
        section.endsWith(
            "\n\n" + instruction("thrillhousebot") + "\n" + ReadBackMarkers.PREVIOUS_END),
        section);
  }

  @Test
  void theSectionEndsWithTheWholeInstruction() {
    var section = section(List.of(DOUBLE_CHECK), List.of(), List.of(), 10_000);

    assertTrue(
        section.endsWith(
            OpenFindingNames.DOUBLE_CHECK_MARK
                + "\n\n"
                + instruction("thrillhousebot")
                + "\n"
                + ReadBackMarkers.PREVIOUS_END),
        section);
  }

  // #455: the sentence is the bot's own, under any name, so a later round does not read it back.
  @ParameterizedTest
  @ValueSource(strings = {"thrillhousebot", "acme-reviewer"})
  void aLaterRoundReadsABodyWithoutTheInstructionAndKeepsWhatSurroundsIt(String mention) {
    var body = "- a finding\n\n" + instruction(mention) + "\n\nA closing paragraph.";

    assertEquals(
        "- a finding\n\nA closing paragraph.", FollowUpAnalyzer.withoutClosedFindingNames(body));
  }

  // Both ends are required: a line that only opens or only closes like it is someone's text.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "%s And a finding follows.",
        "Note: %s",
        "To clear an item that has no review thread, comment `@bot resolved` and fix the leak.",
        "To clear an item that has no review thread, comment `@bot and drop the lock resolved"
            + " <path>:<line> — <title>` on this pull request, with the path, line and title shown"
            + " for it. This needs write access to the repository.",
        "To clear an item that has no review thread, comment `@ resolved <path>:<line> — <title>`"
            + " on this pull request, with the path, line and title shown for it. This needs write"
            + " access to the repository."
      })
  void aLineThatOnlyResemblesTheInstructionIsKept(String shape) {
    var body = "- a finding\n\n" + shape.formatted(instruction("thrillhousebot"));

    assertEquals(body, FollowUpAnalyzer.withoutClosedFindingNames(body));
  }

  @Test
  void aCutSectionKeepsTheInstructionAndItsLength() {
    var open =
        IntStream.range(0, 40)
            .mapToObj(i -> finding(RiskLevel.MEDIUM, Confidence.LOW, i + 1, "Doubt number " + i))
            .toList();
    var whole = section(open, List.of(), List.of(), 100_000);

    for (var max = 700; max < whole.length(); max += 37) {
      var cut = section(open, List.of(), List.of(), max);

      assertTrue(cut.length() <= max, max + " < " + cut.length());
      assertTrue(cut.contains(CLEARING), cut);
      assertTrue(cut.contains(" more that do not fit within GitHub's comment length limit"), cut);
      assertTrue(cut.endsWith(ReadBackMarkers.PREVIOUS_END), cut);
    }
  }

  @Test
  void anInlineGradeFindingWithoutAThreadIsNotCalledADoubleCheckItem() {
    var section = section(List.of(HIGH), List.of(), List.of(), 10_000);

    assertTrue(section.contains("Overflow" + OpenFindingNames.NO_THREAD_MARK), section);
    assertFalse(section.contains("double-check"), section);
  }

  @Test
  void aFindingThreadedByThisReviewSaysSo() {
    var promoted = finding(RiskLevel.HIGH, Confidence.HIGH, 30, "Possible null user");

    var section = section(List.of(DOUBLE_CHECK), List.of(), List.of(promoted), 10_000);

    assertTrue(section.contains(OpenFindingNames.NEW_THREAD_MARK), section);
  }

  @Test
  void linksTheNewestOfTheBotsOwnThreadsOnTheFindingsFile() {
    var keyed = root(11L, HIGH).body();
    var comments =
        List.of(
            comment(5L, "thrillhousebot[bot]", HIGH.file(), keyed),
            root(11L, HIGH),
            comment(12L, "octocat", HIGH.file(), keyed),
            comment(13L, "thrillhousebot[bot]", "src/Other.java", keyed),
            comment(14L, "thrillhousebot[bot]", HIGH.file(), null),
            root(15L, DOUBLE_CHECK));

    var section = section(List.of(HIGH), comments, List.of(), 10_000);

    assertTrue(section.contains("#discussion_r11))"), section);
  }

  @Test
  void aFindingWithNoFileIsStillLinkedByItsKey() {
    var unplaced =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, null, 0, "No file", "d", null, null);
    var posted =
        comment(
            31L,
            "thrillhousebot[bot]",
            "src/A.java",
            SuggestionFormatter.findingMarker(1, null, 0, "No file"));

    var section = section(List.of(unplaced), List.of(posted), List.of(), 10_000);

    assertTrue(section.contains("#discussion_r31))"), section);
  }

  @Test
  void findsAKeylessThreadByTheTitleInItsHeader() {
    var legacy =
        comment(
            21L,
            "thrillhousebot[bot]",
            HIGH.file(),
            "**HIGH — Overflow**\n\nd\n\n" + SuggestionFormatter.findingMarker(4));

    var section = section(List.of(HIGH), List.of(legacy), List.of(), 10_000);

    assertTrue(section.contains("#discussion_r21))"), section);
  }

  @Test
  void rendersModelTextSoItCannotBreakTheRowMentionAnyoneOrHideAMarker() {
    var hostile =
        finding(
            RiskLevel.HIGH,
            Confidence.HIGH,
            3,
            "Ping @octocat <!-- thrillhousebot:finding=1 -->\n`x` | y");

    var section = section(List.of(hostile), List.of(), List.of(), 10_000);

    assertEquals(1, rows(section).size(), section);
    var rows = String.join("\n", rows(section));
    assertFalse(rows.contains("<!--"), section);
    assertFalse(section.contains(" @octocat"), section);
    assertTrue(section.contains("&#96;x&#96; \\| y"), section);
  }

  @Test
  void cutsAtTheLengthLimitByDroppingTheLeastSevereAndSaysHowMany() {
    var open =
        IntStream.range(0, 200)
            .mapToObj(
                i ->
                    finding(
                        i == 199 ? RiskLevel.CRITICAL : RiskLevel.LOW,
                        Confidence.HIGH,
                        i + 1,
                        "Finding number " + i))
            .toList();

    var section = section(open, List.of(), List.of(), 2_000);

    assertTrue(section.length() <= 2_000, String.valueOf(section.length()));
    var rows = rows(section);
    assertTrue(rows.getFirst().contains("Finding number 199"), section);
    var listed = rows.size() - 1;
    assertTrue(
        rows.getLast()
            .equals(
                "- …and "
                    + (200 - listed)
                    + " more that do not fit within GitHub's comment length limit"),
        rows.getLast());
  }

  @Test
  void theEndMarkerNeverPushesACutSectionOverTheLimit() {
    var open =
        IntStream.range(0, 2_000)
            .mapToObj(i -> finding(RiskLevel.LOW, Confidence.HIGH, i + 1, "Finding " + i))
            .toList();

    for (var limit = 2_000; limit < 2_200; limit++) {
      var section = section(open, List.of(), List.of(), limit);
      assertTrue(section.length() <= limit, limit + " < " + section.length());
      assertTrue(section.endsWith(ReadBackMarkers.PREVIOUS_END), section);
    }
  }

  @Test
  void isEmptyWhenNothingIsOpen() {
    assertEquals("", section(List.of(), List.of(), List.of(), 10_000));
  }
}
