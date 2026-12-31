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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSessionPersistence;
import dev.thiagogonzaga.thrillhousebot.github.*;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkiverse.githubapp.GitHubClientProvider;
import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.NotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kohsuke.github.GHPermissionType;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GitHub;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

/**
 * Unit tests for {@link ReviewContextLoader} — the read side of the review pipeline extracted from
 * {@code ReviewOrchestrator}. Carries the diff/base-comparison, PR-files, prior-reviews,
 * inline-comment, bot-summary-detection, resolve-missing-details and project-stack cases verbatim.
 */
class ReviewContextLoaderTest {

  private static final String BOT_LOGIN = "thrillhousebot[bot]";

  /** How the previous-findings section lists a finding: its number, key, risk and place (#1322). */
  static String listed(int id, String risk, String file, int line, String title) {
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

  @Mock private GitHubPullRequestClient prClient;
  @Mock private GitHubReviewClient reviewClient;
  @Mock private GitHubCommentClient commentClient;
  @Mock private InstructionsResolver instructionsResolver;
  @Mock private RepoSettingsResolver repoSettingsResolver;
  @Mock private ProjectStackResolver projectStackResolver;
  @Mock private ConfigKeyContextResolver configKeyContextResolver;
  @Mock private PatchCoverageResolver patchCoverageResolver;
  @Mock private PrLabeler labeler;
  @Mock private FollowUpAnalyzer followUpAnalyzer;
  @Mock private ReviewSessionPersistence sessionPersistence;
  @Mock private ActiveModelSettings activeModel;

  private ReviewContextLoader loader;
  private final ReviewDiffFormatter diffFormatter = new ReviewDiffFormatter(List.of(), 5000);

  /** No stored finding rows: file changes are the comparisons' alone. */
  private final FindingStates findingStates = noStoredFindings();

  private static FindingStates noStoredFindings() {
    var states = mock(FindingStates.class);
    when(states.roundChanges(any(), any(), any(), any())).thenAnswer(call -> call.getArgument(3));
    return states;
  }

  private final SupersededFindingsCarryover carryover = new SupersededFindingsCarryover();

  @BeforeEach
  void setUp() {
    MockitoAnnotations.openMocks(this);
    // Default: budgeting off so existing formatter-driven assertions keep the line-capped path.
    when(activeModel.maxInputTokens()).thenReturn(0);
    lenient().when(followUpAnalyzer.parsePreviousResponses(any())).thenReturn(List.of());
    // A bare mock would answer null for the resolution record; the quiet default is a real NONE.
    lenient()
        .when(patchCoverageResolver.resolve(any(), any(), any(), anyList()))
        .thenReturn(PatchCoverageResolver.Resolution.NONE);
    loader =
        new ReviewContextLoader(
            prClient,
            reviewClient,
            new ReviewListing(
                reviewClient,
                mock(GitHubGraphQLClient.class),
                BotIdentity.from(List.of(BOT_LOGIN))),
            commentClient,
            instructionsResolver,
            repoSettingsResolver,
            projectStackResolver,
            diffFormatter,
            labeler,
            followUpAnalyzer,
            new BugFixContextResolver(commentClient),
            configKeyContextResolver,
            patchCoverageResolver,
            sessionPersistence,
            BotIdentity.from(List.of(BOT_LOGIN)),
            activeModel,
            carryover,
            findingStates,
            KnownWriters.resolver());
  }

  @Nested
  class RecognizingTheSummaryComment {

    @Test
    void aSummaryIsOneThatOpensWithTheMarkerOrTheHeadingOfEarlierVersions() {
      var marker = PrSummaryGenerator.SUMMARY_MARKER;
      var heading = PrSummaryGenerator.SUMMARY_HEADING;

      assertTrue(ReviewContextLoader.isBotSummaryComment(marker + "\n" + heading + "\n\ntext"));
      assertTrue(ReviewContextLoader.isBotSummaryComment("  " + marker + "  \r\ntext"));
      // Before the marker existed: the heading, alone or under the notices of a partial review.
      assertTrue(ReviewContextLoader.isBotSummaryComment(heading + "\n\ntext"));
      assertTrue(
          ReviewContextLoader.isBotSummaryComment(
              ReviewResult.truncationNotice(3) + heading + "\n\ntext"));
      assertTrue(ReviewContextLoader.isBotSummaryComment("\n> a notice\n>\n> more\n\n" + heading));
    }

    @Test
    void aCommentThatQuotesTheMarkerOrTheHeadingFurtherDownIsNotTheSummary() {
      var marker = PrSummaryGenerator.SUMMARY_MARKER;
      var heading = PrSummaryGenerator.SUMMARY_HEADING;

      assertFalse(ReviewContextLoader.isBotSummaryComment(null));
      assertFalse(ReviewContextLoader.isBotSummaryComment(""));
      assertFalse(ReviewContextLoader.isBotSummaryComment("> quoted only\n"));
      assertFalse(
          ReviewContextLoader.isBotSummaryComment("The file holds:\n```\n" + marker + "\n```\n"));
      assertFalse(ReviewContextLoader.isBotSummaryComment("\n" + marker + "\n"));
      assertFalse(
          ReviewContextLoader.isBotSummaryComment("Here is the summary again:\n\n" + heading));
      assertFalse(
          ReviewContextLoader.isBotSummaryComment("> quoted\n\nA reply.\n" + heading + "\n"));
      assertFalse(ReviewContextLoader.isBotSummaryComment(heading + " and more"));
    }
  }

  @Nested
  class BuildDiffString {

    @Test
    void shouldReturnNoChangesForNullList() {
      var result = diffFormatter.buildDiffString(null);
      assertEquals("(no changes detected)", result);
    }

    @Test
    void shouldReturnNoChangesForEmptyList() {
      var result = diffFormatter.buildDiffString(Collections.emptyList());
      assertEquals("(no changes detected)", result);
    }

    @Test
    void shouldFormatSingleFileWithPatch() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/main/Foo.java")
                  .status("modified")
                  .additions(5)
                  .deletions(3)
                  .changes(8)
                  .patch("@@ -1,3 +1,5 @@\n unchanged\n+added line\n+another line")
                  .build());

      var result = diffFormatter.buildDiffString(files);

      assertTrue(result.contains("## Overview: 1 files (+5 -3)"));
      assertTrue(result.contains("### src/main/Foo.java (modified, +5 -3)"));
      assertTrue(result.contains("```diff"));
      assertTrue(result.contains("+added line"));
    }

