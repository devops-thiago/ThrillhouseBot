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
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class AgentNextStepsTest {

  /** A thread for every finding rated for one: a round whose threads all landed. */
  private static final Function<Finding, ManifestThreads.Presence> THREADS_BY_GRADE =
      finding -> ManifestThreads.Presence.of(finding.postsInline());

  private static final String SHA = "abcdef1234567890abcdef1234567890abcdef12";

  private static final BotIdentity BOT = BotIdentity.of("thrillhousebot[bot]");

  private static final BotIdentity CUSTOM_BOT = BotIdentity.of("acme-reviewer[bot]");

  @Test
  void renderListsManifestHintWhenOpenFindingsAreInTheManifest() {
    var finding =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 3, "Risk", "d", null, null);
    var round =
        new ReviewResult(
            List.of(finding),
            0,
            1,
            0,
            0,
            RiskLevel.HIGH,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            List.of(),
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var manifest = FindingsManifest.render(state);
    var section = AgentNextSteps.render(round, SHA, null, state, manifest, BOT, THREADS_BY_GRADE);

    assertTrue(section.contains(AgentNextSteps.SECTION_HEADING));
    assertTrue(section.contains("(no prior head fingerprint on this pull request)"));
    assertTrue(section.contains("at the top of this same comment"));
    assertTrue(section.contains("required checks green"));
    assertTrue(section.contains("/review"));
  }

  @Test
  void renderListsFileLineWhenManifestIsEmpty() {
    var finding =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/B.java", 9, "Check me", "d", null, null);
    var round =
        new ReviewResult(
            List.of(finding),
            0,
            0,
            0,
            1,
            RiskLevel.LOW,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            List.of(),
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var section =
        AgentNextSteps.render(
            round,
            SHA,
            SHA,
            state,
            "<!-- thrillhousebot:findings v=1 [] -->",
            BOT,
            THREADS_BY_GRADE);

    assertTrue(section.contains("unchanged since last summary"));
    assertTrue(section.contains("src/B.java:9"));
    assertTrue(section.contains("double-check only"));
    assertTrue(
        section.contains(
            "@thrillhousebot resolved `src/B.java:9` — " + MarkdownSafe.inline("Check me")));
    assertTrue(section.contains("ThrillhouseBot on this pull request"));
  }

  /**
   * The finding row and the {@code resolved} command of one double-check finding on {@code path}.
   */
  private static List<String> findingRowsFor(String path) {
    var finding = new Finding(RiskLevel.LOW, Confidence.LOW, path, 9, "Check me", "d", null, null);
    var round =
        new ReviewResult(
            List.of(finding),
            0,
            0,
            0,
            1,
            RiskLevel.LOW,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            List.of(),
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    return AgentNextSteps.render(round, SHA, null, state, null, BOT, THREADS_BY_GRADE)
        .lines()
        .filter(line -> line.contains("key ") || line.startsWith("- @thrillhousebot resolved "))
        .toList();
  }

  // A finding with no file has no path:line a resolved comment can name. A bare :line is also the
  // end of a real path, so the row does not invent one.
  @ParameterizedTest
  @ValueSource(strings = {"", " "})
  @NullSource
  void aFindingWithNoFileGetsNoLocatorAndNoResolvedCommand(String path) {
    var rows = findingRowsFor(path);

    assertEquals(1, rows.size());
    assertTrue(rows.get(0).contains("key "));
    assertFalse(rows.get(0).contains(":9"), rows.get(0));
  }

  // #1665: the finding's path:line is a name the bot did not write, and the key is a closed span.
  @Test
  void findingRowsPostThePathAsANameAndCloseTheKeySpan() {
    var key = SuggestionFormatter.findingKey("src/B.java", 9, "Check me");

    assertEquals(
        List.of(
            "- `src/B.java:9` (key `" + key + "`) — double-check only",
            "- @thrillhousebot resolved `src/B.java:9` — " + MarkdownSafe.inline("Check me")),
        findingRowsFor("src/B.java"));
  }

  @Test
  void findingRowsPostAPathHoldingAPipeAsACodeElement() {
    var path = "src/a|b.java";
    var key = SuggestionFormatter.findingKey(path, 9, "Check me");
    var name = MarkdownSafe.codeSpan(path + ":9");

    var rows = findingRowsFor(path);

    assertTrue(name.startsWith("<code>"), name);
    assertEquals(
        List.of(
            "- " + name + " (key `" + key + "`) — double-check only",
            "- @thrillhousebot resolved " + name + " — " + MarkdownSafe.inline("Check me")),
        rows);
    rows.forEach(row -> assertFalse(row.contains("a|b"), row));
  }

  @Test
  void findingRowsPostNoInvisibleCharacterOfAPath() {
    var path = "src/a\u200Bb.java";
    var key = SuggestionFormatter.findingKey(path, 9, "Check me");

    assertEquals(
        List.of(
            "- `src/ab.java:9` (key `" + key + "`) — double-check only",
            "- @thrillhousebot resolved `src/ab.java:9` — " + MarkdownSafe.inline("Check me")),
        findingRowsFor(path));
  }

  // The resolved command copied from the block still names its finding.
  @Test
  void theResolvedCommandCopiedFromTheBlockNamesItsFinding() {
    var command = findingRowsFor("src/B.java").get(1).substring("- ".length());

    assertTrue(FollowUpAnalyzer.CommentNaming.of(command).names("src/B.java", 9, "Check me"));
  }

  private static boolean names(String comment, String path, int line, String title) {
    return FollowUpAnalyzer.CommentNaming.of(comment).names(path, line, title);
  }

  // The resolved command for a path holding a pipe names its finding copied from the block's
  // markdown source (the code element) and from the rendered page (the plain path).
  @Test
  void theResolvedCommandForAPathHoldingAPipeNamesItsFindingEitherWayItIsCopied() {
    var path = "src/a|b.java";
    var source = findingRowsFor(path).get(1).substring("- ".length());

    assertTrue(source.contains("<code>"), source);
    assertTrue(names(source, path, 9, "Check me"), source);
    assertTrue(names("@thrillhousebot resolved src/a|b.java:9 — Check me", path, 9, "Check me"));
  }

  // The block posts no invisible character, so a path holding one is named by the path shown.
  @Test
  void theResolvedCommandForAPathHoldingAnInvisibleCharacterNamesItsFinding() {
    var path = "src/a\u200Bb.java";
    var source = findingRowsFor(path).get(1).substring("- ".length());

    assertTrue(names(source, path, 9, "Check me"), source);
    assertTrue(names("@thrillhousebot resolved src/ab.java:9 — Check me", path, 9, "Check me"));
    assertTrue(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved src/ab.java:9", path, List.of(9)));
    assertTrue(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved " + MarkdownSafe.codeSpan("src/a|b.java:9"),
            "src/a|b.java",
            List.of(9)));
  }

  // The path shown is still matched whole: another line, a longer path or another title is
  // another finding.
  @Test
  void thePathShownForAnInvisibleCharacterIsMatchedWhole() {
    var path = "src/a\u200Bb.java";

    assertFalse(names("@thrillhousebot resolved src/ab.java:10 — Check me", path, 1, "Check me"));
    assertFalse(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved other/src/ab.java:9", path, List.of(9)));
    assertFalse(names("@thrillhousebot resolved src/ab.java:9 — Beta", path, 9, "Alpha"));
    assertFalse(names("@thrillhousebot resolved src/ab.java:9 — Alpha", "src/ab.java", 9, "Beta"));
  }

  // What the reader compares a finding's path:line with is what the block posts for it.
  @Test
  void aLocatorIsReadAsTheBlockPostsIt() {
    for (var path : PostedNames.HOSTILE_OR_INVISIBLE) {
      assertEquals(
          ReadBack.of(PostedNames.copied(MarkdownSafe.codeSpan(path + ":9"))),
          FollowUpAnalyzer.Locator.of(path, 9).posted(),
          path);
    }
  }

  @Test
  void cheatsheetUsesTheInstallationsBotDisplayName() {
    var round =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.APPROVE,
            true,
            "summary",
            List.of(),
            List.of(),
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var section =
        AgentNextSteps.render(
            round, SHA, null, state, FindingsManifest.render(state), CUSTOM_BOT, THREADS_BY_GRADE);

    assertTrue(section.contains("**Acme-reviewer on this pull request**"));
    assertTrue(section.contains("@acme-reviewer review"));
  }

  /** The cheat sheet's title is bold prose, so the name's underscores are escaped there. */
  @Test
  void cheatsheetEscapesTheUnderscoresOfTheName() {
    var round =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.APPROVE,
            true,
            "summary",
            List.of(),
            List.of(),
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var section =
        AgentNextSteps.render(
            round,
            SHA,
            null,
            state,
            FindingsManifest.render(state),
            BotIdentity.of("_acme_[bot]"),
            THREADS_BY_GRADE);

    assertTrue(section.contains("**\\_acme\\_ on this pull request**"), section);
  }

  /** The CI line says of each check what it did: a failed check is not "pending or failing". */
  @Test
  void theCiLineSaysWhichCheckFailedAndWhichIsPending() {
    var held =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            List.of(
                new ReviewResult.CiCheck("build", "check-run", "failing", "failure"),
                new ReviewResult.CiCheck("lint", "check-run", "pending", null)),
            0);

    assertTrue(
        AgentNextSteps.heldCiText(held)
            .startsWith("**CI:** `build` failed, `lint` is pending.\n\n"),
        AgentNextSteps.heldCiText(held));
  }

  /**
   * A check's name is text a pull request can choose. The CI line posts it as every other surface
   * does ({@code CiCheck.postedName}): one name at a time, nothing in the line is a link, an image,
   * a mention, a tag or a reference, and the name copies as it is.
   */
  @Test
  void theCiLineNamesAHostileCheckInertly() {
    for (var name : PostedNames.HOSTILE) {
      var held =
          new ReviewResult(
              List.of(),
              0,
              0,
              0,
              0,
              null,
              ReviewState.COMMENT,
              true,
              "summary",
              List.of(),
              List.of(new ReviewResult.CiCheck(name, "check-run", "failing", "failure")),
              0);

      var line = AgentNextSteps.heldCiText(held).lines().findFirst().orElseThrow();

      assertTrue(line.startsWith("**CI:** ") && line.endsWith(" failed."), line);
      var posted = line.substring("**CI:** ".length(), line.length() - " failed.".length());
      PostedNames.assertInert(posted);
      assertEquals(name, PostedNames.copied(posted));
    }
  }

  /**
   * Names posted in their longest form (a code element of character references) do not make the
   * line grow with them: it names the first and as many as fit, and counts the rest.
   */
  @Test
  void theCiLineStaysBoundedWhenEveryNameIsPostedAsACodeElement() {
    var checks = new ArrayList<ReviewResult.CiCheck>();
    for (int i = 0; i < 25; i++) {
      checks.add(new ReviewResult.CiCheck("|" + "@".repeat(500), "check-run", "failing", "f"));
    }
    var held =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            checks,
            0);

    var line = AgentNextSteps.heldCiText(held).lines().findFirst().orElseThrow();

    int named = line.split("</code> failed", -1).length - 1;
    assertTrue(named >= 1 && named < 20, line.length() + " characters, " + named + " named");
    assertTrue(line.endsWith("</code> failed, and " + (25 - named) + " more."), line);
    assertTrue(line.length() < 2 * AgentNextSteps.MAX_CI_LINE_CHARS, "" + line.length());
  }

  private static String ciLineFor(String checkName) {
    var held =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            List.of(new ReviewResult.CiCheck(checkName, "check-run", "failing", "failure")),
            0);
    return AgentNextSteps.heldCiText(held).lines().findFirst().orElseThrow();
  }

  /**
   * The name is the one a reader sees and copies: no character that shows nothing or turns the text
   * around is posted, and a name with nothing to show reads as unnamed, as on every other surface
   * that names a check.
   */
  @Test
  void theCiLinePostsNoInvisibleCharacterOfACheckName() {
    assertEquals("**CI:** `build` failed.", ciLineFor("bu\u200Bild"));
    assertEquals("**CI:** `tset` failed.", ciLineFor("\u202Etset\u202C"));
    assertEquals("**CI:** (unnamed) failed.", ciLineFor("\u200B\u2060"));
    assertEquals(
        "**CI:** " + new ReviewResult.CiCheck("a|b", "", "", "").postedName() + " failed.",
        ciLineFor("a|b"));
  }

  /**
   * A check's name is the workflow's own text and a commit can carry any number of checks, so the
   * line names twenty, clips each name and counts the rest, as the review body does.
   */
  @Test
  void theCiLineIsBounded() {
    var checks = new ArrayList<ReviewResult.CiCheck>();
    for (int i = 0; i < 25; i++) {
      checks.add(
          new ReviewResult.CiCheck(
              "job-" + i + "-" + "x".repeat(500), "check-run", "failing", "f"));
    }
    var held =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            checks,
            0);

    var line = AgentNextSteps.heldCiText(held).lines().findFirst().orElseThrow();

    assertEquals(20, line.split("` failed", -1).length - 1, line);
    assertTrue(line.endsWith("` failed, and 5 more."), line);
    assertTrue(line.length() < 20 * 140, line);
    assertTrue(line.contains("`job-19-"), line);
    assertFalse(line.contains("job-20-"), line);

    var atTheLimit =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            checks.subList(0, 20),
            0);
    assertFalse(AgentNextSteps.heldCiText(atTheLimit).contains("more"));
  }

  @Test
  void renderNamesFailingChecksAndDefersCommandsUntilCiIsGreen() {
    var checks = List.of(new ReviewResult.CiCheck("build", "check-run", "failing", "failure"));
    var doubleCheck =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/B.java", 9, "Check me", "d", null, null);
    var round =
        new ReviewResult(
            List.of(doubleCheck),
            0,
            0,
            0,
            1,
            RiskLevel.LOW,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            checks,
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var section =
        AgentNextSteps.render(
            round, SHA, null, state, FindingsManifest.render(state), BOT, THREADS_BY_GRADE);

    assertTrue(section.contains("**CI:** `build` failed."), section);
    assertTrue(section.contains("Fix failing CI"));
    assertFalse(section.contains("After addressing findings"));
    assertFalse(section.contains("@thrillhousebot resolved `src/B.java:9`"));
  }

  @Test
  void headMarkerIsEmptyForBlankShaAndParsePriorHeadIgnoresMissingMarkers() {
    assertEquals("", AgentNextSteps.headMarker(null));
    assertEquals("", AgentNextSteps.headMarker("  "));
    assertEquals(null, AgentNextSteps.parsePriorHead(null));
    assertEquals(null, AgentNextSteps.parsePriorHead("  "));
    assertEquals(null, AgentNextSteps.parsePriorHead("no marker here"));
  }

  @Test
  void blankInputsLeaveTheSummaryAloneAndReadAsAnUnknownHead() {
    assertEquals("overview", AgentNextSteps.embedAfterHeading("overview", null));
    assertEquals("block", AgentNextSteps.embedAfterHeading("  ", "block"));

    var round = emptyRound(ReviewState.APPROVE);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var section =
        AgentNextSteps.render(
            round, "  ", null, state, FindingsManifest.render(state), BOT, THREADS_BY_GRADE);

    assertTrue(section.contains("**Head:** unknown"));
  }

  @Test
  void aMissingManifestListsEveryOpenFindingAndMarksOnlyTheThreadlessOnes() {
    var inline =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 1, "Inline", "d", null, null);
    var doubleCheck =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/B.java", 9, "Check me", "d", null, null);
    var round =
        new ReviewResult(
            List.of(inline, doubleCheck),
            0,
            1,
            0,
            1,
            RiskLevel.HIGH,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            List.of(),
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);

    for (var manifest : new String[] {null, ""}) {
      var rows =
          AgentNextSteps.render(round, SHA, null, state, manifest, BOT, THREADS_BY_GRADE)
              .lines()
              .filter(line -> line.startsWith("- `src/"))
              .toList();

      assertEquals(2, rows.size());
      assertFalse(rows.get(0).contains("double-check only"), rows.get(0));
      assertTrue(rows.get(1).contains("double-check only"), rows.get(1));
    }
  }

  @Test
  void failingCiWithNothingOpenSuggestsOnlyFixingCi() {
    var checks = List.of(new ReviewResult.CiCheck("build", "check-run", "failing", "failure"));
    var round =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            checks,
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var section =
        AgentNextSteps.render(
            round, SHA, null, state, FindingsManifest.render(state), BOT, THREADS_BY_GRADE);

    assertTrue(section.contains("**Suggested commands:**\n- Fix failing CI, then `/review`."));
  }

  @Test
  void appendHeadCoversUnknownShaNewHeadAndShortShas() {
    var round = emptyRound(ReviewState.APPROVE);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var unknown =
        AgentNextSteps.render(
            round, null, null, state, FindingsManifest.render(state), BOT, THREADS_BY_GRADE);
    assertTrue(unknown.contains("**Head:** unknown"));

    var newHead =
        AgentNextSteps.render(
            round,
            SHA,
            "0000000000000000000000000000000000000000",
            state,
            FindingsManifest.render(state),
            BOT,
            THREADS_BY_GRADE);
    assertTrue(newHead.contains("new since last summary"));

    var shortSha =
        AgentNextSteps.render(
            round, "abc123", null, state, FindingsManifest.render(state), BOT, THREADS_BY_GRADE);
    assertTrue(shortSha.contains("`abc123`"));
  }

  @Test
  void embedAfterHeadingFallsBackWhenTheSummaryLacksTheStandardHeading() {
    assertEquals("overview", AgentNextSteps.embedAfterHeading("overview", ""));
    assertEquals("block\n\noverview", AgentNextSteps.embedAfterHeading("overview", "block"));
    assertEquals("block", AgentNextSteps.embedAfterHeading(null, "block"));
  }

  @Test
  void openWorkTruncatesAfterMaxListedFindings() {
    var findings = new java.util.ArrayList<Finding>();
    for (int i = 0; i < AgentNextSteps.MAX_LISTED_FINDINGS + 3; i++) {
      findings.add(
          new Finding(
              RiskLevel.LOW, Confidence.LOW, "src/F" + i + ".java", i, "t" + i, "d", null, null));
    }
    var round =
        new ReviewResult(
            findings,
            0,
            0,
            0,
            findings.size(),
            RiskLevel.LOW,
            ReviewState.COMMENT,
            true,
            "s",
            List.of(),
            List.of(),
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var section =
        AgentNextSteps.render(
            round,
            SHA,
            null,
            state,
            "<!-- thrillhousebot:findings v=1 [] -->",
            BOT,
            THREADS_BY_GRADE);
    assertTrue(section.contains("… and 3 more"));
  }

  @Test
  void ciUnreadableAndInlineOnlyFindingsShapeSuggestedCommands() {
    var inline =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 1, "Inline", "d", null, null);
    var round =
        new ReviewResult(
            List.of(inline),
            0,
            1,
            0,
            0,
            RiskLevel.HIGH,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            List.of(),
            0,
            true,
            true,
            null);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var section =
        AgentNextSteps.render(
            round, SHA, null, state, FindingsManifest.render(state), BOT, THREADS_BY_GRADE);
    assertTrue(section.contains("status could not be read"));
    assertTrue(section.contains("Fix failing CI"));
    assertFalse(section.contains("@thrillhousebot resolved `"));
  }

  @Test
  void headMarkerRoundTripsThroughParsePriorHead() {
    var marker = AgentNextSteps.headMarker(SHA);
    assertTrue(marker.startsWith(AgentNextSteps.HEAD_MARKER_PREFIX));
    assertEqualsIgnoreCase(
        SHA, AgentNextSteps.parsePriorHead(PrSummaryGenerator.SUMMARY_MARKER + "\n" + marker));
  }

  @Test
  void cheatsheetIsAlwaysPresentEvenWithNoFindingsAndGreenCi() {
    var round =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.APPROVE,
            true,
            "summary",
            List.of(),
            List.of(),
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var section =
        AgentNextSteps.render(
            round, SHA, null, state, FindingsManifest.render(state), BOT, THREADS_BY_GRADE);

    assertTrue(section.contains("**ThrillhouseBot on this pull request**"));
    assertTrue(section.contains("/help"));
    assertTrue(section.contains("/summary"));
    assertTrue(section.contains("/resolve"));
    assertTrue(section.contains("different from"));
    assertFalse(section.contains("**Suggested commands:**"));
  }

  @Test
  void embedAfterHeadingPlacesSectionBeforeTheOverview() {
    var overview = PrSummaryGenerator.SUMMARY_HEADING + "\n\nPurpose text.";
    var embedded =
        AgentNextSteps.embedAfterHeading(
            overview, AgentNextSteps.SECTION_HEADING + "\n\n**Head:**");
    assertTrue(embedded.startsWith(PrSummaryGenerator.SUMMARY_HEADING));
    int headingEnd = embedded.indexOf("Purpose text.");
    int sectionStart = embedded.indexOf(AgentNextSteps.SECTION_HEADING);
    assertTrue(sectionStart > 0 && sectionStart < headingEnd);
  }

  @Test
  void embedAfterHeadingKeepsBannersAboveTheHeading() {
    var banner = ReviewResult.confidenceHoldNotice(1);
    var summary = banner + PrSummaryGenerator.SUMMARY_HEADING + "\n\nPurpose text.";

    assertEquals(
        banner + PrSummaryGenerator.SUMMARY_HEADING + "\n\nblock\n\nPurpose text.",
        AgentNextSteps.embedAfterHeading(summary, "block"));
  }

  @Test
  void commandPlaceholdersStayInsideCodeSpansSoGitHubDoesNotDropThem() {
    var inline =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 1, "Inline", "d", null, null);
    var round =
        new ReviewResult(
            List.of(inline),
            0,
            1,
            0,
            0,
            RiskLevel.HIGH,
            ReviewState.COMMENT,
            true,
            "summary",
            List.of(),
            List.of(),
            0);
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    var section =
        AgentNextSteps.render(
            round, SHA, null, state, FindingsManifest.render(state), BOT, THREADS_BY_GRADE);

    // Every open finding has its thread, so no line says how to clear one without; the fixed
    // reference still lists both commands.
    assertFalse(section.contains("To clear a finding"), section);
    assertTrue(section.contains("- `@thrillhousebot resolved <path>:<line> — <title>` — "));
    assertTrue(section.contains("- `@thrillhousebot declined <path>:<line> — <title>` plus"));
    var outsideCodeSpans = section.replaceAll("`[^`\n]*`", "");
    assertFalse(outsideCodeSpans.contains("<path>"), outsideCodeSpans);
    assertFalse(outsideCodeSpans.contains("<title>"), outsideCodeSpans);
  }

  private static ReviewResult emptyRound(ReviewState state) {
    return new ReviewResult(
        List.of(), 0, 0, 0, 0, null, state, true, "summary", List.of(), List.of(), 0);
  }

  private static void assertEqualsIgnoreCase(String expected, String actual) {
    assertTrue(
        expected.equalsIgnoreCase(actual), () -> "expected " + expected + " but was " + actual);
  }

  @Test
  void thePriorHeadIsReadOnlyFromTheLinesTheSummaryOpensWith() {
    var head = AgentNextSteps.headMarker(SHA);
    var opening = PrSummaryGenerator.SUMMARY_MARKER + "\n<!-- thrillhousebot:pr-text=00ff -->\n";

    assertEquals(SHA, AgentNextSteps.parsePriorHead(opening + "  " + head + "  \r\n## Summary"));
    // A summary posted without the line can quote one: in a code span, in a block of code.
    assertEquals(
        null, AgentNextSteps.parsePriorHead(opening + "## Summary\n- a gap naming `" + head + "`"));
    assertEquals(
        null, AgentNextSteps.parsePriorHead(opening + "## Summary\n```\n" + head + "\n```"));
    assertEquals(null, AgentNextSteps.parsePriorHead(opening + "\n" + head));
    assertEquals(null, AgentNextSteps.parsePriorHead(opening + head + " trailing text"));
  }

  @Test
  void theRibbonEndQuotedInAFencedBlockIsNotWhereTheSectionGoes() {
    var heading = PrSummaryGenerator.SUMMARY_HEADING + "\n\n";
    var quoted = "```mermaid\nsequenceDiagram\n" + SummaryRibbon.END + "\n\n  A->>B: call\n```\n";

    // No ribbon: the section goes under the heading, not into the block.
    assertEquals(
        heading + "block\n\noverview\n" + quoted,
        AgentNextSteps.embedAfterHeading(heading + "overview\n" + quoted, "block"));
    // A ribbon: the section goes under it, whatever a block further down quotes.
    var ribbon = "**Comment**\n\n" + SummaryRibbon.END + "\n\n";
    assertEquals(
        heading + ribbon + "block\n\noverview\n" + quoted,
        AgentNextSteps.embedAfterHeading(heading + ribbon + "overview\n" + quoted, "block"));
    // The marker ends the ribbon only with an empty line under it, as the ribbon writes it.
    assertEquals(
        heading + "block\n\n" + SummaryRibbon.END + "\nx\n\ny",
        AgentNextSteps.embedAfterHeading(heading + SummaryRibbon.END + "\nx\n\ny", "block"));
    assertEquals(
        heading + "block\n\n" + SummaryRibbon.END + "\n",
        AgentNextSteps.embedAfterHeading(heading + SummaryRibbon.END + "\n", "block"));
    assertEquals(
        heading + SummaryRibbon.END + "\n\nblock\n\n",
        AgentNextSteps.embedAfterHeading(heading + SummaryRibbon.END + "\n\n", "block"));
  }
}
