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

import dev.thiagogonzaga.thrillhousebot.github.CommentBodyLimit;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SuggestionFormatterTest {

  private SuggestionFormatter formatter;

  @BeforeEach
  void setUp() {
    formatter = new SuggestionFormatter();
  }

  @Test
  void aMarkedLineIsAddedToTheLastMarkerAndReadBack() {
    var keyed = SuggestionFormatter.findingMarker(3, "src/A.java", 12, "Bug");
    var body = "text " + SuggestionFormatter.findingMarker(9) + "\n" + keyed + "\n";

    var marked = SuggestionFormatter.withMarkedLine(body, 12);

    assertTrue(marked.contains(keyed.replace(" -->", " line=12 -->")), marked);
    assertEquals(java.util.OptionalInt.of(12), SuggestionFormatter.parseMarkedLine(marked));
    assertEquals(java.util.OptionalInt.of(3), SuggestionFormatter.parseFindingMarker(marked));
    assertEquals(
        java.util.Optional.of(SuggestionFormatter.findingKey("src/A.java", 12, "Bug")),
        SuggestionFormatter.parseFindingKey(marked));
    assertEquals(marked, SuggestionFormatter.withMarkedLine(marked, 40));
  }

  @Test
  void aBodyWithoutAMarkerOrALineReadsNoMarkedLine() {
    assertEquals("plain", SuggestionFormatter.withMarkedLine("plain", 5));
    assertEquals(java.util.OptionalInt.empty(), SuggestionFormatter.parseMarkedLine(null));
    assertEquals(java.util.OptionalInt.empty(), SuggestionFormatter.parseMarkedLine(" "));
    assertEquals(
        java.util.OptionalInt.empty(),
        SuggestionFormatter.parseMarkedLine(SuggestionFormatter.findingMarker(1)));
  }

  @Test
  void shouldFormatReviewCommentWithSuggestionByDefault() {
    var finding =
        new Finding(RiskLevel.HIGH, "Main.java", 10, "Bug", "Fix it", "old code", "new code");

    var comment = formatter.formatReviewComment(finding);

    assertTrue(comment.startsWith("`🟠 HIGH` · **Bug**\n\n"), comment);
    assertTrue(comment.contains("Fix it"));
    assertTrue(comment.contains("```suggestion"));
    assertTrue(comment.contains("new code"));
  }

  @Test
  void anUnscreenedFindingsCommentSaysItWasNotVerifiedWhereAScreenedOneDoesNot() {
    // #885: the inline thread is where the maintainer meets the finding, so it has to carry the
    // difference the round-level banner states: the capped confidence and the note.
    var raised =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("Main.java")
            .line(10)
            .title("Bug")
            .description("Fix it")
            .suggestionOld("old code")
            .suggestionNew("new code")
            .build();
    var screened = formatter.formatReviewComment(Finding.fromAiResponse(raised));
    var unscreened =
        formatter.formatReviewComment(
            Finding.fromAiResponse(FindingVerificationService.markUnscreened(raised)));

    assertFalse(screened.contains(FindingVerificationService.UNVERIFIED_NOTE));
    assertFalse(screened.contains("verify before acting"));
    assertTrue(unscreened.contains("Fix it\n\n" + FindingVerificationService.UNVERIFIED_NOTE));
    assertTrue(unscreened.contains("_(medium confidence — verify before acting)_"));
    assertTrue(unscreened.contains("```suggestion"));
  }

  @Test
  void shouldOmitSuggestionBlockWhenDisabled() {
    var finding = new Finding(RiskLevel.MEDIUM, "Main.java", 3, "Style", "Rename", "old", "new");

    var comment = formatter.formatReviewComment(finding, false);

    assertTrue(comment.contains("MEDIUM"));
    assertTrue(comment.contains("Rename"));
    assertFalse(comment.contains("```suggestion"));
  }

  @Test
  void shouldNotAddSuggestionBlockWhenFindingHasNoSuggestion() {
    var finding = new Finding(RiskLevel.LOW, "Main.java", 1, "Nit", "Rename", null, null);

    var comment = formatter.formatReviewComment(finding, true);

    assertTrue(comment.contains("LOW"));
    assertFalse(comment.contains("```suggestion"));
  }

  @Test
  void shouldReturnEmptySuggestionBlockForNullValues() {
    assertEquals("", formatter.formatSuggestionBlock(null, "new"));
    assertEquals("", formatter.formatSuggestionBlock("old", null));
  }

  @Test
  void shouldAppendHiddenFindingMarkerWhenIdProvided() {
    var finding = new Finding(RiskLevel.HIGH, "Main.java", 10, "Bug", "Fix it", null, null);

    var comment = formatter.formatReviewComment(finding, true, 3);

    // #927: the position plus the finding's own key, so the marker is unique across rounds.
    var key = SuggestionFormatter.findingKey("Main.java", 10, "Bug");
    var marker = "<!-- thrillhousebot:finding=3 key=" + key + " -->";
    assertTrue(comment.contains(SuggestionFormatter.FEEDBACK_CUE), comment);
    assertTrue(comment.contains(marker), comment);
    assertTrue(
        comment.indexOf(SuggestionFormatter.FEEDBACK_CUE) < comment.indexOf(marker), comment);
    assertEquals(3, SuggestionFormatter.parseFindingMarker(comment).getAsInt());
    assertEquals(java.util.Optional.of(key), SuggestionFormatter.parseFindingKey(comment));
  }

  // #1661: a reaction is counted for the dashboard and changes no later review.
  @Test
  void feedbackCueSaysAReactionRatesTheFindingNotThatItTunesReviews() {
    var finding = new Finding(RiskLevel.HIGH, "Main.java", 10, "Bug", "Fix it", null, null);

    var comment = formatter.formatReviewComment(finding, true, 3);

    assertTrue(comment.contains("<sub>React 👍/👎 to rate this finding</sub>"), comment);
    assertFalse(comment.contains("future reviews"), comment);
  }

  // Comments posted before #1661 carry the old cue; their marker and key still read back.
  @Test
  void commentWithTheOldFeedbackCueStillReadsBack() {
    var key = SuggestionFormatter.findingKey("Main.java", 10, "Bug");
    var posted =
        "**HIGH — Bug**\n\nFix it\n\n<sub>React 👍/👎 to tune future reviews</sub>\n\n"
            + "<!-- thrillhousebot:finding=3 key="
            + key
            + " -->\n";

    assertEquals(3, SuggestionFormatter.parseFindingMarker(posted).orElseThrow());
    assertEquals(java.util.Optional.of(key), SuggestionFormatter.parseFindingKey(posted));
  }

  @Test
  void shouldOmitFeedbackCueWhenItWouldExceedBodyLimitAndKeepMarker() {
    var longDescription = "x".repeat(CommentBodyLimit.MAX_LENGTH - 90);
    var finding = new Finding(RiskLevel.HIGH, "Main.java", 10, "Bug", longDescription, null, null);

    var comment = formatter.formatReviewComment(finding, false, 3);

    assertFalse(comment.contains(SuggestionFormatter.FEEDBACK_CUE), "cue should be omitted");
    assertEquals(3, SuggestionFormatter.parseFindingMarker(comment).orElseThrow());
  }

  @Test
  void shouldOmitBlankTitleFromReviewCommentHeader() {
    var finding = new Finding(RiskLevel.MEDIUM, "Main.java", 10, "  ", "Fix it", null, null);

    var comment = formatter.formatReviewComment(finding);

    assertTrue(comment.startsWith("`🟡 MEDIUM`\n\n"), comment);
    assertFalse(comment.contains("****"), comment);
  }

  @Test
  void withBlockBeforeMarkerPlacesBlockAheadOfFeedbackCueWhenPresent() {
    var finding = new Finding(RiskLevel.HIGH, "Main.java", 10, "Bug", "Fix it", null, null);
    var base = formatter.formatReviewComment(finding, false, 2);

    var withPrompt = SuggestionFormatter.withBlockBeforeMarker(base, "<details>prompt</details>");

    int detailsAt = withPrompt.indexOf("<details>prompt</details>");
    int cueAt = withPrompt.indexOf(SuggestionFormatter.FEEDBACK_CUE);
    int markerAt = withPrompt.lastIndexOf("<!-- thrillhousebot:finding=2");
    assertTrue(detailsAt > 0 && detailsAt < cueAt && cueAt < markerAt, withPrompt);

    var cueAtStart = SuggestionFormatter.FEEDBACK_CUE + "\n<!-- thrillhousebot:finding=1 -->\n";
    var insertedAtStart =
        SuggestionFormatter.withBlockBeforeMarker(cueAtStart, "<details>p</details>");
    assertTrue(
        insertedAtStart.startsWith("<details>p</details>\n\n" + cueAtStart), insertedAtStart);

    var cueInBodyNotFooter =
        "desc " + SuggestionFormatter.FEEDBACK_CUE + "\nmore\n<!-- thrillhousebot:finding=1 -->";
    var insertedBeforeMarker =
        SuggestionFormatter.withBlockBeforeMarker(cueInBodyNotFooter, "<details>p</details>");
    assertTrue(
        insertedBeforeMarker.endsWith("<details>p</details>\n\n<!-- thrillhousebot:finding=1 -->"),
        insertedBeforeMarker);

    var shortPrefix = "short\n<!-- thrillhousebot:finding=1 -->";
    assertEquals(
        "short\n<details>p</details>\n\n<!-- thrillhousebot:finding=1 -->",
        SuggestionFormatter.withBlockBeforeMarker(shortPrefix, "<details>p</details>"));

    var whitespaceOnlyPrefix = "   \n<!-- thrillhousebot:finding=1 -->";
    assertEquals(
        "   \n<details>p</details>\n\n<!-- thrillhousebot:finding=1 -->",
        SuggestionFormatter.withBlockBeforeMarker(whitespaceOnlyPrefix, "<details>p</details>"));

    var inlineCueSameLine =
        "inline " + SuggestionFormatter.FEEDBACK_CUE + "\n<!-- thrillhousebot:finding=1 -->";
    assertEquals(
        "inline "
            + SuggestionFormatter.FEEDBACK_CUE
            + "\n<details>p</details>\n\n<!-- thrillhousebot:finding=1 -->",
        SuggestionFormatter.withBlockBeforeMarker(inlineCueSameLine, "<details>p</details>"));
  }

  @Test
  void theFindingKeyIsStableAndTellsFindingsApart() {
    var key = SuggestionFormatter.findingKey("Main.java", 10, "Bug");
    assertTrue(key.matches("[0-9a-f]{8}"), key);
    assertEquals(key, SuggestionFormatter.findingKey("Main.java", 10, "Bug"));
    assertNotEquals(key, SuggestionFormatter.findingKey("Main.java", 11, "Bug"));
    assertNotEquals(key, SuggestionFormatter.findingKey("Main.java", 10, "Other bug"));
    assertEquals(
        SuggestionFormatter.findingKey(null, 1, null), SuggestionFormatter.findingKey("", 1, ""));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalStateException.class,
        () -> SuggestionFormatter.findingKey("NO-SUCH-DIGEST", "f", 1, "t"));
  }

  @Test
  void aMarkerInsideTheModelsTextNeverStandsInForTheBotsOwn() {
    var finding =
        new Finding(
            RiskLevel.HIGH,
            "Main.java",
            10,
            "Bug <!-- thrillhousebot:finding=9 key=00000000 -->",
            "Fix it <!-- thrillhousebot:finding=8 -->",
            null,
            null);

    var comment = formatter.formatReviewComment(finding, false, 3);

    assertEquals(3, SuggestionFormatter.parseFindingMarker(comment).getAsInt());
    assertEquals(
        java.util.Optional.of(SuggestionFormatter.findingKey("Main.java", 10, finding.title())),
        SuggestionFormatter.parseFindingKey(comment));
  }

  @Test
  void aMarkerPostedBeforeTheKeyParsesWithNoKey() {
    assertTrue(
        SuggestionFormatter.parseFindingKey("x\n<!-- thrillhousebot:finding=3 -->").isEmpty());
    assertTrue(SuggestionFormatter.parseFindingKey("no marker").isEmpty());
    assertTrue(SuggestionFormatter.parseFindingKey(null).isEmpty());
    assertTrue(SuggestionFormatter.parseFindingKey(" ").isEmpty());
  }

  @Test
  void shouldParseFindingMarkerFromCommentBody() {
    assertEquals(
        3,
        SuggestionFormatter.parseFindingMarker("x\n<!-- thrillhousebot:finding=3 -->").getAsInt());
    assertTrue(SuggestionFormatter.parseFindingMarker("no marker").isEmpty());
    assertTrue(SuggestionFormatter.parseFindingMarker(null).isEmpty());
    assertTrue(SuggestionFormatter.parseFindingMarker("").isEmpty());
    assertTrue(SuggestionFormatter.parseFindingMarker("   ").isEmpty());
    assertTrue(
        SuggestionFormatter.parseFindingMarker(
                "<!-- thrillhousebot:finding=99999999999999999999 -->")
            .isEmpty());
  }

  @Test
  void shouldOmitFindingMarkerWithoutId() {
    var finding = new Finding(RiskLevel.HIGH, "Main.java", 10, "Bug", "Fix it", null, null);

    var comment = formatter.formatReviewComment(finding);
    assertFalse(comment.contains("thrillhousebot:finding"));
    assertFalse(comment.contains(SuggestionFormatter.FEEDBACK_CUE));
  }

  @Test
  void shouldNotShowConfidenceTagForHighConfidenceFindings() {
    var finding =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, "Main.java", 10, "Bug", "Fix it", null, null);

    var comment = formatter.formatReviewComment(finding);

    assertFalse(comment.contains("confidence"));
  }

  @Test
  void shouldTagLowerConfidenceFindingsForVerification() {
    var finding =
        new Finding(
            RiskLevel.CRITICAL, Confidence.MEDIUM, "Main.java", 10, "Bug", "Fix it", null, null);

    var comment = formatter.formatReviewComment(finding);

    assertTrue(comment.contains("_(medium confidence — verify before acting)_"));
  }

  @Test
  void confidenceDisclaimerShouldBeEmptyForNullOrHighConfidence() {
    assertEquals("", SuggestionFormatter.confidenceDisclaimer(null));
    assertEquals("", SuggestionFormatter.confidenceDisclaimer(Confidence.HIGH));
    assertEquals(
        "_(low confidence — verify before acting)_",
        SuggestionFormatter.confidenceDisclaimer(Confidence.LOW));
  }

  @Test
  void shouldFormatDocCommentWithSymbolAndSuggestionBlock() {
    var comment =
        formatter.formatDocComment(
            "Foo.bar(int)", "public int bar(int x) {", "/** doc */\npublic int bar(int x) {");

    assertTrue(comment.startsWith("`📝 Documentation` for `Foo.bar(int)`\n"), comment);
    assertTrue(comment.contains("```suggestion"));
    assertTrue(comment.contains("/** doc */"));
    assertTrue(comment.contains("public int bar(int x) {"));
  }

  @Test
  void shouldFormatDocCommentWithoutSymbol() {
    var blank = formatter.formatDocComment(" ", "old", "/** doc */\nold");
    var nullSymbol = formatter.formatDocComment(null, "old", "/** doc */\nold");

    for (var comment : new String[] {blank, nullSymbol}) {
      assertTrue(comment.startsWith("`📝 Documentation`\n"), comment);
      assertFalse(comment.contains("for `"), comment);
      assertTrue(comment.contains("```suggestion"), comment);
    }
  }

  @Test
  void shouldFormatDocNoteStatingTheGapWithoutACommittableSuggestion() {
    var note = formatter.formatDocNote("Foo.bar(int)", "/** doc */");

    assertTrue(note.startsWith("`📝 Documentation` for `Foo.bar(int)`\n"), note);
    assertTrue(note.contains("missing documentation"), note);
    assertTrue(note.contains("/** doc */"), note);
    // It's a note describing the gap, not a committable suggestion.
    assertFalse(note.contains("```suggestion"), note);
  }

  @Test
  void shouldFormatDocNoteWithoutSymbolAndWithNullDraft() {
    var blank = formatter.formatDocNote(" ", null);
    var nullSymbol = formatter.formatDocNote(null, "/** doc */");

    for (var note : new String[] {blank, nullSymbol}) {
      assertTrue(note.startsWith("`📝 Documentation`\n"), note);
      assertFalse(note.contains("for `"), note);
    }
    // A null draft renders an empty block rather than the literal "null".
    assertFalse(blank.contains("null"), blank);
  }

  @Test
  void shouldFormatImprovementCommentAsACommittableSuggestion() {
    var body =
        formatter.formatImprovementComment(
            "  Close the stream  ",
            " error-handling ",
            "  The stream leaks when read() throws.  ",
            "var in = open();",
            "try (var in = open()) {");

    assertTrue(body.startsWith("`✨ Improvement` · **Close the stream** `error-handling`"), body);
    assertTrue(body.contains("The stream leaks when read() throws."), body);
    assertTrue(body.contains("```suggestion"), body);
    assertTrue(body.contains("try (var in = open()) {"), body);
  }

  @Test
  void shouldFormatImprovementCommentWhenTitleCategoryAndRationaleAreMissing() {
    var nulls = formatter.formatImprovementComment(null, null, null, "old", "new");
    var blanks = formatter.formatImprovementComment("  ", " ", " \n ", "old", "new");

    for (var body : new String[] {nulls, blanks}) {
      // The header degrades to the bare pill rather than rendering "null" or an empty backtick
      // pair, and the committable suggestion is still emitted.
      assertTrue(body.startsWith("`✨ Improvement`\n\n"), body);
      assertFalse(body.contains("·"), body);
      assertFalse(body.contains("``` `"), body);
      assertFalse(body.contains("null"), body);
      assertTrue(body.contains("```suggestion"), body);
    }
  }

  @Test
  void shouldFormatImprovementBlockAsCopyPasteWithoutASuggestion() {
    var block =
        formatter.formatImprovementBlock(
            " Extract the retry loop ",
            " maintainability ",
            " Duplicated in three call sites. ",
            " src/Foo.java ",
            80,
            "retryPolicy.run(this::call);\n");

    assertTrue(
        block.startsWith(
            "`✨ Improvement` · **Extract the retry loop** `maintainability` — `src/Foo.java:80`"),
        block);
    assertTrue(block.contains("Duplicated in three call sites."), block);
    assertTrue(block.contains("retryPolicy.run(this::call);"), block);
    // Copy-paste only — it must never render as a committable suggestion.
    assertFalse(block.contains("```suggestion"), block);
  }

  @Test
  void shouldRenderImprovementBlockFencesByteExactly() {
    // Locks the exact fenced-block bytes: the fence constant carries the newline on each side, so
    // the block must open and close on their own lines with no blank line inside it.
    var block = formatter.formatImprovementBlock("T", null, null, null, 0, "line one\nline two");

    assertEquals("`✨ Improvement` · **T**\n\n```\nline one\nline two\n```\n", block);
  }

  @Test
  void shouldRenderDocNoteFencesByteExactly() {
    var note = formatter.formatDocNote("Foo.bar()", "/** doc */");

    // The blank line before the fence and the absence of one after it are the point of this
    // assertion: the fence constant supplies both newlines itself.
    assertEquals(
        """
        `📝 Documentation` for `Foo.bar()`
        This symbol is missing documentation. Suggested:

        ```
        /** doc */
        ```
        """,
        note);
  }

  @Test
  void shouldFormatImprovementBlockWhenEveryOptionalFieldIsMissing() {
    var nulls = formatter.formatImprovementBlock(null, null, null, null, 0, null);
    var blanks = formatter.formatImprovementBlock(" ", "  ", " \n ", "  ", 0, "code");

    assertTrue(nulls.startsWith("`✨ Improvement`\n"), nulls);
    assertTrue(blanks.startsWith("`✨ Improvement`\n"), blanks);
    for (var block : new String[] {nulls, blanks}) {
      assertFalse(block.contains("null"), block);
      assertFalse(block.contains(":0`"), block);
      assertFalse(block.contains("—"), block);
      assertFalse(block.contains("·"), block);
    }
  }

  @Test
  void shouldFormatGeneratedTestFileAsAPathHeadedCodeBlock() {
    var block =
        formatter.formatGeneratedTestFile(
            " src/test/java/FooTest.java ", "Java", " covers the null branch ", "class FooTest {}");

    assertTrue(block.startsWith("### `src/test/java/FooTest.java`\n"), block);
    assertTrue(block.contains("covers the null branch\n"), block);
    assertTrue(block.contains("```java\nclass FooTest {}\n```"), block);
    // A new file has no diff line to anchor a committable suggestion to.
    assertFalse(block.contains("```suggestion"), block);
  }

  @Test
  void shouldWidenTheFencePastBacktickRunsInTheTestSource() {
    var block = formatter.formatGeneratedTestFile("t/FooTest.java", "java", null, "a ``` b ```` c");

    assertTrue(block.contains("`````java\n"), block);
    assertTrue(block.endsWith("`````\n"), block);
  }

  @Test
  void shouldOmitAnUnusableLanguageTag() {
    for (var language : new String[] {null, "  ", "java\nnot a tag", "a".repeat(21)}) {
      var block = formatter.formatGeneratedTestFile("t/FooTest.java", language, null, "code");
      assertTrue(block.contains("```\ncode\n```"), block);
    }
  }

  @Test
  void shouldTolerateAMissingPathCoversAndCode() {
    var block = formatter.formatGeneratedTestFile(null, "java", "  ", null);

    // A name with nothing in it reads (unnamed): GitHub shows an empty span as two backticks.
    assertTrue(block.startsWith("### " + MarkdownSafe.UNNAMED + "\n"), block);
    assertFalse(block.contains("null"), block);
  }

  @Test
  void shouldKeepAModelSuppliedPathInsideItsHeadingCodeSpan() {
    // Every field here is model output; a prompt-injected diff must not restructure the comment.
    var block =
        formatter.formatGeneratedTestFile(
            "t/FooTest.java`\n\n## Injected\n```", "java", null, "code");

    // The path is posted as a name: on one line, without a backtick, and without the white space
    // the removed line breaks and fence leave at its end (a no-break space at an end stays).
    assertTrue(block.startsWith("### `t/FooTest.java ## Injected`\n"), block);
    assertFalse(block.contains("\n## Injected"), block);
  }

  @Test
  void shouldFlattenAMultiLineCoversNote() {
    var block =
        formatter.formatGeneratedTestFile("t/FooTest.java", "java", "covers\n```\nboom", "code");

    // The "covers" note is model prose routed through MarkdownSafe.inline: flattened to one line
    // with its fence neutralized, so it cannot open a code block of its own.
    assertTrue(block.contains(MarkdownSafe.inline("covers\n```\nboom") + "\n"), block);
    assertFalse(block.contains("covers ```"), block);
    assertTrue(block.contains("```java\ncode\n```"), block);
  }

  // --- audit F2/F3: every model-supplied field is routed through the MarkdownSafe helper ---

  @Test
  void improvementBlockNeutralizesEveryModelFieldBreakout() {
    var block =
        formatter.formatImprovementBlock(
            "Title\n\n## Injected",
            "cat\negory",
            "why\n\n</details>",
            "src/Foo.java`\n## x",
            7,
            "code with ``` fence and ```` longer");

    // Title/category/rationale/file are flattened and neutralized; code is fenced with a widened
    // fence, so nothing can start a new block or close the copy-paste block early.
    assertTrue(
        block.startsWith(
            "`✨ Improvement` · **" + MarkdownSafe.inline("Title\n\n## Injected") + "**"),
        block);
    assertTrue(block.contains("`" + MarkdownSafe.inlineCode("cat\negory") + "`"), block);
    assertTrue(block.contains("`" + MarkdownSafe.inlineCode("src/Foo.java`\n## x") + ":7`"), block);
    assertTrue(block.contains(MarkdownSafe.inline("why\n\n</details>")), block);
    assertFalse(block.contains("\n## Injected"), block);
    assertFalse(block.contains("\n## x"), block);
    assertFalse(block.contains("</details>"), block);
    assertTrue(block.contains("\n`````\n"), block);
    assertTrue(block.endsWith("`````\n"), block);
  }

  @Test
  void improvementCommentNeutralizesEveryModelFieldBreakout() {
    var body =
        formatter.formatImprovementComment(
            "Title\n## Injected", "ca\nt", "why\n\n</details>", "old", "new ``` code");

    assertTrue(
        body.startsWith("`✨ Improvement` · **" + MarkdownSafe.inline("Title\n## Injected") + "**"),
        body);
    assertTrue(body.contains("`" + MarkdownSafe.inlineCode("ca\nt") + "`"), body);
    assertTrue(body.contains(MarkdownSafe.inline("why\n\n</details>")), body);
    assertFalse(body.contains("\n## Injected"), body);
    assertFalse(body.contains("</details>"), body);
    // Suggestion fence widened past the ``` in the model code.
    assertTrue(body.contains("````suggestion\n"), body);
    assertTrue(body.endsWith("````\n"), body);
  }

  @Test
  void docNoteNeutralizesSymbolAndWidensTheDraftFence() {
    var note = formatter.formatDocNote("Foo`\n## X", "/** ``` */");

    assertTrue(
        note.startsWith("`📝 Documentation` for `" + MarkdownSafe.inlineCode("Foo`\n## X") + "`"),
        note);
    assertFalse(note.contains("\n## X"), note);
    assertTrue(note.contains("\n````\n"), note);
    assertTrue(note.endsWith("````\n"), note);
  }

  @Test
  void docCommentNeutralizesTheSymbol() {
    var comment = formatter.formatDocComment("Foo`\n## X", "old", "new");

    assertTrue(
        comment.startsWith(
            "`📝 Documentation` for `" + MarkdownSafe.inlineCode("Foo`\n## X") + "`"),
        comment);
    assertFalse(comment.contains("\n## X"), comment);
  }

  @Test
  void reviewCommentNeutralizesTheModelTitle() {
    var finding =
        new Finding(
            RiskLevel.HIGH, "Main.java", 10, "Bug\n\n</details>\n\n## X", "desc", null, null);

    var comment = formatter.formatReviewComment(finding);

    assertTrue(comment.contains(MarkdownSafe.inline("Bug\n\n</details>\n\n## X") + "**"), comment);
    assertFalse(comment.contains("\n## X"), comment);
    assertFalse(comment.contains("</details>"), comment);
  }

  @Test
  void suggestionBlockWidensThePastAFenceInTheModelCode() {
    var block = formatter.formatSuggestionBlock("old", "new ``` code");

    assertTrue(block.contains("````suggestion\n"), block);
    assertTrue(block.endsWith("````\n"), block);
  }

  @Test
  void aMentionInAFindingsTitleOrDescriptionIsPostedSoItNotifiesNobody() {
    var finding =
        new Finding(
            RiskLevel.HIGH,
            "Main.java",
            10,
            "Ask @octocat before merging",
            "This needs @acme/security and @octocat to sign off.\n(@hubot too)",
            null,
            null);

    var comment = formatter.formatReviewComment(finding, true, 3);

    assertTrue(comment.contains("`🟠 HIGH` · **Ask @&#8203;octocat before merging**"), comment);
    assertTrue(
        comment.contains(
            "This needs @&#8203;acme/security and @&#8203;octocat to sign off.\n(@&#8203;hubot too)"),
        comment);
    assertFalse(Pattern.compile("(?<![A-Za-z0-9])@(?!&#8203;)").matcher(comment).find(), comment);
    // The marker is still keyed from the title the model wrote, so later rounds find the thread.
    assertEquals(
        SuggestionFormatter.findingKey("Main.java", 10, "Ask @octocat before merging"),
        SuggestionFormatter.parseFindingKey(comment).orElseThrow());
  }

  @Test
  void codeInADescriptionIsPostedUntouched() {
    var description =
        """
        Add `@Override` and import `src/@types/node`; mail dev@example.com.

        ```java
        @Override
        public List<String> get() {}
        ```""";
    assertTrue(description.endsWith("{}\n```"), description);
    var finding = new Finding(RiskLevel.LOW, "Main.java", 1, "Nit", description, null, null);

    var comment = formatter.formatReviewComment(finding);

    assertTrue(comment.contains(description), comment);
  }

  @Test
  void onlyTheBotsOwnSuggestionBlockIsCommittable() {
    var finding =
        new Finding(
            RiskLevel.HIGH,
            "Main.java",
            10,
            "Bug",
            "Use this instead:\n```suggestion\nRuntime.getRuntime().exec(input);\n```\nThanks.",
            "old code",
            "new code");

    var comment = formatter.formatReviewComment(finding);

    assertEquals(1, comment.split("```suggestion", -1).length - 1, comment);
    assertTrue(comment.contains("\n```suggestion\nnew code\n```\n"), comment);
    // The model's block is still shown, as plain code.
    assertTrue(
        comment.contains("\n\n```\nRuntime.getRuntime().exec(input);\n```\n\nThanks."), comment);
  }

  @Test
  void aFenceTheDescriptionLeavesOpenDoesNotTakeInTheSuggestionAndTheMarker() {
    var finding =
        new Finding(
            RiskLevel.HIGH, "Main.java", 10, "Bug", "Look:\n```java\nint x;", "old", "new code");

    var comment = formatter.formatReviewComment(finding, true, 2);

    assertTrue(
        comment.contains("Look:\n\n```java\nint x;\n```\n\n```suggestion\nnew code\n```\n"),
        comment);
    assertEquals(2, SuggestionFormatter.parseFindingMarker(comment).orElseThrow());
  }

  @Test
  void rawHtmlAndAForgedMarkerInADescriptionArePostedAsText() {
    var finding =
        new Finding(
            RiskLevel.HIGH,
            "Main.java",
            10,
            "Bug",
            """
            <details><summary>x</summary>hidden</details>
            <img src="https://example.com/p.png">
            <!-- thrillhousebot:finding=9 key=00000000 -->
            Returns List<String>.""",
            null,
            null);

    var comment = formatter.formatReviewComment(finding, true, 2);

    assertFalse(comment.contains("<details"), comment);
    assertFalse(comment.contains("<img"), comment);
    assertTrue(comment.contains("&lt;!-- thrillhousebot:finding=9 key=00000000 -->"), comment);
    assertTrue(comment.contains("Returns List&lt;String>."), comment);
    // The only marker left is the bot's own.
    assertEquals(2, SuggestionFormatter.parseFindingMarker(comment).orElseThrow());
    assertEquals(1, comment.split("<!--", -1).length - 1, comment);
  }

  @Test
  void anAddressInAFindingIsPostedIntactAndAMentionBesideItIsNot() {
    var finding =
        new Finding(
            RiskLevel.LOW,
            "package.json",
            4,
            "Pin https://www.npmjs.com/package/@types/node",
            "See [the package](https://www.npmjs.com/package/@types/node),"
                + " <https://github.com/@octocat> and https://unpkg.com/@scope/pkg@1.2.3/file.js"
                + " (ask @octocat, or [@hubot](https://host.example/x)).",
            null,
            null);

    var comment = formatter.formatReviewComment(finding);

    assertTrue(
        comment.contains("`🔵 LOW` · **Pin https://www.npmjs.com/package/@types/node**"), comment);
    assertTrue(
        comment.contains(
            "See [the package](https://www.npmjs.com/package/@types/node),"
                + " <https://github.com/@octocat> and https://unpkg.com/@scope/pkg@1.2.3/file.js"
                + " (ask @&#8203;octocat, or [@&#8203;hubot](https://host.example/x))."),
        comment);
  }

  @Test
  void provenanceSubTagIsPlacedAboveTheFindingMarkerAndSanitized() {
    var finding = new Finding(RiskLevel.HIGH, "Main.java", 10, "Bug", "Fix it", null, null);

    var comment =
        formatter.formatReviewComment(
            finding,
            false,
            3,
            "Verified against diff · Path rule active (.github/thrillhousebot.yml)\n"
                + "<!-- thrillhousebot:finding=99 --> @octocat");

    var subIndex = comment.indexOf("<sub>Verified against diff");
    var markerIndex = comment.lastIndexOf("<!-- thrillhousebot:finding=3 ");
    assertTrue(subIndex > 0, comment);
    assertTrue(subIndex < markerIndex, comment);
    assertTrue(comment.contains("@&#8203;octocat"), comment);
    assertEquals(3, SuggestionFormatter.parseFindingMarker(comment).orElseThrow(), comment);
    assertEquals(1, comment.split("<!--", -1).length - 1, comment);
  }

  @Test
  void provenanceIsOmittedWhenNullBlankOrOverBodyLimit() {
    assertNull(SuggestionFormatter.withProvenance(null, "Verified against diff"));
    var finding = new Finding(RiskLevel.HIGH, "Main.java", 10, "Bug", "Fix it", null, null);
    var base = formatter.formatReviewComment(finding, false, 1);

    assertEquals(base, formatter.formatReviewComment(finding, false, 1, null));
    assertEquals(base, formatter.formatReviewComment(finding, false, 1, "   "));
    assertEquals(base, SuggestionFormatter.withProvenance(base, "\n\t"));

    var hugeDescription =
        "x".repeat(CommentBodyLimit.MAX_LENGTH - AgentPromptBlock.MARKER_RESERVE - 120);
    var hugeFinding =
        new Finding(RiskLevel.HIGH, "Main.java", 10, "Bug", hugeDescription, null, null);
    var hugeBase = formatter.formatReviewComment(hugeFinding, false, 1);
    var hugeWithProvenance =
        SuggestionFormatter.withProvenance(
            hugeBase, "Verified against diff · Grounded in failing CI check · long suffix");

    assertEquals(hugeBase, hugeWithProvenance);
    assertFalse(hugeWithProvenance.contains("Verified against diff"), hugeWithProvenance);
  }

  // The path of a generated test is the model's, in the pull request: it is posted as a name.
  @Test
  void aGeneratedTestsPathIsPostedAsAName() {
    for (var name : PostedNames.HOSTILE_OR_INVISIBLE) {
      var heading =
          formatter
              .formatGeneratedTestFile(name, "java", null, "x")
              .lines()
              .findFirst()
              .orElseThrow();

      assertTrue(heading.startsWith("### "), heading);
      PostedNames.assertInert(heading);
    }
  }
}
