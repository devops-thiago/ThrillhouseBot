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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.JsonMappers;
import dev.thiagogonzaga.thrillhousebot.github.CommentVisibilityService;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponseParser;
import dev.thiagogonzaga.thrillhousebot.webhook.WebhookPayload;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Text the bot did not write comes in with its runs of combining marks cut, so that no pattern with
 * a word boundary, wherever it is, reads a long one.
 */
class UntrustedTextBoundTest {

  private static final ObjectMapper MAPPER = TestMappers.strict();

  /** A run a word boundary would step back over: longer than is kept, written as JSON escapes. */
  private static final String ESCAPED_RUN = "a" + "\\u0301".repeat(200) + " end";

  private static final String RUN = "a" + "́".repeat(200) + " end";

  private static final String CUT = "a" + "́".repeat(CombiningMarks.MAX_RUN) + " end";

  /** The fields of a model's answer that are compared with the diff or committed as code. */
  private static final Set<String> AS_WRITTEN =
      Set.of("Finding.file", "Finding.suggestionOld", "Finding.suggestionNew", "FileSummary.path");

  /** A review answer with the run in every string a model writes freely. */
  private static final String ANSWER =
      """
      {"findings":[{"risk":"high","confidence":"high","file":"F %1$s","line":3,"title":"T %1$s",
        "description":"D %1$s","suggestion_old":"O %1$s","suggestion_new":"N %1$s"}],
       "previous_findings_status":[{"id":1,"status":"resolved","note":"S %1$s","key":"abcd1234"}],
       "summary":{"total_findings":1,"critical":0,"high":1,"medium":0,"low":0,
        "overall_assessment":"A %1$s","pr_purpose":"P %1$s","description_gaps":["G %1$s"],
        "suggested_labels":["L %1$s"],"file_summaries":[{"path":"X %1$s","summary":"Y %1$s"}],
        "walkthrough_diagram":"W %1$s","addressed_gaps":["Z %1$s"]},
       "linked_issue_criteria":[{"criterion":"C %1$s","status":"met","evidence":"E %1$s"}]}
      """
          .formatted(ESCAPED_RUN);

  private static int longestRun(String text) {
    int longest = 0;
    int run = 0;
    for (int i = 0; i < text.length(); i++) {
      run = Character.getType(text.charAt(i)) == Character.NON_SPACING_MARK ? run + 1 : 0;
      longest = Math.max(longest, run);
    }
    return longest;
  }

  /** Every string under {@code value}, as {@code Record.component=text}. */
  private static void strings(Object value, String name, List<String[]> found) throws Exception {
    if (value instanceof String text) {
      found.add(new String[] {name, text});
    } else if (value instanceof Collection<?> items) {
      for (var item : items) {
        strings(item, name, found);
      }
    } else if (value != null && value.getClass().isRecord()) {
      for (var component : value.getClass().getRecordComponents()) {
        strings(
            component.getAccessor().invoke(value),
            value.getClass().getSimpleName() + "." + component.getName(),
            found);
      }
    }
  }

  /** The string fields of {@code response} that still hold a run longer than is kept. */
  private static Set<String> fieldsWithALongRun(ReviewResponse response) throws Exception {
    var found = new ArrayList<String[]>();
    strings(response, "ReviewResponse", found);
    var seen = new TreeSet<String>();
    var holding = new TreeSet<String>();
    for (var field : found) {
      seen.add(field[0]);
      if (longestRun(field[1]) > CombiningMarks.MAX_RUN) {
        holding.add(field[0]);
      }
    }
    // Every field the answer wrote was reached, so one added later is checked too.
    assertTrue(
        seen.containsAll(
            Set.of(
                "Finding.title",
                "Finding.description",
                "PreviousFindingStatus.note",
                "Summary.overallAssessment",
                "Summary.prPurpose",
                "Summary.descriptionGaps",
                "Summary.suggestedLabels",
                "Summary.walkthroughDiagram",
                "Summary.addressedGaps",
                "FileSummary.summary",
                "CriterionVerdict.criterion",
                "CriterionVerdict.note")),
        seen.toString());
    return holding;
  }

