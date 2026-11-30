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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PostedFencesTest {

  /**
   * Every hidden line a reader looks for on a line of its own. The headings read back from comments
   * posted before the markers existed are not among them: they are plain text, which prose keeps,
   * and no summary posts model prose as a block.
   */
  private static final List<String> MARKER_LINES =
      List.of(
          PrSummaryGenerator.SUMMARY_MARKER,
          ReadBackMarkers.STATUS,
          ReadBackMarkers.PREVIOUS_START,
          ReadBackMarkers.PREVIOUS_END,
          ReadBackMarkers.GAPS,
          SummaryRibbon.END,
          "<!-- thrillhousebot:ci-verdict -->",
          "<!-- /thrillhousebot:ci-verdict -->",
          "<!-- thrillhousebot:closed-this-round -->",
          DescriptionGapCarryover.prTextMarker("text"),
          AgentNextSteps.headMarker("abc1234"));

  /** Which lines of {@code text} are code, as a string of {@code c} and {@code .}. */
  private static String map(String text) {
    var lines = Arrays.asList(text.split("\n", -1));
    var code = PostedFences.inCode(lines);
    return IntStream.range(0, lines.size())
        .mapToObj(i -> code.get(i) ? "c" : ".")
        .reduce("", String::concat);
  }

  /** The marker lines of {@code posted} that a reader would take: those outside code. */
  private static List<String> markersOutsideCode(String posted) {
    var lines = Arrays.asList(posted.split("\n", -1));
    var code = PostedFences.inCode(lines);
    return IntStream.range(0, lines.size())
        .filter(i -> !code.get(i))
        .mapToObj(i -> lines.get(i).strip())
        .filter(MARKER_LINES::contains)
        .toList();
  }

  @Test
  void aBlockRunsFromItsOpeningLineToItsClosingOne() {
    assertEquals("..ccc.", map("a\n\n```\nx\n```\nb"));
    assertEquals(".cccc.", map("a\n```java\n\n<!-- x -->\n```\nb"));
    assertEquals("ccc.ccc", map("```\nx\n```\ntext\n```\ny\n```"));
    assertEquals("", map("").replace(".", ""));
    assertEquals("...", map("a\nb\nc"));
  }

  @Test
  void aBlockClosesOnlyAtARunOfItsOwnMarkerAtLeastAsLongWithNothingAfter() {
    // A shorter run, a run with text after it and a run of the other marker are content.
    assertEquals("ccccc.", map("````\n```\n```` x\n~~~~\n`````\nb"));
    assertEquals("cccc.", map("~~~\n```\n~~\n~~~~\nb"));
    // A closing run may be longer than the opening one, and blanks may follow it.
    assertEquals("ccc.", map("```\nx\n````  \nb"));
  }

  @Test
  void aBlockLeftOpenRunsToTheLastLine() {
    assertEquals(".ccc", map("a\n```\n<!-- x -->\nb"));
  }

  @Test
  void aLineOpensABlockOnlyWithThreeOfOneMarkerAndNoBacktickAfterABacktickRun() {
    assertEquals("...", map("``\nx\n``"));
    assertEquals("...", map("~~\nx\n~~"));
    // A code span that starts its line is not an opening line.
    assertEquals("...", map("```a``` text\nx\n```a``` more"));
    assertEquals("...", map("``` a `b`\nx\ny"));
    // A tilde run takes any text after it, as an info string does.
    assertEquals("ccc.", map("~~~ a `b`\nx\n~~~\ny"));
    assertEquals("...", map("a ```\nx\nb ```"));
  }

  @Test
  void aFenceIndentedUnderAListItemIsStillOne() {
    assertEquals(".ccc.", map("- item\n  ```\n  " + ReadBackMarkers.GAPS + "\n  ```\nb"));
    assertEquals(".ccc.", map("- item\n\t```\n" + ReadBackMarkers.GAPS + "\n      ```\nb"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "%s",
        "text\n%s\nmore",
        "```\n%s\n```",
        "````\n```\n%s\n```\n````",
        "~~~\n%s\n~~~",
        "```\n%s",
        "- item\n\n  ```js\n  %s\n  ```\n",
        "    %s",
        "> %s",
        "```\n```\n%s\n```",
        "text `%s` text",
        "```suggestion\n%s\n```"
      })
  void noTextTheBotPostsAsProseOrCodeLeavesAMarkerLineOutsideCode(String shape) {
    for (var marker : MARKER_LINES) {
      var text = shape.formatted(marker);
      for (var posted :
          List.of(
              MarkdownSafe.prose(text),
              MarkdownSafe.prose(MarkdownSafe.fenceIndentedCode(text)).replace("\n", "\n  "),
              MarkdownSafe.fencedBlock(text),
              MarkdownSafe.fencedBlock(text, "diff"),
              MarkdownSafe.suggestionBlock(text),
              MarkdownSafe.proseLine(text),
              "- " + MarkdownSafe.inline(text))) {
        assertEquals(List.of(), markersOutsideCode("before\n" + posted + "\nafter"), posted);
      }
    }
  }

  @Test
  void aMarkerTheBotWritesAroundPostedTextIsStillOutsideCode() {
    for (var text :
        List.of("```\nopen", "~~~\nopen", "````\n```\nx", "a\n```js\nb\n```\nc", "`x")) {
      var posted =
          ReadBackMarkers.GAPS
              + "\n"
              + MarkdownSafe.prose(text)
              + "\n"
              + ReadBackMarkers.PREVIOUS_START
              + MarkdownSafe.fencedBlock(text)
              + ReadBackMarkers.PREVIOUS_END;

      assertEquals(
          List.of(
              ReadBackMarkers.GAPS, ReadBackMarkers.PREVIOUS_START, ReadBackMarkers.PREVIOUS_END),
          markersOutsideCode(posted),
          posted);
    }
  }

  @Test
  void theSummarysDiagramIsCodeAndTheSectionsAroundItAreNot() {
    var diagram =
        "sequenceDiagram\n  A->>B: call\n"
            + String.join("\n", MARKER_LINES)
            + "\n"
            + PrSummaryGenerator.GAPS_HEADING
            + "\n"
            + PrSummaryGenerator.SUMMARY_HEADING;
    var aiSummary =
        new ReviewResponse.Summary(
            0,
            0,
            0,
            0,
            0,
            "ok",
            "Adds retries.",
            List.of("The description says retries are capped, but the loop has no limit."),
            List.of(),
            List.of(),
            diagram);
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
            "",
            List.of(),
            List.of(new ReviewResult.CiCheck("build", "check-run", "pending", null)),
            0,
            false);

    var summary = new PrSummaryGenerator(true).generate(1, 5, 0, List.of(), aiSummary, held);

    assertTrue(summary.contains("```mermaid\n" + diagram + "\n```"), summary);
    assertEquals(
        List.of(
            "<!-- thrillhousebot:ci-verdict -->",
            "<!-- /thrillhousebot:ci-verdict -->",
            SummaryRibbon.END,
            ReadBackMarkers.GAPS),
        markersOutsideCode(summary),
        summary);
    // The headings of earlier versions are found once each too, where the bot wrote them.
    var lines = Arrays.asList(summary.split("\n", -1));
    var code = PostedFences.inCode(lines);
    for (var heading :
        List.of(PrSummaryGenerator.GAPS_HEADING, PrSummaryGenerator.SUMMARY_HEADING)) {
      assertEquals(
          1,
          IntStream.range(0, lines.size())
              .filter(i -> !code.get(i) && lines.get(i).equals(heading))
              .count(),
          summary);
      assertEquals(2, lines.stream().filter(heading::equals).count(), summary);
    }
  }
}
