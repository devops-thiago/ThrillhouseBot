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
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class FollowUpAnalyzerTest {

  /** Replacement by a finding of the round being built that is set to post when rated for it. */
  private static boolean replacesWhenRatedForAThread(
      ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    return FollowUpAnalyzer.replaces(
        finding, prior, () -> Finding.fromAiResponse(finding).postsInline());
  }

  /**
   * No thread is read: a finding of the round being built counts as threaded when rated for one.
   */
  private static final FollowUpAnalyzer.Threads RATED =
      new FollowUpAnalyzer.Threads(null, null, f -> Finding.fromAiResponse(f).postsInline());

  private final FollowUpAnalyzer analyzer = new FollowUpAnalyzer(TestMappers.strict());

  private static final String BOT = "thrillhousebot";

  private static final BotIdentity BOT_ID = BotIdentity.of(BOT);

  private static final String PREVIOUS_JSON =
      """
      {"findings": [
        {"risk": "critical", "file": "src/A.java", "line": 10, "title": "SQL injection",
         "description": "raw query"},
        {"risk": "medium", "file": "src/B.java", "line": 5, "title": "Missing null check",
         "description": "may NPE"}
      ]}
      """;

  private static GitHubReviewClient.PullRequestComment comment(
      long id, Long inReplyTo, String path, String body, String author) {
    // Default replies to a write-capable association, which with a login in KnownWriters makes
    // the reply a maintainer's. Non-privileged replies use the overload, or a login outside it.
    return comment(id, inReplyTo, path, body, author, "MEMBER");
  }

  private static GitHubReviewClient.PullRequestComment comment(
      long id, Long inReplyTo, String path, String body, String author, String association) {
    return GitHubReviewClient.PullRequestComment.builder(id)
        .inReplyToId(inReplyTo)
        .path(path)
        .body(body)
        .user(new GitHubReviewClient.ReviewResponse.User(author))
        .authorAssociation(association)
        .build();
  }

  @Test
  void contextShouldIncludeThreadRepliesUnderMatchingFinding() {
    var comments =
        List.of(
            comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT),
            comment(101L, 100L, "src/A.java", "Fixed in abc123", "maintainer"),
            comment(102L, 100L, "src/A.java", "Confirmed", BOT));

    var context =
        analyzer.buildPreviousFindingsContext(
            PREVIOUS_JSON, List.of(), comments, BOT_ID, KnownWriters.ALL);

    assertTrue(context.contains("Thread replies:"));
    assertTrue(context.contains("- @maintainer: Fixed in abc123"));
    assertTrue(context.contains("- @thrillhousebot: Confirmed"));
  }

  @Test
  void contextShouldOmitRepliesSectionWhenThreadHasNone() {
    var comments = List.of(comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT));

    var context =
        analyzer.buildPreviousFindingsContext(
            PREVIOUS_JSON, List.of(), comments, BOT_ID, KnownWriters.ALL);

    assertFalse(context.contains("Thread replies:"));
  }

  @Test
  void contextShouldIgnoreCommentsFromOtherAuthorsPathsOrTitles() {
    var comments =
        List.of(
            comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", "someone-else"),
            comment(200L, null, "src/Other.java", "**CRITICAL — SQL injection**", BOT),
            comment(300L, null, "src/A.java", "unrelated comment", BOT),
            comment(301L, 300L, "src/A.java", "reply to unrelated", "maintainer"));

    var context =
        analyzer.buildPreviousFindingsContext(
            PREVIOUS_JSON, List.of(), comments, BOT_ID, KnownWriters.ALL);

    assertFalse(context.contains("Thread replies:"));
  }

  @Test
  void contextShouldHandleNullCommentFieldsAndFindingsWithoutTitleOrFile() {
    var json =
        """
        {"findings": [
          {"risk": "low", "file": null, "line": 1, "title": "X", "description": ""},
          {"risk": "low", "file": "f", "line": 1, "title": null, "description": ""},
          {"risk": "critical", "file": "src/A.java", "line": 10, "title": "SQL injection",
           "description": ""}
        ]}
        """;
    var comments =
        List.of(
            comment(50L, null, "src/A.java", null, BOT),
            GitHubReviewClient.PullRequestComment.builder(60L)
                .path("src/A.java")
                .body("**CRITICAL — SQL injection**")
                .user(null)
                .build(),
            comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT),
            GitHubReviewClient.PullRequestComment.builder(101L)
                .inReplyToId(100L)
                .path("src/A.java")
                .body("anonymous reply")
                .user(null)
                .build());

    var context =
        analyzer.buildPreviousFindingsContext(json, List.of(), comments, BOT_ID, KnownWriters.ALL);

    // A reply with no author cannot be a maintainer's, so it is listed as context only.
    assertTrue(
        context.contains(
            "- @unknown" + FollowUpAnalyzer.NO_WRITE_ACCESS_LABEL + ": anonymous reply"));
  }

  @Test
  void matchFindingThreadsShouldMapFindingIdsToRootComments() {
    var comments =
        List.of(
            comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT),
            comment(101L, 100L, "src/A.java", "a reply", "maintainer"),
            comment(200L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT));

    var threads = analyzer.matchFindingThreads(PREVIOUS_JSON, comments, BOT_ID);

    assertEquals(100L, threads.get(1));
    assertEquals(200L, threads.get(2));
  }

  @Test
  void matchFindingThreadsShouldPreferHiddenMarkersOverTitleMatching() {
    var json =
        """
        {"findings": [
          {"risk": "medium", "file": "src/A.java", "line": 10, "title": "Missing null check",
           "description": ""},
          {"risk": "medium", "file": "src/A.java", "line": 50, "title": "Missing null check",
           "description": ""}
        ]}
        """;
    var comments =
        List.of(
            comment(
                100L,
                null,
                "src/A.java",
                "**MEDIUM — Missing null check**\n<!-- thrillhousebot:finding=1 -->",
                BOT),
            comment(
                200L,
                null,
                "src/A.java",
                "**MEDIUM — Missing null check**\n<!-- thrillhousebot:finding=2 -->",
                BOT));

    var threads = analyzer.matchFindingThreads(json, comments, BOT_ID);

    assertEquals(100L, threads.get(1));
    assertEquals(200L, threads.get(2));
  }

  // Comments posted before #1661 end with the old feedback cue: a marker without a key is still
  // bound by the finding's own header.
  @Test
  void matchFindingThreadsReadsCommentsPostedWithTheOldFeedbackCue() {
    var json =
        """
        {"findings": [
          {"risk": "medium", "file": "src/A.java", "line": 10, "title": "Missing null check",
           "description": "may NPE"}
        ]}
        """;
    var comments =
        List.of(
            comment(
                100L,
                null,
                "src/A.java",
                """
                **MEDIUM — Missing null check**

                may NPE

                <sub>React 👍/👎 to tune future reviews</sub>

                <!-- thrillhousebot:finding=1 -->\
                """,
                BOT));

    var threads = analyzer.matchFindingThreads(json, comments, BOT_ID);

    assertEquals(100L, threads.get(1));
  }

  @Test
  void matchFindingThreadsShouldNotBindSummaryOnlyFindingToAnEarlierRoundsSameIndexThread() {
    // The effective previous round's finding #1 was summary-only (no inline thread of its own). An
    // earlier round posted a DIFFERENT finding under the recurring finding=1 marker on the same
    // file. Finding #1 must not bind to that unrelated same-index thread (F2).
    var json =
        """
        {"findings": [
          {"risk": "medium", "file": "src/B.java", "line": 5, "title": "Missing null check",
           "description": "may NPE"}
        ]}
        """;
    var comments =
        List.of(
            comment(
                300L,
                null,
                "src/B.java",
                "**HIGH — Unrelated earlier bug**\n<!-- thrillhousebot:finding=1 -->",
                BOT));

    var threads = analyzer.matchFindingThreads(json, comments, BOT_ID);

    assertFalse(
        threads.containsKey(1),
        "a summary-only finding must not bind to a different finding's same-index thread");
  }

  @Test
  void matchFindingThreadsShouldStillBindViaTitleWhenNoMarkerExistsOnTheFile() {
    // No finding=N marker anywhere on the file: the pre-marker title fallback still binds (F2 must
    // not regress the marker-free path).
    var comments = List.of(comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT));

    var threads = analyzer.matchFindingThreads(PREVIOUS_JSON, comments, BOT_ID);

    assertEquals(100L, threads.get(1));
  }

  @Test
  void dropRepliedDuplicatesShouldTolerateNullPriorList() {
    var comments = List.of(comment(100L, null, "src/B.java", "**MEDIUM — X**", BOT));
    var withFinding =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/B.java")
                        .line(5)
                        .title("X")
                        .description("d")
                        .build()))
            .build();

    assertSame(
        withFinding,
        analyzer.dropRepliedDuplicates(
            withFinding, null, comments, BOT_ID, KnownWriters.ALL, new DiffLineResolver(Map.of())));
  }

  @Test
  void markerMatchShouldAcceptFindingsWithoutFile() {
    var json =
        """
        {"findings": [
          {"risk": "low", "file": null, "line": 1, "title": "No file", "description": ""}
        ]}
        """;
    var comments =
        List.of(
            comment(
                100L,
                null,
                "src/A.java",
                "**LOW — No file**\n<!-- thrillhousebot:finding=1 -->",
                BOT));

    var threads = analyzer.matchFindingThreads(json, comments, BOT_ID);

    assertEquals(100L, threads.get(1));
  }

  @Test
  void dropRepliedDuplicatesShouldMatchPathVariants() {
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT),
            comment(101L, 100L, "src/B.java", "Declining.", "maintainer"));
    var reRaised =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("app/src/B.java")
                        .line(5)
                        .title("Missing null check")
                        .description("d")
                        .build()))
            .build();

    var result =
        analyzer.dropRepliedDuplicates(
            reRaised,
            List.of(PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertTrue(result.findings().isEmpty());
  }

  @Test
  void dropRepliedDuplicatesShouldCatchParaphrasedReRaisesAtDriftedLines() {
    var priorJson =
        """
        {"findings": [
          {"risk": "medium", "file": "src/Dedup.java", "line": 144,
           "title": "Deduplicator may throw NullPointerException for unrecognized risk strings",
           "description": "The merge method maps each finding risk string via RiskLevel.fromString which may return null for an invalid or misspelled LLM output. The stream then calls sorted on a list that can contain null, causing a NullPointerException"}
        ]}
        """;
    var comments =
        List.of(
            comment(
                100L,
                null,
                "src/Dedup.java",
                "**MEDIUM — Deduplicator may throw NullPointerException for unrecognized risk"
                    + " strings**",
                BOT),
            comment(101L, 100L, "src/Dedup.java", "fromString never returns null.", "maintainer"));
    var paraphrased =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/Dedup.java")
                        .line(115)
                        .title(
                            "Potential NullPointerException if risk string is not a recognized enum"
                                + " value")
                        .description(
                            "The merge method calls RiskLevel.fromString for each finding, then"
                                + " sorts the resulting list. If risk contains an unexpected value,"
                                + " fromString may return null. Sorting a list containing null"
                                + " throws NullPointerException")
                        .build()))
            .build();

    var result =
        analyzer.dropRepliedDuplicates(
            paraphrased,
            List.of(priorJson),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertTrue(result.findings().isEmpty());
  }

  @Test
  void dropRepliedDuplicatesShouldKeepDistinctClaimsInTheSameFile() {
    var priorJson =
        """
        {"findings": [
          {"risk": "medium", "file": "src/Dedup.java", "line": 144,
           "title": "Deduplicator may throw NullPointerException for unrecognized risk strings",
           "description": "The merge method maps each finding risk string via RiskLevel.fromString which may return null, causing a NullPointerException when sorting"}
        ]}
        """;
    var comments =
        List.of(
            comment(
                100L,
                null,
                "src/Dedup.java",
                "**MEDIUM — Deduplicator may throw NullPointerException for unrecognized risk"
                    + " strings**",
                BOT),
            comment(101L, 100L, "src/Dedup.java", "fromString never returns null.", "maintainer"));
    var distinct =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/Dedup.java")
                        .line(60)
                        .title("Cluster anchor comparison misses chained duplicates")
                        .description(
                            "Deduplication only compares each finding to the first cluster member,"
                                + " so chain duplicates beyond the tolerance from the anchor split"
                                + " into several clusters and get posted more than once")
                        .build()))
            .build();

    assertSame(
        distinct,
        analyzer.dropRepliedDuplicates(
            distinct,
            List.of(priorJson),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
  }

  @Test
  void dropRepliedDuplicatesShouldKeepDistinctNearbyFindingOfTheSameSeverity() {
    var priorJson =
        """
        {"findings": [
          {"risk": "medium", "file": "src/B.java", "line": 40,
           "title": "SQL injection in query builder",
           "description": "User input is concatenated directly into the SQL string"}
        ]}
        """;
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — SQL injection in query builder**", BOT),
            comment(101L, 100L, "src/B.java", "Declining for now.", "maintainer"));
    var distinct =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/B.java")
                        .line(42)
                        .title("Missing null check on the response")
                        .description(
                            "The response object may be null when the upstream call times out")
                        .build()))
            .build();

    assertSame(
        distinct,
        analyzer.dropRepliedDuplicates(
            distinct,
            List.of(priorJson),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
  }

  @Test
  void markerOnADifferentFileDoesNotBind() {
    var json =
        """
        {"findings": [
          {"risk": "low", "file": "src/A.java", "line": 1, "title": "Some finding",
           "description": ""}
        ]}
        """;
    var comments =
        List.of(
            comment(
                100L,
                null,
                "src/Other.java",
                "**LOW — Unrelated thing**\n<!-- thrillhousebot:finding=1 -->",
                BOT));

    var threads = analyzer.matchFindingThreads(json, comments, BOT_ID);

    assertTrue(threads.isEmpty());
  }

  @Test
  void titleFallbackShouldBindTheNewestSameTitleThread() {
    var json =
        """
        {"findings": [
          {"risk": "critical", "file": "src/A.java", "line": 10, "title": "SQL injection",
           "description": ""}
        ]}
        """;
    var comments =
        List.of(
            comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT),
            comment(200L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT));

    var threads = analyzer.matchFindingThreads(json, comments, BOT_ID);

    assertEquals(200L, threads.get(1));
  }

  @Test
  void dropRepliedDuplicatesShouldFindTheReplyOnAnyRoundsThread() {
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT),
            comment(101L, 100L, "src/B.java", "Declining, by design.", "maintainer"),
            comment(200L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT));
    var reRaised =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/B.java")
                        .line(5)
                        .title("Missing null check")
                        .description("d")
                        .build()))
            .build();

    var result =
        analyzer.dropRepliedDuplicates(
            reRaised,
            List.of(PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertTrue(result.findings().isEmpty());
  }

  @Test
  void matchFindingThreadsShouldSkipFindingsWithoutMatchingComment() {
    var comments = List.of(comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT));

    var threads = analyzer.matchFindingThreads(PREVIOUS_JSON, comments, BOT_ID);

    assertEquals(1, threads.size());
    assertFalse(threads.containsKey(2));
  }

  @Test
  void dropRepliedDuplicatesShouldDropReRaisedFindingWithHumanReply() {
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT),
            comment(101L, 100L, "src/B.java", "Declining — guarded upstream.", "maintainer"));
    var reRaised =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/B.java")
                        .line(7)
                        .title("Missing null check")
                        .description("d")
                        .build(),
                    ReviewResponse.Finding.builder()
                        .risk("high")
                        .confidence("high")
                        .file("src/C.java")
                        .line(30)
                        .title("Genuinely new bug")
                        .description("d")
                        .build()))
            .summary(
                ReviewResponse.Summary.builder()
                    .totalFindings(2)
                    .high(1)
                    .medium(1)
                    .overallAssessment("assessment")
                    .prPurpose("purpose")
                    .build())
            .build();

    var result =
        analyzer.dropRepliedDuplicates(
            reRaised,
            List.of(PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(1, result.findings().size());
    assertEquals("Genuinely new bug", result.findings().get(0).title());
    assertEquals(1, result.summary().totalFindings());
    assertEquals(1, result.summary().high());
    assertEquals(0, result.summary().medium());
    assertEquals("assessment", result.summary().overallAssessment());
  }

  @Test
  void dropRepliedDuplicatesShouldKeepFindingWithoutHumanEngagement() {
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT),
            comment(101L, 100L, "src/B.java", "bot self-reply", BOT));
    var reRaised =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/B.java")
                        .line(5)
                        .title("Missing null check")
                        .description("d")
                        .build()))
            .build();

    assertSame(
        reRaised,
        analyzer.dropRepliedDuplicates(
            reRaised,
            List.of(PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
  }

  @Test
  void dropRepliedDuplicatesShouldKeepFindingRepliedToByANonWriteAuthor() {
    // A fork-PR author (author_association CONTRIBUTOR) replies on the finding thread. Their reply
    // is not a maintainer decision, so it must not delete the re-raised finding (F1).
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT),
            comment(101L, 100L, "src/B.java", "Not a real bug.", "fork-author", "CONTRIBUTOR"));
    var reRaised =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/B.java")
                        .line(5)
                        .title("Missing null check")
                        .description("d")
                        .build()))
            .build();

    assertSame(
        reRaised,
        analyzer.dropRepliedDuplicates(
            reRaised,
            List.of(PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
  }

  /**
   * A declined MEDIUM raised again as HIGH is dropped under its own title. In other words it is
   * posted: a finding that can block is a repeat only by identity, since a title one word longer
   * can as well be another defect on the line ("on input", "on output"). This test pinned the
   * reworded copy as dropped while the rule went by title similarity at every grade.
   */
  @Test
  void dropRepliedDuplicatesShouldDropEscalatedReRaiseUnderTheSameTitleOnly() {
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT),
            comment(101L, 100L, "src/B.java", "Intentional; declining.", "maintainer"));
    var sameTitle =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/B.java")
            .line(5)
            .title("Missing null check")
            .description("d")
            .build();
    var reworded =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/B.java")
            .line(5)
            .title("Missing null check on input")
            .description("d")
            .build();

    var result =
        analyzer.dropRepliedDuplicates(
            ReviewResponse.builder().findings(List.of(sameTitle, reworded)).build(),
            List.of(PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(List.of(reworded), result.findings());
  }

  @Test
  void dropRepliedDuplicatesShouldMatchFindingsFromOlderRounds() {
    var latestRoundJson =
        """
        {"findings": []}
        """;
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT),
            comment(101L, 100L, "src/B.java", "Declining, by design.", "maintainer"));
    var reRaised =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/B.java")
                        .line(5)
                        .title("Missing null check")
                        .description("d")
                        .build()))
            .build();

    var result =
        analyzer.dropRepliedDuplicates(
            reRaised,
            List.of(latestRoundJson, PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertTrue(result.findings().isEmpty());
  }

  @Test
  void contextShouldListAnsweredFindingsFromOlderRounds() {
    var olderJson =
        """
        {"findings": [
          {"risk": "high", "file": "src/C.java", "line": 7, "title": "Scan does not gate",
           "description": "older round"},
          {"risk": "medium", "file": "src/G.java", "line": 12, "title": "Second answered item",
           "description": "also replied to"},
          {"risk": "low", "file": "src/D.java", "line": 9, "title": "Unanswered nit",
           "description": "no reply on this one"}
        ]}
        """;
    var comments =
        List.of(
            comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT),
            comment(200L, null, "src/C.java", "**HIGH — Scan does not gate**", BOT),
            comment(201L, 200L, "src/C.java", "Report-only by design.", "maintainer"),
            comment(400L, null, "src/G.java", "**MEDIUM — Second answered item**", BOT),
            comment(401L, 400L, "src/G.java", "Also intentional.", "maintainer"),
            comment(300L, null, "src/D.java", "**LOW — Unanswered nit**", BOT));

    var context =
        analyzer.buildPreviousFindingsContext(
            PREVIOUS_JSON,
            List.of(),
            comments,
            List.of(olderJson, olderJson),
            BOT_ID,
            KnownWriters.ALL);

    assertTrue(context.contains("Answered in earlier rounds"));
    assertTrue(context.contains("src/C.java:7 — Scan does not gate"));
    assertTrue(context.contains("- @maintainer: Report-only by design."));
    assertFalse(context.contains("Unanswered nit"));
    assertEquals(context.indexOf("Scan does not gate"), context.lastIndexOf("Scan does not gate"));
    assertTrue(context.contains("SQL injection"));
  }

  @Test
  void contextWithoutOlderRoundsHasNoAnsweredSection() {
    var context =
        analyzer.buildPreviousFindingsContext(
            PREVIOUS_JSON, List.of(), List.of(), List.of(), BOT_ID, KnownWriters.ALL);

    assertFalse(context.contains("Answered in earlier rounds"));

    var nullOlder =
        analyzer.buildPreviousFindingsContext(
            PREVIOUS_JSON, List.of(), List.of(), null, BOT_ID, KnownWriters.ALL);
    assertFalse(nullOlder.contains("Answered in earlier rounds"));
  }

  @Test
  void answeredSectionAppendsToFallbackContextWhenNoStructuredFindings() {
    var olderJson =
        """
        {"findings": [
          {"risk": "high", "file": "src/C.java", "line": 7, "title": "Scan does not gate",
           "description": ""}
        ]}
        """;
    var comments =
        List.of(
            comment(200L, null, "src/C.java", "**HIGH — Scan does not gate**", BOT),
            comment(201L, 200L, "src/C.java", "Report-only by design.", "maintainer"));

    var context =
        analyzer.buildPreviousFindingsContext(
            null, List.of(), comments, List.of(olderJson), BOT_ID, KnownWriters.ALL);

    assertTrue(context.contains("Answered in earlier rounds"));
    assertTrue(context.contains("src/C.java:7 — Scan does not gate"));
  }

  @Test
  void answeredSectionSkipsUnmatchableFindings() {
    var olderJson =
        """
        {"findings": [
          {"risk": "low", "file": null, "line": 1, "title": "No file", "description": ""},
          {"risk": "low", "file": "src/E.java", "line": 2, "title": null, "description": ""},
          {"risk": "low", "file": "src/F.java", "line": 3, "title": "No comment anywhere",
           "description": ""}
        ]}
        """;
    var comments =
        List.of(comment(900L, 800L, "src/F.java", "stray reply to nothing", "maintainer"));

    var context =
        analyzer.buildPreviousFindingsContext(
            PREVIOUS_JSON, List.of(), comments, List.of(olderJson), BOT_ID, KnownWriters.ALL);

    assertFalse(context.contains("Answered in earlier rounds"));
  }

  @Test
  void dropRepliedDuplicatesShouldKeepFindingsWithoutFile() {
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT),
            comment(101L, 100L, "src/B.java", "Declining.", "maintainer"));
    var fileless =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .line(5)
                        .title("Missing null check")
                        .description("d")
                        .build()))
            .build();

    assertSame(
        fileless,
        analyzer.dropRepliedDuplicates(
            fileless,
            List.of(PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
  }

  @Test
  void dropRepliedDuplicatesShouldRequireSameLocationAndTitle() {
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT),
            comment(101L, 100L, "src/B.java", "Declining.", "maintainer"));
    var different =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("critical")
                        .confidence("high")
                        .file("src/B.java")
                        .line(5)
                        .title("Injection here")
                        .description("d")
                        .build(),
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/B.java")
                        .line(50)
                        .title("Missing null check")
                        .description("d")
                        .build(),
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/Z.java")
                        .line(5)
                        .title("Missing null check")
                        .description("d")
                        .build()))
            .build();

    assertSame(
        different,
        analyzer.dropRepliedDuplicates(
            different,
            List.of(PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
  }

  @Test
  void dropRepliedDuplicatesShouldKeepEdgeShapes() {
    var comments =
        List.of(
            comment(100L, null, "src/B.java", "**MEDIUM — Missing null check**", BOT),
            GitHubReviewClient.PullRequestComment.builder(102L)
                .inReplyToId(100L)
                .path("src/B.java")
                .body("anonymous reply")
                .user(null)
                .build());
    var response =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/B.java")
                        .line(5)
                        .title("Missing null check")
                        .description("d")
                        .build(),
                    ReviewResponse.Finding.builder()
                        .risk("critical")
                        .confidence("high")
                        .file("src/A.java")
                        .line(11)
                        .title("SQL injection again")
                        .description("d")
                        .build(),
                    ReviewResponse.Finding.builder()
                        .risk("low")
                        .confidence("high")
                        .line(1)
                        .title("No file")
                        .description("d")
                        .build()))
            .build();

    assertSame(
        response,
        analyzer.dropRepliedDuplicates(
            response,
            List.of(PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
  }

  @Test
  void dropRepliedDuplicatesShouldSkipTriviallyEmptyInputs() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("f")
            .line(1)
            .title("t")
            .description("d")
            .build();
    var withFinding = ReviewResponse.builder().findings(List.of(finding)).build();
    var noFindings = ReviewResponse.builder().build();
    var comments = List.of(comment(1L, null, "f", "x", BOT));

    assertSame(
        noFindings,
        analyzer.dropRepliedDuplicates(
            noFindings,
            List.of(PREVIOUS_JSON),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
    assertSame(
        withFinding,
        analyzer.dropRepliedDuplicates(
            withFinding,
            List.of(PREVIOUS_JSON),
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
    assertSame(
        withFinding,
        analyzer.dropRepliedDuplicates(
            withFinding,
            List.of(),
            comments,
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
  }

  @Test
  void unresolvedFindingsShouldReturnOnlyUnresolvedOnes() {
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"),
            new ReviewResponse.PreviousFindingStatus(2, "UNRESOLVED", "still there"));

    var unresolved = analyzer.unresolvedFindings(PREVIOUS_JSON, statuses);

    assertEquals(1, unresolved.size());
    assertEquals("Missing null check", unresolved.get(0).title());
    assertEquals(RiskLevel.MEDIUM, unresolved.get(0).risk());
  }

  @Test
  void unresolvedFindingsShouldIgnoreOutOfRangeIds() {
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(0, "unresolved", "?"),
            new ReviewResponse.PreviousFindingStatus(99, "unresolved", "?"));

    assertTrue(analyzer.unresolvedFindings(PREVIOUS_JSON, statuses).isEmpty());
  }

  @Test
  void previousFindingFilesByIdMapsTheOneBasedStatusIdSpace() {
    var filesById = analyzer.previousFindingFilesById(PREVIOUS_JSON);

    assertEquals("src/A.java", filesById.get(1));
    assertEquals("src/B.java", filesById.get(2));
    assertEquals(2, filesById.size());
  }

  @Test
  void previousFindingFilesByIdIsEmptyForMissingOrBadInput() {
    assertTrue(analyzer.previousFindingFilesById((String) null).isEmpty());
    assertTrue(analyzer.previousFindingFilesById("not json").isEmpty());
    assertTrue(analyzer.previousFindingFilesById((List<ReviewResponse.Finding>) null).isEmpty());
  }

  @Test
  void unresolvedFindingsShouldReturnEmptyForMissingInputs() {
    var unresolvedStatus = List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "x"));

    assertTrue(analyzer.unresolvedFindings(PREVIOUS_JSON, null).isEmpty());
    assertTrue(analyzer.unresolvedFindings(PREVIOUS_JSON, List.of()).isEmpty());
    assertTrue(analyzer.unresolvedFindings((String) null, unresolvedStatus).isEmpty());
    assertTrue(analyzer.unresolvedFindings("not json", unresolvedStatus).isEmpty());
    assertTrue(
        analyzer
            .unresolvedFindings((List<ReviewResponse.Finding>) null, unresolvedStatus)
            .isEmpty());
    assertTrue(analyzer.unresolvedFindings(List.of(), unresolvedStatus).isEmpty());
  }

  @Test
  void parsePreviousResponsesHandlesNullEmptyAndValidJson() {
    assertTrue(analyzer.parsePreviousResponses(null).isEmpty());
    assertTrue(analyzer.parsePreviousResponses(List.of()).isEmpty());
    var parsed = analyzer.parsePreviousResponses(List.of(PREVIOUS_JSON));
    assertEquals(1, parsed.size());
    assertEquals(2, parsed.get(0).findings().size());
  }

  /**
   * #471 — a persisted body that is the JSON literal {@code null} is syntactically valid, so
   * Jackson returns Java null without throwing and the response never reached the parse-failure
   * fallback. The null element then went straight into {@code List.copyOf}, which rejects it,
   * failing every later review of that PR on the async thread. Unusable prior state must degrade to
   * the empty response so the review proceeds.
   */
  @Test
  void persistedResponseOfTheJsonLiteralNullDegradesToTheEmptyResponse() {
    var parsed = analyzer.parsePreviousResponses(List.of("null", PREVIOUS_JSON));

    assertEquals(2, parsed.size());
    assertNotNull(parsed.get(0), "a literal-null body must not leave a null in the parsed list");
    assertTrue(parsed.get(0).findings().isEmpty());
    assertTrue(parsed.get(0).previousFindingsStatus().isEmpty());
    assertFalse(
        FollowUpAnalyzer.isPersistedResponse(parsed.get(0)),
        "a literal-null body is the same absence as an unparseable one");
    assertEquals(2, parsed.get(1).findings().size(), "the readable rounds still parse");
    assertTrue(
        analyzer.previousFindingFilesById("null").isEmpty(),
        "the by-id lookup reads the same response and must not dereference null");
  }

  @Test
  void preParsedApisReuseFindingsWithoutReReadingJson() {
    var previous = analyzer.parsePreviousResponses(List.of(PREVIOUS_JSON)).get(0).findings();
    var unresolvedStatus = List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "x"));

    assertEquals(1, analyzer.unresolvedFindings(previous, unresolvedStatus).size());
    assertEquals("src/A.java", analyzer.previousFindingFilesById(previous).get(1));
    assertTrue(
        analyzer
            .matchFindingThreads((List<ReviewResponse.Finding>) null, List.of(), BOT_ID)
            .isEmpty());
    assertTrue(analyzer.matchFindingThreads(List.of(), List.of(), BOT_ID).isEmpty());

    var ctx =
        analyzer.buildPreviousFindingsContext(
            previous, true, List.of(), List.of(), List.of(), BOT_ID, KnownWriters.ALL);
    assertTrue(ctx.contains("src/A.java"));
    assertTrue(ctx.contains("src/B.java"));

    // Null previous findings falls back to the prior-review body path (empty here).
    assertEquals(
        "",
        analyzer.buildPreviousFindingsContext(
            (List<ReviewResponse.Finding>) null,
            false,
            List.of(),
            List.of(),
            List.of(),
            BOT_ID,
            KnownWriters.ALL));

    // Older rounds with no maintainer reply contribute nothing to the answered-earlier section.
    var older =
        analyzer.parsePreviousResponses(
            List.of(
                "{\"findings\":[{\"risk\":\"low\",\"file\":\"src/Old.java\",\"line\":1,"
                    + "\"title\":\"Old\",\"description\":\"d\",\"suggestion_old\":\"o\","
                    + "\"suggestion_new\":\"n\"}],\"previous_findings_status\":[],\"summary\":null}"));
    var withOlder =
        analyzer.buildPreviousFindingsContext(
            previous, true, List.of(), List.of(), older, BOT_ID, KnownWriters.ALL);
    assertTrue(withOlder.contains("src/A.java"));
    assertFalse(withOlder.contains("Answered in earlier rounds"));
    assertTrue(
        analyzer
            .buildPreviousFindingsContext(
                previous, true, List.of(), List.of(), null, BOT_ID, KnownWriters.ALL)
            .contains("src/A.java"));

    assertTrue(
        analyzer
            .unreportedUnresolvedStatusesFromParsed(
                null,
                List.of(),
                List.of(),
                new DiffLineResolver(Map.of()),
                BOT_ID,
                KnownWriters.ALL)
            .isEmpty());
    assertTrue(
        analyzer
            .unreportedUnresolvedStatusesFromParsed(
                List.of(),
                List.of(),
                List.of(),
                new DiffLineResolver(Map.of()),
                BOT_ID,
                KnownWriters.ALL)
            .isEmpty());
  }

  @Test
  void supersedeVanishedShouldRewriteUnresolvedWhoseFileLeftTheDiff() {
    // Only src/A.java is still in the diff; src/B.java (finding 2) vanished after a force-push.
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10)));
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still"),
            new ReviewResponse.PreviousFindingStatus(2, "UNRESOLVED", "still"));

    var rewritten = analyzer.supersedeVanished(PREVIOUS_JSON, statuses, resolver);

    assertEquals("unresolved", rewritten.get(0).status());
    assertEquals("superseded", rewritten.get(1).status());
    assertEquals(2, rewritten.get(1).id());
    assertTrue(rewritten.get(1).note().contains("no longer in this revision's diff"));
  }

  @Test
  void nothingIsSupersededOnAnUnchangedHead() {
    // #932: the same vanished finding as above, but the head is the one its round reviewed. The
    // anchor failing to match is a location problem there, never a fix, so it stays open — and so
    // does a "superseded" that arrived from anywhere else.
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10)));
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still"),
            new ReviewResponse.PreviousFindingStatus(3, "Superseded", "model said so"));

    var superseded = analyzer.supersedeVanished(PREVIOUS_JSON, statuses, resolver);
    assertEquals("superseded", superseded.get(1).status(), "the head moved: superseded");

    var held = FollowUpAnalyzer.holdSupersededOnUnchangedHead(superseded, true);
    assertEquals(3, held.size());
    assertSame(superseded.get(0), held.get(0), "a status that is not superseded passes through");
    for (var status : held.subList(1, 3)) {
      assertEquals("unresolved", status.status());
      assertEquals(FollowUpAnalyzer.HEAD_UNCHANGED_NOTE, status.note());
    }
    assertEquals(List.of(1, 2, 3), held.stream().map(s -> s.id()).toList());
    assertTrue(held.stream().noneMatch(s -> "superseded".equalsIgnoreCase(s.status())));

    assertSame(
        superseded,
        FollowUpAnalyzer.holdSupersededOnUnchangedHead(superseded, false),
        "a head that moved, or one nobody compared, leaves the supersede pass as it was");
  }

  @Test
  void aFindingOnAPathTheDiffNeverHadIsNotSupersededOnAnUnchangedHead() throws Exception {
    // #925: ThrillhouseBot-test#107 round 2, head unchanged at 77b8cd8, retired a finding stored at
    // src/main/... while the file is under src/test/... The path never existed in the diff, so on
    // the same head it is a path defect, not code that left the diff, whether the model reports
    // the finding or omits it.
    var resolver =
        new DiffLineResolver(
            Map.of("kotlin/src/test/kotlin/dev/tbtest/rooms/RoomsTest.kt", patch(23)));
    var misPathed =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("kotlin/src/main/kotlin/dev/tbtest/rooms/RoomsTest.kt")
            .line(23)
            .title("Mock stub contradicts the dispatcher")
            .description("Desc")
            .build();
    var previousJson =
        TestMappers.strict()
            .writeValueAsString(ReviewResponse.builder().findings(List.of(misPathed)).build());
    var reported = List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still"));

    var reportedRound = analyzer.supersedeVanished(previousJson, reported, resolver);
    var omittedRound =
        analyzer.addUnreportedVanished(List.of(misPathed), List.of(), resolver, Map.of());
    assertEquals("superseded", reportedRound.getFirst().status(), "a moved head supersedes it");
    assertEquals("superseded", omittedRound.getFirst().status(), "a moved head supersedes it");

    for (var round : List.of(reportedRound, omittedRound)) {
      var held = FollowUpAnalyzer.holdSupersededOnUnchangedHead(round, true);
      assertEquals("unresolved", held.getFirst().status());
      assertEquals(FollowUpAnalyzer.HEAD_UNCHANGED_NOTE, held.getFirst().note());
    }
  }

  @Test
  void supersedeVanishedShouldNotSupersedeASettledId() {
    // Finding #2's code vanished, but a newer round already closed it (settled). It must not be
    // rewritten to superseded, or hasSupersededPrevious would pin on and re-post the summary every
    // push (#470).
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10)));
    var statuses = List.of(new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still"));

    var rewritten =
        analyzer.supersedeVanished(PREVIOUS_JSON, statuses, resolver, Map.of(), Set.of(2));

    assertEquals(
        "unresolved",
        rewritten.get(0).status(),
        "a settled id must not be re-superseded even when its code vanished");
  }

  @Test
  void supersedeVanishedShouldJudgePresenceByTheAnchorNotTheFile() {
    var anchoredJson =
        """
        {"findings": [
          {"risk": "medium", "file": "src/A.java", "line": 10, "title": "Bad regex",
           "description": "d", "suggestion_old": "quote(label)"},
          {"risk": "medium", "file": "src/A.java", "line": 12, "title": "Kept",
           "description": "d", "suggestion_old": "keepMe()"}
        ]}
        """;
    // The file is still in the diff, but only finding 2's anchored hunk survived.
    var resolver = new DiffLineResolver(Map.of("src/A.java", "@@ -10,1 +10,1 @@\n-old\n+keepMe()"));
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still"));

    var rewritten = analyzer.supersedeVanished(anchoredJson, statuses, resolver);

    assertEquals("superseded", rewritten.get(0).status());
    assertEquals("unresolved", rewritten.get(1).status());
  }

  @Test
  void supersedeVanishedShouldLeaveNonUnresolvedAndUnplaceableStatusesAlone() {
    var nullFileJson =
        """
        {"findings": [
          {"risk": "medium", "file": null, "line": 3, "title": "No file", "description": "d"},
          {"risk": "medium", "file": "src/Gone.java", "line": 5, "title": "Gone",
           "description": "d"}
        ]}
        """;
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10)));
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", "cannot place"),
            new ReviewResponse.PreviousFindingStatus(2, "resolved", "fixed"),
            new ReviewResponse.PreviousFindingStatus(0, "unresolved", "below range"),
            new ReviewResponse.PreviousFindingStatus(99, "unresolved", "out of range"));

    var rewritten = analyzer.supersedeVanished(nullFileJson, statuses, resolver);

    assertEquals(statuses, rewritten);
  }

  @Test
  void supersedeVanishedShouldPassThroughOnMissingInputs() {
    var resolver = new DiffLineResolver(Map.of());
    var statuses = List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "x"));

    assertTrue(analyzer.supersedeVanished(PREVIOUS_JSON, null, resolver).isEmpty());
    assertTrue(analyzer.supersedeVanished(PREVIOUS_JSON, List.of(), resolver).isEmpty());
    assertEquals(statuses, analyzer.supersedeVanished(PREVIOUS_JSON, statuses, null));
    assertEquals(statuses, analyzer.supersedeVanished(null, statuses, resolver));
    assertEquals(statuses, analyzer.supersedeVanished("not json", statuses, resolver));
  }

  @Test
  void addUnreportedVanishedShouldPassThroughGuardInputsAndAcceptNullStatuses() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", "@@ -1,1 +1,1 @@\n-old\n+flagged()"));
    var reported = List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"));
    var previous =
        List.of(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .file("src/A.java")
                .line(1)
                .title("Finding")
                .description("description")
                .suggestionOld("flagged()")
                .build());

    assertEquals(reported, analyzer.addUnreportedVanished(null, reported, resolver, Map.of()));
    assertTrue(analyzer.addUnreportedVanished(null, null, resolver, Map.of()).isEmpty());
    assertEquals(reported, analyzer.addUnreportedVanished(List.of(), reported, resolver, Map.of()));
    assertEquals(reported, analyzer.addUnreportedVanished(previous, reported, null, Map.of()));
    assertTrue(analyzer.addUnreportedVanished(previous, null, resolver, Map.of()).isEmpty());
  }

  @Test
  void addUnreportedVanishedShouldHandleReportedUnplaceablePresentVanishedAndRenamedFindings() {
    var previous =
        List.of(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .file("src/Reported.java")
                .line(1)
                .title("Reported")
                .description("d")
                .suggestionOld("reported()")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .line(2)
                .title("No file")
                .description("d")
                .suggestionOld("unplaceable()")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .file("src/Still.java")
                .line(3)
                .title("Still")
                .description("d")
                .suggestionOld("stillFlagged()")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .file("src/Gone.java")
                .line(4)
                .title("Gone")
                .description("d")
                .suggestionOld("goneFlagged()")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .file("old/Moved.java")
                .line(5)
                .title("Moved")
                .description("d")
                .suggestionOld("movedFlagged()")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .file("old/Gone.java")
                .line(6)
                .title("Moved then gone")
                .description("d")
                .suggestionOld("goneAgain()")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .file("old/Pure.java")
                .line(7)
                .title("Pure rename")
                .description("d")
                .suggestionOld("unchanged()")
                .build());
    var reported = List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"));
    var resolver =
        movedUnchanged(
            Map.of(
                "src/Still.java", "@@ -3,1 +3,1 @@\n-old\n+stillFlagged()",
                "new/Moved.java", "@@ -5,1 +5,1 @@\n-old\n+movedFlagged()"),
            "old/Pure.java");
    var renameTargets =
        Map.of(
            "old/Moved.java", "new/Moved.java",
            "old/Gone.java", "new/Gone.java",
            "old/Pure.java", "new/Pure.java");

    var statuses = analyzer.addUnreportedVanished(previous, reported, resolver, renameTargets);

    // The one on the unchanged file has no status here: the backstop holds it, or weighs a reply.
    assertEquals(List.of(1, 4, 6), statuses.stream().map(s -> s.id()).toList());
    assertEquals("superseded", statuses.get(1).status());
    assertEquals("superseded", statuses.get(2).status());
  }

  @Test
  void addUnreportedVanishedShouldNotResupersedeAFindingANewerRoundAlreadyClosed() {
    // f2's code vanished, but a newer round already closed it (settled). Re-superseding it would
    // pin hasSupersededPrevious on and re-post the summary every push while suppressing the delta
    // (#470).
    var previous =
        List.of(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .file("src/A.java")
                .line(1)
                .title("Open")
                .description("d")
                .suggestionOld("openAnchor()")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .file("src/B.java")
                .line(2)
                .title("Closed")
                .description("d")
                .suggestionOld("goneAnchor()")
                .build());
    var resolver =
        new DiffLineResolver(Map.of("src/A.java", "@@ -1,1 +1,1 @@\n-old\n+openAnchor()"));

    // Without the settled set, f2 (id 2) is superseded — the phantom the fix removes.
    var naive = analyzer.addUnreportedVanished(previous, List.of(), resolver, Map.of());
    assertEquals(List.of(2), naive.stream().map(s -> s.id()).toList());
    assertEquals("superseded", naive.get(0).status());

    var settled =
        analyzer.addUnreportedVanished(previous, List.of(), resolver, Map.of(), Set.of(2));
    assertTrue(
        settled.stream().noneMatch(s -> s.id() == 2),
        "a finding a newer round already closed must not be re-superseded");
  }

  private static ReviewContextLoader.ReviewContext over(List<ReviewResponse> priorNewestFirst) {
    return ReviewContextLoader.ReviewContext.builder(
            List.of(), () -> new DiffLineResolver(Map.of()))
        .priorAiResponses(priorNewestFirst)
        .build();
  }

  @Test
  void justifiedPriorFindingsPairsEachDeclineWithTheRoundItReportedOn() {
    // #982, newest-first. Round A raised a and b; round B (no findings) declined a, resolved b and
    // named ids no round has; round C raised c and, reporting on A, declined b; round D declined c.
    var a =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/A.java")
            .line(1)
            .title("a")
            .description("d")
            .build();
    var b =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/B.java")
            .line(2)
            .title("b")
            .description("d")
            .build();
    var c =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/C.java")
            .line(3)
            .title("c")
            .description("d")
            .build();
    var roundA =
        ReviewResponse.builder()
            .findings(List.of(a, b))
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "justified", "no prior round")))
            .build();
    var roundB =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "Justified", "a fixture"),
                    new ReviewResponse.PreviousFindingStatus(2, "resolved", "fixed"),
                    new ReviewResponse.PreviousFindingStatus(0, "justified", "earlier round"),
                    new ReviewResponse.PreviousFindingStatus(3, "justified", "out of range")))
            .build();
    var roundC =
        ReviewResponse.builder()
            .findings(List.of(c))
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(2, "justified", "intended")))
            .build();
    var roundD =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "justified", "by design")))
            .build();

    assertEquals(
        List.of(a, b, c),
        FollowUpAnalyzer.justifiedPriorFindings(over(List.of(roundD, roundC, roundB, roundA))));
    assertEquals(List.of(), FollowUpAnalyzer.justifiedPriorFindings(over(List.of(roundA))));
    assertEquals(List.of(), FollowUpAnalyzer.justifiedPriorFindings(over(List.of())));

    // Only the newest round's statuses: D declined c (C's finding); B's and C's declines are older.
    assertEquals(
        List.of(c),
        FollowUpAnalyzer.justifiedByLatestRound(over(List.of(roundD, roundC, roundB, roundA))));
    assertEquals(
        List.of(b), FollowUpAnalyzer.justifiedByLatestRound(over(List.of(roundC, roundB, roundA))));
    // B skips its resolved and out-of-range statuses and keeps the decline of a.
    assertEquals(
        List.of(a), FollowUpAnalyzer.justifiedByLatestRound(over(List.of(roundB, roundA))));
    assertEquals(List.of(), FollowUpAnalyzer.justifiedByLatestRound(over(List.of(roundA))));
    assertEquals(List.of(), FollowUpAnalyzer.justifiedByLatestRound(over(List.of())));
  }

  /**
   * #1437: finding 1 of the effective round was closed and opened again by a round that was not
   * stored. The prompt hides its number as settled, so it is listed as an older open finding is.
   */
  @Test
  void aFindingOpenedAgainIsListedAsOpenThoughTheEffectiveRoundHoldsItsClosedCopy() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/A.java")
            .line(3)
            .title("Race on the map")
            .description("d")
            .suggestionOld("map.put(id);")
            .build();
    var raising = ReviewResponse.builder().findings(List.of(finding)).build();
    var closing =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed")))
            .build();
    var openedAgain = ReviewResponse.builder().unrecordedFindings(List.of(finding)).build();
    var bot = dev.thiagogonzaga.thrillhousebot.config.BotIdentity.from(List.of("bot[bot]"));
    var threads =
        List.of(
            GitHubReviewClient.PullRequestComment.builder(7L)
                .path("src/A.java")
                .body(SuggestionFormatter.findingMarker(1, "src/A.java", 3, "Race on the map"))
                .user(new GitHubReviewClient.ReviewResponse.User("bot[bot]"))
                .build());
    var diff = new DiffLineResolver(Map.of("src/A.java", "@@ -0,0 +3,1 @@\n+map.put(id);"));

    assertEquals(
        List.of(finding),
        FollowUpAnalyzer.openEarlierRoundFindings(
            List.of(openedAgain, closing, raising), diff, Map.of(), threads, bot));
    assertEquals(
        List.of(),
        FollowUpAnalyzer.openEarlierRoundFindings(
            List.of(closing, raising), diff, Map.of(), threads, bot));
    assertEquals(
        List.of(),
        FollowUpAnalyzer.openEarlierRoundFindings(List.of(raising), diff, Map.of(), threads, bot),
        "one still open there is shown under its number");
  }

  /**
   * #1437: nothing on the pull request names a finding with no file, so a stored close of one is no
   * reason to leave out a finding raised now.
   */
  @Test
  void aStoredCloseOfAFindingWithNoFileAnswersNothing() {
    var noFile = ReviewResponse.Finding.builder().risk("high").title("No tests").build();
    var raised = ReviewResponse.builder().findings(List.of(noFile)).build();
    var closing = ReviewResponse.builder().closedEarlierRound(List.of(noFile)).build();
    var maintainer = new GitHubReviewClient.ReviewResponse.User("maintainer");

    assertSame(
        raised,
        FollowUpAnalyzer.withoutConversationCleared(
            raised,
            List.of(closing),
            List.of(Instant.EPOCH),
            List.of(
                IssueComments.of(
                    1,
                    "@thrillhousebot resolved No tests",
                    maintainer,
                    "OWNER",
                    "2026-01-01T00:00:00Z")),
            new DiffLineResolver(Map.of()),
            BotIdentity.from(List.of("thrillhousebot[bot]")),
            KnownWriters.ALL));
  }

  /** #1437: a round of findings only a row holds is never the round a review compares with. */
  @Test
  void theRoundComparedWithIsAStoredOneUnlessThereIsNone() {
    var unrecorded =
        ReviewResponse.builder()
            .unrecordedFindings(
                List.of(ReviewResponse.Finding.builder().file("A.java").title("t").build()))
            .build();
    var quiet = ReviewResponse.builder().build();

    assertEquals(1, FollowUpAnalyzer.previousRoundIndex(List.of(unrecorded, quiet)));
    assertEquals(0, FollowUpAnalyzer.previousRoundIndex(List.of(unrecorded)));
    assertEquals(0, FollowUpAnalyzer.previousRoundIndex(List.of()));
    assertEquals(0, FollowUpAnalyzer.previousRoundIndex(null));
    assertEquals(1, FollowUpAnalyzer.previousRoundIndex(Arrays.asList(unrecorded, null)));
  }

  @Test
  void settledPreviousIdsShouldCollectClosuresFromRoundsNewerThanTheEffectiveOne() {
    // newest-first: two zero-finding rounds close #1 (resolved) and #2 (justified); the effective
    // previous round raised #1..#3. #3 stays open.
    var roundC =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed")))
            .build();
    var roundB =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(2, "justified", "declined")))
            .build();
    var roundA =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/A.java")
                        .line(1)
                        .title("1")
                        .description("d")
                        .build(),
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/B.java")
                        .line(2)
                        .title("2")
                        .description("d")
                        .build(),
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .confidence("high")
                        .file("src/C.java")
                        .line(3)
                        .title("3")
                        .description("d")
                        .build()))
            .build();

    assertEquals(
        Set.of(1, 2), FollowUpAnalyzer.settledPreviousIds(List.of(roundC, roundB, roundA)));
    assertEquals(Set.of(), FollowUpAnalyzer.settledPreviousIds(List.of(roundA)));

    // A null newer round (missing/unparseable persisted response) is skipped, not dereferenced,
    // while a non-null newer round beside it still contributes its closure.
    var withNull = new ArrayList<ReviewResponse>();
    withNull.add(null);
    withNull.add(roundC);
    withNull.add(roundA);
    assertEquals(Set.of(1), FollowUpAnalyzer.settledPreviousIds(withNull));
  }

  @Test
  void contextShouldOmitSettledFindingsButKeepTheirIdSlots() {
    // Finding #2 was closed by a newer round; it must not be re-shown to the model, but #1 and #3
    // must keep their original id numbers (no renumber) (#470).
    var previous =
        List.of(
            ReviewResponse.Finding.builder()
                .risk("critical")
                .confidence("high")
                .file("src/A.java")
                .line(10)
                .title("First")
                .description("d")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("high")
                .file("src/B.java")
                .line(5)
                .title("Second")
                .description("d")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("high")
                .file("src/C.java")
                .line(7)
                .title("Third")
                .description("d")
                .build());

    var context =
        analyzer.buildPreviousFindingsContext(
            previous,
            true,
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(List.of(), BOT_ID, KnownWriters.ALL),
            List.of(),
            Set.of(2),
            List.of());

    assertTrue(context.contains(listed(1, "CRITICAL", "src/A.java", 10, "First")), context);
    assertFalse(context.contains("Second"), context);
    assertTrue(context.contains(listed(3, "HIGH", "src/C.java", 7, "Third")), context);
  }

  /** A diff of {@code patches} that knows {@code file} holds what it held in every round. */
  private static DiffLineResolver movedUnchanged(Map<String, String> patches, String file) {
    return new DiffLineResolver(
        patches,
        List.of(),
        DiffLineResolver.HeadFiles.NONE,
        (round, path) ->
            file.equals(path)
                ? DiffLineResolver.FileChange.UNCHANGED
                : DiffLineResolver.FileChange.UNKNOWN);
  }

  @Test
  void supersedeVanishedShouldKeepUnresolvedAcrossPureRename() {
    var statuses = List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still"));

    var rewritten =
        analyzer.supersedeVanished(
            PREVIOUS_JSON,
            statuses,
            movedUnchanged(Map.of(), "src/A.java"),
            Map.of("src/A.java", "lib/A.java"));

    assertEquals(statuses, rewritten);
  }

  @Test
  void toStatusesShouldKeepTheSyntheticSupersededStatus() {
    var statuses =
        analyzer.toStatuses(
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "superseded", "code gone"),
                new ReviewResponse.PreviousFindingStatus(2, "wontfix", "junk")));

    assertEquals(1, statuses.size());
    assertEquals("superseded", statuses.get(0).status());
  }

  /** One-line patch whose only right-side line is {@code line}, for backstop presence tests. */
  private static String patch(int line) {
    return "@@ -" + line + ",1 +" + line + ",1 @@\n-old\n+new";
  }

  private static List<Integer> heldIds(List<ReviewResult.PreviousFindingStatus> held) {
    return held.stream().map(ReviewResult.PreviousFindingStatus::id).toList();
  }

  /** A round persisting a single finding at {@code file}:{@code line} titled {@code title}. */
  private static String roundJson(String file, int line, String title) {
    return "{\"findings\": [{\"risk\": \"medium\", \"file\": \""
        + file
        + "\", \"line\": "
        + line
        + ", \"title\": \""
        + title
        + "\", \"description\": \"d\"}]}";
  }

  /** A round with one finding plus a previous_findings_status verdict on the prior round's id 1. */
  private static String roundJson(String file, int line, String title, String priorStatus) {
    return "{\"findings\": [{\"risk\": \"medium\", \"file\": \""
        + file
        + "\", \"line\": "
        + line
        + ", \"title\": \""
        + title
        + "\", \"description\": \"d\"}], \"previous_findings_status\": [{\"id\": 1, \"status\": \""
        + priorStatus
        + "\", \"note\": \"n\"}]}";
  }

  @Test
  void unreportedUnresolvedShouldHoldSilentlyDroppedFindingsStillInDiff() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(PREVIOUS_JSON), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(1, 2), heldIds(held));
    assertTrue(held.stream().allMatch(s -> "unresolved".equals(s.status())));
  }

  @Test
  void unreportedUnresolvedShouldSkipAnyFindingTheModelReported() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    assertTrue(
        analyzer
            .unreportedUnresolvedStatuses(
                List.of(PREVIOUS_JSON),
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"),
                    new ReviewResponse.PreviousFindingStatus(2, "justified", "intentional")),
                List.of(),
                resolver,
                BOT_ID,
                KnownWriters.ALL)
            .isEmpty());

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(PREVIOUS_JSON),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still")),
            List.of(),
            resolver,
            BOT_ID,
            KnownWriters.ALL);
    assertEquals(List.of(2), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldHoldFindingsWithUnrecognizedStatus() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    for (String junk : new String[] {"wontfix", "open", "RESOLVE", "", null}) {
      var held =
          analyzer.unreportedUnresolvedStatuses(
              List.of(PREVIOUS_JSON),
              List.of(
                  new ReviewResponse.PreviousFindingStatus(1, junk, "?"),
                  new ReviewResponse.PreviousFindingStatus(2, "resolved", "fixed")),
              List.of(),
              resolver,
              BOT_ID,
              KnownWriters.ALL);
      assertEquals(
          List.of(1), heldIds(held), "status \"" + junk + "\" must not suppress the backstop");
    }
  }

  @Test
  void unreportedUnresolvedShouldRecognizeStatusesCaseInsensitively() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    assertTrue(
        analyzer
            .unreportedUnresolvedStatuses(
                List.of(PREVIOUS_JSON),
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "RESOLVED", "fixed"),
                    new ReviewResponse.PreviousFindingStatus(2, "Justified", "intentional")),
                List.of(),
                resolver,
                BOT_ID,
                KnownWriters.ALL)
            .isEmpty());
  }

  @Test
  void unreportedUnresolvedShouldExcludeFindingsWithMaintainerReply() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));
    var comments =
        List.of(
            comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT),
            comment(101L, 100L, "src/A.java", "intentional, leaving as is", "maintainer"));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(PREVIOUS_JSON), List.of(), comments, resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(2), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldNotClearHoldForNonWriteReply() {
    // A fork-PR author's reply (author_association NONE) must not clear the approve backstop, so
    // both findings stay held (F1).
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));
    var comments =
        List.of(
            comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT),
            comment(101L, 100L, "src/A.java", "looks fine to me", "fork-author", "NONE"));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(PREVIOUS_JSON), List.of(), comments, resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(1, 2), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldTreatANullAssociationReplyAsNonWrite() {
    // A reply whose author_association is absent (null) cannot be shown to hold write access, so it
    // must not clear the hold — both findings stay held (F1).
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));
    var comments =
        List.of(
            comment(100L, null, "src/A.java", "**CRITICAL — SQL injection**", BOT),
            comment(101L, 100L, "src/A.java", "looks fine to me", "someone", null));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(PREVIOUS_JSON), List.of(), comments, resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(1, 2), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldSeeMaintainerReplyOnNullTitleFindingViaMarker() {
    var json =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 10, "title": null,
           "description": "frees then dereferences"}
        ]}
        """;
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10)));
    var comments =
        List.of(
            comment(
                100L,
                null,
                "src/A.java",
                "**HIGH — null**\n\nfrees then dereferences\n<!-- thrillhousebot:finding=1 -->",
                BOT),
            comment(101L, 100L, "src/A.java", "intentional, won't fix", "maintainer"));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(json), List.of(), comments, resolver, BOT_ID, KnownWriters.ALL);

    assertTrue(
        held.isEmpty(),
        "a maintainer reply on a null-title finding's marked thread must clear the hold");
  }

  static Stream<Arguments> stillPresentFindingHeldCases() {
    return Stream.of(
        arguments(
            "null-title finding, own thread but no reply",
            """
            {"findings": [
              {"risk": "high", "file": "src/A.java", "line": 10, "title": null,
               "description": "frees then dereferences"}
            ]}
            """,
            List.of(
                comment(
                    100L,
                    null,
                    "src/A.java",
                    "**HIGH — null**\n\nfrees then dereferences\n<!-- thrillhousebot:finding=1 -->",
                    BOT))),
        arguments(
            "null-title finding, earlier round reused its marker index",
            """
            {"findings": [
              {"risk": "high", "file": "src/A.java", "line": 10, "title": null,
               "description": "frees then dereferences"}
            ]}
            """,
            List.of(
                comment(
                    100L,
                    null,
                    "src/A.java",
                    "**LOW — Naming nit**\n\n"
                        + "rename the local for clarity\n"
                        + "<!-- thrillhousebot:finding=1 -->",
                    BOT),
                comment(101L, 100L, "src/A.java", "fine as-is", "maintainer"))),
        arguments(
            "thread-less finding, earlier round reused its marker index",
            """
            {"findings": [
              {"risk": "high", "file": "src/A.java", "line": 10, "title": "Use-after-free",
               "description": "frees then dereferences"}
            ]}
            """,
            List.of(
                comment(
                    100L,
                    null,
                    "src/A.java",
                    "**LOW — Naming nit**\n<!-- thrillhousebot:finding=1 -->",
                    BOT),
                comment(101L, 100L, "src/A.java", "fine as-is", "maintainer"))),
        arguments(
            "short title is a substring of another finding's title",
            """
            {"findings": [
              {"risk": "high", "file": "src/A.java", "line": 10, "title": "NPE",
               "description": "dereferences a value that may be null"}
            ]}
            """,
            List.of(
                comment(
                    100L,
                    null,
                    "src/A.java",
                    "**HIGH — NPE in handler**\n\n"
                        + "guard the handler\n"
                        + "<!-- thrillhousebot:finding=1 -->",
                    BOT),
                comment(101L, 100L, "src/A.java", "intentional", "maintainer"))),
        arguments(
            "blank title and no description",
            """
            {"findings": [
              {"risk": "high", "file": "src/A.java", "line": 10, "title": "", "description": null}
            ]}
            """,
            List.of(
                comment(
                    100L,
                    null,
                    "src/A.java",
                    "**HIGH — flagged here**\n<!-- thrillhousebot:finding=1 -->",
                    BOT))),
        arguments(
            "blank title and blank description",
            """
            {"findings": [
              {"risk": "high", "file": "src/A.java", "line": 10, "title": "", "description": ""}
            ]}
            """,
            List.of(
                comment(
                    100L,
                    null,
                    "src/A.java",
                    "**HIGH — flagged here**\n<!-- thrillhousebot:finding=1 -->",
                    BOT))));
  }

  /**
   * A prior finding whose code is still present in the current diff is held as unresolved across a
   * variety of thread shapes — an own thread without a reply, marker-index reuse by an earlier
   * answered finding, a short title that is a substring of another, and degenerate blank-title or
   * no-description findings that yield no content key. Every case is the safe (downgrade-only)
   * direction: hold rather than risk the silent approve-over-open.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("stillPresentFindingHeldCases")
  void unreportedUnresolvedShouldHoldStillPresentFinding(
      String name, String json, List<GitHubReviewClient.PullRequestComment> comments) {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(json), List.of(), comments, resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(1), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldBindReplyToTheFindingsOwnMarkedThread() {
    var json =
        """
        {"findings": [
          {"risk": "medium", "file": "src/A.java", "line": 10, "title": "Missing null check",
           "description": "first"},
          {"risk": "medium", "file": "src/A.java", "line": 50, "title": "Missing null check",
           "description": "second"}
        ]}
        """;
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10) + "\n" + patch(50)));
    var comments =
        List.of(
            comment(
                100L,
                null,
                "src/A.java",
                "**MEDIUM — Missing null check**\n<!-- thrillhousebot:finding=1 -->",
                BOT),
            comment(
                200L,
                null,
                "src/A.java",
                "**MEDIUM — Missing null check**\n<!-- thrillhousebot:finding=2 -->",
                BOT),
            comment(201L, 200L, "src/A.java", "intentional", "maintainer"));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(json), List.of(), comments, resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(1), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldHoldFindingWhenItsMarkedThreadHasOnlyABotReply() {
    var json =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 10, "title": null,
           "description": "frees then dereferences"}
        ]}
        """;
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10)));
    var comments =
        List.of(
            comment(
                100L,
                null,
                "src/A.java",
                "**HIGH — null**\n\nfrees then dereferences\n<!-- thrillhousebot:finding=1 -->",
                BOT),
            comment(101L, 100L, "src/A.java", "tracking this", BOT));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(json), List.of(), comments, resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(1), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldHoldNullTitleFindingWhenNoThreadExistsAtAll() {
    var json =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 10, "title": null,
           "description": "anchorless finding"}
        ]}
        """;
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(json), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(1), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldExcludeFindingsNotInCurrentDiff() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(PREVIOUS_JSON), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(1), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldHoldStillPresentFindingUnderARenamedAndEditedFile() {
    // The finding's file was renamed-and-edited; its flagged code is still present at the rename
    // target, not the pre-rename path. The backstop must resolve through renameTargets — as
    // supersedeVanished/addUnreportedVanished already do — or the finding escapes the hold (F5).
    var round =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .file("old/Moved.java")
                        .line(5)
                        .title("Still open")
                        .description("d")
                        .suggestionOld("movedFlagged()")
                        .build()))
            .build();
    var resolver =
        new DiffLineResolver(Map.of("new/Moved.java", "@@ -5,1 +5,1 @@\n-old\n+movedFlagged()"));
    var renameTargets = Map.of("old/Moved.java", "new/Moved.java");

    var held =
        analyzer.unreportedUnresolvedStatusesFromParsed(
            List.of(round),
            List.of(),
            List.of(),
            resolver,
            BOT_ID,
            KnownWriters.ALL,
            renameTargets);

    assertEquals(List.of(1), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldHoldFindingUnderAContentIdenticalPureRename() {
    // The finding's file was renamed and is known to hold what it held, so its anchor resolves at
    // neither path — but the finding is unchanged and must still be held (F5), matching
    // addUnreportedVanished's handling.
    var round =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("medium")
                        .file("old/Pure.java")
                        .line(5)
                        .title("Still open")
                        .description("d")
                        .suggestionOld("unchanged()")
                        .build()))
            .build();
    var resolver = movedUnchanged(Map.of(), "old/Pure.java");
    var renameTargets = Map.of("old/Pure.java", "new/Pure.java");

    var held =
        analyzer.unreportedUnresolvedStatusesFromParsed(
            List.of(round),
            List.of(),
            List.of(),
            resolver,
            BOT_ID,
            KnownWriters.ALL,
            renameTargets);

    assertEquals(List.of(1), heldIds(held));
  }

  @Test
  void isStillPresentShouldReturnFalseForANullFileFinding() {
    // Defensive-contract test: a null-file finding cannot reach isStillPresent in production —
    // addOpenFindings admits a finding to a cluster only when findingKey is non-null, and
    // findingKey
    // returns null for a null file, so holdableTarget's cluster members always carry a file.
    // Pinning
    // the guard directly means a future refactor that drops it is caught.
    var nullFile =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .line(1)
            .title("No file")
            .description("d")
            .suggestionOld("anchor()")
            .build();

    assertFalse(
        FollowUpAnalyzer.isStillPresent(0, nullFile, new DiffLineResolver(Map.of()), Map.of()),
        "a null-file finding cannot be placed in the diff, so it is never present");
  }

  @Test
  void unreportedUnresolvedShouldReturnEmptyForMissingInputs() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    assertTrue(
        analyzer
            .unreportedUnresolvedStatuses(
                null, List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL)
            .isEmpty());
    assertTrue(
        analyzer
            .unreportedUnresolvedStatuses(
                List.of(), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL)
            .isEmpty());
    assertTrue(
        analyzer
            .unreportedUnresolvedStatuses(
                List.of("not json"), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL)
            .isEmpty());
    assertTrue(
        analyzer
            .unreportedUnresolvedStatuses(
                List.of(PREVIOUS_JSON), List.of(), List.of(), null, BOT_ID, KnownWriters.ALL)
            .isEmpty());
    assertEquals(
        2,
        analyzer
            .unreportedUnresolvedStatuses(
                List.of(PREVIOUS_JSON), null, List.of(), resolver, BOT_ID, KnownWriters.ALL)
            .size());
  }

  @Test
  void unreportedUnresolvedShouldHoldSilentlyDroppedFindingFromAnOlderRound() {
    var prior = List.of(roundJson("src/B.java", 5, "B finding"), roundJson("src/A.java", 10, "A"));
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            prior,
            List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed B")),
            List.of(),
            resolver,
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(1, held.size());
    assertTrue(held.stream().allMatch(s -> "unresolved".equals(s.status())));
  }

  @Test
  void unreportedUnresolvedShouldNotHoldFindingResolvedInAnIntermediateRound() {
    var prior =
        List.of(
            roundJson("src/B.java", 5, "B finding", "resolved"), roundJson("src/A.java", 10, "A"));
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            prior, List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(1, held.size());
  }

  @Test
  void unreportedUnresolvedShouldReHoldAResolvedFindingOnlyWhenReRaisedAndStillPresent() {
    var round1 =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 10, "title": "T",
           "description": "d", "suggestion_old": "still_here();"}
        ]}
        """;
    var round2 =
        "{\"findings\": [], \"previous_findings_status\": [{\"id\": 1, \"status\": \"resolved\","
            + " \"note\": \"claimed fixed\"}]}";
    var round3 =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 10, "title": "T",
           "description": "d", "suggestion_old": "still_here();"}
        ]}
        """;
    var patch =
        """
        @@ -10,1 +10,1 @@
        -old();
        +still_here();
        """;
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(round3, round2, round1),
            List.of(),
            List.of(),
            resolver,
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(1, held.size());
  }

  @Test
  void unreportedUnresolvedShouldNotHoldFindingJustifiedInAnIntermediateRound() {
    var prior =
        List.of(
            roundJson("src/B.java", 5, "B finding", "justified"), roundJson("src/A.java", 10, "A"));
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            prior, List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(1, held.size());
  }

  @Test
  void unreportedUnresolvedShouldHoldOlderFindingOnlyMarkedUnresolvedThenDropped() {
    var prior =
        List.of(
            roundJson("src/B.java", 5, "B finding", "unresolved"),
            roundJson("src/A.java", 10, "A"));
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            prior,
            List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed B")),
            List.of(),
            resolver,
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(1, held.size());
  }

  @Test
  void unreportedUnresolvedShouldDeduplicateFindingCarriedAcrossRounds() {
    var prior = List.of(roundJson("src/A.java", 10, "A"), roundJson("src/A.java", 10, "A"));
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            prior, List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(1, held.size());
  }

  @Test
  void unreportedUnresolvedShouldHoldDistinctSameTitleFindingsAtDifferentLines() {
    var json =
        """
        {"findings": [
          {"risk": "medium", "file": "src/A.java", "line": 10, "title": "Dup", "description": "d"},
          {"risk": "medium", "file": "src/A.java", "line": 80, "title": "Dup", "description": "d"}
        ]}
        """;
    var resolver =
        new DiffLineResolver(
            Map.of("src/A.java", "@@ -10,1 +10,1 @@\n-o\n+n\n@@ -80,1 +80,1 @@\n-o\n+n"));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(json), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(2, held.size());
  }

  /**
   * Two findings on src/A.java sharing a title and the generic anchor {@code dangerous_call();}.
   */
  private static final String SHARED_ANCHOR_PAIR_JSON =
      """
      {"findings": [
        {"risk": "high", "file": "src/A.java", "line": 10, "title": "Dangerous call",
         "description": "d", "suggestion_old": "dangerous_call();"},
        {"risk": "high", "file": "src/A.java", "line": 90, "title": "Dangerous call",
         "description": "d", "suggestion_old": "dangerous_call();"}
      ]}
      """;

  /** Patch where the shared anchor {@code dangerous_call();} is present at both line 10 and 90. */
  private static DiffLineResolver sharedAnchorResolver() {
    return new DiffLineResolver(
        Map.of(
            "src/A.java",
            "@@ -10,1 +10,1 @@\n"
                + "-old();\n"
                + "+dangerous_call();\n"
                + "@@ -90,1 +90,1 @@\n"
                + "-old();\n"
                + "+dangerous_call();"));
  }

  @Test
  void unreportedUnresolvedShouldHoldDistinctFindingsSharingAnAnchorAtDifferentLines() {
    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(SHARED_ANCHOR_PAIR_JSON),
            List.of(),
            List.of(),
            sharedAnchorResolver(),
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(List.of(1, 2), heldIds(held));
    assertTrue(held.stream().allMatch(s -> "unresolved".equals(s.status())));
  }

  @Test
  void unreportedUnresolvedShouldResolveOnlyTheReferencedFindingWhenAnAnchorIsShared() {
    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(SHARED_ANCHOR_PAIR_JSON),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed #1")),
            List.of(),
            sharedAnchorResolver(),
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(List.of(2), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldNotHoldOlderAnchoredFindingWhoseCodeIsGone() {
    var round1 =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 42, "title": "Buggy call",
           "description": "d", "suggestion_old": "buggy_42();", "suggestion_new": ""}
        ]}
        """;
    var round2 = roundJson("src/B.java", 5, "Newer finding");
    var patchA =
        """
        @@ -38,6 +38,4 @@
         ctx_38();
         ctx_39();
        -buggy_41();
        -buggy_42();
         ctx_44();
         ctx_45();
        """;
    var resolver = new DiffLineResolver(Map.of("src/A.java", patchA, "src/B.java", patch(5)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(round2, round1), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(1, held.size());
  }

  @Test
  void unreportedUnresolvedShouldStillHoldFindingGivenAnUnrecognizedCurrentRoundVerdict() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(PREVIOUS_JSON),
            List.of(new ReviewResponse.PreviousFindingStatus(1, "pending", "in progress")),
            List.of(),
            resolver,
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(List.of(1, 2), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldHandleFindingsMissingFileOrTitleAndOutOfRangeStatus() {
    var json =
        """
        {"findings": [
          {"risk": "low", "file": null, "line": 1, "title": "no file", "description": "d"},
          {"risk": "low", "file": "src/C.java", "line": 7, "title": null, "description": "d"},
          {"risk": "medium", "file": "src/D.java", "line": 9, "title": "D finding",
           "description": "d"}
        ]}
        """;
    var resolver = new DiffLineResolver(Map.of("src/C.java", patch(7), "src/D.java", patch(9)));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(json),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "resolved", "null-file finding"),
                new ReviewResponse.PreviousFindingStatus(0, "resolved", "non-positive id"),
                new ReviewResponse.PreviousFindingStatus(99, "resolved", "out of range")),
            List.of(),
            resolver,
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(2, held.size());
    assertTrue(held.stream().allMatch(s -> "unresolved".equals(s.status())));
  }

  @Test
  void unreportedUnresolvedShouldHoldStillOpenFindingThatDriftedBeyondTolerance() {
    var json =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 10, "title": "Dangerous call",
           "description": "unsafe", "suggestion_old": "dangerous_call();",
           "suggestion_new": "safe_call();"}
        ]}
        """;
    var patch =
        """
        @@ -10,2 +30,3 @@
         keep_one();
        +inserted_line();
         dangerous_call();
        """;
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch));

    assertFalse(
        resolver
            .resolveRightSideLine("src/A.java", 10)
            .isPresent()); // old line drifted out of range
    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(json), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(1), heldIds(held));
  }

  @Test
  void unreportedUnresolvedShouldNotHoldFixedFindingWhoseContextSurvives() {
    var json =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 42, "title": "Buggy call",
           "description": "bug", "suggestion_old": "buggy_42();",
           "suggestion_new": ""}
        ]}
        """;
    var patch =
        """
        @@ -38,8 +38,4 @@
         ctx_38();
         ctx_39();
        -buggy_40();
        -buggy_41();
        -buggy_42();
        -buggy_43();
         ctx_44();
         ctx_45();
        """;
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch));

    assertTrue(
        resolver
            .resolveRightSideLine("src/A.java", 42)
            .isPresent()); // raw proxy would over-block here
    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(json), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertTrue(held.isEmpty());
  }

  @Test
  void unreportedUnresolvedShouldHoldFindingWhoseExactDiffKeyIsEmptyButVariantCarriesIt() {
    var json =
        """
        {"findings": [
          {"risk": "high", "file": "dir/Main.java", "line": 1, "title": "Dangerous call",
           "description": "unsafe", "suggestion_old": "dangerous_call()",
           "suggestion_new": "safe_call()"}
        ]}
        """;
    var deletionOnly =
        """
        @@ -1,2 +1,0 @@
        -removed_one
        -removed_two
        """;
    var variantWithAnchor =
        """
        @@ -1,0 +1,1 @@
        +dangerous_call()
        """;
    var resolver =
        new DiffLineResolver(
            Map.of("dir/Main.java", deletionOnly, "src/dir/Main.java", variantWithAnchor));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(json), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(List.of(1), heldIds(held));
  }

  @Test
  void buildPreviousFindingsContextShouldReturnEmptyForNull() {
    assertEquals("", analyzer.buildPreviousFindingsContext(null, BOT_ID));
  }

  @Test
  void buildPreviousFindingsContextShouldReturnEmptyForNullReviewBody() {
    var reviews =
        List.of(
            GitHubReviewClient.ReviewResponse.builder(1L)
                .body(null)
                .state("COMMENTED")
                .commitId("abc")
                .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                .build());

    assertEquals("", analyzer.buildPreviousFindingsContext(reviews, BOT_ID));
  }

  @Test
  void buildPreviousFindingsContextShouldReturnEmptyForEmptyList() {
    assertEquals("", analyzer.buildPreviousFindingsContext(List.of(), BOT_ID));
  }

  @Test
  void buildPreviousFindingsContextShouldReturnEmptyWhenNoBotReview() {
    var reviews =
        List.of(
            GitHubReviewClient.ReviewResponse.builder(1L)
                .body("some body")
                .state("COMMENTED")
                .commitId("abc")
                .user(new GitHubReviewClient.ReviewResponse.User("other-user"))
                .build());

    assertEquals("", analyzer.buildPreviousFindingsContext(reviews, BOT_ID));
  }

  @Test
  void buildPreviousFindingsContextShouldFindLastBotReview() {
    var reviews =
        List.of(
            GitHubReviewClient.ReviewResponse.builder(1L)
                .body("first review")
                .state("COMMENTED")
                .commitId("abc")
                .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                .build(),
            GitHubReviewClient.ReviewResponse.builder(2L)
                .body("second review body")
                .state("REQUEST_CHANGES")
                .commitId("def")
                .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                .build());

    var context = analyzer.buildPreviousFindingsContext(reviews, BOT_ID);

    assertTrue(context.contains("second review body"));
    assertFalse(context.contains("first review"));
  }

  @Test
  void structuredContextShouldNumberFindingsFromPreviousAiResponse() {
    var json =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 10,
           "title": "SQL injection", "description": "Concatenated query"},
          {"risk": "low", "file": "src/B.java", "line": 5,
           "title": "Magic number", "description": ""}
        ], "previous_findings_status": [], "summary": null}
        """;

    var context = analyzer.buildPreviousFindingsContext(json, List.of(), BOT_ID, KnownWriters.ALL);

    assertTrue(context.contains(listed(1, "HIGH", "src/A.java", 10, "SQL injection")));
    assertTrue(context.contains("Concatenated query"));
    assertTrue(context.contains(listed(2, "LOW", "src/B.java", 5, "Magic number")));
    // #1322: the key the model echoes is the one the finding's thread marker carries.
    assertTrue(
        context.contains(
            "1. (key "
                + SuggestionFormatter.findingKey("src/A.java", 10, "SQL injection")
                + ") [HIGH]"),
        context);
  }

  /** How the previous-findings section lists a finding: its number, key, risk and place (#1322). */
  private static String listed(int id, String risk, String file, int line, String title) {
    return id
        + ". (key "
        + SuggestionFormatter.findingKey(file, line, title)
        + ") ["
        + risk
        + "] "
        + file
        + ":"
        + line
        + " — "
        + title;
  }

  @Test
  void structuredContextShouldHandleFindingWithoutRiskOrDescription() {
    var json =
        """
        {"findings": [
          {"file": "src/C.java", "line": 3, "title": "Mystery issue"}
        ], "previous_findings_status": [], "summary": null}
        """;

    var context = analyzer.buildPreviousFindingsContext(json, List.of(), BOT_ID, KnownWriters.ALL);

    assertTrue(context.contains(listed(1, "UNKNOWN", "src/C.java", 3, "Mystery issue")));
    assertEquals(1, context.lines().count());
  }

  @Test
  void structuredContextShouldFallBackToBodyWhenJsonMissing() {
    var reviews =
        List.of(
            GitHubReviewClient.ReviewResponse.builder(1L)
                .body("body findings")
                .state("COMMENTED")
                .commitId("abc")
                .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                .build());

    assertTrue(
        analyzer
            .buildPreviousFindingsContext(null, reviews, BOT_ID, KnownWriters.ALL)
            .contains("body findings"));
    assertTrue(
        analyzer
            .buildPreviousFindingsContext("  ", reviews, BOT_ID, KnownWriters.ALL)
            .contains("body findings"));
  }

  @Test
  void structuredContextShouldFallBackToBodyWhenJsonInvalid() {
    var reviews =
        List.of(
            GitHubReviewClient.ReviewResponse.builder(1L)
                .body("body findings")
                .state("COMMENTED")
                .commitId("abc")
                .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                .build());

    var context =
        analyzer.buildPreviousFindingsContext("{not json", reviews, BOT_ID, KnownWriters.ALL);

    assertTrue(context.contains("body findings"));
  }

  @Test
  void structuredContextShouldFallBackWhenPreviousResponseHadNoFindings() {
    var json =
        """
        {"findings": [], "previous_findings_status": [], "summary": null}
        """;

    assertEquals(
        "", analyzer.buildPreviousFindingsContext(json, List.of(), BOT_ID, KnownWriters.ALL));
  }

  private static List<GitHubReviewClient.ReviewResponse> botReviews(String body) {
    return List.of(
        GitHubReviewClient.ReviewResponse.builder(1L)
            .body(body)
            .state("COMMENTED")
            .commitId("abc")
            .user(new GitHubReviewClient.ReviewResponse.User(BOT))
            .build());
  }

  /**
   * #455 — on PR #449 round 2 found nothing and posted the bot's own "N previous finding(s) remain
   * unresolved …" sentence as its review body; round 3's previous-findings section was that
   * sentence verbatim, under a header telling the model those were issues flagged in the previous
   * review. Neither path may hand the bot's own prose back to it: not the zero-finding round (which
   * has a persisted response and must therefore render nothing), and not the legitimate
   * no-persisted-response fallback (which must discard a body the bot generated itself).
   */
  @Test
  void previousFindingsContextShouldNeverCarryTheBotsOwnStatusBody() {
    var reviews = botReviews(ReviewResult.unresolvedPreviousMessage(1));
    var zeroFindingRound =
        """
        {"findings": [], "previous_findings_status": [], "summary": null}
        """;

    assertEquals(
        "",
        analyzer.buildPreviousFindingsContext(zeroFindingRound, reviews, BOT_ID, KnownWriters.ALL),
        "a persisted round that legitimately found nothing must render no previous findings");
    assertEquals(
        "",
        analyzer.buildPreviousFindingsContext(null, reviews, BOT_ID, KnownWriters.ALL),
        "the review-body fallback must discard a body the bot wrote about its own verdict");
  }

  /**
   * Every review body the bot generates for a no-new-findings round is its own output, so none of
   * them may be offered as a prior finding. A body it did not generate still is.
   */
  @Test
  void reviewBodyFallbackShouldDropEveryBotGeneratedBodyAndKeepTheRest() {
    assertEquals(
        "",
        analyzer.buildPreviousFindingsContext(
            botReviews(PrSummaryGenerator.ZERO_ISSUES_MESSAGE), BOT_ID));
    assertEquals(
        "",
        analyzer.buildPreviousFindingsContext(
            botReviews(ReviewResult.NO_ISSUES_CI_PENDING_LEAD_IN + "\n- Check **build** is failed"),
            BOT_ID));
    assertEquals(
        "",
        analyzer.buildPreviousFindingsContext(
            botReviews(ReviewResult.NO_ISSUES_CI_PENDING_LEAD_IN + "\n- Check **build** failed"),
            BOT_ID));
    assertEquals(
        "",
        analyzer.buildPreviousFindingsContext(
            botReviews(ReviewResult.NO_ISSUES_CI_UNREADABLE_LEAD_IN), BOT_ID));
    assertEquals(
        "",
        analyzer.buildPreviousFindingsContext(
            botReviews(ReviewResult.truncationNotice(3)), BOT_ID));
    assertEquals("", analyzer.buildPreviousFindingsContext(botReviews("   \n\n"), BOT_ID));
    assertEquals(
        "1. [HIGH] src/A.java:10 — Unsafe regex",
        analyzer.buildPreviousFindingsContext(
            botReviews("1. [HIGH] src/A.java:10 — Unsafe regex"), BOT_ID),
        "a legacy body carrying real findings is still the only context such a session has");

    var humanEcho = "No new issues in this revision, but the null check on line 12 is still wrong.";
    assertEquals(
        humanEcho,
        analyzer.buildPreviousFindingsContext(botReviews(humanEcho), BOT_ID),
        "a body that only opens like the generated sentence carries a real finding and is kept");
  }

  /**
   * The round-selection helpers are the id space every downstream consumer keys off, so an absent
   * or unreadable round must degrade to "no previous round" rather than throw mid-review. Matches
   * how the rest of this class treats absent input ({@code parsePreviousResponses(null)}, {@code
   * toStatuses(null)}).
   */
  @Test
  void effectivePreviousRoundHelpersShouldTreatAbsentRoundsAsNoPreviousRound() {
    assertEquals(-1, FollowUpAnalyzer.effectivePreviousRoundIndex(null));
    assertTrue(FollowUpAnalyzer.effectivePreviousFindings(null).isEmpty());

    var rounds = new ArrayList<ReviewResponse>();
    rounds.add(null);
    rounds.add(analyzer.parseResponse(PREVIOUS_JSON));
    assertEquals(
        1,
        FollowUpAnalyzer.effectivePreviousRoundIndex(rounds),
        "an unreadable slot is skipped, not mistaken for the round that raised findings");
    assertEquals("src/A.java", FollowUpAnalyzer.effectivePreviousFindings(rounds).get(0).file());
  }

  /**
   * #455 — the review-body fallback is gated on whether the bot persisted a response at all, and
   * {@link FollowUpAnalyzer#isPersistedResponse} is the discriminator. A missing or unparseable
   * response is not persisted; a round that legitimately found nothing is, even though the two
   * carry identical (empty) findings.
   */
  @Test
  void isPersistedResponseShouldSeparateAStoredRoundFromAMissingOne() {
    assertFalse(FollowUpAnalyzer.isPersistedResponse(null));
    assertFalse(FollowUpAnalyzer.isPersistedResponse(analyzer.parseResponse(null)));
    assertFalse(FollowUpAnalyzer.isPersistedResponse(analyzer.parseResponse("   ")));
    assertFalse(
        FollowUpAnalyzer.isPersistedResponse(analyzer.parseResponse("{not json")),
        "an unparseable response is the same absence as a missing one");
    assertTrue(
        FollowUpAnalyzer.isPersistedResponse(
            analyzer.parseResponse(
                "{\"findings\":[],\"previous_findings_status\":[],\"summary\":null}")),
        "a round that legitimately found nothing did persist a response");
  }

  /**
   * #1323: the summary call is no longer asked for its totals, so a stored round may lack them,
   * while a round stored before still carries the model's. Both read back with their overview.
   */
  @Test
  void aStoredSummaryReadsBackWithOrWithoutItsCountFields() {
    var old =
        analyzer.parseResponse(
            "{\"findings\":[],\"previous_findings_status\":[],\"summary\":{\"total_findings\":3,"
                + "\"critical\":0,\"high\":1,\"medium\":2,\"low\":0,\"overall_assessment\":\"ok\","
                + "\"pr_purpose\":\"Adds a cache.\"}}");
    var current =
        analyzer.parseResponse(
            "{\"findings\":[],\"previous_findings_status\":[],\"summary\":{"
                + "\"overall_assessment\":\"ok\",\"pr_purpose\":\"Adds a cache.\"}}");

    assertEquals(3, old.summary().totalFindings());
    assertEquals(2, old.summary().medium());
    assertEquals("Adds a cache.", old.summary().prPurpose());
    assertEquals(0, current.summary().totalFindings());
    assertEquals("Adds a cache.", current.summary().prPurpose());
  }

  @Test
  void toStatusesShouldReturnEmptyForNull() {
    assertTrue(analyzer.toStatuses(null).isEmpty());
  }

  @Test
  void toStatusesShouldConvertAllStatuses() {
    var aiStatuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "resolved", "Fixed"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "Still broken"),
            new ReviewResponse.PreviousFindingStatus(3, "justified", "Known limitation"));

    var statuses = analyzer.toStatuses(aiStatuses);

    assertEquals(3, statuses.size());
    assertEquals(1, statuses.get(0).id());
    assertEquals("resolved", statuses.get(0).status());
    assertEquals("Fixed", statuses.get(0).note());
    assertEquals(2, statuses.get(1).id());
    assertEquals("unresolved", statuses.get(1).status());
    assertEquals("Still broken", statuses.get(1).note());
    assertEquals("justified", statuses.get(2).status());
  }

  @Test
  void toStatusesShouldDropUnrecognizedStatuses() {
    var aiStatuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "wontfix", "nope"),
            new ReviewResponse.PreviousFindingStatus(2, "Resolved", "fixed"),
            new ReviewResponse.PreviousFindingStatus(3, "", "blank"),
            new ReviewResponse.PreviousFindingStatus(4, null, "missing"));

    var statuses = analyzer.toStatuses(aiStatuses);

    assertEquals(1, statuses.size());
    assertEquals(2, statuses.get(0).id());
    assertEquals("Resolved", statuses.get(0).status());
  }

  @Test
  void hasUnresolvedShouldReturnTrueWhenUnresolvedPresent() {
    var statuses =
        List.of(
            new ReviewResult.PreviousFindingStatus(1, "resolved", "done"),
            new ReviewResult.PreviousFindingStatus(2, "unresolved", "still there"));

    assertTrue(analyzer.hasUnresolved(statuses));
  }

  @Test
  void hasUnresolvedShouldReturnFalseWhenNoUnresolved() {
    var statuses =
        List.of(
            new ReviewResult.PreviousFindingStatus(1, "resolved", "done"),
            new ReviewResult.PreviousFindingStatus(2, "justified", "known"));

    assertFalse(analyzer.hasUnresolved(statuses));
  }

  @Test
  void hasUnresolvedShouldReturnFalseForEmptyList() {
    assertFalse(analyzer.hasUnresolved(List.of()));
  }

  @Test
  void unreportedUnresolvedShouldHoldEachStoredCopyOfADriftedReRaise() {
    // Each stored copy was posted in its own round and is open on its own: two entries. They used
    // to be held as one, the open set then depending on which copy a round reported on.
    var round1 =
        """
        {"findings": [
          {"risk": "medium", "file": "src/A.java", "line": 10, "title": "SQL injection in query",
           "description": "The query concatenates user input directly without sanitization",
           "suggestion_old": "query = \\"SELECT * FROM users WHERE id = \\" + id;"}
        ]}
        """;
    var round2 =
        """
        {"findings": [
          {"risk": "medium", "file": "src/A.java", "line": 32, "title": "SQL injection in database query",
           "description": "The database query concatenates user input directly without sanitization",
           "suggestion_old": "query = \\"SELECT * FROM users WHERE id = \\" + id;"}
        ]}
        """;
    var resolver =
        new DiffLineResolver(
            Map.of(
                "src/A.java",
                "@@ -10,1 +10,1 @@\n"
                    + "-old1\n"
                    + "+query = \"SELECT * FROM users WHERE id = \" + id;\n"
                    + "@@ -32,1 +32,1 @@\n"
                    + "-old2\n"
                    + "+query = \"SELECT * FROM users WHERE id = \" + id;\n"));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(round2, round1), List.of(), List.of(), resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(2, held.size());
    assertTrue(held.stream().allMatch(status -> "unresolved".equals(status.status())));
  }

  @Test
  void aReplyOnOneCopysThreadLeavesTheOtherCopyHeld() {
    // The reply settles the thread it was written on. The copy a later round raised has no reply,
    // so it stays held; held as one, a reply on either thread cleared both.
    var round1 =
        """
        {"findings": [
          {"risk": "medium", "file": "src/A.java", "line": 10, "title": "SQL injection in query",
           "description": "The query concatenates user input directly without sanitization",
           "suggestion_old": "query = \\"SELECT * FROM users WHERE id = \\" + id;"}
        ]}
        """;
    var round2 =
        """
        {"findings": [
          {"risk": "medium", "file": "src/A.java", "line": 32, "title": "SQL injection in database query",
           "description": "The database query concatenates user input directly without sanitization",
           "suggestion_old": "query = \\"SELECT * FROM users WHERE id = \\" + id;"}
        ]}
        """;
    var comments =
        List.of(
            comment(100L, null, "src/A.java", "SQL injection in query", BOT),
            comment(101L, 100L, "src/A.java", "intentional", "maintainer"));

    var resolver =
        new DiffLineResolver(
            Map.of(
                "src/A.java",
                "@@ -10,1 +10,1 @@\n"
                    + "-old1\n"
                    + "+query = \"SELECT * FROM users WHERE id = \" + id;\n"
                    + "@@ -32,1 +32,1 @@\n"
                    + "-old2\n"
                    + "+query = \"SELECT * FROM users WHERE id = \" + id;\n"));

    var held =
        analyzer.unreportedUnresolvedStatuses(
            List.of(round2, round1), List.of(), comments, resolver, BOT_ID, KnownWriters.ALL);

    assertEquals(1, held.size());
    assertEquals("unresolved", held.get(0).status());
    assertEquals("SQL injection in database query", held.get(0).earlierRound().finding().title());
  }

  // --- recheckDeclines: a maintainer's decline is a claim to verify, not ground truth (#169) ---

  private static final String PAUSE_FILE =
      "src/main/java/dev/thiagogonzaga/thrillhousebot/webhook/PrPauseService.java";

  private static final String RACE_TITLE =
      "Race condition in pause() can cause a UniqueConstraint violation under concurrent webhooks";

  /** The dogfood prior finding from PR #160 — correct, low confidence, "verify before acting". */
  private static final List<ReviewResponse.Finding> RACE_PREVIOUS =
      List.of(
          ReviewResponse.Finding.builder()
              .risk("medium")
              .confidence("low")
              .file(PAUSE_FILE)
              .line(60)
              .title(RACE_TITLE)
              .description(
                  "pause() checks for an existing PausedPr and then inserts one; two deliveries can"
                      + " both pass the check before either inserts.")
              .build());

  /**
   * The same PR's command path: every command is handed to the shared review executor, so the
   * "single call site, runs after the ack" premise does not serialize anything.
   */
  private static final String DISPATCHING_DIFF =
      """
      diff --git a/src/main/java/dev/thiagogonzaga/thrillhousebot/webhook/CommentCommandService.java
      @@ -130,7 +130,9 @@ public class CommentCommandService {
      +  private void dispatch(CommandContext ctx) {
      +    executor.execute(() -> execute(ctx));
      +  }
      """;

  private static List<GitHubReviewClient.PullRequestComment> raceThread(String... humanReplies) {
    var comments = new java.util.ArrayList<GitHubReviewClient.PullRequestComment>();
    comments.add(comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT));
    for (var i = 0; i < humanReplies.length; i++) {
      comments.add(comment(701L + i, 700L, PAUSE_FILE, humanReplies[i], "maintainer"));
    }
    return List.copyOf(comments);
  }

  private static List<ReviewResponse.PreviousFindingStatus> justified() {
    return List.of(
        new ReviewResponse.PreviousFindingStatus(
            1, "justified", "maintainer says the path cannot run concurrently"));
  }

  @Test
  void recheckShouldReopenDeclineWhoseAsyncAfterAckPremiseTheReviewedCodeContradicts() {
    var comments =
        raceThread(
            "Not changed — pause() is only ever called from the /pause command path, which runs"
                + " asynchronously on the review executor after the webhook has returned 200.");

    var rechecked =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            justified(),
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals(1, rechecked.size());
    assertEquals(
        "unresolved",
        rechecked.get(0).status(),
        "a decline the reviewed code contradicts must not be recorded justified");
    assertTrue(
        rechecked.get(0).note().contains("only ever called from"),
        "the note must quote the maintainer's claim, was: " + rechecked.get(0).note());
    assertTrue(
        rechecked.get(0).note().contains("executor.execute(() -> execute(ctx));"),
        "the note must quote the contradicting line, was: " + rechecked.get(0).note());
  }

  @Test
  void recheckShouldIgnoreARebuttalFromANonWriteAuthor() {
    // The only reply is a fork-PR author's (author_association CONTRIBUTOR), not a maintainer's.
    // Its text must not drive the decline override, and it must not close the finding either:
    // the model read it as a decline, but nobody with write access declined anything.
    var comments =
        List.of(
            comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT),
            comment(
                701L,
                700L,
                PAUSE_FILE,
                "Not changed — pause() is only ever called from the /pause command path, which runs"
                    + " asynchronously on the review executor after the webhook has returned 200.",
                "fork-author",
                "CONTRIBUTOR"));

    var rechecked =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            justified(),
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals(
        "unresolved",
        rechecked.get(0).status(),
        "a reply from an author without write access must not close the finding");
    assertEquals(
        RebuttalContradiction.unconfirmedDeclineNote(RACE_PREVIOUS.get(0), BOT_ID),
        rechecked.get(0).note(),
        "and its text is not weighed as a maintainer's rebuttal");
  }

  @Test
  void recheckShouldKeepDeclineThatRestsOnStyleOrIntent() {
    var comments =
        raceThread("Intentional — this is the house style for command handlers. Not changing it.");

    var rechecked =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            justified(),
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals(
        "justified",
        rechecked.get(0).status(),
        "a rebuttal that is not refutable from the code must be respected");
  }

  @Test
  void recheckShouldDeferOnceTheMaintainerHasAnsweredTwice() {
    var comments =
        raceThread(
            "Not changed — pause() is only ever called from the /pause command path, which runs"
                + " asynchronously on the review executor after the webhook has returned 200.",
            "Still no — I looked, the executor never runs two of these for one PR.");

    var rechecked =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            justified(),
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals(
        "justified",
        rechecked.get(0).status(),
        "a second maintainer reply answers the push-back and always wins");
  }

  @Test
  void recheckShouldBeDisabledByConfig() {
    var disabled = new FollowUpAnalyzer(TestMappers.strict(), false);
    var comments =
        raceThread(
            "Not changed — pause() is only ever called from the /pause command path, which runs"
                + " asynchronously on the review executor after the webhook has returned 200.");

    var rechecked =
        disabled.recheckDeclines(
            RACE_PREVIOUS,
            justified(),
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals("justified", rechecked.get(0).status());
  }

  @Test
  void recheckShouldKeepTheVerdictOfNonJustifiedStatusesAndLeaveUnmatchableInputsAlone() {
    var unresolved =
        List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"));
    var comments =
        raceThread(
            "Not changed — pause() is only ever called from the /pause command path, which runs"
                + " asynchronously on the review executor after the webhook has returned 200.");

    // The re-check leaves the model's unresolved verdict as it is; only its note is put under the
    // reply lead-in, so the review body explains why the reply did not settle it (#963).
    var kept =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            unresolved,
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);
    assertEquals(1, kept.size());
    assertEquals("unresolved", kept.get(0).status());
    assertEquals(
        RebuttalContradiction.unsettledReplyNote("still there", BOT_ID), kept.get(0).note());
    // No thread at all: nobody with write access declined it, so it does not stand.
    assertEquals(
        "unresolved",
        analyzer
            .recheckDeclines(
                RACE_PREVIOUS,
                justified(),
                List.of(),
                List.of(),
                BOT_ID,
                KnownWriters.ALL,
                () -> DISPATCHING_DIFF)
            .get(0)
            .status());
    // No reviewed code to check the rebuttal against.
    assertEquals(
        "justified",
        analyzer
            .recheckDeclines(
                RACE_PREVIOUS, justified(), comments, List.of(), BOT_ID, KnownWriters.ALL, () -> "")
            .get(0)
            .status());
    // Status id outside the prior round.
    var outOfRange =
        List.of(new ReviewResponse.PreviousFindingStatus(9, "justified", "no such finding"));
    assertEquals(
        outOfRange,
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            outOfRange,
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF));
    assertTrue(
        analyzer
            .recheckDeclines(
                RACE_PREVIOUS, null, comments, List.of(), BOT_ID, KnownWriters.ALL, null)
            .isEmpty());
  }

  /**
   * Each way the re-check can find nothing to work with. Every one must hand the statuses back
   * exactly as the model reported them — the conservative outcome — and none may reach the matcher.
   */
  static Stream<Arguments> recheckNoOpInputs() {
    var thread =
        raceThread(
            "Not changed — pause() is only ever called from the /pause command path, which runs"
                + " asynchronously on the review executor after the webhook has returned 200.");
    return Stream.of(
        arguments(
            "no statuses at all", RACE_PREVIOUS, List.of(), thread, supplier(DISPATCHING_DIFF)),
        arguments("no prior round", null, justified(), thread, supplier(DISPATCHING_DIFF)),
        arguments("empty prior round", List.of(), justified(), thread, supplier(DISPATCHING_DIFF)),
        arguments("no code supplier", RACE_PREVIOUS, justified(), thread, null),
        arguments("supplier yields null", RACE_PREVIOUS, justified(), thread, supplier(null)),
        arguments("supplier yields blank", RACE_PREVIOUS, justified(), thread, supplier("   \n")),
        arguments(
            "id below the prior round",
            RACE_PREVIOUS,
            List.of(new ReviewResponse.PreviousFindingStatus(0, "justified", "bad id")),
            thread,
            supplier(DISPATCHING_DIFF)));
  }

  /** The thread inputs under which nobody with write access can be behind a decline. */
  static Stream<Arguments> noMaintainerBehindTheDecline() {
    return Stream.of(
        arguments("no inline comments", null),
        arguments("no thread for the finding", List.of()),
        arguments(
            "only another finding's thread",
            List.of(comment(900L, null, "src/Unrelated.java", "**LOW — something else**", BOT))),
        arguments(
            "a thread nobody replied on",
            List.of(comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT))),
        arguments(
            "only the bot replied",
            List.of(
                comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT),
                comment(701L, 700L, PAUSE_FILE, "Intentional, not changing it.", BOT))),
        arguments(
            "a reply with no body from a maintainer",
            List.of(
                comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT),
                comment(701L, 700L, PAUSE_FILE, "  ", "maintainer"))),
        arguments(
            "a reply from the pull request's author",
            List.of(
                comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT),
                comment(
                    701L,
                    700L,
                    PAUSE_FILE,
                    "Intentional, this is the house style. Not changing it.",
                    "fork-author",
                    "CONTRIBUTOR"))),
        arguments(
            "a reply from an organization member whose write access was not confirmed",
            List.of(
                comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT),
                comment(
                    701L,
                    700L,
                    PAUSE_FILE,
                    "Intentional, this is the house style. Not changing it.",
                    "read-only-member",
                    "MEMBER"))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("noMaintainerBehindTheDecline")
  void aJustifiedWithNoWriteAccessReplyOnItsThreadGoesBackToUnresolved(
      String name, List<GitHubReviewClient.PullRequestComment> comments) {
    var rechecked =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            justified(),
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals(1, rechecked.size(), name);
    assertEquals("unresolved", rechecked.get(0).status(), name);
    assertEquals(
        RebuttalContradiction.unconfirmedDeclineNote(RACE_PREVIOUS.get(0), BOT_ID),
        rechecked.get(0).note(),
        name);
    assertTrue(
        analyzer.hasUnresolved(
            rechecked.stream()
                .map(s -> new ReviewResult.PreviousFindingStatus(s.id(), s.status(), s.note()))
                .toList()),
        "the finding holds the approval: " + name);
  }

  @Test
  void aJustifiedNobodyConfirmedStaysOpenWithTheRecheckDisabledAndNoReviewedCode() {
    var comments =
        List.of(
            comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT),
            comment(701L, 700L, PAUSE_FILE, "Won't fix, by design.", "fork-author", "CONTRIBUTOR"));
    var recheckOff = new FollowUpAnalyzer(TestMappers.strict(), false);

    for (Supplier<String> code : List.<Supplier<String>>of(() -> DISPATCHING_DIFF, () -> "")) {
      assertEquals(
          "unresolved",
          recheckOff
              .recheckDeclines(
                  RACE_PREVIOUS, justified(), comments, List.of(), BOT_ID, KnownWriters.ALL, code)
              .get(0)
              .status(),
          "who declined is asked whether or not the reason is re-checked");
    }
    assertEquals(
        "unresolved",
        recheckOff
            .recheckDeclines(
                RACE_PREVIOUS, justified(), comments, List.of(), BOT_ID, KnownWriters.ALL, null)
            .get(0)
            .status());
  }

  @Test
  void aJustifiedStandsOnceAConfirmedWriterRepliesOnTheThread() {
    var comments =
        List.of(
            comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT),
            comment(701L, 700L, PAUSE_FILE, "Won't fix, by design.", "fork-author", "CONTRIBUTOR"),
            comment(702L, 700L, PAUSE_FILE, "Agreed, accepted risk.", "maintainer", "MEMBER"));

    assertEquals(
        justified(),
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            justified(),
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF));
    // The same thread, in a review that could confirm nobody: the member's reply counts for
    // nothing either, and the finding stays open.
    assertEquals(
        "unresolved",
        analyzer
            .recheckDeclines(
                RACE_PREVIOUS,
                justified(),
                comments,
                List.of(),
                BOT_ID,
                VerifiedWriters.none(),
                () -> DISPATCHING_DIFF)
            .get(0)
            .status());
  }

  @Test
  void aJustifiedNobodyRepliedToStandsOnlyThroughAConfirmedWritersConversationDecline() {
    var forkReply =
        List.of(
            comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT),
            comment(701L, 700L, PAUSE_FILE, "Won't fix, by design.", "fork-author", "CONTRIBUTOR"));
    var decline = DECLINES_RACE + "\n\nAccepted risk for this release.";

    var byMaintainer =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            justified(),
            forkReply,
            List.of(declines(901L, decline)),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);
    assertEquals("justified", byMaintainer.get(0).status());
    assertEquals(FollowUpAnalyzer.conversationDeclinedNote(BOT_ID), byMaintainer.get(0).note());

    var byUnconfirmedMember =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            justified(),
            forkReply,
            List.of(
                IssueComments.of(
                    901L,
                    decline,
                    new GitHubReviewClient.ReviewResponse.User("read-only-member"),
                    "MEMBER")),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);
    assertEquals("unresolved", byUnconfirmedMember.get(0).status());
  }

  @Test
  void aStatusThatNamesNoFindingOfThePreviousRoundIsLeftAsReported() {
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(0, "justified", "below the round"),
            new ReviewResponse.PreviousFindingStatus(9, "justified", "past the round"),
            new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"));

    assertEquals(
        statuses,
        FollowUpAnalyzer.withoutUnconfirmedDeclines(
            RACE_PREVIOUS, statuses, List.of(), BOT_ID, VerifiedWriters.none()),
        "an id outside the round names nothing, and a resolved is not a decline");
    var noDecline = unresolvedRace();
    assertSame(
        noDecline,
        FollowUpAnalyzer.withoutUnconfirmedDeclines(
            RACE_PREVIOUS, noDecline, List.of(), BOT_ID, VerifiedWriters.none()));
    var reported = justified();
    assertSame(
        reported,
        FollowUpAnalyzer.withoutUnconfirmedDeclines(
            null, reported, List.of(), BOT_ID, VerifiedWriters.none()),
        "no stored round to map ids onto");
  }

  private static Supplier<String> supplier(String value) {
    return () -> value;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recheckNoOpInputs")
  void recheckShouldReturnStatusesUntouchedWhenThereIsNothingToVerify(
      String name,
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      List<GitHubReviewClient.PullRequestComment> comments,
      Supplier<String> code) {
    assertEquals(
        statuses,
        analyzer.recheckDeclines(
            previous, statuses, comments, List.of(), BOT_ID, KnownWriters.ALL, code),
        "the decline must survive untouched when the re-check has nothing to verify: " + name);
  }

  @Test
  void recheckShouldOnlyRewriteTheDeclinedEntryOfAMixedStatusList() {
    var twoFindings =
        List.of(
            RACE_PREVIOUS.get(0),
            ReviewResponse.Finding.builder()
                .risk("low")
                .confidence("high")
                .file("src/B.java")
                .line(5)
                .title("Missing null check")
                .description("may NPE")
                .build());
    var mixed =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "justified", "cannot run concurrently"),
            new ReviewResponse.PreviousFindingStatus(2, "resolved", "fixed in abc123"));
    var comments =
        raceThread(
            "Not changed — pause() is only ever called from the /pause command path, which runs"
                + " asynchronously on the review executor after the webhook has returned 200.");

    var rechecked =
        analyzer.recheckDeclines(
            twoFindings,
            mixed,
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals("unresolved", rechecked.get(0).status());
    assertEquals(
        mixed.get(1),
        rechecked.get(1),
        "a non-declined status must pass through the re-check byte for byte");
  }

  @Test
  void recheckShouldIgnoreBotAnonymousAndEmptyRepliesWhenCountingTheRebuttal() {
    // Only ONE real maintainer reply is present; the bot's own follow-up, an author-less reply and
    // the body-less ones (null, blank) must not count as a second human answer that would end the
    // re-check.
    var comments =
        List.of(
            comment(700L, null, PAUSE_FILE, "**MEDIUM — " + RACE_TITLE + "**", BOT),
            comment(
                701L,
                700L,
                PAUSE_FILE,
                "Not changed — pause() is only ever called from the /pause command path, which"
                    + " runs asynchronously on the review executor after the webhook has returned"
                    + " 200.",
                "maintainer"),
            comment(702L, 700L, PAUSE_FILE, "Thanks, noted.", BOT),
            GitHubReviewClient.PullRequestComment.builder(703L)
                .inReplyToId(700L)
                .path(PAUSE_FILE)
                .body("anonymous reply")
                .user(null)
                .build(),
            comment(704L, 700L, PAUSE_FILE, "   ", "maintainer"),
            comment(705L, 700L, PAUSE_FILE, null, "maintainer"),
            comment(706L, 800L, PAUSE_FILE, "reply on a different thread", "maintainer"));

    var rechecked =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            justified(),
            comments,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals(
        "unresolved",
        rechecked.get(0).status(),
        "bot, author-less, body-less and other-thread replies are not the maintainer answering"
            + " the push-back");
  }

  @Test
  void injectedAnalyzerShouldTakeTheRecheckFlagFromConfig() {
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(review.declineRecheckEnabled()).thenReturn(false);
    var config = mock(ThrillhouseConfig.class);
    when(config.review()).thenReturn(review);
    var comments =
        raceThread(
            "Not changed — pause() is only ever called from the /pause command path, which runs"
                + " asynchronously on the review executor after the webhook has returned 200.");

    var configured = new FollowUpAnalyzer(TestMappers.strict(), config);

    assertEquals(
        "justified",
        configured
            .recheckDeclines(
                RACE_PREVIOUS,
                justified(),
                comments,
                List.of(),
                BOT_ID,
                KnownWriters.ALL,
                () -> DISPATCHING_DIFF)
            .get(0)
            .status(),
        "the injected constructor must honour thrillhousebot.review.decline-recheck-enabled");
  }

  // ---------------------------------------------------------------------------------------------
  // #548 — a finding that never posted inline has no review thread, so the reply hatch (#133/#142)
  // cannot reach it. The PR conversation is its only escape. Over-clearing is the dangerous
  // direction, so each case below pins one leg of the recognition.
  // ---------------------------------------------------------------------------------------------

  /** Names the first PREVIOUS_JSON finding exactly as the summary prints it. */
  private static final String CLEARS_FINDING_ONE =
      "@thrillhousebot resolved `src/A.java:10` — SQL injection (fixed in abc123)";

  // --- recheckDeclines: a decline written on the PR conversation, for a finding with no thread
  // (#709) ---

  private static final String RACE_LOCATOR = PAUSE_FILE + ":60";

  /** The documented directive line, naming the race finding the way the summary prints it. */
  private static final String DECLINES_RACE =
      "@thrillhousebot declined `" + RACE_LOCATOR + "` — " + RACE_TITLE;

  /** The dogfood rebuttal from PR #160, whose premise {@link #DISPATCHING_DIFF} contradicts. */
  private static final String ASYNC_AFTER_ACK =
      "Not changed — pause() is only ever called from the /pause command path, which runs"
          + " asynchronously on the review executor after the webhook has returned 200.";

  private static List<ReviewResponse.PreviousFindingStatus> unresolvedRace() {
    return List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"));
  }

  private static GitHubCommentClient.IssueComment declines(long id, String body) {
    return IssueComments.of(
        id, body, new GitHubReviewClient.ReviewResponse.User("maintainer"), "MEMBER");
  }

  /** A single-comment conversation declining the race finding with {@code reason} below it. */
  private static List<GitHubCommentClient.IssueComment> declinesRace(String reason) {
    return List.of(declines(901L, DECLINES_RACE + "\n\n" + reason));
  }

  /** The re-check over the thread-less race finding: no inline comments, only the conversation. */
  private List<ReviewResponse.PreviousFindingStatus> conversationRecheck(
      List<GitHubCommentClient.IssueComment> conversation) {
    return analyzer.recheckDeclines(
        RACE_PREVIOUS,
        unresolvedRace(),
        List.of(),
        conversation,
        BOT_ID,
        KnownWriters.ALL,
        () -> DISPATCHING_DIFF);
  }

  @Test
  void conversationDeclineShouldBeReopenedWhenTheReviewedCodeContradictsItsReason() {
    var rechecked = conversationRecheck(declinesRace(ASYNC_AFTER_ACK));

    assertEquals(1, rechecked.size());
    assertEquals(
        "unresolved",
        rechecked.get(0).status(),
        "a conversation decline the reviewed code contradicts must not be recorded justified");
    var note = rechecked.get(0).note();
    assertTrue(note.startsWith(RebuttalContradiction.NOTE_LEAD_IN), note);
    assertTrue(note.contains("only ever called from"), "the note must quote the claim: " + note);
    assertTrue(
        note.contains("executor.execute(() -> execute(ctx));"),
        "the note must quote the contradicting line: " + note);
    assertTrue(
        note.contains("A second `@thrillhousebot declined` comment naming this finding"),
        "a finding with no thread must be told which reply ends the re-check: " + note);
  }

  /**
   * The hint after a reopened conversation decline is a code span, and the note before it quotes
   * the maintainer's claim and the contradicting code line. A backtick either one leaves open would
   * pair with the hint's own, and the review body would post the directive's mention guarded, not
   * as the command it names.
   */
  @ParameterizedTest
  @MethodSource("openBackticksBeforeTheConversationHint")
  void aBacktickTheNoteQuotesLeavesOpenDoesNotTakeTheConversationHintOutOfItsCodeSpan(
      String reason, String reviewedCode) {
    var rechecked =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            unresolvedRace(),
            List.of(),
            declinesRace(reason),
            BOT_ID,
            KnownWriters.ALL,
            () -> reviewedCode);

    var note = rechecked.get(0).note();
    assertEquals("unresolved", rechecked.get(0).status(), note);
    var posted = MarkdownSafe.prose(note);
    assertTrue(
        posted.endsWith(
            " A second `@thrillhousebot declined` comment naming this finding is that reply."),
        posted);
    assertFalse(posted.contains("@" + MarkdownProse.MENTION_GUARD + "thrillhousebot"), posted);
  }

  static Stream<Arguments> openBackticksBeforeTheConversationHint() {
    var openClaim = ASYNC_AFTER_ACK.replace("the /pause command path", "the `/pause command path");
    var openLine = DISPATCHING_DIFF.replace("execute(ctx));", "execute(`ctx));");
    return Stream.of(
        arguments(openClaim, DISPATCHING_DIFF),
        arguments(ASYNC_AFTER_ACK, openLine),
        arguments(openClaim, openLine));
  }

  @Test
  void conversationDeclineShouldBeRecordedJustifiedWhenTheCodeDoesNotContradictIt() {
    var rechecked =
        conversationRecheck(
            declinesRace(
                "Accepted risk: the unique constraint makes the second insert fail loudly, and"
                    + " the webhook is retried by GitHub."));

    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(
                1, "justified", FollowUpAnalyzer.conversationDeclinedNote(BOT_ID))),
        rechecked);
  }

  @Test
  void conversationDeclineShouldDeferOnceTheMaintainerHasDeclinedTwice() {
    var twice =
        List.of(
            declines(901L, DECLINES_RACE + "\n\n" + ASYNC_AFTER_ACK),
            declines(
                902L,
                DECLINES_RACE + "\n\nStill no — the executor never runs two of these for one PR."));

    var rechecked = conversationRecheck(twice);

    assertEquals(
        "justified",
        rechecked.get(0).status(),
        "a second directive answers the push-back and always wins, like a second thread reply");
  }

  @Test
  void conversationDeclineShouldBeRecordedJustifiedWhenTheRecheckIsDisabled() {
    var disabled = new FollowUpAnalyzer(TestMappers.strict(), false);

    var rechecked =
        disabled.recheckDeclines(
            RACE_PREVIOUS,
            unresolvedRace(),
            List.of(),
            declinesRace(ASYNC_AFTER_ACK),
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals("justified", rechecked.get(0).status());
    assertEquals(FollowUpAnalyzer.conversationDeclinedNote(BOT_ID), rechecked.get(0).note());
  }

  /**
   * With nothing to check the reason against the decline is trusted, the same outcome the thread
   * path gives a {@code justified} it cannot verify — not the untouched {@code unresolved}, which
   * would leave the maintainer's decision unapplied.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("noReviewedCode")
  void conversationDeclineShouldTrustTheMaintainerWhenThereIsNoCodeToCheckAgainst(
      String name, Supplier<String> code) {
    var rechecked =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            unresolvedRace(),
            List.of(),
            declinesRace(ASYNC_AFTER_ACK),
            BOT_ID,
            KnownWriters.ALL,
            code);

    assertEquals("justified", rechecked.get(0).status(), name);
  }

  static Stream<Arguments> noReviewedCode() {
    return Stream.of(
        arguments("no code supplier", null),
        arguments("supplier yields null", supplier(null)),
        arguments("supplier yields blank", supplier("  \n")));
  }

  /**
   * The directive line names the finding by the bot's own title, which is not the maintainer's
   * premise. A title that happens to state a no-concurrency phrase must not be read back as the
   * reason and contradicted by the very code it describes.
   */
  @Test
  void conversationDeclineShouldNotReadTheDirectiveLineAsTheReason() {
    var titleStatesTheClaim =
        List.of(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file(PAUSE_FILE)
                .line(60)
                .title("Race in pause(): the check-then-insert is only ever called from webhooks")
                .description("two deliveries can both pass the check before either inserts")
                .build());
    var directiveOnly =
        List.of(
            declines(
                901L,
                "@thrillhousebot declined `"
                    + RACE_LOCATOR
                    + "` — Race in pause(): the check-then-insert is only ever called from"
                    + " webhooks"));

    var rechecked =
        analyzer.recheckDeclines(
            titleStatesTheClaim,
            unresolvedRace(),
            List.of(),
            directiveOnly,
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals("justified", rechecked.get(0).status());
  }

  @Test
  void conversationDeclinesShouldScopeEachReasonToTheLinesBelowItsDirective() {
    var body =
        """
        Looked at both again.

        @thrillhousebot declined `src/A.java:10` — SQL injection
        The column name comes from an allow-list.

        Docs say to write `@thrillhousebot declined path:line — title`, which this does.
        > @thrillhousebot declined `src/C.java:1` — quoted, so it is no directive
        @thrillhousebot declined `src/B.java:5` — Missing null check
        The caller null-checks; this is a private helper.
        """;

    var declines = FollowUpAnalyzer.conversationDeclines(body, BOT_ID);

    assertEquals(2, declines.size(), declines.toString());
    assertEquals(
        "@thrillhousebot declined `src/A.java:10` — SQL injection", declines.get(0).naming());
    assertEquals(
        """
        The column name comes from an allow-list.

        Docs say to write `@thrillhousebot declined path:line — title`, which this does.
        > @thrillhousebot declined `src/C.java:1` — quoted, so it is no directive\
        """,
        declines.get(0).reason(),
        "the preamble is nobody's reason; quoted forms neither split a reason nor count");
    assertEquals(
        "@thrillhousebot declined `src/B.java:5` — Missing null check", declines.get(1).naming());
    assertEquals("The caller null-checks; this is a private helper.", declines.get(1).reason());
  }

  /**
   * The separator between the mention and the word admits a line feed, so a directive can span two
   * lines. Both are the directive's: the title on the second line is the bot's text, never the
   * maintainer's reason, whichever line it lands on.
   */
  @Test
  void conversationDeclinesShouldKeepATitleOffTheReasonWhenTheDirectiveWrapsALine() {
    var body =
        """
        @thrillhousebot
        declined `src/A.java:10` — only ever called from one place

        It is fine.\
        """;

    var declines = FollowUpAnalyzer.conversationDeclines(body, BOT_ID);

    assertEquals(1, declines.size());
    assertEquals(
        "@thrillhousebot\ndeclined `src/A.java:10` — only ever called from one place",
        declines.get(0).naming());
    assertEquals("It is fine.", declines.get(0).reason());
  }

  /**
   * The other plausible wrap: after the word, with the {@code path:line} and title on the next
   * line, blank lines or not. That line is the directive's, so the naming reads it and the reason
   * starts below it; the acknowledgement already saw the locator, and the review must agree.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("wrapsAfterTheWord")
  void conversationDeclinesShouldReadANamingWrappedAfterTheWord(
      String name, String body, String naming, String reason) {
    var declines = FollowUpAnalyzer.conversationDeclines(body, BOT_ID);

    assertEquals(List.of(new FollowUpAnalyzer.ConversationDecline(naming, reason)), declines, name);
  }

  /**
   * #823 review: line numbers come from an index built once per comment rather than a count from
   * the start of the body per directive. A directive far down a long comment, after a wrapped one
   * and on the line straight after another, still reads its own naming and its own reason.
   */
  @Test
  void conversationDeclinesShouldMapDirectivesDeepInALongCommentToTheirOwnLines() {
    var filler = "context line\n".repeat(400);
    var body =
        filler
            + "@thrillhousebot declined\n`src/A.java:10` — SQL injection\nfirst reason\n"
            + filler
            + "@thrillhousebot declined `src/B.java:5` — Missing null check\nsecond reason\n"
            + "@thrillhousebot declined `src/C.java:7` — Race\nthird reason";

    var declines = FollowUpAnalyzer.conversationDeclines(body, BOT_ID);

    assertEquals(
        List.of(
            new FollowUpAnalyzer.ConversationDecline(
                "@thrillhousebot declined\n`src/A.java:10` — SQL injection",
                "first reason\n" + filler.strip()),
            new FollowUpAnalyzer.ConversationDecline(
                "@thrillhousebot declined `src/B.java:5` — Missing null check", "second reason"),
            new FollowUpAnalyzer.ConversationDecline(
                "@thrillhousebot declined `src/C.java:7` — Race", "third reason")),
        declines);
  }

  static Stream<Arguments> wrapsAfterTheWord() {
    return Stream.of(
        arguments(
            "next line",
            "@thrillhousebot declined\n`src/A.java:10` — SQL injection\n\nIt is fine.",
            "@thrillhousebot declined\n`src/A.java:10` — SQL injection",
            "It is fine."),
        arguments(
            "after a blank line",
            "@thrillhousebot declined  \n\n`src/A.java:10` — SQL injection\nIt is fine.",
            "@thrillhousebot declined  \n\n`src/A.java:10` — SQL injection",
            "It is fine."),
        arguments(
            "nothing at all after the word",
            "@thrillhousebot declined\n\n",
            "@thrillhousebot declined",
            ""));
  }

  @Test
  void conversationDeclineShouldApplyADirectiveWrappedAfterTheWord() {
    var wrapped =
        List.of(
            declines(
                901L,
                "@thrillhousebot declined\n`"
                    + RACE_LOCATOR
                    + "` — "
                    + RACE_TITLE
                    + "\n\n"
                    + ASYNC_AFTER_ACK));

    var rechecked = conversationRecheck(wrapped);

    assertEquals("unresolved", rechecked.get(0).status(), "the decline was applied and re-checked");
    assertTrue(
        rechecked.get(0).note().contains("only ever called from"),
        "the reason below the wrapped naming is the reason: " + rechecked.get(0).note());
  }

  @Test
  void conversationDeclinesShouldReadTheEdgeShapes() {
    var oneLine =
        "@thrillhousebot declined `src/A.java:10` — t1 and @thrillhousebot declined"
            + " `src/B.java:5` — t2";

    var shared = FollowUpAnalyzer.conversationDeclines(oneLine, BOT_ID);

    assertEquals(2, shared.size(), "two directives on one line are two directives");
    assertEquals(
        "@thrillhousebot declined `src/A.java:10` — t1 and",
        shared.get(0).naming(),
        "the first is named by its own part of the line, not the second's locator and title");
    assertEquals("", shared.get(0).reason(), "nothing lies below the first");
    assertEquals("@thrillhousebot declined `src/B.java:5` — t2", shared.get(1).naming());
    assertEquals("", shared.get(1).reason(), "nor below the second");
    assertEquals(
        List.of(),
        FollowUpAnalyzer.conversationDeclines(
            "```\n@thrillhousebot declined `src/A.java:10` — t\n```\nprose", BOT_ID),
        "a fenced directive is documentation");
    assertEquals(
        List.of(new FollowUpAnalyzer.ConversationDecline(DECLINES_RACE, "")),
        FollowUpAnalyzer.conversationDeclines(DECLINES_RACE, BOT_ID),
        "a directive with nothing below it is a decline with no reason");
  }

  /**
   * One comment declining two concurrency findings with two reasons: the first reason is the
   * dogfood premise the diff contradicts, the second is accepted risk. Each re-check must read only
   * its own reason, or the first finding's contradiction re-opens the second.
   */
  @Test
  void conversationDeclineShouldCheckEachFindingAgainstItsOwnReason() {
    var counterRace =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/B.java")
            .line(5)
            .title("Race in flush(): the counter is read then written without a lock")
            .description("two callers can interleave the read and the write")
            .build();
    var previous = List.of(RACE_PREVIOUS.get(0), counterRace);
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"));
    var both =
        List.of(
            declines(
                901L,
                DECLINES_RACE
                    + "\n"
                    + ASYNC_AFTER_ACK
                    + "\n\n@thrillhousebot declined `src/B.java:5` — Race in flush(): the counter"
                    + " is read then written without a lock\nAccepted risk: the counter is a"
                    + " metric and may drift."));

    var rechecked =
        analyzer.recheckDeclines(
            previous, statuses, List.of(), both, BOT_ID, KnownWriters.ALL, () -> DISPATCHING_DIFF);

    assertEquals("unresolved", rechecked.get(0).status(), "the first reason is contradicted");
    assertEquals(
        "justified", rechecked.get(1).status(), "the second is checked against its own reason");
  }

  /**
   * Every way a comment fails to be a decline of this finding. The status must come back exactly as
   * the model reported it — held — and the reason must never reach the matcher, because a finding
   * declined by mistake is closed without anyone having decided to.
   */
  static Stream<Arguments> conversationDeclineHeldCases() {
    var body = DECLINES_RACE + "\n\n" + ASYNC_AFTER_ACK;
    return Stream.of(
        arguments(
            "author without write access",
            IssueComments.of(
                901L, body, new GitHubReviewClient.ReviewResponse.User("drive-by"), "CONTRIBUTOR")),
        arguments(
            "author with no association",
            IssueComments.of(901L, body, new GitHubReviewClient.ReviewResponse.User("anyone"))),
        arguments(
            "the bot's own comment",
            IssueComments.of(
                901L, body, new GitHubReviewClient.ReviewResponse.User(BOT), "MEMBER")),
        arguments("no body", declines(901L, null)),
        arguments("no author", IssueComments.of(901L, body, null, "MEMBER")),
        arguments("fenced directive", declines(901L, "```\n" + body + "\n```")),
        arguments(
            "blockquoted directive",
            declines(901L, "> " + DECLINES_RACE + "\n\n" + ASYNC_AFTER_ACK)),
        arguments(
            "inline-code directive",
            declines(901L, "write `" + DECLINES_RACE + "`\n\n" + ASYNC_AFTER_ACK)),
        arguments(
            "interrogative",
            declines(
                901L,
                "@thrillhousebot declined? `"
                    + RACE_LOCATOR
                    + "` — "
                    + RACE_TITLE
                    + "\n\n"
                    + ASYNC_AFTER_ACK)),
        arguments(
            "the clearing directive is not a decline",
            declines(
                901L,
                "@thrillhousebot resolved `"
                    + RACE_LOCATOR
                    + "` — "
                    + RACE_TITLE
                    + "\n\n"
                    + ASYNC_AFTER_ACK)),
        arguments(
            "the imperative is not the directive",
            declines(
                901L,
                "@thrillhousebot decline `"
                    + RACE_LOCATOR
                    + "` — "
                    + RACE_TITLE
                    + "\n\n"
                    + ASYNC_AFTER_ACK)),
        arguments(
            "names only the locator",
            declines(
                901L, "@thrillhousebot declined `" + RACE_LOCATOR + "`\n\n" + ASYNC_AFTER_ACK)),
        arguments(
            "names only the title",
            declines(901L, "@thrillhousebot declined " + RACE_TITLE + "\n\n" + ASYNC_AFTER_ACK)),
        arguments(
            "names a longer line number",
            declines(
                901L,
                "@thrillhousebot declined `"
                    + RACE_LOCATOR
                    + "0` — "
                    + RACE_TITLE
                    + "\n\n"
                    + ASYNC_AFTER_ACK)),
        arguments(
            "ambiguous spaced range stays held",
            declines(
                901L,
                "@thrillhousebot declined "
                    + RACE_LOCATOR
                    + " - 61 — "
                    + RACE_TITLE
                    + "\n\n"
                    + ASYNC_AFTER_ACK)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("conversationDeclineHeldCases")
  void conversationDeclineShouldHoldTheFindingWhenTheCommentDoesNotDeclineIt(
      String name, GitHubCommentClient.IssueComment comment) {
    assertEquals(unresolvedRace(), conversationRecheck(List.of(comment)), name);
  }

  /** Inputs with nothing to apply a conversation decline to; each hands the statuses back as-is. */
  static Stream<Arguments> conversationDeclineNoOpInputs() {
    var declined = declinesRace(ASYNC_AFTER_ACK);
    var noFile =
        List.of(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .line(60)
                .title(RACE_TITLE)
                .description("d")
                .build());
    var noContent =
        List.of(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("low")
                .file(PAUSE_FILE)
                .line(60)
                .description(" ")
                .build());
    return Stream.of(
        arguments("no prior round", null, unresolvedRace(), declined),
        arguments("no conversation", RACE_PREVIOUS, unresolvedRace(), null),
        arguments("empty conversation", RACE_PREVIOUS, unresolvedRace(), List.of()),
        arguments(
            "id below the prior round",
            RACE_PREVIOUS,
            List.of(new ReviewResponse.PreviousFindingStatus(0, "unresolved", "bad id")),
            declined),
        arguments(
            "id past the prior round",
            RACE_PREVIOUS,
            List.of(new ReviewResponse.PreviousFindingStatus(2, "unresolved", "bad id")),
            declined),
        arguments("finding with no file", noFile, unresolvedRace(), declined),
        arguments(
            "finding with neither title nor description", noContent, unresolvedRace(), declined));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("conversationDeclineNoOpInputs")
  void conversationDeclineShouldPassStatusesThroughWhenThereIsNothingToApply(
      String name,
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      List<GitHubCommentClient.IssueComment> conversation) {
    assertEquals(
        statuses,
        analyzer.recheckDeclines(
            previous,
            statuses,
            List.of(),
            conversation,
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF),
        name);
  }

  /**
   * The thread pass rewrites {@code justified} and the conversation pass rewrites {@code
   * unresolved}, so one call can overturn a thread decline and apply a conversation decline on two
   * different findings without either touching the other, and an entry neither names is untouched.
   */
  @Test
  void conversationAndThreadDeclinesShouldEachRewriteOnlyTheirOwnEntry() {
    var threadless =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file("src/B.java")
            .line(5)
            .title("Missing null check")
            .description("may NPE")
            .build();
    var untouched =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file("src/C.java")
            .line(7)
            .title("Unrelated")
            .description("d")
            .build();
    var previous = List.of(RACE_PREVIOUS.get(0), threadless, untouched);
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "justified", "declined on the thread"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"),
            new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still there"));
    var conversation =
        List.of(
            declines(
                901L,
                """
                @thrillhousebot declined `src/B.java:5` — Missing null check

                The caller null-checks; this is a private helper.\
                """));

    var rechecked =
        analyzer.recheckDeclines(
            previous,
            statuses,
            raceThread(ASYNC_AFTER_ACK),
            conversation,
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals("unresolved", rechecked.get(0).status(), "the thread decline is overturned");
    assertEquals(
        new ReviewResponse.PreviousFindingStatus(
            2, "justified", FollowUpAnalyzer.conversationDeclinedNote(BOT_ID)),
        rechecked.get(1),
        "the conversation decline is applied");
    assertEquals(statuses.get(2), rechecked.get(2), "the entry nobody named is untouched");
  }

  /**
   * #823 review: two directives on one line each decline only their own finding. The reason below
   * the line belongs to the directive that ends it, so that finding is re-checked against it — it
   * used to collect a reason from each directive on the line and skip the re-check as a second
   * answer the maintainer never gave.
   */
  @Test
  void aDeclineSharingItsLineIsReCheckedAgainstItsOwnReason() {
    var other =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file("src/B.java")
            .line(5)
            .title("Missing null check")
            .description("may NPE")
            .build();
    var previous = List.of(RACE_PREVIOUS.get(0), other);
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"));
    var conversation =
        List.of(
            declines(
                902L,
                "@thrillhousebot declined `src/B.java:5` — Missing null check and "
                    + DECLINES_RACE
                    + "\n"
                    + ASYNC_AFTER_ACK));

    var rechecked =
        analyzer.recheckDeclines(
            previous,
            statuses,
            List.of(),
            conversation,
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals(
        "unresolved",
        rechecked.get(0).status(),
        "the race decline is re-checked against the reason under it, and the code contradicts it");
    assertEquals(
        "justified",
        rechecked.get(1).status(),
        "the other directive on the line declines its own finding only");
  }

  /**
   * #823 review: the two passes compose. A thread decline the code contradicts is reopened by the
   * thread pass, and a conversation decline naming the same finding is the maintainer's second
   * answer, so the conversation pass records it justified.
   */
  @Test
  void aConversationDeclineAnswersAThreadDeclineTheCodeContradicted() {
    var statuses =
        List.of(new ReviewResponse.PreviousFindingStatus(1, "justified", "declined on the thread"));
    var conversation =
        List.of(declines(903L, DECLINES_RACE + "\n\nAccepted risk for this release."));

    var rechecked =
        analyzer.recheckDeclines(
            RACE_PREVIOUS,
            statuses,
            raceThread(ASYNC_AFTER_ACK),
            conversation,
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);

    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(
                1, "justified", FollowUpAnalyzer.conversationDeclinedNote(BOT_ID))),
        rechecked);
  }

  @Test
  void isDeclineDirectiveShouldRecognizeOnlyAnUnquotedDeclinedInstruction() {
    assertTrue(
        FollowUpAnalyzer.isDeclineDirective(
            "@thrillhousebot declined src/A.java:10 — title\nbecause", BOT_ID));
    assertTrue(
        FollowUpAnalyzer.isDeclineDirective(
            "@thrillhousebot declined `src/A.java:10` — title", BOT_ID),
        "a backticked locator is how the summary prints it and must still be a directive");
    assertTrue(
        FollowUpAnalyzer.isDeclineDirective("thanks!\n\n@ThrillhouseBot\u00a0DECLINED", BOT_ID));
    assertFalse(FollowUpAnalyzer.isDeclineDirective(null, BOT_ID));
    assertFalse(
        FollowUpAnalyzer.isDeclineDirective("@thrillhousebot why is this flagged?", BOT_ID));
    assertFalse(
        FollowUpAnalyzer.isDeclineDirective(
            "@thrillhousebot resolved src/A.java:10 — title", BOT_ID),
        "the clearing directive is the other decision");
    assertFalse(
        FollowUpAnalyzer.isDeclineDirective("@thrillhousebot decline src/A.java:10", BOT_ID),
        "the directive is the participle, like resolved");
    assertFalse(
        FollowUpAnalyzer.isDeclineDirective(
            "@thrillhousebot declined? src/A.java:10 — title", BOT_ID),
        "asking whether a finding was declined is not declining it");
    assertFalse(FollowUpAnalyzer.isDeclineDirective("> @thrillhousebot declined", BOT_ID));
    assertFalse(FollowUpAnalyzer.isDeclineDirective("```\n@thrillhousebot declined\n```", BOT_ID));
    assertFalse(
        FollowUpAnalyzer.isDeclineDirective(
            "write `@thrillhousebot declined src/A.java:10 — title`", BOT_ID),
        "a marked-up directive is documentation, not an instruction");
    assertFalse(
        FollowUpAnalyzer.isDeclineDirective(
            "root@thrillhousebot declined src/A.java:10 — title", BOT_ID),
        "an email local part is not a mention");
    var custom = BotIdentity.of("my-review-bot[bot]");
    assertTrue(
        FollowUpAnalyzer.isDeclineDirective("@my-review-bot declined src/A.java:10 — t", custom));
    assertFalse(
        FollowUpAnalyzer.isDeclineDirective("@thrillhousebot declined src/A.java:10 — t", custom),
        "a custom-login install answers to its own login only");
    assertTrue(
        FollowUpAnalyzer.conversationDeclinedNote(custom).contains("@my-review-bot declined"),
        "the note spells the directive with the configured mention name");
  }

  private static GitHubCommentClient.IssueComment conversationComment(
      String body, String author, String association) {
    return IssueComments.of(
        900L, body, new GitHubReviewClient.ReviewResponse.User(author), association);
  }

  /** A write-capable maintainer's PR conversation comment. */
  private static GitHubCommentClient.IssueComment maintainerSays(String body) {
    return conversationComment(body, "maintainer", "MEMBER");
  }

  /** The backstop over PREVIOUS_JSON with both findings still present in the diff. */
  private List<ReviewResult.PreviousFindingStatus> backstopWith(
      List<GitHubCommentClient.IssueComment> conversation) {
    return backstopWith(PREVIOUS_JSON, conversation);
  }

  private List<ReviewResult.PreviousFindingStatus> backstopWith(
      String roundJson, List<GitHubCommentClient.IssueComment> conversation) {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));
    return analyzer.unreportedUnresolvedStatusesFromParsed(
        analyzer.parsePreviousResponses(List.of(roundJson)),
        List.of(),
        List.of(),
        conversation,
        resolver,
        BOT_ID,
        KnownWriters.ALL);
  }

  @Test
  void backstopShouldClearOnlyTheThreadlessFindingTheConversationNames() {
    var held = backstopWith(List.of(maintainerSays(CLEARS_FINDING_ONE)));

    assertEquals(
        List.of(2),
        heldIds(held),
        "the named finding must be cleared and the one it does not name must stay held");
  }

  /**
   * A decline directive on the PR conversation is a maintainer acting on the finding, the same way
   * a reply on its thread is (#709). The backstop must not keep holding a finding whose only
   * repliable surface is the conversation after the maintainer used it.
   */
  @Test
  void backstopShouldNotHoldAThreadlessFindingAMaintainerDeclinedInConversation() {
    var held =
        backstopWith(
            List.of(
                maintainerSays(
                    """
                    @thrillhousebot declined `src/A.java:10` — SQL injection

                    The column name comes from an allow-list, never from the request.
                    """)));

    assertEquals(
        List.of(2),
        heldIds(held),
        "a decline is a disposition, so only the finding it does not name stays held");
  }

  @Test
  void backstopShouldScopeAConversationClearToTheNamedLocator() {
    // Two findings sharing a title in different files: the locator, not the title, decides which
    // one the maintainer named — the same discipline that keeps a recurring marker index from
    // binding a clear to another round's finding.
    var sameTitleTwice =
        """
        {"findings": [
          {"risk": "low", "file": "src/A.java", "line": 10, "title": "Missing null check",
           "description": "may NPE"},
          {"risk": "low", "file": "src/B.java", "line": 5, "title": "Missing null check",
           "description": "may NPE"}
        ]}
        """;

    var held =
        backstopWith(
            sameTitleTwice,
            List.of(maintainerSays("@thrillhousebot resolved `src/A.java:10` Missing null check")));

    assertEquals(List.of(2), heldIds(held));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Unchecked `get` on List<String> | null",
        "Unchecked &#96;get&#96; on List&lt;String> \\| null"
      })
  void aTitleNamesItsFindingAsWrittenOrAsTheSummarySourceEscapesIt(String named) {
    var title = "Unchecked `get` on List<String> | null";
    var comment = "@thrillhousebot resolved src/A.java:10 — " + named;
    var directives = FollowUpAnalyzer.ConversationDirectives.of(comment, BOT_ID);

    assertTrue(directives.clears("src/A.java", 10, title));
    assertTrue(directives.namesPathAndLine("src/A.java", 10, title));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Missing @Override on run",
        // Copied from the rendered summary: the zero-width space after the "@" comes along.
        "Missing @\u200BOverride on run",
        // Copied from the comment's source.
        "Missing @&#8203;Override on run"
      })
  void aTitleWithAnAtSignNamesItsFindingHoweverItWasCopied(String named) {
    var comment = "@thrillhousebot resolved src/A.java:10 — " + named;

    assertTrue(
        FollowUpAnalyzer.ConversationDirectives.of(comment, BOT_ID)
            .clears("src/A.java", 10, "Missing @Override on run"));
  }

  @Test
  void anEscapedTitleThatLeadsWithADigitStillReadsAsThePrintedRow() {
    assertTrue(
        FollowUpAnalyzer.ConversationDirectives.of(
                "@thrillhousebot resolved src/A.java:1 — 2 calls to &#96;get&#96;", BOT_ID)
            .clears("src/A.java", 1, "2 calls to `get`"));
  }

  @Test
  void theEscapedFormOfAnotherTitleNamesNothing() {
    assertFalse(
        FollowUpAnalyzer.ConversationDirectives.of(
                "@thrillhousebot resolved src/A.java:10 — Unchecked &#96;put&#96;", BOT_ID)
            .clears("src/A.java", 10, "Unchecked `get`"));
  }

  static Stream<Arguments> conversationCommentsThatClearNothing() {
    return Stream.of(
        arguments("directive naming no finding", "@thrillhousebot resolved — thanks, all good now"),
        arguments(
            "a pasted marker names nothing across rounds",
            "@thrillhousebot resolved <!-- thrillhousebot:finding=1 -->"),
        arguments(
            "another round's locator for the same title",
            "@thrillhousebot resolved `src/A.java:99` — SQL injection"),
        arguments(
            "one finding's locator with another finding's title",
            "@thrillhousebot resolved `src/A.java:10` — Missing null check"),
        arguments(
            "GitHub quote-reply reproducing every summary row",
            """
            > ### Things to double-check
            > - **CRITICAL:** SQL injection (`src/A.java:10`)
            > - **MEDIUM:** Missing null check (`src/B.java:5`)

            @thrillhousebot resolved
            """),
        arguments(
            "the directive quoted while the findings are named",
            """
            Someone told me to write:
            > @thrillhousebot resolved

            about `src/A.java:10` — SQL injection and `src/B.java:5` — Missing null check.
            """),
        arguments(
            "the directive fenced while the findings are named",
            """
            ```
            @thrillhousebot resolved
            ```
            `src/A.java:10` — SQL injection, `src/B.java:5` — Missing null check
            """),
        arguments(
            "findings named with no directive at all",
            "Fixed `src/A.java:10` — SQL injection and `src/B.java:5` — Missing null check."),
        arguments(
            "the thread-resolving command is not a clear directive",
            "@thrillhousebot resolve `src/A.java:10` — SQL injection"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("conversationCommentsThatClearNothing")
  void backstopShouldClearNothingWhenTheConversationDoesNotNameTheFinding(
      String name, String body) {
    assertEquals(
        List.of(1, 2),
        heldIds(backstopWith(List.of(maintainerSays(body)))),
        name + " must clear nothing");
  }

  static Stream<Arguments> conversationCommentsThatCannotDecide() {
    return Stream.of(
        arguments("fork-PR author", conversationComment(CLEARS_FINDING_ONE, "outsider", "NONE")),
        arguments(
            "contributor without write access",
            conversationComment(CLEARS_FINDING_ONE, "outsider", "CONTRIBUTOR")),
        arguments(
            "absent author association", conversationComment(CLEARS_FINDING_ONE, "someone", null)),
        arguments(
            "the bot quoting its own summary",
            conversationComment(CLEARS_FINDING_ONE, BOT, "OWNER")),
        arguments(
            "comment with no author object",
            IssueComments.of(900L, CLEARS_FINDING_ONE, null, "OWNER")),
        arguments("comment with no body", conversationComment(null, "maintainer", "OWNER")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("conversationCommentsThatCannotDecide")
  void backstopShouldIgnoreAClearDirectiveFromAnIneligibleComment(
      String name, GitHubCommentClient.IssueComment comment) {
    assertEquals(
        List.of(1, 2), heldIds(backstopWith(List.of(comment))), name + " must not clear a hold");
  }

  @Test
  void backstopShouldIgnoreAnAbsentConversationEntry() {
    // Defensive: a null element cannot survive the ReviewContext copy, but the analyzer is called
    // directly by other paths and must never dereference one.
    var conversation = new ArrayList<GitHubCommentClient.IssueComment>();
    conversation.add(null);
    conversation.add(maintainerSays(CLEARS_FINDING_ONE));

    assertEquals(List.of(2), heldIds(backstopWith(conversation)));
  }

  @Test
  void backstopShouldTreatAnAbsentConversationAsNoClear() {
    assertEquals(List.of(1, 2), heldIds(backstopWith(null)));
  }

  static Stream<Arguments> contentAnchorCases() {
    return Stream.of(
        arguments(
            "title", "\"Missing bound check\"", "\"guards nothing\"", "Missing bound check", true),
        arguments(
            "description when the title is null",
            "null",
            "\"guards nothing\"",
            "guards nothing",
            true),
        arguments(
            "description when the title is blank",
            "\"  \"",
            "\"guards nothing\"",
            "guards nothing",
            true),
        arguments("neither title nor description", "null", "null", "src/A.java", false),
        arguments("blank title and blank description", "\"  \"", "\"  \"", "src/A.java", false));
  }

  @ParameterizedTest(name = "cleared by {0}: {4}")
  @MethodSource("contentAnchorCases")
  void backstopShouldClearOnlyOnTheFindingsOwnContent(
      String name, String titleJson, String descriptionJson, String quoted, boolean cleared) {
    var json =
        "{\"findings\": [{\"risk\": \"low\", \"file\": \"src/A.java\", \"line\": 10, \"title\": "
            + titleJson
            + ", \"description\": "
            + descriptionJson
            + "}]}";

    var held =
        backstopWith(
            json, List.of(maintainerSays("@thrillhousebot resolved `src/A.java:10` — " + quoted)));

    assertEquals(
        cleared ? List.of() : List.of(1),
        heldIds(held),
        name + " — a finding with no content of its own must stay held");
  }

  /** One low finding at src/A.java:1, whose locator is a prefix of src/A.java:10's. */
  private static final String FINDING_AT_LINE_ONE =
      """
      {"findings": [
        {"risk": "low", "file": "src/A.java", "line": 1, "title": "SQL injection",
         "description": "raw query"}
      ]}
      """;

  static Stream<Arguments> prefixLocatorCases() {
    return Stream.of(
        arguments(
            "a longer line number must not clear the shorter one",
            "@thrillhousebot resolved `src/A.java:10` — SQL injection",
            false),
        arguments(
            "a later whole match still counts",
            "@thrillhousebot resolved src/A.java:10 and src/A.java:1 — SQL injection",
            true),
        arguments(
            "a match ending the comment counts",
            "@thrillhousebot resolved SQL injection at src/A.java:1",
            true),
        // A following digit used to be the only continuation the guard rejected, so every other
        // way of continuing the line-number token still read as a whole locator and over-cleared.
        arguments(
            "a line range starting at the finding's line must not clear it",
            "@thrillhousebot resolved `src/A.java:1-3` — SQL injection",
            false),
        arguments(
            "a letter continuing the line number must not clear it",
            "@thrillhousebot resolved `src/A.java:1x` — SQL injection",
            false),
        arguments(
            "an underscore continuing the line number must not clear it",
            "@thrillhousebot resolved `src/A.java:1_2` — SQL injection",
            false),
        // Typographic ranges reach the guard as often as the ASCII hyphen does: smart-punctuation
        // autocorrect rewrites a typed 1-3 to an en dash, and a range copied out of prose can carry
        // an em dash or a minus sign. Each one adjacent to the line number is still a range.
        arguments(
            "an en-dash line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1–3` — SQL injection",
            false),
        arguments(
            "an em-dash line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1—3` — SQL injection",
            false),
        arguments(
            "a minus-sign line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1−3` — SQL injection",
            false),
        // A range is written with the separator spaced off the line number about as often as
        // adjacent to it, and the adjacent-character guard cannot see those spellings at all.
        arguments(
            "a spaced hyphen line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1 - 3` — SQL injection",
            false),
        arguments(
            "a spaced en-dash line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1 – 3` — SQL injection",
            false),
        arguments(
            "a dotted line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1..3` — SQL injection",
            false),
        arguments(
            "a triple-dot line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1...3` — SQL injection",
            false),
        // Both guards ask isDash, so a dash either rejects in both spellings or neither. A
        // fullwidth hyphen-minus and a wave dash are Pd but appear in nobody's enumeration.
        arguments(
            "a spaced fullwidth-hyphen line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1 － 3` — SQL injection",
            false),
        arguments(
            "a spaced wave-dash line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1 〜 3` — SQL injection",
            false),
        // Format characters (Cf) are neither token continuation nor Zs space, so before they
        // counted as continuations each of these read :1 as a whole locator and over-cleared the
        // finding at line 1 even though the comment names a range.
        arguments(
            "a zero-width space inside the range spelling must not clear it",
            "@thrillhousebot resolved src/A.java:1\u200B-3 — SQL injection",
            false),
        arguments(
            "a zero-width joiner inside the range spelling must not clear it",
            "@thrillhousebot resolved src/A.java:1\u200D-3 — SQL injection",
            false),
        arguments(
            "a soft hyphen after the line number must not clear it",
            "@thrillhousebot resolved src/A.java:1\u00AD3 — SQL injection",
            false),
        arguments(
            "a zero-width no-break space inside the range spelling must not clear it",
            "@thrillhousebot resolved src/A.java:1\uFEFF-3 — SQL injection",
            false),
        // Cf is classified by code point: a supplementary-plane format character (U+E0001) is a
        // surrogate pair, and a per-char category test reports neither half as FORMAT.
        arguments(
            "an astral format character inside the range spelling must not clear it",
            "@thrillhousebot resolved src/A.java:1\uDB40\uDC01-3 — SQL injection",
            false),
        // The same artifact one position over: a format character inside the range's spacing must
        // be stepped over, or the trailing-digit test fails and the range reads as a whole locator.
        arguments(
            "a zero-width space between the dash and the end line must not clear it",
            "@thrillhousebot resolved src/A.java:1 -\u200B3 — SQL injection",
            false),
        // The accepted cost of requiring a digit: a title opening with one reads as a range and
        // under-clears, which holds the finding a round rather than dropping it.
        arguments(
            "a title opening with a digit under-clears rather than risking the separator",
            "@thrillhousebot resolved src/A.java:1 — 2 call sites of this SQL injection",
            false),
        arguments(
            "a tab-spaced line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1\t-\t3` — SQL injection",
            false),
        // Copy-paste and locale-aware autocorrect put these in comment text; a separator the scan
        // will not step over stops reading as a range.
        arguments(
            "a no-break-space-spaced line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1 - 3` — SQL injection",
            false),
        arguments(
            "a narrow-no-break-space-spaced line range must not clear it",
            "@thrillhousebot resolved `src/A.java:1 - 3` — SQL injection",
            false),
        // A list item on the next line is prose, not a range: newlines must not space a separator.
        arguments(
            "a dash opening the next line is not a range and still clears",
            "@thrillhousebot resolved src/A.java:1\n- 3 of these are SQL injection",
            true),
        // Everything a range scan must not swallow: prose that merely continues after the locator,
        // and a separator too far away or with nothing after it to be one.
        arguments(
            "a sentence-ending period is not a range and still clears",
            "@thrillhousebot resolved src/A.java:1. SQL injection is gone",
            true),
        arguments(
            "a locator trailed by spaces to the end still clears",
            "@thrillhousebot resolved SQL injection at src/A.java:1   ",
            true),
        arguments(
            "a dash ending the comment is not a range and still clears",
            "@thrillhousebot resolved SQL injection at src/A.java:1 -",
            true),
        arguments(
            "dots running to the end of the comment are not a range and still clear",
            "@thrillhousebot resolved SQL injection at src/A.java:1..",
            true),
        arguments(
            "a separator spaced further than a range is written still clears",
            "@thrillhousebot resolved src/A.java:1                    - 3 SQL injection",
            true),
        arguments(
            "the documented em-dash form still clears",
            "@thrillhousebot resolved src/A.java:1 — SQL injection",
            true));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("prefixLocatorCases")
  void backstopShouldMatchWholeLocatorsOnly(String name, String body, boolean cleared) {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(1)));
    var held =
        analyzer.unreportedUnresolvedStatusesFromParsed(
            analyzer.parsePreviousResponses(List.of(FINDING_AT_LINE_ONE)),
            List.of(),
            List.of(),
            List.of(maintainerSays(body)),
            resolver,
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(cleared ? List.of() : List.of(1), heldIds(held), name);
  }

  /** One low finding at src/A.java:1 whose title itself opens with a digit. */
  private static final String DIGIT_TITLED_FINDING_AT_LINE_ONE =
      """
      {"findings": [
        {"risk": "low", "file": "src/A.java", "line": 1,
         "title": "2 call sites of this SQL injection", "description": "raw query"}
      ]}
      """;

  private List<ReviewResult.PreviousFindingStatus> digitTitledBackstop(String body) {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(1)));
    return analyzer.unreportedUnresolvedStatusesFromParsed(
        analyzer.parsePreviousResponses(List.of(DIGIT_TITLED_FINDING_AT_LINE_ONE)),
        List.of(),
        List.of(),
        List.of(maintainerSays(body)),
        resolver,
        BOT_ID,
        KnownWriters.ALL);
  }

  @Test
  void aSeparatorLeadingTheFindingsOwnDigitTitleIsANamingNotARange() {
    // The exact form the summary prints: path:line — <title>, with a title opening with a digit.
    // The spaced-range guard alone reads it as a range; the clearing path holds the finding set,
    // so the title after the separator resolves the ambiguity toward the naming (#653).
    var held =
        digitTitledBackstop(
            "@thrillhousebot resolved src/A.java:1 — 2 call sites of this SQL injection");

    assertEquals(List.of(), heldIds(held), "the printed form must clear the finding it names");
  }

  @Test
  void aRangeWhoseEndIsNotTheTitleStaysARangeEvenWithTheTitleElsewhere() {
    var held =
        digitTitledBackstop(
            "@thrillhousebot resolved src/A.java:1 - 3 — 2 call sites of this SQL injection");

    assertEquals(
        List.of(1),
        heldIds(held),
        "a real range names no single finding, whatever else the comment mentions");
  }

  @Test
  void aSpacedHyphenRangeWhoseEndCollidesWithTheTitleStaysARange() {
    // The genuine-range spelling with an end line equal to the title's leading digits. Only the
    // em dash the summary prints may resolve toward the title; a spaced hyphen is how a range is
    // typed, and the printed form never uses it.
    var held =
        digitTitledBackstop(
            "@thrillhousebot resolved src/A.java:1 - 2 call sites of this SQL injection");

    assertEquals(
        List.of(1),
        heldIds(held),
        "a hyphen-spaced range must stay a range even when the full title happens to follow");
  }

  @Test
  void aShortenedTitleAfterTheEmDashStaysHeld() {
    var held = digitTitledBackstop("@thrillhousebot resolved src/A.java:1 — 2 call sites");

    assertEquals(
        List.of(1),
        heldIds(held),
        "only the full title exactly as printed is the summary's own row; a prefix is not");
  }

  @Test
  void aDottedRangeStaysARangeEvenWhenTheTitleFollowsIt() {
    var held =
        digitTitledBackstop(
            "@thrillhousebot resolved src/A.java:1..2 call sites of this SQL injection");

    assertEquals(
        List.of(1),
        heldIds(held),
        "the dotted spelling is git range syntax, never the printed separator");
  }

  private List<ReviewResponse.Finding> previousFindings() {
    return analyzer.parseResponse(PREVIOUS_JSON).findings();
  }

  private static List<ReviewResponse.PreviousFindingStatus> bothUnresolved() {
    return List.of(
        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still present"),
        new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still present"));
  }

  @Test
  void clearNamedInConversationShouldCloseOnlyTheModelReportedFindingThatWasNamed() {
    var rewritten =
        analyzer.clearNamedInConversation(
            previousFindings(),
            bothUnresolved(),
            List.of(maintainerSays(CLEARS_FINDING_ONE)),
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(
        List.of("resolved", "unresolved"),
        rewritten.stream().map(ReviewResponse.PreviousFindingStatus::status).toList());
    assertEquals(FollowUpAnalyzer.conversationClearedNote(BOT_ID), rewritten.get(0).note());
    assertEquals("still present", rewritten.get(1).note(), "an unnamed finding keeps its note");
  }

  @Test
  void clearNamedInConversationShouldLeaveNonUnresolvedAndUnplaceableStatusesAlone() {
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "justified", "intentional"),
            new ReviewResponse.PreviousFindingStatus(9, "unresolved", "out of range"),
            new ReviewResponse.PreviousFindingStatus(0, "unresolved", "out of range"));

    assertEquals(
        statuses,
        analyzer.clearNamedInConversation(
            previousFindings(),
            statuses,
            List.of(maintainerSays(CLEARS_FINDING_ONE)),
            BOT_ID,
            KnownWriters.ALL),
        "only an in-range unresolved status may be rewritten by a conversation clear");
  }

  @Test
  void clearNamedInConversationShouldPassStatusesThroughWithNothingToMatchAgainst() {
    var statuses = bothUnresolved();
    var conversation = List.of(maintainerSays(CLEARS_FINDING_ONE));

    assertEquals(
        List.of(),
        analyzer.clearNamedInConversation(null, null, conversation, BOT_ID, KnownWriters.ALL));
    assertEquals(
        List.of(),
        analyzer.clearNamedInConversation(
            previousFindings(), List.of(), conversation, BOT_ID, KnownWriters.ALL));
    assertSame(
        statuses,
        analyzer.clearNamedInConversation(null, statuses, conversation, BOT_ID, KnownWriters.ALL),
        "no prior round means no finding to name");
    assertSame(
        statuses,
        analyzer.clearNamedInConversation(
            List.of(), statuses, conversation, BOT_ID, KnownWriters.ALL));
    assertSame(
        statuses,
        analyzer.clearNamedInConversation(
            previousFindings(), statuses, null, BOT_ID, KnownWriters.ALL));
    assertSame(
        statuses,
        analyzer.clearNamedInConversation(
            previousFindings(), statuses, List.of(), BOT_ID, KnownWriters.ALL));
  }

  @Test
  void clearNamedInConversationShouldHoldAFindingWithNoFile() {
    var json =
        "{\"findings\": [{\"risk\": \"low\", \"file\": null, \"line\": 10,"
            + " \"title\": \"SQL injection\", \"description\": \"raw query\"}]}";
    var statuses = List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still"));

    assertEquals(
        statuses,
        analyzer.clearNamedInConversation(
            analyzer.parseResponse(json).findings(),
            statuses,
            List.of(maintainerSays("@thrillhousebot resolved null:10 — SQL injection")),
            BOT_ID,
            KnownWriters.ALL),
        "a finding that cannot be placed in a file cannot be named by a locator");
  }

  @Test
  void isClearDirectiveShouldRecognizeOnlyAnUnquotedResolvedInstruction() {
    assertTrue(
        FollowUpAnalyzer.isClearDirective(
            "@thrillhousebot resolved src/A.java:10 — title", BOT_ID));
    assertTrue(
        FollowUpAnalyzer.isClearDirective(
            "thanks!\n\n@ThrillhouseBot   RESOLVED all of it", BOT_ID));
    assertFalse(FollowUpAnalyzer.isClearDirective(null, BOT_ID));
    assertFalse(FollowUpAnalyzer.isClearDirective("@thrillhousebot why is this flagged?", BOT_ID));
    assertFalse(
        FollowUpAnalyzer.isClearDirective("@thrillhousebot resolve", BOT_ID),
        "the thread-resolving command must not be read as a finding clear");
    assertFalse(FollowUpAnalyzer.isClearDirective("> @thrillhousebot resolved", BOT_ID));
    assertFalse(FollowUpAnalyzer.isClearDirective("```\n@thrillhousebot resolved\n```", BOT_ID));
    assertFalse(
        FollowUpAnalyzer.isClearDirective(
            "write `@thrillhousebot resolved src/A.java:10 — title`", BOT_ID),
        "a marked-up directive is documentation, not an instruction");
    assertTrue(
        FollowUpAnalyzer.isClearDirective(
            "@thrillhousebot resolved `src/A.java:10` — title", BOT_ID),
        "a backticked locator is how the summary prints it and must still be a directive");
  }

  /**
   * A GitHub mention's {@code @} opens the comment or follows a non-word character; an email
   * address's local part never mentions the bot and must not clear anything. Whitespace between the
   * mention and the word admits Unicode space separators (pasted text carries non-breaking spaces),
   * while the interrogative guard also skips format characters, so no invisible character turns a
   * question into a clearing order.
   */
  @Test
  void isClearDirectiveShouldAnchorTheMentionAndReadUnicodeWhitespace() {
    assertFalse(
        FollowUpAnalyzer.isClearDirective(
            "root@thrillhousebot resolved src/A.java:10 — title", BOT_ID),
        "an email local part is not a mention");
    assertTrue(
        FollowUpAnalyzer.isClearDirective(
            "(@thrillhousebot resolved src/A.java:10 — title)", BOT_ID),
        "punctuation before the @ is how a parenthesized mention is written");
    assertTrue(
        FollowUpAnalyzer.isClearDirective(
            "@thrillhousebot\u00A0resolved src/A.java:10 — title", BOT_ID),
        "a pasted non-breaking space still separates the mention from the word");
    assertFalse(
        FollowUpAnalyzer.isClearDirective("@thrillhousebot resolved\u00A0? src/A.java:10", BOT_ID),
        "a non-breaking space must not smuggle a question past the interrogative guard");
    assertFalse(
        FollowUpAnalyzer.isClearDirective("@thrillhousebot resolved\u200B? src/A.java:10", BOT_ID),
        "a zero-width character must not smuggle a question past the interrogative guard");
  }

  /**
   * The directive is built from the configured bot logins, not a hardcoded slug, so an install
   * whose GitHub App answers to another name still has a working clear directive (#679). The
   * interrogative guard and the case-insensitivity travel with the configured name, and the default
   * slug is a stranger's mention on such an install — it must clear nothing there.
   */
  @Test
  void isClearDirectiveShouldMatchTheConfiguredBotLoginNotAHardcodedSlug() {
    var custom = BotIdentity.of("my-review-bot[bot]");

    assertTrue(
        FollowUpAnalyzer.isClearDirective("@my-review-bot resolved src/A.java:10 — title", custom));
    assertTrue(
        FollowUpAnalyzer.isClearDirective("@My-Review-Bot RESOLVED src/A.java:10 — title", custom),
        "case-insensitivity must hold for a configured login too");
    assertFalse(
        FollowUpAnalyzer.isClearDirective("@my-review-bot resolved? src/A.java:10 — title", custom),
        "the interrogative guard travels with the configured name");
    assertFalse(
        FollowUpAnalyzer.isClearDirective("@thrillhousebot resolved src/A.java:10 — title", custom),
        "the default slug is not this install's bot");
    assertTrue(
        FollowUpAnalyzer.isClearDirective(
            "@thrillhouse-bot resolved src/A.java:10 — title", BotIdentity.from(null)),
        "the shipped alternate slug is a first-class mention under the default identity");
  }

  /**
   * The README, the PR description and any comment explaining the feature all show the directive
   * marked up. A rule that fired on those would let the project's own documentation close findings
   * — the over-clear direction — so quoting the directive must clear nothing, while the locator
   * stays matchable in backticks because that is the shape the summary prints.
   */
  static Stream<Arguments> documentedDirectiveCases() {
    return Stream.of(
        arguments(
            "inline-code directive with the naming inside it",
            "To close it, comment `@thrillhousebot resolved src/A.java:10 — SQL injection`.",
            false),
        arguments(
            "inline-code directive with the naming outside it",
            "Write `@thrillhousebot resolved` and then src/A.java:10 — SQL injection.",
            false),
        arguments(
            "double-backtick directive, as docs showing a span",
            "Use ``@thrillhousebot resolved`` for src/A.java:10 — SQL injection.",
            false),
        arguments(
            "fenced example",
            """
            Like this:

            ```
            @thrillhousebot resolved src/A.java:10 — SQL injection
            ```
            """,
            false),
        arguments(
            "a real directive naming a backticked locator",
            "@thrillhousebot resolved `src/A.java:10` — SQL injection",
            true),
        arguments(
            "a real directive naming a plain locator",
            "@thrillhousebot resolved src/A.java:10 — SQL injection",
            true));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("documentedDirectiveCases")
  void backstopShouldSeparateUsingTheDirectiveFromQuotingIt(
      String name, String body, boolean clears) {
    assertEquals(
        clears ? List.of(2) : List.of(1, 2),
        heldIds(backstopWith(List.of(maintainerSays(body)))),
        name);
  }

  /**
   * Asking whether a finding was fixed is not deciding that it was. A word boundary holds before
   * {@code ?}, so the interrogative form quotes the finding well enough to name it and would
   * otherwise close the very finding the question is about — the over-clear direction.
   */
  static Stream<Arguments> interrogativeDirectiveCases() {
    return Stream.of(
        arguments(
            "question mark straight after the token",
            "@thrillhousebot resolved? `src/A.java:10` — SQL injection",
            false),
        arguments(
            "spaced question mark",
            "@thrillhousebot resolved ? `src/A.java:10` — SQL injection",
            false),
        arguments(
            "plain statement still clears",
            "@thrillhousebot resolved `src/A.java:10` — SQL injection",
            true),
        arguments(
            "a directive whose sentence ends in a question still clears",
            "@thrillhousebot resolved `src/A.java:10` — SQL injection, fixed in abc123, ok?",
            true));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("interrogativeDirectiveCases")
  void backstopShouldNotReadAQuestionAsADirective(String name, String body, boolean clears) {
    assertEquals(
        clears ? List.of(2) : List.of(1, 2),
        heldIds(backstopWith(List.of(maintainerSays(body)))),
        name);
  }

  @Test
  void namesALocatorShouldProveOnlyThatNothingWasNamed() {
    assertTrue(FollowUpAnalyzer.namesALocator("@thrillhousebot resolved src/A.java:10 — title"));
    assertTrue(
        FollowUpAnalyzer.namesALocator("@thrillhousebot resolved `src/A.java:10` — title"),
        "the summary prints the locator in backticks, which is what maintainers copy");
    assertFalse(FollowUpAnalyzer.namesALocator(null));
    assertFalse(
        FollowUpAnalyzer.namesALocator("@thrillhousebot resolved the null check thing"),
        "no path:line means no finding can be named, whatever the round holds");
    assertFalse(
        FollowUpAnalyzer.namesALocator("> @thrillhousebot resolved src/A.java:10 — title"),
        "a quoted locator names nothing, matching where the clear actually looks");
  }

  @Test
  void namesALocatorShouldReadTheSameShapeOnColonHeavyText() {
    // The shape test is written as a lookbehind so an arbitrarily long comment body cannot drive
    // backtracking. These are the inputs where that rewrite could have drifted from the plain
    // "non-space, colon, digit" reading it replaces.
    assertTrue(
        FollowUpAnalyzer.namesALocator("resolved C:/work/src/A.java:10"),
        "a colon earlier in the token does not hide the one before the line number");
    assertTrue(
        FollowUpAnalyzer.namesALocator("resolved src/A.java::10"),
        "a doubled colon still leaves a colon with a non-space before it and a digit after");
    assertFalse(
        FollowUpAnalyzer.namesALocator("resolved :10"),
        "a colon opening a token has no path in front of it, so it names nothing");
    assertFalse(
        FollowUpAnalyzer.namesALocator("resolved src/A.java: 10"),
        "a space between the colon and the number is not a locator");
    assertFalse(
        FollowUpAnalyzer.namesALocator("a:".repeat(2000)),
        "colon-heavy text with no line number still resolves to no locator");
  }

  /**
   * The ack this feeds must not promise a closure the clearing path refuses, so the forms the
   * whole-locator guard rejects have to read as naming nothing here too.
   */
  @Test
  void namesALocatorShouldRejectTheFormsTheClearingPathRefuses() {
    assertFalse(
        FollowUpAnalyzer.namesALocator("@thrillhousebot resolved `src/A.java:1-3` — title"),
        "a range names no single finding, and the clearing path will not clear it");
    assertFalse(
        FollowUpAnalyzer.namesALocator("@thrillhousebot resolved `src/A.java:1 - 3` — title"),
        "the spaced range is the same naming act as the adjacent one");
    assertFalse(
        FollowUpAnalyzer.namesALocator("@thrillhousebot resolved `src/A.java:1x` — title"),
        "a continued line number is not a locator the clear will match");
    assertTrue(
        FollowUpAnalyzer.namesALocator(
            "@thrillhousebot resolved `src/A.java:1-3` and `src/B.java:7`"),
        "one whole locator among rejected forms is still a naming");
    assertTrue(
        FollowUpAnalyzer.namesALocator("@thrillhousebot resolved SQL injection at src/A.java:10"),
        "a locator ending the comment names it");
    assertFalse(
        FollowUpAnalyzer.namesALocator("@thrillhousebot resolved src/A.java:1２"),
        "a full-width digit continues the token on the clearing side, so it must here too");
    assertFalse(
        FollowUpAnalyzer.namesALocator("@thrillhousebot resolved src/A.java:1\u200B-3"),
        "a format character continues the token on the clearing side, so it must here too");
  }

  @Test
  void namesOnlyAmbiguousRangesShouldFlagExactlyTheShapeTheAckCannotJudge() {
    assertTrue(
        FollowUpAnalyzer.namesOnlyAmbiguousRanges(
            "@thrillhousebot resolved src/A.java:1 — 2 call sites of this SQL injection"),
        "a digit-leading title is spelled exactly like a spaced range, and only the clearing"
            + " path can tell them apart");
    assertTrue(
        FollowUpAnalyzer.namesOnlyAmbiguousRanges(
            "@thrillhousebot resolved `src/A.java:1 - 3` — title"),
        "a real spaced range is the same shape; the ack cannot distinguish it either");
    assertFalse(FollowUpAnalyzer.namesOnlyAmbiguousRanges(null));
    assertFalse(
        FollowUpAnalyzer.namesOnlyAmbiguousRanges("@thrillhousebot resolved src/A.java:10 — title"),
        "a whole locator is a naming, not an ambiguity");
    assertFalse(
        FollowUpAnalyzer.namesOnlyAmbiguousRanges(
            "@thrillhousebot resolved `src/A.java:1 - 3` and `src/B.java:7`"),
        "a whole locator beside a range makes the naming ack the right one");
    assertFalse(
        FollowUpAnalyzer.namesOnlyAmbiguousRanges("@thrillhousebot resolved the null check thing"),
        "no locator shape at all is the no-locator case, not an ambiguity");
    assertFalse(
        FollowUpAnalyzer.namesOnlyAmbiguousRanges("@thrillhousebot resolved `src/A.java:1-3`"),
        "an adjacent range is a continued token, which no title spelling produces");
  }

  /**
   * The section names findings this round closed. A with-findings body does not lead with it, so
   * {@code isSelfAuthoredStatusBody} keeps the body — and the section inside it would then be
   * offered to the model as prior issues to account for, re-opening what was just closed (#455).
   */
  @Test
  void closedFindingNamesAreStrippedFromAWithFindingsBodyBeforeItBecomesPriorContext() {
    var body =
        """
        ThrillhouseBot requested changes — see inline.

        ThrillhouseBot closed 2 previous finding(s) this round:

        - src/A.java:10 — Missing null check
        - src/B.java:20 — Unclosed resource

        > [!WARNING]
        > Some files were not reviewed.\
        """;

    var context =
        analyzer.buildPreviousFindingsContext(
            List.of(
                GitHubReviewClient.ReviewResponse.builder(1L)
                    .body(body)
                    .state("CHANGES_REQUESTED")
                    .commitId("sha")
                    .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                    .build()),
            BOT_ID);

    assertFalse(
        context.contains("Missing null check"),
        "a finding this round closed was handed back as prior review content:\n" + context);
    assertFalse(context.contains("ThrillhouseBot closed"), context);
    assertTrue(
        context.contains("requested changes"), "real review content must survive: " + context);
    assertTrue(
        context.contains("not reviewed"), "content after the section must survive: " + context);
  }

  /** The section is the last thing in the body, so nothing follows it to separate. */
  @Test
  void stripsAClosedFindingsSectionThatRunsToTheEndOfTheBody() {
    var body =
        """
        ThrillhouseBot requested changes — see inline.

        ThrillhouseBot closed 1 previous finding(s) this round:

        - src/A.java:10 — Missing null check\
        """;

    assertEquals(
        "ThrillhouseBot requested changes — see inline.",
        FollowUpAnalyzer.withoutClosedFindingNames(body));
  }

  /** The section leads the body, so there is no earlier content to keep a blank line after. */
  @Test
  void stripsAClosedFindingsSectionThatLeadsTheBody() {
    var body =
        """
        ThrillhouseBot closed 1 previous finding(s) this round:

        - src/A.java:10 — Missing null check

        > [!WARNING]
        > Some files were not reviewed.\
        """;

    assertEquals(
        "> [!WARNING]\n> Some files were not reviewed.",
        FollowUpAnalyzer.withoutClosedFindingNames(body));
  }

  @Test
  void stripsAMarkedSectionByItsMarkersWhateverItSaysAndWhereverItSits() {
    var section =
        ReadBackMarkers.PREVIOUS_START
            + "\nAchados anteriores:\n\n- `a.java:1` Titulo\n"
            + ReadBackMarkers.PREVIOUS_END;

    var between = FollowUpAnalyzer.withoutClosedFindingNames("Before\n\n" + section + "\n\nAfter");
    assertFalse(between.contains("Titulo"), between);
    assertTrue(between.startsWith("Before") && between.endsWith("After"), between);
    assertEquals("After", FollowUpAnalyzer.withoutClosedFindingNames(section + "\n\nAfter"));
    assertEquals(
        "Before", FollowUpAnalyzer.withoutClosedFindingNames("Before\n\n" + section).strip());
    assertEquals(
        "Before",
        FollowUpAnalyzer.withoutClosedFindingNames(
                "Before\n\n" + ReadBackMarkers.PREVIOUS_START + "\n- cut off")
            .strip());
    assertEquals(
        "Before\nVerdict",
        FollowUpAnalyzer.withoutClosedFindingNames(
            "Before\n" + ReadBackMarkers.STATUS + "\nVerdict"));
    assertEquals("", ReadBackMarkers.markedAsStatus(""));
  }

  /** A control: a body carrying no such section is returned unchanged. */
  @Test
  void leavesABodyWithNoClosedFindingsSectionAlone() {
    var body = "ThrillhouseBot requested changes — see inline.\n\n- src/A.java:10 — a finding";
    assertEquals(body, FollowUpAnalyzer.withoutClosedFindingNames(body));
  }

  /**
   * The section ends at its own bullets. A list that merely follows it, past the separating blank,
   * belongs to the review — swallowing it would drop real prior findings out of the context.
   */
  @Test
  void keepsABulletParagraphThatMerelyFollowsTheClosedFindingsSection() {
    var body =
        """
        ThrillhouseBot requested changes — see inline.

        ThrillhouseBot closed 1 previous finding(s) this round:

        - src/A.java:10 — Missing null check

        - src/C.java:30 — Unbounded retry loop
        - src/D.java:40 — Missing timeout\
        """;

    var kept = FollowUpAnalyzer.withoutClosedFindingNames(body);

    assertFalse(kept.contains("Missing null check"), kept);
    assertTrue(
        kept.contains("Unbounded retry loop"), "a following bullet list was swallowed: " + kept);
    assertTrue(kept.contains("Missing timeout"), kept);
  }

  // ---------------------------------------------------------------------------------------------
  // #726 — an anchor the maintainer has already litigated twice stops attracting fresh speculative
  // items. Only the class that never posts inline is eligible, and only distinct dispositioned
  // findings count.
  // ---------------------------------------------------------------------------------------------

  /** A finding routed to "Things to double-check": low confidence, risk below high. */
  private static ReviewResponse.Finding speculative(String file, int line, String title) {
    return ReviewResponse.Finding.builder()
        .risk("medium")
        .confidence("low")
        .file(file)
        .line(line)
        .title(title)
        .description(title)
        .build();
  }

  /** A path holding a character the bot does not post, and the path it is posted as. */
  private static final String HIDDEN_PATH = "src/a\u200Bb.java";

  private static final String SHOWN_PATH = "src/ab.java";

  private static final String SHARED_TITLE = "Unchecked input";

  /** A path the bot posts as a code element. */
  private static final String PIPE_PATH = "src/a|b.java";

  /** A third path, posted as itself, beside the two that post as one name. */
  private static final String OTHER_PATH = "src/c.java";

  /** A directive naming the finding on {@link #OTHER_PATH}. */
  private static final String NAMES_OTHER =
      "\n\n@thrillhousebot resolved `src/c.java:10` — " + SHARED_TITLE;

  /** A directive copied from what the bot posted for either finding at line 10 of those paths. */
  private static final String NAMES_SHOWN =
      "@thrillhousebot resolved `src/ab.java:10` — " + SHARED_TITLE;

  private static String sharedTitleJson(String... paths) {
    var findings = new ArrayList<String>();
    for (var path : paths) {
      findings.add(
          "{\"risk\": \"medium\", \"file\": \""
              + path
              + "\", \"line\": 10, \"title\": \""
              + SHARED_TITLE
              + "\", \"description\": \"d\"}");
    }
    return "{\"findings\": [" + String.join(", ", findings) + "]}";
  }

  private List<ReviewResult.PreviousFindingStatus> sharedTitleBackstop(
      String body, String... paths) {
    var resolver =
        new DiffLineResolver(
            Map.of(
                HIDDEN_PATH,
                patch(10),
                SHOWN_PATH,
                patch(10),
                OTHER_PATH,
                patch(10),
                PIPE_PATH,
                patch(10)));
    return analyzer.unreportedUnresolvedStatusesFromParsed(
        analyzer.parsePreviousResponses(List.of(sharedTitleJson(paths))),
        List.of(),
        List.of(),
        List.of(maintainerSays(body)),
        resolver,
        BOT_ID,
        KnownWriters.ALL);
  }

  /**
   * The backstop over one round per path, newest first, so the last path is an older round. This
   * round reports nothing, and every finding is still in the diff, so each one reaches {@link
   * FollowUpAnalyzer#heldPreviousFindings}.
   */
  private List<FollowUpAnalyzer.HeldPrevious> heldOlderRounds(
      String decline, String... pathsNewestFirst) {
    var rounds = new ArrayList<ReviewResponse>();
    for (var path : pathsNewestFirst) {
      rounds.add(analyzer.parseResponse(sharedTitleJson(path)));
    }
    return analyzer.heldPreviousFindings(
        rounds,
        List.of(),
        new FollowUpAnalyzer.ReplyThreads(List.of(), BOT_ID, KnownWriters.ALL),
        List.of(maintainerSays(decline)),
        new DiffLineResolver(
            Map.of(HIDDEN_PATH, patch(10), SHOWN_PATH, patch(10), OTHER_PATH, patch(10))),
        Map.of(),
        () -> "+unrelated();");
  }

  // A path holding an invisible character is named by the path the bot posts for it.
  @Test
  void backstopClearsAFindingNamedByThePathPostedForIt() {
    assertEquals(List.of(), heldIds(sharedTitleBackstop(NAMES_SHOWN, HIDDEN_PATH)));
    assertEquals(List.of(), heldIds(sharedTitleBackstop(NAMES_SHOWN, SHOWN_PATH)));
  }

  // The commands the agent block posts, copied from the comment's source, clear and decline.
  @Test
  void aDirectiveCopiedFromTheSourceOfACodeElementNamesItsFinding() {
    var name = MarkdownSafe.codeSpan(PIPE_PATH + ":10");
    assertTrue(name.startsWith("<code>"), name);

    assertEquals(
        List.of(),
        heldIds(
            sharedTitleBackstop(
                "@thrillhousebot resolved " + name + " — " + SHARED_TITLE, PIPE_PATH)));
    assertEquals(
        List.of(),
        heldIds(sharedTitleBackstop(NAMES_SHOWN.replace("`src/ab.java:10`", name), PIPE_PATH)));
    var previous = analyzer.parseResponse(sharedTitleJson(PIPE_PATH)).findings();
    assertNotEquals(
        "unresolved",
        analyzer
            .recheckDeclines(
                previous,
                List.of(bothUnresolved().getFirst()),
                List.of(),
                List.of(
                    maintainerSays(
                        "@thrillhousebot declined "
                            + name
                            + " — "
                            + SHARED_TITLE
                            + "\nThe input is checked by the caller.")),
                BOT_ID,
                KnownWriters.ALL,
                () -> "code")
            .getFirst()
            .status());
  }

  // Two findings posted as one name with one title: the directive cannot say which, so both hold.
  // A third finding of the round is still named by its own directive.
  @Test
  void backstopHoldsBothFindingsADirectiveCannotTellApart() {
    assertEquals(
        List.of(1, 2),
        heldIds(
            sharedTitleBackstop(NAMES_SHOWN + NAMES_OTHER, HIDDEN_PATH, SHOWN_PATH, OTHER_PATH)));
  }

  // The latest round's finding and an older round's still-open one post as one name: the model
  // path and the backstop each read the directive against both, so neither is cleared.
  @Test
  void aNameTwoRoundsPostAlikeHoldsBothFindings() {
    var older = analyzer.parseResponse(sharedTitleJson(SHOWN_PATH));
    var newer = analyzer.parseResponse(sharedTitleJson(HIDDEN_PATH));
    var rounds = List.of(newer, older);
    var conversation = List.of(maintainerSays(NAMES_SHOWN));
    var unresolved = List.of(bothUnresolved().getFirst());

    assertEquals(
        unresolved,
        analyzer.clearNamedInConversation(
            FollowUpAnalyzer.PreviousRound.over(rounds),
            unresolved,
            conversation,
            List.of(),
            BOT_ID,
            KnownWriters.ALL));
    assertEquals(
        unresolved,
        analyzer.recheckDeclines(
            FollowUpAnalyzer.PreviousRound.over(rounds),
            unresolved,
            List.of(),
            List.of(
                maintainerSays(
                    NAMES_SHOWN.replace("resolved", "declined")
                        + "\nThe input is checked by the caller.")),
            BOT_ID,
            KnownWriters.ALL,
            () -> "code"));
    var resolver = new DiffLineResolver(Map.of(HIDDEN_PATH, patch(10), SHOWN_PATH, patch(10)));
    var held =
        analyzer.unreportedUnresolvedStatusesFromParsed(
            rounds,
            List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed")),
            List.of(),
            conversation,
            resolver,
            BOT_ID,
            KnownWriters.ALL);
    assertEquals(1, held.size(), held.toString());
  }

  // No stored round shares nothing; an absent round raised nothing.
  @Test
  void previousRoundOverNoRoundsHasNothingToHold() {
    assertEquals(
        new FollowUpAnalyzer.PreviousRound(List.of(), Set.of()),
        FollowUpAnalyzer.PreviousRound.over(null));
    var round = analyzer.parseResponse(sharedTitleJson(SHOWN_PATH));
    var withAbsent = new ArrayList<ReviewResponse>();
    withAbsent.add(round);
    withAbsent.add(null);
    assertEquals(Set.of(), FollowUpAnalyzer.sharedAcrossRounds(withAbsent));
  }

  // A decline naming two findings posted as one name declines neither in the backstop.
  @Test
  void backstopHoldsBothFindingsADeclineCannotTellApart() {
    assertEquals(
        List.of(1, 2),
        heldIds(
            sharedTitleBackstop(
                NAMES_SHOWN.replace("resolved", "declined")
                    + "\nThe input is checked by the caller.",
                HIDDEN_PATH,
                SHOWN_PATH)));
  }

  // The same decline the backstop applies to a unique older finding — a blank line, then a reason
  // the reviewed code does not contradict — justifies that finding, and holds both when an older
  // finding and another post as the one path:line the comment names.
  @Test
  void anOlderRoundDeclineJustifiesAUniqueNameAndHoldsBothPostedAsOne() {
    var decline =
        """
        @thrillhousebot declined `src/ab.java:10` — %s

        The column name comes from an allow-list, never from the request.
        """
            .formatted(SHARED_TITLE);

    var alone = heldOlderRounds(decline, OTHER_PATH, SHOWN_PATH);
    var named =
        alone.stream()
            .filter(entry -> SHOWN_PATH.equals(entry.finding().file()))
            .findFirst()
            .orElseThrow();
    assertFalse(named.holdsOpen());
    assertEquals(FollowUpAnalyzer.EARLIER_ROUND_ID, named.status().id());
    assertEquals("justified", named.status().status());
    assertEquals(FollowUpAnalyzer.conversationDeclinedNote(BOT_ID), named.status().note());
    assertEquals(
        new ReviewResult.EarlierRound(named.finding(), null), named.status().earlierRound());

    var both = heldOlderRounds(decline, HIDDEN_PATH, SHOWN_PATH);
    assertEquals(2, both.size(), both.toString());
    assertTrue(both.stream().anyMatch(entry -> HIDDEN_PATH.equals(entry.finding().file())));
    assertTrue(both.stream().anyMatch(entry -> SHOWN_PATH.equals(entry.finding().file())));
    assertTrue(both.stream().allMatch(FollowUpAnalyzer.HeldPrevious::holdsOpen), both.toString());
    assertTrue(
        both.stream().allMatch(entry -> FollowUpAnalyzer.HELD_NOTE.equals(entry.status().note())),
        both.toString());
  }

  // A maintainer quoting the command inside a code element is not using it.
  @Test
  void aDirectiveQuotedInsideACodeElementClearsNothing() {
    var quoted =
        "<code>&#96;&#64;<span></span>thrillhousebot resolved src&#47;A&#46;java&#58;10 — SQL"
            + " injection&#96;</code>";

    assertEquals(List.of(1, 2), heldIds(backstopWith(List.of(maintainerSays(quoted)))));
  }

  @Test
  void clearNamedInConversationHoldsBothFindingsADirectiveCannotTellApart() {
    var previous = analyzer.parseResponse(sharedTitleJson(HIDDEN_PATH, SHOWN_PATH)).findings();

    var rewritten =
        analyzer.clearNamedInConversation(
            previous,
            bothUnresolved(),
            List.of(maintainerSays(NAMES_SHOWN)),
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(bothUnresolved(), rewritten);
    assertEquals(
        List.of("resolved"),
        analyzer
            .clearNamedInConversation(
                List.of(previous.getFirst()),
                List.of(bothUnresolved().getFirst()),
                List.of(maintainerSays(NAMES_SHOWN)),
                BOT_ID,
                KnownWriters.ALL)
            .stream()
            .map(ReviewResponse.PreviousFindingStatus::status)
            .toList());
  }

  @Test
  void aConversationDeclineNamesNeitherFindingItCannotTellApart() {
    var previous =
        analyzer.parseResponse(sharedTitleJson(HIDDEN_PATH, SHOWN_PATH, OTHER_PATH)).findings();
    var decline =
        maintainerSays(
            "@thrillhousebot declined `src/ab.java:10` — "
                + SHARED_TITLE
                + "\nThe input is checked by the caller.\n\n"
                + "@thrillhousebot declined `src/c.java:10` — "
                + SHARED_TITLE
                + "\nThe input is checked by the caller.");
    var threeUnresolved =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still present"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still present"),
            new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still present"));

    var statuses =
        analyzer
            .recheckDeclines(
                previous,
                threeUnresolved,
                List.of(),
                List.of(decline),
                BOT_ID,
                KnownWriters.ALL,
                () -> "code")
            .stream()
            .map(ReviewResponse.PreviousFindingStatus::status)
            .toList();

    assertEquals(List.of("unresolved", "unresolved"), statuses.subList(0, 2));
    assertNotEquals("unresolved", statuses.get(2));
    var unplaceable =
        List.of(
            new ReviewResponse.PreviousFindingStatus(0, "unresolved", "out of range"),
            new ReviewResponse.PreviousFindingStatus(9, "unresolved", "out of range"),
            new ReviewResponse.PreviousFindingStatus(3, "resolved", "fixed"));
    assertEquals(
        unplaceable,
        analyzer.recheckDeclines(
            previous,
            unplaceable,
            List.of(),
            List.of(decline),
            BOT_ID,
            KnownWriters.ALL,
            () -> "code"),
        "only an in-range unresolved status is matched against a conversation decline");
    assertNotEquals(
        "unresolved",
        analyzer
            .recheckDeclines(
                List.of(previous.getFirst()),
                List.of(bothUnresolved().getFirst()),
                List.of(),
                List.of(decline),
                BOT_ID,
                KnownWriters.ALL,
                () -> "code")
            .getFirst()
            .status());
  }

  @Test
  void aReRaisedFindingIsKeptWhenTheDirectiveCannotTellItsPriorApart() {
    var hidden = speculative(HIDDEN_PATH, 10, SHARED_TITLE);
    var shown = speculative(SHOWN_PATH, 10, SHARED_TITLE);
    var cleared =
        List.of(
            IssueComments.of(
                901L,
                NAMES_SHOWN,
                new GitHubReviewClient.ReviewResponse.User("maintainer"),
                "MEMBER",
                "2026-01-02T00:00:00Z"));
    var unchanged =
        new DiffLineResolver(
            Map.of(),
            List.of(),
            DiffLineResolver.HeadFiles.NONE,
            (round, path) -> DiffLineResolver.FileChange.UNCHANGED);
    var starts = List.of(java.time.Instant.parse("2026-01-01T00:00:00Z"));

    assertEquals(
        List.of(SHARED_TITLE),
        titlesOf(
            FollowUpAnalyzer.withoutConversationCleared(
                roundOf(shown),
                List.of(roundOf(hidden, shown)),
                starts,
                cleared,
                unchanged,
                BOT_ID,
                KnownWriters.ALL)));
    assertEquals(
        List.of(),
        titlesOf(
            FollowUpAnalyzer.withoutConversationCleared(
                roundOf(shown),
                List.of(roundOf(shown)),
                starts,
                cleared,
                unchanged,
                BOT_ID,
                KnownWriters.ALL)));
  }

  @Test
  void anAnchorStaysLitigatedUnderTheNameItsFileHasNow() {
    var title = "A reworded block message drops the 30s floor";
    var moved =
        new DiffLineResolver(
            Map.of(),
            List.of(),
            DiffLineResolver.HeadFiles.NONE,
            new DiffLineResolver.RoundChanges() {
              @Override
              public DiffLineResolver.FileChange since(int round, String path) {
                return whereabouts(round, path).change();
              }

              @Override
              public DiffLineResolver.Whereabouts whereabouts(int round, String path) {
                return new DiffLineResolver.Whereabouts(
                    DiffLineResolver.FileChange.CHANGED, "lib/A.java", null, true);
              }
            });
    var titles = new HashMap<String, List<String>>();
    for (var file : List.of("lib/A.java", "src/A.java")) {
      titles.put(
          file,
          titlesOf(
              FollowUpAnalyzer.withoutPreviouslyLitigated(
                  withCurrent(speculative(file, 12, title)),
                  List.of(roundOf(LITIGATED_TWO), roundOf(LITIGATED_ONE)),
                  List.of(),
                  bothCleared(),
                  BOT_ID,
                  KnownWriters.ALL,
                  moved)));
    }

    assertEquals(Map.of("lib/A.java", List.of(), "src/A.java", List.of(title)), titles);
  }

  @Test
  void aFindingADirectiveCannotTellApartDoesNotCountAsLitigated() {
    var current =
        withCurrent(speculative("src/A.java", 12, "A reworded block message drops the 30s floor"));
    var twin = speculative("src/A\u200B.java", 11, LITIGATED_TWO.title());

    var pruned =
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            current,
            List.of(roundOf(LITIGATED_TWO, twin), roundOf(LITIGATED_ONE)),
            List.of(),
            bothCleared(),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(List.of("A reworded block message drops the 30s floor"), titlesOf(pruned));
  }

  private static ReviewResponse roundOf(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder().findings(List.of(findings)).build();
  }

  private static GitHubCommentClient.IssueComment clears(ReviewResponse.Finding finding, long id) {
    return IssueComments.of(
        id,
        "@thrillhousebot resolved `"
            + finding.file()
            + ":"
            + finding.line()
            + "` — "
            + finding.title(),
        new GitHubReviewClient.ReviewResponse.User("maintainer"),
        "MEMBER");
  }

  private static final ReviewResponse.Finding LITIGATED_ONE =
      speculative("src/A.java", 10, "Wording rules match only the exact noun phrase");

  private static final ReviewResponse.Finding LITIGATED_TWO =
      speculative("src/A.java", 11, "The block pattern over-matches the generic wording");

  /** The two prior rounds, newest first, whose findings the maintainer cleared. */
  private static List<ReviewResponse> twiceLitigatedRounds() {
    return List.of(roundOf(LITIGATED_TWO), roundOf(LITIGATED_ONE));
  }

  private static List<GitHubCommentClient.IssueComment> bothCleared() {
    return List.of(clears(LITIGATED_ONE, 901L), clears(LITIGATED_TWO, 902L));
  }

  private static ReviewResponse withCurrent(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder()
        .findings(List.of(findings))
        .previousFindingsStatus(
            List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
        .summary(
            ReviewResponse.Summary.builder()
                .totalFindings(findings.length)
                .medium(findings.length)
                .overallAssessment("a")
                .prPurpose("p")
                .build())
        .build();
  }

  private static List<String> titlesOf(ReviewResponse response) {
    return response.findings().stream().map(ReviewResponse.Finding::title).toList();
  }

  @Test
  void aMissingPriorRoundListLeavesTheResponseAsItIs() {
    var current = withCurrent(speculative("src/A.java", 12, "A new observation"));

    var pruned =
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            current,
            null,
            List.of(),
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(List.of("A new observation"), titlesOf(pruned));
  }

  @Test
  void withholdsAThirdSpeculativeItemOnATwiceClearedAnchor() {
    var current =
        withCurrent(
            speculative("src/A.java", 12, "A reworded block message drops the 30s floor"),
            speculative("src/Other.java", 4, "Unrelated, on an anchor nobody litigated"));

    var pruned =
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            current,
            twiceLitigatedRounds(),
            List.of(),
            bothCleared(),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(List.of("Unrelated, on an anchor nobody litigated"), titlesOf(pruned));
    assertEquals(
        current.previousFindingsStatus(),
        pruned.previousFindingsStatus(),
        "previous-findings accounting is untouched");
    assertEquals(1, pruned.summary().totalFindings(), "the summary counts are recounted");
  }

  private static GitHubCommentClient.IssueComment declinesLitigated(
      ReviewResponse.Finding finding, long id) {
    return declines(
        id,
        "@thrillhousebot declined `"
            + finding.file()
            + ":"
            + finding.line()
            + "` — "
            + finding.title()
            + "\n\nThe wording is deliberate.");
  }

  @Test
  void countsAConversationDeclineAsADisposition() {
    // The decline directive is the other action a thread-less finding's maintainer has (#709), so
    // two declines on one anchor settle it the way two clears or two thread replies do.
    var pruned =
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            withCurrent(speculative("src/A.java", 12, "A third hypothesis on the same lines")),
            twiceLitigatedRounds(),
            List.of(),
            List.of(declinesLitigated(LITIGATED_ONE, 901L), declinesLitigated(LITIGATED_TWO, 902L)),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(List.of(), titlesOf(pruned));
  }

  @Test
  void countsAMaintainerReplyOnTheFindingsThreadAsADisposition() {
    // The other half of a disposition: a finding that did post inline was answered on its thread.
    var replies =
        List.of(
            comment(100L, null, "src/A.java", "**MEDIUM — " + LITIGATED_ONE.title() + "**", BOT),
            comment(101L, 100L, "src/A.java", "Deliberate — see the issue history", "maintainer"),
            comment(200L, null, "src/A.java", "**MEDIUM — " + LITIGATED_TWO.title() + "**", BOT),
            comment(201L, 200L, "src/A.java", "Also deliberate", "maintainer"));

    var pruned =
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            withCurrent(speculative("src/A.java", 12, "A third hypothesis on the same lines")),
            twiceLitigatedRounds(),
            replies,
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(List.of(), titlesOf(pruned));
  }

  @Test
  void keepsAFindingThatPostsInlineHoweverOftenTheAnchorWasLitigated() {
    var confident =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/A.java")
            .line(12)
            .title("The floor is dropped outright")
            .description("d")
            .build();

    var pruned =
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            withCurrent(confident),
            twiceLitigatedRounds(),
            List.of(),
            bothCleared(),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(List.of("The floor is dropped outright"), titlesOf(pruned));
  }

  @Test
  void keepsASecondSpeculativeItemAfterOnlyOneDisposition() {
    // One decline settles one hypothesis; a second look at the same lines is ordinary review.
    var pruned =
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            withCurrent(speculative("src/A.java", 12, "A second hypothesis on the same lines")),
            twiceLitigatedRounds(),
            List.of(),
            List.of(clears(LITIGATED_ONE, 901L)),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(List.of("A second hypothesis on the same lines"), titlesOf(pruned));
  }

  @Test
  void countsOneDefectArguedTwiceAsOneLitigation() {
    // The same finding carried across rounds and cleared in each is one argument, not two.
    var repeated = speculative("src/A.java", 10, LITIGATED_ONE.title());

    var pruned =
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            withCurrent(speculative("src/A.java", 12, "A second hypothesis on the same lines")),
            List.of(roundOf(repeated), roundOf(LITIGATED_ONE)),
            List.of(),
            List.of(clears(LITIGATED_ONE, 901L), clears(repeated, 902L)),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(List.of("A second hypothesis on the same lines"), titlesOf(pruned));
  }

  @Test
  void leavesOtherAnchorsAlone() {
    var pruned =
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            withCurrent(
                speculative("src/B.java", 12, "Same lines, another file"),
                speculative("src/A.java", 40, "Same file, far from the litigated lines")),
            twiceLitigatedRounds(),
            List.of(),
            bothCleared(),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of()));

    assertEquals(
        List.of("Same lines, another file", "Same file, far from the litigated lines"),
        titlesOf(pruned));
  }

  @Test
  void keepsEverythingWhenNoPriorFindingWasDispositioned() {
    var untouched = withCurrent(speculative("src/A.java", 12, "A third hypothesis"));

    assertSame(
        untouched,
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            untouched,
            twiceLitigatedRounds(),
            List.of(),
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())),
        "no maintainer acted, so nothing has been litigated");
  }

  @Test
  void keepsEverythingWithNothingToCompareAgainst() {
    var empty = ReviewResponse.builder().build();
    assertSame(
        empty,
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            empty,
            twiceLitigatedRounds(),
            List.of(),
            bothCleared(),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));

    var firstRound = withCurrent(speculative("src/A.java", 12, "A first hypothesis"));
    assertSame(
        firstRound,
        FollowUpAnalyzer.withoutPreviouslyLitigated(
            firstRound,
            List.of(),
            List.of(),
            bothCleared(),
            BOT_ID,
            KnownWriters.ALL,
            new DiffLineResolver(Map.of())));
  }

  private static ReviewResponse.Finding openFinding(int line, String title, String description) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file("src/Open.java")
        .line(line)
        .title(title)
        .description(description)
        .suggestionOld("anchor" + line + "();")
        .build();
  }

  @Test
  void stillOpenFindingsListsTheModelsUnresolvedThenEveryBackstopHoldByIdentity() {
    var first = openFinding(10, "Missing null check on the account", "The account may be absent.");
    var second = openFinding(40, "Retry loop never backs off", "The loop spins on failure.");
    var third = openFinding(70, "Cache key ignores the tenant", "Two tenants share entries.");
    var held = openFinding(100, "Timeout is never applied", "The client waits forever.");
    var restatedHold =
        openFinding(11, "Missing null check on account", "The account may be absent.");

    var open =
        FollowUpAnalyzer.stillOpenFindings(
            List.of(first, second, third),
            List.of(
                new ReviewResponse.PreviousFindingStatus(3, "unresolved", "re-raised this round"),
                new ReviewResponse.PreviousFindingStatus(2, "resolved", "fixed"),
                new ReviewResponse.PreviousFindingStatus(1, "UNRESOLVED", "still there"),
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", "reported twice"),
                new ReviewResponse.PreviousFindingStatus(0, "unresolved", "no such finding"),
                new ReviewResponse.PreviousFindingStatus(9, "unresolved", "no such finding")),
            List.of(
                new FollowUpAnalyzer.HeldPrevious(
                    new ReviewResult.PreviousFindingStatus(1, "unresolved", "held"), held),
                new FollowUpAnalyzer.HeldPrevious(
                    new ReviewResult.PreviousFindingStatus(2, "unresolved", "held"),
                    restatedHold)));

    // The resolved one and the ids naming nothing are gone; an id reported twice is one finding.
    // Every hold is listed, the one that reads like a kept finding included: it is its own thread
    // and the "Still present" count names it (#934).
    assertEquals(
        List.of(
            Finding.fromAiResponse(first),
            Finding.fromAiResponse(third),
            Finding.fromAiResponse(held),
            Finding.fromAiResponse(restatedHold)),
        open);
  }

  @Test
  void withoutPhantomUnresolvedDropsRepeatedAndOutOfRangeUnresolvedIdsOnly() {
    var previous = List.of(openFinding(10, "One", "d"), openFinding(20, "Two", "d"));
    var resolvedOutOfRange = new ReviewResponse.PreviousFindingStatus(7, "resolved", "kept");
    var first = new ReviewResponse.PreviousFindingStatus(1, "unresolved", "first");
    var resolvedTwo = new ReviewResponse.PreviousFindingStatus(2, "resolved", "fixed");
    var statuses =
        List.of(
            first,
            new ReviewResponse.PreviousFindingStatus(1, "UNRESOLVED", "again"),
            new ReviewResponse.PreviousFindingStatus(0, "unresolved", "none"),
            new ReviewResponse.PreviousFindingStatus(3, "unresolved", "none"),
            resolvedTwo,
            resolvedOutOfRange);

    assertEquals(
        List.of(first, resolvedTwo, resolvedOutOfRange),
        FollowUpAnalyzer.withoutPhantomUnresolved(previous, statuses));
    var clean = List.of(first, resolvedTwo);
    assertSame(clean, FollowUpAnalyzer.withoutPhantomUnresolved(previous, clean));
    // Nothing persisted to map ids onto: the statuses are the only hold, so they stay.
    assertSame(statuses, FollowUpAnalyzer.withoutPhantomUnresolved(List.of(), statuses));
  }

  @Test
  void heldPreviousFindingsKeepsTheHeldFindingBesideItsStatus() {
    var prior = analyzer.parsePreviousResponses(List.of(PREVIOUS_JSON));
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    var held =
        analyzer.heldPreviousFindings(
            prior,
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(List.of(), BOT_ID, KnownWriters.ALL),
            List.of(),
            resolver,
            Map.of(),
            null);

    assertEquals(
        backstopWith(List.of()), held.stream().map(FollowUpAnalyzer.HeldPrevious::status).toList());
    assertEquals(2, held.size());
    for (var hold : held) {
      assertEquals(
          prior.get(0).findings().get(hold.status().id() - 1),
          hold.finding(),
          "the held finding is the one its round-relative id names");
    }
  }

  // #947: a maintainer's reply on the thread of a finding an older round raised.

  private static final String RACE_ROUND_JSON =
      """
      {"findings": [
        {"risk": "high", "file": "src/A.java", "line": 10, "title": "Race on shared counter",
         "description": "concurrent requests race on the counter"},
        {"risk": "medium", "file": "src/B.java", "line": 5, "title": "Missing null check",
         "description": "may NPE"}
      ]}
      """;

  private static final String RACE_WRONG_DECLINE =
      "Declining: it cannot run concurrently, requests are serialized.";

  private static List<GitHubReviewClient.PullRequestComment> earlierRaceThread(String... replies) {
    var comments = new ArrayList<GitHubReviewClient.PullRequestComment>();
    comments.add(
        comment(
            100L,
            null,
            "src/A.java",
            "**🟠 HIGH — Race on shared counter**\n\n" + SuggestionFormatter.findingMarker(1),
            BOT));
    for (var i = 0; i < replies.length; i++) {
      comments.add(comment(101L + i, 100L, "src/A.java", replies[i], "maintainer"));
    }
    return comments;
  }

  private List<FollowUpAnalyzer.HeldPrevious> raceBackstop(
      FollowUpAnalyzer backstop,
      List<GitHubReviewClient.PullRequestComment> threads,
      Supplier<String> code) {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));
    return backstop.heldPreviousFindings(
        backstop.parsePreviousResponses(List.of(RACE_ROUND_JSON)),
        List.of(),
        new FollowUpAnalyzer.ReplyThreads(threads, BOT_ID, KnownWriters.ALL),
        List.of(),
        resolver,
        Map.of(),
        code);
  }

  private static FollowUpAnalyzer.HeldPrevious race(List<FollowUpAnalyzer.HeldPrevious> entries) {
    return entries.stream()
        .filter(e -> "Race on shared counter".equals(e.finding().title()))
        .findFirst()
        .orElseThrow();
  }

  /**
   * A standing decline names no finding by id, and carries the finding and its own thread (root
   * 100, found by marker and title) instead (#958).
   */
  private static void assertStands(FollowUpAnalyzer.HeldPrevious entry) {
    assertFalse(entry.holdsOpen());
    assertEquals(
        new ReviewResult.PreviousFindingStatus(
            FollowUpAnalyzer.EARLIER_ROUND_ID,
            "justified",
            FollowUpAnalyzer.STANDING_DECLINE_NOTE,
            new ReviewResult.EarlierRound(entry.finding(), 100L)),
        entry.status());
  }

  @Test
  void earlierRoundDeclineWithAnUnconfirmedConcurrencyPremiseIsHeld() {
    var entries =
        raceBackstop(analyzer, earlierRaceThread(RACE_WRONG_DECLINE), () -> "+counter.bump();");

    assertEquals(2, entries.size());
    var entry = race(entries);
    assertTrue(entry.holdsOpen());
    assertEquals(1, entry.status().id());
    assertTrue(entry.status().note().startsWith(RebuttalContradiction.NOTE_LEAD_IN));
    assertTrue(entry.status().note().contains("no review has weighed"), entry.status().note());
  }

  /**
   * #963 (round 14, go #187): the diff's own comment says the instance is shared by every request
   * goroutine, so the held decline's note quotes it instead of claiming the diff cannot confirm it.
   */
  @Test
  void earlierRoundDeclineHeldOnAStatedConcurrencyQuotesWhatTheCodeSays() {
    var entry =
        race(
            raceBackstop(
                analyzer,
                earlierRaceThread(RACE_WRONG_DECLINE),
                () ->
                    """
                     type Counter struct {
                    +// Counter is shared by every net/http goroutine serving /reconcile.
                    +counter.bump();
                    -// removed: called from multiple threads\
                    """));

    assertTrue(entry.holdsOpen());
    var note = entry.status().note();
    assertTrue(note.startsWith(RebuttalContradiction.NOTE_LEAD_IN), note);
    assertTrue(note.contains("the reviewed code says this path runs concurrently"), note);
    assertTrue(note.contains("shared by every net/http goroutine"), note);
    assertFalse(note.contains("cannot confirm"), note);
    assertTrue(note.endsWith("Reply again to keep the decline."), note);
  }

  private String heldNote(String reviewedCode) {
    return race(raceBackstop(analyzer, earlierRaceThread(RACE_WRONG_DECLINE), () -> reviewedCode))
        .status()
        .note();
  }

  /** A statement the line denies is never quoted as stating concurrency. */
  @Test
  void earlierRoundDeclineHeldOnADeniedConcurrencyKeepsTheUnconfirmedReason() {
    var note =
        heldNote(
            """
            +// rejects concurrent requests — one worker per shard
            +// not shared by every goroutine, guarded by the mutex
            +counter.bump();\
            """);

    assertTrue(note.contains("no review has weighed"), note);
    assertFalse(note.contains("says this path runs concurrently"), note);
  }

  /**
   * A denial word well before an affirmative statement on the same line does not deny it; the same
   * word right before the statement does.
   */
  @Test
  void onlyADenialJustBeforeTheStatementDeniesIt() {
    var far =
        heldNote(
            "+// Not a cache: it is reset on every deploy, and it is shared by every request"
                + " goroutine.");
    assertTrue(far.contains("says this path runs concurrently"), far);

    var near = heldNote("+// Not shared by every request goroutine.");
    assertTrue(near.contains("no review has weighed"), near);

    // A guard word governing another clause does not deny the statement.
    for (var line :
        List.of(
            "+// The lock guards every field, which is shared by every request goroutine.",
            "+// The lock guards every field. The counter itself is shared by every request"
                + " goroutine.")) {
      var note = heldNote(line);
      assertTrue(note.contains("says this path runs concurrently"), note);
    }
    var governed = heldNote("+// Counter is never called from multiple threads.");
    assertTrue(governed.contains("no review has weighed"), governed);

    // A guard right before the statement protects shared state; it still says the path is shared.
    for (var protecting :
        List.of(
            "+// The lock guards each field shared by every request goroutine.",
            "+// The mutex serializes concurrent requests to the counter.")) {
      var note = heldNote(protecting);
      assertTrue(note.contains("says this path runs concurrently"), note);
    }
    // A verb refusing the statement's subject right before it denies it.
    for (var refusing :
        List.of(
            "+// The handler rejects concurrent requests with 409.",
            "+// The config prohibits concurrent access.",
            "+// The scheduler excludes concurrent callers.",
            "+// The cache doesn't support concurrent use.",
            "+// The workers aren’t shared by every request goroutine.",
            "+// The pool shouldn't be shared across goroutines.",
            // Any words between the verb and the statement in one clause change nothing.
            "+// The handler rejects all concurrent requests with 409.",
            "+// The config prevents any simultaneous concurrent access.",
            "+// The scheduler explicitly refuses the concurrent callers.",
            "+// The handler rejects incoming duplicated concurrent requests with 409.",
            "+// The gate blocks every write accessed from multiple threads.")) {
      var note = heldNote(refusing);
      assertTrue(note.contains("no review has weighed"), refusing + " -> " + note);
    }
    // A refusing verb before a subordinate clause refuses its own object, not the statement.
    for (var otherObject :
        List.of(
            "+// This prevents a deadlock when called from multiple threads.",
            "+// The gate blocks the caller until concurrent requests drain.")) {
      var note = heldNote(otherObject);
      assertTrue(note.contains("says this path runs concurrently"), otherObject + " -> " + note);
    }
    // A refusing verb is read back through the whole clause, however far from the statement.
    var farRefusal =
        heldNote(
            "+// The limiter rejects by returning 429 on each attempt for every one of the"
                + " concurrent requests.");
    assertTrue(farRefusal.contains("no review has weighed"), farRefusal);
  }

  /**
   * A diff can state concurrency in words {@code STATED_CONCURRENCY} does not match, so the note
   * held without a quote never claims the reviewed code cannot confirm it.
   */
  @Test
  void aHeldNoteWithoutAQuoteNeverSaysTheCodeCannotConfirmConcurrency() {
    for (var unmatched :
        List.of(
            "+// Multiple threads call tracker.bump() on every request.",
            "+// Requests arrive at this handler in parallel.")) {
      var note = heldNote(unmatched);
      assertTrue(note.contains("no review has weighed"), unmatched + " -> " + note);
      assertTrue(note.contains("not taken on faith"), note);
      assertFalse(note.contains("cannot confirm"), note);
    }
  }

  /** A diff section is the declined file's only when its a/ or b/ path is that file exactly. */
  @Test
  void aDiffSectionIsTheFilesOnlyByAnExactPath() {
    var suffix =
        heldNote(
            """
            diff --git a/other/src/A.java b/other/src/A.java
            +// Pool is shared by every request goroutine.\
            """);
    assertTrue(suffix.contains("no review has weighed"), suffix);

    var malformed =
        heldNote(
            """
            diff --git src/A.java src/A.java
            +// Pool is shared by every request goroutine.\
            """);
    assertTrue(malformed.contains("no review has weighed"), malformed);
    var noNewPath =
        heldNote(
            """
            diff --git a/src/A.java
            +// Pool is shared by every request goroutine.\
            """);
    assertTrue(noNewPath.contains("no review has weighed"), noNewPath);

    var renamedTo =
        heldNote(
            """
            diff --git a/src/Old.java b/src/A.java
            +// Counter is shared by every request goroutine.\
            """);
    assertTrue(renamedTo.contains("says this path runs concurrently"), renamedTo);

    var renamedFrom =
        heldNote(
            """
            diff --git a/src/A.java b/src/Counter.java
            +// Counter is shared by every request goroutine.\
            """);
    assertTrue(renamedFrom.contains("says this path runs concurrently"), renamedFrom);
  }

  /** Only the declined finding's own file is read for the statement. */
  @Test
  void aConcurrencyStatementInAnotherFileIsNotQuoted() {
    var otherFile =
        heldNote(
            """
            ### src/Other.java (modified, +1 -0)
            +// Pool is shared by every request goroutine.
            diff --git a/src/A.java b/src/A.java
            +counter.bump();\
            """);
    assertTrue(otherFile.contains("no review has weighed"), otherFile);

    var ownFile =
        heldNote(
            """
            diff --git a/src/Other.java b/src/Other.java
            +counter.reset();
            ### src/A.java (modified, +1 -0)
            +// Counter is shared by every request goroutine.\
            """);
    assertTrue(ownFile.contains("says this path runs concurrently"), ownFile);
  }

  /** The common sibling phrasings of a concurrency statement are quoted too. */
  @Test
  void siblingPhrasingsOfAConcurrencyStatementAreQuoted() {
    for (var line :
        List.of(
            "+// The pool is shared across goroutines.",
            "+// The pool is shared among all threads.",
            "+// The pool is shared between requests.",
            "+// The cache is used by all goroutines.",
            "+// Tracker is safe for concurrent use.")) {
      var note = heldNote(line);
      assertTrue(note.contains("says this path runs concurrently"), line + " -> " + note);
    }
    for (var line :
        List.of(
            "+// The pool is shared by the request.", "+// The pool is shared across goroutine.")) {
      var note = heldNote(line);
      assertTrue(note.contains("no review has weighed"), line + " -> " + note);
    }
  }

  /**
   * A negator in the statement's clause denies it, however many characters its words take and up to
   * six words back; a negator or guard word in an earlier clause does not, nor does "not only".
   */
  @Test
  void aDenialReachesBackThroughItsClauseWhateverTheWordLength() {
    for (var denied :
        List.of(
            "+// The counter is not ever really shared by every request goroutine.",
            "+// Nothing in this struct is shared across goroutines.",
            "+// None of these fields are shared by every request goroutine.",
            "+// Neither field is used by all goroutines.",
            "+// Never is the pool really shared by every request goroutine.",
            // A comma sets off an aside; the negator before it still governs the statement.
            "+// It is not, in practice, a thing called from multiple threads.",
            "+// The endpoint is not, under load, shared by every request goroutine.",
            "+// The counter is not reset, it is shared by every request goroutine.")) {
      var note = heldNote(denied);
      assertTrue(note.contains("no review has weighed"), denied + " -> " + note);
    }
    for (var affirmed :
        List.of(
            "+// It is not a cache and it is shared by every request goroutine.",
            "+// There is no cache because the pool is shared by every request goroutine.",
            "+// The pool is not only shared by every request goroutine but by the workers too.",
            // A negator reaches seven words back at most, and a gap over sixteen spaces ends the
            // clause.
            "+// The pool held by the small old worker type here is shared by every request"
                + " goroutine.",
            "+// The pool is not" + " ".repeat(17) + "shared by every request goroutine.")) {
      var note = heldNote(affirmed);
      assertTrue(note.contains("says this path runs concurrently"), affirmed + " -> " + note);
    }

    var longWords =
        heldNote(
            "+// The counter is not aVeryLongCamelCaseIdentifierOfFortyChar thereby shared by every"
                + " request goroutine.");
    assertTrue(longWords.contains("no review has weighed"), longWords);

    // Neither a word over forty characters, a non-breaking or wide gap, nor a typographic
    // apostrophe hides the negator.
    for (var denied :
        List.of(
            "+// The counter is not aVeryLongCamelCaseIdentifierLongerThanFortyCharacters thereby"
                + " shared by every request goroutine.",
            "+// The counter is not shared by every request goroutine.",
            "+// The counter is not      shared by every request goroutine.",
            "+// The counter isn’t shared by every request goroutine.",
            "+// The counter is not thread-local-only shared by every request goroutine.")) {
      var note = heldNote(denied);
      assertTrue(note.contains("no review has weighed"), denied + " -> " + note);
    }

    var otherClause =
        heldNote("+// The counter is not reset; it is shared by every request goroutine.");
    assertTrue(otherClause.contains("says this path runs concurrently"), otherClause);

    var guardClause = heldNote("+// The mutex guards it: shared by every thread.");
    assertTrue(guardClause.contains("says this path runs concurrently"), guardClause);

    // The scan stops at the start of the line, and a tab is a gap like a space.
    for (var denied :
        List.of(
            "+Never shared by every request goroutine.",
            "+// The counter is not\tshared by every request goroutine.")) {
      var note = heldNote(denied);
      assertTrue(note.contains("no review has weighed"), denied + " -> " + note);
    }
    // Nothing before the statement, or an n't word longer than a contraction (an identifier),
    // denies nothing.
    for (var affirmed :
        List.of(
            "+shared by every request goroutine.",
            "+// See flag_wouldn't shared by every request goroutine.")) {
      var note = heldNote(affirmed);
      assertTrue(note.contains("says this path runs concurrently"), affirmed + " -> " + note);
    }
  }

  /** A statement wrapped across comment lines is read whole, a wrapped denial included. */
  @Test
  void aConcurrencyStatementWrappedAcrossCommentLinesIsQuotedWhole() {
    var wrapped =
        heldNote(
            """
            +// The tracker is shared by every
            +// request goroutine in the server.
            +tracker.bump();\
            """);
    assertTrue(wrapped.contains("says this path runs concurrently"), wrapped);
    assertTrue(
        wrapped.contains("shared by every request goroutine in the server."), "joined: " + wrapped);

    var javadoc =
        heldNote(
            """
            +/**
            + * The tracker is called from multiple
            + * threads at once.
            + */\
            """);
    assertTrue(javadoc.contains("called from multiple threads at once"), javadoc);

    var wrappedDenial =
        heldNote(
            """
            +// The tracker is not
            +// shared by every request goroutine.
            +tracker.bump();\
            """);
    assertTrue(wrappedDenial.contains("no review has weighed"), wrappedDenial);

    var codeBetween =
        heldNote(
            """
            +// The tracker is shared by every
            +tracker.bump();
            +// request goroutine in the server.\
            """);
    assertTrue(codeBetween.contains("no review has weighed"), codeBetween);

    // A code line that only starts like a comment marker splits the run as any code line does.
    for (var code : List.of("*p = q;", "#include <stdio.h>", "---", "**bold**")) {
      var note =
          heldNote(
              "+// The tracker is shared by every\n+"
                  + code
                  + "\n+// request goroutine in the server.");
      assertTrue(note.contains("no review has weighed"), code + " -> " + note);
    }
    // Only // and /* open a comment with no space after them; #, * and -- need one.
    for (var marker : List.of("//", "#", "*", "--", "/*")) {
      var note =
          heldNote(
              "+// The tracker is shared by every\n+"
                  + marker
                  + "request goroutine in the server.");
      var expected =
          marker.equals("//") || marker.equals("/*")
              ? "says this path runs concurrently"
              : "no review has weighed";
      assertTrue(note.contains(expected), marker + " -> " + note);
    }
  }

  // #963: a decline the model did not accept on the effective previous round is explained too.

  private static final String MODEL_REASON =
      "Decline reply says requests are handled one at a time, but Main.scala sets"
          + " server.setExecutor(Executors.newFixedThreadPool(8)).";

  private List<ReviewResponse.PreviousFindingStatus> modelUnresolved(
      FollowUpAnalyzer backstop, String note, String... replies) {
    var previous = analyzer.parsePreviousResponses(List.of(RACE_ROUND_JSON)).get(0).findings();
    return backstop.recheckDeclines(
        previous,
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", note),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")),
        earlierRaceThread(replies),
        List.of(),
        BOT_ID,
        KnownWriters.ALL,
        () -> "+counter.bump();");
  }

  /**
   * #1701: the note names what settles the finding, not a second reply. The model weighs a second
   * reply as it weighed the first, and nothing ends its hold on one the way a second reply ends the
   * decline re-check's push-back on a {@code justified}.
   */
  @Test
  void aReplyTheModelDidNotAcceptCarriesTheModelsReasonUnderTheReplyLeadIn() {
    var statuses = modelUnresolved(analyzer, MODEL_REASON, RACE_WRONG_DECLINE);

    var note = statuses.get(0).note();
    assertEquals("unresolved", statuses.get(0).status());
    assertEquals(
        RebuttalContradiction.REPLY_LEAD_IN
            + " "
            + MODEL_REASON
            + " To settle it, change the code,"
            + EXITS,
        note);
    assertEquals("still there", statuses.get(1).note(), "a finding nobody answered is untouched");
  }

  @Test
  void aReplyTheModelDidNotAcceptAfterTwoRepliesIsExplainedWithoutAskingAgain() {
    var note =
        modelUnresolved(analyzer, MODEL_REASON, RACE_WRONG_DECLINE, "Still declining.")
            .get(0)
            .note();

    assertFalse(note.contains("reply again"), note);
    assertEquals(modelUnresolved(analyzer, MODEL_REASON, RACE_WRONG_DECLINE).get(0).note(), note);
  }

  /**
   * A reply that acknowledges the finding is not called a decline: the note says the reply was
   * weighed, never that a decline was re-checked.
   */
  @Test
  void anAcknowledgingReplyTheModelKeptOpenIsNotCalledADecline() {
    var note =
        modelUnresolved(analyzer, "The fix is not pushed yet.", "Good catch, will fix.")
            .get(0)
            .note();

    assertTrue(note.startsWith(RebuttalContradiction.REPLY_LEAD_IN), note);
    assertFalse(note.contains(RebuttalContradiction.NOTE_LEAD_IN), note);
    assertFalse(note.contains("Decline re-checked"), note);
  }

  @Test
  void aStatusNamingNoFindingIsNotExplained() {
    var previous = analyzer.parsePreviousResponses(List.of(RACE_ROUND_JSON)).get(0).findings();
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(0, "unresolved", MODEL_REASON),
            new ReviewResponse.PreviousFindingStatus(9, "unresolved", MODEL_REASON));

    assertEquals(
        statuses,
        analyzer.recheckDeclines(
            previous,
            statuses,
            earlierRaceThread(RACE_WRONG_DECLINE),
            List.of(),
            BOT_ID,
            KnownWriters.ALL,
            () -> "+counter.bump();"));
  }

  @Test
  void aModelNoteIsLeftAsItIsWhenThereIsNothingToExplain() {
    assertEquals("still there", modelUnresolved(analyzer, "still there").get(0).note());
    var already = RebuttalContradiction.NOTE_LEAD_IN + " already explained.";
    assertEquals(already, modelUnresolved(analyzer, already, RACE_WRONG_DECLINE).get(0).note());
    var weighed = RebuttalContradiction.REPLY_LEAD_IN + " already explained.";
    assertEquals(weighed, modelUnresolved(analyzer, weighed, RACE_WRONG_DECLINE).get(0).note());
    assertEquals(" ", modelUnresolved(analyzer, " ", RACE_WRONG_DECLINE).get(0).note());
    assertEquals(null, modelUnresolved(analyzer, null, RACE_WRONG_DECLINE).get(0).note());
    assertEquals(
        MODEL_REASON,
        modelUnresolved(
                new FollowUpAnalyzer(TestMappers.strict(), false), MODEL_REASON, RACE_WRONG_DECLINE)
            .get(0)
            .note());
  }

  // #1701: the content check held a reported resolved on a finding a maintainer replied to.

  /**
   * A second reply on the #1647 finding's thread: the reason the maintainer gave at 16:54:26Z,
   * without the directive that opened it, which is a reply of another kind.
   */
  private static final String PR_1647_SECOND_REPLY =
      "Nothing to change in the code: `pom.xml` line 20 and the CHANGELOG heading carry the"
          + " intended date, 2026-12-08. The stale date was in the PR description, which now says"
          + " 2026-12-08 and gives the timestamp as `2026-12-08T16:09:40Z`.";

  /** The writer who replied on the #1647 finding's thread. */
  private static final VerifiedWriters PR_1647_WRITERS =
      VerifiedWriters.of(List.of("devops-thiago"));

  /** The #1647 finding's thread: the root the review posted, then the writer's replies. */
  private static List<GitHubReviewClient.PullRequestComment> pr1647Thread(String... replies) {
    var thread = new ArrayList<GitHubReviewClient.PullRequestComment>();
    thread.add(
        comment(
            4843768134L,
            null,
            "pom.xml",
            "**"
                + Pr1647Fixture.TITLE
                + "**\n\n"
                + Pr1647Fixture.DESCRIPTION
                + "\n\n"
                + SuggestionFormatter.findingMarker(1, "pom.xml", 20, Pr1647Fixture.TITLE),
            BOT));
    for (var i = 0; i < replies.length; i++) {
      thread.add(
          comment(4843853885L + i, 4843768134L, "pom.xml", replies[i], "devops-thiago", "OWNER"));
    }
    return thread;
  }

  /** The note the re-check leaves on the #1647 finding held under {@code hold}. */
  private String pr1647Note(String hold, String... replies) {
    var statuses =
        analyzer.recheckDeclines(
            List.of(Pr1647Fixture.FINDING),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "unresolved", hold, Pr1647Fixture.KEY)),
            pr1647Thread(replies),
            List.of(),
            BOT_ID,
            PR_1647_WRITERS,
            () -> "+" + Pr1647Fixture.LINE_20);
    assertEquals("unresolved", statuses.get(0).status(), statuses.toString());
    return statuses.get(0).note();
  }

  /** What settles a finding the review keeps open over a reply, once the reason is given. */
  private static final String EXITS =
      " reply `@thrillhousebot resolved` on its thread, or decline it on the PR conversation with"
          + " `@thrillhousebot declined <path>:<line> — <title>` and the reason on the next line.";

  /**
   * On #1647 the model read the 16:16:41Z reply as a fix and reported the finding resolved, the
   * content check held it on its unchanged file, and the review body read "…the suggested fix is
   * not If the reply declines the finding, reply again to keep the decline." A second reply is
   * weighed like the first, and on #1647 it was read as a fix again. The note ends the check's
   * reason and names what settles the finding.
   */
  @Test
  void aContentCheckHoldOnTheRepliedPr1647FindingNamesAnExitThatWorks() {
    var note = pr1647Note(ModelStatusScreen.CONTRADICTED_NOTE, Pr1647Fixture.REPLY);

    assertFalse(note.contains("reply again to keep the decline"), note);
    assertFalse(note.contains("is not If"), note);
    assertEquals(
        RebuttalContradiction.REPLY_LEAD_IN
            + " reported resolved, but the finding's file is unchanged or its flagged code is still"
            + " in the diff and the suggested fix is not. To settle it, change the code,"
            + EXITS,
        note);
  }

  /**
   * The review at 16:55:47Z, after a second reply, gave the check's reason and nothing more: the
   * exits do not depend on how many replies the thread carries.
   */
  @Test
  void aContentCheckHoldNamesTheSameExitsAfterASecondReply() {
    assertEquals(
        pr1647Note(ModelStatusScreen.CONTRADICTED_NOTE, Pr1647Fixture.REPLY),
        pr1647Note(ModelStatusScreen.CONTRADICTED_NOTE, Pr1647Fixture.REPLY, PR_1647_SECOND_REPLY));
  }

  /** A finding about the PR description is fixed in the description first. */
  @Test
  void aDescriptionHoldNamesEditingTheDescriptionFirst() {
    var note = pr1647Note(ModelStatusScreen.DESCRIPTION_HELD_NOTE, Pr1647Fixture.REPLY);

    assertEquals(
        RebuttalContradiction.REPLY_LEAD_IN
            + " reported resolved, but the PR description still holds the passage this finding"
            + " quotes. To settle it, edit the description, change the code,"
            + EXITS,
        note);
  }

  @Test
  void earlierRoundDeclineTheCodeContradictsIsHeldUnderTheContradiction() {
    var entry =
        race(
            raceBackstop(
                analyzer,
                earlierRaceThread(RACE_WRONG_DECLINE),
                () -> "+    executor.submit(() -> counter.bump());"));

    assertTrue(entry.holdsOpen());
    assertTrue(
        entry.status().note().contains("dispatches this path concurrently"), entry.status().note());
  }

  @Test
  void earlierRoundDeclineStandsWhenItIsNotAConcurrencyPremise() {
    assertStands(
        race(
            raceBackstop(
                analyzer,
                earlierRaceThread("Declining: the counter is advisory and a lost update is fine."),
                () -> "+counter.bump();")));
  }

  @Test
  void earlierRoundDeclineStandsAfterASecondReply() {
    assertStands(
        race(
            raceBackstop(
                analyzer,
                earlierRaceThread(RACE_WRONG_DECLINE, "Still declining, see the lock in Server."),
                () -> "+counter.bump();")));
  }

  @Test
  void earlierRoundDeclineStandsWhenNothingCanReCheckIt() {
    var threads = earlierRaceThread(RACE_WRONG_DECLINE);
    assertStands(race(raceBackstop(analyzer, threads, null)));
    assertStands(race(raceBackstop(analyzer, threads, () -> " ")));
    assertStands(race(raceBackstop(analyzer, threads, () -> null)));
    assertStands(
        race(
            raceBackstop(
                new FollowUpAnalyzer(TestMappers.strict(), false),
                threads,
                () -> "+counter.bump();")));
  }

  @Test
  void earlierRoundDeclineStatusesNeverReachTheUnresolvedOnlyBackstopView() {
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));
    var statuses =
        analyzer.unreportedUnresolvedStatusesFromParsed(
            analyzer.parsePreviousResponses(List.of(RACE_ROUND_JSON)),
            List.of(),
            earlierRaceThread(RACE_WRONG_DECLINE),
            List.of(),
            resolver,
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(List.of(2), heldIds(statuses));
  }

  @Test
  void earlierRoundDeclinesReadTheReviewedCodeOnce() {
    var json =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 10, "title": "Race on shared counter",
           "description": "concurrent requests race on the counter"},
          {"risk": "high", "file": "src/B.java", "line": 5, "title": "Race on shared cache",
           "description": "concurrent requests race on the cache"}
        ]}
        """;
    var threads = new ArrayList<>(earlierRaceThread(RACE_WRONG_DECLINE));
    threads.add(
        comment(
            200L,
            null,
            "src/B.java",
            "**🟠 HIGH — Race on shared cache**\n\n" + SuggestionFormatter.findingMarker(2),
            BOT));
    threads.add(comment(201L, 200L, "src/B.java", RACE_WRONG_DECLINE, "maintainer"));
    var reads = new int[1];
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    var entries =
        analyzer.heldPreviousFindings(
            analyzer.parsePreviousResponses(List.of(json)),
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(threads, BOT_ID, KnownWriters.ALL),
            List.of(),
            resolver,
            Map.of(),
            () -> {
              reads[0]++;
              return "+counter.bump();";
            });

    assertEquals(2, entries.size());
    assertTrue(entries.stream().allMatch(FollowUpAnalyzer.HeldPrevious::holdsOpen));
    assertEquals(1, reads[0]);
  }

  @Test
  void stillOpenFindingsSkipsADeclineThatStands() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("src/A.java")
            .line(10)
            .title("Race")
            .description("d")
            .build();
    var standing =
        new FollowUpAnalyzer.HeldPrevious(
            new ReviewResult.PreviousFindingStatus(
                FollowUpAnalyzer.EARLIER_ROUND_ID,
                "justified",
                FollowUpAnalyzer.STANDING_DECLINE_NOTE),
            finding);

    assertTrue(
        FollowUpAnalyzer.stillOpenFindings(List.of(), List.of(), List.of(standing)).isEmpty());
  }

  /**
   * Any reply that is not a lone decline failing the re-check settles the finding, as the reply
   * hatch always has (an acknowledgement, a deferral, a question): the maintainer engaged.
   */
  @Test
  void earlierRoundReplyThatIsNotADeclineSettlesTheFinding() {
    assertStands(
        race(
            raceBackstop(
                analyzer,
                earlierRaceThread("Agreed, will fix in the next PR."),
                () -> "+counter.bump();")));
  }

  /**
   * The id a standing decline carries names nothing to the consumers keyed by id: thread resolution
   * finds no thread for it, and the learnings capture never reads it as a decline.
   */
  @Test
  void theEarlierRoundIdNamesNoThreadAndNoLearning() {
    var previous = analyzer.parsePreviousResponses(List.of(RACE_ROUND_JSON)).get(0).findings();
    var threads = earlierRaceThread(RACE_WRONG_DECLINE);

    var byId = analyzer.matchFindingThreads(previous, threads, BOT_ID);
    assertEquals(100L, byId.get(1));
    assertFalse(byId.containsKey(FollowUpAnalyzer.EARLIER_ROUND_ID));
    assertTrue(
        analyzer
            .survivingDeclines(
                previous,
                List.of(FollowUpAnalyzer.EARLIER_ROUND_ID),
                threads,
                List.of(),
                BOT_ID,
                KnownWriters.ALL,
                () -> "+counter.bump();")
            .isEmpty());
  }

  // #927: markers restart at 1 every round; the key makes each round's marker its finding's own.

  private static GitHubReviewClient.PullRequestComment keyedRoot(
      long id, ReviewResponse.Finding owner, ReviewResponse.Finding keyedAs, int position) {
    return comment(
        id,
        null,
        owner.file(),
        "**🟠 HIGH — "
            + owner.title()
            + "**\n\nWhy.\n\n"
            + SuggestionFormatter.findingMarker(
                position, keyedAs.file(), keyedAs.line(), keyedAs.title()),
        BOT);
  }

  @Test
  void eachRoundsKeyedMarkerBindsItsOwnFindingAtTheSamePosition() {
    var roundOne =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("src/A.java")
            .line(10)
            .title("Shared title")
            .description("d")
            .build();
    var roundTwo =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("src/A.java")
            .line(20)
            .title("Shared title")
            .description("d")
            .build();
    var threads =
        List.of(keyedRoot(100L, roundOne, roundOne, 1), keyedRoot(200L, roundTwo, roundTwo, 1));

    assertEquals(Map.of(1, 100L), analyzer.matchFindingThreads(List.of(roundOne), threads, BOT_ID));
    assertEquals(Map.of(1, 200L), analyzer.matchFindingThreads(List.of(roundTwo), threads, BOT_ID));
  }

  @Test
  void aKeyedMarkerOfAnotherFindingNeverBindsEvenWithTheSameTitle() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("src/A.java")
            .line(10)
            .title("Race")
            .description("d")
            .build();
    var other =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("src/A.java")
            .line(30)
            .title("Race")
            .description("d")
            .build();

    assertEquals(
        Map.of(),
        analyzer.matchFindingThreads(
            List.of(finding), List.of(keyedRoot(100L, finding, other, 1)), BOT_ID),
        "the comment says Race in its header, but its key names the finding on line 30");
  }

  /**
   * The key is computed from the persisted finding on both sides: the round that raised it posted
   * the marker from those fields, and every later lookup reads the same persisted finding. When a
   * later round raises the defect again a line down, in other letter case, its thread is still
   * found from the earlier persisted copy, so the re-raise is dropped beside it and a maintainer's
   * reply on it still settles it. (The copy used to add a word to the title; a blocking finding is
   * now a repeat only under the same words, and the thread lookup is what this test is about.)
   */
  @Test
  void aPersistedFindingKeepsItsThreadWhenALaterRoundMovesTheDefect() {
    var raised =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/A.java")
            .line(10)
            .title("Race on shared counter")
            .description("d")
            .build();
    var moved =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/A.java")
            .line(11)
            .title("race on shared counter")
            .description("d")
            .build();
    var other =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("src/B.java")
            .line(5)
            .title("Missing null check")
            .description("d")
            .build();
    var roundOne = ReviewResponse.builder().findings(List.of(raised)).build();
    var roundTwo = ReviewResponse.builder().findings(List.of(other)).build();
    var threads = new ArrayList<GitHubReviewClient.PullRequestComment>();
    threads.add(keyedRoot(100L, raised, raised, 1));
    threads.add(keyedRoot(200L, other, other, 1));
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    var guarded =
        OpenThreadGuard.withoutOpenThreadDuplicates(
            ReviewResponse.builder().findings(List.of(moved)).build(),
            List.of(roundTwo, roundOne),
            threads,
            resolver,
            Map.of(),
            BOT_ID);
    assertTrue(guarded.findings().isEmpty(), "the open thread of the persisted copy was found");

    threads.add(
        comment(
            101L,
            100L,
            "src/A.java",
            "Accepted risk: the counter is advisory and a lost increment is harmless.",
            "maintainer"));
    var settled =
        analyzer
            .heldPreviousFindings(
                List.of(roundTwo, roundOne),
                List.of(),
                new FollowUpAnalyzer.ReplyThreads(threads, BOT_ID, KnownWriters.ALL),
                List.of(),
                resolver,
                Map.of(),
                () -> "+counter.bump();")
            .stream()
            .filter(entry -> raised.title().equals(entry.finding().title()))
            .findFirst()
            .orElseThrow();
    assertEquals("justified", settled.status().status());
    assertEquals(100L, settled.status().earlierRound().threadRootId());
  }

  /**
   * The lookup that only asks whether the finding's position is taken on the file never binds: a
   * maintainer's reply on another finding's keyed thread at the same position, whose header even
   * carries the same title, neither settles the held finding nor lets the title scan bind it there.
   */
  @Test
  void aReplyOnAnotherFindingsKeyedThreadAtTheSamePositionNeverSettlesTheFinding() {
    var raised =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/A.java")
            .line(10)
            .title("Race")
            .description("d")
            .build();
    var other =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/A.java")
            .line(30)
            .title("Race")
            .description("d")
            .build();
    var unrelated =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("src/B.java")
            .line(5)
            .title("Missing null check")
            .description("d")
            .build();
    var roundOne = ReviewResponse.builder().findings(List.of(raised)).build();
    var roundTwo = ReviewResponse.builder().findings(List.of(unrelated)).build();
    var threads =
        List.of(
            keyedRoot(100L, raised, other, 1),
            keyedRoot(200L, unrelated, unrelated, 1),
            comment(
                101L,
                100L,
                "src/A.java",
                "Accepted risk: the counter is advisory and a lost increment is harmless.",
                "maintainer"));
    var resolver = new DiffLineResolver(Map.of("src/A.java", patch(10), "src/B.java", patch(5)));

    var held =
        analyzer
            .heldPreviousFindings(
                List.of(roundTwo, roundOne),
                List.of(),
                new FollowUpAnalyzer.ReplyThreads(threads, BOT_ID, KnownWriters.ALL),
                List.of(),
                resolver,
                Map.of(),
                () -> "+counter.bump();")
            .stream()
            .filter(entry -> raised.title().equals(entry.finding().title()))
            .findFirst()
            .orElseThrow();

    assertEquals("unresolved", held.status().status());
  }

  @Test
  void aMarkerPostedBeforeTheKeyStillBindsByItsContent() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("src/A.java")
            .line(10)
            .title("Race")
            .description("d")
            .build();
    var legacy =
        comment(
            100L,
            null,
            "src/A.java",
            "**🟠 HIGH — Race**\n\n" + SuggestionFormatter.findingMarker(1),
            BOT);

    assertEquals(
        Map.of(1, 100L), analyzer.matchFindingThreads(List.of(finding), List.of(legacy), BOT_ID));
  }

  // #957: an earlier round's finding the backstop no longer holds still gets a status.

  /** The backstop over PREVIOUS_JSON whose diff carries only the files in {@code patches}. */
  private List<FollowUpAnalyzer.HeldPrevious> entriesOver(
      Map<String, String> patches, List<GitHubCommentClient.IssueComment> conversation) {
    return entriesOver(patches, conversation, List.of());
  }

  private List<FollowUpAnalyzer.HeldPrevious> entriesOver(
      Map<String, String> patches,
      List<GitHubCommentClient.IssueComment> conversation,
      List<GitHubReviewClient.PullRequestComment> threads) {
    return analyzer.heldPreviousFindings(
        analyzer.parsePreviousResponses(List.of(PREVIOUS_JSON)),
        List.of(),
        new FollowUpAnalyzer.ReplyThreads(threads, BOT_ID, KnownWriters.ALL),
        conversation,
        new DiffLineResolver(patches),
        Map.of(),
        () -> "+unrelated();");
  }

  private static FollowUpAnalyzer.HeldPrevious entryFor(
      List<FollowUpAnalyzer.HeldPrevious> entries, String title) {
    return entries.stream()
        .filter(e -> title.equals(e.finding().title()))
        .findFirst()
        .orElseThrow();
  }

  /** The bot's root comment for PREVIOUS_JSON's first finding, as it posts one. */
  private static final GitHubReviewClient.PullRequestComment SQL_THREAD =
      comment(
          300L,
          null,
          "src/A.java",
          "**🔴 CRITICAL — SQL injection**\n\nraw query\n\n" + SuggestionFormatter.findingMarker(1),
          BOT);

  /**
   * #1066: the superseded status carries the root of the finding's own thread, found by marker and
   * content with no reply required, so the thread is resolved.
   */
  @Test
  void anEarlierRoundFindingWhoseCodeLeftTheDiffIsSuperseded() {
    var entries = entriesOver(Map.of("src/B.java", patch(5)), List.of(), List.of(SQL_THREAD));

    assertEquals(2, entries.size(), "every finding carried in has an entry");
    var gone = entryFor(entries, "SQL injection");
    assertFalse(gone.holdsOpen());
    assertEquals("superseded", gone.status().status());
    assertEquals(FollowUpAnalyzer.EARLIER_ROUND_ID, gone.status().id());
    assertEquals(new ReviewResult.EarlierRound(gone.finding(), 300L), gone.status().earlierRound());
    assertTrue(gone.status().closesEarlierRound());
    assertTrue(entryFor(entries, "Missing null check").holdsOpen());
  }

  /** A finding with no thread of its own carries no root; nothing else is bound in its place. */
  @Test
  void anEarlierRoundFindingWithNoThreadOfItsOwnIsSupersededWithNoRoot() {
    var otherFindingsThread =
        comment(
            301L,
            null,
            "src/A.java",
            "**🟠 HIGH — Another defect**\n\n" + SuggestionFormatter.findingMarker(1),
            BOT);

    var gone =
        entryFor(
            entriesOver(Map.of("src/B.java", patch(5)), List.of(), List.of(otherFindingsThread)),
            "SQL injection");

    assertEquals("superseded", gone.status().status());
    assertNull(gone.status().earlierRound().threadRootId());
  }

  /**
   * One defect raised in two rounds, both gone from the diff: each copy is superseded on its own,
   * and only the copy that has a thread carries a thread's root. Closed as one entry, the more
   * severe copy took the other copy's thread.
   */
  @Test
  void eachSupersededCopyCarriesOnlyItsOwnThreadsRoot() {
    var roundOne =
        """
        {"findings": [
          {"risk": "low", "file": "src/A.java", "line": 10, "title": "SQL injection",
           "description": "raw query"}
        ]}
        """;
    var roundTwo =
        """
        {"findings": [
          {"risk": "medium", "file": "src/B.java", "line": 5, "title": "Missing null check",
           "description": "may NPE"},
          {"risk": "critical", "file": "src/A.java", "line": 11, "title": "SQL injection",
           "description": "raw query"}
        ]}
        """;
    var roundThree =
        """
        {"findings": [
          {"risk": "low", "file": "src/C.java", "line": 1, "title": "New", "description": "n"}
        ]}
        """;

    var entries =
        analyzer.heldPreviousFindings(
            analyzer.parsePreviousResponses(List.of(roundThree, roundTwo, roundOne)),
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(List.of(SQL_THREAD), BOT_ID, KnownWriters.ALL),
            List.of(),
            new DiffLineResolver(Map.of("src/B.java", patch(5), "src/C.java", patch(1))),
            Map.of(),
            () -> "+unrelated();");

    var gone = entries.stream().filter(e -> "SQL injection".equals(e.finding().title())).toList();
    assertEquals(2, gone.size());
    assertTrue(gone.stream().allMatch(e -> "superseded".equals(e.status().status())));
    var threaded = gone.stream().filter(e -> "low".equals(e.finding().risk())).findFirst();
    var unthreaded = gone.stream().filter(e -> "critical".equals(e.finding().risk())).findFirst();
    assertEquals(300L, threaded.orElseThrow().status().earlierRound().threadRootId());
    assertNull(unthreaded.orElseThrow().status().earlierRound().threadRootId());
  }

  /** A round that recorded an earlier round's close takes the finding out of every later replay. */
  @Test
  void anEarlierRoundFindingARoundRecordedClosedIsNotCarriedAgain() {
    var roundOne = analyzer.parsePreviousResponses(List.of(PREVIOUS_JSON)).get(0);
    var roundTwo =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("low")
                        .file("src/C.java")
                        .line(1)
                        .title("New")
                        .description("n")
                        .build()))
            .closedEarlierRound(List.of(roundOne.findings().get(0)))
            .build();

    var entries =
        analyzer.heldPreviousFindings(
            List.of(roundTwo, roundOne),
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(List.of(SQL_THREAD), BOT_ID, KnownWriters.ALL),
            List.of(),
            new DiffLineResolver(Map.of("src/B.java", patch(5), "src/C.java", patch(1))),
            Map.of(),
            () -> "+unrelated();");

    assertTrue(entries.stream().noneMatch(e -> "SQL injection".equals(e.finding().title())));
    assertTrue(entryFor(entries, "Missing null check").holdsOpen());
  }

  /** The recorded close survives the round trip through the stored JSON. */
  @Test
  void theRecordedEarlierRoundCloseIsReadBackFromTheStoredResponse() throws Exception {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("src/A.java")
            .line(10)
            .title("SQL injection")
            .description("d")
            .build();
    var stored =
        TestMappers.strict()
            .writeValueAsString(
                ReviewResponse.builder().build().withClosedEarlierRound(List.of(finding)));

    var read = analyzer.parsePreviousResponses(List.of(stored)).get(0);

    assertEquals(List.of(finding), read.closedEarlierRound());
    assertTrue(
        analyzer
            .parsePreviousResponses(List.of(PREVIOUS_JSON))
            .get(0)
            .closedEarlierRound()
            .isEmpty(),
        "a response stored before the field reads as closing nothing");
  }

  /**
   * A finding the round itself reported superseded is counted by that status, so the backstop does
   * not add a second; a superseded status naming no finding of the round changes nothing.
   */
  @Test
  void aFindingTheRoundReportedSupersededIsNotSupersededTwice() {
    var entries =
        analyzer.heldPreviousFindings(
            analyzer.parsePreviousResponses(List.of(PREVIOUS_JSON)),
            List.of(
                new ReviewResponse.PreviousFindingStatus(1, "superseded", "gone"),
                new ReviewResponse.PreviousFindingStatus(0, "superseded", "no id"),
                new ReviewResponse.PreviousFindingStatus(9, "superseded", "out of range")),
            new FollowUpAnalyzer.ReplyThreads(List.of(), BOT_ID, KnownWriters.ALL),
            List.of(),
            new DiffLineResolver(Map.of("src/B.java", patch(5))),
            Map.of(),
            () -> "+unrelated();");

    assertEquals(1, entries.size());
    assertEquals("Missing null check", entries.get(0).finding().title());
  }

  @Test
  void anEarlierRoundFindingClearedFromTheConversationIsResolved() {
    var entries =
        entriesOver(
            Map.of("src/A.java", patch(10), "src/B.java", patch(5)),
            List.of(maintainerSays(CLEARS_FINDING_ONE)));

    var cleared = entryFor(entries, "SQL injection");
    assertEquals(
        new ReviewResult.PreviousFindingStatus(
            FollowUpAnalyzer.EARLIER_ROUND_ID,
            "resolved",
            FollowUpAnalyzer.conversationClearedNote(BOT_ID),
            new ReviewResult.EarlierRound(cleared.finding(), null)),
        cleared.status());
  }

  /**
   * #1066: a maintainer's clear is not swallowed by the supersede. The finding is counted once, as
   * cleared, and its thread is carried so it gets the reply that records the clear.
   */
  @Test
  void anEarlierRoundFindingClearedAfterItsCodeLeftTheDiffIsResolvedOnItsThread() {
    var entries =
        entriesOver(
            Map.of("src/B.java", patch(5)),
            List.of(maintainerSays(CLEARS_FINDING_ONE)),
            List.of(SQL_THREAD));

    var cleared = entryFor(entries, "SQL injection");
    assertEquals("resolved", cleared.status().status());
    assertEquals(FollowUpAnalyzer.conversationClearedNote(BOT_ID), cleared.status().note());
    assertEquals(300L, cleared.status().earlierRound().threadRootId());
  }

  /** #1066: a clear directive replied on the finding's own thread clears it in the review too. */
  @Test
  void anEarlierRoundFindingClearedOnItsOwnThreadIsResolved() {
    var entries =
        entriesOver(
            Map.of("src/A.java", patch(10), "src/B.java", patch(5)),
            List.of(),
            List.of(
                SQL_THREAD,
                comment(
                    400L,
                    300L,
                    "src/A.java",
                    "@thrillhousebot resolved src/A.java:10 — SQL injection",
                    "maintainer")));

    var cleared = entryFor(entries, "SQL injection");
    assertEquals("resolved", cleared.status().status());
    assertEquals(FollowUpAnalyzer.threadClearedNote(BOT_ID), cleared.status().note());
    assertEquals(300L, cleared.status().earlierRound().threadRootId());
  }

  /** A conversation clear wins over a thread clear: only it needs the reply on the thread. */
  @Test
  void aConversationClearWinsOverAThreadClearForTheNote() {
    var entries =
        entriesOver(
            Map.of("src/A.java", patch(10), "src/B.java", patch(5)),
            List.of(maintainerSays(CLEARS_FINDING_ONE)),
            List.of(
                SQL_THREAD,
                comment(400L, 300L, "src/A.java", "@thrillhousebot resolved", "maintainer")));

    assertEquals(
        FollowUpAnalyzer.conversationClearedNote(BOT_ID),
        entryFor(entries, "SQL injection").status().note());
  }

  /**
   * Lean to hold: a thread directive from a non-maintainer, or naming another file, clears nothing.
   */
  @Test
  void aThreadDirectiveWithoutWriteAccessOrNamingAnotherFileClearsNothing() {
    var patches = Map.of("src/A.java", patch(10), "src/B.java", patch(5));
    var outsider =
        entriesOver(
            patches,
            List.of(),
            List.of(
                SQL_THREAD,
                comment(400L, 300L, "src/A.java", "@thrillhousebot resolved", "drive-by", "NONE")));
    var otherFile =
        entriesOver(
            patches,
            List.of(),
            List.of(
                SQL_THREAD,
                comment(
                    400L,
                    300L,
                    "src/A.java",
                    "@thrillhousebot resolved src/B.java:5 — Missing null check",
                    "maintainer")));

    var otherLine =
        entriesOver(
            patches,
            List.of(),
            List.of(
                SQL_THREAD,
                comment(
                    400L,
                    300L,
                    "src/A.java",
                    "@thrillhousebot resolved src/A.java:15 — other bug",
                    "maintainer")));

    assertTrue(entryFor(outsider, "SQL injection").holdsOpen());
    assertNotEquals("resolved", entryFor(otherLine, "SQL injection").status().status());
    assertNotEquals("resolved", entryFor(otherFile, "SQL injection").status().status());
  }

  @Test
  void threadDirectiveNamesItsFindingOnlyByItsOwnWholeLocator() {
    var lines = Arrays.asList(10, null);
    assertTrue(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved", "src/A.java", lines));
    assertTrue(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved `src/A.java:10` — t", "src/A.java", lines));
    assertTrue(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved src/A.java:10", "src/A.java", lines));
    assertFalse(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved src/A.java:15 — other bug", "src/A.java", lines),
        "another line of the same file is another finding");
    assertFalse(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved other/src/A.java:10 — t", "src/A.java", lines),
        "a longer path is another file");
    assertFalse(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved src/A.java:100 — t", "src/A.java", lines));
    assertTrue(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "src/A.java:10 is fixed. @thrillhousebot resolved", "src/A.java", lines),
        "the locator may open the reply");
    for (var longer :
        List.of(
            "x.src/A.java:10",
            "x_src/A.java:10",
            "x-src/A.java:10",
            "xsrc/A.java:10",
            "9src/A.java:10")) {
      assertFalse(
          FollowUpAnalyzer.threadDirectiveNamesItsFinding(
              "@thrillhousebot resolved " + longer, "src/A.java", lines),
          longer);
    }
    assertFalse(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved src/A.java:10-12", "src/A.java", lines));
    assertFalse(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved src/A.java:10 - 12", "src/A.java", lines));
    assertFalse(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved src/B.java:10 — t", "src/A.java", lines));
    assertFalse(
        FollowUpAnalyzer.threadDirectiveNamesItsFinding(
            "@thrillhousebot resolved src/B.java:10", null, lines));
  }

  /**
   * #1360: a thread on removed lines is shown at base-side line 50 while its finding sits at line
   * 10. A clear naming either line closes it, as the reply on the thread does; another line does
   * not.
   */
  @Test
  void aClearOnAThreadOnRemovedLinesNamesEitherItsShownLineOrItsFindingsLine() {
    var removedLineRoot =
        GitHubReviewClient.PullRequestComment.builder(300L)
            .path("src/A.java")
            .body(
                "**🔴 CRITICAL — SQL injection**\n\nraw query\n\n"
                    + SuggestionFormatter.withMarkedLine(SuggestionFormatter.findingMarker(1), 10))
            .user(new GitHubReviewClient.ReviewResponse.User(BOT))
            .line(50)
            .originalLine(50)
            .build();
    for (var naming : List.of("src/A.java:50", "src/A.java:10")) {
      var rewritten =
          analyzer.clearNamedInConversation(
              previousFindings(),
              bothUnresolved(),
              List.of(),
              List.of(
                  removedLineRoot,
                  comment(400L, 300L, "src/A.java", "@thrillhousebot resolved " + naming, "m")),
              BOT_ID,
              KnownWriters.ALL);
      assertEquals("resolved", rewritten.get(0).status(), naming);
    }

    var other =
        analyzer.clearNamedInConversation(
            previousFindings(),
            bothUnresolved(),
            List.of(),
            List.of(
                removedLineRoot,
                comment(400L, 300L, "src/A.java", "@thrillhousebot resolved src/A.java:77", "m")),
            BOT_ID,
            KnownWriters.ALL);
    assertEquals("unresolved", other.get(0).status());
  }

  /** A thread on the new file keeps the finding's own line only, as before #1360. */
  @Test
  void aClearOnAThreadOnTheNewFileStillNamesOnlyItsFindingsLine() {
    var newFileRoot =
        GitHubReviewClient.PullRequestComment.builder(300L)
            .path("src/A.java")
            .body(SQL_THREAD.body())
            .user(new GitHubReviewClient.ReviewResponse.User(BOT))
            .line(12)
            .originalLine(12)
            .build();

    var rewritten =
        analyzer.clearNamedInConversation(
            previousFindings(),
            bothUnresolved(),
            List.of(),
            List.of(
                newFileRoot,
                comment(400L, 300L, "src/A.java", "@thrillhousebot resolved src/A.java:12", "m")),
            BOT_ID,
            KnownWriters.ALL);

    assertEquals("unresolved", rewritten.get(0).status());
  }

  /** The effective round: a clear replied on the finding's own thread rewrites its unresolved. */
  @Test
  void clearNamedInConversationAppliesAClearRepliedOnTheFindingsOwnThread() {
    var threads =
        List.of(
            SQL_THREAD,
            comment(400L, 300L, "src/A.java", "@thrillhousebot resolved", "maintainer"));

    var rewritten =
        analyzer.clearNamedInConversation(
            previousFindings(), bothUnresolved(), List.of(), threads, BOT_ID, KnownWriters.ALL);

    assertEquals(
        new ReviewResponse.PreviousFindingStatus(
            1, "resolved", FollowUpAnalyzer.threadClearedNote(BOT_ID)),
        rewritten.get(0));
    assertEquals("unresolved", rewritten.get(1).status());
  }

  /** The model reported finding 1 twice, then finding 2. */
  private static List<ReviewResponse.PreviousFindingStatus> findingOneReportedTwice(
      String firstStatus) {
    return List.of(
        new ReviewResponse.PreviousFindingStatus(1, firstStatus, "first"),
        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "again"),
        new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still present"));
  }

  /** A finding the model reported unresolved twice and a maintainer cleared is resolved once. */
  @Test
  void aConversationClearResolvesAFindingTheModelReportedTwiceOnce() {
    var rewritten =
        analyzer.clearNamedInConversation(
            previousFindings(),
            findingOneReportedTwice("unresolved"),
            List.of(maintainerSays(CLEARS_FINDING_ONE)),
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(
                1, "resolved", FollowUpAnalyzer.conversationClearedNote(BOT_ID)),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still present")),
        rewritten);
  }

  /** The same through a clear replied on the finding's own thread (#1066). */
  @Test
  void aThreadClearResolvesAFindingTheModelReportedTwiceOnce() {
    var threads =
        List.of(
            SQL_THREAD,
            comment(400L, 300L, "src/A.java", "@thrillhousebot resolved", "maintainer"));

    var rewritten =
        analyzer.clearNamedInConversation(
            previousFindings(),
            findingOneReportedTwice("unresolved"),
            List.of(),
            threads,
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(
                1, "resolved", FollowUpAnalyzer.threadClearedNote(BOT_ID)),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still present")),
        rewritten);
  }

  /**
   * The model reported finding 1 resolved and unresolved, and a maintainer cleared it: it is
   * resolved once, under the clear's note, so its thread still gets the reply recording the clear.
   */
  @Test
  void aClearedFindingTheModelAlsoReportedResolvedIsResolvedOnceUnderTheClearsNote() {
    var rewritten =
        analyzer.clearNamedInConversation(
            previousFindings(),
            findingOneReportedTwice("resolved"),
            List.of(maintainerSays(CLEARS_FINDING_ONE)),
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(
                1, "resolved", FollowUpAnalyzer.conversationClearedNote(BOT_ID)),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still present")),
        rewritten);
  }

  /** A clear resolves the unresolved entry and leaves a decline beside it as it is. */
  @Test
  void aClearLeavesADeclineOnTheSameFindingAsItIs() {
    var rewritten =
        analyzer.clearNamedInConversation(
            previousFindings(),
            findingOneReportedTwice("justified"),
            List.of(maintainerSays(CLEARS_FINDING_ONE)),
            BOT_ID,
            KnownWriters.ALL);

    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "justified", "first"),
            new ReviewResponse.PreviousFindingStatus(
                1, "resolved", FollowUpAnalyzer.conversationClearedNote(BOT_ID)),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still present")),
        rewritten);
  }

  /** A clear changes nothing about a finding the model reported only resolved. */
  @Test
  void aClearLeavesAFindingTheModelReportedResolvedOnlyAsItIs() {
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"),
            new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed again"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still present"));

    assertSame(
        statuses,
        analyzer.clearNamedInConversation(
            previousFindings(),
            statuses,
            List.of(maintainerSays(CLEARS_FINDING_ONE)),
            BOT_ID,
            KnownWriters.ALL));
  }

  @Test
  void anEarlierRoundFindingDeclinedFromTheConversationIsJustified() {
    var entries =
        entriesOver(
            Map.of("src/A.java", patch(10), "src/B.java", patch(5)),
            List.of(
                maintainerSays(
                    """
                    @thrillhousebot declined `src/A.java:10` — SQL injection

                    The column name comes from an allow-list, never from the request.
                    """)));

    var declined = entryFor(entries, "SQL injection");
    assertFalse(declined.holdsOpen());
    assertEquals(
        new ReviewResult.PreviousFindingStatus(
            FollowUpAnalyzer.EARLIER_ROUND_ID,
            "justified",
            FollowUpAnalyzer.conversationDeclinedNote(BOT_ID),
            new ReviewResult.EarlierRound(declined.finding(), null)),
        declined.status());
  }

  /**
   * The backstop path re-checks a conversation decline as the effective round's path does: a lone
   * decline whose premise the reviewed code contradicts keeps the finding held, with the note
   * telling the maintainer how to keep the decline.
   */
  @Test
  void anEarlierRoundConversationDeclineTheCodeContradictsIsHeld() {
    var held =
        analyzer.heldPreviousFindings(
            List.of(ReviewResponse.builder().findings(RACE_PREVIOUS).build()),
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(List.of(), BOT_ID, KnownWriters.ALL),
            declinesRace(ASYNC_AFTER_ACK),
            new DiffLineResolver(Map.of(PAUSE_FILE, patch(60))),
            Map.of(),
            () -> DISPATCHING_DIFF);

    assertEquals(1, held.size());
    assertTrue(held.get(0).holdsOpen());
    assertEquals(1, held.get(0).status().id(), "a hold keeps the id its own round gave it");
    var note = held.get(0).status().note();
    assertTrue(note.startsWith(RebuttalContradiction.NOTE_LEAD_IN), note);
    assertTrue(note.contains("A second `@thrillhousebot declined` comment"), note);
  }

  /** With the re-check off a conversation decline stands unweighed, as on the effective round. */
  @Test
  void anEarlierRoundConversationDeclineStandsWhenTheRecheckIsOff() {
    var held =
        new FollowUpAnalyzer(TestMappers.strict(), false)
            .heldPreviousFindings(
                List.of(ReviewResponse.builder().findings(RACE_PREVIOUS).build()),
                null,
                new FollowUpAnalyzer.ReplyThreads(List.of(), BOT_ID, KnownWriters.ALL),
                declinesRace(ASYNC_AFTER_ACK),
                new DiffLineResolver(Map.of(PAUSE_FILE, patch(60))),
                Map.of(),
                () -> DISPATCHING_DIFF);

    assertEquals(1, held.size());
    assertEquals("justified", held.get(0).status().status());
  }

  /** A thread whose only replies cannot hold write access names no decline to learn from. */
  @Test
  void anEarlierRoundThreadWithoutAWriteCapableReplyTeachesNothing() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("src/A.java")
            .line(10)
            .title("Race")
            .description("d")
            .build();
    var threads =
        List.of(
            comment(100L, null, "src/A.java", "**HIGH — Race**", BOT),
            comment(101L, 100L, "src/A.java", RACE_STANDING_DECLINE, "outsider", "CONTRIBUTOR"));

    assertTrue(
        analyzer
            .survivingEarlierRoundDeclines(
                List.of(
                    new ReviewResult.PreviousFindingStatus(
                        FollowUpAnalyzer.EARLIER_ROUND_ID,
                        "justified",
                        "n",
                        new ReviewResult.EarlierRound(finding, 100L))),
                threads,
                BOT_ID,
                KnownWriters.ALL,
                () -> "+counter.bump();")
            .isEmpty());
  }

  /** One directive naming the same defect raised in two rounds is one decline, not two. */
  @Test
  void oneConversationDeclineNamingTheSameDefectInTwoRoundsIsReCheckedOnce() {
    var held =
        analyzer.heldPreviousFindings(
            List.of(
                ReviewResponse.builder().findings(RACE_PREVIOUS).build(),
                ReviewResponse.builder().findings(RACE_PREVIOUS).build()),
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(List.of(), BOT_ID, KnownWriters.ALL),
            declinesRace(ASYNC_AFTER_ACK),
            new DiffLineResolver(Map.of(PAUSE_FILE, patch(60))),
            Map.of(),
            () -> DISPATCHING_DIFF);

    assertEquals(1, held.size());
    assertTrue(held.get(0).holdsOpen(), "a doubled count would read as the second reply");
  }

  // #958: a standing decline on an earlier round's thread resolves it and may become a learning.

  /** A thread found only by its title (no marker) is not the finding's own thread by marker. */
  @Test
  void aStandingDeclineFoundOnlyByTitleCarriesNoThreadToResolve() {
    var held =
        analyzer.heldPreviousFindings(
            List.of(ReviewResponse.builder().findings(RACE_PREVIOUS).build()),
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(
                raceThread(
                    "Accepted risk: GitHub retries the webhook and the insert fails loudly."),
                BOT_ID,
                KnownWriters.ALL),
            List.of(),
            new DiffLineResolver(Map.of(PAUSE_FILE, patch(60))),
            Map.of(),
            () -> DISPATCHING_DIFF);

    assertEquals(1, held.size());
    assertEquals("justified", held.get(0).status().status());
    assertEquals(null, held.get(0).status().earlierRound().threadRootId());
  }

  private static final String RACE_STANDING_DECLINE =
      "Accepted risk: the counter is advisory and a lost increment is harmless.";

  private List<ReviewResult.PreviousFindingStatus> raceStatuses(String... replies) {
    return raceBackstop(analyzer, earlierRaceThread(replies), () -> "+counter.bump();").stream()
        .map(FollowUpAnalyzer.HeldPrevious::status)
        .toList();
  }

  @Test
  void aStandingEarlierRoundDeclineIsOfferedToTheLearningsFromItsOwnThread() {
    var statuses = raceStatuses(RACE_STANDING_DECLINE);

    var surviving =
        analyzer.survivingEarlierRoundDeclines(
            statuses,
            earlierRaceThread(RACE_STANDING_DECLINE),
            BOT_ID,
            KnownWriters.ALL,
            () -> "+counter.bump();");

    assertEquals(1, surviving.size());
    var decline = surviving.get(0);
    assertEquals("Race on shared counter", decline.finding().title());
    assertEquals(RACE_STANDING_DECLINE, decline.reason());
    assertEquals(101L, decline.sourceCommentId());
    assertTrue(decline.onThread());
    assertEquals(List.of("maintainer"), decline.contributors());
  }

  @Test
  void anEarlierRoundDeclineIsLearnedOnlyUnderTheNewestRoundsRules() {
    var threads = earlierRaceThread(RACE_STANDING_DECLINE);
    var statuses = raceStatuses(RACE_STANDING_DECLINE);

    assertTrue(
        new FollowUpAnalyzer(TestMappers.strict(), false)
            .survivingEarlierRoundDeclines(
                statuses, threads, BOT_ID, KnownWriters.ALL, () -> "+counter.bump();")
            .isEmpty(),
        "with the re-check off nothing was re-checked, so nothing is remembered");
    assertTrue(
        analyzer
            .survivingEarlierRoundDeclines(statuses, threads, BOT_ID, KnownWriters.ALL, null)
            .isEmpty());
    assertTrue(
        analyzer
            .survivingEarlierRoundDeclines(statuses, threads, BOT_ID, KnownWriters.ALL, () -> " ")
            .isEmpty());
    assertTrue(
        analyzer
            .survivingEarlierRoundDeclines(statuses, threads, BOT_ID, KnownWriters.ALL, () -> null)
            .isEmpty());
    var secondReply = earlierRaceThread(RACE_WRONG_DECLINE, "Still declining: it is serialized.");
    assertTrue(
        analyzer
            .survivingEarlierRoundDeclines(
                raceStatuses(RACE_WRONG_DECLINE, "Still declining: it is serialized."),
                secondReply,
                BOT_ID,
                KnownWriters.ALL,
                () -> "+counter.bump();")
            .isEmpty(),
        "a decline that stood only on the second reply rests on a refutable premise");
  }

  /** Id 0 alone never names a thread or a learning: only the thread the status carries does. */
  @Test
  void anIdZeroStatusWithoutItsOwnThreadNeverLearnsFromAnUnrelatedThread() {
    var threads = earlierRaceThread(RACE_STANDING_DECLINE);
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("src/A.java")
            .line(10)
            .title("Race")
            .description("d")
            .build();

    assertTrue(
        analyzer
            .survivingEarlierRoundDeclines(
                List.of(
                    new ReviewResult.PreviousFindingStatus(
                        FollowUpAnalyzer.EARLIER_ROUND_ID, "justified", "n"),
                    new ReviewResult.PreviousFindingStatus(
                        FollowUpAnalyzer.EARLIER_ROUND_ID,
                        "justified",
                        "n",
                        new ReviewResult.EarlierRound(finding, null)),
                    new ReviewResult.PreviousFindingStatus(
                        FollowUpAnalyzer.EARLIER_ROUND_ID,
                        "unresolved",
                        "n",
                        new ReviewResult.EarlierRound(finding, 100L))),
                threads,
                BOT_ID,
                KnownWriters.ALL,
                () -> "+counter.bump();")
            .isEmpty());
  }

  // #969: an item this round's own finding replaced stays counted, carried by the replacement.

  @Test
  void replacedThisRoundNamesOnlyItemsNoEarlierRoundReplaced() {
    var item =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/A.java")
            .line(10)
            .title("Possible null user before logging")
            .description("d")
            .build();
    var inline =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/A.java")
            .line(10)
            .title("Possible null user before logging")
            .description("d")
            .build();
    var roundOne = ReviewResponse.builder().findings(List.of(item)).build();

    assertTrue(FollowUpAnalyzer.replacedThisRound(null, List.of(inline), RATED).isEmpty());
    var now =
        FollowUpAnalyzer.replacedThisRound(Arrays.asList(null, roundOne), List.of(inline), RATED);
    assertSame(inline, now.get(item));
    var roundTwo = ReviewResponse.builder().findings(List.of(inline)).build();
    assertTrue(
        FollowUpAnalyzer.replacedThisRound(List.of(roundTwo, roundOne), List.of(inline), RATED)
            .isEmpty(),
        "round two replaced it already, so it is not this round's replacement");
  }

  @Test
  void aLaterReplacementIsWorkedOutForTheRoundItIsAskedAbout() {
    var item =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/A.java")
            .line(10)
            .title("Possible null user before logging")
            .description("d")
            .build();
    var inline =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/A.java")
            .line(10)
            .title("Possible null user before logging")
            .description("d")
            .build();
    // One finding object stored in two rounds: round two replaced the first copy, and nothing after
    // round three replaced the second, so this round's finding replaces that one.
    var roundOne = ReviewResponse.builder().findings(List.of(item)).build();
    var roundTwo = ReviewResponse.builder().findings(List.of(inline)).build();
    var roundThree = ReviewResponse.builder().findings(List.of(item)).build();
    var threads =
        new FollowUpAnalyzer.Threads(null, null, f -> Finding.fromAiResponse(f).postsInline());

    var now =
        FollowUpAnalyzer.replacedThisRound(
            List.of(roundThree, roundTwo, roundOne), List.of(inline), threads);

    assertSame(inline, now.get(item));
  }

  @Test
  void carriedByReplacementKeepsWhatThisRoundReplacedAsAHoldOrTheCloseItIs() {
    var item =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/A.java")
            .line(10)
            .title("Item")
            .description("d")
            .build();
    var hold =
        new FollowUpAnalyzer.HeldPrevious(
            new ReviewResult.PreviousFindingStatus(
                1, "unresolved", "held", new ReviewResult.EarlierRound(item, null)),
            item);
    var standing =
        new FollowUpAnalyzer.HeldPrevious(
            new ReviewResult.PreviousFindingStatus(
                0, "justified", "settled", new ReviewResult.EarlierRound(item, null)),
            item);
    Set<ReviewResponse.Finding> replaced =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    replaced.add(item);
    Map<ReviewResponse.Finding, ReviewResponse.Finding> now = new java.util.IdentityHashMap<>();
    now.put(item, item);

    assertSame(hold, FollowUpAnalyzer.carriedByReplacement(hold, Set.of(), Map.of()));
    assertEquals(null, FollowUpAnalyzer.carriedByReplacement(hold, replaced, Map.of()));
    assertEquals(null, FollowUpAnalyzer.carriedByReplacement(standing, replaced, Map.of()));
    // #1437: closed in the round that raised it again, the item still leaves with its status.
    assertSame(standing, FollowUpAnalyzer.carriedByReplacement(standing, replaced, now));
    var carried = FollowUpAnalyzer.carriedByReplacement(hold, replaced, now);
    assertEquals(FollowUpAnalyzer.REPLACED_NOTE, carried.status().note());
    assertEquals(hold.status().earlierRound(), carried.status().earlierRound());
  }

  // #951: double-check items a later finding replaced.

  private static final ReviewResponse.Finding LISTED =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("low")
          .file("src/A.java")
          .line(10)
          .title("Possible null user before logging")
          .description("d")
          .build();

  private static final ReviewResponse.Finding LISTED_INLINE =
      ReviewResponse.Finding.builder()
          .risk("high")
          .confidence("high")
          .file("src/A.java")
          .line(10)
          .title("Possible null user before logging")
          .description("d")
          .build();

  /**
   * Replacement by the surface the later copy has. One that posts a thread replaces the item at any
   * rating: the item got its thread. One that is itself only listed replaces it at no lower rating,
   * since the guard drops a listed repeat that says less.
   */
  @Test
  void aThreadReplacesAListedItemAtAnyRatingAndAListedRepeatOnlyAtNoLowerOne() {
    var lowerThread =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("src/A.java")
            .line(10)
            .title("Possible null user before logging")
            .description("d")
            .build();
    var lowerItem =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file("src/A.java")
            .line(10)
            .title("Possible null user before logging")
            .description("d")
            .build();
    var anotherKey =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("src/A.java")
            .line(10)
            .title("`MAX_USERS` is read before logging")
            .description("d")
            .build();
    var item =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/A.java")
            .line(10)
            .title("`MAX_ROWS` is read before logging")
            .description("d")
            .build();

    assertTrue(replacesWhenRatedForAThread(lowerThread, LISTED));
    assertFalse(replacesWhenRatedForAThread(lowerItem, LISTED));
    assertTrue(replacesWhenRatedForAThread(LISTED_INLINE, LISTED));
    assertFalse(
        replacesWhenRatedForAThread(anotherKey, item),
        "a thread about another key is another defect at any rating");
    var roundOne = ReviewResponse.builder().findings(List.of(LISTED)).build();
    assertEquals(
        Map.of(LISTED, lowerThread),
        FollowUpAnalyzer.replacedThisRound(List.of(roundOne), List.of(lowerThread), RATED));
  }

  @Test
  void replacedPriorsNamesOnlyListedItemsALaterFindingRestates() {
    var inline =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("src/B.java")
            .line(5)
            .title("Missing null check")
            .description("may NPE")
            .build();
    var roundOne = ReviewResponse.builder().findings(List.of(LISTED, inline)).build();
    var lessSevere =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file("src/A.java")
            .line(10)
            .title("Possible null user before logging")
            .description("d")
            .build();

    assertTrue(FollowUpAnalyzer.replacedPriors(null, List.of(LISTED_INLINE), RATED).isEmpty());
    assertTrue(
        FollowUpAnalyzer.replacedPriors(List.of(roundOne), List.of(lessSevere), RATED).isEmpty(),
        "a less severe restatement says less and replaces nothing");
    var replaced =
        FollowUpAnalyzer.replacedPriors(
            Arrays.asList(null, roundOne), List.of(LISTED_INLINE, inline), RATED);
    assertEquals(1, replaced.size());
    assertTrue(replaced.contains(LISTED), "the inline finding restated exactly is never replaced");
  }

  @Test
  void withoutReplacedDropsOnlyTheUnresolvedStatusOfAReplacedItem() {
    var previous = List.of(LISTED, LISTED_INLINE);
    Set<ReviewResponse.Finding> replaced =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    replaced.add(LISTED);
    var statuses =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there"),
            new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there"),
            new ReviewResponse.PreviousFindingStatus(0, "unresolved", "no id"),
            new ReviewResponse.PreviousFindingStatus(3, "unresolved", "out of range"));

    assertEquals(
        statuses.subList(1, 5), FollowUpAnalyzer.withoutReplaced(previous, statuses, replaced));
    assertSame(statuses, FollowUpAnalyzer.withoutReplaced(previous, statuses, Set.of()));
  }

  // --- #1066 B: an earlier round's finding fixed in place, its anchor line still in the diff

  /** Round one's SQL finding with a suggestion, then a round that raised something else. */
  private List<FollowUpAnalyzer.HeldPrevious> fixCheckOver(
      String suggestionNew, String aPatch, Map<String, String> renames) {
    var roundOne =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("critical")
                        .file("src/A.java")
                        .line(10)
                        .title("SQL injection")
                        .description("raw query")
                        .suggestionOld("String q = base + id;")
                        .suggestionNew(suggestionNew)
                        .build()))
            .build();
    var roundTwo =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("low")
                        .file("src/C.java")
                        .line(1)
                        .title("New")
                        .description("n")
                        .build()))
            .build();
    return analyzer.heldPreviousFindings(
        List.of(roundTwo, roundOne),
        List.of(),
        new FollowUpAnalyzer.ReplyThreads(List.of(SQL_THREAD), BOT_ID, KnownWriters.ALL),
        List.of(),
        new DiffLineResolver(Map.of("src/A.java", aPatch, "src/C.java", patch(1))),
        renames,
        () -> "+unrelated();");
  }

  private static final String GUARD_ADDED =
      "@@ -9,2 +9,3 @@\n context();\n+requireNumeric(id);\n String q = base + id;";

  @Test
  void anEarlierRoundFindingWhoseSuggestedFixLandedAboveItsAnchorIsResolved() {
    var entry =
        entryFor(
            fixCheckOver("requireNumeric(id);\n\nString q = base + id;", GUARD_ADDED, Map.of()),
            "SQL injection");

    assertEquals("resolved", entry.status().status());
    assertEquals(FollowUpAnalyzer.FIX_LANDED_NOTE, entry.status().note());
    assertEquals(300L, entry.status().earlierRound().threadRootId());
    assertTrue(entry.status().closesEarlierRound());
  }

  /** Lean to hold: every shape the fix check cannot vouch for stays open. */
  @Test
  void anEarlierRoundFindingStaysHeldWhenItsSuggestedFixIsNotShownToHaveLanded() {
    var contextOnly = "@@ -9,2 +9,2 @@\n requireNumeric(id);\n String q = base + id;";
    var partly = "@@ -9,2 +9,3 @@\n context();\n+requireNumeric(id);\n String q = base + id;";

    assertTrue(entryFor(fixCheckOver(null, GUARD_ADDED, Map.of()), "SQL injection").holdsOpen());
    assertTrue(
        entryFor(fixCheckOver("String q = base + id;", GUARD_ADDED, Map.of()), "SQL injection")
            .holdsOpen(),
        "a suggestion that adds nothing");
    assertTrue(
        entryFor(
                fixCheckOver("return;\nString q = base + id;", GUARD_ADDED, Map.of()),
                "SQL injection")
            .holdsOpen(),
        "a suggestion made only of short lines");
    assertTrue(
        entryFor(
                fixCheckOver("requireNumeric(id);\nString q = base + id;", contextOnly, Map.of()),
                "SQL injection")
            .holdsOpen(),
        "a fix line that is only context was there before");
    assertTrue(
        entryFor(
                fixCheckOver(
                    "requireNumeric(id);\nlogAccess(user, id);\nString q = base + id;",
                    partly,
                    Map.of()),
                "SQL injection")
            .holdsOpen(),
        "one suggested line is missing");
    assertTrue(
        entryFor(
                fixCheckOver(
                    "requireNumeric(id);\nString q = base + id;",
                    String.join(
                        "\n",
                        "@@ -9,2 +9,8 @@",
                        " context();",
                        " String q = base + id;",
                        "+a();",
                        "+b();",
                        "+c();",
                        "+d();",
                        "+e();",
                        "+requireNumeric(id);"),
                    Map.of()),
                "SQL injection")
            .holdsOpen(),
        "the same guard added elsewhere in the file");
  }

  /**
   * One defect raised twice with two suggested fixes: the copy whose fix landed is resolved, and
   * the copy whose fix did not stays held. Each copy is judged by its own suggestion.
   */
  @Test
  void aCopyStaysHeldUntilItsOwnSuggestedFixLands() {
    var roundOne =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("high")
                        .file("src/A.java")
                        .line(10)
                        .title("SQL injection")
                        .description("raw query")
                        .suggestionOld("String q = base + id;")
                        .suggestionNew("requireNumeric(id);\nString q = base + id;")
                        .build()))
            .build();
    var roundTwo =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("critical")
                        .file("src/A.java")
                        .line(11)
                        .title("SQL injection")
                        .description("raw query")
                        .suggestionOld("String q = base + id;")
                        .suggestionNew("validateWithAllowList(id);\nString q = base + id;")
                        .build()))
            .build();
    var roundThree =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("low")
                        .file("src/C.java")
                        .line(1)
                        .title("New")
                        .description("n")
                        .build()))
            .build();

    var entries =
        analyzer.heldPreviousFindings(
            List.of(roundThree, roundTwo, roundOne),
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(List.of(), BOT_ID, KnownWriters.ALL),
            List.of(),
            new DiffLineResolver(Map.of("src/A.java", GUARD_ADDED, "src/C.java", patch(1))),
            Map.of(),
            () -> "+unrelated();");

    var copies = entries.stream().filter(e -> "SQL injection".equals(e.finding().title())).toList();
    assertEquals(2, copies.size());
    assertEquals(
        List.of("resolved", "unresolved"), copies.stream().map(e -> e.status().status()).toList());
    assertEquals("critical", copies.get(1).finding().risk());
  }

  /** A reply from a deleted account carries no author, so it clears nothing. */
  @Test
  void aThreadDirectiveWithNoAuthorClearsNothing() {
    var orphan =
        GitHubReviewClient.PullRequestComment.builder(400L)
            .inReplyToId(300L)
            .path("src/A.java")
            .body("@thrillhousebot resolved")
            .user(null)
            .authorAssociation("MEMBER")
            .build();

    var entries =
        entriesOver(
            Map.of("src/A.java", patch(10), "src/B.java", patch(5)),
            List.of(),
            List.of(SQL_THREAD, orphan));

    assertTrue(entryFor(entries, "SQL injection").holdsOpen());
  }

  /**
   * One defect raised in two rounds, the older copy cleared from the conversation and the newer on
   * its thread: the conversation note is kept, so the thread still gets the directive's reply.
   */
  @Test
  void aConversationClearOnOneMemberKeepsItsNoteOverAThreadClearOnAnother() {
    var roundOne =
        """
        {"findings": [
          {"risk": "high", "file": "src/A.java", "line": 10, "title": "SQL injection",
           "description": "raw query"}
        ]}
        """;
    var roundTwo =
        """
        {"findings": [
          {"risk": "critical", "file": "src/A.java", "line": 11, "title": "SQL injection",
           "description": "raw query"}
        ]}
        """;
    var roundThree =
        """
        {"findings": [
          {"risk": "low", "file": "src/C.java", "line": 1, "title": "New", "description": "n"}
        ]}
        """;

    var entries =
        analyzer.heldPreviousFindings(
            analyzer.parsePreviousResponses(List.of(roundThree, roundTwo, roundOne)),
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(
                List.of(
                    SQL_THREAD,
                    comment(400L, 300L, "src/A.java", "@thrillhousebot resolved", "maintainer")),
                BOT_ID,
                KnownWriters.ALL),
            List.of(maintainerSays(CLEARS_FINDING_ONE)),
            new DiffLineResolver(Map.of("src/A.java", patch(10), "src/C.java", patch(1))),
            Map.of(),
            () -> "+unrelated();");

    var cleared = entryFor(entries, "SQL injection");
    assertEquals("resolved", cleared.status().status());
    assertEquals(FollowUpAnalyzer.conversationClearedNote(BOT_ID), cleared.status().note());
  }

  @Test
  void consolidatedDeltaNamesAreNotOfferedAsPriorFindings() {
    var delta =
        FollowUpDeltaSummary.DELTA_HEADING
            + "\n\n"
            + "- **New findings this round:** 1\n"
            + "- **Previous findings resolved:** 1\n"
            + "  - src/A.java:10 — Closed bug\n"
            + "- **Previous findings still open:** 2\n";
    var body =
        "ThrillhouseBot requested changes — see inline.\n\n"
            + delta
            + "\n- src/B.java:20 — Actual open bug\n\n> Partial coverage remains disclosed.";
    var context =
        analyzer.buildPreviousFindingsContext(
            List.of(
                GitHubReviewClient.ReviewResponse.builder(1L)
                    .body(body)
                    .state("CHANGES_REQUESTED")
                    .commitId("sha")
                    .user(new GitHubReviewClient.ReviewResponse.User(BOT))
                    .build()),
            BOT_ID);
    assertFalse(context.contains("Closed bug"), context);
    assertFalse(context.contains("findings resolved"), context);
    assertTrue(context.contains("Actual open bug"), context);
    assertTrue(context.contains("Partial coverage"), context);
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(delta));
  }

  @Test
  void consolidatedDeltaAtTheEndOrStartKeepsOnlyUnrelatedContent() {
    var delta =
        FollowUpDeltaSummary.DELTA_HEADING
            + "\n\n"
            + "- **New findings this round:** 1\n"
            + "- **Previous findings resolved:** 0\n"
            + "- **Previous findings still open:** 0";
    assertEquals("", FollowUpAnalyzer.withoutClosedFindingNames(delta));
    assertEquals(
        "real finding", FollowUpAnalyzer.withoutClosedFindingNames("real finding\n\n" + delta));
    assertEquals(
        "real finding", FollowUpAnalyzer.withoutClosedFindingNames(delta + "\n\nreal finding"));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {
        "",
        "\n\n",
        "\n\n- **New findings this round:** 1",
        "\n\n- ordinary finding\n- **Previous findings resolved:** 0",
        "\n\n- **New findings this round:** 1\n- ordinary finding",
        "\n\n- **New findings this round:** 1\n- **Previous findings resolved:** 0",
        "\n\n"
            + "- **New findings this round:** 1\n"
            + "- **Previous findings resolved:** 0\n"
            + "- ordinary finding",
        "\n\n- **New findings this round:** \n- **Previous findings resolved:** 0",
        "\n\n- **New findings this round:** x\n- **Previous findings resolved:** 0"
      })
  void incompleteDeltaLookalikesAreNotStrippedFromRealReviewContent(String suffix) {
    var body = "real finding\n\n" + FollowUpDeltaSummary.DELTA_HEADING + suffix;
    assertEquals(body.strip(), FollowUpAnalyzer.withoutClosedFindingNames(body));
  }

  @Test
  void consolidatedBotStatusCannotClearAnOpenFindingAsAMaintainerDirective() {
    var prior =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .file("src/A.java")
            .line(10)
            .title("Closed bug")
            .description("details")
            .build();
    var body =
        FollowUpDeltaSummary.DELTA_HEADING
            + "\n\n"
            + "- **New findings this round:** 0\n- **Previous findings resolved:** 1\n"
            + "  - src/A.java:10 — Closed bug\n- **Previous findings still open:** 0";
    var statuses = List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still open"));
    var rewritten =
        analyzer.clearNamedInConversation(
            List.of(prior),
            statuses,
            List.of(
                IssueComments.of(
                    1L, body, new GitHubReviewClient.ReviewResponse.User(BOT), "OWNER")),
            BOT_ID,
            KnownWriters.ALL);
    assertEquals(statuses, rewritten);
  }

  /**
   * The lines a review body is read back by are the bot's only outside a fenced block: inside one a
   * line is code a finding quotes, which can be any text, a hidden marker of the bot's own, the
   * lead-in of its lists or its sentence on clearing an item included. Read as the bot's, a quoted
   * marker took everything after it out of the body, to the body's end when nothing closed it.
   */
  @ParameterizedTest
  @MethodSource("linesOfTheBotsOwn")
  void aLineOfTheBotsOwnQuotedInAFencedBlockIsKeptWithWhatFollowsIt(String quoted) {
    var body =
        String.join(
            "\n",
            "**HIGH — The template writes the marker by hand**",
            "",
            "```java",
            quoted,
            "",
            "- a line of the quoted code",
            "```",
            "",
            "The text after the block is the finding's own.");

    assertEquals(body, FollowUpAnalyzer.withoutClosedFindingNames(body));
  }

  /** The delta's headings are built from the branding, so they are no compile-time constants. */
  static Stream<String> linesOfTheBotsOwn() {
    return Stream.of(
        ReadBackMarkers.PREVIOUS_START,
        ReadBackMarkers.STATUS,
        ClosedFindingNames.REVIEW_BODY_LEAD_IN + "1 finding(s):",
        OpenFindingNames.REVIEW_BODY_LEAD_IN + "1 previous finding(s) as open:",
        FollowUpDeltaSummary.DELTA_HEADING,
        FollowUpDeltaSummary.BRANDED_DELTA_HEADING);
  }

  /**
   * A custom App opens its closed and open lists with its own name, as markdown writes it, behind
   * the section markers, so a later round still takes both lists out of a review body as the bot's
   * own.
   */
  @ParameterizedTest
  @CsvSource({"acme-reviewer[bot], Acme-reviewer", "acme_[bot], Acme\\_"})
  void theListsACustomLoginWroteAreReadBackAsItsOwn(String login, String name) {
    var acme = BotIdentity.of(login);
    var closed =
        ClosedFindingNames.reviewBodySection(
            ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
                .previousStatuses(
                    List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "fixed")))
                .build(),
            List.of(
                ReviewResponse.Finding.builder()
                    .risk("high")
                    .confidence("high")
                    .file("src/C.java")
                    .line(5)
                    .title("Old leak")
                    .description("d")
                    .build()),
            acme);
    var open =
        OpenFindingNames.section(
            List.of(new Finding(RiskLevel.HIGH, "src/A.java", 3, "Open leak", "d", null, null)),
            new OpenFindingNames.Threads(
                InlineComments.NONE, List.of(), List.of(), acme, "https://github.com/o/r/pull/1"),
            60_000);

    assertTrue(
        closed.contains("\n" + name + " closed 1 previous finding(s) this round:\n"), closed);
    assertTrue(open.contains("\n" + name + " still lists 1 previous finding(s) as open:\n"), open);
    assertEquals(
        "Finding text.",
        FollowUpAnalyzer.withoutClosedFindingNames("Finding text.\n\n" + closed + "\n\n" + open));
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(closed + "\n\n" + open));
  }

  /**
   * Under the shipped logins the producers write the lead-ins word for word as the recognizers of
   * bodies posted before the markers spell them, so a default installation posts what it did.
   */
  @Test
  void theShippedLoginsWriteTheLeadInsAsTheOlderBodiesSpellThem() {
    var name = BrandChrome.proseName(BotIdentity.of("thrillhousebot[bot]"));

    assertEquals(ClosedFindingNames.REVIEW_BODY_LEAD_IN, ClosedFindingNames.reviewBodyLeadIn(name));
    assertEquals(OpenFindingNames.REVIEW_BODY_LEAD_IN, OpenFindingNames.reviewBodyLeadIn(name));
    assertEquals(
        ReviewResult.NO_ISSUES_CI_PENDING_LEAD_IN, ReviewResult.noIssuesCiPendingLeadIn(name));
    assertEquals(
        ReviewResult.NO_ISSUES_CI_UNREADABLE_LEAD_IN,
        ReviewResult.noIssuesCiUnreadableLeadIn(name));
  }

  /** A quoted clearing sentence is code too, and the line under it stays. */
  @Test
  void theClearingSentenceQuotedInAFencedBlockIsKept() {
    var instruction = OpenFindingNames.clearingInstruction(BotIdentity.of("thrillhousebot[bot]"));
    var body = String.join("\n", "Finding text.", "", "```", instruction, "", "code", "```");

    assertEquals(body, FollowUpAnalyzer.withoutClosedFindingNames(body));
  }

  /**
   * The other direction: the bot's own section is still taken out, and its closing marker is the
   * one outside code. A closing marker quoted in a block inside the section does not end it.
   */
  @Test
  void theBotsOwnSectionIsStillRemovedAroundAQuotedMarker() {
    var body =
        String.join(
            "\n",
            "Before",
            "",
            ReadBackMarkers.PREVIOUS_START,
            "ThrillhouseBot still lists 1 previous finding(s) as open:",
            "",
            "```",
            ReadBackMarkers.PREVIOUS_END,
            "```",
            "- `a.java:3` — Still open",
            ReadBackMarkers.PREVIOUS_END,
            "",
            "After");

    var read = FollowUpAnalyzer.withoutClosedFindingNames(body);

    assertEquals(List.of("Before", "After"), read.lines().filter(l -> !l.isBlank()).toList());
  }

  @Test
  void brandedDeltaHeadingIsRecognizedAsSelfAuthoredAndStrippedFromFallbackContext() {
    var delta =
        FollowUpDeltaSummary.BRANDED_DELTA_HEADING
            + "\n\n"
            + "- **New findings this round:** 1\n"
            + "- **Previous findings resolved:** 1\n"
            + "  - src/A.java:10 — Closed bug\n"
            + "- **Previous findings still open:** 1\n";
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(delta));
    assertEquals(
        "real finding", FollowUpAnalyzer.withoutClosedFindingNames("real finding\n\n" + delta));
  }

  @Test
  void preKeyThreadWithBrandChromeHeaderMatchesItsOwnFinding() {
    var finding =
        new Finding(RiskLevel.HIGH, "src/A.java", 10, "Race on shared counter", "d", null, null);
    var body =
        "`🟠 HIGH` · **Race on shared counter**\n\nd\n\n" + SuggestionFormatter.findingMarker(1);
    var thread =
        GitHubReviewClient.PullRequestComment.builder(42L)
            .path("src/A.java")
            .body(body)
            .user(new GitHubReviewClient.ReviewResponse.User(BOT))
            .build();

    assertEquals(
        java.util.Optional.of(42L),
        FollowUpAnalyzer.openFindingThread(finding, List.of(thread), BOT_ID));
  }

  @Test
  void preKeyThreadMatchesEscapedMentionTitleRenderedBySuggestionFormatter() {
    var finding =
        new Finding(
            RiskLevel.HIGH, "src/A.java", 10, "Ask @octocat before merging", "d", null, null);
    var body =
        "`🟠 HIGH` · **Ask @&#8203;octocat before merging**\n\nd\n\n"
            + SuggestionFormatter.findingMarker(1);
    var thread =
        GitHubReviewClient.PullRequestComment.builder(43L)
            .path("src/A.java")
            .body(body)
            .user(new GitHubReviewClient.ReviewResponse.User(BOT))
            .build();

    assertEquals(
        java.util.Optional.of(43L),
        FollowUpAnalyzer.openFindingThread(finding, List.of(thread), BOT_ID));
  }

  @Test
  void replyThreadsCopyTheCommentsReadAndKeepAnUnreadListNull() {
    var read = new ArrayList<GitHubReviewClient.PullRequestComment>(List.of(SQL_THREAD));
    var threads = new FollowUpAnalyzer.ReplyThreads(read, BOT_ID, KnownWriters.ALL);
    read.clear();

    assertEquals(List.of(SQL_THREAD), threads.inlineComments());
    assertNull(new FollowUpAnalyzer.ReplyThreads(null, BOT_ID, KnownWriters.ALL).inlineComments());
  }

  @Test
  void mixedCommentAppliesEachDirectiveWithItsOwnVerb() {
    var f1 =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/R1.java")
            .line(11)
            .title("Resolved one")
            .description("d1")
            .build();
    var f2 =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file(PAUSE_FILE)
            .line(60)
            .title(RACE_TITLE)
            .description("d2")
            .build();
    var f3 =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/R2.java")
            .line(22)
            .title("Resolved two")
            .description("d3")
            .build();
    var f4 =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/D2.java")
            .line(33)
            .title("Declined two")
            .description("d4")
            .build();
    var findings = List.of(f1, f2, f3, f4);
    var mixedBody =
        "@thrillhousebot resolved `src/R1.java:11` — Resolved one\n"
            + "Fixed in commit abc.\n\n"
            + DECLINES_RACE
            + "\n"
            + ASYNC_AFTER_ACK
            + "\n\n@thrillhousebot resolved `src/R2.java:22` — Resolved two\n"
            + "Done.\n\n"
            + "@thrillhousebot declined `src/D2.java:33` — Declined two\n"
            + "Accepted risk for this release.";

    var declines = FollowUpAnalyzer.conversationDeclines(mixedBody, BOT_ID);
    assertEquals(2, declines.size(), declines.toString());
    assertEquals(DECLINES_RACE, declines.get(0).naming());
    assertEquals(
        ASYNC_AFTER_ACK,
        declines.get(0).reason(),
        "a resolved directive below a declined one must not leak into its reason");
    assertEquals(
        "@thrillhousebot declined `src/D2.java:33` — Declined two", declines.get(1).naming());
    assertEquals("Accepted risk for this release.", declines.get(1).reason());

    var conversation = List.of(declines(901L, mixedBody));
    assertTrue(FollowUpAnalyzer.namedByClearDirective(f1, conversation, BOT_ID, KnownWriters.ALL));
    assertFalse(FollowUpAnalyzer.namedByClearDirective(f2, conversation, BOT_ID, KnownWriters.ALL));
    assertTrue(FollowUpAnalyzer.namedByClearDirective(f3, conversation, BOT_ID, KnownWriters.ALL));
    assertFalse(FollowUpAnalyzer.namedByClearDirective(f4, conversation, BOT_ID, KnownWriters.ALL));

    var unresolved =
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still"),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still"),
            new ReviewResponse.PreviousFindingStatus(3, "unresolved", "still"),
            new ReviewResponse.PreviousFindingStatus(4, "unresolved", "still"));

    var clearedOnly =
        analyzer.clearNamedInConversation(
            findings, unresolved, conversation, BOT_ID, KnownWriters.ALL);
    assertEquals(
        List.of("resolved", "unresolved", "resolved", "unresolved"),
        clearedOnly.stream().map(ReviewResponse.PreviousFindingStatus::status).toList());

    var round = FollowUpAnalyzer.PreviousRound.of(findings);
    var rechecked =
        analyzer.recheckDeclines(
            round,
            unresolved,
            List.of(),
            conversation,
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);
    var combined =
        analyzer.clearNamedInConversation(
            round, rechecked, conversation, List.of(), BOT_ID, KnownWriters.ALL);
    assertEquals(
        List.of("resolved", "unresolved", "resolved", "justified"),
        combined.stream().map(ReviewResponse.PreviousFindingStatus::status).toList(),
        "only the resolved findings close; the contradicted decline stays unresolved and the valid"
            + " decline becomes justified");

    var resolver =
        new DiffLineResolver(
            Map.of(
                "src/R1.java",
                patch(11),
                PAUSE_FILE,
                patch(60),
                "src/R2.java",
                patch(22),
                "src/D2.java",
                patch(33)));
    var held =
        analyzer.heldPreviousFindings(
            List.of(ReviewResponse.builder().findings(findings).build()),
            List.of(),
            new FollowUpAnalyzer.ReplyThreads(List.of(), BOT_ID, KnownWriters.ALL),
            conversation,
            resolver,
            Map.of(),
            () -> DISPATCHING_DIFF);
    assertEquals(
        List.of("resolved", "unresolved", "resolved", "justified"),
        held.stream().map(h -> h.status().status()).toList());

    // withoutConversationCleared drops re-raised findings named by resolved, never declined.
    var unchanged =
        new DiffLineResolver(
            Map.of(),
            List.of(),
            DiffLineResolver.HeadFiles.NONE,
            (priorRound, path) -> DiffLineResolver.FileChange.UNCHANGED);
    var dropped =
        FollowUpAnalyzer.withoutConversationCleared(
            ReviewResponse.builder().findings(findings).build(),
            List.of(ReviewResponse.builder().findings(findings).build()),
            List.of(java.time.Instant.parse("2026-01-01T00:00:00Z")),
            List.of(
                IssueComments.of(
                    905L,
                    mixedBody,
                    new GitHubReviewClient.ReviewResponse.User("maintainer"),
                    "MEMBER",
                    "2026-01-02T00:00:00Z")),
            unchanged,
            BOT_ID,
            KnownWriters.ALL);
    assertEquals(List.of(f2, f4), dropped.findings());
  }

  @Test
  void mixedCommentConflictFavorsDeclinedOverResolvedRegardlessOfOrder() {
    var other =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/Other.java")
            .line(15)
            .title("Other issue")
            .description("d")
            .build();
    var findings = List.of(RACE_PREVIOUS.getFirst(), other);
    var unresolved = bothUnresolved();

    for (var body :
        List.of(
            "@thrillhousebot resolved `"
                + RACE_LOCATOR
                + "` — "
                + RACE_TITLE
                + "\nFixed\n\n"
                + DECLINES_RACE
                + "\n"
                + ASYNC_AFTER_ACK
                + "\n\n@thrillhousebot resolved `src/Other.java:15` — Other issue",
            DECLINES_RACE
                + "\n"
                + ASYNC_AFTER_ACK
                + "\n\n@thrillhousebot resolved `"
                + RACE_LOCATOR
                + "` — "
                + RACE_TITLE
                + "\nFixed\n\n@thrillhousebot resolved `src/Other.java:15` — Other issue")) {
      var conversation = List.of(declines(902L, body));
      assertFalse(
          FollowUpAnalyzer.namedByClearDirective(
              RACE_PREVIOUS.getFirst(), conversation, BOT_ID, KnownWriters.ALL));
      assertTrue(
          FollowUpAnalyzer.namedByClearDirective(other, conversation, BOT_ID, KnownWriters.ALL));

      var clearedOnly =
          analyzer.clearNamedInConversation(
              findings, unresolved, conversation, BOT_ID, KnownWriters.ALL);
      assertEquals(
          List.of("unresolved", "resolved"),
          clearedOnly.stream().map(ReviewResponse.PreviousFindingStatus::status).toList(),
          body);

      var round = FollowUpAnalyzer.PreviousRound.of(findings);
      var rechecked =
          analyzer.recheckDeclines(
              round,
              unresolved,
              List.of(),
              conversation,
              BOT_ID,
              KnownWriters.ALL,
              () -> DISPATCHING_DIFF);
      var combined =
          analyzer.clearNamedInConversation(
              round, rechecked, conversation, List.of(), BOT_ID, KnownWriters.ALL);
      assertEquals(
          List.of("unresolved", "resolved"),
          combined.stream().map(ReviewResponse.PreviousFindingStatus::status).toList(),
          body);

      var resolver =
          new DiffLineResolver(Map.of(PAUSE_FILE, patch(60), "src/Other.java", patch(15)));
      var held =
          analyzer.heldPreviousFindings(
              List.of(ReviewResponse.builder().findings(findings).build()),
              List.of(),
              new FollowUpAnalyzer.ReplyThreads(List.of(), BOT_ID, KnownWriters.ALL),
              conversation,
              resolver,
              Map.of(),
              () -> DISPATCHING_DIFF);
      assertEquals(
          List.of("unresolved", "resolved"),
          held.stream().map(h -> h.status().status()).toList(),
          body);
    }

    // Separate comments still preserve per-comment clear matching.
    var separate =
        List.of(
            declines(904L, DECLINES_RACE + "\n" + ASYNC_AFTER_ACK),
            declines(905L, "@thrillhousebot resolved `" + RACE_LOCATOR + "` — " + RACE_TITLE));
    assertTrue(
        FollowUpAnalyzer.namedByClearDirective(
            RACE_PREVIOUS.getFirst(), separate, BOT_ID, KnownWriters.ALL));

    // When the reason holds, the conflicted finding becomes justified (not resolved) and still
    // passes through the decline path.
    var validConflict =
        List.of(
            declines(
                903L,
                "@thrillhousebot resolved `"
                    + RACE_LOCATOR
                    + "` — "
                    + RACE_TITLE
                    + "\n\n"
                    + DECLINES_RACE
                    + "\nAccepted risk for this release."));
    var round = FollowUpAnalyzer.PreviousRound.of(RACE_PREVIOUS);
    var recheckedValid =
        analyzer.recheckDeclines(
            round,
            unresolvedRace(),
            List.of(),
            validConflict,
            BOT_ID,
            KnownWriters.ALL,
            () -> DISPATCHING_DIFF);
    var combinedValid =
        analyzer.clearNamedInConversation(
            round, recheckedValid, validConflict, List.of(), BOT_ID, KnownWriters.ALL);
    assertEquals("justified", combinedValid.getFirst().status());
  }

  @Test
  void mixedCommentOnOneLineAndWithCustomBotIdentityPartitionsBothVerbs() {
    var resolvedFirst =
        "@thrillhousebot resolved `src/R.java:10` — Resolved one and"
            + " @thrillhousebot declined `src/D.java:20` — Declined one\nBecause.";
    var d1 = FollowUpAnalyzer.ConversationDirectives.of(resolvedFirst, BOT_ID);
    assertTrue(d1.clears("src/R.java", 10, "Resolved one"));
    assertFalse(d1.clears("src/D.java", 20, "Declined one"));
    assertTrue(d1.declines("src/D.java", 20, "Declined one"));
    assertFalse(d1.declines("src/R.java", 10, "Resolved one"));
    assertEquals(List.of("Because."), d1.declines().stream().map(c -> c.reason()).toList());

    var declinedFirst =
        "@thrillhousebot declined `src/D.java:20` — Declined one and"
            + " @thrillhousebot resolved `src/R.java:10` — Resolved one\nDone.";
    var d2 = FollowUpAnalyzer.ConversationDirectives.of(declinedFirst, BOT_ID);
    assertTrue(d2.clears("src/R.java", 10, "Resolved one"));
    assertFalse(d2.clears("src/D.java", 20, "Declined one"));
    assertTrue(d2.declines("src/D.java", 20, "Declined one"));
    assertFalse(d2.declines("src/R.java", 10, "Resolved one"));
    assertEquals(List.of(""), d2.declines().stream().map(c -> c.reason()).toList());

    var custom = BotIdentity.of("my-review-bot[bot]");
    var customMixed =
        "@my-review-bot resolved `src/R.java:10` — Resolved one\n"
            + "@my-review-bot declined `src/D.java:20` — Declined one\nIntentional.";
    var dCustom = FollowUpAnalyzer.ConversationDirectives.of(customMixed, custom);
    assertTrue(dCustom.clears("src/R.java", 10, "Resolved one"));
    assertTrue(dCustom.declines("src/D.java", 20, "Declined one"));
    assertFalse(dCustom.clears("src/D.java", 20, "Declined one"));
    assertTrue(FollowUpAnalyzer.ConversationDirectives.of(customMixed, BOT_ID).clears().isEmpty());

    var empty = FollowUpAnalyzer.ConversationDirectives.of(null, BOT_ID);
    assertTrue(empty.clears().isEmpty());
    assertTrue(empty.declines().isEmpty());
    assertFalse(empty.namesPathAndLine("src/R.java", 10, "Resolved one"));

    var wrappedBeforeDeclined =
        "@thrillhousebot resolved\n"
            + "@thrillhousebot declined `src/D.java:20` — Declined one\n"
            + "Because.";
    var dWrapped = FollowUpAnalyzer.ConversationDirectives.of(wrappedBeforeDeclined, BOT_ID);
    assertFalse(dWrapped.clears("src/D.java", 20, "Declined one"));
    assertTrue(dWrapped.declines("src/D.java", 20, "Declined one"));
    assertEquals(List.of("Because."), dWrapped.declines().stream().map(c -> c.reason()).toList());
  }

  @Test
  void resolvedListAboveMentionClearsInSingleVerbAndMixedComments() {
    var singleVerb =
        """
        Fixed both:
        - `src/A.java:10` — SQL injection
        - `src/B.java:5` — Race

        @thrillhousebot resolved
        """;
    var dSingle = FollowUpAnalyzer.ConversationDirectives.of(singleVerb, BOT_ID);
    assertTrue(dSingle.clears("src/A.java", 10, "SQL injection"));
    assertTrue(dSingle.clears("src/B.java", 5, "Race"));
    assertTrue(dSingle.declines().isEmpty());

    var sql =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("low")
            .file("src/A.java")
            .line(10)
            .title("SQL injection")
            .description("d1")
            .build();
    var race =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/B.java")
            .line(5)
            .title("Race")
            .description("d2")
            .build();
    var singleConv = List.of(declines(910L, singleVerb));
    assertTrue(FollowUpAnalyzer.namedByClearDirective(sql, singleConv, BOT_ID, KnownWriters.ALL));
    assertTrue(FollowUpAnalyzer.namedByClearDirective(race, singleConv, BOT_ID, KnownWriters.ALL));

    var mixedListAbove =
        """
        Fixed both:
        - `src/R1.java:10` — Resolved one
        - `src/R2.java:11` — Resolved two

        @thrillhousebot resolved

        @thrillhousebot declined `src/D1.java:20` — Declined one
        Intentional design. Not touching `src/D2.java:30` — Declined two either.
        """;
    var dMixed = FollowUpAnalyzer.ConversationDirectives.of(mixedListAbove, BOT_ID);
    assertTrue(dMixed.clears("src/R1.java", 10, "Resolved one"));
    assertTrue(dMixed.clears("src/R2.java", 11, "Resolved two"));
    assertFalse(dMixed.clears("src/D1.java", 20, "Declined one"));
    assertFalse(dMixed.clears("src/D2.java", 30, "Declined two"));
    assertTrue(dMixed.declines("src/D1.java", 20, "Declined one"));
    assertFalse(dMixed.declines("src/D2.java", 30, "Declined two"));
    assertFalse(dMixed.declines("src/R1.java", 10, "Resolved one"));
    assertEquals(
        List.of("Intentional design. Not touching `src/D2.java:30` — Declined two either."),
        dMixed.declines().stream().map(FollowUpAnalyzer.ConversationDecline::reason).toList());

    var wrappedDeclinedBeforeResolved =
        "@thrillhousebot declined\n" + "@thrillhousebot resolved `src/R.java:10` — Resolved one";
    var dWrappedDeclined =
        FollowUpAnalyzer.ConversationDirectives.of(wrappedDeclinedBeforeResolved, BOT_ID);
    assertTrue(dWrappedDeclined.clears("src/R.java", 10, "Resolved one"));
    assertFalse(dWrappedDeclined.declines("src/R.java", 10, "Resolved one"));
  }

  @Test
  void zeroWidthSpaceAfterAtMatchesInRecognizerAndParserAlike() {
    var clearBody = "@\u200Bthrillhousebot resolved `src/A.java:10` — SQL injection";
    assertTrue(FollowUpAnalyzer.isClearDirective(clearBody, BOT_ID));
    assertTrue(
        FollowUpAnalyzer.ConversationDirectives.of(clearBody, BOT_ID)
            .clears("src/A.java", 10, "SQL injection"));
    var sql =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("low")
            .file("src/A.java")
            .line(10)
            .title("SQL injection")
            .description("d")
            .build();
    assertTrue(
        FollowUpAnalyzer.namedByClearDirective(
            sql, List.of(declines(911L, clearBody)), BOT_ID, KnownWriters.ALL));

    var declineBody = "@\u200Bthrillhousebot declined `src/D.java:20` — Declined one\nIntentional.";
    assertTrue(FollowUpAnalyzer.isDeclineDirective(declineBody, BOT_ID));
    var dDecline = FollowUpAnalyzer.ConversationDirectives.of(declineBody, BOT_ID);
    assertTrue(dDecline.declines("src/D.java", 20, "Declined one"));
    assertEquals(
        List.of("Intentional."),
        dDecline.declines().stream().map(FollowUpAnalyzer.ConversationDecline::reason).toList());

    var mixedBody =
        "@\u200Bthrillhousebot resolved `src/R.java:10` — Resolved one\n"
            + "@\u200Bthrillhousebot declined `src/D.java:20` — Declined one\n"
            + "Because.";
    var dMixed = FollowUpAnalyzer.ConversationDirectives.of(mixedBody, BOT_ID);
    assertTrue(dMixed.clears("src/R.java", 10, "Resolved one"));
    assertTrue(dMixed.declines("src/D.java", 20, "Declined one"));
    assertFalse(dMixed.clears("src/D.java", 20, "Declined one"));
    assertEquals(
        List.of("Because."),
        dMixed.declines().stream().map(FollowUpAnalyzer.ConversationDecline::reason).toList());

    for (var quoted :
        List.of(
            "`@\u200Bthrillhousebot resolved src/A.java:10 — SQL injection`",
            "> @\u200Bthrillhousebot resolved src/A.java:10 — SQL injection")) {
      assertFalse(FollowUpAnalyzer.isClearDirective(quoted, BOT_ID), quoted);
      assertFalse(
          FollowUpAnalyzer.ConversationDirectives.of(quoted, BOT_ID)
              .clears("src/A.java", 10, "SQL injection"),
          quoted);
    }
  }
}