  @Test
  void aParsedAnswerKeepsALongRunOnlyInTheFieldsComparedWithTheDiff() throws Exception {
    var parser = new ReviewResponseParser(MAPPER);

    assertEquals(AS_WRITTEN, fieldsWithALongRun(parser.parse(ANSWER)));
    var summary = parser.parseSummary(ANSWER).summary();
    assertEquals("P " + CUT, summary.prPurpose());
    assertEquals(List.of("G " + CUT), summary.descriptionGaps());
  }

  @Test
  void anAnswerStoredByAnEarlierRoundIsCutWhenItIsReadBack() throws Exception {
    var stored = MAPPER.readValue(ANSWER, ReviewResponse.class);

    assertEquals(AS_WRITTEN, fieldsWithALongRun(stored));
    var finding = stored.findings().get(0);
    assertEquals("T " + CUT, finding.title());
    assertEquals("D " + CUT, finding.description());
    assertEquals("F " + RUN, finding.file());
    assertEquals("O " + RUN, finding.suggestionOld());
    assertEquals("N " + RUN, finding.suggestionNew());
    assertEquals("X " + RUN, stored.summary().fileSummaries().get(0).path());
  }

  @Test
  void textWithNoLongRunAndAbsentTextAreKeptAsTheyAre() {
    var stacked = "e" + "́".repeat(CombiningMarks.MAX_RUN) + " and x́ý";
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("a.java")
            .line(1)
            .title(stacked)
            .description(stacked)
            .suggestionOld(stacked)
            .suggestionNew(stacked)
            .build();
    assertEquals(stacked, finding.title());
    assertEquals(stacked, finding.description());

    var empty = ReviewResponse.Finding.builder().risk("high").line(1).build();
    assertNull(empty.title());
    assertNull(empty.description());
    assertNull(new ReviewResponse.PreviousFindingStatus(1, "resolved", null).note());
    assertNull(new ReviewResponse.FileSummary("a.java", null).summary());
    assertNull(new ReviewResponse.CriterionVerdict(null, "met", null).criterion());
    var summary = ReviewResponse.Summary.builder().descriptionGaps(null).build();
    assertNull(summary.overallAssessment());
    assertNull(summary.prPurpose());
    assertNull(summary.walkthroughDiagram());
    assertNull(CombiningMarks.bounded(null));
    assertNull(new WebhookPayload.Comment(1, null, null, null, null, null, null).body());
    assertEquals(
        stacked, new WebhookPayload.Comment(1, stacked, null, null, null, null, null).body());
  }

  @Test
  void aCommentAnIssueAndAPullRequestFromAWebhookComeInCut() throws Exception {
    var comment =
        MAPPER.readValue(
            "{\"id\":7,\"body\":\"/forget 12 %1$s\",\"diff_hunk\":\"+%1$s\",\"path\":\"%1$s\"}"
                .formatted(ESCAPED_RUN),
            WebhookPayload.Comment.class);
    assertEquals("/forget 12 " + CUT, comment.body());
    // The diff and the path are GitHub's own account of the change and stay as sent.
    assertEquals("+" + RUN, comment.diffHunk());
    assertEquals(RUN, comment.path());

    var issue =
        MAPPER.readValue(
            "{\"number\":3,\"title\":\"%1$s\",\"body\":\"%1$s\"}".formatted(ESCAPED_RUN),
            WebhookPayload.Issue.class);
    assertEquals(CUT, issue.title());
    assertEquals(CUT, issue.body());
    assertNull(new WebhookPayload.Issue(3, null, null, null).body());

    var pullRequest =
        MAPPER.readValue(
            "{\"number\":3,\"title\":\"%1$s\",\"body\":\"%1$s\"}".formatted(ESCAPED_RUN),
            WebhookPayload.PullRequest.class);
    assertEquals(CUT, pullRequest.title());
    assertEquals(CUT, pullRequest.body());
  }

