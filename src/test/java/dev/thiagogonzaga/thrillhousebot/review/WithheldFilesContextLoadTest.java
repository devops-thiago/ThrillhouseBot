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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSessionPersistence;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ProjectStackResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

/**
 * #1959: what a review's loaded context holds of the files whose content is withheld from the
 * model, and what the loader reads and does not read for them.
 */
class WithheldFilesContextLoadTest {

  private static final String BOT_LOGIN = "thrillhousebot[bot]";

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

  private final CredentialFiles credentials = new CredentialFiles(1959);
  private ReviewContextLoader loader;

  /** What {@link #load} finds stored and posted of earlier rounds; none unless a test sets it. */
  private List<String> priorJsons = List.of();

  private List<GitHubReviewClient.ReviewResponse> priorReviews = List.of();

  @BeforeEach
  void setUp() {
    MockitoAnnotations.openMocks(this);
    // Budgeting off, so the loader renders the whole diff and the base comparison itself.
    when(activeModel.maxInputTokens()).thenReturn(0);
    lenient().when(followUpAnalyzer.parsePreviousResponses(any())).thenReturn(List.of());
    lenient()
        .when(patchCoverageResolver.resolve(any(), any(), any(), anyList()))
        .thenReturn(PatchCoverageResolver.Resolution.NONE);
    var states = mock(FindingStates.class);
    when(states.roundChanges(any(), any(), any(), any())).thenAnswer(call -> call.getArgument(3));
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
            CredentialFiles.formatter(),
            labeler,
            followUpAnalyzer,
            new BugFixContextResolver(commentClient),
            configKeyContextResolver,
            patchCoverageResolver,
            sessionPersistence,
            BotIdentity.from(List.of(BOT_LOGIN)),
            activeModel,
            new SupersededFindingsCarryover(),
            states,
            KnownWriters.resolver());
  }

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

  private static FileDiff app() {
    return CredentialFiles.added("src/App.java", "class App {\n  int port = 8080;\n}");
  }

  private ReviewContextLoader.ReviewContext load(List<FileDiff> files) {
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(1)))
        .thenReturn(files);
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(1)))
        .thenReturn(
            GitHubPullRequestClient.PullRequestDetails.builder()
                .title("Title")
                .body("body")
                .head(new GitHubPullRequestClient.Ref("headsha1"))
                .base(new GitHubPullRequestClient.Ref("basesha1"))
                .changedFiles(files.size())
                .build());
    when(prClient.compareCommits(
            any(), any(), eq("owner"), eq("repo"), eq("basesha1"), eq("headsha1")))
        .thenReturn(new GitHubPullRequestClient.CompareResponse(1, files));
    when(reviewClient.listReviews(any(), any(), eq("owner"), eq("repo"), eq(1)))
        .thenReturn(priorReviews);
    when(commentClient.listComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
        .thenReturn(List.of());
    when(sessionPersistence.findAllPriorAiResponseJsons(any(), eq(1), anyLong()))
        .thenReturn(priorJsons);
    lenient()
        .when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(new InstructionsResolver.ResolvedInstructions("", ""));
    when(labeler.fetchExistingLabels(any(), any(), any())).thenReturn(List.of());
    var session =
        ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 1, "Title", "headsha1");
    session.id = 1L;
    return loader.load("auth", request(), session);
  }

  @Test
  void nothingTheContextRendersOrListsHoldsTheContent() {
    var ctx = load(List.of(credentials.with(app())));

    assertTrue(ctx.diff().contains("int port = 8080;"), ctx.diff());
    assertTrue(ctx.diff().contains("### .env (added, +4 -0)\n" + WithheldFiles.SECTION_NOTE));
    credentials.assertNoneIn("the diff", ctx.diff());
    credentials.assertNoneIn("the base comparison", ctx.baseComparison());
    credentials.assertNoneIn("the changed files", ctx.files().toString());
    credentials.assertNoneIn("the reviewable files", ctx.reviewableFiles().toString());
    assertEquals(
        List.of(".env", ".npmrc", ".netrc", "deploy/id_rsa"),
        ctx.withheld().namesAmong(ctx.reviewableFiles()));
    assertFalse(ctx.onlyWithheldFiles());
  }

  @Test
  void theBotsOwnChecksStillGetTheFilesAsGitHubGaveThem() {
    var ctx = load(List.of(credentials.with(app())));

    assertEquals(5, ctx.scanFiles().size());
    assertEquals(
        credentials.added(CredentialFiles.ENV).patch(), ctx.scanFiles().getFirst().patch());
    assertTrue(ctx.scanFiles().getFirst().withheld());
    // The same list each time, so the scan of it is made once.
    assertSame(ctx.scanFiles(), ctx.scanFiles());
    var plain = load(List.of(app()));
    assertSame(plain.reviewableFiles(), plain.scanFiles());
  }

  @Test
  void aWithheldFileIsNotReadAtTheHeadCommit() {
    var ctx = load(List.of(credentials.with(app())));
    var encoded =
        Base64.getEncoder()
            .encodeToString(
                credentials.content(CredentialFiles.ENV).getBytes(StandardCharsets.UTF_8));
    when(prClient.getFileContent(any(), any(), any(), any(), any(), any()))
        .thenReturn(new GitHubPullRequestClient.FileContent(".env", ".env", encoded, "base64", 9));

    // An anchor that is not in the patch is looked for in the head file of any other file.
    assertFalse(ctx.lineResolver().isFindingPresent(".env", "API_TOKEN=anything"));

    verify(prClient, never()).getFileContent(any(), any(), any(), any(), eq(".env"), any());
    assertTrue(ctx.lineResolver().isTextWithheld(".env"));
  }

  @Test
  void theKeysOfAWithheldSettingsFileAreLookedUpByNameAndNoListedFileIsReadForThem() {
    var env =
        CredentialFiles.added(
            ".env", "THRILLHOUSEBOT_REVIEW_MAX_INPUT_TOKENS=" + credentials.values().getFirst());

    load(List.of(app(), env));

    ArgumentCaptor<List<FileDiff>> files = ArgumentCaptor.captor();
    ArgumentCaptor<Predicate<String>> globs = ArgumentCaptor.captor();
    verify(configKeyContextResolver)
        .resolve(any(), any(), any(), any(), files.capture(), globs.capture());
    var names = files.getValue().get(1);
    assertEquals("@@ -0,0 +1,1 @@\n+THRILLHOUSEBOT_REVIEW_MAX_INPUT_TOKENS", names.patch());
    assertEquals(
        List.of("THRILLHOUSEBOT_REVIEW_MAX_INPUT_TOKENS"),
        ConfigKeyContextResolver.extractTokens(files.getValue()));
    assertTrue(globs.getValue().test("deploy/.env"));
    assertTrue(globs.getValue().test("config/id_rsa"));
    assertTrue(globs.getValue().test("deploy/.ENV"), "in any case");
    assertFalse(globs.getValue().test("src/main/resources/application.properties"));
  }

  @Test
  void aRenamedWithheldFileIsNoPlaceToLookADefinitionUpIn() {
    load(List.of(app(), renamedOutOfTheList()));

    ArgumentCaptor<Predicate<String>> skipped = ArgumentCaptor.captor();
    verify(configKeyContextResolver).resolve(any(), any(), any(), any(), any(), skipped.capture());
    assertTrue(skipped.getValue().test("settings.conf"));
    assertTrue(skipped.getValue().test(".env"));
  }

  @Test
  void anInstructionsFileOrAManifestOnTheRepositorysListIsNotUsed() {
    when(repoSettingsResolver.resolve("owner", "repo", "main", 99L))
        .thenReturn(
            new RepoSettings(
                List.of(), List.of(), "", null, "x.yml", "", List.of("AGENTS.md", "pom.xml")));
    when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(new InstructionsResolver.ResolvedInstructions("Be strict.", "AGENTS.md"));
    when(projectStackResolver.resolve(any(), any(), any(), anyLong())).thenReturn("Maven: quarkus");

    var ctx = load(List.of(app()));

    assertFalse(ctx.instructions().isPresent());
    assertEquals("", ctx.projectStack());
  }

  @Test
  void aPullRequestOfOnlyWithheldFilesIsKnownAsOne() {
    var ctx = load(credentials.added());

    assertTrue(ctx.onlyWithheldFiles());
    assertEquals(4, ctx.withheld().originals().size());
    credentials.assertNoneIn("the diff", ctx.diff());
  }

  /** A {@code .env} the pull request renames to a name that is on no list, and edits. */
  private static FileDiff renamedOutOfTheList() {
    return FileDiff.builder("settings.conf")
        .status("renamed")
        .previousFilename(".env")
        .additions(1)
        .changes(1)
        .patch("@@ -1,2 +1,3 @@\n KEEP=1\n OTHER=2\n+API_TOKEN=first-value")
        .build();
  }

  @Test
  void theNewNameOfARenamedWithheldFileIsNotReadAtTheHeadEither() {
    var ctx = load(List.of(app(), renamedOutOfTheList()));
    when(prClient.getFileContent(any(), any(), any(), any(), any(), any()))
        .thenReturn(
            new GitHubPullRequestClient.FileContent(
                "settings.conf", "settings.conf", "QVBJX1RPS0VOPWZpcnN0LXZhbHVl", "base64", 9));

    assertTrue(ctx.files().get(1).withheld());
    ctx.lineResolver().isFindingPresent("settings.conf", "SOMETHING=else");

    verify(prClient, never())
        .getFileContent(any(), any(), any(), any(), eq("settings.conf"), any());
  }

  @Test
  void aReadOfTheRepositorysSettingsThatFailsOutrightGoesOnWithTheListKept() {
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenThrow(new IllegalStateException("resolver down"));
    when(repoSettingsResolver.afterFailedRead("owner", "repo", 99L))
        .thenReturn(RepoSettings.EMPTY.withWithheldFiles(List.of("src/**"), false));

    var ctx = load(List.of(app()));

    assertTrue(ctx.files().getFirst().withheld());
    assertFalse(ctx.repoSettings().withheldFilesUnread());
  }

  @Test
  void aReadThatFailsWithNoListKeptIsCarriedToTheReview() {
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenThrow(new IllegalStateException("resolver down"));
    when(repoSettingsResolver.afterFailedRead("owner", "repo", 99L))
        .thenThrow(new IllegalStateException("still down"));

    var ctx = load(List.of(app()));

    assertFalse(ctx.files().getFirst().withheld());
    assertTrue(ctx.repoSettings().withheldFilesUnread());
  }

  @Test
  void whatEarlierRoundsStoredIsListedForTheModelWithTheWithheldFilesKnown() {
    priorJsons = List.of("{\"findings\":[]}");
    priorReviews =
        List.of(
            GitHubReviewClient.ReviewResponse.builder(5)
                .body("Finding on .env: the line API_TOKEN=first-value writes out a token.")
                .state("COMMENTED")
                .commitId("old")
                .user(new GitHubReviewClient.ReviewResponse.User(BOT_LOGIN))
                .build());
    when(followUpAnalyzer.parsePreviousResponses(priorJsons))
        .thenReturn(List.of(ReviewResponse.builder().build()));
    when(commentClient.listComments(any(), any(), eq("owner"), eq("repo"), eq(1)))
        .thenReturn(List.of());

    load(List.of(app(), renamedOutOfTheList()));

    ArgumentCaptor<List<GitHubReviewClient.ReviewResponse>> bodies = ArgumentCaptor.captor();
    var threads = ArgumentCaptor.forClass(FollowUpAnalyzer.ReplyThreads.class);
    verify(followUpAnalyzer)
        .buildPreviousFindingsContext(
            anyList(), anyBoolean(), bodies.capture(), threads.capture(), any(), any(), any());
    assertTrue(threads.getValue().withheld().test(".env"));
    assertTrue(threads.getValue().withheld().test("settings.conf"), "its new name too");
    assertFalse(threads.getValue().withheld().test("src/App.java"));
    // A review body names no file for each of its lines, so none is offered beside such a file.
    assertTrue(bodies.getValue().isEmpty());
  }

  @Test
  void aReviewBodyIsStillOfferedWhenNoChangedFileIsWithheld() {
    priorJsons = List.of("{\"findings\":[]}");
    priorReviews =
        List.of(
            GitHubReviewClient.ReviewResponse.builder(5)
                .body("A finding.")
                .state("COMMENTED")
                .commitId("old")
                .user(new GitHubReviewClient.ReviewResponse.User(BOT_LOGIN))
                .build());
    when(followUpAnalyzer.parsePreviousResponses(priorJsons))
        .thenReturn(List.of(ReviewResponse.builder().build()));

    load(List.of(app()));

    ArgumentCaptor<List<GitHubReviewClient.ReviewResponse>> bodies = ArgumentCaptor.captor();
    verify(followUpAnalyzer)
        .buildPreviousFindingsContext(
            anyList(),
            anyBoolean(),
            bodies.capture(),
            any(FollowUpAnalyzer.ReplyThreads.class),
            any(),
            any(),
            any());
    assertEquals(1, bodies.getValue().size());
  }
}
