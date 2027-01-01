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
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileContent;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.PullRequestDetails;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.Ref;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.RefRepo;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ProjectStackResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResults;
import dev.thiagogonzaga.thrillhousebot.review.ai.FixGenerator;
import dev.thiagogonzaga.thrillhousebot.review.ai.FixResponseParser;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.webhook.TriggerDetector;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

class FixServiceTest {

  /** The default logins' name, as the replies write it. */
  private static final String BOT_NAME =
      BrandChrome.proseName(BotIdentity.of("thrillhousebot[bot]"));

  private static final String AUTH = "token gh-abc";
  private static final String HEAD_SHA = "headsha1234567";
  private static final long ROOT_COMMENT_ID = 555L;
  private static final String FIX_COMMIT_SHA = "abcdef0123456789abcdef0123456789abcdef01";

  private static final String FOO_CONTENT =
      """
      public class Foo {
        int x = 1;
      }
      """;

  private static final String PATCH =
      """
      @@ -1,3 +1,3 @@
       public class Foo {
      -  int x = 0;
      +  int x = 1;
       }""";

  @Mock private ExecutorService executor;
  @Mock private GitHubAuthClient authClient;
  @Mock private GitHubPullRequestClient prClient;
  @Mock private GitHubReviewClient reviewClient;
  @Mock private GitHubGitDataClient gitDataClient;
  @Mock private InstructionsResolver instructionsResolver;
  @Mock private ProjectStackResolver projectStackResolver;
  @Mock private RepoSettingsResolver repoSettingsResolver;
  @Mock private FixGenerator fixGenerator;
  @Mock private ThrillhouseConfig config;
  @Mock private ThrillhouseConfig.ReviewConfig reviewConfig;
  @Mock private ThrillhouseConfig.FixConfig fixConfig;
  @Mock private ThrillhouseConfig.AiPricingConfig aiConfig;
  @Mock private ThrillhouseConfig.AiPricingConfig.ReasoningConfig reasoning;
  @Mock private ActiveModelSettings activeModel;
  @Mock private ReviewTokenLedger tokenLedger;

  private final ReviewDiffFormatter diffFormatter = CredentialFiles.formatter();
  private final FixResponseParser parser = new FixResponseParser(TestMappers.strict());

  private FixService service;

  @BeforeEach
  void setUp() {
    MockitoAnnotations.openMocks(this);
    when(authClient.getAuthHeader(anyLong(), anyString())).thenReturn(AUTH);
    when(config.review()).thenReturn(reviewConfig);
    when(reviewConfig.fix()).thenReturn(fixConfig);
    when(fixConfig.maxEditedFiles()).thenReturn(10);
    when(config.ai()).thenReturn(aiConfig);
    when(aiConfig.reasoning()).thenReturn(reasoning);
    when(reasoning.effort()).thenReturn("low");
    when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(InstructionsResolver.ResolvedInstructions.EMPTY);
    when(projectStackResolver.resolve(any(), any(), any(), anyLong())).thenReturn("");
    service = serviceFor(BotIdentity.of("thrillhousebot[bot]"));
  }

  private FixService serviceFor(BotIdentity identity) {
    return serviceWith(diffFormatter, identity);
  }

  private FixService serviceWith(ReviewDiffFormatter diffFormatter, BotIdentity identity) {
    return new FixService(
        executor,
        authClient,
        prClient,
        reviewClient,
        gitDataClient,
        diffFormatter,
        instructionsResolver,
        repoSettingsResolver,
        projectStackResolver,
        fixGenerator,
        parser,
        config,
        activeModel,
        tokenLedger,
        new TriggerDetector(),
        identity);
  }

  private FixService.FixTask task() {
    return new FixService.FixTask(
        "owner", "repo", 7, "main", 12345L, "alice", ROOT_COMMENT_ID, "src/Foo.java");
  }

  private void findingThreadExists() {
    when(reviewClient.getPullRequestComment(
            any(), any(), eq("owner"), eq("repo"), eq(ROOT_COMMENT_ID)))
        .thenReturn(
            GitHubReviewClient.PullRequestComment.builder(ROOT_COMMENT_ID)
                .path("src/Foo.java")
                .body("**🔴 HIGH — x should be 2**\n\nThe field is off by one.")
                .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"))
                .build());
  }

  /** A head branch of the repository the bot is installed on. */
  private static Ref head(String branch) {
    return new Ref(HEAD_SHA, branch, new RefRepo("owner/repo"));
  }

  private void prWithFooFile() {
    prWithHead(head("feature-branch"));
  }

