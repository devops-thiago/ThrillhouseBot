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

import static dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage.ENGLISH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class FindingBasisTest {

  private static final String CI =
      """
      Checks on this commit that had completed without passing when this review started: 1

      ### test (conclusion: failure)
      Title: test
      Annotations (1 of 1):
      - .github:41 [failure] Process completed with exit code 1.
      """;

  private static final PathScopedInstructions RULES =
      new PathScopedInstructions(
          List.of(
              new PathScopedInstructions.AppliedScope(
                  "src/**", "Check nulls.", List.of("src/A.java")),
              new PathScopedInstructions.AppliedScope("docs/**", "No jargon.", List.of("docs/a"))),
          ".thrillhousebot.yml");

  private final FindingBasis basis = new FindingBasis();

  private static Finding finding(String description) {
    return new Finding(RiskLevel.LOW, "src/A.java", 10, "Title", description, null, null);
  }

  private static ReviewResponse.Finding raised() {
    return ReviewResponse.Finding.builder()
        .risk("low")
        .confidence("high")
        .file("src/A.java")
        .line(10)
        .title("Title")
        .description("desc")
        .build();
  }

  private String render(FindingBasis from, Finding finding) {
    return from.render(finding, RULES, CiFailureCitations.parse(CI));
  }

  private static String ruleLineFrom(String glob, String source) {
    var rules =
        new PathScopedInstructions(
            List.of(new PathScopedInstructions.AppliedScope(glob, null, List.of("src/A.java"))),
            source);
    return new FindingBasis()
        .render(finding("desc"), rules, CiFailureCitations.NONE)
        .lines()
        .filter(line -> line.startsWith("- Rule: "))
        .findFirst()
        .orElseThrow();
  }

  // #1665: a rule's glob and the rules source are names the bot did not write.
  @Test
  void theRuleLinePostsAGlobAndASourceHoldingAPipeAsCodeElements() {
    var line = ruleLineFrom("src/{a|b}/**", ".github/rules|x.yml");

    assertEquals(
        "- Rule: the maintainers' rules scoped to "
            + MarkdownSafe.codeSpan("src/{a|b}/**")
            + " cover this file (from "
            + MarkdownSafe.codeSpan(".github/rules|x.yml")
            + ")",
        line);
    assertFalse(line.contains("a|b") || line.contains("rules|x"), line);
  }

  @Test
  void theRuleLinePostsNoInvisibleCharacterOfAGlobOrASource() {
    assertEquals(
        "- Rule: the maintainers' rules scoped to `src/**` cover this file (from `.rules.yml`)",
        ruleLineFrom("src/\u200B**", ".rules\u200B.yml"));
  }

  @Test
  void namesTheRuleTheCheckTheVerdictAndTheLearning() {
    basis.recordOutcome(raised(), "kept by the second pass");
    basis.shapedByLearning(raised(), 7);

    assertEquals(
        """
        **Basis**
        - Rule: the maintainers' rules scoped to `src/**` cover this file (from `.thrillhousebot.yml`)
        - CI: cites failing check `test`
        - Verified: kept by the second pass
        - Learning: L7
        """,
        render(basis, finding("The CI check \"test (conclusion: failure)\" fails on this.")));
  }

  @Test
  void namesAFailingTestAndItsCheckWithoutTheNamesBackticks() {
    var section =
        """
        Checks on this commit that had completed without passing when this review started: 1

        ### test (conclusion: failure)
        Failing tests named in the job log:
        - \u2716 returns exactly `slots` applications when enough are eligible (1.549323ms)
        """;

    var rendered =
        basis.render(
            finding(
                "The in-diff test 'returns exactly `slots` applications when enough are eligible'"
                    + " asserts this and fails on this commit."),
            PathScopedInstructions.NONE,
            CiFailureCitations.parse(section));

    assertEquals(
        """
        **Basis**
        - CI: cites failing test `returns exactly slots applications when enough are eligible` \
        of check `test`
        """,
        rendered);
  }

  private static String ruleLine(String glob, String instructions) {
    var rules =
        new PathScopedInstructions(
            List.of(
                new PathScopedInstructions.AppliedScope(glob, instructions, List.of("src/A.java"))),
            ".github/thrillhousebot.yml");
    return new FindingBasis().render(finding("desc"), rules, CiFailureCitations.NONE);
  }

  // #1435: the Rule line names the file and the heading the scope's rules stand under.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "'## Money handling\nUse integer cents.' | Money handling",
        "'\n\n# Money handling\nUse integer cents.' | Money handling",
        "'###### Money handling ######\nUse integer cents.' | Money handling",
        "'   ## Money   handling  \nUse integer cents.' | Money handling",
        "'## Money handling' | Money handling",
        "'## C#' | C#",
        "'## Money handling\r\nUse integer cents.' | Money handling"
      })
  void namesTheHeadingAScopesRulesOpenWith(String instructions, String heading) {
    assertEquals(
        """
        **Basis**
        - Rule: the maintainers' rules scoped to `src/**` (heading `%s`) cover this file (from \
        `.github/thrillhousebot.yml`)
        """
            .formatted(heading),
        ruleLine("src/**", instructions));
  }

  // The other direction: text that is not a heading opening the rules is never shown as one.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Use integer cents.",
        "Use integer cents.\n## Money handling\nMore.",
        "#hashtag is not a heading",
        "####### seven marks are not a heading",
        "##",
        "## ",
        "## ``",
        "## #",
        "\t## after a tab",
        "    ## an indented code block",
        "```\n## inside a fence\n```"
      })
  void namesNoHeadingWhenTheRulesDoNotOpenWithOne(String instructions) {
    assertEquals(
        """
        **Basis**
        - Rule: the maintainers' rules scoped to `src/**` cover this file (from \
        `.github/thrillhousebot.yml`)
        """,
        ruleLine("src/**", instructions));
  }

  // The heading is shown as plain words: its Markdown is taken off, and one that is nothing but
  // Markdown is no heading.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "## **Money** _handling_ | Money handling",
        "## [Money](https://example.test/a_b) rules | Money rules",
        "## snake_case_name and 2*3 | snake_case_name and 2*3",
        "## `Money` handling | Money handling",
        "## ` ` | ''",
        "## *** | ''",
        "## [](https://example.test) | ''",
        "## __ | ''"
      })
  void showsAHeadingAsPlainWordsOrNotAtAll(String instructions, String heading) {
    var line = ruleLine("src/**", instructions);

    assertEquals(
        heading.isEmpty()
            ? "`src/**` cover this file"
            : "`src/**` (heading `" + heading + "`) cover this file",
        line.substring(line.indexOf("`src"), line.indexOf(" (from")));
  }

  // Rules are up to 4,000 characters of maintainer text, read for every finding a scope covers.
  // Only the start of a heading line is read: whatever follows its first 320 characters, however
  // long or however built, changes nothing. (A bound on what is read, not on a clock.)
  @ParameterizedTest
  @ValueSource(ints = {0, 1, 500, 3_600})
  void nothingPastTheStartOfAHeadingLineIsRead(int tail) {
    var start = "# Money " + "word ".repeat(62) + "end";
    assertEquals(321, start.length());

    var plain = ruleLine("src/**", start);

    assertEquals(plain, ruleLine("src/**", start + "*".repeat(tail) + "b"));
    assertEquals(plain, ruleLine("src/**", start + "_".repeat(tail) + "[x](y"));
    assertEquals(plain, ruleLine("src/**", start + " ".repeat(tail) + "#".repeat(tail)));
    assertTrue(plain.contains("(heading `Money word word"), plain);
  }

  // The cut is made between characters, never inside one.
  @Test
  void theCutNeverSplitsACharacter() {
    var line = ruleLine("src/**", "# " + "[a](u)".repeat(52) + "xxxxx" + "😀 tail");
    var heading = line.substring(line.indexOf("(heading `"), line.indexOf("`) cover"));

    assertEquals(
        heading, new String(heading.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
    assertTrue(heading.startsWith("(heading `" + "a".repeat(52) + "xxxxx"), heading);
  }

  // A link or an emphasis the cut falls inside is shown as the words read so far.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "# [Rules](https://example.com/%s) | Rules",
        "# Money [rules that %s | Money rules that",
        "# Money **rules %s | Money rules"
      })
  void syntaxLeftUnfinishedByTheCutIsShownAsItsWords(String shape, String opening) {
    var line = ruleLine("src/**", shape.formatted("a".repeat(330)));
    var heading = line.substring(line.indexOf("(heading `") + 10, line.indexOf("`) cover"));

    assertTrue(heading.startsWith(opening), heading);
    assertFalse(heading.contains("["), heading);
    assertFalse(heading.contains("]("), heading);
    assertFalse(heading.contains("*"), heading);
  }

  // The same link written whole and short is a heading's text as before.
  @Test
  void anUnfinishedLinkInAShortHeadingIsLeftAsWritten() {
    assertTrue(ruleLine("src/**", "# Array [0").contains("(heading `Array [0`)"));
  }

  // Characters that take room or none without showing, beyond the format category.
  @Test
  void aHeadingCarriesNoOtherInvisibleCharacters() {
    var line = ruleLine("src/**", "## Mo\u034Fney\u2028 ha\u2029nd\u3164li\u115Fng\u1160 rules");

    assertTrue(line.contains("(heading `Money handling rules`)"), line);
  }

  // A heading is read once per scope, and the same for a caller that records nothing.
  @Test
  void aScopesHeadingIsTheSameOnEveryFindingItCovers() {
    var rules =
        new PathScopedInstructions(
            List.of(
                new PathScopedInstructions.AppliedScope(
                    "src/**", "## Money handling\nUse cents.", List.of("src/A.java"))),
            ".github/thrillhousebot.yml");
    var fresh = new FindingBasis();

    var first = fresh.render(finding("one"), rules, CiFailureCitations.NONE);

    assertTrue(first.contains("(heading `Money handling`)"), first);
    assertEquals(first, fresh.render(finding("two"), rules, CiFailureCitations.NONE));
    assertEquals(
        first, FindingBasis.DISCARD.render(finding("three"), rules, CiFailureCitations.NONE));
  }

  // Characters that reorder or hide text without showing are taken out of the heading.
  @Test
  void aHeadingCarriesNoInvisibleFormatCharacters() {
    var line = ruleLine("src/**", "## Money \u202Egnildnah\u202C \u2066x\u2069\u200B\u200F rules");

    assertTrue(line.contains("(heading `Money gnildnah x rules`)"), line);
  }

  @Test
  void aNullRuleTextHasNoHeading() {
    assertFalse(ruleLine("src/**", null).contains("heading"), "no heading");
  }

  // The heading is maintainer text: it is posted on one line, neutralised and cut.
  @Test
  void postsTheHeadingAsInertTextOfBoundedLength() {
    var line = ruleLine("src/**", "## Ping @octocat `now` <b>x</b> " + "y".repeat(300) + " end");

    assertEquals(
        """
        **Basis**
        - Rule: the maintainers' rules scoped to `src/**` (heading `Ping @octocat now <b>x</b> %s…`) \
        cover this file (from `.github/thrillhousebot.yml`)
        """
            .formatted("y".repeat(80 - "Ping @octocat now <b>x</b> ".length())),
        line);
  }

  @Test
  void aHeadingWithAPipeIsACodeElement() {
    assertTrue(
        ruleLine("src/**", "# Left | right").contains("(heading <code>Left &#124; right</code>)"));
  }

  @Test
  void aHeadingAtTheLengthLimitIsShownWhole() {
    var heading = "h".repeat(80);

    assertTrue(ruleLine("src/**", "# " + heading).contains("(heading `" + heading + "`)"));
    assertTrue(ruleLine("src/**", "# " + heading + "h").contains("(heading `" + heading + "…`)"));
  }

  @Test
  void eachScopeCoveringTheFileNamesItsOwnHeading() {
    var rules =
        new PathScopedInstructions(
            List.of(
                new PathScopedInstructions.AppliedScope(
                    "src/**", "## Nulls\nCheck nulls.", List.of("src/A.java")),
                new PathScopedInstructions.AppliedScope(
                    "**/*.java", "No heading here.", List.of("src/A.java")),
                new PathScopedInstructions.AppliedScope(
                    "docs/**", "## Docs\nNo jargon.", List.of("docs/a"))),
            ".thrillhousebot.yml");

    assertEquals(
        """
        **Basis**
        - Rule: the maintainers' rules scoped to `src/**` (heading `Nulls`), `**/*.java` cover \
        this file (from `.thrillhousebot.yml`)
        """,
        new FindingBasis().render(finding("desc"), rules, CiFailureCitations.NONE));
  }

  // #1435: the CI line carries where the cited check annotated the finding's file.
  @Test
  void namesWhereTheCitedCheckAnnotatedTheFindingsFile() {
    var section =
        """
        Checks on this commit that had completed without passing when this review started: 2

        ### test (conclusion: failure)
        Title: test
        Annotations (6 of 9):
        - src/A.java:67 [failure] WaitlistServiceTest: expected: <2> but was: <3>
        - src/A.java:67 [failure] the same line again
        - src/A.java [warning] a note on the whole file
        - src/A.javascript:3 [failure] another file whose path only starts the same
        - src/Other.java:5 [failure] another file
        - .github:41 [failure] Process completed with exit code 1.
        Failing tests named in the job log:
        - src/A.java:99 is a test line, not an annotation

        ### lint (conclusion: failure)
        Annotations (1 of 1):
        - src/A.java:12 [failure] a check the finding does not cite
        """;

    assertEquals(
        """
        **Basis**
        - CI: cites failing check `test`; annotated at `src/A.java:67`, `src/A.java`
        """,
        basis.render(
            finding("The CI check \"test (conclusion: failure)\" fails on this."),
            PathScopedInstructions.NONE,
            CiFailureCitations.parse(section)));
  }

  @Test
  void namesAtMostThreeAnnotationLocations() {
    var section =
        """
        ### test (conclusion: failure)
        Annotations (4 of 4):
        - src/A.java:1 [failure] one
        - src/A.java:2 [failure] two
        - src/A.java:3 [failure] three
        - src/A.java:4 [failure] four
        """;

    assertEquals(
        """
        **Basis**
        - CI: cites failing check `test`; annotated at `src/A.java:1`, `src/A.java:2`, \
        `src/A.java:3`
        """,
        basis.render(
            finding("The CI check \"test (conclusion: failure)\" fails on this."),
            PathScopedInstructions.NONE,
            CiFailureCitations.parse(section)));
  }

  @Test
  void readsAnAnnotationLocationOnlyAsAPathAndALineNumber() {
    var section =
        """
        ### test (conclusion: failure)
        Annotations (3 of 3):
        - src/A.java:x [failure] a colon that opens no line number
        - src/A.java:
        - src/A.java:8
        """;

    assertEquals(
        "**Basis**\n- CI: cites failing check `test`; annotated at `src/A.java:8`\n",
        basis.render(
            finding("The CI check \"test (conclusion: failure)\" fails on this."),
            PathScopedInstructions.NONE,
            CiFailureCitations.parse(section)));
  }

  @Test
  void aCheckNamedOnlyHasNoAnnotationLocation() {
    var section =
        """
        Also failing, not detailed:
        - build
        Annotations (1 of 1):
        - src/A.java:5 [failure] a list no detailed check opens
        """;

    assertEquals(
        "**Basis**\n- CI: cites failing check `build`\n",
        basis.render(
            finding("The CI check \"build\" fails on this."),
            PathScopedInstructions.NONE,
            CiFailureCitations.parse(section)));
  }

  @Test
  void aFindingWithNoFileGetsNoAnnotationLocation() {
    var section =
        """
        ### test (conclusion: failure)
        Annotations (1 of 1):
        - src/A.java:1 [failure] one
        """;

    for (var file : new String[] {null, " "}) {
      var nowhere =
          new Finding(
              RiskLevel.LOW,
              file,
              10,
              "Title",
              "The CI check \"test (conclusion: failure)\" fails on this.",
              null,
              null);

      assertEquals(
          "**Basis**\n- CI: cites failing check `test`\n",
          basis.render(nowhere, PathScopedInstructions.NONE, CiFailureCitations.parse(section)));
    }
  }

  @Test
  void aFindingWithoutADescriptionStillCarriesItsVerdict() {
    basis.recordOutcome(raised(), "kept by the second pass");

    assertEquals(
        "**Basis**\n- Verified: kept by the second pass\n",
        basis.render(finding(null), PathScopedInstructions.NONE, CiFailureCitations.NONE));
  }

  @Test
  void saysAnUnscreenedFindingWasNotScreened() {
    var rendered =
        basis.render(
            finding("desc\n\n" + FindingVerificationService.UNVERIFIED_NOTE),
            PathScopedInstructions.NONE,
            CiFailureCitations.NONE);

    assertEquals("**Basis**\n- Verified: not screened by the second pass\n", rendered);
  }

  @Test
  void isBlankWhenTheReviewEstablishedNothing() {
    assertEquals("", basis.render(finding("desc"), null, CiFailureCitations.NONE));
    assertEquals(
        "", basis.render(finding("desc"), PathScopedInstructions.NONE, CiFailureCitations.NONE));
  }

  @Test
  void theDiscardingBasisKeepsNothingAndAFindingWithNoFileIsSkipped() {
    var nowhere =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .line(1)
            .title("Title")
            .description("d")
            .build();

    FindingBasis.DISCARD.recordOutcome(raised(), "kept by the second pass");
    FindingBasis.DISCARD.shapedByLearning(raised(), 1);
    basis.recordOutcome(nowhere, "kept by the second pass");
    basis.shapedByLearning(nowhere, 1);

    for (var from : List.of(basis, FindingBasis.DISCARD)) {
      assertEquals(
          "", from.render(finding("desc"), PathScopedInstructions.NONE, CiFailureCitations.NONE));
    }
  }

  /**
   * The CI line of a finding that cites the failing check {@code checkName}, as the finding's
   * comment posts it: the block goes under the description and through the same writer.
   */
  private static String postedCiLine(String checkName) {
    var finding = finding("The check \"" + checkName + "\" fails on this commit.");
    var block =
        new FindingBasis()
            .render(
                finding,
                PathScopedInstructions.NONE,
                CiFailureCitations.parse("### " + checkName + " (conclusion: failure)\n"));
    return SecurityScan.postedDescription(
            finding.title(), SecurityScan.withBlockAppended(finding.description(), block))
        .lines()
        .filter(line -> line.startsWith("- CI: cites "))
        .findFirst()
        .orElse("");
  }

  /**
   * A cited check's name is the one a reader sees and copies: no character that shows nothing or
   * turns the text around is posted with it, as on every other surface that names a check.
   */
  @Test
  void theCiLinePostsNoInvisibleCharacterOfACitedName() {
    assertEquals("- CI: cites failing check `build`", postedCiLine("bu\u200Bild"));
    assertEquals("- CI: cites failing check `tset`", postedCiLine("\u202Etset\u202C"));
    assertEquals("- CI: cites failing check `unittests`", postedCiLine("unit\u00ADtests"));
  }

  /** A name holding a pipe is the element every surface writes for one, not escaped again. */
  @Test
  void aCitedNameHoldingAPipeIsPostedAsOnOtherSurfaces() {
    assertEquals(
        "- CI: cites failing check " + new ReviewResult.CiCheck("a|b", "", "", "").postedName(),
        postedCiLine("a|b"));
  }

  /** A cited name holds no markup once posted, and copies as the name it is. */
  @Test
  void theCiLineNamesACitedCheckInertly() {
    var cited = 0;
    for (var name : PostedNames.HOSTILE) {
      var line = postedCiLine(name);
      if (line.isEmpty()) {
        continue;
      }
      cited++;
      var posted = line.substring("- CI: cites failing check ".length());
      PostedNames.assertInert(posted);
      assertEquals(name, PostedNames.copied(posted), line);
    }
    assertTrue(cited > PostedNames.HOSTILE.size() / 2, cited + " names cited");
  }

  // The cue states only what the Basis block does not: the verifier's verdict, the cited check and
  // the scoped rules are the Basis block's lines, with the outcome and names it gives them.
  @Test
  void provenanceLeavesTheVerdictTheCheckAndTheRulesToTheBasisBlock() {
    basis.recordOutcome(raised(), "kept by the second pass");
    var linkedIssue =
        """
        Issues this pull request is linked to: #42

        ### Issue #42: Enforce limit
        - [ ] Reject negative values
        """;
    var verified =
        finding(
            "The CI check \"test (conclusion: failure)\" fails and the linked issue #42 requires"
                + " 'Reject negative values'.");

    assertEquals("Grounded in linked issue", basis.provenance(verified, linkedIssue, ENGLISH));
    assertEquals("", basis.provenance(finding("desc"), linkedIssue, ENGLISH));
  }

  /** #1653: the cue reads a Portuguese citation only in a pt-BR review. */
  @Test
  void provenanceReadsAPortugueseCitationInAPortugueseReview() {
    var linkedIssue =
        """
        Issues this pull request is linked to: #42

        ### Issue #42: Limite
        - [ ] Rejeitar valores negativos
        """;
    var cited = finding("A issue vinculada #42 exige 'Rejeitar valores negativos'.");

    assertEquals(
        "Grounded in linked issue", basis.provenance(cited, linkedIssue, ReviewLanguage.PT_BR));
    assertEquals("", basis.provenance(cited, linkedIssue, ENGLISH));
  }

  /** #1653: the cue passes the language the review context carries. */
  @Test
  void theOrchestratorsCueReadsTheLanguageOfTheContext() {
    var linkedIssue =
        """
        Issues this pull request is linked to: #42

        ### Issue #42: Limite
        - [ ] Rejeitar valores negativos
        """;
    var cited = finding("A issue vinculada #42 exige 'Rejeitar valores negativos'.");

    var portuguese = ReviewContexts.empty("pt-BR");
    var english = ReviewContexts.empty("");
    assertEquals(
        "Grounded in linked issue",
        basis.provenance(cited, linkedIssue, portuguese.reviewLanguage()));
    assertEquals("", basis.provenance(cited, linkedIssue, english.reviewLanguage()));
  }

  // #1662: the scan's own line in the description already names it as the source, so the posted
  // comment states it once; the finding is still recognised as the scan's on a later round.
  @Test
  void scanFindingStatesItsSourceOnceWithEvidenceOn() {
    var scanFinding =
        new Finding(
            RiskLevel.HIGH,
            "src/A.java",
            10,
            SecurityRule.GITHUB_TOKEN.secretTitleHead() + " (ghp_***)",
            "Leaked token.\n\n" + SecurityScan.PROVENANCE,
            null,
            null);

    var posted =
        new SuggestionFormatter()
            .formatReviewComment(scanFinding, false, 1, basis.provenance(scanFinding, "", ENGLISH));

    assertEquals(1, posted.split("deterministic security scan", -1).length - 1, posted);
    assertTrue(posted.contains(SecurityScan.PROVENANCE), posted);
    assertTrue(SecurityScan.raisedByScan(scanFinding.title(), scanFinding.description()));
    assertEquals("", basis.provenance(scanFinding, "", ENGLISH));
    assertEquals("", basis.provenance(null, "", ENGLISH));
  }

  // A mention of the issue that quotes nothing of it could not be held to it, so it is not
  // grounded in it.
  @Test
  void provenanceClaimsNoLinkedIssueItCouldNotJudge() {
    var linkedIssue =
        """
        Issues this pull request is linked to: #42

        ### Issue #42: Enforce limit
        - [ ] Reject negative values
        """;
    var mentioning = finding("The linked issue is about limits.");

    assertEquals("", basis.provenance(mentioning, linkedIssue, ENGLISH));
  }

  @Test
  void provenanceIsEmptyWhenNothingAppliesAndIgnoresUnmatchedRules() {
    var otherFile =
        new Finding(RiskLevel.LOW, "other/B.java", 10, "Title", "plain desc", null, null);

    assertEquals("", basis.provenance(otherFile, null, ENGLISH));
    assertEquals("", basis.provenance(otherFile, "", ENGLISH));
    assertEquals(
        "",
        basis.provenance(
            new Finding(RiskLevel.LOW, null, 10, "Title", "plain desc", null, null), "", ENGLISH));
  }
}