    @Test
    void shouldFormatSingleFileWithoutPatch() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("binary-file.png")
                  .status("modified")
                  .build());

      var result = diffFormatter.buildDiffString(files);

      assertTrue(result.contains("binary-file.png (modified, +0 -0)"));
      assertFalse(result.contains("```diff"));
    }

    @Test
    void shouldAccumulateTotalsAcrossMultipleFiles() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("a.java")
                  .status("modified")
                  .additions(10)
                  .deletions(2)
                  .changes(12)
                  .patch("@@ patch a")
                  .build(),
              GitHubPullRequestClient.FileDiff.builder("b.java")
                  .status("added")
                  .additions(25)
                  .changes(25)
                  .patch("@@ patch b")
                  .build(),
              GitHubPullRequestClient.FileDiff.builder("c.java")
                  .status("modified")
                  .additions(3)
                  .deletions(5)
                  .changes(8)
                  .build());

      var result = diffFormatter.buildDiffString(files);

      assertTrue(result.contains("## Overview: 3 files (+38 -7)"));
      assertTrue(result.contains("a.java"));
      assertTrue(result.contains("b.java"));
      assertTrue(result.contains("c.java"));
    }

    @Test
    void shouldHandleFilesWithZeroChanges() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("renamed-only.txt")
                  .status("renamed")
                  .previousFilename("old-name.txt")
                  .build());

      var result = diffFormatter.buildDiffString(files);

      assertTrue(result.contains("## Overview: 1 files (+0 -0)"));
      // Pure renames are disclosed in a rollup, not as empty ### sections (#386).
      assertTrue(
          result.contains(
              "1 pure rename omitted from AI review (`old-name.txt` → `renamed-only.txt`)"));
      assertFalse(result.contains("### renamed-only.txt"));
    }
  }

  @Nested
  class BuildBaseComparison {

    @Test
    void shouldReturnSafeMessageForNullBase() {
      var result =
          loader.buildBaseComparisonWithStats("auth", "owner", "repo", null, "abcdefgh").text();
      assertEquals("(regression comparison unavailable — refs too short)", result);
    }

    @Test
    void shouldReturnSafeMessageForNullHead() {
      var result =
          loader.buildBaseComparisonWithStats("auth", "owner", "repo", "abcdefgh", null).text();
      assertEquals("(regression comparison unavailable — refs too short)", result);
    }

    @Test
    void shouldReturnSafeMessageForShortBaseSha() {
      var result =
          loader.buildBaseComparisonWithStats("auth", "owner", "repo", "abc", "abcdefgh").text();
      assertEquals("(regression comparison unavailable — refs too short)", result);
    }

    @Test
    void shouldReturnSafeMessageForShortHeadSha() {
      var result =
          loader.buildBaseComparisonWithStats("auth", "owner", "repo", "abcdefgh", "def").text();
      assertEquals("(regression comparison unavailable — refs too short)", result);
    }

    @Test
    void shouldReturnSafeMessageWhenBothNull() {
      var result = loader.buildBaseComparisonWithStats("auth", "owner", "repo", null, null).text();
      assertEquals("(regression comparison unavailable — refs too short)", result);
    }

    @Test
    void shouldReturnNoChangesMessageWhenComparisonHasEmptyFiles() {
      var emptyComparison = new GitHubPullRequestClient.CompareResponse(3, List.of());
      when(prClient.compareCommits(
              any(), any(), eq("owner"), eq("repo"), eq("abcdefgh"), eq("hijklmn")))
          .thenReturn(emptyComparison);

      var result =
          loader
              .buildBaseComparisonWithStats("Bearer tok", "owner", "repo", "abcdefgh", "hijklmn")
              .text();

      assertEquals("(no changes between abcdefg and hijklmn)", result);
    }

    @Test
    void shouldReturnNoChangesMessageWhenComparisonHasNullFiles() {
      var nullFilesComparison = new GitHubPullRequestClient.CompareResponse(0, null);
      when(prClient.compareCommits(
              any(), any(), eq("owner"), eq("repo"), eq("abcdefgh"), eq("hijklmn")))
          .thenReturn(nullFilesComparison);

      var result =
          loader
              .buildBaseComparisonWithStats("Bearer tok", "owner", "repo", "abcdefgh", "hijklmn")
              .text();

      assertEquals("(no changes between abcdefg and hijklmn)", result);
    }

    @Test
    void shouldBuildComparisonWithFiles() {
      var comparison =
          new GitHubPullRequestClient.CompareResponse(
              2,
              List.of(
                  GitHubPullRequestClient.FileDiff.builder("src/Bar.java")
                      .status("modified")
                      .additions(3)
                      .deletions(1)
                      .changes(4)
                      .patch("@@ -1 +1,3 @@\n-old\n+new\n+extra")
                      .build()));
      when(prClient.compareCommits(
              any(), any(), eq("owner"), eq("repo"), eq("abcdefgh"), eq("hijklmn")))
          .thenReturn(comparison);

      var result =
          loader
              .buildBaseComparisonWithStats("Bearer tok", "owner", "repo", "abcdefgh", "hijklmn")
              .text();

      assertTrue(result.contains("## Changes between base and head"));
      assertTrue(result.contains("abcdefg..hijklmn: 2"));
      assertTrue(result.contains("src/Bar.java"));
      assertTrue(result.contains("```diff"));
      assertTrue(result.contains("+new"));
    }

    @Test
    void shouldSkipFilesWithoutPatchInComparison() {
      var comparison =
          new GitHubPullRequestClient.CompareResponse(
              1,
              List.of(
                  GitHubPullRequestClient.FileDiff.builder("binary.bin").status("modified").build(),
                  GitHubPullRequestClient.FileDiff.builder("src/Text.java")
                      .status("modified")
                      .additions(1)
                      .deletions(1)
                      .changes(2)
                      .patch("@@ patch")
                      .build()));
      when(prClient.compareCommits(
              any(), any(), eq("owner"), eq("repo"), eq("abcdefgh"), eq("hijklmn")))
          .thenReturn(comparison);

      var result =
          loader
              .buildBaseComparisonWithStats("Bearer tok", "owner", "repo", "abcdefgh", "hijklmn")
              .text();

      assertTrue(result.contains("src/Text.java"));
      assertFalse(result.contains("binary.bin"));
    }

    @Test
    void shouldReturnUnavailableOnException() {
      when(prClient.compareCommits(
              any(), any(), eq("owner"), eq("repo"), eq("abcdefgh"), eq("hijklmn")))
          .thenThrow(new RuntimeException("API down"));

      var result =
          loader
              .buildBaseComparisonWithStats("Bearer tok", "owner", "repo", "abcdefgh", "hijklmn")
              .text();

      assertEquals("(regression comparison unavailable)", result);
    }
  }

  @Nested
  class LoadWithTokenBudgeting {

    private static ReviewOrchestrator.ReviewRequest request() {
      return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 1)
          .commitSha("headsha1")
          .prTitle("Title")
          .prDescription("body")
          .baseSha("basesha1")
          .defaultBranch("main")
          .installationId(99L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .manualTrigger(true)
          .baseRef("main")
          .build();
    }

    private void stubCommonLoadDeps(List<GitHubPullRequestClient.FileDiff> files) {
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(files);
      when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("body")
                  .head(new GitHubPullRequestClient.Ref("headsha1"))
                  .base(new GitHubPullRequestClient.Ref("basesha1"))
                  .changedFiles(2)
                  .additions(10)
                  .deletions(3)
                  .build());
      when(prClient.compareCommits(
              any(), any(), eq("owner"), eq("repo"), eq("basesha1"), eq("headsha1")))
          .thenReturn(
              new GitHubPullRequestClient.CompareResponse(
                  1,
                  List.of(
                      GitHubPullRequestClient.FileDiff.builder("a.java")
                          .status("modified")
                          .additions(1)
                          .changes(1)
                          .patch("@@ -1 +1 @@\n+a")
                          .build(),
                      GitHubPullRequestClient.FileDiff.builder("b.java")
                          .status("modified")
                          .additions(1)
                          .changes(1)
                          .patch("@@ -1 +1 @@\n+b")
                          .build())));
      when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(List.of());
      when(commentClient.listComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(List.of());
      when(sessionPersistence.findAllPriorAiResponseJsons(any(), eq(1), anyLong()))
          .thenReturn(List.of());
      when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
          .thenReturn(new InstructionsResolver.ResolvedInstructions("", ""));
      when(labeler.fetchExistingLabels(any(), any(), any())).thenReturn(List.of());
      when(projectStackResolver.resolve(any(), any(), any(), anyLong())).thenReturn("");
    }

    @Test
    void tokenBudgetedSkipsLineCappedMegaDiffAndDoesNotOmitByLines() {
      when(activeModel.maxInputTokens()).thenReturn(48_000);
      var manyLines = "l1\nl2\nl3\nl4\nl5\nl6\nl7\nl8\nl9\nl10";
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("a.java")
                  .status("modified")
                  .additions(5)
                  .changes(5)
                  .patch(manyLines)
                  .build(),
              GitHubPullRequestClient.FileDiff.builder("b.java")
                  .status("modified")
                  .additions(5)
                  .changes(5)
                  .patch(manyLines)
                  .build(),
              GitHubPullRequestClient.FileDiff.builder("c.java")
                  .status("modified")
                  .additions(5)
                  .changes(5)
                  .patch(manyLines)
                  .build());
      stubCommonLoadDeps(files);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertEquals("", ctx.diff());
      assertEquals("", ctx.baseComparison());
      assertEquals(0, ctx.omittedFiles());
      assertEquals(3, ctx.reviewableFiles().size());
      // Line-capped mega-diff and uncapped base comparison must not run when budgeting is on —
      // both would only inflate shared prompt overhead for multi-call batches.
      verify(prClient).getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(1));
      verify(prClient, never()).compareCommits(any(), any(), any(), any(), any(), any());
    }

    /** #1767: a failed listing of the reviews is told apart from a pull request with none. */
    @Test
    void theContextSaysWhetherThePriorReviewsWereListed() {
      when(activeModel.maxInputTokens()).thenReturn(0);
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("a.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+x")
                  .build());
      stubCommonLoadDeps(files);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      assertTrue(loader.load("auth", request(), session).priorReviewsRead());

      when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenThrow(new RuntimeException("GitHub API error"));
      var unread = loader.load("auth", request(), session);

      assertFalse(unread.priorReviewsRead());
      assertTrue(unread.priorReviews().isEmpty());
    }

    @Test
    void budgetingDisabledStillBuildsLineCappedDiff() {
      when(activeModel.maxInputTokens()).thenReturn(0);
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("a.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+x")
                  .build());
      stubCommonLoadDeps(files);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertTrue(ctx.diff().contains("## Overview"));
      assertTrue(ctx.diff().contains("### a.java"));
      assertEquals(0, ctx.omittedFiles());
    }

    /**
     * Per-repo ignore globs (#51): what the repository declares in {@code
     * .github/thrillhousebot.yml} is unioned with the deployment-wide list before the
     * reviewable-file set is computed, so the extra paths never reach the model.
     */
    @Test
    void perRepoIgnorePatternsNarrowTheReviewableFileSet() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build(),
              GitHubPullRequestClient.FileDiff.builder("docs/generated/api.md")
                  .status("modified")
                  .additions(90)
                  .changes(90)
                  .patch("@@ -1 +1 @@\n+gen")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(
              new RepoSettings(
                  List.of("docs/generated/**"), List.of(), ".github/thrillhousebot.yml"));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertEquals(1, ctx.reviewableFiles().size());
      assertEquals("src/App.java", ctx.reviewableFiles().get(0).filename());
      assertTrue(
          ctx.diff().contains("(docs/generated/api.md skipped: matches ignored pattern"),
          ctx.diff());
      assertFalse(ctx.diff().contains("+gen"), ctx.diff());
    }

    /**
     * #481, #1580 — a declared glob that matches nothing in the PR is checked against the
     * repository tree at the PR head commit; only globs matching no file in the repository (and
     * uncompilable globs) are kept.
     */
    @Test
    void recordsOnlyDeclaredIgnoreGlobsThatMatchNothingInTheRepository() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build(),
              GitHubPullRequestClient.FileDiff.builder("docs/generated/api.md")
                  .status("modified")
                  .additions(90)
                  .changes(90)
                  .patch("@@ -1 +1 @@\n+gen")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(
              new RepoSettings(
                  List.of(
                      "docs/generated/**",
                      "website/src/content/docs/[0-9]*.[0-9]*.[0-9]*/**",
                      "paymnets/**",
                      "[unclosed"),
                  List.of(),
                  ".github/thrillhousebot.yml"));
      when(prClient.getTree(
              "auth", "application/vnd.github+json", "owner", "repo", "headsha1", "1"))
          .thenReturn(
              new GitHubPullRequestClient.TreeResponse(
                  "headsha1",
                  List.of(
                      new GitHubPullRequestClient.TreeEntry("src/App.java", "blob", 10),
                      new GitHubPullRequestClient.TreeEntry(
                          "website/src/content/docs/1.0.0/guide.md", "blob", 20)),
                  false));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertEquals(List.of("paymnets/**", "[unclosed"), ctx.unmatchedIgnoreGlobs());
      verify(prClient, times(1))
          .getTree("auth", "application/vnd.github+json", "owner", "repo", "headsha1", "1");
    }

    @Test
    void makesNoTreeCallWhenEveryDeclaredGlobMatchedInThePullRequest() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("docs/generated/api.md")
                  .status("modified")
                  .additions(90)
                  .changes(90)
                  .patch("@@ -1 +1 @@\n+gen")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(
              new RepoSettings(
                  List.of("docs/generated/**"), List.of(), ".github/thrillhousebot.yml"));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertEquals(List.of(), ctx.unmatchedIgnoreGlobs());
      verify(prClient, never()).getTree(any(), any(), any(), any(), any(), any());
    }

    @Test
    void omitsUnmatchedGlobsWhenLeftoverGlobMatchesInRepositoryTree() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(
              new RepoSettings(
                  List.of("website/src/content/docs/[0-9]*.[0-9]*.[0-9]*/**"),
                  List.of(),
                  ".github/thrillhousebot.yml"));
      when(prClient.getTree(
              "auth", "application/vnd.github+json", "owner", "repo", "headsha1", "1"))
          .thenReturn(
              new GitHubPullRequestClient.TreeResponse(
                  "headsha1",
                  List.of(
                      new GitHubPullRequestClient.TreeEntry(
                          "website/src/content/docs/1.2.3/page.md", "blob", 20)),
                  false));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertEquals(List.of(), ctx.unmatchedIgnoreGlobs());
    }

    @Test
    void omitsUnmatchedGlobsWhenRepositoryTreeCannotBeReadOrIsTruncated() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(
              new RepoSettings(List.of("paymnets/**"), List.of(), ".github/thrillhousebot.yml"));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      // Tree read throws
      doThrow(new RuntimeException("502"))
          .when(prClient)
          .getTree(any(), any(), any(), any(), any(), any());
      assertEquals(List.of(), loader.load("auth", request(), session).unmatchedIgnoreGlobs());

      // Tree read returns null
      doReturn(null).when(prClient).getTree(any(), any(), any(), any(), any(), any());
      assertEquals(List.of(), loader.load("auth", request(), session).unmatchedIgnoreGlobs());

      // Tree listing is truncated
      doReturn(
              new GitHubPullRequestClient.TreeResponse(
                  "headsha1",
                  List.of(new GitHubPullRequestClient.TreeEntry("src/App.java", "blob", 10)),
                  true))
          .when(prClient)
          .getTree(any(), any(), any(), any(), any(), any());
      assertEquals(List.of(), loader.load("auth", request(), session).unmatchedIgnoreGlobs());
    }

    /** #1660: a leftover glob that does not compile needs no tree to be reported. */
    @Test
    void reportsAnUncompilableLeftoverGlobWithoutReadingTheTree() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(
              new RepoSettings(
                  List.of("src/**", "[unclosed"), List.of(), ".github/thrillhousebot.yml"));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      assertEquals(
          List.of("[unclosed"), loader.load("auth", request(), session).unmatchedIgnoreGlobs());
      verify(prClient, never()).getTree(any(), any(), any(), any(), any(), any());
    }

    /**
     * #1660: an uncompilable glob is still reported when the tree a compilable leftover needs
     * cannot be read or is truncated; only the compilable one is left out.
     */
    @Test
    void reportsAnUncompilableGlobWhenTheTreeIsUnreadableOrTruncated() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(
              new RepoSettings(
                  List.of("paymnets/**", "[unclosed"), List.of(), ".github/thrillhousebot.yml"));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      doThrow(new RuntimeException("502"))
          .when(prClient)
          .getTree(any(), any(), any(), any(), any(), any());
      assertEquals(
          List.of("[unclosed"), loader.load("auth", request(), session).unmatchedIgnoreGlobs());

      doReturn(null).when(prClient).getTree(any(), any(), any(), any(), any(), any());
      assertEquals(
          List.of("[unclosed"), loader.load("auth", request(), session).unmatchedIgnoreGlobs());

      doReturn(
              new GitHubPullRequestClient.TreeResponse(
                  "headsha1",
                  List.of(new GitHubPullRequestClient.TreeEntry("src/App.java", "blob", 10)),
                  true))
          .when(prClient)
          .getTree(any(), any(), any(), any(), any(), any());
      assertEquals(
          List.of("[unclosed"), loader.load("auth", request(), session).unmatchedIgnoreGlobs());
    }

    /**
     * #1659: a review that checks a leftover ignore glob against the tree and then resolves cited
     * paths lists the tree once, and the evidence round reads the same listing.
     */
    @Test
    void listsTheTreeOnceForTheIgnoreGlobsAndTheCitedPaths() {
      givenLeftoverGlobReview();
      when(prClient.getTree(
              "auth", "application/vnd.github+json", "owner", "repo", "headsha1", "1"))
          .thenReturn(
              new GitHubPullRequestClient.TreeResponse(
                  "headsha1",
                  List.of(new GitHubPullRequestClient.TreeEntry("src/App.java", "blob", 10)),
                  false));

      var ctx = loadThroughACopy();
      var paths = citedPaths(ctx, "headsha1");

      assertEquals(List.of("paymnets/**"), ctx.unmatchedIgnoreGlobs());
      assertEquals(Set.of("src/App.java"), paths.orElseThrow().paths());
      verify(prClient, times(1)).getTree(any(), any(), any(), any(), any(), any());
    }

    /**
     * #1659: a listing that failed or was truncated is not read again for the cited paths; the note
     * is left out and the evidence round sees the same unknown or truncated tree as before.
     */
    @Test
    void aFailedOrTruncatedListingIsReadOnceForBothUsers() {
      givenLeftoverGlobReview();
      doThrow(new RuntimeException("502"))
          .when(prClient)
          .getTree(any(), any(), any(), any(), any(), any());

      var failed = loadThroughACopy();

      assertEquals(List.of(), failed.unmatchedIgnoreGlobs());
      assertTrue(citedPaths(failed, "headsha1").isEmpty());
      verify(prClient, times(1)).getTree(any(), any(), any(), any(), any(), any());

      clearInvocations(prClient);
      doReturn(
              new GitHubPullRequestClient.TreeResponse(
                  "headsha1",
                  List.of(new GitHubPullRequestClient.TreeEntry("src/App.java", "blob", 10)),
                  true))
          .when(prClient)
          .getTree(any(), any(), any(), any(), any(), any());

      var truncated = loadThroughACopy();

      assertEquals(List.of(), truncated.unmatchedIgnoreGlobs());
      assertTrue(citedPaths(truncated, "headsha1").orElseThrow().truncated());
      verify(prClient, times(1)).getTree(any(), any(), any(), any(), any(), any());
    }

    /**
     * #1659: the evidence round reads the review's listing only at the revision it was taken at; at
     * another revision, or when no glob needed the tree, it lists the tree itself, once.
     */
    @Test
    void theEvidenceRoundListsItselfAtAnotherRevisionOrWhenNoGlobNeededTheTree() {
      givenLeftoverGlobReview();
      when(prClient.getTree(any(), any(), any(), any(), any(), any()))
          .thenReturn(new GitHubPullRequestClient.TreeResponse("x", List.of(), false));

      var ctx = loadThroughACopy();
      citedPaths(ctx, "othersha");

      verify(prClient).getTree(any(), any(), any(), any(), eq("headsha1"), any());
      verify(prClient).getTree(any(), any(), any(), any(), eq("othersha"), any());

      clearInvocations(prClient);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(new RepoSettings(List.of("src/**"), List.of(), ".github/thrillhousebot.yml"));

      var noLeftover = loadThroughACopy();
      verify(prClient, never()).getTree(any(), any(), any(), any(), any(), any());
      citedPaths(noLeftover, "headsha1");
      verify(prClient, times(1)).getTree(any(), any(), any(), any(), any(), any());
    }

    private void givenLeftoverGlobReview() {
      stubCommonLoadDeps(
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build()));
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(
              new RepoSettings(List.of("paymnets/**"), List.of(), ".github/thrillhousebot.yml"));
    }

    /** Loads the context and copies it as the orchestrator may; the copy keeps the listing. */
    private ReviewContextLoader.ReviewContext loadThroughACopy() {
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;
      return loader.load("auth", request(), session).withVerifiedWriters(VerifiedWriters.none());
    }

    private Optional<CitedLocationResolver.RepositoryPaths> citedPaths(
        ReviewContextLoader.ReviewContext ctx, String ref) {
      return ReviewEvidence.forReview(
              new CitedLocationResolver(prClient), "auth", "owner", "repo", ref, ctx, "")
          .citedLocations()
          .repositoryPaths();
    }

    @Test
    void recordsNoUnmatchedGlobsForARepositoryThatDeclaredNone() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(RepoSettings.EMPTY);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertEquals(List.of(), ctx.unmatchedIgnoreGlobs());
      verify(prClient, never()).getTree(any(), any(), any(), any(), any(), any());
    }

    /**
     * #108 meets #51: config-key resolution reads the post-ignore-filter file set, so a key
     * documented only in an ignored Markdown file is never resolved. The resolver takes the
     * reviewable list rather than the raw one precisely so it inherits every ignore rule.
     */
    @Test
    void configKeyResolutionSeesOnlyFilesThatSurvivedTheIgnoreFilter() {
      var ignoredDoc =
          GitHubPullRequestClient.FileDiff.builder("docs/generated/api.md")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n+`IGNORED_DOC_KEY`")
              .build();
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build(),
              ignoredDoc);
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(
              new RepoSettings(
                  List.of("docs/generated/**"), List.of(), ".github/thrillhousebot.yml"));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertFalse(
          ctx.reviewableFiles().contains(ignoredDoc),
          () -> "an ignored doc file must not reach config-key resolution: " + ctx.files());
      // #483: the same compiled ignore set reaches the resolver, so the candidate definition files
      // it walks (from the tree, not the diff) are filtered by the repository's own globs too.
      var globs = ArgumentCaptor.forClass(ReviewDiffFormatter.IgnoreGlobs.class);
      verify(configKeyContextResolver)
          .resolve(
              eq("auth"),
              eq("owner"),
              eq("repo"),
              eq("headsha1"),
              eq(ctx.reviewableFiles()),
              globs.capture());
      assertTrue(
          globs.getValue().matches("docs/generated/application.yml"),
          "the repository's own glob must reach candidate filtering");
      assertFalse(globs.getValue().matches("src/main/resources/application.properties"));
    }

    @Test
    void repoWithNoDeclaredPatternsKeepsEveryFileTheGlobalListAllows() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build(),
              GitHubPullRequestClient.FileDiff.builder("docs/generated/api.md")
                  .status("modified")
                  .additions(90)
                  .changes(90)
                  .patch("@@ -1 +1 @@\n+gen")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(RepoSettings.EMPTY);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertEquals(2, ctx.reviewableFiles().size());
      assertTrue(ctx.diff().contains("+gen"), ctx.diff());
    }

    @Test
    void aFailingRepoSettingsResolverFallsBackToTheGlobalListInsteadOfFailingTheReview() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("src/App.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenThrow(new IllegalStateException("boom"));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = assertDoesNotThrow(() -> loader.load("auth", request(), session));

      assertEquals(1, ctx.reviewableFiles().size());
      assertEquals("src/App.java", ctx.reviewableFiles().get(0).filename());
      assertTrue(ctx.pathInstructions().isEmpty());
    }

    /**
     * Path-scoped review rules (#33) come from the same settings read as the ignore globs, are
     * resolved once against the post-ignore-filter file list, and are carried on the context so no
     * later stage re-walks a glob.
     */
    @Test
    void resolvesPathScopedRulesOnceAgainstTheReviewableFiles() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("payments/Charge.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build(),
              GitHubPullRequestClient.FileDiff.builder("web/Landing.tsx")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+b")
                  .build(),
              GitHubPullRequestClient.FileDiff.builder("payments/generated/Api.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+c")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(
              new RepoSettings(
                  // The ignore glob wins first: a scope can never pull an ignored file back in.
                  List.of("**/generated/**"),
                  List.of(
                      new RepoSettings.PathInstructions("payments/**", "Money is in cents."),
                      new RepoSettings.PathInstructions("infra/**", "Untouched by this PR.")),
                  ".github/thrillhousebot.yml"));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertEquals(1, ctx.pathInstructions().scopes().size());
      var scope = ctx.pathInstructions().scopes().get(0);
      assertEquals("payments/**", scope.glob());
      assertEquals("Money is in cents.", scope.instructions());
      assertEquals(List.of("payments/Charge.java"), scope.files());
      assertEquals(".github/thrillhousebot.yml", ctx.pathInstructions().source());
      // One settings read for the ignore globs and the scopes alike.
      verify(repoSettingsResolver, times(1)).resolve("owner", "repo", "main", 99L);
    }

    @Test
    void repoWithNoDeclaredScopesCarriesNoPathScopedRules() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("payments/Charge.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build());
      stubCommonLoadDeps(files);
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
          .thenReturn(RepoSettings.EMPTY);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertTrue(ctx.pathInstructions().isEmpty());
    }

    /**
     * #115 — patch coverage rides the same single repo-settings read and the same post-ignore file
     * list, so an ignored file can never be reported as under-tested and no second settings fetch
     * is added.
     */
    @Test
    void patchCoverageIsResolvedFromTheOneSettingsReadAndReachesTheContext() {
      var ignored =
          GitHubPullRequestClient.FileDiff.builder("payments/generated/Api.java")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n+c")
              .build();
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("payments/Charge.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build(),
              ignored);
      stubCommonLoadDeps(files);
      var settings =
          new RepoSettings(
              List.of("**/generated/**"),
              List.of(),
              "coverage-report",
              "medium",
              ".github/thrillhousebot.yml",
              "");
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L)).thenReturn(settings);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;
      when(patchCoverageResolver.resolve(eq("auth"), any(), eq(settings), anyList()))
          .thenReturn(new PatchCoverageResolver.Resolution("### uncovered", ""));

      var ctx = loader.load("auth", request(), session);

      assertEquals("### uncovered", ctx.patchCoverage());
      assertEquals("", ctx.coverageArtifactRefusal(), "a report that was read discloses nothing");
      assertEquals(CheckFailOn.MEDIUM, ctx.repoCheckFailOn());
      assertEquals(
          CheckFailOn.MEDIUM, ctx.withVerifiedWriters(VerifiedWriters.none()).repoCheckFailOn());
      verify(patchCoverageResolver).resolve("auth", request(), settings, ctx.reviewableFiles());
      assertFalse(ctx.reviewableFiles().contains(ignored));
      verify(repoSettingsResolver, times(1)).resolve("owner", "repo", "main", 99L);
    }

    @Test
    void invalidRepoCheckFailOnFallsBackToDeploymentAndLogsOneLineSafeValue() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("payments/Charge.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build());
      stubCommonLoadDeps(files);
      var settings =
          new RepoSettings(
              List.of(), List.of(), "", "invalid\nvalue", ".github/thrillhousebot.yml", "");
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L)).thenReturn(settings);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;
      var ctx = loader.load("auth", request(), session);

      try (var log = CapturedLog.of(ReviewContextLoader.ReviewContext.class)) {
        assertNull(ctx.repoCheckFailOn());

        var warnings = log.at(Level.WARNING);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(
            warnings.getFirst().contains("Repository config .github/thrillhousebot.yml"),
            warnings.getFirst());
        assertTrue(
            warnings.getFirst().contains("invalid review.check-fail-on 'invalid value'"),
            warnings.getFirst());
        assertFalse(warnings.getFirst().contains("\n"), warnings.getFirst());
      }
    }

    /**
     * #813 — a coverage artifact the reader refused contributes no prompt section, and the reason
     * rides the context to the summary's review-scope note, so the maintainer who configured the
     * artifact learns it was not read instead of wondering why the coverage section went quiet.
     */
    @Test
    void aRefusedCoverageArtifactReachesTheContextForTheSummaryToDisclose() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("payments/Charge.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build());
      stubCommonLoadDeps(files);
      var settings =
          new RepoSettings(List.of(), List.of(), "coverage-report", ".github/thrillhousebot.yml");
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L)).thenReturn(settings);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;
      when(patchCoverageResolver.resolve(eq("auth"), any(), eq(settings), anyList()))
          .thenReturn(
              new PatchCoverageResolver.Resolution("", "it holds more than 512 `.xml` entries"));

      var ctx = loader.load("auth", request(), session);

      assertEquals("", ctx.patchCoverage(), "a refused artifact adds nothing to the prompt");
      assertEquals("it holds more than 512 `.xml` entries", ctx.coverageArtifactRefusal());
    }

    @Test
    void carriesConfiguredReviewLanguageFromRepoSettings() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("payments/Charge.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+a")
                  .build());
      stubCommonLoadDeps(files);
      var settings =
          new RepoSettings(List.of(), List.of(), "", null, ".github/thrillhousebot.yml", "pt-BR");
      when(repoSettingsResolver.resolve("owner", "repo", "main", 99L)).thenReturn(settings);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertEquals("pt-BR", ctx.reviewLanguage());
    }
  }

  @Nested
  class StaleHeadValidation {

    private ReviewOrchestrator.ReviewRequest request() {
      return request("expected-sha");
    }

    private ReviewOrchestrator.ReviewRequest request(String commitSha) {
      return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 42)
          .commitSha(commitSha)
          .prTitle("Title")
          .prDescription("")
          .baseSha("base-sha")
          .defaultBranch("main")
          .installationId(9L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .build();
    }

    private ReviewSession session() {
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 42, "Title", "expected-sha");
      session.id = 1L;
      return session;
    }

    @Test
    void currentHeadShaReturnsTheFreshHead() {
      when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("")
                  .head(new GitHubPullRequestClient.Ref("fresh-sha"))
                  .base(new GitHubPullRequestClient.Ref("base-sha"))
                  .build());

      assertEquals(Optional.of("fresh-sha"), loader.currentHeadSha("auth", request()));
    }

    @Test
    void currentHeadShaIsEmptyWhenTheReadFailsOrTheHeadIsMissing() {
      // Fail-open: a guard read that fails must not lose a finished review.
      when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenThrow(new RuntimeException("GitHub unavailable"))
          .thenReturn(null)
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("")
                  .head(null)
                  .base(new GitHubPullRequestClient.Ref("base-sha"))
                  .build())
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("")
                  .head(new GitHubPullRequestClient.Ref(""))
                  .base(new GitHubPullRequestClient.Ref("base-sha"))
                  .build());

      for (var ignored = 0; ignored < 4; ignored++) {
        assertTrue(loader.currentHeadSha("auth", request()).isEmpty());
      }
    }

    @Test
    void shouldRejectWhenHeadChangesAfterFilesAreFetched() {
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenReturn(List.of());
      when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("")
                  .head(new GitHubPullRequestClient.Ref("new-sha"))
                  .base(new GitHubPullRequestClient.Ref("base-sha"))
                  .build());

      var error =
          assertThrows(
              ReviewContextLoader.StaleReviewException.class,
              () -> loader.load("auth", request(), session()));

      assertTrue(error.getMessage().contains("expected expected-sha, current new-sha"));
    }

    @Test
    void onlyTwoKnownDifferentHeadsReadAsASupersede() {
      // #1412: a moved head is superseded; an unreadable head or a request with no sha is not.
      var moved = new ReviewContextLoader.StaleReviewException("old-sha", "new-sha");
      assertTrue(moved.headMoved());
      assertEquals("new-sha", moved.currentHead());
      assertFalse(new ReviewContextLoader.StaleReviewException("old-sha", null).headMoved());
      assertFalse(new ReviewContextLoader.StaleReviewException("old-sha", " ").headMoved());
      assertFalse(new ReviewContextLoader.StaleReviewException(null, "new-sha").headMoved());
      assertFalse(new ReviewContextLoader.StaleReviewException("", "new-sha").headMoved());
      assertFalse(new ReviewContextLoader.StaleReviewException("ABC", "abc").headMoved());
    }

    @Test
    void shouldRejectNullPullRequestHeadAndCurrentSha() {
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenReturn(List.of());
      when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenReturn(
              null,
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("")
                  .head(null)
                  .base(new GitHubPullRequestClient.Ref("base-sha"))
                  .build(),
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("")
                  .head(new GitHubPullRequestClient.Ref(null))
                  .base(new GitHubPullRequestClient.Ref("base-sha"))
                  .build());

      for (var ignored = 0; ignored < 3; ignored++) {
        var error =
            assertThrows(
                ReviewContextLoader.StaleReviewException.class,
                () -> loader.load("auth", request(), session()));
        assertTrue(error.getMessage().contains("current null"));
      }
    }

    @Test
    void shouldRejectNullRequestedSha() {
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenReturn(List.of());
      when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("")
                  .head(new GitHubPullRequestClient.Ref("current-sha"))
                  .base(new GitHubPullRequestClient.Ref("base-sha"))
                  .build());

      var error =
          assertThrows(
              ReviewContextLoader.StaleReviewException.class,
              () -> loader.load("auth", request(null), session()));

      assertTrue(error.getMessage().contains("expected null, current current-sha"));
    }

    @Test
    void shouldFailClosedWhenCurrentHeadCannotBeRead() {
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenReturn(List.of());
      when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenThrow(new RuntimeException("GitHub unavailable"));

      var reviewRequest = request();
      var reviewSession = session();
      var error =
          assertThrows(
              IllegalStateException.class, () -> loader.load("auth", reviewRequest, reviewSession));

      assertTrue(error.getMessage().contains("refusing to review potentially mixed revisions"));
    }
  }

  /** #806: a superseded run's verified findings join the round the replacement reports on. */
  @Nested
  class SupersededRunCarryover {

    private static final ReviewResponse.Finding CARRIED =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("src/Main.java")
            .line(10)
            .title("Carried finding")
            .description("d")
            .suggestionOld("guard(x)")
            .suggestionNew("guard(x, y)")
            .build();

    private static final String POSTED_ROUND_JSON =
        """
        {"findings":[{"risk":"low","file":"a.java","line":1,"title":"Posted finding",\
        "description":"d","suggestion_old":"a"}],"previous_findings_status":[]}""";

    private ReviewContextLoader realAnalyzerLoader() {
      return new ReviewContextLoader(
          prClient,
          reviewClient,
          new ReviewListing(
              reviewClient, mock(GitHubGraphQLClient.class), BotIdentity.from(List.of(BOT_LOGIN))),
          commentClient,
          instructionsResolver,
          repoSettingsResolver,
          projectStackResolver,
          diffFormatter,
          labeler,
          new FollowUpAnalyzer(TestMappers.strict()),
          new BugFixContextResolver(commentClient),
          configKeyContextResolver,
          patchCoverageResolver,
          sessionPersistence,
          BotIdentity.from(List.of(BOT_LOGIN)),
          activeModel,
          carryover,
          findingStates,
          KnownWriters.resolver());
    }

    private ReviewOrchestrator.ReviewRequest request() {
      return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 1)
          .commitSha("headsha1")
          .prTitle("Title")
          .prDescription("body")
          .baseSha("basesha1")
          .defaultBranch("main")
          .installationId(99L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .baseRef("main")
          .build();
    }

    private void stubLoad(List<String> priorJsons) {
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              List.of(
                  GitHubPullRequestClient.FileDiff.builder("src/Main.java")
                      .status("modified")
                      .additions(1)
                      .changes(1)
                      .patch("@@ -10 +10 @@\n+guard(x)")
                      .build()));
      when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("body")
                  .head(new GitHubPullRequestClient.Ref("headsha1"))
                  .base(new GitHubPullRequestClient.Ref("basesha1"))
                  .changedFiles(1)
                  .additions(1)
                  .build());
      when(prClient.compareCommits(
              any(), any(), eq("owner"), eq("repo"), eq("basesha1"), eq("headsha1")))
          .thenReturn(new GitHubPullRequestClient.CompareResponse(0, List.of()));
      when(sessionPersistence.findAllPriorAiResponseJsons(any(), eq(1), anyLong()))
          .thenReturn(priorJsons);
      when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
          .thenReturn(new InstructionsResolver.ResolvedInstructions("", ""));
      when(projectStackResolver.resolve(any(), any(), any(), anyLong())).thenReturn("");
    }

    private ReviewContextLoader.ReviewContext load() {
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;
      return realAnalyzerLoader().load("auth", request(), session);
    }

    @Test
    void carriedFindingsAreNeverPreviousFindingsOfAFirstReview() {
      stubLoad(List.of());
      carryover.stash(
          new SupersededFindingsCarryover.Supersession(
              request().scope(), "owner", "repo", 1, "oldsha1", "headsha1"),
          List.of(CARRIED),
          List.of(),
          SupersededFindingsCarryover.Carried.NONE);

      var ctx = load();

      assertFalse(ctx.hasContext());
      assertEquals(List.of(CARRIED), findingsOf(ctx.carried()));
      assertEquals("oldsha1", ctx.carried().verified().getFirst().head());
      assertTrue(ctx.previousFindingsList().isEmpty());
      assertTrue(ctx.priorAiResponseJsons().isEmpty());
      assertEquals("", ctx.previousFindings());
      // Not used up by the load: a run that ends before it posts leaves it to the next one.
      assertEquals(
          List.of(CARRIED),
          findingsOf(carryover.take(request().scope(), "owner", "repo", 1, "headsha1")));
    }

    @Test
    void storedRoundsThatCannotBeReadAreReportedAsUnreadable() {
      stubLoad(List.of("{not json", " "));

      var ctx = load();

      assertTrue(ctx.hasContext());
      assertTrue(ctx.priorRoundsUnreadable());
      assertTrue(ctx.previousFindingsList().isEmpty());
    }

    @Test
    void aRoundHeldForTheUnreadableOneBehindItEndsTheHold() {
      stubLoad(List.of("{\"findings\":[],\"held_for_unreadable_round\":true}", "{not json"));

      try (var log = CapturedLog.of(ReviewContextLoader.class)) {
        assertFalse(load().priorRoundsUnreadable());
        assertEquals(List.of(), log.at(Level.WARNING));
      }
    }

    @Test
    void aReadableRoundThatWasNotHeldLeavesTheUnreadableOneBehindItUnconfirmed() {
      stubLoad(List.of("{\"findings\":[]}", "{not json"));

      assertTrue(load().priorRoundsUnreadable());
    }

    @Test
    void anUnreadableNewestRoundIsReportedEvenWhenAnOlderOneWasRead() {
      stubLoad(List.of("{not json", "{\"findings\":[]}"));

      try (var log = CapturedLog.of(ReviewContextLoader.class)) {
        assertTrue(load().priorRoundsUnreadable());

        var warnings = log.at(Level.WARNING);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("will not approve"), warnings.getFirst());
        assertTrue(warnings.getFirst().contains("owner/repo #1"), warnings.getFirst());
      }
    }

    @Test
    void aFirstReviewHasNoUnreadableRounds() {
      stubLoad(List.of());

      assertFalse(load().priorRoundsUnreadable());
    }

    @Test
    void carriedFindingsLeaveThePostedRoundAsItWas() {
      stubLoad(List.of(POSTED_ROUND_JSON));
      carryover.stash(
          new SupersededFindingsCarryover.Supersession(
              request().scope(), "owner", "repo", 1, "oldsha1", "headsha1"),
          List.of(CARRIED),
          List.of(),
          SupersededFindingsCarryover.Carried.NONE);

      var ctx = load();

      assertEquals(1, ctx.previousFindingsList().size());
      assertEquals("Posted finding", ctx.previousFindingsList().get(0).title());
      assertTrue(ctx.previousFindings().contains(listed(1, "LOW", "a.java", 1, "Posted finding")));
      assertFalse(ctx.previousFindings().contains("Carried finding"), ctx.previousFindings());
      assertFalse(ctx.previousAiResponseJson().contains("Carried finding"));
    }

    @Test
    void aReviewOfAnotherHeadThanTheSupersedingOneStillCarriesThem() {
      // The run queued for someothersha never started; this is the next review of the pull request.
      stubLoad(List.of());
      carryover.stash(
          new SupersededFindingsCarryover.Supersession(
              request().scope(), "owner", "repo", 1, "oldsha1", "someothersha"),
          List.of(CARRIED),
          List.of(),
          SupersededFindingsCarryover.Carried.NONE);

      var ctx = load();

      assertFalse(ctx.hasContext());
      assertEquals(List.of(CARRIED), findingsOf(ctx.carried()));
      assertEquals("", ctx.previousFindings());
    }

    // --- #932: whether the round this review reports on reviewed this very head ---

    @Test
    void aFollowUpOnTheHeadItsPreviousRoundReviewedIsMarkedUnchanged() {
      stubLoad(List.of(POSTED_ROUND_JSON));
      when(sessionPersistence.findAllPriorCommitShas(any(), eq(1), anyLong()))
          .thenReturn(List.of("HEADSHA1"));

      assertTrue(load().previousRoundHeadUnchanged(), "SHAs compare case-insensitively");
    }

    @Test
    void aFollowUpOnANewHeadIsNotMarkedUnchanged() {
      stubLoad(List.of(POSTED_ROUND_JSON));
      when(sessionPersistence.findAllPriorCommitShas(any(), eq(1), anyLong()))
          .thenReturn(List.of("oldsha1"));

      assertFalse(load().previousRoundHeadUnchanged());
    }

    @Test
    void theHeadComparedIsTheOneOfTheRoundThatRaisedTheFindings() {
      // The newest round found nothing on this head; the round it reports on reviewed an older one,
      // so its findings may well have left the diff since.
      stubLoad(List.of("{\"findings\":[],\"previous_findings_status\":[]}", POSTED_ROUND_JSON));
      when(sessionPersistence.findAllPriorCommitShas(any(), eq(1), anyLong()))
          .thenReturn(List.of("headsha1", "oldsha1"));

      assertFalse(load().previousRoundHeadUnchanged());
    }

    @Test
    void aHistoryThatCannotBeAlignedGivesNoPreviousHead() {
      assertEquals("b", ReviewContextLoader.previousRoundHeadSha(List.of("a", "b"), 2, 1));
      assertNull(ReviewContextLoader.previousRoundHeadSha(List.of("a"), 2, 0));
      assertNull(ReviewContextLoader.previousRoundHeadSha(List.of(), 0, 0));
    }

    @Test
    void anUnknownHeadIsNeverUnchanged() {
      assertTrue(ReviewContextLoader.headUnchanged("abc", "ABC"));
      assertFalse(ReviewContextLoader.headUnchanged(null, "abc"));
      assertFalse(ReviewContextLoader.headUnchanged("abc", null));
      assertFalse(ReviewContextLoader.headUnchanged("", ""));
      assertFalse(ReviewContextLoader.headUnchanged("abc", "abd"));
    }

    // --- #1319: an older round's open finding on a file changed since is numbered for a status ---

    private static final String OLDER_ROUND_JSON =
        """
        {"findings":[{"risk":"high","file":"src/Main.java","line":10,\
        "title":"Older finding","description":"d","suggestion_old":""},\
        {"risk":"high","file":"b.java","line":3,\
        "title":"Unchanged finding","description":"d","suggestion_old":""}],\
        "previous_findings_status":[]}""";

    /** The bot's thread for the older round's finding at {@code id}. */
    private static GitHubReviewClient.PullRequestComment olderThread(
        long commentId, int id, String file, int line, String title) {
      return GitHubReviewClient.PullRequestComment.builder(commentId)
          .path(file)
          .body("**" + title + "**\n\n" + SuggestionFormatter.findingMarker(id, file, line, title))
          .user(new GitHubReviewClient.ReviewResponse.User(BOT_LOGIN))
          .build();
    }

    @Test
    void anOlderRoundsFindingOnAChangedFileIsNumberedAfterTheEffectiveRoundsOwn() {
      stubLoad(List.of(POSTED_ROUND_JSON, OLDER_ROUND_JSON));
      when(sessionPersistence.findAllPriorCommitShas(any(), eq(1), anyLong()))
          .thenReturn(List.of("midsha1", "oldsha1"));
      when(prClient.compareCommits(
              any(), any(), eq("owner"), eq("repo"), eq("oldsha1"), eq("headsha1")))
          .thenReturn(
              new GitHubPullRequestClient.CompareResponse(
                  1,
                  List.of(
                      GitHubPullRequestClient.FileDiff.builder("src/Main.java")
                          .status("modified")
                          .additions(1)
                          .changes(1)
                          .patch("@@ -10 +10 @@\n+guard(x)")
                          .build()),
                  "ahead"));
      when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              List.of(
                  olderThread(1L, 1, "src/Main.java", 10, "Older finding"),
                  olderThread(2L, 2, "b.java", 3, "Unchanged finding")));

      var context = load().previousFindings();

      assertTrue(context.contains(listed(1, "LOW", "a.java", 1, "Posted finding")), context);
      assertTrue(context.contains("Raised in earlier rounds and still open"), context);
      assertTrue(
          context.contains(listed(2, "HIGH", "src/Main.java", 10, "Older finding")), context);
      // Its file is unchanged since the round that raised it: still open without asking, so it
      // stays in the unnumbered list, which no longer carries the numbered one.
      var stillOpen =
          context.substring(
              context.indexOf("Still open from earlier rounds"),
              context.indexOf("Raised in earlier rounds"));
      assertTrue(stillOpen.contains("b.java:3 — Unchanged finding"), context);
      assertFalse(stillOpen.contains("Older finding"), context);
    }

    /**
     * #1701: the #1647 description finding, raised two rounds back on {@code pom.xml}, which is
     * unchanged since, is numbered after the effective round's finding once the request's
     * description no longer holds the date it quotes, and listed nowhere else, answered on its
     * thread or not.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOlderDescriptionFindingWhoseQuoteTheDescriptionDroppedIsNumbered(boolean replied)
        throws Exception {
      var olderRound =
          TestMappers.strict()
              .writeValueAsString(
                  ReviewResponse.builder().findings(List.of(Pr1647Fixture.FINDING)).build());
      stubLoad(List.of(POSTED_ROUND_JSON, olderRound));
      when(sessionPersistence.findAllPriorCommitShas(any(), eq(1), anyLong()))
          .thenReturn(List.of("midsha1", "oldsha1"));
      when(prClient.compareCommits(
              any(), any(), eq("owner"), eq("repo"), eq("oldsha1"), eq("headsha1")))
          .thenReturn(
              new GitHubPullRequestClient.CompareResponse(
                  1,
                  List.of(
                      GitHubPullRequestClient.FileDiff.builder("src/Main.java")
                          .status("modified")
                          .additions(1)
                          .changes(1)
                          .patch("@@ -10 +10 @@\n+guard(x)")
                          .build()),
                  "ahead"));
      var thread = new ArrayList<GitHubReviewClient.PullRequestComment>();
      thread.add(olderThread(1L, 1, "pom.xml", 20, Pr1647Fixture.TITLE));
      if (replied) {
        thread.add(
            GitHubReviewClient.PullRequestComment.builder(2L)
                .inReplyToId(1L)
                .path("pom.xml")
                .body(Pr1647Fixture.REPLY)
                .user(new GitHubReviewClient.ReviewResponse.User("maintainer"))
                .authorAssociation("OWNER")
                .build());
      }
      when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(thread);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var context =
          realAnalyzerLoader()
              .load(
                  "auth",
                  ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 1)
                      .commitSha("headsha1")
                      .prTitle(Pr1647Fixture.PR_TITLE)
                      .prDescription(Pr1647Fixture.body(Pr1647Fixture.FIXED))
                      .baseSha("basesha1")
                      .defaultBranch("main")
                      .installationId(99L)
                      .repositoryId(TestScopes.REPOSITORY_ID)
                      .baseRef("main")
                      .build(),
                  session)
              .previousFindings();

      assertTrue(context.contains("Raised in earlier rounds and still open"), context);
      assertTrue(context.contains(listed(2, "LOW", "pom.xml", 20, Pr1647Fixture.TITLE)), context);
      assertFalse(
          context.contains("- pom.xml:20 — " + Pr1647Fixture.TITLE),
          "neither still open unnumbered nor answered: " + context);
    }

    @Test
    void aReviewWithNothingStashedCarriesNothing() {
      stubLoad(List.of());

      var ctx = load();

      assertFalse(ctx.hasContext());
      assertSame(SupersededFindingsCarryover.Carried.NONE, ctx.carried());
    }
  }

  @Nested
  class FetchPrFiles {

    @Test
    void shouldPropagateExceptionSoTheReviewFailsInsteadOfApproving() {
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenThrow(new RuntimeException("GitHub API error"));

      assertThrows(RuntimeException.class, () -> loader.fetchPrFiles("auth", "owner", "repo", 42));
    }

    @Test
    void shouldPropagateNotAuthorizedRatherThanReturnEmpty() {
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(123)))
          .thenThrow(new NotAuthorizedException("Bad credentials"));

      assertThrows(
          NotAuthorizedException.class, () -> loader.fetchPrFiles("auth", "owner", "repo", 123));
    }

    @Test
    void shouldReturnFilesOnSuccess() {
      var expected =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("README.md")
                  .status("modified")
                  .additions(2)
                  .deletions(1)
                  .changes(3)
                  .patch("@@ patch")
                  .build());
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(expected);

      var result = loader.fetchPrFiles("auth", "owner", "repo", 1);

      assertEquals(expected, result);
      assertEquals(1, result.size());
    }
  }

  @Nested
  class FetchPriorReviews {

    @Test
    void shouldReturnNothingOnException() {
      when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenThrow(new RuntimeException("GitHub API error"));

      var result = loader.fetchPriorReviews("auth", "owner", "repo", 42);

      assertNotNull(result);
      assertTrue(result.isEmpty());
    }

    @Test
    void aFailedListingIsLoggedAtWarnNamingTheApprovalsItCouldNotCheck() {
      when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenThrow(new RuntimeException("GitHub API error"));

      try (var log = CapturedLog.of(ReviewContextLoader.class)) {
        assertTrue(loader.fetchPriorReviews("auth", "owner", "repo", 42).isEmpty());

        var warnings = log.at(Level.WARNING);
        assertEquals(1, warnings.size(), warnings.toString());
        var warning = warnings.getFirst();
        assertTrue(warning.contains("owner/repo #42"), warning);
        assertTrue(warning.contains("earlier approvals could not be checked"), warning);
        assertTrue(
            warning.contains("a resolved comment on the conversation may not close"), warning);
      }
    }

    @Test
    void aPullRequestWithNoReviewsIsNotLoggedAsAFailure() {
      when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(42)))
          .thenReturn(List.of());

      try (var log = CapturedLog.of(ReviewContextLoader.class)) {
        assertTrue(loader.fetchPriorReviews("auth", "owner", "repo", 42).orElseThrow().isEmpty());

        assertTrue(log.at(Level.WARNING).isEmpty(), log.at(Level.WARNING).toString());
      }
    }

    @Test
    void shouldReturnNothingOnNotFound() {
      when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(99)))
          .thenThrow(new NotFoundException("Not found"));

      var result = loader.fetchPriorReviews("auth", "owner", "repo", 99);

      assertNotNull(result);
      assertTrue(result.isEmpty());
    }

    @Test
    void shouldReturnReviewsOnSuccess() {
      var expected =
          List.of(
              GitHubReviewClient.ReviewResponse.builder(1L)
                  .body("Looks good")
                  .state("APPROVED")
                  .commitId("abc123")
                  .user(new GitHubReviewClient.ReviewResponse.User("some-user"))
                  .build());
      when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(10)))
          .thenReturn(expected);

      var result = loader.fetchPriorReviews("auth", "owner", "repo", 10).orElseThrow();

      assertEquals(1, result.size());
      assertEquals("Looks good", result.get(0).body());
    }
  }

  @Nested
  class ResolveMissingPrDetails {

    private ReviewOrchestrator.ReviewRequest manualRequest(String sha) {
      return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 7)
          .commitSha(sha)
          .prTitle("(manual review)")
          .prDescription("")
          .defaultBranch("main")
          .installationId(123L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .manualTrigger(true)
          .build();
    }

    @Test
    void shouldFetchPrDetailsWhenShaIsBlank() {
      when(prClient.getPullRequest(anyString(), anyString(), eq("owner"), eq("repo"), eq(7)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("add new API")
                  .body("Adds a new API endpoint")
                  .head(new GitHubPullRequestClient.Ref("headsha1234"))
                  .base(new GitHubPullRequestClient.Ref("basesha5678"))
                  .build());

      var resolved = loader.resolveMissingPrDetails("Bearer tok", manualRequest(""));

      assertEquals("headsha1234", resolved.commitSha());
      assertEquals("basesha5678", resolved.baseSha());
      assertEquals("add new API", resolved.prTitle());
      assertEquals("Adds a new API endpoint", resolved.prDescription());
      assertTrue(resolved.isManualTrigger());
    }

    @Test
    void shouldNotFetchWhenShaIsPresent() {
      var req = manualRequest("abcdefgh");

      var resolved = loader.resolveMissingPrDetails("Bearer tok", req);

      assertSame(req, resolved);
      verifyNoInteractions(prClient);
    }

    /** A review a limit held back, as {@link DeferredReviews} hands it out. */
    private ReviewOrchestrator.ReviewRequest heldRequest(String sha) {
      return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 7)
          .commitSha(sha)
          .prTitle("old title")
          .defaultBranch("main")
          .installationId(123L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .build();
    }

    @Test
    void aReviewThatCarriesNoDescriptionReadsItAndKeepsTheHeadItNames() {
      when(prClient.getPullRequest(anyString(), anyString(), eq("owner"), eq("repo"), eq(7)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("new title")
                  .body("Adds a new API endpoint")
                  .head(new GitHubPullRequestClient.Ref("movedhead99"))
                  .base(new GitHubPullRequestClient.Ref("basesha5678", "release"))
                  .build());

      var resolved = loader.resolveMissingPrDetails("Bearer tok", heldRequest("heldhead11"));

      // Still the review of the commit the limit held back; the head guards see that it moved.
      assertEquals("heldhead11", resolved.commitSha());
      assertEquals("new title", resolved.prTitle());
      assertEquals("Adds a new API endpoint", resolved.prDescription());
      assertEquals("basesha5678", resolved.baseSha());
      assertEquals("release", resolved.baseRef());
      assertEquals("main", resolved.defaultBranch());
      assertFalse(resolved.isManualTrigger());
      // One read of the pull request, and nothing else, is what a held review costs here.
      verify(prClient, times(1))
          .getPullRequest(eq("Bearer tok"), anyString(), eq("owner"), eq("repo"), eq(7));
      verifyNoMoreInteractions(prClient);
    }

    @Test
    void aReviewThatCarriesNoDescriptionAndNoHeadReadsBoth() {
      when(prClient.getPullRequest(anyString(), anyString(), eq("owner"), eq("repo"), eq(7)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("new title")
                  .body(null)
                  .head(new GitHubPullRequestClient.Ref("headsha1234"))
                  .base(new GitHubPullRequestClient.Ref("basesha5678"))
                  .build());

      var resolved = loader.resolveMissingPrDetails("Bearer tok", heldRequest(" "));

      assertEquals("headsha1234", resolved.commitSha());
      assertEquals("", resolved.prDescription());
    }

    @Test
    void shouldTolerateMissingRefsInPrDetails() {
      when(prClient.getPullRequest(anyString(), anyString(), eq("owner"), eq("repo"), eq(7)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title(null)
                  .body(null)
                  .head(null)
                  .base(null)
                  .build());

      var resolved = loader.resolveMissingPrDetails("Bearer tok", manualRequest(null));

      assertEquals("", resolved.commitSha());
      assertEquals("", resolved.baseSha());
      assertEquals("(manual review)", resolved.prTitle());
      assertEquals("", resolved.prDescription());
    }
  }

  @Nested
  class FetchPrTotals {

    @Test
    void returnsGitHubAuthoritativeTotalsFromThePullRequest() {
      when(prClient.getPullRequest(anyString(), anyString(), eq("owner"), eq("repo"), eq(46)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("add API")
                  .body("body")
                  .head(new GitHubPullRequestClient.Ref("headsha"))
                  .base(new GitHubPullRequestClient.Ref("basesha"))
                  .changedFiles(27)
                  .additions(975)
                  .deletions(196)
                  .build());

      var totals = loader.fetchPrTotals("Bearer tok", "owner", "repo", 46);

      assertNotNull(totals);
      assertEquals(27, totals.filesChanged());
      assertEquals(975, totals.additions());
      assertEquals(196, totals.deletions());
    }

    @Test
    void returnsNullWhenTheFetchThrowsSoTheSummaryFallsBackToDiffCounts() {
      when(prClient.getPullRequest(anyString(), anyString(), eq("owner"), eq("repo"), eq(46)))
          .thenThrow(new RuntimeException("PR fetch failed"));

      assertNull(loader.fetchPrTotals("Bearer tok", "owner", "repo", 46));
    }
  }

  @Nested
  class FetchPullRequestComments {

    @Test
    void aFailedReadIsHandedBackAsAReadThatFailed() {
      when(reviewClient.listPullRequestComments(
              anyString(), anyString(), anyString(), anyString(), anyInt()))
          .thenThrow(new RuntimeException("boom"));

      var read = loader.fetchPullRequestComments("auth", "owner", "repo", 1);

      assertEquals(InlineComments.UNREAD, read);
      assertFalse(read.complete(), "a failed read is never a pull request with no comments");
    }

    @Test
    void shouldReturnCommentsFromClient() {
      var comment =
          GitHubReviewClient.PullRequestComment.builder(1L)
              .path("f")
              .body("body")
              .user(new GitHubReviewClient.ReviewResponse.User("u"))
              .build();
      when(reviewClient.listPullRequestComments(
              anyString(), anyString(), anyString(), anyString(), anyInt()))
          .thenReturn(List.of(comment));

      assertEquals(
          new InlineComments(List.of(comment), true),
          loader.fetchPullRequestComments("auth", "owner", "repo", 1));
    }

    /** As many comments as the client walks at most may not be all of them. */
    @Test
    void aReadThatReachedTheClientsLimitIsNotComplete() {
      var comment =
          GitHubReviewClient.PullRequestComment.builder(1L)
              .path("f")
              .body("body")
              .user(new GitHubReviewClient.ReviewResponse.User("u"))
              .build();
      var atTheLimit = Collections.nCopies(ReviewContextLoader.MAX_INLINE_COMMENTS, comment);
      var below = Collections.nCopies(ReviewContextLoader.MAX_INLINE_COMMENTS - 1, comment);
      when(reviewClient.listPullRequestComments(
              anyString(), anyString(), anyString(), anyString(), anyInt()))
          .thenReturn(atTheLimit, below);

      assertEquals(
          new InlineComments(atTheLimit, false),
          loader.fetchPullRequestComments("auth", "owner", "repo", 1));
      assertEquals(
          new InlineComments(below, true),
          loader.fetchPullRequestComments("auth", "owner", "repo", 1));
    }
  }

  @Nested
  class BotSummaryCommentDetection {

    private GitHubCommentClient.IssueComment comment(String body, String login) {
      return IssueComments.of(
          body, login == null ? null : new GitHubReviewClient.ReviewResponse.User(login));
    }

    private void stubComments(GitHubCommentClient.IssueComment... comments) {
      when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
          .thenReturn(List.of(comments));
    }

    @Test
    void shouldDetectABotSummaryComment() {
      stubComments(
          comment("@thrillhousebot please review", "someuser"),
          comment(PrSummaryGenerator.SUMMARY_HEADING + "\n\nbody", "thrillhousebot[bot]"));

      assertTrue(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
    }

    @Test
    void shouldDetectASummaryByItsMarkerEvenWhenTheHeadingIsGone() {
      // #868: the marker is what later rounds find the comment by; it is enough on its own, so a
      // summary whose heading line was edited away is still recognized and edited, not duplicated.
      stubComments(comment(PrSummaryGenerator.SUMMARY_MARKER + "\n\nbody", "thrillhousebot[bot]"));

      assertTrue(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
    }

    @Test
    void shouldNotMatchTheMarkerMidLine() {
      stubComments(
          comment("see " + PrSummaryGenerator.SUMMARY_MARKER + " above", "thrillhousebot[bot]"));

      assertFalse(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
    }

    @Test
    void shouldTolerateLeadingWhitespaceBeforeTheHeading() {
      stubComments(
          comment("\n  " + PrSummaryGenerator.SUMMARY_HEADING + "\n", "thrillhousebot[bot]"));

      assertTrue(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
    }

    @Test
    void shouldDetectSummaryCommentWithTruncationBannerPrepended() {
      stubComments(
          comment(
              ReviewResult.truncationNotice(87) + PrSummaryGenerator.SUMMARY_HEADING + "\n\nbody",
              "thrillhousebot[bot]"));

      assertTrue(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
    }

    @Test
    void shouldIgnoreASummaryHeadingPostedBySomeoneElse() {
      stubComments(comment(PrSummaryGenerator.SUMMARY_HEADING + "\n\nspoof", "impersonator"));

      assertFalse(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
    }

    @Test
    void shouldIgnoreBotCommentsThatAreNotTheSummary() {
      stubComments(comment("I don't have enough context to answer that.", "thrillhousebot[bot]"));

      assertFalse(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
    }

    @Test
    void shouldReturnFalseForEmptyComments() {
      stubComments();

      assertFalse(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
    }

    @Test
    void shouldNotMatchTheHeadingMidComment() {
      stubComments(
          comment("As noted in the " + PrSummaryGenerator.SUMMARY_HEADING, "thrillhousebot[bot]"));

      assertFalse(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
    }

    @Test
    void shouldTolerateNullUserAndNullBody() {
      stubComments(
          comment("body without user", null),
          comment(null, "thrillhousebot[bot]"),
          comment(PrSummaryGenerator.SUMMARY_HEADING, "thrillhousebot[bot]"));

      assertTrue(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
    }

    @Test
    void shouldBeBestEffortWhenTheFetchThrows() {
      when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
          .thenThrow(new RuntimeException("boom"));

      assertFalse(loader.botSummaryCommentExists("auth", "owner", "repo", 1));
      assertTrue(loader.fetchIssueComments("auth", "owner", "repo", 1).isEmpty());
    }
  }

  /**
   * #548 — the conversation is where a thread-less finding is cleared, and the walk that reads it
   * is bounded. GitHub serves issue comments oldest first with no reverse order on this endpoint,
   * so a walk that stops at the ceiling keeps the oldest window and drops the newest — where a
   * freshly written directive lives. The ceiling has to be recognized, not assumed away.
   */
  @Nested
  class ConversationReadCeiling {

    private List<GitHubCommentClient.IssueComment> comments(int count) {
      var all = new ArrayList<GitHubCommentClient.IssueComment>(count);
      for (var i = 0; i < count; i++) {
        all.add(
            IssueComments.of(
                "comment " + i, new GitHubReviewClient.ReviewResponse.User("maintainer")));
      }
      return all;
    }

    @Test
    void shouldNameTheCeilingAsTheFullPagedWalk() {
      assertEquals(
          ReviewContextLoader.MAX_CONVERSATION_COMMENTS,
          GitHubCommentClient.COMMENTS_PER_PAGE * GitHubCommentClient.MAX_COMMENT_PAGES,
          "the walk the client actually performs must reach the documented ceiling");
    }

    @Test
    void shouldRecognizeAWalkThatStoppedAtTheCeiling() {
      assertTrue(
          ReviewContextLoader.conversationWalkCapped(
              comments(ReviewContextLoader.MAX_CONVERSATION_COMMENTS)),
          "a full window means the walk stopped at the bound, not at the end of the thread");
    }

    @Test
    void shouldNotFlagAConversationThatFitUnderTheCeiling() {
      assertFalse(
          ReviewContextLoader.conversationWalkCapped(
              comments(ReviewContextLoader.MAX_CONVERSATION_COMMENTS - 1)));
      assertFalse(ReviewContextLoader.conversationWalkCapped(List.of()));
    }

    @Test
    void shouldReturnEveryCommentTheWalkRead() {
      when(commentClient.listComments(anyString(), anyString(), anyString(), anyString(), anyInt()))
          .thenReturn(comments(ReviewContextLoader.MAX_CONVERSATION_COMMENTS));

      assertEquals(
          ReviewContextLoader.MAX_CONVERSATION_COMMENTS,
          loader.fetchConversationComments("auth", "owner", "repo", 1).size(),
          "disclosing the ceiling must not drop what was read");
    }
  }

  @Nested
  class ResolveProjectStack {

    @Test
    void shouldReturnEmptyWhenStackResolverThrows() {
      when(projectStackResolver.resolve(any(), any(), any(), anyLong()))
          .thenThrow(new RuntimeException("github down"));

      var stack =
          loader.resolveProjectStack(
              ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 1)
                  .commitSha("sha")
                  .prTitle("title")
                  .prDescription("")
                  .baseSha("base")
                  .defaultBranch("main")
                  .installationId(123L)
                  .repositoryId(TestScopes.REPOSITORY_ID)
                  .build());

      assertEquals("", stack);
    }
  }

  /**
   * #108 — config-key definitions are best-effort enrichment read at the PR head. The head SHA is
   * always present by the time this runs — {@code fetchPrTotalsForReview} rejects a null or stale
   * one first — so there is no default-branch fallback to pin (#483).
   */
  @Nested
  class ResolveConfigKeyContext {

    private static final ReviewOrchestrator.ReviewRequest REQUEST =
        ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 1)
            .commitSha("headsha")
            .prTitle("title")
            .prDescription("")
            .baseSha("base")
            .defaultBranch("main")
            .installationId(123L)
            .repositoryId(TestScopes.REPOSITORY_ID)
            .build();

    private static final ReviewDiffFormatter.IgnoreGlobs GLOBS =
        ReviewDiffFormatter.IgnoreGlobs.compile(List.of("config/"));

    @Test
    void shouldResolveAtThePrHeadShaWithTheReviewsIgnoreGlobs() {
      var files =
          List.of(
              GitHubPullRequestClient.FileDiff.builder("README.md")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("")
                  .build());
      when(configKeyContextResolver.resolve("auth", "owner", "repo", "headsha", files, GLOBS))
          .thenReturn("### definitions");

      assertEquals(
          "### definitions", loader.resolveConfigKeyContext("auth", REQUEST, files, GLOBS));
    }

    @Test
    void shouldReturnEmptyWhenTheResolverThrows() {
      when(configKeyContextResolver.resolve(any(), any(), any(), any(), any(), any()))
          .thenThrow(new RuntimeException("github down"));

      assertEquals("", loader.resolveConfigKeyContext("auth", REQUEST, List.of(), GLOBS));
    }
  }

  /**
   * #135 — one memoized {@link DiffLineResolver} per review; prior AI responses deserialized once
   * at load time.
   */
  @Nested
  class DedupeHotPathLoad {

    private static ReviewOrchestrator.ReviewRequest request() {
      return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 1)
          .commitSha("headsha1")
          .prTitle("Title")
          .prDescription("body")
          .baseSha("basesha1")
          .defaultBranch("main")
          .installationId(99L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .manualTrigger(true)
          .baseRef("main")
          .build();
    }

    private void stubLoad(List<GitHubPullRequestClient.FileDiff> files, List<String> priorJsons) {
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(files);
      when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("body")
                  .head(new GitHubPullRequestClient.Ref("headsha1"))
                  .base(new GitHubPullRequestClient.Ref("basesha1"))
                  .changedFiles(1)
                  .additions(1)
                  .build());
      when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(List.of());
      when(commentClient.listComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(List.of());
      when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(List.of());
      when(sessionPersistence.findAllPriorAiResponseJsons(any(), eq(1), anyLong()))
          .thenReturn(priorJsons);
      when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
          .thenReturn(new InstructionsResolver.ResolvedInstructions("", ""));
      when(labeler.fetchExistingLabels(any(), any(), any())).thenReturn(List.of());
      when(projectStackResolver.resolve(any(), any(), any(), anyLong())).thenReturn("");
    }

    @Test
    void lineResolverIsBuiltOnceAndSharedAcrossAccesses() {
      stubLoad(
          List.of(
              GitHubPullRequestClient.FileDiff.builder("a.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+x")
                  .build()),
          List.of());
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;
      DiffLineResolver.CONSTRUCTION_COUNT.set(0);

      var ctx = loader.load("auth", request(), session);
      assertEquals(0, DiffLineResolver.CONSTRUCTION_COUNT.get());

      var first = ctx.lineResolver();
      var second = ctx.lineResolver();

      assertSame(first, second);
      assertEquals(1, DiffLineResolver.CONSTRUCTION_COUNT.get());
    }

    /** #1321: presence reads a changed file at the review's head when the patch lacks an anchor. */
    @Test
    void lineResolverReadsAChangedFileAtTheReviewedHead() {
      stubLoad(
          List.of(
              GitHubPullRequestClient.FileDiff.builder("a.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+x")
                  .build()),
          List.of());
      var encoded =
          Base64.getEncoder().encodeToString("x\noutside();\n".getBytes(StandardCharsets.UTF_8));
      when(prClient.getFileContent(any(), any(), eq("owner"), eq("repo"), eq("a.java"), any()))
          .thenReturn(
              new GitHubPullRequestClient.FileContent("a.java", "a.java", encoded, "base64", 20));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertTrue(ctx.lineResolver().isFindingPresent("a.java", "outside();"));
      verify(prClient)
          .getFileContent(
              any(), any(), eq("owner"), eq("repo"), eq("a.java"), eq(request().commitSha()));
    }

    @Test
    void lineResolverIsNotBuiltWhenNeverAccessed() {
      stubLoad(
          List.of(
              GitHubPullRequestClient.FileDiff.builder("a.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+x")
                  .build()),
          List.of());
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;
      DiffLineResolver.CONSTRUCTION_COUNT.set(0);

      loader.load("auth", request(), session);

      assertEquals(0, DiffLineResolver.CONSTRUCTION_COUNT.get());
    }

    @Test
    void priorAiResponsesAreParsedOnceAtLoad() {
      var priorJson =
          """
          {"findings":[{"risk":"medium","confidence":"high","file":"a.java","line":1,\
          "title":"T","description":"d","suggestion_old":"o","suggestion_new":"n"}],\
          "previous_findings_status":[],"summary":null}
          """;
      var olderJson =
          """
          {"findings":[{"risk":"low","confidence":"high","file":"b.java","line":2,\
          "title":"U","description":"d","suggestion_old":"o","suggestion_new":"n"}],\
          "previous_findings_status":[],"summary":null}
          """;
      var parsed =
          List.of(
              ReviewResponse.builder()
                  .findings(
                      List.of(
                          ReviewResponse.Finding.builder()
                              .risk("medium")
                              .confidence("high")
                              .file("a.java")
                              .line(1)
                              .title("T")
                              .description("d")
                              .suggestionOld("o")
                              .suggestionNew("n")
                              .build()))
                  .build(),
              ReviewResponse.builder()
                  .findings(
                      List.of(
                          ReviewResponse.Finding.builder()
                              .risk("low")
                              .confidence("high")
                              .file("b.java")
                              .line(2)
                              .title("U")
                              .description("d")
                              .suggestionOld("o")
                              .suggestionNew("n")
                              .build()))
                  .build());
      when(followUpAnalyzer.parsePreviousResponses(List.of(priorJson, olderJson)))
          .thenReturn(parsed);
      when(followUpAnalyzer.buildPreviousFindingsContext(
              anyList(),
              anyBoolean(),
              any(),
              any(FollowUpAnalyzer.ReplyThreads.class),
              any(),
              any(),
              any()))
          .thenReturn("ctx");
      stubLoad(
          List.of(
              GitHubPullRequestClient.FileDiff.builder("a.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1 +1 @@\n+x")
                  .build()),
          List.of(priorJson, olderJson));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = loader.load("auth", request(), session);

      assertEquals(parsed, ctx.priorAiResponses());
      assertEquals(1, ctx.previousFindingsList().size());
      assertEquals("a.java", ctx.previousFindingsList().get(0).file());
      verify(followUpAnalyzer, times(1)).parsePreviousResponses(List.of(priorJson, olderJson));
      verify(followUpAnalyzer)
          .buildPreviousFindingsContext(
              eq(parsed.get(0).findings()),
              eq(true),
              any(),
              any(FollowUpAnalyzer.ReplyThreads.class),
              // U is numbered for a status, as no comparison says whether b.java changed, so the
              // rounds the answered list is read from leave it out (#1701).
              eq(List.of(parsed.get(1).withFindings(List.of()))),
              any(),
              any());
    }
  }

  /**
   * #455 — a follow-up round that finds nothing must not evict the finding raised before it. These
   * drive {@link ReviewContextLoader#load} with the real {@link FollowUpAnalyzer}, so the section
   * asserted on is the one the model is actually handed.
   */
  @Nested
  class PreviousFindingsAcrossAZeroFindingRound {

    private static final String CARRIED_FILE =
        "src/main/java/dev/thiagogonzaga/thrillhousebot/github/RepoSettingsResolver.java";
    private static final String OTHER_FILE =
        "src/main/java/dev/thiagogonzaga/thrillhousebot/github/RepoSettingsParser.java";
    private static final String CARRIED_TITLE =
        "Undecodable content causes fallback to alternate config name";
    private static final String OTHER_TITLE = "Unbounded YAML document size";
    private static final String CARRIED_ANCHOR = "var name = decode(content);";

    private static String findingJson(String file, int line, String title) {
      return "{\"risk\":\"medium\",\"file\":\""
          + file
          + "\",\"line\":"
          + line
          + ",\"title\":\""
          + title
          + "\",\"description\":\"The first existing config file must be selected.\","
          + "\"suggestion_old\":\""
          + CARRIED_ANCHOR
          + "\"}";
    }

    /** Round 1 of the PR #449 sequence: one MEDIUM finding, summary-only (no inline thread). */
    private static final String ROUND_ONE_JSON =
        "{\"findings\":["
            + findingJson(CARRIED_FILE, 166, CARRIED_TITLE)
            + "],\"previous_findings_status\":[],\"summary\":null}";

    private static final String ROUND_ONE_TWO_FINDINGS_JSON =
        "{\"findings\":["
            + findingJson(CARRIED_FILE, 166, CARRIED_TITLE)
            + ","
            + findingJson(OTHER_FILE, 42, OTHER_TITLE)
            + "],\"previous_findings_status\":[],\"summary\":null}";

    /** Round 2: no new issues, reporting round 1's finding still unresolved. */
    private static final String ROUND_TWO_JSON =
        "{\"findings\":[],\"previous_findings_status\":"
            + "[{\"id\":1,\"status\":\"unresolved\",\"note\":\"still there\"}],\"summary\":null}";

    private static ReviewOrchestrator.ReviewRequest request() {
      return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 1)
          .commitSha("headsha1")
          .prTitle("Title")
          .prDescription("body")
          .baseSha("basesha1")
          .defaultBranch("main")
          .installationId(99L)
          .repositoryId(TestScopes.REPOSITORY_ID)
          .manualTrigger(true)
          .baseRef("main")
          .build();
    }

    private ReviewContextLoader realAnalyzerLoader() {
      return realAnalyzerLoader(KnownWriters.resolver());
    }

    private ReviewContextLoader realAnalyzerLoader(VerifiedWritersResolver writersResolver) {
      return new ReviewContextLoader(
          prClient,
          reviewClient,
          new ReviewListing(
              reviewClient, mock(GitHubGraphQLClient.class), BotIdentity.from(List.of(BOT_LOGIN))),
          commentClient,
          instructionsResolver,
          repoSettingsResolver,
          projectStackResolver,
          diffFormatter,
          labeler,
          new FollowUpAnalyzer(TestMappers.strict()),
          new BugFixContextResolver(commentClient),
          configKeyContextResolver,
          patchCoverageResolver,
          sessionPersistence,
          BotIdentity.from(List.of(BOT_LOGIN)),
          activeModel,
          carryover,
          findingStates,
          writersResolver);
    }

    /** Round 2 posted the bot's own "1 previous finding(s) remain unresolved" body, as on #449. */
    private void stubRoundThree(List<String> priorJsons) {
      when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              List.of(
                  GitHubPullRequestClient.FileDiff.builder(CARRIED_FILE)
                      .status("modified")
                      .additions(1)
                      .changes(1)
                      .patch("@@ -166 +166 @@\n+" + CARRIED_ANCHOR)
                      .build()));
      when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              GitHubPullRequestClient.PullRequestDetails.builder()
                  .title("Title")
                  .body("body")
                  .head(new GitHubPullRequestClient.Ref("headsha1"))
                  .base(new GitHubPullRequestClient.Ref("basesha1"))
                  .changedFiles(1)
                  .additions(1)
                  .build());
      when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              List.of(
                  GitHubReviewClient.ReviewResponse.builder(1L)
                      .body(ReviewResult.unresolvedPreviousMessage(1))
                      .state("COMMENTED")
                      .commitId("abc")
                      .user(new GitHubReviewClient.ReviewResponse.User(BOT_LOGIN))
                      .build()));
      when(commentClient.listComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(List.of());
      when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(List.of());
      when(sessionPersistence.findAllPriorAiResponseJsons(any(), eq(1), anyLong()))
          .thenReturn(priorJsons);
      when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
          .thenReturn(new InstructionsResolver.ResolvedInstructions("", ""));
      when(labeler.fetchExistingLabels(any(), any(), any())).thenReturn(List.of());
      when(projectStackResolver.resolve(any(), any(), any(), anyLong())).thenReturn("");
    }

    private ReviewContextLoader.ReviewContext loadRoundThree(List<String> priorJsons) {
      stubRoundThree(priorJsons);
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;
      return realAnalyzerLoader().load("auth", request(), session);
    }

    /** The row of a finding on {@link #CARRIED_FILE} no stored round raised, at {@code head}. */
    private static Map<String, FindingLedger.Row> unrecordedRow(String head) {
      return openRow(head, "Only the row knows it");
    }

    /** The row the review session 11 opened for the finding {@code title}, at {@code head}. */
    private static Map<String, FindingLedger.Row> openRow(String head, String title) {
      var subject =
          new FindingLedger.Subject(CARRIED_FILE, 166, "critical", "high", title, CARRIED_ANCHOR);
      return Map.of(
          subject.key(),
          new FindingLedger.Row(
              subject.key(),
              subject,
              null,
              null,
              new FindingLedger.Status(FindingLedger.OPEN, head, head, 11L),
              FindingLedger.Thread.NONE));
    }

    /**
     * #1437: a round posted its finding and wrote its row, and its response was never stored. The
     * finding was in neither the count nor the re-check of any later round.
     */
    @Test
    void anOpenRowNoStoredRoundAccountsForIsListedAndHeld() {
      when(findingStates.load(any(), eq(1))).thenReturn(unrecordedRow("lost"));
      when(sessionPersistence.findAllPriorIds(any(), eq(1), anyLong()))
          .thenReturn(List.of(12L, 10L));

      var ctx = loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON));

      assertTrue(ctx.previousFindings().contains("Only the row knows it"), ctx.previousFindings());
      assertEquals(List.of(11L, 12L, 10L), ctx.priorRoundIds());
      assertEquals(3, ctx.priorAiResponses().size());
      assertTrue(ctx.priorAiResponseJsons().getFirst().contains("Only the row knows it"));
      assertEquals(
          List.of(ROUND_TWO_JSON, ROUND_ONE_JSON), ctx.priorAiResponseJsons().subList(1, 3));
      assertEquals(ROUND_ONE_JSON, ctx.previousAiResponseJson());
      assertFalse(ctx.priorRoundsUnreadable());
      assertEquals(1, ctx.previousFindingsList().size(), "and the effective round its numbers");
      assertTrue(heldTitles(ctx).contains("Only the row knows it"));
    }

    /**
     * #1897: a comment that clears a finding has to be written after the review that raised it
     * started, whether only a row knows the finding or the stored rounds hold an older copy of it.
     */
    @Test
    void aFindingAReviewThatWasNotStoredRaisedHasThatReviewsStart() {
      var started = Instant.parse("2026-01-02T00:00:00Z");
      when(sessionPersistence.findStartTime(11L)).thenReturn(started);
      when(sessionPersistence.findAllPriorIds(any(), eq(1), anyLong()))
          .thenReturn(List.of(12L, 10L));

      when(findingStates.load(any(), eq(1))).thenReturn(unrecordedRow("lost"));
      var unknown = loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON));
      var again = openRow("lost", CARRIED_TITLE);
      when(findingStates.load(any(), eq(1))).thenReturn(again);
      var held = loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON));

      assertEquals(started, unknown.priorRoundStarts().getFirst());
      assertEquals(Map.of(), unknown.raisedAgain());
      assertEquals(2, held.priorAiResponses().size());
      assertEquals(Map.of(again.keySet().iterator().next(), started), held.raisedAgain());
      assertEquals(Map.of(again.keySet().iterator().next(), "lost"), held.raisedHeads());
      assertEquals(again.keySet(), held.openBefore());
      assertEquals(Set.of(), held.declinedBefore());
    }

    /** #1915: review 11 was not stored and closed the finding, and review 12 closed it again. */
    @Test
    void aFindingAStoredRoundClosedAgainHasTheHeadItWasFirstClosedOn() {
      var open = openRow("raised", CARRIED_TITLE).values().iterator().next();
      var closed = open.withStatus(FindingLedger.RESOLVED, "closed", 11L);
      when(findingStates.load(any(), eq(1))).thenReturn(Map.of(closed.key(), closed));
      when(sessionPersistence.findAllPriorIds(any(), eq(1), anyLong())).thenReturn(List.of(12L));

      var ctx =
          loadRoundThree(
              List.of(
                  "{\"findings\":[],\"previous_findings_status\":[],\"closed_earlier_round\":["
                      + findingJson(CARRIED_FILE, 166, CARRIED_TITLE)
                      + "],\"summary\":null}"));

      assertEquals(Map.of(closed.key(), "closed"), ctx.firstClosedOn());
      assertEquals(Map.of(), ctx.raisedHeads());
    }

    /** #1916: a finding only a row knows is handed on in a round of its own, which has no end. */
    @Test
    void theRoundsEndsAreReadBesideTheirStarts() {
      var ended = Instant.parse("2026-01-02T00:05:00Z");
      when(sessionPersistence.findAllPriorEndTimes(any(), eq(1), anyLong()))
          .thenReturn(Arrays.asList(ended, null));
      when(findingStates.load(any(), eq(1))).thenReturn(unrecordedRow("lost"));

      var ctx = loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON));

      assertEquals(Arrays.asList(null, ended, null), ctx.priorRoundEnds());
    }

    @Test
    void anOpenRowOfAPullRequestWithNoStoredRoundIsListedAndHeld() {
      when(findingStates.load(any(), eq(1))).thenReturn(unrecordedRow("lost"));

      var ctx = loadRoundThree(List.of());

      assertTrue(ctx.hasContext());
      assertTrue(ctx.previousFindings().contains("Only the row knows it"), ctx.previousFindings());
      assertTrue(ctx.previousFindingsList().isEmpty());
      assertEquals(List.of("Only the row knows it"), heldTitles(ctx));
    }

    /**
     * #1437: a maintainer's reply closed the finding of a round whose response was lost. The review
     * reads that reply, closes the finding with it and tells the model that it was answered.
     */
    @Test
    void aRowAReplyClosedThatNoStoredRoundAccountsForIsReadWithItsReply() {
      var rows = unrecordedRow("lost");
      when(findingStates.load(any(), eq(1)))
          .thenReturn(
              Map.of(
                  rows.keySet().iterator().next(),
                  rows.values().iterator().next().unfinished(FindingLedger.RESOLVED)));
      stubRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON));
      when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              List.of(
                  GitHubReviewClient.PullRequestComment.builder(20L)
                      .path(CARRIED_FILE)
                      .body(
                          "**Only the row knows it**"
                              + SuggestionFormatter.findingMarker(
                                  1, CARRIED_FILE, 166, "Only the row knows it"))
                      .user(new GitHubReviewClient.ReviewResponse.User(BOT_LOGIN))
                      .build(),
                  GitHubReviewClient.PullRequestComment.builder(21L)
                      .inReplyToId(20L)
                      .path(CARRIED_FILE)
                      .body("@thrillhousebot resolved")
                      .user(new GitHubReviewClient.ReviewResponse.User("maintainer"))
                      .authorAssociation("OWNER")
                      .build()));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = realAnalyzerLoader().load("auth", request(), session);

      var told = ctx.previousFindings();
      assertTrue(
          told.indexOf("Only the row knows it") > told.indexOf("Answered in earlier rounds"), told);
      assertFalse(heldTitles(ctx).contains("Only the row knows it"));
      assertEquals(3, ctx.priorAiResponses().size());
    }

    /** #1437: a failed read is not "none": a finding only a row knows may be missing. */
    @Test
    void aReviewThatCannotReadTheRowsHoldsItsApprovalOnce() {
      when(findingStates.load(any(), eq(1)))
          .thenThrow(new IllegalStateException("db down"))
          .thenReturn(Map.of());

      var unread = loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON));
      assertEquals(2, unread.priorAiResponses().size());
      assertTrue(unread.priorRoundsUnreadable());

      assertFalse(
          loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON)).priorRoundsUnreadable(),
          "the next review reads them");
    }

    /** The one earlier round was lost: its review is on the pull request, so it is not a first. */
    @Test
    void aReviewWithNoStoredRoundThatCannotReadTheRowsHoldsItsApprovalToo() {
      when(findingStates.load(any(), eq(1))).thenThrow(new IllegalStateException("db down"));

      assertTrue(loadRoundThree(List.of()).priorRoundsUnreadable());
    }

    @Test
    void aFirstReviewThatCannotReadTheRowsHasNothingToHoldFor() {
      stubRoundThree(List.of());
      when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(List.of());
      when(findingStates.load(any(), eq(1))).thenThrow(new IllegalStateException("db down"));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      assertFalse(realAnalyzerLoader().load("auth", request(), session).priorRoundsUnreadable());
    }

    /** Nothing can place a finding with no file, so the review says one may be missing. */
    @Test
    void anOpenRowWithNoFileThatNoRoundAccountsForHoldsTheApproval() {
      var subject = new FindingLedger.Subject(null, 0, "high", "high", "No tests", null);
      when(findingStates.load(any(), eq(1)))
          .thenReturn(
              Map.of(
                  subject.key(),
                  new FindingLedger.Row(
                      subject.key(),
                      subject,
                      null,
                      null,
                      new FindingLedger.Status(FindingLedger.OPEN, "lost", "lost", 11L),
                      FindingLedger.Thread.NONE)));

      try (var log = CapturedLog.of(ReviewContextLoader.class)) {
        var ctx = loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON));

        assertTrue(ctx.priorRoundsUnreadable());
        assertEquals(2, ctx.priorAiResponses().size());
        var said = holdLines(log, Level.WARNING);
        assertEquals(1, said.size());
        assertTrue(said.getFirst().endsWith("finding key(s) " + subject.key()), said.getFirst());
        assertFalse(said.getFirst().contains("No tests"), "never the finding's text");
        assertEquals(0, accountsWarnings(log), "none of it is counted");

        // The review after one that was stored says why it holds too, and warns no more.
        when(sessionPersistence.findAllPriorIds(any(), eq(1), anyLong()))
            .thenReturn(List.of(12L, 10L));
        assertTrue(loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON)).openFindingsUnread());
        assertEquals(1, holdLines(log, Level.WARNING).size());
        assertEquals(1, holdLines(log, Level.INFO).size());
      }
    }

    private static List<String> holdLines(CapturedLog log, Level level) {
      return log.at(level).stream().filter(line -> line.contains("Holding the approval")).toList();
    }

    /** The lines of the step split out of the loader stay where operators filter on them. */
    @Test
    void theEarlierRoundsAreLoggedUnderTheLoadersCategory() {
      assertEquals(EarlierRounds.LOG_CATEGORY, ReviewContextLoader.class.getName());
    }

    /** The first round to count such a finding warns; the ones after it do not repeat it. */
    @Test
    void anUnrecordedFindingIsWarnedAboutOnce() {
      when(findingStates.load(any(), eq(1))).thenReturn(unrecordedRow("lost"));
      when(sessionPersistence.findAllPriorIds(any(), eq(1), anyLong()))
          .thenReturn(List.of(10L, 9L))
          .thenReturn(List.of(12L, 10L));

      try (var log = CapturedLog.of(ReviewContextLoader.class)) {
        loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON));
        assertEquals(1, accountsWarnings(log));
        loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON));
        assertEquals(1, accountsWarnings(log));
      }
    }

    private static long accountsWarnings(CapturedLog log) {
      return log.at(Level.WARNING).stream()
          .filter(line -> line.contains("no stored review round accounts for them"))
          .count();
    }

    /** What the approve backstop holds open over {@code ctx}. */
    private List<String> heldTitles(ReviewContextLoader.ReviewContext ctx) {
      return new FollowUpAnalyzer(TestMappers.strict())
              .heldPreviousFindings(
                  ctx,
                  List.of(),
                  BotIdentity.from(List.of(BOT_LOGIN)),
                  Map.of(),
                  () -> "",
                  (finding, round) -> false)
              .stream()
              .filter(FollowUpAnalyzer.HeldPrevious::holdsOpen)
              .map(held -> held.finding().title())
              .toList();
    }

    /** GitHub answers write for {@code keeper} and read for {@code sorter}, both org members. */
    private VerifiedWritersResolver resolverAskingGitHub(GHRepository repository) throws Exception {
      var clientProvider = mock(GitHubClientProvider.class);
      var gitHub = mock(GitHub.class);
      lenient().doReturn(gitHub).when(clientProvider).getInstallationClient(99L);
      lenient().doReturn(repository).when(gitHub).getRepository("owner/repo");
      lenient().doReturn(GHPermissionType.WRITE).when(repository).getPermission("keeper");
      lenient().doReturn(GHPermissionType.READ).when(repository).getPermission("sorter");
      return new VerifiedWritersResolver(clientProvider, BotIdentity.from(List.of(BOT_LOGIN)));
    }

    private static GitHubReviewClient.PullRequestComment threadComment(
        long id, Long inReplyTo, String body, String login, String association) {
      return GitHubReviewClient.PullRequestComment.builder(id)
          .inReplyToId(inReplyTo)
          .path(CARRIED_FILE)
          .body(body)
          .user(new GitHubReviewClient.ReviewResponse.User(login))
          .authorAssociation(association)
          .build();
    }

    @Test
    void theContextCarriesOnlyTheCommentAuthorsGitHubConfirmedHoldWriteAccess() throws Exception {
      var repository = mock(GHRepository.class);
      var writersResolver = resolverAskingGitHub(repository);
      stubRoundThree(List.of(ROUND_ONE_JSON));
      when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              List.of(
                  threadComment(100L, null, "**MEDIUM — " + CARRIED_TITLE + "**", BOT_LOGIN, null),
                  threadComment(101L, 100L, "By design, not changing it.", "sorter", "MEMBER"),
                  threadComment(102L, 100L, "Agreed with the above.", "keeper", "MEMBER"),
                  threadComment(103L, 100L, "Same here.", "keeper", "MEMBER")));
      when(commentClient.listComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              List.of(
                  IssueComments.of(
                      900L,
                      "looks fine",
                      new GitHubReviewClient.ReviewResponse.User("drive-by"),
                      "NONE")));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = realAnalyzerLoader(writersResolver).load("auth", request(), session);

      assertTrue(ctx.verifiedWriters().isWriter("keeper", "MEMBER"));
      assertFalse(
          ctx.verifiedWriters().isWriter("sorter", "MEMBER"),
          "an organization member with read access is not a maintainer of this repository");
      verify(repository, times(1)).getPermission("keeper");
      verify(repository, times(1)).getPermission("sorter");
      verify(repository, never()).getPermission("drive-by");
      assertTrue(
          ctx.previousFindings()
              .contains("- @sorter (no write access, context only): By design, not changing it."),
          "previous-findings section was: " + ctx.previousFindings());
      assertTrue(ctx.previousFindings().contains("- @keeper: Agreed with the above."));
    }

    @Test
    void aReviewWhosePermissionLookupFailsConfirmsNobody() throws Exception {
      var repository = mock(GHRepository.class);
      var writersResolver = resolverAskingGitHub(repository);
      doThrow(new IOException("502 from GitHub")).when(repository).getPermission("keeper");
      stubRoundThree(List.of(ROUND_ONE_JSON));
      when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
          .thenReturn(
              List.of(
                  threadComment(100L, null, "**MEDIUM — " + CARRIED_TITLE + "**", BOT_LOGIN, null),
                  threadComment(101L, 100L, "By design, not changing it.", "keeper", "OWNER")));
      var session =
          ReviewSession.create(
              TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
      session.id = 1L;

      var ctx = realAnalyzerLoader(writersResolver).load("auth", request(), session);

      assertSame(VerifiedWriters.none(), ctx.verifiedWriters());
      assertTrue(
          ctx.previousFindings()
              .contains("- @keeper (no write access, context only): By design, not changing it."),
          "previous-findings section was: " + ctx.previousFindings());
    }

    @Test
    void findingFromRoundOneSurvivesAZeroFindingRoundNumberedAndInTheIdSpace() {
      var ctx = loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_JSON));

      assertEquals(
          1,
          ctx.previousFindingsList().size(),
          "the zero-finding round evicted the still-open finding from the id space");
      assertEquals(CARRIED_TITLE, ctx.previousFindingsList().get(0).title());
      assertTrue(
          ctx.previousFindings().contains(listed(1, "MEDIUM", CARRIED_FILE, 166, CARRIED_TITLE)),
          "previous-findings section was: " + ctx.previousFindings());
      assertFalse(
          ctx.previousFindings().contains("remain unresolved"),
          "the bot's own review body was handed back to it as a previous finding");
    }

    /**
     * The #169 id-space pin: with nothing to carry, a zero-finding round leaves {@code previous}
     * empty — {@link VerdictBuilder} passes it to {@code recheckDeclines} as the id space, and a
     * pseudo-finding fabricated from a review body must never enter it.
     */
    @Test
    void zeroFindingRoundWithNothingToCarryLeavesTheIdSpaceEmptyAndTheSectionAbsent() {
      var ctx = loadRoundThree(List.of(ROUND_TWO_JSON));

      assertTrue(
          ctx.previousFindingsList().isEmpty(),
          "a review body must never be turned into a previous finding");
      assertEquals(
          "",
          ctx.previousFindings(),
          "an absent previous-findings section is what suppresses the prompt block entirely");
    }

    /**
     * The carry-forward pin: a real prior finding keeps the id its own round gave it — the id its
     * inline comment's marker carries and the one {@code previous_findings_status} references.
     */
    @Test
    void carriedFindingsKeepTheIdsTheirOwnRoundGaveThem() {
      var analyzer = new FollowUpAnalyzer(TestMappers.strict());

      var ctx = loadRoundThree(List.of(ROUND_TWO_JSON, ROUND_ONE_TWO_FINDINGS_JSON));
      var previous = ctx.previousFindingsList();

      assertEquals(
          Map.of(1, CARRIED_FILE, 2, OTHER_FILE), analyzer.previousFindingFilesById(previous));
      var unresolved =
          analyzer.unresolvedFindings(
              previous, List.of(new ReviewResponse.PreviousFindingStatus(2, "unresolved", "n")));
      assertEquals(1, unresolved.size());
      assertEquals(OTHER_FILE, unresolved.get(0).file(), "id 2 no longer names the same finding");
    }
  }

  private static List<ReviewResponse.Finding> findingsOf(
      SupersededFindingsCarryover.Carried carried) {
    return carried.verified().stream().map(SupersededFindingsCarryover.Verified::finding).toList();
  }

  /** #1540: a missing repository settings object falls back to empty settings. */
  @Test
  void nullRepoSettingsDefaultToEmptySettings() {
    var priorStart = Instant.parse("2026-01-01T00:00:00Z");
    var withStarts =
        ReviewContextLoader.ReviewContext.builder(List.of(), () -> new DiffLineResolver(Map.of()))
            .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
            .priorRoundStarts(List.of(priorStart))
            .build();
    assertEquals(RepoSettings.EMPTY, withStarts.repoSettings());
    assertNull(withStarts.repoCheckFailOn());
    assertTrue(withStarts.inlineCommentsComplete());

    var withoutCheckFailOn =
        ReviewContextLoader.ReviewContext.builder(List.of(), () -> new DiffLineResolver(Map.of()))
            .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
            .build();
    assertNull(withoutCheckFailOn.repoCheckFailOn());
    assertTrue(withoutCheckFailOn.inlineCommentsComplete());
  }
}