  private void prWithHead(Ref head) {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("Title")
                .body("Body")
                .head(head)
                .base(new Ref("basesha", "main"))
                .build());
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            List.of(
                FileDiff.builder("src/Foo.java")
                    .status("modified")
                    .additions(1)
                    .deletions(1)
                    .changes(2)
                    .patch(PATCH)
                    .build()));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    fooIsStoredWithMode("100644");
  }

  private void fooIsStoredWithMode(String mode) {
    when(prClient.getTree(any(), any(), eq("owner"), eq("repo"), eq(HEAD_SHA), eq("1")))
        .thenReturn(
            new GitHubPullRequestClient.TreeResponse(
                "basetree",
                List.of(
                    new GitHubPullRequestClient.TreeEntry("src", "tree", 0, "040000"),
                    new GitHubPullRequestClient.TreeEntry("src/Foo.java", "blob", 40, mode)),
                false));
  }

  private void modelEditsFoo() {
    modelReturns(
        """
        {"summary": "Set x to 2", "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "int x = 1;", "replace": "int x = 2;"}
        ], "notes": ""}
        """);
  }

  private GitHubGitDataClient.TreeEntry writtenEntry(int index) {
    var tree = ArgumentCaptor.forClass(GitHubGitDataClient.CreateTreeRequest.class);
    verify(gitDataClient).createTree(any(), any(), eq("owner"), eq("repo"), tree.capture());
    return tree.getValue().tree().get(index);
  }

  private void stubFileContent(String path, String text) {
    var encoded = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    when(prClient.getFileContent(any(), any(), eq("owner"), eq("repo"), eq(path), eq(HEAD_SHA)))
        .thenReturn(new FileContent(path, path, encoded, "base64", text.length()));
  }

  private void stubFileBytes(String path, byte[] bytes) {
    var encoded = Base64.getEncoder().encodeToString(bytes);
    when(prClient.getFileContent(any(), any(), eq("owner"), eq("repo"), eq(path), eq(HEAD_SHA)))
        .thenReturn(new FileContent(path, path, encoded, "base64", bytes.length));
  }

  private void gitDataSucceeds() {
    when(gitDataClient.getCommit(any(), any(), eq("owner"), eq("repo"), eq(HEAD_SHA)))
        .thenReturn(
            new GitHubGitDataClient.GitCommit(
                HEAD_SHA, new GitHubGitDataClient.TreeRef("basetree")));
    when(gitDataClient.createTree(any(), any(), eq("owner"), eq("repo"), any()))
        .thenReturn(new GitHubGitDataClient.GitObject("newtreesha"));
    when(gitDataClient.createCommit(any(), any(), eq("owner"), eq("repo"), any()))
        .thenReturn(new GitHubGitDataClient.GitObject(FIX_COMMIT_SHA));
    when(gitDataClient.createRef(any(), any(), eq("owner"), eq("repo"), any()))
        .thenReturn(new GitHubGitDataClient.GitObject(FIX_COMMIT_SHA));
    when(gitDataClient.createPullRequest(any(), any(), eq("owner"), eq("repo"), any()))
        .thenReturn(
            new GitHubGitDataClient.CreatedPullRequest(
                99, "https://github.com/owner/repo/pull/99"));
  }

  private void modelReturns(String json) {
    when(fixGenerator.generate(any(), any(), any(), any(), any(), any()))
        .thenReturn(AiResults.aiOk(json));
  }

  private String threadReply() {
    var captor = ArgumentCaptor.forClass(GitHubReviewClient.ReplyToReviewCommentRequest.class);
    verify(reviewClient)
        .replyToReviewComment(
            any(), any(), eq("owner"), eq("repo"), eq(7), eq(ROOT_COMMENT_ID), captor.capture());
    return captor.getValue().body();
  }

  private void verifyNoGitWrites() {
    verify(gitDataClient, never()).createTree(any(), any(), any(), any(), any());
    verify(gitDataClient, never()).createCommit(any(), any(), any(), any(), any());
    verify(gitDataClient, never()).createRef(any(), any(), any(), any(), any());
    verify(gitDataClient, never()).createPullRequest(any(), any(), any(), any(), any());
  }

  @Test
  void appliesReplaceEditAndOpensAttributedFixPr() {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    modelReturns(
        """
        {"summary": "Set x to 2", "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "int x = 1;", "replace": "int x = 2;"}
        ], "notes": "double-check the constant"}
        """);

    service.execute(task());

    var tree = ArgumentCaptor.forClass(GitHubGitDataClient.CreateTreeRequest.class);
    verify(gitDataClient).createTree(any(), any(), eq("owner"), eq("repo"), tree.capture());
    assertEquals("basetree", tree.getValue().baseTree());
    assertEquals(1, tree.getValue().tree().size());
    assertEquals("src/Foo.java", tree.getValue().tree().get(0).path());
    assertTrue(tree.getValue().tree().get(0).content().contains("int x = 2;"));
    assertFalse(tree.getValue().tree().get(0).content().contains("int x = 1;"));

    var commit = ArgumentCaptor.forClass(GitHubGitDataClient.CreateCommitRequest.class);
    verify(gitDataClient).createCommit(any(), any(), eq("owner"), eq("repo"), commit.capture());
    assertEquals(List.of(HEAD_SHA), commit.getValue().parents());
    assertEquals(FIXED_COMMIT_MESSAGE, commit.getValue().message());

    var ref = ArgumentCaptor.forClass(GitHubGitDataClient.CreateRefRequest.class);
    verify(gitDataClient).createRef(any(), any(), eq("owner"), eq("repo"), ref.capture());
    assertTrue(ref.getValue().ref().startsWith("refs/heads/" + FixService.BRANCH_PREFIX));
    assertEquals(FIX_COMMIT_SHA, ref.getValue().sha());

    var pr = ArgumentCaptor.forClass(GitHubGitDataClient.CreatePullRequestRequest.class);
    verify(gitDataClient).createPullRequest(any(), any(), eq("owner"), eq("repo"), pr.capture());
    assertEquals("feature-branch", pr.getValue().base());
    assertTrue(pr.getValue().head().startsWith(FixService.BRANCH_PREFIX));
    assertEquals(FIXED_TITLE, pr.getValue().title());
    assertTrue(pr.getValue().body().contains("### Proposed change\nSet x to 2\n"));
    assertTrue(pr.getValue().body().contains("@alice"));
    assertTrue(pr.getValue().body().contains("#7"));
    assertTrue(pr.getValue().body().contains("discussion_r" + ROOT_COMMENT_ID));
    assertTrue(pr.getValue().body().contains(FixService.prDisclaimer(BOT_NAME)));

    assertTrue(threadReply().contains("https://github.com/owner/repo/pull/99"));
  }

  @Test
  void createsNewFileAlongsideReplaceEdit() {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    // The created path must not already exist: GitHub answers its content lookup with a 404.
    when(prClient.getFileContent(
            any(), any(), eq("owner"), eq("repo"), eq("src/FooValidator.java"), eq(HEAD_SHA)))
        .thenThrow(new WebApplicationException(Response.status(404).build()));
    modelReturns(
        """
        {"summary": "Extract validation", "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "int x = 1;", "replace": "int x = FooValidator.DEFAULT;"},
          {"file": "src/FooValidator.java", "operation": "create",
           "search": "", "replace": "public class FooValidator { static final int DEFAULT = 2; }"}
        ], "notes": ""}
        """);

    service.execute(task());

    var tree = ArgumentCaptor.forClass(GitHubGitDataClient.CreateTreeRequest.class);
    verify(gitDataClient).createTree(any(), any(), eq("owner"), eq("repo"), tree.capture());
    assertEquals(2, tree.getValue().tree().size());
    assertEquals("src/FooValidator.java", tree.getValue().tree().get(1).path());
    assertEquals("100644", tree.getValue().tree().get(1).mode());
  }

  @Test
  void writesAnEditedRegularFileAsARegularFile() {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    modelEditsFoo();

    service.execute(task());

    assertEquals("100644", writtenEntry(0).mode());
  }

  @Test
  void keepsTheExecutableBitOfAnEditedFile() {
    findingThreadExists();
    prWithFooFile();
    fooIsStoredWithMode("100755");
    gitDataSucceeds();
    modelEditsFoo();

    service.execute(task());

    assertEquals("100755", writtenEntry(0).mode());
  }

  @Test
  void abandonsAnEditOfALinkInsteadOfRewritingItAsAFile() {
    findingThreadExists();
    prWithFooFile();
    fooIsStoredWithMode("120000");
    modelEditsFoo();

    service.execute(task());

    assertEquals(FixService.modeCheckFailed(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void abandonsAnEditWhenTheTreeDoesNotListTheFile() {
    findingThreadExists();
    prWithFooFile();
    when(prClient.getTree(any(), any(), eq("owner"), eq("repo"), eq(HEAD_SHA), eq("1")))
        .thenReturn(new GitHubPullRequestClient.TreeResponse("basetree", List.of(), true));
    modelEditsFoo();

    service.execute(task());

    assertEquals(FixService.modeCheckFailed(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void abandonsAnEditWhenTheFileModesCannotBeRead() {
    findingThreadExists();
    prWithFooFile();
    when(prClient.getTree(any(), any(), eq("owner"), eq("repo"), eq(HEAD_SHA), eq("1")))
        .thenThrow(new WebApplicationException(Response.status(502).build()));
    modelEditsFoo();

    service.execute(task());

    assertEquals(FixService.modeCheckFailed(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void abandonsAnEditWhenGitHubReturnsNoTree() {
    findingThreadExists();
    prWithFooFile();
    when(prClient.getTree(any(), any(), eq("owner"), eq("repo"), eq(HEAD_SHA), eq("1")))
        .thenReturn(null);
    modelEditsFoo();

    service.execute(task());

    assertEquals(FixService.modeCheckFailed(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void abandonsAnEditWhenTheTreeListsTheFileWithoutAMode() {
    findingThreadExists();
    prWithFooFile();
    fooIsStoredWithMode(null);
    modelEditsFoo();

    service.execute(task());

    assertEquals(FixService.modeCheckFailed(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void readsTheModeOfTheEditedFileFromATreeWithAnEntryWithoutAPath() {
    findingThreadExists();
    prWithFooFile();
    when(prClient.getTree(any(), any(), eq("owner"), eq("repo"), eq(HEAD_SHA), eq("1")))
        .thenReturn(
            new GitHubPullRequestClient.TreeResponse(
                "basetree",
                List.of(
                    new GitHubPullRequestClient.TreeEntry(null, "blob", 40, "120000"),
                    new GitHubPullRequestClient.TreeEntry("src/Foo.java", "blob", 40, "100755")),
                false));
    gitDataSucceeds();
    modelEditsFoo();

    service.execute(task());

    assertEquals("100755", writtenEntry(0).mode());
  }

  @Test
  void readsTheTreeOnceForAFixThatEditsSeveralFiles() {
    findingThreadExists();
    prWithFiles(modified("src/Foo.java"), modified("src/Bar.java"));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    stubFileContent("src/Bar.java", "class Bar {\n  int y = 1;\n}\n");
    when(prClient.getTree(any(), any(), eq("owner"), eq("repo"), eq(HEAD_SHA), eq("1")))
        .thenReturn(
            new GitHubPullRequestClient.TreeResponse(
                "basetree",
                List.of(
                    new GitHubPullRequestClient.TreeEntry("src/Foo.java", "blob", 40, "100644"),
                    new GitHubPullRequestClient.TreeEntry("src/Bar.java", "blob", 40, "100755")),
                false));
    gitDataSucceeds();
    modelReturns(
        """
        {"summary": "Set x and y to 2", "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "int x = 1;", "replace": "int x = 2;"},
          {"file": "src/Bar.java", "operation": "replace",
           "search": "int y = 1;", "replace": "int y = 2;"}
        ], "notes": ""}
        """);

    service.execute(task());

    var tree = ArgumentCaptor.forClass(GitHubGitDataClient.CreateTreeRequest.class);
    verify(gitDataClient).createTree(any(), any(), eq("owner"), eq("repo"), tree.capture());
    assertEquals(2, tree.getValue().tree().size());
    assertEquals("100644", tree.getValue().tree().get(0).mode());
    assertEquals("100755", tree.getValue().tree().get(1).mode());
    verify(prClient).getTree(any(), any(), eq("owner"), eq("repo"), eq(HEAD_SHA), eq("1"));
  }

  @Test
  void repliesForkUnsupportedWithoutTouchingGitData() {
    findingThreadExists();
    prWithHead(new Ref(HEAD_SHA, "feature-branch", new RefRepo("someone-else/fork")));

    service.execute(task());

    assertEquals(FixService.forkUnsupported(BOT_NAME), threadReply());
    verifyNoGitWrites();
    verifyNoInteractions(fixGenerator);
  }

  private GitHubGitDataClient.CreatePullRequestRequest openedPullRequest() {
    var pr = ArgumentCaptor.forClass(GitHubGitDataClient.CreatePullRequestRequest.class);
    verify(gitDataClient).createPullRequest(any(), any(), eq("owner"), eq("repo"), pr.capture());
    return pr.getValue();
  }

  /**
   * The branch a pull request comes from and the path of a file are names its author chooses. The
   * fix PR's body and the reply on the thread post them as names, where nothing is a mention, a
   * reference or a link. Between backticks of its own, a name holding a backtick ended the span and
   * what followed was live.
   */
  @Test
  void theFixPrAndTheReplyPostTheBranchAndTheTouchedFilesAsNames() {
    var branch = "feat/a`@octocat`#5|GH-6";
    var created = "docs/b`@octocat`www.example.invalid`.md";
    findingThreadExists();
    prWithHead(head(branch));
    gitDataSucceeds();
    when(prClient.getFileContent(any(), any(), eq("owner"), eq("repo"), eq(created), eq(HEAD_SHA)))
        .thenThrow(new WebApplicationException(Response.status(404).build()));
    modelReturns(
        """
        {"summary": "Set x to 2", "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "int x = 1;", "replace": "int x = 2;"},
          {"file": "docs/b`@octocat`www.example.invalid`.md", "operation": "create",
           "search": "", "replace": "notes"}
        ], "notes": ""}
        """);

    service.execute(task());

    var body = openedPullRequest().body();
    var postedBranch = MarkdownSafe.codeSpan(branch);
    PostedNames.assertInert(postedBranch);
    assertEquals(branch.replace("`", ""), PostedNames.copied(postedBranch));
    assertTrue(body.contains(")). It targets " + postedBranch + ", so merging it updates #7."));
    assertEquals(
        List.of("- `src/Foo.java`", "- " + MarkdownSafe.codeSpan(created)),
        body.lines().filter(line -> line.startsWith("- ")).toList());
    body.lines().filter(line -> line.startsWith("- ")).forEach(PostedNames::assertInert);
    assertTrue(threadReply().contains(" It targets " + postedBranch + ", so merging it"));
  }

  /**
   * The summary and the notes are the model's text. The summary is posted as one line of prose and
   * the notes as a block of it: a name in them notifies nobody, and neither can write a hidden line
   * of the bot's own or close a block of the page. The declined reply posts the notes the same way.
   */
  @Test
  void theFixPrPostsTheModelsSummaryAndNotesAsProse() {
    var notes =
        "@some-org/team should look.\\n<!-- thrillhousebot:status-body v=1 -->\\n</details>";
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    modelReturns(
        """
        {"summary": "Fix @octocat <!-- hidden --> `x`", "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "int x = 1;", "replace": "int x = 2;"}
        ], "notes": "%s"}
        """
            .formatted(notes));

    service.execute(task());

    var body = openedPullRequest().body();
    assertTrue(
        body.contains(
            "### Proposed change\n"
                + MarkdownSafe.inline("Fix @octocat <!-- hidden --> `x`")
                + "\n"),
        body);
    assertFalse(body.contains("@octocat") || body.contains("@some-org"), body);
    assertFalse(body.contains("<!--") || body.contains("</details>"), body);
    assertTrue(body.contains("should look."), body);
  }

  @Test
  void theDeclinedReplyPostsTheModelsNotesAsProse() {
    findingThreadExists();
    prWithFooFile();
    modelReturns(
        "{\"summary\": \"\", \"edits\": [], \"notes\":"
            + " \"Ask @octocat.\\n<!-- thrillhousebot:status-body v=1 -->\"}");

    service.execute(task());

    var reply = threadReply();
    assertTrue(reply.startsWith("🔧 ThrillhouseBot declined to draft a fix for this finding."));
    assertTrue(reply.contains("Ask "), reply);
    assertFalse(reply.contains("@octocat") || reply.contains("<!--"), reply);
  }

  @Test
  void repliesDeclineWithModelNotesWhenNoEdits() {
    findingThreadExists();
    prWithFooFile();
    modelReturns("{\"summary\": \"\", \"edits\": [], \"notes\": \"Already fixed upstream.\"}");

    service.execute(task());

    var reply = threadReply();
    assertTrue(reply.contains("declined"));
    assertTrue(reply.contains("Already fixed upstream."));
    verifyNoGitWrites();
  }

  /** Edits that cannot be applied to the files the model saw: none is committed. */
  private static Stream<Arguments> editsThatDoNotApply() {
    return Stream.of(
        arguments(
            named(
                "search snippet missing",
                """
                {"file": "src/Foo.java", "operation": "replace",
                 "search": "int y = 9;", "replace": "int y = 2;"}""")),
        arguments(
            named(
                "edit names no file",
                """
                {"operation": "replace", "search": "a", "replace": "b"}""")),
        arguments(
            named(
                "edit targets a file not loaded",
                """
                {"file": "src/Elsewhere.java", "operation": "replace",
                 "search": "a", "replace": "b"}""")),
        arguments(
            named(
                "created path escapes the repo",
                """
                {"file": "../evil.sh", "operation": "create", "search": "", "replace": "x"}""")),
        arguments(
            named(
                "created path climbs out midway",
                """
                {"file": "src/../../evil.sh", "operation": "create", "search": "", \
                "replace": "x"}""")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("editsThatDoNotApply")
  void abortsWhenAnEditDoesNotApply(String edit) {
    findingThreadExists();
    prWithFooFile();
    modelReturns("{\"summary\": \"s\", \"edits\": [\n" + edit + "\n], \"notes\": \"\"}\n");

    service.execute(task());

    assertEquals(FixService.editMismatch(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void abortsWhenSearchSnippetIsAmbiguous() {
    findingThreadExists();
    prWithFooFile();
    stubFileContent("src/Foo.java", "int x = 1;\nint x = 1;\n");
    modelReturns(
        """
        {"summary": "s", "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "int x = 1;", "replace": "int x = 2;"}
        ], "notes": ""}
        """);

    service.execute(task());

    assertEquals(FixService.editMismatch(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void createsFileWhoseNameMerelyContainsTwoDots() {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    when(prClient.getFileContent(
            any(), any(), eq("owner"), eq("repo"), eq("src/notes..draft.md"), eq(HEAD_SHA)))
        .thenThrow(new WebApplicationException(Response.status(404).build()));
    modelReturns(
        """
        {"summary": "s", "edits": [
          {"file": "src/notes..draft.md", "operation": "create", "search": "", "replace": "x"}
        ], "notes": ""}
        """);

    service.execute(task());

    var tree = ArgumentCaptor.forClass(GitHubGitDataClient.CreateTreeRequest.class);
    verify(gitDataClient).createTree(any(), any(), eq("owner"), eq("repo"), tree.capture());
    assertEquals("src/notes..draft.md", tree.getValue().tree().get(0).path());
  }

  @Test
  void rejectsFixTouchingMoreFilesThanConfigured() {
    findingThreadExists();
    prWithFooFile();
    when(fixConfig.maxEditedFiles()).thenReturn(1);
    modelReturns(
        """
        {"summary": "s", "edits": [
          {"file": "src/Foo.java", "operation": "replace", "search": "int x = 1;", "replace": "a"},
          {"file": "src/New.java", "operation": "create", "search": "", "replace": "b"}
        ], "notes": ""}
        """);

    service.execute(task());

    assertTrue(threadReply().contains("limit of 1"));
    verifyNoGitWrites();
  }

  @Test
  void abandonsACreateWhenThePathCheckFailsWithoutA404() {
    assertCreateAbandoned(new WebApplicationException(Response.status(502).build()));
  }

  @Test
  void abandonsACreateWhenThePathCheckFailsOutsideHttp() {
    assertCreateAbandoned(new RuntimeException("connection reset"));
  }

  /** A lookup that fails without saying "not found" must never be read as a free path. */
  private void assertCreateAbandoned(RuntimeException lookupFailure) {
    findingThreadExists();
    prWithFooFile();
    when(prClient.getFileContent(
            any(), any(), eq("owner"), eq("repo"), eq("src/New.java"), eq(HEAD_SHA)))
        .thenThrow(lookupFailure);
    modelReturns(
        """
        {"summary": "s", "edits": [
          {"file": "src/New.java", "operation": "create", "search": "", "replace": "b"}
        ], "notes": ""}
        """);

    service.execute(task());

    assertEquals(FixService.pathCheckFailed(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void countsSeveralEditsOnOneFileAsOneFileAgainstTheCap() {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    when(fixConfig.maxEditedFiles()).thenReturn(1);
    modelReturns(
        """
        {"summary": "s", "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "int x = 1;", "replace": "int x = 2;"},
          {"file": "src/Foo.java", "operation": "replace",
           "search": "public class Foo", "replace": "public final class Foo"}
        ], "notes": ""}
        """);

    service.execute(task());

    var tree = ArgumentCaptor.forClass(GitHubGitDataClient.CreateTreeRequest.class);
    verify(gitDataClient).createTree(any(), any(), eq("owner"), eq("repo"), tree.capture());
    assertEquals(1, tree.getValue().tree().size());
    assertTrue(tree.getValue().tree().get(0).content().contains("public final class Foo"));
    assertTrue(tree.getValue().tree().get(0).content().contains("int x = 2;"));
  }

  @Test
  void saysSoWithoutCallingTheModelWhenTheThreadRootIsNotTheBots() {
    // A /fix that opens its own inline thread: the root is the command itself, typed by a person.
    when(reviewClient.getPullRequestComment(
            any(), any(), eq("owner"), eq("repo"), eq(ROOT_COMMENT_ID)))
        .thenReturn(
            GitHubReviewClient.PullRequestComment.builder(ROOT_COMMENT_ID)
                .path("src/Foo.java")
                .body("/fix")
                .user(new GitHubReviewClient.ReviewResponse.User("alice"))
                .build());

    service.execute(task());

    assertEquals(FixService.notAFinding(BOT_NAME), threadReply());
    verifyNoInteractions(fixGenerator, prClient);
    verifyNoGitWrites();
  }

  @Test
  void saysSoWhenTheThreadRootHasNoAuthor() {
    when(reviewClient.getPullRequestComment(
            any(), any(), eq("owner"), eq("repo"), eq(ROOT_COMMENT_ID)))
        .thenReturn(
            GitHubReviewClient.PullRequestComment.builder(ROOT_COMMENT_ID)
                .path("src/Foo.java")
                .body("orphaned")
                .user(null)
                .build());

    service.execute(task());

    assertEquals(FixService.notAFinding(BOT_NAME), threadReply());
    verifyNoInteractions(fixGenerator);
  }

  @Test
  void repliesPushFailedWhenRefCreationIsRejected() {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    when(gitDataClient.createRef(any(), any(), eq("owner"), eq("repo"), any()))
        .thenThrow(new RuntimeException("403 Resource not accessible by integration"));
    modelReturns(
        """
        {"summary": "s", "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "int x = 1;", "replace": "int x = 2;"}
        ], "notes": ""}
        """);

    service.execute(task());

    assertEquals(FixService.pushFailed(BOT_NAME), threadReply());
    verify(gitDataClient, never()).createPullRequest(any(), any(), any(), any(), any());
  }

  @Test
  void repliesNoThreadWhenFindingCommentCannotBeLoaded() {
    when(reviewClient.getPullRequestComment(
            any(), any(), eq("owner"), eq("repo"), eq(ROOT_COMMENT_ID)))
        .thenThrow(new RuntimeException("404"));

    service.execute(task());

    assertEquals(FixService.noThread(BOT_NAME), threadReply());
    verifyNoGitWrites();
    verifyNoInteractions(fixGenerator);
  }

  @Test
  void repliesGenerationFailedWhenModelThrows() {
    findingThreadExists();
    prWithFooFile();
    when(fixGenerator.generate(any(), any(), any(), any(), any(), any()))
        .thenThrow(new RuntimeException("provider 500"));

    service.execute(task());

    assertEquals(FixService.generationFailed(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  // ---- Pull request and thread loading ----

  private void rootComment(String path, String body, String login) {
    when(reviewClient.getPullRequestComment(
            any(), any(), eq("owner"), eq("repo"), eq(ROOT_COMMENT_ID)))
        .thenReturn(
            GitHubReviewClient.PullRequestComment.builder(ROOT_COMMENT_ID)
                .path(path)
                .body(body)
                .user(new GitHubReviewClient.ReviewResponse.User(login))
                .build());
  }

  private void prWithFiles(FileDiff... files) {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("Title")
                .body("Body")
                .head(head("feature-branch"))
                .base(new Ref("basesha", "main"))
                .build());
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(files));
    when(prClient.getTree(any(), any(), eq("owner"), eq("repo"), eq(HEAD_SHA), eq("1")))
        .thenReturn(
            new GitHubPullRequestClient.TreeResponse(
                "basetree",
                Arrays.stream(files)
                    .map(
                        file ->
                            new GitHubPullRequestClient.TreeEntry(
                                file.filename(), "blob", 40, "100644"))
                    .toList(),
                false));
  }

  private static FileDiff modified(String path) {
    return FileDiff.builder(path)
        .status("modified")
        .additions(1)
        .deletions(1)
        .changes(2)
        .patch(PATCH)
        .build();
  }

  private static final String FOO_FIX =
      """
      {"summary": "Set x to 2", "edits": [
        {"file": "src/Foo.java", "operation": "replace",
         "search": "int x = 1;", "replace": "int x = 2;"}
      ], "notes": ""}
      """;

  /** The {@code index}-th argument of the single generator call. */
  private String generatorArgument(int index) {
    var args = new ArrayList<ArgumentCaptor<String>>();
    for (int i = 0; i < 6; i++) {
      args.add(ArgumentCaptor.forClass(String.class));
    }
    verify(fixGenerator)
        .generate(
            args.get(0).capture(),
            args.get(1).capture(),
            args.get(2).capture(),
            args.get(3).capture(),
            args.get(4).capture(),
            args.get(5).capture());
    return args.get(index).getValue();
  }

  private void assertNoPrDetails(PullRequestDetails details) {
    findingThreadExists();
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7))).thenReturn(details);

    service.execute(task());

    assertEquals(FixService.noPrDetails(BOT_NAME), threadReply());
    verifyNoInteractions(fixGenerator);
  }

  @Test
  void repliesNoPrDetailsWhenThePullRequestCannotBeRead() {
    findingThreadExists();
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenThrow(new RuntimeException("502"));

    service.execute(task());

    assertEquals(FixService.noPrDetails(BOT_NAME), threadReply());
  }

  @Test
  void repliesNoPrDetailsWhenThePullRequestHasNoHead() {
    assertNoPrDetails(
        PullRequestDetails.builder()
            .title("Title")
            .body("Body")
            .head(null)
            .base(new Ref("basesha", "main"))
            .build());
  }

  @Test
  void repliesNoPrDetailsWhenTheHeadHasNoSha() {
    assertNoPrDetails(
        PullRequestDetails.builder()
            .title("Title")
            .body("Body")
            .head(new Ref(" ", "feature-branch"))
            .base(new Ref("basesha", "main"))
            .build());
  }

  @Test
  void repliesNoPrDetailsWhenTheHeadHasNoBranchName() {
    assertNoPrDetails(
        PullRequestDetails.builder()
            .title("Title")
            .body("Body")
            .head(new Ref(HEAD_SHA))
            .base(new Ref("basesha", "main"))
            .build());
  }

  @Test
  void repliesNoThreadWhenGitHubReturnsNoRootComment() {
    service.execute(task());

    assertEquals(FixService.noThread(BOT_NAME), threadReply());
  }

  @Test
  void repliesNoThreadWhenTheRootCommentIsBlank() {
    rootComment("src/Foo.java", "  ", "thrillhousebot[bot]");

    service.execute(task());

    assertEquals(FixService.noThread(BOT_NAME), threadReply());
  }

  @Test
  void aFailedThreadReplyIsLoggedAndNotPropagated() {
    when(reviewClient.replyToReviewComment(any(), any(), any(), any(), anyInt(), anyLong(), any()))
        .thenThrow(new RuntimeException("403"));

    assertDoesNotThrow(() -> service.execute(task()));

    verifyNoInteractions(fixGenerator);
  }

  @Test
  void anUnexpectedFailureRepliesGenerationFailed() {
    findingThreadExists();
    prWithFooFile();
    modelReturns(FOO_FIX);
    when(reviewConfig.fix()).thenThrow(new IllegalStateException("config unavailable"));

    service.execute(task());

    assertEquals(FixService.generationFailed(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void aFailureBeforeAnyCredentialIsSwallowed() {
    when(authClient.getAuthHeader(anyLong(), anyString()))
        .thenThrow(new RuntimeException("no token"));

    assertDoesNotThrow(() -> service.execute(task()));

    verifyNoInteractions(reviewClient, fixGenerator);
  }

  // ---- Fork detection ----

  @Test
  void aHeadInTheSameRepositoryIsNotAForkWhateverItsCase() {
    findingThreadExists();
    prWithHead(new Ref(HEAD_SHA, "feature-branch", new RefRepo("Owner/Repo")));
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(task());

    verify(gitDataClient).createPullRequest(any(), any(), eq("owner"), eq("repo"), any());
  }

  // GitHub gives no head repository for a pull request whose fork was deleted. A head whose
  // repository is not known is not taken for one in this repository.
  static Stream<Arguments> unknownHeadRepositories() {
    return Stream.of(
        arguments(named("no repository", null)),
        arguments(named("a repository with no name", new RefRepo(null))),
        arguments(named("a repository with a blank name", new RefRepo(" "))));
  }

  @ParameterizedTest
  @MethodSource("unknownHeadRepositories")
  void declinesAHeadWhoseRepositoryIsNotKnown(RefRepo headRepo) {
    findingThreadExists();
    prWithHead(new Ref(HEAD_SHA, "feature-branch", headRepo));
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(task());

    assertEquals(FixService.forkUnsupported(BOT_NAME), threadReply());
    verifyNoGitWrites();
    verifyNoInteractions(fixGenerator);
  }

  // ---- File context ----

  @Test
  void repliesNoFileContextWhenGitHubReturnsNoFile() {
    findingThreadExists();
    prWithFiles(modified("src/Foo.java"));

    service.execute(task());

    assertEquals(FixService.noFileContext(BOT_NAME), threadReply());
    verifyNoInteractions(fixGenerator);
  }

  @Test
  void repliesNoFileContextWhenTheFileHasNoContent() {
    findingThreadExists();
    prWithFiles(modified("src/Foo.java"));
    when(prClient.getFileContent(
            any(), any(), eq("owner"), eq("repo"), eq("src/Foo.java"), eq(HEAD_SHA)))
        .thenReturn(new FileContent("Foo.java", "src/Foo.java", null, "base64", 0));

    service.execute(task());

    assertEquals(FixService.noFileContext(BOT_NAME), threadReply());
  }

  @Test
  void repliesNoFileContextWhenTheFileReadFails() {
    findingThreadExists();
    prWithFiles(modified("src/Foo.java"));
    when(prClient.getFileContent(
            any(), any(), eq("owner"), eq("repo"), eq("src/Foo.java"), eq(HEAD_SHA)))
        .thenThrow(new RuntimeException("502"));

    service.execute(task());

    assertEquals(FixService.noFileContext(BOT_NAME), threadReply());
  }

  @Test
  void usesTheChangedFilesAndAnUnknownFileHeaderWhenTheThreadNamesNoPath() {
    rootComment(null, "**🔴 HIGH — x should be 2**", "thrillhousebot[bot]");
    prWithFooFile();
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(
        new FixService.FixTask("owner", "repo", 7, "main", 12345L, "alice", ROOT_COMMENT_ID, null));

    assertTrue(generatorArgument(0).contains("File: (unknown)"));
    assertTrue(generatorArgument(1).contains("### FILE: src/Foo.java"));
  }

  @Test
  void fallsBackToTheCommandsPathWhenTheRootCommentHasNone() {
    rootComment(" ", "**🔴 HIGH — x should be 2**", "thrillhousebot[bot]");
    prWithFooFile();
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(task());

    assertTrue(generatorArgument(0).contains("File: src/Foo.java"));
  }

  @Test
  void leavesRemovedAndOversizedFilesOutOfTheContext() {
    findingThreadExists();
    prWithFiles(
        modified("src/Foo.java"),
        FileDiff.builder("src/Gone.java")
            .status("removed")
            .deletions(1)
            .changes(1)
            .patch(PATCH)
            .build(),
        modified("src/Big.java"));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    stubFileContent("src/Big.java", "x".repeat(40_001));
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(task());

    var context = generatorArgument(1);
    assertTrue(context.contains("### FILE: src/Foo.java"));
    assertFalse(context.contains("src/Gone.java"));
    assertFalse(context.contains("src/Big.java"));
    verify(prClient, never())
        .getFileContent(any(), any(), any(), any(), eq("src/Gone.java"), any());
  }

  @Test
  void stopsLoadingContextAtTheFileCap() {
    findingThreadExists();
    var files = new ArrayList<FileDiff>();
    files.add(modified("src/Foo.java"));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    for (int i = 0; i < 10; i++) {
      files.add(modified("src/F" + i + ".java"));
      stubFileContent("src/F" + i + ".java", "class F" + i + " {}\n");
    }
    prWithFiles(files.toArray(FileDiff[]::new));
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(task());

    // The flagged file plus seven more: eight files in all.
    var context = generatorArgument(1);
    assertTrue(context.contains("### FILE: src/F6.java"));
    assertFalse(context.contains("### FILE: src/F7.java"));
  }

  @Test
  void stopsLoadingContextAtTheCharacterCap() {
    findingThreadExists();
    prWithFiles(
        modified("src/Foo.java"),
        modified("src/A.java"),
        modified("src/B.java"),
        modified("src/C.java"),
        modified("src/D.java"));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    for (var name : List.of("A", "B", "C")) {
      stubFileContent("src/" + name + ".java", "y".repeat(40_000));
    }
    stubFileContent("src/D.java", "class D {}\n");
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(task());

    var context = generatorArgument(1);
    assertTrue(context.contains("### FILE: src/C.java"));
    assertFalse(context.contains("### FILE: src/D.java"));
  }

  // ---- Edits ----

  private void assertEditMismatch(String json) {
    findingThreadExists();
    prWithFooFile();
    modelReturns(json);

    service.execute(task());

    assertEquals(FixService.editMismatch(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void abortsOnAnEditThatCannotBeApplied() {
    assertEditMismatch(
        """
        {"summary": "s", "edits": [
          {"file": "src/Foo.java", "operation": "replace", "search": "", "replace": "x"}
        ], "notes": ""}
        """);
  }

  @Test
  void abortsWhenCreatedPathIsAbsolute() {
    assertEditMismatch(
        """
        {"summary": "s", "edits": [
          {"file": "/etc/New.java", "operation": "create", "search": "", "replace": "b"}
        ], "notes": ""}
        """);
  }

  @Test
  void abortsWhenCreatedPathUsesBackslashes() {
    assertEditMismatch(
        """
        {"summary": "s", "edits": [
          {"file": "src\\\\New.java", "operation": "create", "search": "", "replace": "b"}
        ], "notes": ""}
        """);
  }

  @Test
  void abortsWhenCreatedPathIsAFileTheModelWasShown() {
    assertEditMismatch(
        """
        {"summary": "s", "edits": [
          {"file": "src/Foo.java", "operation": "create", "search": "", "replace": "b"}
        ], "notes": ""}
        """);
  }

  @Test
  void abortsWhenTheSamePathIsCreatedTwice() {
    when(prClient.getFileContent(
            any(), any(), eq("owner"), eq("repo"), eq("src/New.java"), eq(HEAD_SHA)))
        .thenThrow(new WebApplicationException(Response.status(404).build()));

    assertEditMismatch(
        """
        {"summary": "s", "edits": [
          {"file": "src/New.java", "operation": "create", "search": "", "replace": "a"},
          {"file": "src/New.java", "operation": "create", "search": "", "replace": "b"}
        ], "notes": ""}
        """);
  }

  @Test
  void abortsWhenCreatedPathAlreadyExistsOnTheBranch() {
    stubFileContent("src/Existing.java", "class Existing {}\n");

    assertEditMismatch(
        """
        {"summary": "s", "edits": [
          {"file": "src/Existing.java", "operation": "create", "search": "", "replace": "b"}
        ], "notes": ""}
        """);
  }

  private void assertProtectedPathRefused(String editJson) {
    findingThreadExists();
    prWithFooFile();
    modelReturns(
        """
        {"summary": "s", "edits": [%s], "notes": ""}
        """
            .formatted(editJson));

    service.execute(task());

    assertEquals(FixService.protectedPath(BOT_NAME), threadReply());
    verifyNoGitWrites();
  }

  @Test
  void neverCreatesAWorkflow() {
    assertProtectedPathRefused(
        """
        {"file": ".github/workflows/ci.yml", "operation": "create", "search": "", "replace": "on: push"}
        """);
  }

  @Test
  void neverRewritesAFileUnderDotGithubWhateverItsCase() {
    assertProtectedPathRefused(
        """
        {"file": ".GitHub/dependabot.yml", "operation": "replace", "search": "a", "replace": "b"}
        """);
  }

  @Test
  void seesThroughDotAndEmptySegmentsInFrontOfAProtectedPath() {
    assertTrue(FixService.isProtectedPath("./.github/workflows/ci.yml"));
    assertTrue(FixService.isProtectedPath("././.github/dependabot.yml"));
    assertTrue(FixService.isProtectedPath(".github//workflows/ci.yml"));
    assertProtectedPathRefused(
        """
        {"file": "./.github/workflows/ci.yml", "operation": "create", "search": "", "replace": "on: push"}
        """);
  }

  @Test
  void abortsWhenCreatedPathHasADotSegment() {
    assertEditMismatch(
        """
        {"summary": "s", "edits": [
          {"file": "./src/New.java", "operation": "create", "search": "", "replace": "b"}
        ], "notes": ""}
        """);
  }

  @Test
  void abortsWhenCreatedPathHasAnEmptySegment() {
    assertEditMismatch(
        """
        {"summary": "s", "edits": [
          {"file": "src//New.java", "operation": "create", "search": "", "replace": "b"}
        ], "notes": ""}
        """);
  }

  @Test
  void reportsARejectedDispatchInsteadOfThrowing() {
    doThrow(new RejectedExecutionException("shutting down")).when(executor).execute(any());

    assertFalse(service.handle(task()));
    assertFalse(service.declineDisabled(task()));
    verifyNoInteractions(reviewClient);
  }

  @Test
  void neverWritesACodeownersFile() {
    assertTrue(FixService.isProtectedPath("CODEOWNERS"));
    assertTrue(FixService.isProtectedPath("docs/CODEOWNERS"));
    assertFalse(FixService.isProtectedPath("src/CodeOwnersParser.java"));
    assertFalse(FixService.isProtectedPath("src/github/Client.java"));
    assertFalse(FixService.isProtectedPath("src/.github/notes.md"));
    assertFalse(FixService.isProtectedPath("./"));
    assertTrue(FixService.isProtectedPath("./CODEOWNERS"));
    assertProtectedPathRefused(
        """
        {"file": "docs/CODEOWNERS", "operation": "create", "search": "", "replace": "* @someone"}
        """);
  }

  @Test
  void declineDisabledRepliesOnTheThreadOffTheWebhookThread() {
    assertTrue(service.declineDisabled(task()));

    var work = ArgumentCaptor.forClass(Runnable.class);
    verify(executor).execute(work.capture());
    verifyNoInteractions(reviewClient);
    work.getValue().run();

    assertEquals(FixService.disabled(BOT_NAME), threadReply());
    verifyNoInteractions(fixGenerator);
  }

  // ---- Replies and titles ----

  @Test
  void declinesWithoutANotesSectionWhenTheModelGivesNone() {
    findingThreadExists();
    prWithFooFile();
    modelReturns(
        """
        {"summary": "s", "edits": [], "notes": " "}
        """);

    service.execute(task());

    assertEquals("🔧 ThrillhouseBot declined to draft a fix for this finding.", threadReply());
  }

  /** A custom App names itself in its replies on the finding thread. */
  @Test
  void aCustomLoginNamesItselfInItsReplies() {
    service = serviceFor(BotIdentity.of("acme-reviewer[bot]"));

    service.execute(task());

    assertEquals(
        "🔧 Acme-reviewer could not load this finding thread to draft a fix. Please try `/fix`"
            + " again.",
        threadReply());
  }

  /** A custom App names itself in a thread it did not open, which is no finding of its own. */
  @Test
  void aCustomLoginNamesItselfWhenTheThreadIsNoFinding() {
    service = serviceFor(BotIdentity.of("acme-reviewer[bot]"));
    when(reviewClient.getPullRequestComment(
            any(), any(), eq("owner"), eq("repo"), eq(ROOT_COMMENT_ID)))
        .thenReturn(
            GitHubReviewClient.PullRequestComment.builder(ROOT_COMMENT_ID)
                .path("src/Foo.java")
                .body("/fix")
                .user(new GitHubReviewClient.ReviewResponse.User("alice"))
                .build());

    service.execute(task());

    assertEquals(
        "🔧 `/fix` works on a specific finding: reply `/fix` on an Acme-reviewer finding thread"
            + " (an inline review comment the bot opened). This thread was not opened by"
            + " Acme-reviewer, so there is no finding to fix here.",
        threadReply());
  }

  /** A custom App names itself in the fix commit and the fix pull request it opens. */
  @Test
  void aCustomLoginNamesItselfInTheFixItProposes() throws Exception {
    service = serviceFor(BotIdentity.of("acme-reviewer[bot]"));

    var pr = fixPrFor("Set x to 2");

    assertTrue(
        pr.body()
            .startsWith(
                "This PR was opened by Acme-reviewer in response to a `/fix` request by @alice"),
        pr.body());
    assertTrue(
        pr.body()
            .endsWith(
                "> ⚠️ **AI-generated fix.** Acme-reviewer's changes are advisory — review, test,"
                    + " and adjust before merging. Close this PR to discard the proposal."),
        pr.body());
    assertEquals(
        """
        proposed fix for a review finding on pull request #7

        Proposed by Acme-reviewer in response to a /fix request by @alice on owner/repo#7. \
        AI-generated — review before merging.""",
        fixCommitMessage());
  }

  /**
   * The fix commit is plain text that Git keeps as written, so it takes the name as it is; the fix
   * pull request is markdown, so it takes the name escaped.
   */
  @Test
  void theFixCommitKeepsTheNameAndTheFixPullRequestEscapesIt() throws Exception {
    service = serviceFor(BotIdentity.of("acme<x[bot]"));

    var pr = fixPrFor("Set x to 2");

    assertTrue(
        fixCommitMessage().contains("\n\nProposed by Acme<x in response"), fixCommitMessage());
    assertTrue(pr.body().startsWith("This PR was opened by Acme&lt;x in response"), pr.body());
    assertTrue(pr.body().contains("**AI-generated fix.** Acme&lt;x's changes"), pr.body());
  }

  /**
   * Each reply that needs the files or the model's answer names the bot as a sentence of markdown
   * writes it, so a name with an underscore shows as written: one case for each place the service
   * takes the name for such a reply.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("repliesAfterTheFilesLoad")
  void eachReplyEscapesTheUnderscoresOfTheName(
      String path, Consumer<FixServiceTest> arrange, UnaryOperator<String> reply) {
    service = serviceFor(BotIdentity.of("acme_[bot]"));
    findingThreadExists();
    arrange.accept(this);

    service.execute(task());

    assertEquals(reply.apply("Acme\\_"), threadReply());
  }

  static Stream<Arguments> repliesAfterTheFilesLoad() {
    return Stream.of(
        reply("a file that is not UTF-8", FixServiceTest::fooIsNotUtf8, FixService::notUtf8),
        reply(
            "no file loads",
            t -> t.prWithFiles(modified("src/Foo.java")),
            FixService::noFileContext),
        reply(
            "a declined fix",
            FixServiceTest::declinedFix,
            name -> "🔧 " + name + " declined to draft a fix for this finding."),
        reply("a model that fails", FixServiceTest::modelFails, FixService::generationFailed),
        reply(
            "an edit of a file that is not UTF-8",
            FixServiceTest::modelEditsAFileThatIsNotUtf8,
            FixService::notUtf8),
        reply(
            "an edit with no search",
            t -> t.fooAndAnEdit("src/Foo.java", "replace", ""),
            FixService::editMismatch),
        reply(
            "an edit of a protected path",
            t -> t.fooAndAnEdit(".github/workflows/ci.yml", "create", ""),
            FixService::protectedPath),
        reply(
            "an edit of a file not loaded",
            t -> t.fooAndAnEdit("src/Other.java", "replace", "a"),
            FixService::editMismatch),
        reply("a snippet found twice", FixServiceTest::snippetFoundTwice, FixService::editMismatch),
        reply("an edit of a link", t -> t.fooStoredAs("120000"), FixService::modeCheckFailed),
        reply(
            "modes that cannot be read",
            FixServiceTest::modesCannotBeRead,
            FixService::modeCheckFailed),
        reply(
            "an absolute created path",
            t -> t.fooAndAnEdit("/etc/New.java", "create", ""),
            FixService::editMismatch),
        reply(
            "a created path the model was shown",
            t -> t.fooAndAnEdit("src/Foo.java", "create", ""),
            FixService::editMismatch),
        reply(
            "a created path that exists",
            FixServiceTest::createsAPathThatExists,
            FixService::editMismatch),
        reply(
            "a path check refused over HTTP",
            t -> t.createsAPathThatCannotBeChecked(new WebApplicationException(500)),
            FixService::pathCheckFailed),
        reply(
            "a path check that fails outside HTTP",
            t -> t.createsAPathThatCannotBeChecked(new IllegalStateException("connection reset")),
            FixService::pathCheckFailed),
        reply(
            "a fix pull request GitHub refuses",
            FixServiceTest::fixPullRequestRefused,
            FixService::pushFailed),
        reply("a branch GitHub refuses", FixServiceTest::branchRefused, FixService::pushFailed));
  }

  private static Arguments reply(
      String path, Consumer<FixServiceTest> arrange, UnaryOperator<String> reply) {
    return arguments(path, arrange, reply);
  }

  private void fooIsNotUtf8() {
    prWithFooFile();
    stubFileBytes("src/Foo.java", latin1("public class Foo {\n  int x = 1; // café\n}\n"));
  }

  private void declinedFix() {
    prWithFooFile();
    modelReturns(
        """
        {"summary": "s", "edits": [], "notes": ""}
        """);
  }

  private void modelFails() {
    prWithFooFile();
    when(fixGenerator.generate(any(), any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("provider 500"));
  }

  private void modelEditsAFileThatIsNotUtf8() {
    prWithFiles(modified("src/Foo.java"), modified("src/Bar.java"));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    stubFileBytes("src/Bar.java", latin1("class Bar {\n  int y = 1; // café\n}\n"));
    modelEdits("src/Bar.java", "replace", "int y = 1;");
  }

  private void snippetFoundTwice() {
    fooAndAnEdit("src/Foo.java", "replace", "int x = 1;");
    stubFileContent("src/Foo.java", "int x = 1;\nint x = 1;\n");
  }

  private void fooStoredAs(String mode) {
    fooAndAnEdit("src/Foo.java", "replace", "int x = 1;");
    fooIsStoredWithMode(mode);
  }

  private void modesCannotBeRead() {
    fooAndAnEdit("src/Foo.java", "replace", "int x = 1;");
    when(prClient.getTree(any(), any(), eq("owner"), eq("repo"), eq(HEAD_SHA), eq("1")))
        .thenThrow(new WebApplicationException(502));
  }

  private void createsAPathThatExists() {
    fooAndAnEdit("src/Existing.java", "create", "");
    stubFileContent("src/Existing.java", "class Existing {}\n");
  }

  private void createsAPathThatCannotBeChecked(RuntimeException lookupFailure) {
    fooAndAnEdit("src/New.java", "create", "");
    when(prClient.getFileContent(
            any(), any(), eq("owner"), eq("repo"), eq("src/New.java"), eq(HEAD_SHA)))
        .thenThrow(lookupFailure);
  }

  private void fixPullRequestRefused() {
    fooAndAnEdit("src/Foo.java", "replace", "int x = 1;");
    gitDataSucceeds();
    when(gitDataClient.createPullRequest(any(), any(), eq("owner"), eq("repo"), any()))
        .thenThrow(new WebApplicationException(422));
  }

  private void branchRefused() {
    fooAndAnEdit("src/Foo.java", "replace", "int x = 1;");
    gitDataSucceeds();
    when(gitDataClient.createRef(any(), any(), eq("owner"), eq("repo"), any()))
        .thenThrow(new IllegalStateException("403 Resource not accessible by integration"));
  }

  /** A pull request whose only file is {@code src/Foo.java}, and one edit the model answers. */
  private void fooAndAnEdit(String file, String operation, String search) {
    prWithFooFile();
    modelEdits(file, operation, search);
  }

  /** A model that answers one edit of {@code file} that replaces {@code search} with {@code b}. */
  private void modelEdits(String file, String operation, String search) {
    modelReturns(
        """
        {"summary": "s", "edits": [
          {"file": "%s", "operation": "%s", "search": "%s", "replace": "b"}
        ], "notes": ""}
        """
            .formatted(file, operation, search));
  }

  /** The fix pull request's title for any answer: fixed text naming the original pull request. */
  private static final String FIXED_TITLE =
      "🤖 Fix: proposed fix for a review finding on pull request #7";

  /** The fix commit's message for any answer: the same fixed subject over the attribution. */
  private static final String FIXED_COMMIT_MESSAGE =
      """
      proposed fix for a review finding on pull request #7

      Proposed by ThrillhouseBot in response to a /fix request by @alice on owner/repo#7. \
      AI-generated — review before merging.""";

  /** Opens the fix pull request for an answer with {@code summary} and returns it. */
  private GitHubGitDataClient.CreatePullRequestRequest fixPrFor(String summary) throws Exception {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    modelReturns(
        """
        {"summary": %s, "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "int x = 1;", "replace": "int x = 2;"}
        ], "notes": ""}
        """
            .formatted(TestMappers.strict().writeValueAsString(summary)));

    service.execute(task());

    var pr = ArgumentCaptor.forClass(GitHubGitDataClient.CreatePullRequestRequest.class);
    verify(gitDataClient).createPullRequest(any(), any(), eq("owner"), eq("repo"), pr.capture());
    return pr.getValue();
  }

  private String fixCommitMessage() {
    var commit = ArgumentCaptor.forClass(GitHubGitDataClient.CreateCommitRequest.class);
    verify(gitDataClient).createCommit(any(), any(), eq("owner"), eq("repo"), commit.capture());
    return commit.getValue().message();
  }

  /**
   * Summaries a model could write, one per class of text that a plain-text title or commit subject
   * would carry on: GitHub's references and closing keywords, mentions, CI skip tokens, autosquash
   * prefixes, control, direction and zero-width characters, and a long line whose cut falls inside
   * a surrogate pair. Named by class, so a report never shows the text itself.
   */
  private static Stream<Arguments> summariesOfEveryClass() {
    var cases = new ArrayList<Arguments>();
    for (int i = 0; i < PostedNames.HOSTILE.size(); i++) {
      cases.add(arguments(named("hostile name " + i, PostedNames.HOSTILE.get(i))));
    }
    cases.add(arguments(named("empty", "")));
    cases.add(arguments(named("blank", " \t ")));
    cases.add(arguments(named("plain", "Set x to 2")));
    cases.add(arguments(named("closing keyword", "Fixes #12")));
    cases.add(arguments(named("closing keyword with colon", "Closes: #12")));
    cases.add(
        arguments(named("cross-repository closing keyword", "resolves some-org/some-repo#3")));
    cases.add(
        arguments(named("closing keyword with address", "fix https://github.com/o/r/issues/4")));
    cases.add(arguments(named("prefixed reference", "see GH-5")));
    cases.add(arguments(named("mention", "thanks @octocat and @some-org/team")));
    cases.add(arguments(named("ci skip", "[skip ci] tidy")));
    cases.add(arguments(named("ci skip reversed", "tidy [ci skip]")));
    cases.add(arguments(named("actions skip", "[skip actions] tidy")));
    cases.add(arguments(named("no ci", "***NO_CI*** tidy")));
    cases.add(arguments(named("autosquash fixup", "fixup! Set x to 2")));
    cases.add(arguments(named("autosquash squash", "squash! Set x to 2")));
    cases.add(arguments(named("autosquash amend", "amend! Set x to 2")));
    cases.add(arguments(named("control characters", "Set\u0000 x\u0007 to\u001b[31m 2\u007f")));
    cases.add(arguments(named("c1 control", "Set x\u0085 to 2\u009b")));
    cases.add(arguments(named("direction override", "Set x to \u202e2 ot x teS\u202c")));
    cases.add(arguments(named("direction isolate", "Set \u2066x\u2069 to \u200f2")));
    cases.add(arguments(named("zero-width", "Fix\u200bes #\u200d12 \u2060\ufeff")));
    cases.add(arguments(named("surrogate pair at the cut", "a".repeat(68) + "😀 tail")));
    cases.add(arguments(named("long line", "word ".repeat(30))));
    return cases.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("summariesOfEveryClass")
  void titlesAndCommitsTheFixPrWithFixedTextWhateverTheSummary(String summary) throws Exception {
    var pr = fixPrFor(summary);

    assertEquals(FIXED_TITLE, pr.title());
    assertEquals(FIXED_COMMIT_MESSAGE, fixCommitMessage());
  }

  @Test
  void keepsTheModelsSummaryInTheFixPrBodyOnly() throws Exception {
    var pr = fixPrFor("Set x to 2 | see `Foo`");

    assertTrue(
        pr.body().contains("### Proposed change\n" + MarkdownSafe.inline("Set x to 2 | see `Foo`")),
        pr.body());
    assertFalse(pr.title().contains("Set x"), pr.title());
    assertFalse(fixCommitMessage().contains("Set x"));
  }

  @Test
  void keepsALongSummaryWholeInTheFixPrBody() throws Exception {
    var summary = "a".repeat(68) + "😀 tail";

    var body = fixPrFor(summary).body();

    assertTrue(body.contains("### Proposed change\n" + summary + "\n"), body);
  }

  @Test
  void describesTheChangeGenericallyInTheBodyWhenTheModelGivesNoSummary() throws Exception {
    var body = fixPrFor(" ").body();

    assertTrue(body.contains("### Proposed change\nproposed fix for a review finding\n"), body);
  }

  @Test
  void declinesWhenThePullRequestsHeadIsTheDefaultBranch() {
    findingThreadExists();
    prWithHead(head("main"));
    gitDataSucceeds();
    modelEditsFoo();

    service.execute(task());

    verifyNoGitWrites();
    verify(fixGenerator, never()).generate(any(), any(), any(), any(), any(), any());
    assertEquals(
        "🔧 ThrillhouseBot declined to draft a fix for this finding. A fix pull request targets"
            + " this pull request's head branch, which is the repository's default branch, and"
            + " `/fix` does not open one against the default branch.",
        threadReply());
  }

  // With the repository's default branch unknown, nothing tells that the fix pull request's base is
  // not it, so the command declines rather than open one.
  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"  "})
  void declinesWhenTheRepositorysDefaultBranchIsNotKnown(String defaultBranch) {
    findingThreadExists();
    prWithHead(head("feature"));
    gitDataSucceeds();
    modelEditsFoo();

    service.execute(
        new FixService.FixTask(
            "owner", "repo", 7, defaultBranch, 12345L, "alice", ROOT_COMMENT_ID, "src/Foo.java"));

    verifyNoGitWrites();
    verify(fixGenerator, never()).generate(any(), any(), any(), any(), any(), any());
    assertEquals(
        "🔧 ThrillhouseBot declined to draft a fix for this finding. The repository's default"
            + " branch is not known, and `/fix` does not open a pull request without knowing its"
            + " base is not the default branch.",
        threadReply());
  }

  // ---- File encoding and line breaks ----

  /** {@code text} in Latin-1, where "é" is the single byte 0xE9: not valid UTF-8. */
  private static byte[] latin1(String text) {
    return text.getBytes(StandardCharsets.ISO_8859_1);
  }

  @Test
  void refusesAFindingOnAFileThatIsNotUtf8BeforeTheModelCall() {
    findingThreadExists();
    prWithFooFile();
    stubFileBytes("src/Foo.java", latin1("public class Foo {\n  int x = 1; // café\n}\n"));
    gitDataSucceeds();
    modelEditsFoo();

    service.execute(task());

    assertEquals(FixService.notUtf8(BOT_NAME), threadReply());
    verifyNoGitWrites();
    verifyNoInteractions(fixGenerator);
  }

  @Test
  void refusesAnEditToAnotherFileThatIsNotUtf8() {
    findingThreadExists();
    prWithFiles(modified("src/Foo.java"), modified("src/Bar.java"));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    stubFileBytes("src/Bar.java", latin1("class Bar {\n  int y = 1; // café\n}\n"));
    gitDataSucceeds();
    modelReturns(
        """
        {"summary": "Set y to 2", "edits": [
          {"file": "src/Bar.java", "operation": "replace",
           "search": "int y = 1;", "replace": "int y = 2;"}
        ], "notes": ""}
        """);

    service.execute(task());

    assertEquals(FixService.notUtf8(BOT_NAME), threadReply());
    verifyNoGitWrites();
    assertFalse(generatorArgument(1).contains("class Bar"));
  }

  @Test
  void editsAFileWithCrlfLineBreaksAndKeepsThem() {
    findingThreadExists();
    prWithFooFile();
    stubFileContent("src/Foo.java", FOO_CONTENT.replace("\n", "\r\n"));
    gitDataSucceeds();
    modelReturns(
        """
        {"summary": "Set x to 2", "edits": [
          {"file": "src/Foo.java", "operation": "replace",
           "search": "  int x = 1;\\n}", "replace": "  int x = 2;\\n  int y = 3;\\n}"}
        ], "notes": ""}
        """);

    service.execute(task());

    assertFalse(generatorArgument(1).contains("\r"));
    assertEquals(
        "public class Foo {\r\n  int x = 2;\r\n  int y = 3;\r\n}\r\n", writtenEntry(0).content());
  }

  // A file whose line breaks are not all CRLF is edited as it is: only the bytes the edit names
  // change.
  @ParameterizedTest
  @ValueSource(strings = {"a\r\nint x = 1;\nb\n", "a\rb\r\nint x = 1;\r\n"})
  void leavesTheOtherLineBreaksOfAFileWithMixedOnesAsTheyAre(String content) {
    findingThreadExists();
    prWithFooFile();
    stubFileContent("src/Foo.java", content);
    gitDataSucceeds();
    modelEditsFoo();

    service.execute(task());

    assertEquals(content.replace("int x = 1;", "int x = 2;"), writtenEntry(0).content());
  }

  // ---- Closed pull requests and branch cleanup ----

  @ParameterizedTest
  @ValueSource(strings = {"closed", "CLOSED"})
  void declinesAClosedPullRequestBeforeTheModelCall(String state) {
    findingThreadExists();
    prWithFooFile();
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("Title")
                .body("Body")
                .head(head("feature-branch"))
                .base(new Ref("basesha", "main"))
                .changedFiles(1)
                .additions(1)
                .deletions(1)
                .state(state)
                .build());
    gitDataSucceeds();
    modelEditsFoo();

    service.execute(task());

    assertEquals(FixService.CLOSED_PR, threadReply());
    verifyNoGitWrites();
    verifyNoInteractions(fixGenerator);
  }

  @Test
  void fixesAnOpenPullRequest() {
    findingThreadExists();
    prWithFooFile();
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("Title")
                .body("Body")
                .head(head("feature-branch"))
                .base(new Ref("basesha", "main"))
                .changedFiles(1)
                .additions(1)
                .deletions(1)
                .state("open")
                .build());
    gitDataSucceeds();
    modelEditsFoo();

    service.execute(task());

    verify(gitDataClient).createPullRequest(any(), any(), eq("owner"), eq("repo"), any());
  }

  @Test
  void deletesTheBranchWhenThePullRequestCannotBeOpened() {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    when(gitDataClient.createPullRequest(any(), any(), eq("owner"), eq("repo"), any()))
        .thenThrow(new WebApplicationException(422));
    // The client's own check runs, so the name FixService builds has to pass it.
    doCallRealMethod().when(gitDataClient).deleteBotBranch(any(), any(), any(), any(), any());
    modelEditsFoo();

    service.execute(task());

    verify(gitDataClient)
        .deleteBotBranchOnce(any(), any(), eq("owner"), eq("repo"), eq("fix-7-555-abcdef0"));
    assertEquals(FixService.pushFailed(BOT_NAME), threadReply());
  }

  @Test
  void stillRepliesWhenTheBranchCannotBeDeleted() {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    when(gitDataClient.createPullRequest(any(), any(), eq("owner"), eq("repo"), any()))
        .thenThrow(new WebApplicationException(422));
    doThrow(new RuntimeException("500"))
        .when(gitDataClient)
        .deleteBotBranch(any(), any(), any(), any(), any());
    modelEditsFoo();

    try (var log = CapturedLog.of(FixService.class)) {
      service.execute(task());

      // The failed delete is logged where it happens, and the pull request's failure is the one
      // reported: the delete's own failure does not take over the outcome.
      var warnings = log.at(Level.WARNING);
      assertTrue(
          warnings.stream().anyMatch(line -> line.contains("could not delete branch")),
          warnings::toString);
      assertFalse(
          warnings.stream().anyMatch(line -> line.contains("could not push the branch")),
          warnings::toString);
    }
    assertEquals(FixService.pushFailed(BOT_NAME), threadReply());
  }

  @Test
  void deletesNoBranchWhenTheBranchWasNotCreated() {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    when(gitDataClient.createRef(any(), any(), eq("owner"), eq("repo"), any()))
        .thenThrow(new RuntimeException("422"));
    modelEditsFoo();

    service.execute(task());

    verify(gitDataClient, never()).deleteBotBranch(any(), any(), any(), any(), any());
    assertEquals(FixService.pushFailed(BOT_NAME), threadReply());
  }

  @ParameterizedTest
  @MethodSource("ambiguousOpenFailures")
  void leavesTheBranchWhenOpeningThePullRequestIsAmbiguous(RuntimeException failure) {
    findingThreadExists();
    prWithFooFile();
    gitDataSucceeds();
    when(gitDataClient.createPullRequest(any(), any(), eq("owner"), eq("repo"), any()))
        .thenThrow(failure);
    modelEditsFoo();

    service.execute(task());

    verify(gitDataClient, never()).deleteBotBranch(any(), any(), any(), any(), any());
    assertEquals(FixService.pushFailed(BOT_NAME), threadReply());
  }

  static Stream<Named<RuntimeException>> ambiguousOpenFailures() {
    return Stream.of(
        named("timeout", new RuntimeException("timeout")),
        named("redirect", new WebApplicationException(Response.status(302).build())),
        named("server error", new WebApplicationException(Response.status(500).build())));
  }

  // ---- Prompt inputs ----

  // The pull request's title and description and the project's manifests are written by the
  // repository's participants: each reaches the model inside a fence of its own.
  @Test
  void fencesThePullRequestTextAndTheProjectStack() {
    findingThreadExists();
    prWithFooFile();
    when(projectStackResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn("### pom.xml\n<artifactId>demo</artifactId>");
    gitDataSucceeds();
    modelEditsFoo();

    service.execute(task());

    assertFenced(generatorArgument(3), "Title: Title\nDescription:\nBody\n");
    assertFenced(generatorArgument(4), "### pom.xml\n<artifactId>demo</artifactId>");
  }

  private static void assertFenced(String slot, String content) {
    var firstBreak = slot.indexOf('\n');
    var fence = slot.substring(0, firstBreak);
    assertTrue(fence.startsWith(PromptTemplateEscaper.fencePrefix()), slot);
    assertEquals(fence + "\n" + content + "\n" + fence, slot);
  }

  @Test
  void handleRunsOnTheReviewExecutor() {
    assertTrue(service.handle(task()));
    verify(executor).execute(any());
    verifyNoInteractions(reviewClient);
  }

  // ---- Files whose content is withheld (#1959) ----

  /** A pull request that changes Foo and adds the credential files, each readable at the head. */
  private CredentialFiles prWithCredentialFiles() {
    var credentials = new CredentialFiles(1959);
    prWithFiles(credentials.with(modified("src/Foo.java")));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    credentials.contents().forEach(this::stubFileContent);
    return credentials;
  }

  @Test
  void theContentOfAWithheldFileIsNeitherReadNorSentToTheModel() {
    findingThreadExists();
    var credentials = prWithCredentialFiles();
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(task());

    assertTrue(generatorArgument(1).contains("int x = 1;"), "the flagged file is still sent");
    assertTrue(
        generatorArgument(2).contains("### .env (added, +4 -0)\n" + WithheldFiles.SECTION_NOTE),
        generatorArgument(2));
    credentials.assertNoneSentTo(fixGenerator);
    for (var path : credentials.contents().keySet()) {
      verify(prClient, never()).getFileContent(any(), any(), any(), any(), eq(path), any());
    }
  }

  @Test
  void aFixAskedForOnAWithheldFileHasNothingToWorkFrom() {
    var credentials = new CredentialFiles(1959);
    rootComment(CredentialFiles.ENV, "**🔴 HIGH — credential written out**", "thrillhousebot[bot]");
    prWithFiles(credentials.added(CredentialFiles.ENV));
    credentials.contents().forEach(this::stubFileContent);

    service.execute(
        new FixService.FixTask(
            "owner", "repo", 7, "main", 12345L, "alice", ROOT_COMMENT_ID, CredentialFiles.ENV));

    verifyNoInteractions(fixGenerator);
    verifyNoGitWrites();
    verify(prClient, never())
        .getFileContent(any(), any(), any(), any(), eq(CredentialFiles.ENV), any());
  }

  @Test
  void aFileTheRepositoryAddsToTheListIsNotReadEither() {
    findingThreadExists();
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(
            new RepoSettings(List.of(), List.of(), "", null, "x.yml", "", List.of("config/**")));
    prWithFiles(modified("src/Foo.java"), modified("config/secrets.yml"));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    stubFileContent("config/secrets.yml", "token: first-value");
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(task());

    assertFalse(generatorArgument(1).contains("first-value"), generatorArgument(1));
    verify(prClient, never())
        .getFileContent(any(), any(), any(), any(), eq("config/secrets.yml"), any());
  }

  @Test
  void theNewNameOfARenamedWithheldFileIsNotReadEither() {
    findingThreadExists();
    var renamed =
        FileDiff.builder("settings.conf")
            .status("renamed")
            .previousFilename(".env")
            .additions(1)
            .changes(1)
            .patch("@@ -1 +1,2 @@\n KEEP=1\n+API_TOKEN=first-value")
            .build();
    prWithFiles(modified("src/Foo.java"), renamed);
    stubFileContent("src/Foo.java", FOO_CONTENT);
    stubFileContent("settings.conf", "KEEP=1\nAPI_TOKEN=first-value");
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(task());

    assertFalse(generatorArgument(1).contains("first-value"), generatorArgument(1));
    verify(prClient, never())
        .getFileContent(any(), any(), any(), any(), eq("settings.conf"), any());
  }

  @Test
  void theFindingOfAThreadOnAWithheldFileIsSentWithoutItsText() {
    // #1959: a comment posted before the file was on the list can quote its lines.
    rootComment(
        ".env",
        "**🔴 HIGH — Token committed**\n\nThe line `API_TOKEN=first-value` writes out a token.",
        "thrillhousebot[bot]");
    prWithFiles(modified("src/Foo.java"), CredentialFiles.added(".env", "API_TOKEN=first-value"));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(
        new FixService.FixTask(
            "owner", "repo", 7, "main", 12345L, "alice", ROOT_COMMENT_ID, ".env"));

    assertFalse(generatorArgument(0).contains("first-value"), generatorArgument(0));
    assertTrue(generatorArgument(0).contains("File: .env"), generatorArgument(0));
    assertTrue(generatorArgument(0).contains(WithheldFiles.UNNAMED_FINDING), generatorArgument(0));
  }

  @Test
  void aRepositorysListKeptFromAnEarlierReadStillAppliesWhenItsConfigCannotBeRead() {
    findingThreadExists();
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenThrow(new IllegalStateException("config down"));
    when(repoSettingsResolver.afterFailedRead("owner", "repo", 12345L))
        .thenReturn(RepoSettings.EMPTY.withWithheldFiles(List.of("config/**"), false));
    prWithFiles(modified("src/Foo.java"), modified("config/secrets.yml"));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    stubFileContent("config/secrets.yml", "token: first-value");
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(task());

    verify(prClient, never())
        .getFileContent(any(), any(), any(), any(), eq("config/secrets.yml"), any());
  }

  @Test
  void aWithheldFileThePullRequestDoesNotChangeIsNotReadForAThreadOnIt() {
    rootComment(".env", "**🔴 HIGH — Something**\n\nText.", "thrillhousebot[bot]");
    prWithFiles(modified("src/Foo.java"));
    stubFileContent("src/Foo.java", FOO_CONTENT);
    stubFileContent(".env", "API_TOKEN=first-value");
    gitDataSucceeds();
    modelReturns(FOO_FIX);

    service.execute(
        new FixService.FixTask(
            "owner", "repo", 7, "main", 12345L, "alice", ROOT_COMMENT_ID, ".env"));

    verify(prClient, never()).getFileContent(any(), any(), any(), any(), eq(".env"), any());
    assertFalse(generatorArgument(1).contains("first-value"), generatorArgument(1));
  }

  /**
   * A thread on a file renamed from {@code .env}, on a pull request whose files cannot be listed.
   */
  private void threadOnARenamedFileOfAPullRequestThatCannotBeListed() {
    rootComment(
        "settings.conf",
        "**🔴 HIGH — Token committed**\n\n`API_TOKEN=first-value` is a token.",
        "thrillhousebot[bot]");
    prWithFiles(modified("src/Foo.java"));
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenThrow(new IllegalStateException("github down"));
    stubFileContent("settings.conf", "API_TOKEN=first-value");
  }

  private static FixService.FixTask taskOn(String path) {
    return new FixService.FixTask(
        "owner", "repo", 7, "main", 12345L, "alice", ROOT_COMMENT_ID, path);
  }

  @Test
  void withAListInForceAFixIsNotDraftedWhenThePullRequestsFilesCannotBeListed() {
    threadOnARenamedFileOfAPullRequestThatCannotBeListed();

    service.execute(taskOn("settings.conf"));

    assertEquals(FixService.filesNotListed(BOT_NAME), threadReply());
    verifyNoInteractions(fixGenerator);
    verify(prClient, never()).getFileContent(any(), any(), any(), any(), any(), any());
  }

  @Test
  void withNoListAFixGoesOnAsBeforeWhenThePullRequestsFilesCannotBeListed() {
    threadOnARenamedFileOfAPullRequestThatCannotBeListed();
    modelReturns("{\"summary\":\"\",\"edits\":[],\"notes\":\"\"}");

    serviceWith(new ReviewDiffFormatter(List.of(), 5000), BotIdentity.of("thrillhousebot[bot]"))
        .execute(taskOn("settings.conf"));

    assertTrue(generatorArgument(1).contains("first-value"), "the thread's file is read as before");
  }
}