  @Test
  void commentsAndReviewsReadFromGitHubComeInCut() throws Exception {
    var body = "{\"id\":7,\"body\":\"%1$s\",\"path\":\"%1$s\"}".formatted(ESCAPED_RUN);
    var lenient = JsonMappers.create();

    assertEquals(CUT, lenient.readValue(body, GitHubCommentClient.IssueComment.class).body());
    var inline = lenient.readValue(body, GitHubReviewClient.PullRequestComment.class);
    assertEquals(CUT, inline.body());
    assertEquals(RUN, inline.path());
    assertEquals(CUT, lenient.readValue(body, GitHubReviewClient.ReviewResponse.class).body());
    var details =
        lenient.readValue(
            "{\"title\":\"%1$s\",\"body\":\"%1$s\"}".formatted(ESCAPED_RUN),
            GitHubPullRequestClient.PullRequestDetails.class);
    assertEquals(CUT, details.title());
    assertEquals(CUT, details.body());
    assertNull(
        GitHubPullRequestClient.PullRequestDetails.builder().title(null).body(null).build().body());
    assertNull(IssueComments.of(null, null).body());
    assertNull(
        GitHubReviewClient.PullRequestComment.builder(1).path("a").body(null).build().body());
    assertNull(
        GitHubReviewClient.ReviewResponse.builder(1).body(null).state("COMMENTED").build().body());
  }

  /** Thirty marks, the longest run kept, {@code times} over with {@code between} after each. */
  private static String runsJoinedBy(String between, int times) {
    return ("\u0301".repeat(CombiningMarks.MAX_RUN) + between).repeat(times);
  }

  @Test
  void aLearningIsScreenedForCredentialsOnTextWithItsRunsCut() {
    assertTrue(LearningText.containsCredential("src/a" + "\u0301".repeat(50) + " ghp_abcd1234"));

    assertEquals("src/" + CUT, LearningText.screened("src/" + RUN));
    assertEquals(CombiningMarks.MAX_RUN, longestRun(LearningText.screened(RUN.repeat(40))));
  }

  @Test
  void reviewedCodeIsReadForStatedConcurrencyWithItsRunsCut() {
    var stated = " // a" + "\u0301".repeat(50) + " is called concurrently by every handler.";
    var note = RebuttalContradiction.heldPremiseNote("it is serial", stated, "a.go");

    assertNotNull(note);
    assertEquals(CombiningMarks.MAX_RUN, longestRun(note));
  }

  /**
   * Text comes in cut, and taking characters out from between two runs joins them. Whatever takes
   * text out hands on a result that is cut again.
   */
  @Test
  void takingTextOutFromBetweenTwoRunsDoesNotLeaveALongerOne() {
    for (var removed : List.of("`", "*", "**", "`*`")) {
      var sentence = "It adds a new " + runsJoinedBy(removed, 40) + " page.";
      assertEquals(CombiningMarks.MAX_RUN, longestRun(sentence), sentence);
      assertEquals(CombiningMarks.MAX_RUN, longestRun(InventedArtifacts.plain(sentence)), removed);
    }
    assertEquals("a settings page", InventedArtifacts.plain("a `settings` **page**"));

    var noted =
        "Race a" + runsJoinedBy(FindingVerificationService.UNVERIFIED_NOTE, 40) + " in the cache.";
    assertEquals(
        CombiningMarks.MAX_RUN,
        longestRun(FindingVerificationService.withoutUnverifiedNote(noted)));
    assertEquals(
        "Race in the cache.",
        FindingVerificationService.withoutUnverifiedNote(
            "Race in the cache." + FindingVerificationService.UNVERIFIED_NOTE));

    for (var label : List.of("(G1)", " (G1) ", "G1", " G1 and G2 ")) {
      var gap = "The cap a" + runsJoinedBy(label, 40) + " is missing.";
      var gaps =
          ReviewResponse.Summary.builder()
              .overallAssessment("ok")
              .prPurpose("p")
              .descriptionGaps(List.of(gap))
              .build()
              .descriptionGaps();
      assertEquals(1, gaps.size(), label);
      assertEquals(CombiningMarks.MAX_RUN, longestRun(gaps.get(0)), label + " -> " + gaps);
    }

    var diagram = "sequenceDiagram\n  A->>B: a" + runsJoinedBy("`", 40);
    var summary =
        new PrSummaryGenerator(true)
            .generate(
                1,
                5,
                0,
                List.of(),
                ReviewResponse.Summary.builder()
                    .overallAssessment("ok")
                    .prPurpose("Adds retries.")
                    .walkthroughDiagram(diagram)
                    .build(),
                ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
                    .firstReview(true)
                    .build());
    assertTrue(summary.contains("```mermaid\nsequenceDiagram"), summary);
    assertEquals(CombiningMarks.MAX_RUN, longestRun(summary));
  }

