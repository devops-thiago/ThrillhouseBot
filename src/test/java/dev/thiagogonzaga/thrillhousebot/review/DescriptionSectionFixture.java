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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** Renders a summary and reads back its Description vs. Implementation section, for tests. */
final class DescriptionSectionFixture {

  private static final Pattern RIBBON_COUNT = Pattern.compile("Description gaps (\\d++)");

  private DescriptionSectionFixture() {}

  /** The linked-issue section of one issue, as the bot renders it for the summary. */
  static String issue(int number, String title, String... criteria) {
    var section =
        new StringBuilder("Issues this pull request is linked to: #")
            .append(number)
            .append("\n\n### Issue #")
            .append(number)
            .append(": ")
            .append(title)
            .append("\nLinked by: a closing keyword in the PR body\n")
            .append("Acceptance criteria (from the issue):\n");
    for (var criterion : criteria) {
      section.append("- [ ] ").append(criterion).append('\n');
    }
    return section.toString();
  }

  /** A summary whose only content is its description gaps and its walkthrough rows. */
  static ReviewResponse.Summary summary(List<String> gaps, List<ReviewResponse.FileSummary> rows) {
    return new ReviewResponse.Summary(
        0, 0, 0, 0, 0, "ok", "Adds a small service.", gaps, List.of(), rows);
  }

  /** The summary comment for {@code gaps} and {@code findings}, held to {@code sources}. */
  static String render(
      List<String> gaps, List<Finding> findings, PrSummaryGenerator.DescriptionSources sources) {
    return render(summary(gaps, List.of()), findings, sources);
  }

  /** The summary comment for {@code summary} and {@code findings}, held to {@code sources}. */
  static String render(
      ReviewResponse.Summary summary,
      List<Finding> findings,
      PrSummaryGenerator.DescriptionSources sources) {
    var round =
        new ReviewResult(
            findings,
            0,
            0,
            findings.size(),
            0,
            RiskLevel.MEDIUM,
            ReviewState.COMMENT,
            false,
            "",
            List.of(),
            List.of(),
            0);
    return new PrSummaryGenerator(false).generate(4, 50, 0, List.of(), summary, round, sources);
  }

  /**
   * The summary the next round renders after {@code rendered}, on the same head and with a summary
   * call that reports no gap of its own: the bullets are read back, screened and carried.
   */
  static ReviewResponse.Summary nextRound(String rendered, String linkedIssues, String prText) {
    return new DescriptionGapCarryover.Carry(
            DescriptionGapCarryover.listedGaps(rendered), linkedIssues, prText, true)
        .apply(summary(List.of(), List.of()));
  }

  /** The section's bullets, without the list marker; empty when the section is not rendered. */
  static List<String> bullets(String rendered) {
    var start = rendered.indexOf(PrSummaryGenerator.GAPS_HEADING);
    if (start < 0) {
      return List.of();
    }
    var section = rendered.substring(start, rendered.indexOf("\n\n", start));
    return Arrays.stream(section.split("\n"))
        .filter(line -> line.startsWith("- "))
        .map(line -> line.substring(2))
        .toList();
  }

  /** The number the ribbon gives after "Description gaps"; 0 when it does not show one. */
  static int ribbonCount(String rendered) {
    var count = RIBBON_COUNT.matcher(rendered);
    return count.find() ? Integer.parseInt(count.group(1)) : 0;
  }

  /** How many of {@code bullets} hold {@code text}. */
  static long holding(List<String> bullets, String text) {
    return bullets.stream().filter(bullet -> bullet.contains(text)).count();
  }
}
