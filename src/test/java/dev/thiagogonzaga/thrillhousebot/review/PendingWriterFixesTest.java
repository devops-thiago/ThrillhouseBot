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

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * What two writers must hold for the readers on this branch: text the scrubber hands on has no run
 * of combining marks longer than is kept, and a line of model text cannot open a fenced block in
 * the summary.
 */
class PendingWriterFixesTest {

  private static final String MARKS = "\u0301".repeat(CombiningMarks.MAX_RUN);

  private static int longestRun(String text) {
    int longest = 0;
    int run = 0;
    for (int i = 0; i < text.length(); i++) {
      run = Character.getType(text.charAt(i)) == Character.NON_SPACING_MARK ? run + 1 : 0;
      longest = Math.max(longest, run);
    }
    return longest;
  }

  @Test
  void theScrubberHandsOnNoRunLongerThanItWasGiven() {
    for (var removed :
        List.of(
            "(excluded by the ignore list)",
            " (excluded by the ignore list) ",
            "(withheld by the ignore list)")) {
      var text = "The change a" + (MARKS + removed).repeat(40) + " ends.";
      assertEquals(CombiningMarks.MAX_RUN, longestRun(text));

      var scrubbed = PromptLabelScrubber.scrub(text);

      assertTrue(longestRun(scrubbed) <= CombiningMarks.MAX_RUN, removed + " -> " + scrubbed);
    }
    // Text with nothing to take out is handed on as it came.
    var plain = "The change a" + MARKS + " ends.";
    assertEquals(plain, PromptLabelScrubber.scrub(plain));
  }

  @Test
  void aRunOfTildesInInlineTextIsEscapedAsProseEscapesIt() {
    assertEquals("\\~\\~\\~ x", MarkdownSafe.inline("~~~ x"));
    assertEquals(MarkdownSafe.proseLine("a ~~~~ b"), MarkdownSafe.inline("a ~~~~ b"));
    assertEquals("a ~~struck~~ b ~ c", MarkdownSafe.inline("a ~~struck~~ b ~ c"));
  }

  @Test
  void aPurposeThatStartsWithTildesDoesNotHideTheSummarysSections() {
    var gap = "The description says retries are capped, but the loop has no limit.";
    var aiSummary =
        new ReviewResponse.Summary(0, 0, 0, 0, 0, "ok", "~~~ adds retries", List.of(gap));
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

    assertEquals(List.of(gap), DescriptionGapCarryover.listedGaps(summary), summary);
    var released =
        CiSummarySections.refresh(
            summary,
            new ReviewResult(
                List.of(),
                0,
                0,
                0,
                0,
                null,
                ReviewState.APPROVE,
                true,
                "",
                List.of(),
                List.of(),
                0,
                false),
            ReviewConfidenceTest.UNCAPPED);
    assertFalse(released.contains("cannot be approved"), released);
    assertFalse(released.contains("CI hold"), released);
  }
}