  @Test
  void aFindingAsTheReviewHoldsItHasItsProseCut() {
    var finding = new Finding(RiskLevel.HIGH, "F " + RUN, 1, "T " + RUN, "D " + RUN, RUN, RUN);

    assertEquals("T " + CUT, finding.title());
    assertEquals("D " + CUT, finding.description());
    assertEquals("F " + RUN, finding.file());
    assertEquals(RUN, finding.suggestionOld());
    assertEquals(RUN, finding.suggestionNew());
    assertNull(new Finding(RiskLevel.HIGH, "a", 1, null, null, null, null).title());
  }

  @Test
  void anIssueAndAHiddenOrShownCommentReadFromGitHubComeInCut() {
    var issue = new GitHubCommentClient.IssueDetails(3, RUN, RUN);
    assertEquals(CUT, issue.title());
    assertEquals(CUT, issue.body());

    var entry = new CommentVisibilityService.Entry("id", RUN, "bot", null, false, "");
    assertEquals(CUT, entry.body());
  }

  /**
   * A conversation comment read from GitHub comes in cut, and keeps beside it the text GitHub
   * holds, for the edit in place of the bot's own comment and for nothing else. That text is not a
   * field of the answer: a comment's JSON cannot set it.
   */
  @Test
  void aConversationCommentComesInCutAndKeepsTheTextGitHubHolds() throws Exception {
    var json =
        TestMappers.strict()
            .writeValueAsString(Map.of("id", 7, "body", RUN, "rawBody", "set by the JSON"));

    var comment = TestMappers.strict().readValue(json, GitHubCommentClient.IssueComment.class);

    assertEquals(CUT, comment.body());
    assertEquals(RUN, comment.rawBody());
    assertFalse(TestMappers.strict().writeValueAsString(comment).contains("rawBody"));
  }

  /**
   * A long chain of joined learning ids is read without one stack frame per id. The scrub runs on a
   * thread with a small stack, so the result does not depend on the stack the tests run with.
   */
  @Test
  void aLongChainOfLearningIdsIsScrubbedOnASmallStack() throws InterruptedException {
    var failures = new ArrayList<Throwable>();
    var scrubbed = new ArrayList<String>();
    var worker =
        new Thread(
            null,
            () -> {
              for (var unit : List.of("[L1] ", "[L1] and ", "[L1]/")) {
                scrubbed.add(PromptLabelScrubber.scrub("See " + unit.repeat(20_000) + "here."));
              }
            },
            "small-stack",
            256 * 1024L);
    worker.setUncaughtExceptionHandler((thread, thrown) -> failures.add(thrown));
    worker.start();
    worker.join();

    assertEquals(List.of(), failures);
    assertEquals(3, scrubbed.size());
  }

  @Test
  void theScrubberHandsOnNoRunLongerThanItWasGiven() {
    for (var removed :
        List.of(
            "(excluded by the ignore list)",
            " (excluded by the ignore list) ",
            "(withheld by the ignore list)")) {
      var text =
          "The change a"
              + ("\u0301".repeat(CombiningMarks.MAX_RUN) + removed).repeat(40)
              + " ends.";
      assertEquals(CombiningMarks.MAX_RUN, longestRun(text));

      var scrubbed = PromptLabelScrubber.scrub(text);

      assertTrue(longestRun(scrubbed) <= CombiningMarks.MAX_RUN, removed + " -> " + scrubbed);
    }
    // Text with nothing to take out is handed on as it came.
    var plain = "The change a" + "\u0301".repeat(CombiningMarks.MAX_RUN) + " ends.";
    assertEquals(plain, PromptLabelScrubber.scrub(plain));
  }
}
