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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * The review body's list of findings that got no inline thread (#1438): how each bullet renders,
 * where its header sends the reader, and what a later round reads back from it.
 */
class NotPostedInlineListTest {

  private static final String LOW_NOTE = SuggestionFormatter.confidenceDisclaimer(Confidence.LOW);

  private static final String LISTED_HEADER =
      """
      ThrillhouseBot noted 1 lower-confidence item(s), listed here and not posted as inline \
      threads:

      """;

  private static final String SUMMARY_HEADER =
      """
      ThrillhouseBot noted 1 lower-confidence item(s) in this round, listed under **Things to \
      double-check** in the PR summary (not posted as inline threads):

      """;

  private static final String DELTA =
      FollowUpDeltaSummary.DELTA_HEADING
          + "\n\n- **New findings this round:** 1\n- **Previous findings resolved:** 0\n"
          + "- **Previous findings still open:** 0";

  private final GitHubCommentClient commentClient = mock(GitHubCommentClient.class);

  private final GitHubReviewClient reviewClient = mock(GitHubReviewClient.class);

  private final ThrillhouseConfig config = mock(ThrillhouseConfig.class);

  private final ThrillhouseConfig.ReviewConfig reviewConfig =
      mock(ThrillhouseConfig.ReviewConfig.class);

  private final ThrillhouseConfig.GitHubConfig githubConfig =
      mock(ThrillhouseConfig.GitHubConfig.class);

  private final ReviewPublisher publisher =
      new ReviewPublisher(
          reviewClient,
          commentClient,
          mock(ReviewThreadService.class),
          mock(SuggestionFormatter.class),
          mock(FollowUpAnalyzer.class),
          mock(PrLabeler.class),
          config,
          BotIdentity.of("thrillhousebot"),
          new PendingReviewGuard(),
          new StrandedThreads(
              reviewClient, BotIdentity.of("thrillhousebot"), new WithdrawalTiming()));

  @BeforeEach
  void stubConfig() {
    when(config.review()).thenReturn(reviewConfig);
    when(config.github()).thenReturn(githubConfig);
    when(githubConfig.writeRetryBudget()).thenReturn(Duration.ofMinutes(5));
  }

  private static Finding finding(RiskLevel risk, Confidence confidence, String description) {
    return new Finding(
        risk, confidence, "src/A.java", 7, "Stub vacates the path", description, null, null);
  }

  private static Finding doubleCheck(String description) {
    return finding(RiskLevel.MEDIUM, Confidence.LOW, description);
  }

  private static ReviewResult result(
      List<Finding> findings, boolean firstReview, List<Finding> openPrevious) {
    return ReviewResult.builder(
            findings,
            new ReviewResult.Verdict(
                ReviewState.COMMENT, false, ReviewResult.CheckRunSettings.DEFAULT))
        .firstReview(firstReview)
        .summaryMarkdown("summary")
        .openPreviousFindings(openPrevious)
        .build();
  }

