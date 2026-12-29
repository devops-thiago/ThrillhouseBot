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
package dev.thiagogonzaga.thrillhousebot.webhook;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGraphQLException;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.github.ReviewThreadService;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.BrandChrome;
import dev.thiagogonzaga.thrillhousebot.review.ChangelogEntryGenerator;
import dev.thiagogonzaga.thrillhousebot.review.DocGenerationService;
import dev.thiagogonzaga.thrillhousebot.review.PrDescriptionGenerator;
import dev.thiagogonzaga.thrillhousebot.review.PrImprovementService;
import dev.thiagogonzaga.thrillhousebot.review.ReviewContextLoader;
import dev.thiagogonzaga.thrillhousebot.review.ReviewDispatcher;
import dev.thiagogonzaga.thrillhousebot.review.ReviewOrchestrator;
import dev.thiagogonzaga.thrillhousebot.review.ReviewSkipReason;
import dev.thiagogonzaga.thrillhousebot.review.SuggestionFormatter;
import dev.thiagogonzaga.thrillhousebot.review.UnitTestGenerator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import tools.jackson.databind.node.JsonNodeFactory;

class CommentCommandServiceTest {

  /** The default logins' name, as the replies write it. */
  private static final String BOT_NAME =
      BrandChrome.proseName(BotIdentity.of("thrillhousebot[bot]"));

  @Mock private ExecutorService executor;
  @Mock private GitHubAuthClient authClient;
  @Mock private GitHubCommentClient commentClient;
  @Mock private GitHubReviewClient reviewClient;
  @Mock private ReviewThreadService reviewThreadService;
  @Mock private ReviewDispatcher reviewDispatcher;
  @Mock private ReviewContextLoader contextLoader;
  @Mock private PrPauseService prPauseService;
  @Mock private ManualReviewAuthorizer authorizer;
  @Mock private PrDescriptionGenerator descriptionGenerator;
  @Mock private ChangelogEntryGenerator changelogGenerator;
  @Mock private DocGenerationService docGenerationService;
  @Mock private PrImprovementService improvementService;
  @Mock private UnitTestGenerator testGenerator;
  @Mock private ThrillhouseConfig config;
  @Mock private ThrillhouseConfig.ReviewConfig reviewConfig;
  @Mock private LearningCommands learningCommands;
  @Mock private ThrillhouseConfig.FixConfig fixConfig;

  private CommentCommandService service;

  @BeforeEach
  void setUp() {
    MockitoAnnotations.openMocks(this);
    when(authClient.getAuthHeader(anyLong(), anyString())).thenReturn("token");
    when(config.review()).thenReturn(reviewConfig);
    when(reviewConfig.addDocsEnabled()).thenReturn(true);
    when(reviewConfig.improveEnabled()).thenReturn(true);
    when(reviewConfig.generateTestsEnabled()).thenReturn(true);
    // Run submitted work inline so the async handoff is exercised synchronously in tests.
    doAnswer(
            inv -> {
              inv.getArgument(0, Runnable.class).run();
              return null;
            })
        .when(executor)
        .execute(any(Runnable.class));
    service = serviceFor(BotIdentity.of("thrillhousebot[bot]"));
  }

  private CommentCommandService serviceFor(BotIdentity identity) {
    return new CommentCommandService(
        executor,
        authClient,
        commentClient,
        reviewClient,
        reviewThreadService,
        reviewDispatcher,
        contextLoader,
        prPauseService,
        authorizer,
        new TriggerDetector(),
        descriptionGenerator,
        changelogGenerator,
        docGenerationService,
        improvementService,
        testGenerator,
        config,
        learningCommands,
        identity);
  }

  private CommentCommandService.CommandContext ctx(CommentCommand command) {
    return new CommentCommandService.CommandContext(
        command, "owner", "repo", 7, "main", 12345L, TestScopes.REPOSITORY_ID, "octocat", "OWNER");
  }

  private void authorize(boolean allowed) {
    when(authorizer.isAuthorized("owner", "repo", 12345L, "octocat", "OWNER")).thenReturn(allowed);
  }

