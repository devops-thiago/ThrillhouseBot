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

import static dev.thiagogonzaga.thrillhousebot.review.ai.AiResults.aiOk;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.verifyNoInteractions;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.PullRequestDetails;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.Ref;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.ProjectStackResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import dev.thiagogonzaga.thrillhousebot.review.ai.DocGenerationParser;
import dev.thiagogonzaga.thrillhousebot.review.ai.DocGenerator;
import dev.thiagogonzaga.thrillhousebot.review.ai.DocGeneratorPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

class DocGenerationServiceTest {

  /** The default logins' name, as the service writes it. */
  private static final String BOT_NAME =
      BrandChrome.proseName(BotIdentity.of("thrillhousebot[bot]"));

  private static final String AUTH = "token gh-abc";
  private static final String HEAD_SHA = "headsha1234567";

  private static final String PATCH =
      """
      @@ -0,0 +1,6 @@
      +public int bar(int x) {
      +  return x * 2;
      +}
      +public int baz(int y) {
      +  return y + 1;
      +}""";

  private static final String WRAP_PATCH =
      """
      @@ -0,0 +1,5 @@
      +public int wrap(
      +    int x,
      +    int y) {
      +  return x + y;
      +}""";

  @Mock private GitHubAuthClient authClient;
  @Mock private GitHubPullRequestClient prClient;
  @Mock private GitHubReviewClient reviewClient;
  @Mock private GitHubCommentClient commentClient;
  @Mock private InstructionsResolver instructionsResolver;
  @Mock private ProjectStackResolver projectStackResolver;
  @Mock private RepoSettingsResolver repoSettingsResolver;
  @Mock private ActiveModelSettings activeModel;
  @Mock private DocGenerator docGenerator;
  @Mock private ThrillhouseConfig config;
  @Mock private ThrillhouseConfig.ReviewConfig reviewConfig;

  private final ReviewDiffFormatter diffFormatter = new ReviewDiffFormatter(List.of(), 5000);
  private final SuggestionFormatter suggestionFormatter = new SuggestionFormatter();
  private final DocGenerationParser parser = new DocGenerationParser(TestMappers.strict());

  private DocGenerationService service;

  @BeforeEach
  void setUp() {
    MockitoAnnotations.openMocks(this);
    when(authClient.getAuthHeader(anyLong(), anyString())).thenReturn(AUTH);
    when(config.review()).thenReturn(reviewConfig);
    when(reviewConfig.maxReviewComments()).thenReturn(50);
    when(reviewConfig.maxAiCalls()).thenReturn(6);
    // Budgeting on with ample room, so a normal PR is a single batch — the same shape the command
    // had before it joined the batching seam.
    when(activeModel.maxInputTokens()).thenReturn(1_000_000);
    when(activeModel.tokenSafetyMargin()).thenReturn(1.0);
    when(activeModel.outputBufferTokens()).thenReturn(0);
    when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(InstructionsResolver.ResolvedInstructions.EMPTY);
    when(projectStackResolver.resolve(any(), any(), any(), anyLong())).thenReturn("");
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(RepoSettings.EMPTY);
    service = serviceWith(diffFormatter);
  }

  /** The service under test, wired around the given formatter. */
  private DocGenerationService serviceWith(ReviewDiffFormatter formatter) {
    return serviceWith(formatter, BotIdentity.of("thrillhousebot[bot]"));
  }

  /** The service under test, wired around the given formatter and bot identity. */
  private DocGenerationService serviceWith(ReviewDiffFormatter formatter, BotIdentity identity) {
    return new DocGenerationService(
        authClient,
        prClient,
        reviewClient,
        commentClient,
        formatter,
        suggestionFormatter,
        instructionsResolver,
        projectStackResolver,
        docGenerator,
        parser,
        repoSettingsResolver,
        new DiffBudgetPlanner(formatter, new TokenCounter(), config, activeModel),
        activeModel,
        config,
        mock(ReviewTokenLedger.class),
        identity);
  }

  /** A per-call budget with exactly {@code diffTokens} of room for diff text. */
  private void budgetWithDiffRoom(int diffTokens) {
    var overhead =
        new TokenCounter()
            .estimateTokens(
                DocGeneratorPrompts.systemPrompt()
                    + DocGeneratorPrompts.userPrompt()
                    + PromptTemplateEscaper.fenceForBudgeting()
                    + "Title"
                    + "Body"
                    + "");
    when(activeModel.maxInputTokens()).thenReturn(overhead + diffTokens);
  }

  /** The diff text of every batch call the generator received, in order. */
  private List<String> diffsSentToGenerator() {
    var diff = ArgumentCaptor.forClass(String.class);
    verify(docGenerator, atLeastOnce()).generate(diff.capture(), any(), any(), any());
    return diff.getAllValues();
  }

