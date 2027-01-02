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

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class NestedFindingDetailsTest {

  @Test
  void rendersRiskAndTitleInTheSummaryAndTheRestAsMarkdownUnderIt() {
    var finding =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            "src/App.java",
            42,
            "Null check </summary> @alice",
            "Possible NPE on @bob when </details> is passed.\n\n    int x = 1;",
            null,
            null);

    var rendered =
        NestedFindingDetails.renderFinding(
            finding, SuggestionFormatter.confidenceDisclaimer(Confidence.LOW));

    assertTrue(
        rendered.startsWith(
            "<details>\n<summary><strong>MEDIUM:</strong> Null check &lt;/summary> @&#8203;alice</summary>\n\n`src/App.java:42`\n\n"),
        rendered);
    assertTrue(
        rendered.contains("Possible NPE on @&#8203;bob when &lt;/details> is passed."), rendered);
    assertTrue(rendered.contains("```\nint x = 1;\n```"), rendered);
    assertTrue(rendered.contains("_(low confidence — verify before acting)_"), rendered);
    assertTrue(rendered.endsWith("\n</details>\n\n"), rendered);
    assertBalancedDetails(rendered);
  }

  @Test
  void writesThePathAsACodeSpanAndLeavesOutABlankDescriptionAndEmptyNotes() {
    var finding =
        new Finding(
            RiskLevel.HIGH,
            Confidence.HIGH,
            "src/</summary>.java",
            7,
            "Bad path",
            "   ",
            null,
            null);

    var rendered = NestedFindingDetails.renderFinding(finding, "");

    assertEquals(
        "<details>\n<summary><strong>HIGH:</strong> Bad path</summary>\n\n`src/</summary>.java:7`\n\n</details>\n\n",
        rendered);
    assertBalancedDetails(rendered);
  }

  /** GitHub shows markdown in the summary as written, so the title gets no backslash escapes. */
  @Test
  void theTitleIsWrittenAsHtmlText() {
    var rendered = NestedFindingDetails.renderFinding(finding("src/A.java", "a | b ~~~ `c`"), "");

    assertTrue(
        rendered.startsWith(
            "<details>\n<summary><strong>LOW:</strong> a | b ~~~ &#96;c&#96;</summary>\n\n"),
        rendered);
  }

  /** The location is the one a flat bullet shows, whatever the path holds and without a path. */
  @Test
  void theLocationIsTheOneAFlatBulletShows() {
    for (var path : Arrays.asList("src/A.java", "a|@cli.java", "src/\u202Egpj.java", null)) {
      var rendered = NestedFindingDetails.renderFinding(finding(path, "Note"), "");

      assertTrue(
          rendered.contains("</summary>\n\n" + ClosedFindingNames.locator(path, 1) + "\n\n"),
          rendered);
    }
  }

  private static Finding finding(String path, String title) {
    return new Finding(RiskLevel.LOW, Confidence.MEDIUM, path, 1, title, null, null, null);
  }

  @Test
  void handlesNullDescriptionAndNullNotes() {
    var finding =
        new Finding(RiskLevel.LOW, Confidence.MEDIUM, "src/A.java", 1, "Note", null, null, null);

    var rendered = NestedFindingDetails.renderFinding(finding, null);

    assertEquals(
        "<details>\n<summary><strong>LOW:</strong> Note</summary>\n\n`src/A.java:1`\n\n</details>\n\n",
        rendered);
  }

  @Test
  void capsLongDescriptionWithoutSplittingSurrogatePairAndClosesUnclosedFence() {
    var prefix = "```java\n" + "a".repeat(NestedFindingDetails.MAX_DESCRIPTION_CHARS - 10);
    // Put a surrogate pair straddling keep - 1 (MAX_DESCRIPTION_CHARS - 2) so truncation backs off.
    var longDesc = prefix + "\uD83D\uDE00" + "suffix_marker";
    var finding =
        new Finding(
            RiskLevel.MEDIUM, Confidence.LOW, "src/Big.java", 10, "Long", longDesc, null, null);

    var rendered = NestedFindingDetails.renderFinding(finding, "");

    assertTrue(rendered.contains("…"), rendered);
    assertFalse(rendered.contains("suffix_marker"), rendered);
    assertFalse(rendered.contains("\uD83D\uDE00"), rendered);
    // Unclosed code fence opened before the cap must be closed by MarkdownSafe.prose.
    assertTrue(rendered.contains("\n```"), rendered);
    assertBalancedDetails(rendered);
  }

  @Test
  void capsLongSecurityScanDescriptionWhilePreservingHiddenMarker() {
    var body =
        "AWS access key ID found in config. "
            + SecurityScan.PROVENANCE
            + "\n\n"
            + "x".repeat(NestedFindingDetails.MAX_DESCRIPTION_CHARS)
            + "\n\n<!-- thrillhousebot:scan-content=sha256:0123456789abcdef -->";
    var finding =
        new Finding(
            RiskLevel.CRITICAL,
            Confidence.HIGH,
            "config.yml",
            3,
            SecurityRule.AWS_ACCESS_KEY.secretTitleHead() + " in config.yml",
            body,
            null,
            null);

    var rendered = NestedFindingDetails.renderFinding(finding, "");

    assertTrue(rendered.contains("…"), rendered);
    assertTrue(
        rendered.contains("<!-- thrillhousebot:scan-content=sha256:0123456789abcdef -->"),
        rendered);
    assertBalancedDetails(rendered);
  }

  @Test
  void capsLongSecurityScanDescriptionWithoutMarker() {
    var withoutMarker =
        new Finding(
            RiskLevel.CRITICAL,
            Confidence.HIGH,
            "config.yml",
            3,
            SecurityRule.AWS_ACCESS_KEY.secretTitleHead() + " in config.yml",
            "AWS access key ID found in config. "
                + SecurityScan.PROVENANCE
                + "\n\n"
                + "x".repeat(NestedFindingDetails.MAX_DESCRIPTION_CHARS),
            null,
            null);
    var withoutMarkerOut = NestedFindingDetails.renderFinding(withoutMarker, "");
    assertTrue(withoutMarkerOut.contains("…"), withoutMarkerOut);
    assertBalancedDetails(withoutMarkerOut);
  }

  @Test
  void keepsTheMarkerWhenItLeavesNoRoomForTheBody() {
    var marker =
        "\n\n<!-- thrillhousebot:scan-content=sha256:"
            + "0".repeat(NestedFindingDetails.MAX_DESCRIPTION_CHARS)
            + " -->";
    var body =
        "AWS access key ID found in config. "
            + SecurityScan.PROVENANCE
            + "\n\n"
            + "x".repeat(NestedFindingDetails.MAX_DESCRIPTION_CHARS)
            + marker;
    var finding =
        new Finding(
            RiskLevel.CRITICAL,
            Confidence.HIGH,
            "config.yml",
            3,
            SecurityRule.AWS_ACCESS_KEY.secretTitleHead() + " in config.yml",
            body,
            null,
            null);

    var rendered = NestedFindingDetails.renderFinding(finding, "");

    assertTrue(rendered.contains("…"), rendered);
    // The body budget collapses to nothing once the marker is longer than the cap, so the render
    // keeps the ellipsis and the marker instead of indexing past the body.
    assertTrue(rendered.contains("thrillhousebot:scan-content=sha256:"), rendered);
    assertBalancedDetails(rendered);
  }

  @Test
  void appendAllStopsBeforeBudgetAndLeavesDetailsBalanced() {
    var first =
        new Finding(
            RiskLevel.HIGH, Confidence.LOW, "src/A.java", 1, "First", "First desc", null, null);
    var second =
        new Finding(
            RiskLevel.MEDIUM, Confidence.LOW, "src/B.java", 2, "Second", "Second desc", null, null);
    var third =
        new Finding(
            RiskLevel.LOW, Confidence.LOW, "src/C.java", 3, "Third", "Third desc", null, null);
    var sb = new StringBuilder();
    var firstBlock = NestedFindingDetails.renderFinding(first, "note");

    NestedFindingDetails.appendAll(
        sb, List.of(first, second, third), _ -> "note", firstBlock.length() + 120);

    var out = sb.toString();
    assertTrue(out.contains("First"), out);
    assertFalse(out.contains("Second"), out);
    assertTrue(
        out.contains("…and 2 more findings (omitted to fit GitHub's comment size limit)."), out);
    assertBalancedDetails(out);
  }

  @Test
  void appendAllSingularOmittedMessageWhenOneRemains() {
    var first =
        new Finding(
            RiskLevel.HIGH, Confidence.LOW, "src/A.java", 1, "First", "First desc", null, null);
    var second =
        new Finding(
            RiskLevel.MEDIUM, Confidence.LOW, "src/B.java", 2, "Second", "Second desc", null, null);
    var sb = new StringBuilder();
    var firstBlock = NestedFindingDetails.renderFinding(first, "");

    NestedFindingDetails.appendAll(sb, List.of(first, second), _ -> "", firstBlock.length() + 80);

    var out = sb.toString();
    assertTrue(
        out.contains("…and 1 more finding (omitted to fit GitHub's comment size limit)."), out);
    assertBalancedDetails(out);
  }

  @Test
  void noTrailingNoteWhenEvenTheNoteDoesNotFit() {
    var first =
        new Finding(
            RiskLevel.HIGH, Confidence.LOW, "src/A.java", 1, "First", "First desc", null, null);
    var second =
        new Finding(
            RiskLevel.MEDIUM, Confidence.LOW, "src/B.java", 2, "Second", "Second desc", null, null);
    var sb = new StringBuilder();

    NestedFindingDetails.appendAll(sb, List.of(first, second), _ -> "", 20);

    assertEquals("", sb.toString());
  }

  @Test
  void trailingCountNoteIsCountedTowardTheBudget() {
    var first =
        new Finding(
            RiskLevel.HIGH, Confidence.LOW, "src/A.java", 1, "First", "First desc", null, null);
    var second =
        new Finding(
            RiskLevel.MEDIUM, Confidence.LOW, "src/B.java", 2, "Second", "Second desc", null, null);
    var third =
        new Finding(
            RiskLevel.LOW, Confidence.LOW, "src/C.java", 3, "Third", "Third desc", null, null);
    var sb = new StringBuilder();
    var budget = NestedFindingDetails.renderFinding(first, "").length() + 20;

    NestedFindingDetails.appendAll(sb, List.of(first, second, third), _ -> "", budget);

    var out = sb.toString();
    assertTrue(out.length() <= budget, out);
    assertTrue(out.contains("…and 3 more findings"), out);
    assertBalancedDetails(out);
  }

  private static void assertBalancedDetails(String markdown) {
    assertEquals(
        count(markdown, "<details>"),
        count(markdown, "</details>"),
        "Unbalanced <details> tags in:\n" + markdown);
  }

  private static int count(String text, String needle) {
    int count = 0;
    int idx = 0;
    while ((idx = text.indexOf(needle, idx)) >= 0) {
      count++;
      idx += needle.length();
    }
    return count;
  }
}
