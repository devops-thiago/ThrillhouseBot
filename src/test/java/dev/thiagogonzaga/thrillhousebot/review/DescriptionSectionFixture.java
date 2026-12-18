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

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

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
    return ReviewResponse.Summary.builder()
        .overallAssessment("ok")
        .prPurpose("Adds a small service.")
        .descriptionGaps(gaps)
        .fileSummaries(rows)
        .build();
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
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.COMMENT))
            .mediumCount(findings.size())
            .highestRisk(RiskLevel.MEDIUM)
            .build();
    return new PrSummaryGenerator(false)
        .generate(4, 50, 0, List.of(), new CiFailureOverview.Overview(summary, ""), round, sources);
  }

  /**
   * One round of a pull request as the bot runs it, for what the summary's gaps go through: the
   * previous comment's gaps are carried, the response is scrubbed, the round's verdicts are stored
   * with it as JSON, the summary is rendered from the stored rounds' records, and the comment is
   * scrubbed once more before it is posted.
   *
   * @param posted the summary comment as posted
   * @param stored the stored rounds of the pull request after this one, newest first
   */
  record Round(String posted, List<ReviewResponse> stored) {

    static final Round NONE = new Round("", List.of());

    /** The next round on the same head, the summary call reporting {@code gaps} of its own. */
    Round next(
        List<String> gaps,
        List<Finding> findings,
        String linkedIssues,
        String prText,
        List<ReviewResponse.CriterionVerdict> verdicts) {
      return nextOn(HEAD, gaps, findings, linkedIssues, prText, verdicts);
    }

    /** The next round, reviewing the commit {@code head}. */
    Round nextOn(
        String head,
        List<String> gaps,
        List<Finding> findings,
        String linkedIssues,
        String prText,
        List<ReviewResponse.CriterionVerdict> verdicts) {
      var carried =
          new DescriptionGapCarryover.Carry(
                  DescriptionGapCarryover.listedGaps(posted), linkedIssues, prText, true)
              .apply(summary(gaps, List.of()));
      // The two calls the orchestrator and the verdict builder make, not a copy of what they do.
      var response =
          PromptLabelScrubber.scrub(ReviewResponse.builder().summary(carried).build())
              .withLinkedIssueCriteria(LinkedIssueRecords.ofRound(verdicts, linkedIssues, head));
      var records =
          LinkedIssueRecords.standing(response.linkedIssueCriteria(), stored, linkedIssues, head);
      var sources =
          PrSummaryGenerator.DescriptionSources.builder()
              .claimText(prText + "\n" + linkedIssues)
              .previouslyNamed(
                  DescriptionGapCarryover.previousFindingReferences(
                      List.of(
                          IssueComments.of(
                              posted, new GitHubReviewClient.ReviewResponse.User(BOT_LOGIN))),
                      BotIdentity.of(BOT_LOGIN)))
              .linkedIssues(linkedIssues)
              .criterionVerdicts(verdicts)
              .records(records)
              .build();
      var rendered =
          PromptLabelScrubber.scrubMarkdown(
              render(response.summary(), findings, sources), findings);
      var rounds = new ArrayList<ReviewResponse>();
      rounds.add(readBack(response));
      rounds.addAll(stored);
      return new Round(rendered, rounds);
    }

    /** {@code response} as the next round reads it: written to JSON and parsed again. */
    private static ReviewResponse readBack(ReviewResponse response) {
      try {
        return MAPPER.readValue(MAPPER.writeValueAsString(response), ReviewResponse.class);
      } catch (JacksonException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** The commit a round reviews unless a test says otherwise. */
  static final String HEAD = "1111111aaaaaaa";

  private static final String BOT_LOGIN = "thrillhousebot[bot]";

  private static final ObjectMapper MAPPER = TestMappers.strict();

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