  private DocGenerationService.DocTask task() {
    return new DocGenerationService.DocTask("owner", "repo", 7, "main", 12345L);
  }

  private void prWithFiles(FileDiff... files) {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("Title")
                .body("Body")
                .head(new Ref(HEAD_SHA))
                .base(new Ref("basesha"))
                .build());
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(files));
  }

  private static FileDiff fooWithPatch() {
    return FileDiff.builder("src/Foo.java")
        .status("modified")
        .additions(6)
        .changes(6)
        .patch(PATCH)
        .build();
  }

  /** A second changed file, so the planner has something to split into more than one batch. */
  private static FileDiff otherFile() {
    return FileDiff.builder("src/Other.java")
        .status("modified")
        .additions(3)
        .changes(3)
        .patch("@@ -0,0 +1,3 @@\n+public int hop(int n) {\n+  return n;\n+}")
        .build();
  }

  private String postedSummary() {
    var body = ArgumentCaptor.forClass(GitHubCommentClient.CreateCommentRequest.class);
    verify(commentClient)
        .createComment(any(), any(), eq("owner"), eq("repo"), eq(7), body.capture());
    return body.getValue().body();
  }

  private GitHubReviewClient.CreatePullRequestCommentRequest capturedInlineComment() {
    var req = ArgumentCaptor.forClass(GitHubReviewClient.CreatePullRequestCommentRequest.class);
    verify(reviewClient)
        .createPullRequestComment(any(), any(), eq("owner"), eq("repo"), eq(7), req.capture());
    return req.getValue();
  }

  @Test
  void placesASingleLineDocOnTheLineItsDeclarationIsOnWhateverLineTheModelCited() {
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":2,"symbol":"baz(int)",
            "suggestion_old":"public int baz(int y) {",
            "suggestion_new":"/** Adds one. */\npublic int baz(int y) {"}]}
            """));

    service.handle(task());

    assertEquals(4, capturedInlineComment().line());
  }

  @Test
  void skipsASingleLineDocWhoseQuoteDropsTheLinesIndentation() {
    prWithFiles(
        FileDiff.builder("src/Hop.java")
            .status("added")
            .additions(3)
            .changes(3)
            .patch("@@ -0,0 +1,3 @@\n+  public int hop(int n) {\n+    return n;\n+  }")
            .build());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Hop.java","line":1,"symbol":"hop(int)",
            "suggestion_old":"public int hop(int n) {",
            "suggestion_new":"/** Returns n. */\npublic int hop(int n) {"}]}
            """));

    service.handle(task());

    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertEquals(DocGenerationService.couldNotPlace(BOT_NAME), postedSummary());
  }

  @Test
  void postsCommittableSuggestionForChangedSymbol() {
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar(int)",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** Doubles x. */\\npublic int bar(int x) {"}]}
            """));

    service.handle(task());

    var inline = capturedInlineComment();
    assertEquals(HEAD_SHA, inline.commitId());
    assertEquals("src/Foo.java", inline.path());
    assertEquals(1, inline.line());
    assertEquals("RIGHT", inline.side());
    assertTrue(inline.body().contains("```suggestion"), inline.body());
    assertTrue(inline.body().contains("public int bar(int x) {"), inline.body());
    assertTrue(inline.body().contains("bar(int)"), inline.body());
    var summary = postedSummary();
    assertTrue(summary.contains("**1**"));
    assertFalse(summary.contains("were omitted"), summary);
  }

  @Test
  void appendsPartialCoverageDisclosureNamingTheFilesNoBatchCouldCover() {
    // One batch's worth of allowance and room for one file, so the second is left uncovered by the
    // token budget — and named, rather than silently dropped at a line boundary.
    when(reviewConfig.maxAiCalls()).thenReturn(1);
    budgetWithDiffRoom(40);
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar(int)",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** Doubles x. */\\npublic int bar(int x) {"}]}
            """));

    service.handle(task());

    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    var summary = postedSummary();
    assertTrue(summary.contains("**1**"), summary);
    assertTrue(summary.contains("partial coverage"), summary);
    assertTrue(summary.contains("src/Other.java"), summary);
    assertFalse(summary.contains("findings and verdict"), summary);
  }

  @Test
  void postsMultiLineSuggestionAnchoredToTheWholeDeclarationRange() {
    prWithFiles(
        FileDiff.builder("src/Wrap.java")
            .status("added")
            .additions(5)
            .changes(5)
            .patch(WRAP_PATCH)
            .build());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Wrap.java","line":1,"symbol":"wrap",
            "suggestion_old":"public int wrap(\\n    int x,\\n    int y) {",
            "suggestion_new":"/** Adds x and y. */\\npublic int wrap(\\n    int x,\\n    int y) {"}]}
            """));

    service.handle(task());

    var inline = capturedInlineComment();
    assertEquals(3, inline.line());
    assertEquals(1, inline.startLine());
    assertEquals("RIGHT", inline.startSide());
  }

  @Test
  void flagsMultiLineSuggestionThatCannotBeAnchoredWithoutACommittableSuggestion() {
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {\\n  return x * 99;",
            "suggestion_new":"/** Doubles. */\\npublic int bar(int x) {\\n  return x * 99;"}]}
            """));

    service.handle(task());

    var inline = capturedInlineComment();
    assertEquals(1, inline.line());
    assertNull(inline.startLine());
    assertFalse(inline.body().contains("```suggestion"), inline.body());
    assertTrue(inline.body().contains("missing documentation"), inline.body());
    assertTrue(inline.body().contains("bar"), inline.body());
    assertTrue(postedSummary().contains("add manually"), postedSummary());
    assertFalse(
        postedSummary().contains("commit the suggestions you want to keep"), postedSummary());
  }

  @Test
  void anchorsAMultiLineSuggestionByContentWhenTheReportedLineIsOffByOne() {
    var patch =
        """
        @@ -10,0 +11,3 @@
        +public int wrap(
        +    int x,
        +    int y) {
        """;
    prWithFiles(
        FileDiff.builder("src/Wrap.java")
            .status("added")
            .additions(3)
            .changes(3)
            .patch(patch)
            .build());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Wrap.java","line":10,"symbol":"wrap",
            "suggestion_old":"public int wrap(\\n    int x,\\n    int y) {",
            "suggestion_new":"/** Adds x and y. */\\npublic int wrap(\\n    int x,\\n    int y) {"}]}
            """));

    service.handle(task());

    var inline = capturedInlineComment();
    assertEquals(13, inline.line());
    assertEquals(11, inline.startLine());
    assertTrue(inline.body().contains("```suggestion"), inline.body());
  }

  @Test
  void aNoteThatGitHubRejectsIsNotCounted() {
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {\\n  return x * 99;",
            "suggestion_new":"/** d */\\npublic int bar(int x) {\\n  return x * 99;"}]}
            """));
    doThrow(new RuntimeException("422 Unprocessable Entity"))
        .when(reviewClient)
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());

    service.handle(task());

    assertEquals(DocGenerationService.couldNotPlace(BOT_NAME), postedSummary());
  }

  @Test
  void summaryReportsBothCommittableSuggestionsAndNotes() {
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[
              {"file":"src/Foo.java","line":1,"symbol":"bar",
               "suggestion_old":"public int bar(int x) {",
               "suggestion_new":"/** a */\\npublic int bar(int x) {"},
              {"file":"src/Foo.java","line":4,"symbol":"baz",
               "suggestion_old":"public int baz(int y) {\\n  return y + 99;",
               "suggestion_new":"/** b */\\npublic int baz(int y) {\\n  return y + 99;"}]}
            """));

    service.handle(task());

    var summary = postedSummary();
    assertTrue(summary.contains("committable documentation suggestion"), summary);
    assertTrue(summary.contains("add manually"), summary);
  }

  @Test
  void capsAtMaxReviewComments() {
    when(reviewConfig.maxReviewComments()).thenReturn(1);
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[
              {"file":"src/Foo.java","line":1,"symbol":"bar",
               "suggestion_old":"public int bar(int x) {",
               "suggestion_new":"/** a */\\npublic int bar(int x) {"},
              {"file":"src/Foo.java","line":4,"symbol":"baz",
               "suggestion_old":"public int baz(int y) {",
               "suggestion_new":"/** b */\\npublic int baz(int y) {"}]}
            """));

    service.handle(task());

    verify(reviewClient, times(1))
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertTrue(postedSummary().contains("1 more changed symbol"), postedSummary());
    assertTrue(postedSummary().contains("re-run"), postedSummary());
  }

  @Test
  void disclosesCapDropEvenWhenNothingWasPosted() {
    when(reviewConfig.maxReviewComments()).thenReturn(0);
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
             "suggestion_old":"public int bar(int x) {",
             "suggestion_new":"/** a */\\npublic int bar(int x) {"}]}
            """));

    service.handle(task());

    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertTrue(postedSummary().contains("comment cap was reached"), postedSummary());
    assertFalse(postedSummary().contains("could not anchor"), postedSummary());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unpostableSuggestions")
  void doesNotPostSuggestionThatCannotAnchorCleanly(
      String reason, String docsJson, String expectedSummary) {
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any())).thenReturn(aiOk(docsJson));

    service.handle(task());

    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertEquals(expectedSummary, postedSummary());
  }

  static Stream<Arguments> unpostableSuggestions() {
    // A postable doc the anchor resolver cannot place yields COULD_NOT_PLACE — real documentation
    // was generated but did not map onto the diff. A non-postable (malformed) entry never reaches
    // the merged list at all, so the run has no usable docs and reports UNUSABLE_SUGGESTIONS: the
    // force-push wording would misdescribe a reply that carried no anchor, and NOTHING_TO_DOCUMENT
    // would turn a broken reply into a verdict that the code needs no documentation.
    return Stream.of(
        arguments(
            "declaration line is not in the diff",
            """
            {"docs":[{"file":"src/Foo.java","line":99,"symbol":"ghost",
            "suggestion_old":"whatever","suggestion_new":"/** x */\\nwhatever"}]}
            """,
            DocGenerationService.couldNotPlace(BOT_NAME)),
        arguments(
            "multi-line declaration cited far from every hunk",
            """
            {"docs":[{"file":"src/Foo.java","line":99,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {\\n  return x * 2;",
            "suggestion_new":"/** x */\\npublic int bar(int x) {\\n  return x * 2;"}]}
            """,
            DocGenerationService.couldNotPlace(BOT_NAME)),
        arguments(
            "replacement would drop the existing declaration line",
            """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** just a docstring, no code */"}]}
            """,
            DocGenerationService.couldNotPlace(BOT_NAME)),
        arguments(
            "suggestion_new is blank (not postable)",
            """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {","suggestion_new":""}]}
            """,
            DocGenerationService.unusableSuggestions(BOT_NAME)),
        arguments(
            "suggestion_old is omitted (no anchor to verify against)",
            """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"","suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
            """,
            DocGenerationService.unusableSuggestions(BOT_NAME)),
        arguments(
            "file is not part of the diff",
            """
            {"docs":[{"file":"src/Other.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
            """,
            DocGenerationService.couldNotPlace(BOT_NAME)));
  }

  @Test
  void separatesAnUnusableReplyFromAVerdictThatNothingNeedsDocumentation() {
    // The model named two symbols and returned neither a declaration line nor a replacement for
    // them. Reporting NOTHING_TO_DOCUMENT here asserts something about the code — that no changed
    // symbol needs a doc comment — which this run has no basis for: the model found symbols, the
    // reply was just unusable. That conflation is what makes an empty /add-docs run impossible to
    // tell apart from a working one that genuinely had nothing to say.
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
                {"docs":[
                  {"file":"src/Foo.java","line":1,"symbol":"bar","suggestion_old":"",
                   "suggestion_new":""},
                  {"file":"src/Foo.java","line":2,"symbol":"baz","suggestion_old":"",
                   "suggestion_new":""}]}
                """));

    service.handle(task());

    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertNotEquals(DocGenerationService.nothingToDocument(BOT_NAME), postedSummary());
    assertTrue(postedSummary().contains("came back incomplete"), postedSummary());
  }

  @Test
  void reportsNothingToDocumentOnEmptyResult() {
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any())).thenReturn(aiOk("{\"docs\":[]}"));

    service.handle(task());

    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertEquals(DocGenerationService.nothingToDocument(BOT_NAME), postedSummary());
  }

  @Test
  void reportsNoFilesWhenDiffIsEmpty() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("Title")
                .body("Body")
                .head(new Ref(HEAD_SHA))
                .base(new Ref("basesha"))
                .build());
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of());

    service.handle(task());

    assertEquals(DocGenerationService.noFiles(BOT_NAME), postedSummary());
    verifyNoInteractions(docGenerator);
  }

  /** A custom App names itself in the notice of a pull request it could not load. */
  @Test
  void aCustomLoginNamesItselfWhenThePullRequestCannotBeLoaded() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenThrow(new RuntimeException("404"));

    serviceWith(diffFormatter, BotIdentity.of("acme-reviewer[bot]")).handle(task());

    assertEquals(
        "📝 Acme-reviewer could not load this pull request to generate documentation. Please try"
            + " `/add-docs` again.",
        postedSummary());
  }

  /** A custom App names itself in the summary of the documentation it suggested. */
  @Test
  void aCustomLoginNamesItselfInTheSummary() {
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":2,"symbol":"baz(int)",
            "suggestion_old":"public int baz(int y) {",
            "suggestion_new":"/** Adds one. */\npublic int baz(int y) {"}]}
            """));

    serviceWith(diffFormatter, BotIdentity.of("acme-reviewer[bot]")).handle(task());

    assertTrue(
        postedSummary()
            .startsWith("📝 Acme-reviewer added **1** documentation suggestion(s) for changed"),
        postedSummary());
  }

  @Test
  void reportsWhenPullRequestCannotBeLoaded() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenThrow(new RuntimeException("404"));

    service.handle(task());

    assertEquals(DocGenerationService.noPrDetails(BOT_NAME), postedSummary());
    verifyNoInteractions(docGenerator);
  }

  @Test
  void reportsFailureWhenGenerationThrows() {
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any())).thenThrow(new RuntimeException("boom"));

    service.handle(task());

    assertEquals(DocGenerationService.generationFailed(BOT_NAME), postedSummary());
    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void reportsFailureWhenBatchPlanningThrows() {
    // Planning stays inside the command's own handler so a planner failure still surfaces the
    // failure notice to the maintainer rather than only a log line.
    var throwingFormatter = mock(ReviewDiffFormatter.class);
    when(throwingFormatter.withheld(any())).thenReturn(WithheldFiles.Globs.NONE);
    var foo = fooWithPatch();
    when(throwingFormatter.reviewableFiles(anyList())).thenReturn(List.of(foo));
    when(throwingFormatter.formatFileSection(any(), anySet()))
        .thenThrow(new RuntimeException("formatter boom"));
    var throwingService = serviceWith(throwingFormatter);
    prWithFiles(foo);

    throwingService.handle(task());

    assertEquals(DocGenerationService.generationFailed(BOT_NAME), postedSummary());
    verifyNoInteractions(docGenerator);
    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void swallowsUnexpectedFailures() {
    when(authClient.getAuthHeader(anyLong(), anyString()))
        .thenThrow(new RuntimeException("auth down"));

    assertDoesNotThrow(() -> service.handle(task()));
    verifyNoInteractions(commentClient);
  }

  @Test
  void feedsRepositoryInstructionsAndProjectStackIntoThePrompt() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("Add cache")
                .body("Speeds up reads")
                .head(new Ref(HEAD_SHA))
                .base(new Ref("b"))
                .build());
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(fooWithPatch()));
    when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(
            new InstructionsResolver.ResolvedInstructions(
                "Use British spelling.", ".github/thrillhousebot.md"));
    when(projectStackResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn("Maven artifacts: quarkus-core");
    when(docGenerator.generate(any(), any(), any(), any())).thenReturn(aiOk("{\"docs\":[]}"));

    service.handle(task());

    verify(docGenerator)
        .generate(
            any(),
            contains("Add cache"),
            contains("Maven artifacts: quarkus-core"),
            contains("Project-Specific Instructions"));
  }

  @Test
  void continuesWhenProjectStackResolutionFails() {
    prWithFiles(fooWithPatch());
    when(projectStackResolver.resolve(any(), any(), any(), anyLong()))
        .thenThrow(new RuntimeException("stack down"));
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
            """));

    service.handle(task());

    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertTrue(postedSummary().contains("**1**"));
  }

  @Test
  void continuesWhenInstructionsResolutionFails() {
    prWithFiles(fooWithPatch());
    when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
        .thenThrow(new RuntimeException("instructions down"));
    when(docGenerator.generate(any(), any(), any(), any())).thenReturn(aiOk("{\"docs\":[]}"));

    service.handle(task());

    assertEquals(DocGenerationService.nothingToDocument(BOT_NAME), postedSummary());
  }

  @Test
  void handlesPullRequestWithNoTitleOrBody() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title(null)
                .body(null)
                .head(new Ref(HEAD_SHA))
                .base(new Ref("base"))
                .build());
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(fooWithPatch()));
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
            """));

    service.handle(task());

    verify(docGenerator).generate(any(), eq(""), any(), any());
    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void reportsWhenHeadIsMissing() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("T")
                .body("B")
                .head(null)
                .base(new Ref("base"))
                .build());

    service.handle(task());

    assertEquals(DocGenerationService.noPrDetails(BOT_NAME), postedSummary());
    verifyNoInteractions(docGenerator);
  }

  @Test
  void reportsWhenHeadShaIsBlank() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("T")
                .body("B")
                .head(new Ref(" "))
                .base(new Ref("base"))
                .build());

    service.handle(task());

    assertEquals(DocGenerationService.noPrDetails(BOT_NAME), postedSummary());
    verifyNoInteractions(docGenerator);
  }

  @Test
  void reportsNoFilesWhenFileFetchFails() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("T")
                .body("B")
                .head(new Ref(HEAD_SHA))
                .base(new Ref("base"))
                .build());
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenThrow(new RuntimeException("files down"));

    service.handle(task());

    assertEquals(DocGenerationService.noFiles(BOT_NAME), postedSummary());
    verifyNoInteractions(docGenerator);
  }

  @Test
  void reportsNoFilesWhenFileListIsNull() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("T")
                .body("B")
                .head(new Ref(HEAD_SHA))
                .base(new Ref("base"))
                .build());
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(null);

    service.handle(task());

    assertEquals(DocGenerationService.noFiles(BOT_NAME), postedSummary());
  }

  @Test
  void skipsSuggestionRejectedByGitHub() {
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
            """));
    when(reviewClient.createPullRequestComment(any(), any(), any(), any(), anyInt(), any()))
        .thenThrow(new RuntimeException("422 line outside diff"));

    service.handle(task());

    assertEquals(DocGenerationService.couldNotPlace(BOT_NAME), postedSummary());
  }

  @Test
  void handlesBlankTitleAndBody() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("  ")
                .body("  ")
                .head(new Ref(HEAD_SHA))
                .base(new Ref("base"))
                .build());
    when(prClient.getPullRequestFiles(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(fooWithPatch()));
    when(docGenerator.generate(any(), any(), any(), any())).thenReturn(aiOk("{\"docs\":[]}"));

    service.handle(task());

    verify(docGenerator).generate(any(), eq(""), any(), any());
  }

  @Test
  void reportsWhenHeadShaIsNull() {
    when(prClient.getPullRequest(any(), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(
            PullRequestDetails.builder()
                .title("T")
                .body("B")
                .head(new Ref((String) null))
                .base(new Ref("base"))
                .build());

    service.handle(task());

    assertEquals(DocGenerationService.noPrDetails(BOT_NAME), postedSummary());
    verifyNoInteractions(docGenerator);
  }

  @Test
  void ignoresChangedFilesThatCarryNoPatch() {
    prWithFiles(
        fooWithPatch(),
        FileDiff.builder("src/Binary.bin").status("modified").build(),
        FileDiff.builder("src/Empty.java").status("modified").patch("  ").build());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
            """));

    service.handle(task());

    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertTrue(postedSummary().contains("**1**"));
  }

  /** The doc the model returns for {@code src/Other.java}, anchored to its declaration line. */
  private static final String DOC_FOR_OTHER =
      """
      {"docs":[{"file":"src/Other.java","line":1,"symbol":"hop(int)",
      "suggestion_old":"public int hop(int n) {",
      "suggestion_new":"/** Hops. */\\npublic int hop(int n) {"}]}
      """;

  @Test
  void postsNoSuggestionForAFileOnlyThePerRepoIgnorePatternExcludes() {
    // src/Other.java is reviewable under the global ignore list (which is empty here) and is
    // excluded only by the pattern the repository declared for itself. This command posts
    // committable edits, so an ignored path must reach neither a batch nor the anchor resolver.
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(
            new RepoSettings(List.of("src/Other.java"), List.of(), ".github/thrillhousebot.yml"));
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any())).thenReturn(aiOk(DOC_FOR_OTHER));

    service.handle(task());

    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertEquals(DocGenerationService.couldNotPlace(BOT_NAME), postedSummary());
    var sent = String.join("\n", diffsSentToGenerator());
    assertFalse(sent.contains("src/Other.java"), "the ignored file must not reach a batch");
    assertTrue(sent.contains("src/Foo.java"), "the in-scope file must still reach a batch");
  }

  @Test
  void keepsTheGlobalIgnoreListWorkingForARepositoryWithNoOwnSettings() {
    // No .github/thrillhousebot.yml: the effective ignore set must still be exactly the global
    // list — the per-repo patterns are additive, never a replacement for it.
    var globallyIgnoring = new ReviewDiffFormatter(List.of("**/*.md"), 5000);
    var globalService = serviceWith(globallyIgnoring);
    prWithFiles(
        fooWithPatch(),
        FileDiff.builder("docs/README.md")
            .status("modified")
            .additions(1)
            .changes(1)
            .patch("@@\n+hi")
            .build());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
            """));

    globalService.handle(task());

    var sent = String.join("\n", diffsSentToGenerator());
    assertFalse(sent.contains("docs/README.md"), sent);
    assertTrue(sent.contains("src/Foo.java"), sent);
    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertTrue(postedSummary().contains("**1**"), postedSummary());
  }

  @Test
  void documentsFilesThatTheLineCapWouldHaveDroppedEntirely() {
    // The point of the change: coverage is planned over the whole file list, so a file past the
    // max-diff-lines boundary still reaches a model instead of falling off the end of a
    // line-capped render with only a footnote to show for it.
    var tinyLineCap = new ReviewDiffFormatter(List.of(), 8);
    var cappedService = serviceWith(tinyLineCap);
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any())).thenReturn(aiOk(DOC_FOR_OTHER));

    cappedService.handle(task());

    var sent = String.join("\n", diffsSentToGenerator());
    assertTrue(sent.contains("public int hop(int n) {"), sent);
    assertFalse(sent.contains("patch truncated"), sent);
    var inline = capturedInlineComment();
    assertEquals("src/Other.java", inline.path());
    assertTrue(inline.body().contains("```suggestion"), inline.body());
    assertFalse(postedSummary().contains("partial coverage"), postedSummary());
  }

  @Test
  void plansOneBatchPerSliceOfTheChangeSetRatherThanOneCallOverTheWholeRender() {
    budgetWithDiffRoom(40);
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any())).thenReturn(aiOk("{\"docs\":[]}"));

    service.handle(task());

    var sent = diffsSentToGenerator();
    assertEquals(2, sent.size(), sent.toString());
    // Each batch carries its own slice: asserting only that the slices *contain* their file would
    // also pass if every call were handed the whole-PR render, which is what this replaces.
    assertTrue(sent.get(0).contains("src/Foo.java"), sent.get(0));
    assertFalse(sent.get(0).contains("src/Other.java"), sent.get(0));
    assertTrue(sent.get(1).contains("src/Other.java"), sent.get(1));
    assertFalse(sent.get(1).contains("src/Foo.java"), sent.get(1));
  }

  @Test
  void keepsTheGuardsAcrossBatchesSoOnlyTheAnchorableDocIsPosted() {
    // The anchor and declaration-retention guards run over the merged docs of every batch, not one
    // batch's: a second batch must not be able to slip past them.
    budgetWithDiffRoom(40);
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
            """))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Other.java","line":1,"symbol":"hop",
            "suggestion_old":"public int hop(int n) {",
            "suggestion_new":"/** just a docstring, no code */"}]}
            """));

    service.handle(task());

    var inline = capturedInlineComment();
    assertEquals("src/Foo.java", inline.path());
    assertTrue(postedSummary().contains("**1**"), postedSummary());
  }

  @Test
  void keepsTheCommentCapOverTheDocsMergedFromEveryBatch() {
    when(reviewConfig.maxReviewComments()).thenReturn(1);
    budgetWithDiffRoom(40);
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
            """))
        .thenReturn(aiOk(DOC_FOR_OTHER));

    service.handle(task());

    verify(reviewClient, times(1))
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertTrue(postedSummary().contains("1 more changed symbol"), postedSummary());
  }

  @Test
  void reportsTheBudgetRatherThanAVerdictWhenNoFileFitsABatch() {
    // Going quiet would hide a misconfigured budget, and NOTHING_TO_DOCUMENT here would be a
    // verdict on code the model never read.
    when(activeModel.maxInputTokens()).thenReturn(10);
    prWithFiles(fooWithPatch(), otherFile());

    service.handle(task());

    verifyNoInteractions(docGenerator);
    var summary = postedSummary();
    assertTrue(summary.startsWith(DocGenerationService.notCovered(BOT_NAME)), summary);
    assertTrue(summary.contains("src/Foo.java"), summary);
    assertTrue(summary.contains("src/Other.java"), summary);
  }

  @Test
  void keepsTheDocsFromTheBatchesThatSucceededWhenOneBatchFails() {
    budgetWithDiffRoom(40);
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              if (call.<String>getArgument(0).contains("src/Other.java")) {
                throw new RuntimeException("model down");
              }
              return aiOk(
                  """
                  {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
                  "suggestion_old":"public int bar(int x) {",
                  "suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
                  """);
            });

    service.handle(task());

    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertTrue(postedSummary().contains("Partial pass"), postedSummary());
  }

  /** The doc the model returns for {@code src/Foo.java}, anchored to its declaration line. */
  private static final String DOC_FOR_FOO =
      """
      {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar(int)",
      "suggestion_old":"public int bar(int x) {",
      "suggestion_new":"/** Doubles x. */\\npublic int bar(int x) {"}]}
      """;

  @Test
  void postsOneCommentWhenTwoBatchesBothDocumentTheSameDeclaration() {
    // Batches hold disjoint files, but a model can still document a file it only saw named in
    // another batch's context. Two comments on one declaration line would be noise on the PR, so
    // the merge across batches is keyed on file:line.
    budgetWithDiffRoom(40);
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any())).thenReturn(aiOk(DOC_FOR_FOO));

    service.handle(task());

    assertEquals(2, diffsSentToGenerator().size(), "both batches must have been called");
    verify(reviewClient, times(1))
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    var summary = postedSummary();
    assertTrue(summary.contains("**1**"), summary);
    assertFalse(summary.contains("**2**"), summary);
  }

  @Test
  void skipsABatchWhoseResponseWillNotParseAndKeepsTheOthers() {
    // A batch whose reply is not usable JSON is skipped like a failed call: the batches that did
    // parse still cover most of the PR, and the loss is disclosed rather than failing the run.
    budgetWithDiffRoom(40);
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenAnswer(
            call ->
                aiOk(
                    call.<String>getArgument(0).contains("src/Other.java")
                        ? "Sure! Here are the docs I came up with."
                        : DOC_FOR_FOO));

    service.handle(task());

    var inline = capturedInlineComment();
    assertEquals("src/Foo.java", inline.path());
    var summary = postedSummary();
    assertTrue(summary.contains("**1**"), summary);
    assertTrue(summary.contains("Partial pass"), summary);
    assertTrue(summary.contains("1 batch(es) of this PR could not be analyzed"), summary);
  }

  @Test
  void reportsFailureWhenNoBatchResponseWillParse() {
    // Nothing was salvaged from any batch, so the run has no partial result to present — the
    // maintainer gets the failure notice rather than a "nothing to document" verdict.
    budgetWithDiffRoom(40);
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(aiOk("I could not do that."));

    service.handle(task());

    assertEquals(DocGenerationService.generationFailed(BOT_NAME), postedSummary());
    verify(reviewClient, never())
        .createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
  }

  @Test
  void reportsNoFilesWhenEveryChangedFileIsOutOfScopeForTheRepository() {
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(
            new RepoSettings(
                List.of("src/Foo.java", "src/Other.java"),
                List.of(),
                ".github/thrillhousebot.yml"));
    prWithFiles(fooWithPatch(), otherFile());

    service.handle(task());

    assertEquals(DocGenerationService.noFiles(BOT_NAME), postedSummary());
    verifyNoInteractions(docGenerator);
  }

  @Test
  void postsTheValidDocWhenAnEarlierEntryInTheSameBatchOmitsItsFile() {
    // A reply that omits "file" on one entry leaves that field null; the cross-batch merge must
    // consult isPostable() before keying on file:line, or the .strip() throws an NPE that the outer
    // catch swallows with only a log line — losing every valid entry in the same reply and posting
    // no comment at all. The malformed entry is dropped; the valid one is still posted.
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[
              {"line":1,"symbol":"bar",
               "suggestion_old":"public int bar(int x) {",
               "suggestion_new":"/** a */\\npublic int bar(int x) {"},
              {"file":"src/Foo.java","line":4,"symbol":"baz",
               "suggestion_old":"public int baz(int y) {",
               "suggestion_new":"/** b */\\npublic int baz(int y) {"}]}
            """));

    service.handle(task());

    var inline = capturedInlineComment();
    assertEquals("src/Foo.java", inline.path());
    assertEquals(4, inline.line());
    assertTrue(inline.body().contains("```suggestion"), inline.body());
    assertTrue(postedSummary().contains("**1**"), postedSummary());
  }

  @Test
  void aNonPostableEntryDoesNotConsumeTheDedupeKeyForALaterBatchsValidOne() {
    // A non-postable doc for a declaration line must not reach the dedupe set: if it did, it would
    // consume file:line and block a later batch's postable suggestion for the same declaration, and
    // it would itself land in the merged list, making the summary report COULD_NOT_PLACE for a
    // reply that was simply malformed. isPostable() gates the key, so the valid one still posts.
    budgetWithDiffRoom(40);
    prWithFiles(fooWithPatch(), otherFile());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {","suggestion_new":""}]}
            """))
        .thenReturn(aiOk(DOC_FOR_FOO));

    service.handle(task());

    var inline = capturedInlineComment();
    assertEquals("src/Foo.java", inline.path());
    assertEquals(1, inline.line());
    var summary = postedSummary();
    assertTrue(summary.contains("**1**"), summary);
    assertNotEquals(DocGenerationService.couldNotPlace(BOT_NAME), summary);
  }

  @Test
  void continuesWithTheGlobalIgnoreListWhenRepositorySettingsCannotBeResolved() {
    // The SoftLoaders contract: a failure in the new resolution path degrades to the previous
    // behaviour rather than failing the command.
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenThrow(new RuntimeException("repo config down"));
    prWithFiles(fooWithPatch());
    when(docGenerator.generate(any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"docs":[{"file":"src/Foo.java","line":1,"symbol":"bar",
            "suggestion_old":"public int bar(int x) {",
            "suggestion_new":"/** d */\\npublic int bar(int x) {"}]}
            """));

    service.handle(task());

    verify(reviewClient).createPullRequestComment(any(), any(), any(), any(), anyInt(), any());
    assertTrue(postedSummary().contains("**1**"), postedSummary());
  }

  @Test
  void theContentOfAWithheldFileIsNotSentToTheGenerator() {
    // #1959: the call gets the path and a note for each credential file, and the other file whole.
    var credentials = new CredentialFiles(1959);
    prWithFiles(credentials.with(fooWithPatch()));
    when(docGenerator.generate(any(), any(), any(), any())).thenReturn(aiOk("{\"docs\":[]}"));

    serviceWith(CredentialFiles.formatter()).handle(task());

    var diff = diffsSentToGenerator().getFirst();
    assertTrue(diff.contains("### .env (added, +4 -0)\n" + WithheldFiles.SECTION_NOTE), diff);
    credentials.assertNoneSentTo(docGenerator);
  }

  @Test
  void aPullRequestOfOnlyWithheldFilesHasNothingToDocument() {
    prWithFiles(new CredentialFiles(1959).added().toArray(FileDiff[]::new));

    serviceWith(CredentialFiles.formatter()).handle(task());

    verifyNoInteractions(docGenerator);
    assertEquals(DocGenerationService.noFiles(BOT_NAME), postedSummary());
  }
}