  /**
   * The body of the review posted for {@code findings}, none of which gets a thread, without its
   * verdict opening.
   */
  private String postedBody(boolean summaryLists, String delta, Finding... findings) {
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha")
            .result(result(List.of(findings), false, List.of()))
            .lineResolver(new DiffLineResolver(Map.of()))
            .followUpDeltaSection(delta)
            .basis(f -> "")
            .summaryListsDoubleCheck(summaryLists)
            .build());
    var review = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), review.capture());
    return withoutClearingInstruction(review.getValue().body());
  }

  /**
   * A body that lists findings with no thread says once how to clear one, in its opening or above
   * the list; these tests read the list.
   */
  private static String withoutClearingInstruction(String posted) {
    var instruction =
        """
        To clear an item that has no review thread, comment `@thrillhousebot resolved \
        <path>:<line> — <title>` on this pull request once it is fixed, or \
        `@thrillhousebot declined <path>:<line> — <title>` with the reason on the next \
        line, using the item's own path, line and title. Both need write access to the \
        repository.

        """;
    assertEquals(2, posted.split(Pattern.quote(instruction.strip()), -1).length, posted);
    return VerdictDigest.without(posted).replace(instruction, "");
  }

  private static String bullet(String risk, String note) {
    return "- **" + risk + ":** Stub vacates the path (`src/A.java:7`)" + note;
  }

  /**
   * ThrillhouseBot-test#298: the round noted one lower-confidence item while two more were open
   * from earlier rounds, so the review said "1 lower-confidence item(s) under Things to
   * double-check in the PR summary" where that section listed 3. The count is of the list under the
   * sentence, this round's items, and the sentence says so.
   */
  @Test
  void theHeaderCountsThisRoundsItemsWhileTheSummaryListsEveryOpenOne() {
    var noted = doubleCheck("Verify the stub.");
    var earlier =
        List.of(
            new Finding(
                RiskLevel.MEDIUM,
                Confidence.LOW,
                "src/B.java",
                3,
                "Mailer needs an email",
                "d",
                null,
                null),
            new Finding(
                RiskLevel.LOW,
                Confidence.LOW,
                "Dockerfile",
                6,
                "COPY names a missing wheel",
                "d",
                null,
                null));
    var result = result(List.of(noted), false, earlier);
    publisher.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha")
            .result(result)
            .lineResolver(new DiffLineResolver(Map.of()))
            .basis(f -> "")
            .summaryListsDoubleCheck(true)
            .build());
    var review = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), review.capture());
    var body = review.getValue().body();
    var summary = new PrSummaryGenerator(false).generate(1, 1, 0, List.of(), null, result);

    assertTrue(summary.contains("<summary>3 lower-confidence findings</summary>"), summary);
    assertTrue(
        body.contains("ThrillhouseBot noted 1 lower-confidence item(s) in this round"), body);
    var bullet = "\n- **MEDIUM:** ";
    assertEquals(bullet.length(), body.length() - body.replace(bullet, "").length(), body);
    assertFalse(body.contains("1 lower-confidence item(s) under"), body);
  }

  @Test
  void codeQuotedInADescriptionRendersAsAFencedBlockInsideTheBullet() {
    var description =
        """
        The test made the first lookup fail:

          when(client.checkOrgMember(anyString()))
              .thenThrow(new WebApplicationException(403))

        The replacement stub succeeds first.""";

    var body = postedBody(false, "", doubleCheck(description));

    assertEquals(
        LISTED_HEADER
            + bullet("MEDIUM", " " + LOW_NOTE)
            + "\n\n  The test made the first lookup fail:\n"
            + "  \n"
            + "  ```\n"
            + "  when(client.checkOrgMember(anyString()))\n"
            + "      .thenThrow(new WebApplicationException(403))\n"
            + "  ```\n"
            + "  \n"
            + "  The replacement stub succeeds first.\n",
        body);
  }

  @Test
  void aDescriptionThatOpensWithCodeRendersItAsOneBlockInsideTheBullet() {
    var body =
        postedBody(false, "", doubleCheck("\n    call();\n    result();\n\nBoth run twice."));

    assertEquals(
        LISTED_HEADER
            + bullet("MEDIUM", " " + LOW_NOTE)
            + "\n\n  ```\n  call();\n  result();\n  ```\n  \n  Both run twice.\n",
        body);
  }

  @Test
  void aFourSpaceBlockKeepsItsAnnotationsAndGenericsAsWritten() {
    var body =
        postedBody(
            false, "", doubleCheck("Add:\n\n    @Test\n    List<String> names() {}\n\nthen run."));

    assertTrue(
        body.contains(
            "  Add:\n  \n  ```\n  @Test\n  List<String> names() {}\n  ```\n  \n  then run."),
        body);
  }

  @Test
  void anUnbalancedFenceOrClosingTagCannotEscapeItsBullet() {
    var open = doubleCheck("Broken:\n\n```java\nint x = 1;\n</details>");
    var tag =
        finding(RiskLevel.LOW, Confidence.LOW, "stray </details> in prose, and a lone ``` run");

    var body = postedBody(false, DELTA, open, tag);

    assertEquals(
        LISTED_HEADER.replace("1 lower", "2 lower")
            + bullet("MEDIUM", " " + LOW_NOTE)
            + "\n\n  Broken:\n  \n  ```java\n  int x = 1;\n  </details>\n  ```\n"
            + bullet("LOW", " " + LOW_NOTE)
            + "\n\n  stray &lt;/details> in prose, and a lone &#96;&#96;&#96; run\n"
            + "\n\n"
            + DELTA,
        body);
  }

  @Test
  void aBareCarriageReturnCannotEndTheBullet() {
    var body = postedBody(false, "", doubleCheck("first\r\rsecond\r\nthird"));

    assertTrue(body.contains("\n\n  first\n  \n  second\n  third\n"), body);
  }

  @Test
  void theTitleAndPathAreNeutralisedAsTheSummaryDoesThem() {
    var hostile =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            "src/`A`\n.java",
            7,
            "Broken\n```\n</details>",
            null,
            null,
            null);

    var body = postedBody(false, "", hostile);

    assertEquals(
        LISTED_HEADER
            + "- **MEDIUM:** Broken &#96;&#96;&#96; &lt;/details> (`src/A .java:7`) "
            + LOW_NOTE
            + "\n",
        body);
  }

  // A changed file may hold a pipe in its name, and the description starts on the line under the
  // bullet: with both as written, GitHub read the bullet as a table's header and the path's cells
  // as prose. The path is a name, and a delimiter row that opens the description opens no table.
  @Test
  void neitherThePathNorTheDescriptionMakesTheBulletATableHeader() {
    var hostile =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            "a | @cli <b>x</b>",
            12,
            "T",
            "|-|-|\nrow `p | q` @octocat",
            null,
            null);

    var body = postedBody(false, "", hostile);

    assertEquals(
        LISTED_HEADER
            + "- **MEDIUM:** T (<code>a &#124; &#64;<span></span>cli &#60;b&#62;x&#60;&#47;b&#62;"
            + "&#58;12</code>) "
            + LOW_NOTE
            + "\n\n  |-|-|\n  row <code>p &#124; q</code> @&#8203;octocat\n",
        body);
    assertTrue(body.contains(ReviewPublisher.listingKey(hostile)), body);
    var plain = new Finding(RiskLevel.LOW, Confidence.LOW, null, 3, "T", null, null, null);
    assertEquals(":** T (`:", ReviewPublisher.listingKey(plain));
  }

  /** A description and the bullet posted for it, with what GitHub rendered the bullet's line as. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  record RenderedBullet(String description, String posted, String bullet, boolean live) {}

  /**
   * The bot's bullet stays what it is, whatever description follows it. {@code
   * UnthreadedBulletRendered.json} holds descriptions that turned the bullet into a heading or a
   * table header while the description went on from the bullet's own line (a line of hyphens or
   * equals signs under a first line, a delimiter row, a list marker left alone above a fenced
   * block), and ordinary ones, each with what is posted for it and the first block GitHub's
   * markdown API rendered inside the list item. Here what is posted has to be the recorded text,
   * and the recorded first block has to be the bullet as a paragraph, the same for every one.
   */
  @Test
  void theBulletRendersAsTheSameParagraphWhateverDescriptionFollows() throws IOException {
    List<RenderedBullet> cases;
    try (var in = getClass().getResourceAsStream("UnthreadedBulletRendered.json")) {
      cases = TestMappers.strict().readerForListOf(RenderedBullet.class).readValue(in);
    }
    assertTrue(cases.size() > 20, "cases: " + cases.size());
    for (var c : cases) {
      Mockito.clearInvocations(reviewClient);
      var body = postedBody(false, "", finding(RiskLevel.MEDIUM, Confidence.HIGH, c.description()));

      assertTrue(body.endsWith(c.posted()), c.description() + " posted as " + body);
      assertEquals(
          "<p><strong>MEDIUM:</strong> Stub vacates the path (<code>src/A.java:7</code>)</p>",
          c.bullet(),
          c.description());
      assertFalse(c.live(), c.description());
    }
  }

  // Why it holds for any description: a blank line follows the bullet, and every line after it is
  // blank or indented into the item, so none can go on with the bullet's paragraph.
  @Test
  void nothingADescriptionHoldsGoesOnWithTheBulletsLine() {
    var pieces =
        List.of(
            "---",
            "===",
            "-",
            "|-|-|",
            "- ```",
            "```",
            "1. ```java",
            "> q",
            "text",
            "",
            "  x",
            "\t- ```",
            "`a | b`",
            "# h",
            "*");
    var random = new Random(1438);
    for (int round = 0; round < 300; round++) {
      var lines = new ArrayList<String>();
      for (int n = 1 + random.nextInt(5); n > 0; n--) {
        lines.add(pieces.get(random.nextInt(pieces.size())));
      }
      var description = String.join("\n", lines);
      if (!description.isBlank()) {
        Mockito.clearInvocations(reviewClient);
        var body = postedBody(false, "", finding(RiskLevel.MEDIUM, Confidence.HIGH, description));

        var posted = body.substring(body.indexOf("- **MEDIUM:**")).split("\n", -1);
        assertEquals(
            "- **MEDIUM:** Stub vacates the path (`src/A.java:7`)", posted[0], description);
        assertEquals("", posted[1], description);
        for (int i = 2; i < posted.length; i++) {
          assertTrue(posted[i].isBlank() || posted[i].startsWith("  "), description + ": " + body);
        }
      }
    }
  }

  @Test
  void capSkippedAndConfidenceSkippedBulletsRenderAlike() {
    var capped = finding(RiskLevel.MEDIUM, Confidence.MEDIUM, "Quoted:\n\n  call();");
    var certain = finding(RiskLevel.HIGH, Confidence.HIGH, null);
    var hedged = finding(RiskLevel.LOW, Confidence.LOW, "Quoted:\n\n  call();");

    var body = postedBody(false, "", capped, certain, hedged);

    var code = "\n\n  Quoted:\n  \n  ```\n  call();\n  ```\n";
    var mediumNote = " " + SuggestionFormatter.confidenceDisclaimer(Confidence.MEDIUM);
    assertTrue(
        body.contains(bullet("MEDIUM", mediumNote) + code + bullet("HIGH", "") + "\n"), body);
    assertTrue(body.contains(bullet("LOW", " " + LOW_NOTE) + code), body);
    assertTrue(body.contains("comment cap was reached"), body);
  }

  /** A custom App names itself in the headers of the lists of findings with no thread. */
  @Test
  void theHeadersNameACustomLoginAsItsApp() {
    var acme =
        new ReviewPublisher(
            reviewClient,
            commentClient,
            mock(ReviewThreadService.class),
            mock(SuggestionFormatter.class),
            mock(FollowUpAnalyzer.class),
            mock(PrLabeler.class),
            config,
            BotIdentity.of("acme-reviewer[bot]"),
            new PendingReviewGuard(),
            new StrandedThreads(
                reviewClient, BotIdentity.of("acme-reviewer[bot]"), new WithdrawalTiming()));

    acme.postReview(
        ReviewPublisher.PostReviewRequest.builder("o", "r", 1)
            .auth("auth")
            .commitSha("sha")
            .result(
                result(
                    List.of(finding(RiskLevel.HIGH, Confidence.HIGH, null), doubleCheck("d")),
                    false,
                    List.of()))
            .lineResolver(new DiffLineResolver(Map.of()))
            .basis(f -> "")
            .build());

    var review = ArgumentCaptor.forClass(GitHubReviewClient.CreateReviewRequest.class);
    verify(reviewClient)
        .createReview(
            anyString(), anyString(), anyString(), anyString(), anyInt(), review.capture());
    var body = review.getValue().body();
    assertTrue(
        body.contains(
            "Acme-reviewer found 1 issue(s) not posted inline because the per-run comment cap"),
        body);
    assertTrue(body.contains("Acme-reviewer noted 1 lower-confidence item(s), listed here"), body);
  }

  @Test
  void theHeaderNamesTheSummaryWhenItListsTheItems() {
    var body = postedBody(true, "", doubleCheck("d"));

    assertTrue(body.startsWith(SUMMARY_HEADER), body);
  }

  @Test
  void theListSurvivesBeingReadBackAsPreviousFindings() {
    var body = postedBody(false, DELTA, doubleCheck("Quoted:\n\n  call();"));
    var prior =
        GitHubReviewClient.ReviewResponse.builder(1L)
            .body(body)
            .state("COMMENTED")
            .commitId("sha")
            .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot"))
            .build();

    var context =
        new FollowUpAnalyzer(TestMappers.strict())
            .buildPreviousFindingsContext(List.of(prior), BotIdentity.of("thrillhousebot"));

    assertEquals(
        (LISTED_HEADER
                + bullet("MEDIUM", " " + LOW_NOTE)
                + "\n\n  Quoted:\n  \n  ```\n  call();\n  ```")
            .strip(),
        context);
  }

  private ReviewPublisher.SummaryOutcome publishSummary(ReviewResult result) {
    return publisher.publishSummary(
        new ReviewPublisher.SummaryRequest(
            "auth", "o", "r", 1, result, false, null, null, null, List.of(), InlineComments.NONE));
  }

  @Test
  void aPostedSummaryListsTheRoundsDoubleCheckItems() {
    var outcome = publishSummary(result(List.of(doubleCheck("d")), true, List.of()));

    assertEquals(new ReviewPublisher.SummaryOutcome(true, true), outcome);
  }

  @Test
  void aSummaryEditedInPlaceListsThemThoughItDoesNotStandIn() {
    var existing =
        IssueComments.of(
            9L,
            PrSummaryGenerator.SUMMARY_MARKER + "\nold",
            new GitHubReviewClient.ReviewResponse.User("thrillhousebot"));
    when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
        .thenReturn(List.of(existing));

    var outcome = publishSummary(result(List.of(doubleCheck("d")), false, List.of()));

    assertEquals(new ReviewPublisher.SummaryOutcome(false, true), outcome);
    verify(commentClient)
        .updateComment(anyString(), anyString(), anyString(), anyString(), anyLong(), any());
  }

  @Test
  void anItemTheSummaryListsAtAnEarlierSeverityIsNotUnderDoubleCheck() {
    var earlier = finding(RiskLevel.HIGH, Confidence.LOW, "d");
    var again = finding(RiskLevel.LOW, Confidence.LOW, "d");

    var outcome = publishSummary(result(List.of(again), true, List.of(earlier)));

    assertEquals(new ReviewPublisher.SummaryOutcome(true, false), outcome);
  }
}