  private List<String> postedBodies() {
    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient, atLeastOnce())
        .createComment(any(), any(), eq("owner"), eq("repo"), eq(7), body.capture());
    return body.getAllValues().stream()
        .map(GitHubCommentClient.CreateCommentRequest::body)
        .toList();
  }

  private String postedBody() {
    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(any(), any(), eq("owner"), eq("repo"), eq(7), body.capture());
    return body.getValue().body();
  }

  @Test
  void helpPostsCommandListWithoutAuthorization() {
    service.handle(ctx(CommentCommand.HELP));

    var body = postedBody();
    assertEquals(service.helpText(), body);
    assertTrue(
        body.startsWith(
            "<h2><img src=\""
                + BrandChrome.ICON_URL
                + "\" width=\"24\" height=\"24\" align=\"absmiddle\" alt=\"\" />"
                + " ThrillhouseBot commands</h2>"),
        body);
    assertTrue(body.contains(BrandChrome.SITE_URL), body);
    assertTrue(body.contains(BrandChrome.COMMANDS_URL), body);
    assertTrue(body.endsWith("</sub>"), body);
    verifyNoInteractions(authorizer);
    verify(reviewDispatcher, never()).dispatch(any());
  }

  @Test
  void helpRespectsBrandingFlagsAndCustomBotIdentity() {
    var branding = mock(ThrillhouseConfig.BrandingConfig.class);
    when(reviewConfig.branding()).thenReturn(branding);
    when(branding.iconEnabled()).thenReturn(false);
    when(branding.siteLinksEnabled()).thenReturn(false);
    var customService = serviceFor(BotIdentity.of("acme-bot[bot]"));

    customService.handle(ctx(CommentCommand.HELP));

    var body = postedBody();
    assertTrue(body.startsWith("## 🤖 Acme-bot commands\n\n"), body);
    assertTrue(body.contains("Resolve Acme-bot's open finding threads"), body);
    assertTrue(body.contains("`@acme-bot review`"), body);
    assertFalse(body.contains("<img"), body);
    assertFalse(body.contains("<sub>"), body);
    assertFalse(body.contains(BrandChrome.SITE_URL), body);

    var linksOnly =
        CommentCommandService.helpText(
            new BrandChrome(false, true), BotIdentity.of("acme-bot[bot]"));
    assertTrue(linksOnly.startsWith("## 🤖 Acme-bot commands\n\n"), linksOnly);
    assertTrue(linksOnly.contains(BrandChrome.COMMANDS_URL), linksOnly);
    assertFalse(linksOnly.contains("<img"), linksOnly);

    var nullIdentity = CommentCommandService.helpText(BrandChrome.PLAIN, null);
    assertTrue(nullIdentity.startsWith("## 🤖 ThrillhouseBot commands\n\n"), nullIdentity);
  }

  @Test
  void summaryDispatchesForcedReviewWhenNoLiveSummaryComment() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);
    // No summary comment currently on the PR (never generated, or deleted) — the command must run.
    when(contextLoader.botSummaryCommentExists("token", "owner", "repo", 7)).thenReturn(false);

    service.handle(ctx(CommentCommand.SUMMARY));

    // Dispatched with forceSummary=true (last arg) so the summary is (re)posted even if a formal
    // bot review already exists, where the first-review gate alone would suppress it.
    verify(reviewDispatcher)
        .dispatch(
            ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 7)
                .prTitle("(manual summary)")
                .prDescription("")
                .defaultBranch("main")
                .installationId(12345L)
                .repositoryId(TestScopes.REPOSITORY_ID)
                .manualTrigger(true)
                .forceSummary(true)
                .build());
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void summaryExplainsItselfWhenSummaryCommentIsLiveOnPr() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);
    when(contextLoader.botSummaryCommentExists("token", "owner", "repo", 7)).thenReturn(true);

    service.handle(ctx(CommentCommand.SUMMARY));

    // The command was acknowledged with 👀 before it got here, so declining in silence reads as a
    // hang: the decline has to be stated, along with the way to get a fresh summary anyway.
    verify(reviewDispatcher, never()).dispatch(any());
    assertTrue(postedBody().contains("summary is already on this PR"), postedBody());
    assertTrue(postedBody().contains("Delete that summary comment"), postedBody());
    assertTrue(postedBody().contains("`/summary` again"), postedBody());
  }

  @Test
  void summaryPostsPausedNoticeWhenPaused() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(true);

    service.handle(ctx(CommentCommand.SUMMARY));

    assertEquals(CommentCommandService.pausedNotice(BOT_NAME), postedBody());
    verify(reviewDispatcher, never()).dispatch(any());
    verify(contextLoader, never()).botSummaryCommentExists(any(), any(), any(), anyInt());
  }

  @Test
  void summaryIgnoredWhenUnauthorized() {
    authorize(false);

    service.handle(ctx(CommentCommand.SUMMARY));

    verify(reviewDispatcher, never()).dispatch(any());
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verifyNoInteractions(prPauseService);
  }

  @Test
  void describePostsTheGeneratedSuggestion() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);
    when(descriptionGenerator.generate("owner", "repo", 7, "main", 12345L, "token"))
        .thenReturn("## suggestion body");

    service.handle(ctx(CommentCommand.DESCRIBE));

    assertEquals("## suggestion body", postedBody());
  }

  @Test
  void describeSaysSoWhenGeneratorReturnsNothing() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);
    when(descriptionGenerator.generate("owner", "repo", 7, "main", 12345L, "token"))
        .thenReturn(null);

    service.handle(ctx(CommentCommand.DESCRIBE));

    assertTrue(postedBody().contains("`/describe`"), postedBody());
    assertTrue(postedBody().contains("no `/describe` output to post"), postedBody());
  }

  @Test
  void describePostsPausedNoticeWhenPaused() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(true);

    service.handle(ctx(CommentCommand.DESCRIBE));

    assertEquals(CommentCommandService.pausedNotice(BOT_NAME), postedBody());
    verifyNoInteractions(descriptionGenerator);
  }

  @Test
  void describeIgnoredWhenUnauthorized() {
    authorize(false);

    service.handle(ctx(CommentCommand.DESCRIBE));

    verifyNoInteractions(descriptionGenerator);
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verifyNoInteractions(prPauseService);
  }

  @Test
  void changelogPostsTheGeneratedEntry() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);
    when(changelogGenerator.generate("owner", "repo", 7, "main", 12345L, "token"))
        .thenReturn("### Added\n- thing (#7)");

    service.handle(ctx(CommentCommand.CHANGELOG));

    assertEquals("### Added\n- thing (#7)", postedBody());
  }

  @Test
  void changelogSaysSoWhenGeneratorReturnsNothing() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);
    when(changelogGenerator.generate("owner", "repo", 7, "main", 12345L, "token")).thenReturn(null);

    service.handle(ctx(CommentCommand.CHANGELOG));

    assertTrue(postedBody().contains("no `/changelog` output to post"), postedBody());
  }

  @Test
  void addDocsDelegatesToDocServiceWhenAuthorized() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);

    service.handle(ctx(CommentCommand.ADD_DOCS));

    verify(docGenerationService)
        .handle(new DocGenerationService.DocTask("owner", "repo", 7, "main", 12345L));
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void changelogPostsPausedNoticeWhenPaused() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(true);

    service.handle(ctx(CommentCommand.CHANGELOG));

    assertEquals(CommentCommandService.pausedNotice(BOT_NAME), postedBody());
    verifyNoInteractions(changelogGenerator);
  }

  @Test
  void changelogIgnoredWhenUnauthorized() {
    authorize(false);

    service.handle(ctx(CommentCommand.CHANGELOG));

    verifyNoInteractions(changelogGenerator);
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verifyNoInteractions(prPauseService);
  }

  @Test
  void addDocsPostsPausedNoticeWhenPaused() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(true);

    service.handle(ctx(CommentCommand.ADD_DOCS));

    assertEquals(CommentCommandService.pausedNotice(BOT_NAME), postedBody());
    verifyNoInteractions(docGenerationService);
  }

  @Test
  void addDocsIgnoredWhenUnauthorized() {
    authorize(false);

    service.handle(ctx(CommentCommand.ADD_DOCS));

    verifyNoInteractions(docGenerationService);
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verifyNoInteractions(prPauseService);
  }

  @Test
  void addDocsSaysSoWhenDisabled() {
    authorize(true);
    when(reviewConfig.addDocsEnabled()).thenReturn(false);

    service.handle(ctx(CommentCommand.ADD_DOCS));

    verifyNoInteractions(docGenerationService);
    assertTrue(postedBody().contains("`/add-docs` is disabled"), postedBody());
    assertTrue(postedBody().contains("thrillhousebot.review.add-docs-enabled=true"), postedBody());
  }

  @Test
  void addDocsStaysSilentWhenDisabledAndUnauthorized() {
    // The kill-switch notice is gated behind write access: otherwise any commenter could make the
    // bot post on a repository whose maintainers switched the command off.
    authorize(false);
    when(reviewConfig.addDocsEnabled()).thenReturn(false);

    service.handle(ctx(CommentCommand.ADD_DOCS));

    verifyNoInteractions(docGenerationService);
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void improveDelegatesToImprovementServiceWhenAuthorized() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);

    service.handle(ctx(CommentCommand.IMPROVE));

    verify(improvementService)
        .handle(new PrImprovementService.ImproveTask("owner", "repo", 7, "main", 12345L), "token");
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void improvePostsPausedNoticeWhenPaused() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(true);

    service.handle(ctx(CommentCommand.IMPROVE));

    assertEquals(CommentCommandService.pausedNotice(BOT_NAME), postedBody());
    verifyNoInteractions(improvementService);
  }

  @Test
  void improveIgnoredWhenUnauthorized() {
    authorize(false);

    service.handle(ctx(CommentCommand.IMPROVE));

    verifyNoInteractions(improvementService);
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verifyNoInteractions(prPauseService);
  }

  @Test
  void improveSaysSoWhenDisabled() {
    authorize(true);
    when(reviewConfig.improveEnabled()).thenReturn(false);

    service.handle(ctx(CommentCommand.IMPROVE));

    verifyNoInteractions(improvementService);
    assertTrue(postedBody().contains("`/improve` is disabled"), postedBody());
    assertTrue(postedBody().contains("thrillhousebot.review.improve-enabled=true"), postedBody());
  }

  @Test
  void helpTextListsTheImproveCommand() {
    service.handle(ctx(CommentCommand.HELP));

    assertTrue(postedBody().contains("`/improve`"), postedBody());
  }

  @Test
  void generateTestsPostsTheGeneratedSuggestion() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);
    when(testGenerator.generate(
            "owner", "repo", 7, "main", 12345L, TestScopes.REPOSITORY_ID, "token"))
        .thenReturn("## suggested unit tests");

    service.handle(ctx(CommentCommand.GENERATE_TESTS));

    assertEquals("## suggested unit tests", postedBody());
  }

  @Test
  void generateTestsSaysSoWhenGeneratorReturnsNothing() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);
    when(testGenerator.generate(
            "owner", "repo", 7, "main", 12345L, TestScopes.REPOSITORY_ID, "token"))
        .thenReturn(null);

    service.handle(ctx(CommentCommand.GENERATE_TESTS));

    assertTrue(postedBody().contains("no `/generate-tests` output to post"), postedBody());
  }

  @Test
  void generateTestsPostsPausedNoticeWhenPaused() {
    authorize(true);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(true);

    service.handle(ctx(CommentCommand.GENERATE_TESTS));

    assertEquals(CommentCommandService.pausedNotice(BOT_NAME), postedBody());
    verifyNoInteractions(testGenerator);
  }

  @Test
  void generateTestsIgnoredWhenUnauthorized() {
    authorize(false);

    service.handle(ctx(CommentCommand.GENERATE_TESTS));

    verifyNoInteractions(testGenerator);
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verifyNoInteractions(prPauseService);
  }

  @Test
  void generateTestsSaysSoWhenDisabled() {
    authorize(true);
    when(reviewConfig.generateTestsEnabled()).thenReturn(false);

    service.handle(ctx(CommentCommand.GENERATE_TESTS));

    verifyNoInteractions(testGenerator);
    assertTrue(postedBody().contains("`/generate-tests` is disabled"), postedBody());
    assertTrue(
        postedBody().contains("thrillhousebot.review.generate-tests-enabled=true"), postedBody());
  }

  @Test
  void helpListsTheGenerateTestsCommand() {
    service.handle(ctx(CommentCommand.HELP));

    assertTrue(postedBody().contains("`/generate-tests`"));
  }

  @Test
  void fixAsPrCommentPostsUsagePointerWhenEnabledAndAuthorized() {
    authorize(true);
    when(reviewConfig.fix()).thenReturn(fixConfig);
    when(fixConfig.enabled()).thenReturn(true);

    service.handle(ctx(CommentCommand.FIX));

    assertEquals(CommentCommandService.fixUsage(BOT_NAME), postedBody());
  }

  @Test
  void fixSaysSoWhenDisabled() {
    authorize(true);
    when(reviewConfig.fix()).thenReturn(fixConfig);
    when(fixConfig.enabled()).thenReturn(false);

    service.handle(ctx(CommentCommand.FIX));

    assertTrue(postedBody().contains("`/fix` is disabled"), postedBody());
    assertTrue(postedBody().contains("thrillhousebot.review.fix.enabled=true"), postedBody());
  }

  /** A custom App names itself in the /fix pointer and in the notice of a switched-off command. */
  @Test
  void aCustomLoginNamesItselfInTheFixPointerAndTheDisabledNotice() {
    authorize(true);
    when(reviewConfig.fix()).thenReturn(fixConfig);
    when(fixConfig.enabled()).thenReturn(true);
    when(reviewConfig.addDocsEnabled()).thenReturn(false);
    var acme = serviceFor(BotIdentity.of("acme-reviewer[bot]"));

    acme.handle(ctx(CommentCommand.FIX));
    acme.handle(ctx(CommentCommand.ADD_DOCS));

    assertEquals(
        List.of(
            "🔧 `/fix` works on a specific finding: reply `/fix` directly on an Acme-reviewer"
                + " finding thread (an inline review comment) and Acme-reviewer will draft the"
                + " change on a bot branch and open a PR targeting this PR's branch.",
            "🚫 `/add-docs` is disabled on this Acme-reviewer deployment. An administrator can"
                + " turn it back on with `thrillhousebot.review.add-docs-enabled=true`."),
        postedBodies());
  }

  /** /help names the bot in a table cell of prose, so the name's underscores are escaped there. */
  @Test
  void helpEscapesTheUnderscoresOfTheName() {
    var help = CommentCommandService.helpText(BrandChrome.PLAIN, BotIdentity.of("_acme_[bot]"));

    assertTrue(help.contains("| Resolve \\_acme\\_'s open finding threads on this PR |"), help);
  }

  // A paused pull request gets the paused notice for /fix, as for the other commands, whether
  // /fix is on or off.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void fixPostsPausedNoticeWhenPaused(boolean enabled) {
    authorize(true);
    when(reviewConfig.fix()).thenReturn(fixConfig);
    when(fixConfig.enabled()).thenReturn(enabled);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(true);

    service.handle(ctx(CommentCommand.FIX));

    assertEquals(CommentCommandService.pausedNotice(BOT_NAME), postedBody());
  }

  // Authorization comes first: a commenter who may not run /fix gets no paused notice either.
  @Test
  void fixIgnoredWhenUnauthorizedOnAPausedPr() {
    authorize(false);
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(true);

    service.handle(ctx(CommentCommand.FIX));

    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verifyNoInteractions(fixConfig);
  }

  @Test
  void fixIgnoredWhenUnauthorized() {
    authorize(false);

    service.handle(ctx(CommentCommand.FIX));

    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verifyNoInteractions(fixConfig);
  }

  @Test
  void helpTextListsFixCommand() {
    service.handle(ctx(CommentCommand.HELP));

    assertTrue(postedBody().contains("`/fix`"));
  }

  @Test
  void resolveResolvesOnlyUnresolvedBotThreads() {
    authorize(true);
    var botRoot = comment(100L, null, "thrillhousebot[bot]");
    var botRoot2 = comment(102L, null, "thrillhousebot[bot]");
    var botReply = comment(101L, 100L, "thrillhousebot[bot]");
    var humanRoot = comment(200L, null, "octocat");
    var authorless =
        PullRequestComment.builder(300L).path("src/Foo.java").body("body").user(null).build();
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(botRoot, botRoot2, botReply, humanRoot, authorless));
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            Map.of(
                100L, new ReviewThreadService.ThreadRef("T100", false),
                102L, new ReviewThreadService.ThreadRef("T102", false),
                200L, new ReviewThreadService.ThreadRef("T200", false)));
    when(reviewThreadService.resolve(any(), eq("T100"))).thenReturn(true);
    when(reviewThreadService.resolve(any(), eq("T102"))).thenReturn(false); // GitHub didn't confirm

    service.handle(ctx(CommentCommand.RESOLVE));

    // Both bot threads are attempted; only the confirmed one is counted. The human thread is left
    // alone, and the bot's reply (not a thread root) is ignored.
    verify(reviewThreadService).resolve(any(), eq("T100"));
    verify(reviewThreadService).resolve(any(), eq("T102"));
    verify(reviewThreadService, never()).resolve(any(), eq("T200"));
    assertEquals(
        "✅ Resolved 1 ThrillhouseBot finding thread(s). ⚠️ 1 more could not be resolved and"
            + " stay(s) open; the bot's log has GitHub's reason.",
        postedBody());
  }

  /** #1437: the command closes no finding; its log names each finding whose thread it resolved. */
  @Test
  void resolveLogsTheKeyOfEachFindingWhoseThreadItResolved() {
    authorize(true);
    var marked =
        PullRequestComment.builder(100L)
            .path("src/Foo.java")
            .body("secret title " + SuggestionFormatter.findingMarker(1, "src/Foo.java", 3, "NPE"))
            .user(new ReviewResponse.User("thrillhousebot[bot]"))
            .build();
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(marked, comment(102L, null, "thrillhousebot[bot]")));
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            Map.of(
                100L, new ReviewThreadService.ThreadRef("T100", false),
                102L, new ReviewThreadService.ThreadRef("T102", false)));
    when(reviewThreadService.resolve(any(), any())).thenReturn(true);

    try (var log = CapturedLog.of(CommentCommandService.class)) {
      service.handle(ctx(CommentCommand.RESOLVE));

      var lines = log.at(Level.INFO).toString();
      assertTrue(lines.contains(SuggestionFormatter.findingKey("src/Foo.java", 3, "NPE")), lines);
      assertTrue(lines.contains("not marked"), lines);
      assertFalse(lines.contains("secret title"), lines);
    }
    var logger = Logger.getLogger(CommentCommandService.class.getName());
    try (var log = CapturedLog.of(CommentCommandService.class)) {
      logger.setLevel(Level.WARNING);
      service.handle(ctx(CommentCommand.RESOLVE));

      assertEquals(List.of(), log.at(Level.INFO), "nothing is worked out for a line that is off");
    }
    verify(reviewThreadService, times(4)).resolve(any(), any());
  }

  /** A custom App names itself in each notice the hider finds by its opening. */
  @Test
  void aCustomLoginNamesItselfInTheNoticesTheHiderMatches() {
    authorize(true);
    when(prPauseService.resume(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false, true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            List.of(comment(100L, null, "thrillhousebot[bot]")),
            List.of(comment(100L, null, "thrillhousebot[bot]")),
            List.of());
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(Map.of(100L, new ReviewThreadService.ThreadRef("T100", false)));
    when(reviewThreadService.resolve(any(), eq("T100"))).thenReturn(true, false);
    when(contextLoader.botSummaryCommentExists("token", "owner", "repo", 7)).thenReturn(true);
    var acme = serviceFor(BotIdentity.of("acme-reviewer[bot]"));

    acme.handle(ctx(CommentCommand.PAUSE));
    acme.handle(ctx(CommentCommand.RESUME));
    acme.handle(ctx(CommentCommand.RESUME));
    acme.handle(ctx(CommentCommand.RESOLVE));
    acme.handle(ctx(CommentCommand.RESOLVE));
    acme.handle(ctx(CommentCommand.RESOLVE));
    acme.handle(ctx(CommentCommand.SUMMARY));
    acme.handle(ctx(CommentCommand.DESCRIBE));
    acme.notifyPaused(ctx(CommentCommand.REVIEW));

    assertEquals(
        List.of(
            "⏸️ Acme-reviewer is now paused on this PR — automatic and manual reviews are"
                + " silenced. Comment `/resume` to re-enable.",
            "Acme-reviewer was not paused on this PR.",
            "▶️ Acme-reviewer resumed on this PR. Comment `/review` to run a review now.",
            "✅ Resolved 1 Acme-reviewer finding thread(s).",
            "⚠️ 1 Acme-reviewer finding thread(s) could not be resolved and stay(s) open; the"
                + " bot's log has GitHub's reason.",
            "No open Acme-reviewer finding threads to resolve.",
            "📋 An Acme-reviewer summary is already on this PR, so `/summary` did nothing. Delete"
                + " that summary comment and comment `/summary` again to regenerate it.",
            "🤖 Acme-reviewer has no `/describe` output to post for this PR — it found nothing to"
                + " suggest, or the generation did not complete. Re-run `/describe` to try"
                + " again.",
            "⏸️ Acme-reviewer is paused on this PR. Comment `/resume` to re-enable reviews."),
        postedBodies());
  }

  @Test
  void resolveReportsNothingToDoWhenNoBotThreads() {
    authorize(true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(comment(200L, null, "octocat")));

    service.handle(ctx(CommentCommand.RESOLVE));

    verify(reviewThreadService, never()).threadsByRootComment(any(), any(), any(), anyInt());
    assertTrue(postedBody().contains("No open"));
  }

  @Test
  void pausePersistsAndConfirms() {
    authorize(true);

    service.handle(ctx(CommentCommand.PAUSE));

    verify(prPauseService).pause(any(), eq("owner"), eq("repo"), eq(7));
    assertTrue(postedBody().contains("paused"));
    // A review a limit held back and that has not started is not to run on a paused pull request.
    verify(reviewDispatcher)
        .ruleOut(
            any(),
            eq(7),
            eq(ReviewSkipReason.PAUSED),
            eq("PR was paused via /pause before the review a limit held back for it started"));
  }

  // Dropping the review a limit held back is best-effort: the pull request is paused either way, so
  // a failure there still leaves the pause confirmed.
  @Test
  void pauseStillConfirmsWhenTheHeldReviewCannotBeRuledOut() {
    authorize(true);
    doThrow(new IllegalStateException("simulated"))
        .when(reviewDispatcher)
        .ruleOut(any(), eq(7), eq(ReviewSkipReason.PAUSED), any());

    service.handle(ctx(CommentCommand.PAUSE));

    verify(prPauseService).pause(any(), eq("owner"), eq("repo"), eq(7));
    assertTrue(postedBody().contains("paused"));
  }

  @Test
  void pauseIgnoredWhenUnauthorized() {
    authorize(false);

    service.handle(ctx(CommentCommand.PAUSE));

    verify(prPauseService, never()).pause(any(), any(), any(), anyInt());
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verify(reviewDispatcher, never()).ruleOut(any(), anyInt(), any(), any());
  }

  @Test
  void pauseStillConfirmsWhenConcurrentPauseWonTheInsertRace() {
    authorize(true);
    // The unique-constraint loser: pause() throws, but the winning concurrent /pause left the row,
    // so the PR is paused and the confirmation must still be posted.
    doThrow(new RuntimeException("unique constraint violation"))
        .when(prPauseService)
        .pause(any(), eq("owner"), eq("repo"), eq(7));
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(true);

    service.handle(ctx(CommentCommand.PAUSE));

    assertTrue(postedBody().contains("paused"));
    verify(reviewDispatcher).ruleOut(any(), eq(7), eq(ReviewSkipReason.PAUSED), any());
  }

  @Test
  void pauseDoesNotConfirmWhenInsertGenuinelyFailed() {
    authorize(true);
    doThrow(new RuntimeException("database unavailable"))
        .when(prPauseService)
        .pause(any(), eq("owner"), eq("repo"), eq(7));
    when(prPauseService.isPaused(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);

    service.handle(ctx(CommentCommand.PAUSE));

    // A real failure (no row afterwards) propagates to the top-level handler; no confirmation.
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    // The pull request is not paused, so nothing is ruled out.
    verify(reviewDispatcher, never()).ruleOut(any(), anyInt(), any(), any());
  }

  @Test
  void resumeClearsPauseAndConfirms() {
    authorize(true);
    when(prPauseService.resume(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(true);

    service.handle(ctx(CommentCommand.RESUME));

    verify(prPauseService).resume(any(), eq("owner"), eq("repo"), eq(7));
    assertTrue(postedBody().contains("resumed"));
  }

  @Test
  void resumeReportsWhenNotPaused() {
    authorize(true);
    when(prPauseService.resume(any(), eq("owner"), eq("repo"), eq(7))).thenReturn(false);

    service.handle(ctx(CommentCommand.RESUME));

    assertTrue(postedBody().contains("was not paused"));
  }

  @Test
  void notifyPausedPostsTheNotice() {
    service.notifyPaused(ctx(CommentCommand.REVIEW));

    assertEquals(CommentCommandService.pausedNotice(BOT_NAME), postedBody());
  }

  @Test
  void notifyClosedPostsTheNotice() {
    service.notifyClosed(ctx(CommentCommand.REVIEW));

    assertEquals(CommentCommandService.CLOSED_NOTICE, postedBody());
  }

  @Test
  void resolveContinuesWhenOneThreadResolutionThrows() {
    authorize(true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            List.of(
                comment(100L, null, "thrillhousebot[bot]"),
                comment(102L, null, "thrillhousebot[bot]")));
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            Map.of(
                100L, new ReviewThreadService.ThreadRef("T100", false),
                102L, new ReviewThreadService.ThreadRef("T102", false)));
    when(reviewThreadService.resolve(any(), eq("T100"))).thenThrow(new RuntimeException("network"));
    when(reviewThreadService.resolve(any(), eq("T102"))).thenReturn(true);

    service.handle(ctx(CommentCommand.RESOLVE));

    // The failure on T100 must not stop T102 from being resolved.
    verify(reviewThreadService).resolve(any(), eq("T102"));
    assertTrue(postedBody().contains("Resolved 1"));
  }

  // #1471: a refused resolve must not be reported as "nothing to resolve".
  @Test
  void resolveSaysTheAppIsNotPermittedAndStopsTrying() {
    authorize(true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            List.of(
                comment(100L, null, "thrillhousebot[bot]"),
                comment(102L, null, "thrillhousebot[bot]")));
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            Map.of(
                100L, new ReviewThreadService.ThreadRef("T100", false),
                102L, new ReviewThreadService.ThreadRef("T102", false)));
    var errors = JsonNodeFactory.instance.arrayNode();
    errors.addObject().put("message", "Resource not accessible by integration");
    when(reviewThreadService.resolve(any(), any())).thenThrow(GitHubGraphQLException.from(errors));

    service.handle(ctx(CommentCommand.RESOLVE));

    assertEquals(CommentCommandService.RESOLVE_NOT_PERMITTED_NOTICE, postedBody());
    verify(reviewThreadService, times(1)).resolve(any(), any());
  }

  @Test
  void resolveCountsTheThreadsItResolvedBeforeGitHubRefusedOne() {
    authorize(true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            List.of(
                comment(100L, null, "thrillhousebot[bot]"),
                comment(101L, null, "thrillhousebot[bot]"),
                comment(102L, null, "thrillhousebot[bot]"),
                comment(103L, null, "thrillhousebot[bot]")));
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            Map.of(
                100L, new ReviewThreadService.ThreadRef("T100", false),
                101L, new ReviewThreadService.ThreadRef("T101", false),
                102L, new ReviewThreadService.ThreadRef("T102", false),
                103L, new ReviewThreadService.ThreadRef("T103", false)));
    when(reviewThreadService.resolve(any(), eq("T100"))).thenReturn(true);
    when(reviewThreadService.resolve(any(), eq("T101"))).thenReturn(true);
    var errors = JsonNodeFactory.instance.arrayNode();
    errors.addObject().put("message", "Resource not accessible by integration");
    when(reviewThreadService.resolve(any(), eq("T102")))
        .thenThrow(GitHubGraphQLException.from(errors));

    service.handle(ctx(CommentCommand.RESOLVE));

    var body = postedBody();
    assertTrue(body.startsWith("✅ Resolved 2 ThrillhouseBot finding thread(s). ⚠️ "), body);
    assertTrue(body.contains("the rest stay open"), body);
    assertTrue(body.contains(ReviewThreadService.RESOLVE_PERMISSION), body);
    // The refusal holds for every thread, so the one after it is not tried.
    verify(reviewThreadService, never()).resolve(any(), eq("T103"));
  }

  @Test
  void resolveContinuesAfterARefusalThatIsNotAboutPermissions() {
    authorize(true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            List.of(
                comment(100L, null, "thrillhousebot[bot]"),
                comment(102L, null, "thrillhousebot[bot]")));
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            Map.of(
                100L, new ReviewThreadService.ThreadRef("T100", false),
                102L, new ReviewThreadService.ThreadRef("T102", false)));
    var errors = JsonNodeFactory.instance.arrayNode();
    errors.addObject().put("message", "Could not resolve to a node");
    when(reviewThreadService.resolve(any(), eq("T100")))
        .thenThrow(GitHubGraphQLException.from(errors));
    when(reviewThreadService.resolve(any(), eq("T102"))).thenReturn(true);

    service.handle(ctx(CommentCommand.RESOLVE));

    verify(reviewThreadService).resolve(any(), eq("T102"));
    assertTrue(postedBody().contains("Resolved 1"));
  }

  @Test
  void resolveReportsOnlyTheCountWhenEveryThreadWasResolved() {
    authorize(true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(comment(100L, null, "thrillhousebot[bot]")));
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(Map.of(100L, new ReviewThreadService.ThreadRef("T100", false)));
    when(reviewThreadService.resolve(any(), eq("T100"))).thenReturn(true);

    service.handle(ctx(CommentCommand.RESOLVE));

    assertEquals("✅ Resolved 1 ThrillhouseBot finding thread(s).", postedBody());
  }

  // #1471: a thread list GitHub did not return is a failure, not a PR with nothing to resolve.
  @Test
  void resolveSaysTheThreadsCouldNotBeReadWhenTheListingFails() {
    authorize(true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(comment(100L, null, "thrillhousebot[bot]")));
    var errors = JsonNodeFactory.instance.arrayNode();
    errors.addObject().put("message", "Something went wrong");
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenThrow(GitHubGraphQLException.from(errors));

    service.handle(ctx(CommentCommand.RESOLVE));

    assertEquals(CommentCommandService.RESOLVE_LISTING_FAILED_NOTICE, postedBody());
    verify(reviewThreadService, never()).resolve(any(), any());
  }

  @Test
  void resolveSaysTheAppIsNotPermittedWhenTheListingIsRefusedForThat() {
    authorize(true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(comment(100L, null, "thrillhousebot[bot]")));
    var errors = JsonNodeFactory.instance.arrayNode();
    errors.addObject().put("message", "Resource not accessible by integration");
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenThrow(GitHubGraphQLException.from(errors));

    service.handle(ctx(CommentCommand.RESOLVE));

    assertEquals(CommentCommandService.RESOLVE_NOT_PERMITTED_NOTICE, postedBody());
  }

  @Test
  void resolveSaysSoWhenEveryAttemptFailed() {
    authorize(true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            List.of(
                comment(100L, null, "thrillhousebot[bot]"),
                comment(102L, null, "thrillhousebot[bot]")));
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            Map.of(
                100L, new ReviewThreadService.ThreadRef("T100", false),
                102L, new ReviewThreadService.ThreadRef("T102", false)));
    var errors = JsonNodeFactory.instance.arrayNode();
    errors.addObject().put("message", "Could not resolve to a node");
    when(reviewThreadService.resolve(any(), eq("T100")))
        .thenThrow(GitHubGraphQLException.from(errors));
    when(reviewThreadService.resolve(any(), eq("T102"))).thenReturn(false);

    service.handle(ctx(CommentCommand.RESOLVE));

    assertEquals(
        "⚠️ 2 ThrillhouseBot finding thread(s) could not be resolved and stay(s) open; the bot's"
            + " log has GitHub's reason.",
        postedBody());
  }

  @Test
  void resolveSkipsAlreadyResolvedThreads() {
    authorize(true);
    when(reviewClient.listPullRequestComments(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(comment(100L, null, "thrillhousebot[bot]")));
    when(reviewThreadService.threadsByRootComment(any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(Map.of(100L, new ReviewThreadService.ThreadRef("T100", true)));

    service.handle(ctx(CommentCommand.RESOLVE));

    // An already-resolved thread is not resolved again, and the message reflects nothing to do.
    verify(reviewThreadService, never()).resolve(any(), any());
    assertTrue(postedBody().contains("No open"));
  }

  @Test
  void resolveIgnoredWhenUnauthorized() {
    authorize(false);

    service.handle(ctx(CommentCommand.RESOLVE));

    verify(reviewClient, never()).listPullRequestComments(any(), any(), any(), any(), anyInt());
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void resumeIgnoredWhenUnauthorized() {
    authorize(false);

    service.handle(ctx(CommentCommand.RESUME));

    verify(prPauseService, never()).resume(any(), any(), any(), anyInt());
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void executeSwallowsRuntimeExceptions() {
    when(authClient.getAuthHeader(anyLong(), anyString())).thenThrow(new RuntimeException("boom"));

    // A failure inside the async task must be logged, not propagated to the executor thread.
    assertDoesNotThrow(() -> service.handle(ctx(CommentCommand.HELP)));
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void executeIgnoresReviewCommand() {
    // /review is handled synchronously by the controller; the service's switch default is a no-op.
    service.execute(ctx(CommentCommand.REVIEW));

    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verify(reviewDispatcher, never()).dispatch(any());
  }

  @Test
  void notifyPausedSwallowsRuntimeExceptions() {
    when(authClient.getAuthHeader(anyLong(), anyString())).thenThrow(new RuntimeException("boom"));

    assertDoesNotThrow(() -> service.notifyPaused(ctx(CommentCommand.REVIEW)));
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void notifyClosedSwallowsRuntimeExceptions() {
    when(authClient.getAuthHeader(anyLong(), anyString())).thenThrow(new RuntimeException("boom"));

    assertDoesNotThrow(() -> service.notifyClosed(ctx(CommentCommand.REVIEW)));
    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void learningsCommandsAreSilentForAnUnauthorizedCommenter() {
    authorize(false);

    for (var command :
        List.of(CommentCommand.LEARNINGS, CommentCommand.FORGET, CommentCommand.REMEMBER)) {
      service.handle(ctx(command));
    }

    verify(commentClient, never()).createComment(any(), any(), any(), any(), anyInt(), any());
    verifyNoInteractions(learningCommands);
  }

  @Test
  void learningsCommandsNameTheSwitchWhenTheStoreIsOff() {
    authorize(true);
    when(learningCommands.enabled()).thenReturn(false);

    service.handle(ctx(CommentCommand.FORGET));

    assertTrue(postedBody().contains("`/forget` is disabled"), postedBody());
    assertTrue(postedBody().contains("thrillhousebot.review.learnings.enabled=true"), postedBody());
    verify(learningCommands, never()).reply(any());
  }

  @Test
  void learningsCommandsPostTheirReplyWhenAuthorizedAndOn() {
    authorize(true);
    when(learningCommands.enabled()).thenReturn(true);
    var context = ctx(CommentCommand.LEARNINGS);
    when(learningCommands.reply(context)).thenReturn("the list");

    service.handle(context);

    assertEquals("the list", postedBody());
  }

  @Test
  void helpListsTheLearningsCommands() {
    var help = service.helpText();
    assertTrue(help.contains("`/learnings`"));
    assertTrue(help.contains("`/remember <text>`"));
    assertTrue(help.contains("`/forget <id>`"));
  }

  private static PullRequestComment comment(long id, Long inReplyToId, String login) {
    return PullRequestComment.builder(id)
        .inReplyToId(inReplyToId)
        .path("src/Foo.java")
        .body("body")
        .user(new ReviewResponse.User(login))
        .build();
  }
}
