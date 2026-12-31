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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSessionPersistence;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.PullRequestDetails;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver.ResolvedInstructions;
import dev.thiagogonzaga.thrillhousebot.github.ProjectStackResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettingsResolver;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import dev.thiagogonzaga.thrillhousebot.review.ai.UnitTestAssistant;
import dev.thiagogonzaga.thrillhousebot.review.ai.UnitTestAssistantPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.UnitTestGenerationParser;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class UnitTestGeneratorTest {

  /** The default logins' name, as the generator writes it. */
  private static final String BOT_NAME =
      BrandChrome.proseName(BotIdentity.of("thrillhousebot[bot]"));

  private static final String AUTH = "token gh-abc";

  private static final String ONE_TEST =
      """
      {
        "tests": [
          {
            "path": "src/test/java/com/example/FooTest.java",
            "language": "java",
            "covers": "Foo.bar(int) rejects a negative amount",
            "code": "class FooTest {\\n  @Test\\n  void rejects() {}\\n}"
          }
        ],
        "notes": ""
      }
      """;

  /** A second file, so the planner has something to split into more than one batch. */
  private static final String OTHER_PATCH =
      """
      @@ -0,0 +1,3 @@
      +int retries = 0;
      +while (retries < 3) { call(); }
      +log.info("done");""";

  @Mock private GitHubPullRequestClient prClient;
  @Mock private InstructionsResolver instructionsResolver;
  @Mock private RepoSettingsResolver repoSettingsResolver;
  @Mock private ProjectStackResolver projectStackResolver;
  @Mock private ActiveModelSettings activeModel;
  @Mock private ThrillhouseConfig config;
  @Mock private ThrillhouseConfig.ReviewConfig reviewConfig;
  @Mock private UnitTestAssistant testAssistant;
  @Mock private ReviewSessionPersistence sessionPersistence;

  private final ReviewDiffFormatter diffFormatter = new ReviewDiffFormatter(List.of(), 5000);

  private UnitTestGenerator generator;

  @BeforeEach
  void setUp() {
    lenient().when(config.review()).thenReturn(reviewConfig);
    lenient().when(reviewConfig.maxAiCalls()).thenReturn(6);
    // Default: budgeting on with ample room, so a normal PR is a single batch — the same shape
    // the command had before batching.
    lenient().when(activeModel.maxInputTokens()).thenReturn(1_000_000);
    lenient().when(activeModel.tokenSafetyMargin()).thenReturn(1.0);
    lenient().when(activeModel.outputBufferTokens()).thenReturn(0);
    lenient()
        .when(instructionsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(ResolvedInstructions.EMPTY);
    lenient()
        .when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(RepoSettings.EMPTY);
    lenient().when(projectStackResolver.resolve(any(), any(), any(), anyLong())).thenReturn("");
    lenient()
        .when(sessionPersistence.findAllPriorAiResponseJsons(any(), anyInt(), anyLong()))
        .thenReturn(List.of());
    generator = generatorWith(BotIdentity.of("thrillhousebot[bot]"));
  }

  private UnitTestGenerator generatorWith(BotIdentity botIdentity) {
    return generatorWith(diffFormatter, botIdentity);
  }

  private UnitTestGenerator generatorWith(ReviewDiffFormatter formatter, BotIdentity botIdentity) {
    return new UnitTestGenerator(
        prClient,
        formatter,
        instructionsResolver,
        repoSettingsResolver,
        new DiffBudgetPlanner(formatter, new TokenCounter(), config, activeModel),
        activeModel,
        config,
        projectStackResolver,
        testAssistant,
        new UnitTestGenerationParser(TestMappers.strict()),
        new SuggestionFormatter(),
        sessionPersistence,
        new FollowUpAnalyzer(TestMappers.strict()),
        mock(ReviewTokenLedger.class),
        botIdentity);
  }

  private static FileDiff foo() {
    return FileDiff.builder("src/Foo.java")
        .status("modified")
        .additions(3)
        .changes(3)
        .patch("@@ -0,0 +1,3 @@\n+a;\n+b;\n+c;")
        .build();
  }

  private static FileDiff otherFile() {
    return FileDiff.builder("src/Other.java")
        .status("modified")
        .additions(3)
        .changes(3)
        .patch(OTHER_PATCH)
        .build();
  }

  /** A PR whose changed files are the given ones. */
  private void prWithFiles(FileDiff... files) {
    when(prClient.getPullRequestFiles(eq(AUTH), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(List.of(files));
  }

  /** The default single-file PR the rendering tests use. */
  private void diffReturns() {
    prWithFiles(foo());
  }

  /** A per-call budget with exactly {@code diffTokens} of room for diff text. */
  private void budgetWithDiffRoom(int diffTokens) {
    var overhead =
        new TokenCounter()
            .estimateTokens(
                UnitTestAssistantPrompts.systemPrompt()
                    + UnitTestAssistantPrompts.userPrompt()
                    + PromptTemplateEscaper.fenceForBudgeting()
                    + "title"
                    + "body"
                    + "");
    when(activeModel.maxInputTokens()).thenReturn(overhead + diffTokens);
  }

  private void prDetails() {
    when(prClient.getPullRequest(eq(AUTH), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(PullRequestDetails.builder().title("title").body("body").build());
  }

  private String generate() {
    return generator.generate("owner", "repo", 7, "main", 12345L, TestScopes.REPOSITORY_ID, AUTH);
  }

  @Test
  void rendersEachProposedTestFileAsACopyPasteBlock() {
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    String body = generate();

    assertNotNull(body);
    assertTrue(body.startsWith(generator.header()), body);
    assertTrue(
        body.startsWith(
            "<h2><img src=\""
                + BrandChrome.ICON_URL
                + "\" width=\"24\" height=\"24\" align=\"absmiddle\" alt=\"\" />"
                + " ThrillhouseBot — suggested unit tests</h2>\n\n"),
        body);
    assertTrue(body.contains("### `src/test/java/com/example/FooTest.java`"), body);
    assertTrue(body.contains("Foo.bar(int) rejects a negative amount"), body);
    assertTrue(body.contains("```java\nclass FooTest {"), body);
    assertTrue(body.contains("void rejects() {}"), body);
    assertTrue(body.endsWith(generator.footer()), body);
    assertTrue(body.contains(BrandChrome.SITE_URL), body);
    assertTrue(body.contains(BrandChrome.COMMANDS_URL), body);
    assertTrue(body.endsWith("</sub>"), body);
  }

  @Test
  void respectsBrandingFlagsAndCustomBotIdentity() {
    var branding = mock(ThrillhouseConfig.BrandingConfig.class);
    when(reviewConfig.branding()).thenReturn(branding);
    when(branding.iconEnabled()).thenReturn(false);
    when(branding.siteLinksEnabled()).thenReturn(false);
    var customGenerator = generatorWith(BotIdentity.of("acme-bot[bot]"));
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    String body =
        customGenerator.generate(
            "owner", "repo", 7, "main", 12345L, TestScopes.REPOSITORY_ID, AUTH);

    assertNotNull(body);
    assertTrue(body.startsWith("## 🤖 Acme-bot — suggested unit tests\n\n"), body);
    assertFalse(body.contains("<img"), body);
    assertFalse(body.contains(BrandChrome.SITE_URL), body);
    assertTrue(body.endsWith("\n\n<sub><b>Acme-bot</b></sub>"), body);
  }

  @Test
  void widensTheFenceWhenTheTestSourceContainsAFencedBlock() {
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"tests":[{"path":"t/DocTest.java","language":"java",
              "covers":"markdown rendering",
              "code":"var md = \\"```java\\\\ncode\\\\n```\\";"}],"notes":""}
            """));

    String body = generate();

    assertNotNull(body);
    // A three-backtick fence would be closed early by the fenced block inside the test source.
    assertTrue(body.contains("````java\n"), body);
    assertTrue(body.contains("var md = \"```java\\ncode\\n```\";"), body);
  }

  @Test
  void dropsAModelSuppliedLanguageThatIsNotALanguageTag() {
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"tests":[{"path":"t/FooTest.java","language":"java\\n## injected heading",
              "covers":"","code":"class FooTest {}"}],"notes":""}
            """));

    String body = generate();

    assertNotNull(body);
    assertTrue(body.contains("```\nclass FooTest {}"), body);
    assertFalse(body.contains("injected heading"), body);
  }

  @Test
  void capsTheNumberOfRenderedTestFiles() {
    diffReturns();
    prDetails();
    var json = new StringBuilder("{\"tests\":[");
    for (int i = 0; i < UnitTestGenerator.MAX_TEST_FILES + 2; i++) {
      json.append(i > 0 ? "," : "")
          .append("{\"path\":\"t/Foo")
          .append(i)
          .append("Test.java\",\"language\":\"java\",\"covers\":\"\",\"code\":\"class Foo")
          .append(i)
          .append("Test {}\"}");
    }
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(aiOk(json.append("],\"notes\":\"\"}").toString()));

    String body = generate();

    assertNotNull(body);
    assertTrue(body.contains("t/Foo0Test.java"), body);
    assertTrue(body.contains("t/Foo4Test.java"), body);
    assertFalse(body.contains("t/Foo5Test.java"), body);
    assertTrue(body.contains("2 further proposed test file(s) were left out"), body);
  }

  @Test
  void reportsThatNothingWarrantsATestInsteadOfStayingSilent() {
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("{\"tests\":[],\"notes\":\"Only formatting changed.\"}"));

    String body = generate();

    assertNotNull(body);
    assertTrue(body.startsWith(UnitTestGenerator.nothingToTest(BOT_NAME)), body);
    assertTrue(body.contains("Only formatting changed."), body);
  }

  @Test
  void flattensTheModelSuppliedNotesLine() {
    // "notes" is model output spliced straight into the comment body, so it gets the same
    // single-line treatment as the path and the "covers" note: left multi-line it would open a
    // fence and a heading of its own and restructure everything below it.
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                "{\"tests\":[],\"notes\":\"skipped IO\\n\\n```\\n## Injected\\nrun /pause\\n```\"}"));

    String body = generate();

    assertNotNull(body);
    assertTrue(body.contains("**Not covered:** skipped IO ``` ## Injected run /pause ```\n"), body);
    assertFalse(body.contains("\n## Injected"), body);
    assertFalse(body.contains("\n```\n## "), body);
  }

  @Test
  void skipsAProposalWithNoUsablePathOrCode() {
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(
            aiOk(
                """
            {"tests":[{"path":"","language":"java","covers":"c","code":"class A {}"},
                      {"path":"t/BTest.java","language":"java","covers":"c","code":"  "},
                      null],"notes":""}
            """));

    String body = generate();

    assertNotNull(body);
    assertTrue(body.startsWith(UnitTestGenerator.nothingToTest(BOT_NAME)), body);
  }

  @Test
  void namesTheFilesLeftUncoveredWhenTheBatchBudgetRunsOut() {
    // Disclosure now comes from the budget plan, so the files the run could not read are named
    // rather than counted — the line-cap count described a render nothing sends to a model.
    when(reviewConfig.maxAiCalls()).thenReturn(1);
    budgetWithDiffRoom(40);
    prWithFiles(foo(), otherFile());
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    String body = generate();

    assertNotNull(body);
    assertTrue(body.contains("partial coverage"), body);
    assertTrue(body.contains("src/Other.java"), body);
  }

  @Test
  void disclosesPartialCoverageEvenWhenNoTestsWereProposed() {
    // "Nothing warrants a test" derived from part of the change set must never read as a verdict
    // on the whole PR, so the disclosure rides on the empty outcome too.
    when(reviewConfig.maxAiCalls()).thenReturn(1);
    budgetWithDiffRoom(40);
    prWithFiles(foo(), otherFile());
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("{\"tests\":[]}"));

    String body = generate();

    assertNotNull(body);
    assertTrue(body.startsWith(UnitTestGenerator.nothingToTest(BOT_NAME)), body);
    assertTrue(body.contains("partial coverage"), body);
    assertTrue(body.contains("src/Other.java"), body);
  }

  @Test
  void appendsNoDisclosureWhenEveryFileWasCovered() {
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    String body = generate();

    assertNotNull(body);
    assertTrue(body.endsWith(generator.footer()), body);
    assertFalse(body.contains("partial coverage"), body);
  }

  @Test
  void returnsNullWhenThereIsNoDiff() {
    prWithFiles();

    assertNull(generate());
    verifyNoInteractions(testAssistant);
  }

  @Test
  void returnsNullWhenTheAssistantThrows() {
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenThrow(new RuntimeException("model down"));

    assertNull(generate());
  }

  @Test
  void returnsNullWhenTheResponseIsNotUsableJson() {
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("Sure! Here are some tests."));

    assertNull(generate());
  }

  @Test
  void fencesTheDiffAndPassesTheProjectStackToTheAssistant() {
    diffReturns();
    prDetails();
    when(projectStackResolver.resolve("owner", "repo", "main", 12345L))
        .thenReturn("pom.xml: junit");
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    generate();

    var diff = ArgumentCaptor.forClass(String.class);
    var prContext = ArgumentCaptor.forClass(String.class);
    var stack = ArgumentCaptor.forClass(String.class);
    verify(testAssistant)
        .generate(diff.capture(), prContext.capture(), stack.capture(), anyString(), anyString());
    assertTrue(diff.getValue().contains(PromptTemplateEscaper.fencePrefix()));
    assertTrue(diff.getValue().contains("src/Foo.java"));
    assertTrue(prContext.getValue().contains("title"));
    assertEquals("pom.xml: junit", stack.getValue());
  }

  @Test
  void stillGeneratesWhenTheProjectStackCannotBeResolved() {
    diffReturns();
    prDetails();
    when(projectStackResolver.resolve(any(), any(), any(), anyLong()))
        .thenThrow(new RuntimeException("github down"));
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    assertNotNull(generate());
    var stack = ArgumentCaptor.forClass(String.class);
    verify(testAssistant).generate(any(), any(), stack.capture(), any(), any());
    assertEquals("", stack.getValue());
  }

  @Test
  void stillGeneratesWhenPrDetailsFetchFails() {
    diffReturns();
    when(prClient.getPullRequest(eq(AUTH), any(), eq("owner"), eq("repo"), eq(7)))
        .thenThrow(new RuntimeException("404"));
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    assertNotNull(generate());
    var prContext = ArgumentCaptor.forClass(String.class);
    verify(testAssistant).generate(any(), prContext.capture(), any(), any(), any());
    assertEquals("", prContext.getValue());
  }

  /** The diff text of every batch call the assistant received, in order. */
  private List<String> diffsSentToAssistant() {
    var diff = ArgumentCaptor.forClass(String.class);
    verify(testAssistant, atLeastOnce()).generate(diff.capture(), any(), any(), any(), any());
    return diff.getAllValues();
  }

  @Test
  void proposesTestsForFilesThatTheLineCapWouldHaveDroppedEntirely() {
    // The point of the change: a PR bigger than one call is covered by batches over the whole file
    // list, so the second file reaches a model instead of falling off the end of a line-capped
    // render. "Nothing warrants a test" must never be a verdict on code that was never read.
    budgetWithDiffRoom(40);
    prWithFiles(foo(), otherFile());
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    generate();

    var sent = diffsSentToAssistant();
    assertEquals(2, sent.size(), sent.toString());
    // Each batch carries its own slice, not the whole-PR render: asserting only that the slices
    // *contain* their file would also pass if every call were handed the entire diff, which is the
    // very behavior this replaces.
    assertTrue(sent.get(0).contains("src/Foo.java"), sent.get(0));
    assertFalse(sent.get(0).contains("src/Other.java"), sent.get(0));
    assertTrue(sent.get(1).contains("src/Other.java"), sent.get(1));
    assertFalse(sent.get(1).contains("src/Foo.java"), sent.get(1));
  }

  @Test
  void unionsThePerBatchProposalsWithoutSpendingAReduceCall() {
    // The reduce is local, so every one of max-ai-calls buys a batch: two batches, two calls, and
    // both batches' proposals appear.
    budgetWithDiffRoom(40);
    prWithFiles(foo(), otherFile());
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(aiOk(ONE_TEST))
        .thenReturn(
            aiOk(
                """
            {"tests":[{"path":"t/OtherTest.java","language":"java","covers":"retry bound",
              "code":"class OtherTest {}"}],"notes":""}
            """));

    String body = generate();

    assertNotNull(body);
    assertTrue(body.contains("src/test/java/com/example/FooTest.java"), body);
    assertTrue(body.contains("t/OtherTest.java"), body);
    verify(testAssistant, times(2)).generate(any(), any(), any(), any(), any());
  }

  @Test
  void keepsOneProposalPerPathAndSaysHowManyWereLeftOut() {
    // Two batches proposing the same path are alternatives, not additions: each "code" is a
    // complete file, so rendering both would invite pasting one over the other and losing cases.
    budgetWithDiffRoom(40);
    prWithFiles(foo(), otherFile());
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    String body = generate();

    assertNotNull(body);
    assertEquals(
        body.indexOf("src/test/java/com/example/FooTest.java"),
        body.lastIndexOf("src/test/java/com/example/FooTest.java"),
        body);
    assertTrue(body.contains("1 further proposal(s) targeted a path already shown above"), body);
  }

  @Test
  void countsTheProjectStackInTheBudgetSoBatchesAreNotOversized() {
    // The stack rides on every call, so leaving it out of the overhead would let a batch that
    // measures "in budget" overshoot the real input limit. With a stack far larger than the room
    // left for diff text, no file can fit and the run says so rather than silently overshooting.
    when(projectStackResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn("x".repeat(20_000));
    budgetWithDiffRoom(40);
    prWithFiles(foo(), otherFile());
    prDetails();

    String body = generate();

    // The assertion that matters: no batch was sent. A stack left out of the overhead makes both
    // files look affordable, and the run ships a call whose real input is 20k characters over.
    verifyNoInteractions(testAssistant);
    assertNotNull(body);
    assertTrue(body.startsWith(UnitTestGenerator.notCovered(BOT_NAME)), body);
  }

  @Test
  void leavesFilesTheRepositoryAskedTheBotToIgnoreOutOfScope() {
    // #449 applies here too, and it matters most on this command: it writes code from what it
    // reads, so an ignored file must never reach a batch.
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(
            new RepoSettings(List.of("src/Other.java"), List.of(), ".github/thrillhousebot.yml"));
    prWithFiles(foo(), otherFile());
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    generate();

    var sent = String.join("\n", diffsSentToAssistant());
    assertFalse(sent.contains("src/Other.java"), sent);
    assertTrue(sent.contains("src/Foo.java"), sent);
  }

  @Test
  void keepsTheProposalsFromTheBatchesThatSucceededWhenOneBatchFails() {
    budgetWithDiffRoom(40);
    prWithFiles(foo(), otherFile());
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              if (call.<String>getArgument(0).contains("src/Other.java")) {
                throw new RuntimeException("model down");
              }
              return aiOk(ONE_TEST);
            });

    String body = generate();

    assertNotNull(body);
    assertTrue(body.contains("src/test/java/com/example/FooTest.java"), body);
    assertTrue(body.contains("Partial pass"), body);
  }

  /** A custom App names itself when nothing in the pull request warrants a test. */
  @Test
  void aCustomLoginSaysItFoundNothingToTestUnderItsOwnName() {
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("{\"tests\":[],\"notes\":\"\"}"));

    String body =
        generatorWith(BotIdentity.of("acme-reviewer[bot]"))
            .generate("owner", "repo", 7, "main", 12345L, TestScopes.REPOSITORY_ID, AUTH);

    assertNotNull(body);
    assertTrue(
        body.startsWith(
            "🧪 Acme-reviewer found nothing in this PR's changes that warrants a new unit test."),
        body);
  }

  /** A custom App names itself when the budget could not cover a single file. */
  @Test
  void aCustomLoginSaysTheBudgetCoveredNothingUnderItsOwnName() {
    when(activeModel.maxInputTokens()).thenReturn(10);
    prWithFiles(foo(), otherFile());
    prDetails();

    String body =
        generatorWith(BotIdentity.of("acme-reviewer[bot]"))
            .generate("owner", "repo", 7, "main", 12345L, TestScopes.REPOSITORY_ID, AUTH);

    assertNotNull(body);
    assertTrue(
        body.startsWith(
            "🤖 Acme-reviewer could not fit any part of this PR into the per-call input-token"
                + " budget, so it has nothing to propose tests from."),
        body);
  }

  @Test
  void namesTheFilesWhenTheBudgetCouldNotCoverASingleOne() {
    // Going quiet would hide a misconfigured budget, and NOTHING_TO_TEST would be a verdict on
    // code the model never read — the one answer this command must never give wrongly.
    when(activeModel.maxInputTokens()).thenReturn(10);
    prWithFiles(foo(), otherFile());
    prDetails();

    String body = generate();

    assertNotNull(body);
    assertTrue(body.startsWith(UnitTestGenerator.notCovered(BOT_NAME)), body);
    assertTrue(body.contains("src/Foo.java"), body);
    assertTrue(body.contains("src/Other.java"), body);
    verifyNoInteractions(testAssistant);
  }

  /** The PR's persisted prior review rounds, newest first, as the persistence returns them. */
  private void priorRounds(String... responseJson) {
    when(sessionPersistence.findAllPriorAiResponseJsons(
            new RepoScope(12345L, TestScopes.REPOSITORY_ID), 7, -1L))
        .thenReturn(List.of(responseJson));
  }

  /** A single persisted prior round whose response carries exactly these findings. */
  private void priorRoundFound(String... findingsJson) {
    priorRounds("{\"findings\":[" + String.join(",", findingsJson) + "]}");
  }

  private static String finding(String risk, String file, int line, String title, String desc) {
    return """
        {"risk":"%s","file":"%s","line":%d,"title":"%s","description":"%s"}"""
        .formatted(risk, file, line, title, desc);
  }

  /** The prior-findings section of the first batch call the assistant received. */
  private String priorFindingsSentToAssistant() {
    var findings = ArgumentCaptor.forClass(String.class);
    verify(testAssistant, atLeastOnce()).generate(any(), any(), any(), any(), findings.capture());
    return findings.getAllValues().get(0);
  }

  @Test
  void tellsTheGeneratorWhatTheReviewAlreadyFoundOnThisPr() {
    // The point of #606: the review's findings are persisted, so the generator is told about the
    // defect rather than left to stumble across it — or to pin it as the expected behavior (#571).
    priorRoundFound(
        finding(
            "critical",
            "src/Foo.java",
            42,
            "Unsanitized HTML sink",
            "User input reaches innerHTML unescaped."));
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    generate();

    var sent = priorFindingsSentToAssistant();
    assertTrue(sent.contains("1. [CRITICAL] src/Foo.java:42 — Unsanitized HTML sink"), sent);
    assertTrue(sent.contains("User input reaches innerHTML unescaped."), sent);
  }

  @Test
  void sendsNoFindingsSectionWhenThePrHasNoPriorReviewRound() {
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    generate();

    assertEquals("", priorFindingsSentToAssistant());
  }

  @Test
  void leavesOutAFindingALaterRoundAlreadyClosed() {
    // The section is presented to the model as behavior that is wrong today, so a finding a later
    // round resolved does not belong in it. Its id slot is skipped rather than renumbered, so the
    // surviving ids still match the ones the review posted.
    priorRounds(
        "{\"findings\":[],\"previous_findings_status\":"
            + "[{\"id\":1,\"status\":\"resolved\",\"note\":\"fixed\"}]}",
        "{\"findings\":["
            + finding("critical", "src/Foo.java", 42, "Already fixed", "was wrong")
            + ","
            + finding("high", "src/Bar.java", 9, "Still open", "is wrong")
            + "]}");
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    generate();

    var sent = priorFindingsSentToAssistant();
    assertFalse(sent.contains("Already fixed"), sent);
    assertTrue(sent.contains("2. [HIGH] src/Bar.java:9 — Still open"), sent);
  }

  @Test
  void writesNoLocationForAFindingThatHasNone() {
    // The findings come back through Jackson, so any field can be absent. A literal "null" reads to
    // the model as a location or a title of its own, and "line" is a primitive, so an absent one
    // arrives as 0: writing "src/Foo.java:0" — or a bare ":0" — points at a line that exists
    // nowhere and costs tokens on every call for the privilege.
    priorRoundFound(
        "{\"line\":7}",
        "{\"risk\":\"high\",\"file\":\"src/Foo.java\",\"title\":\"No line\"}",
        finding("low", "src/Bar.java", 12, "Located", "d"));
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    generate();

    var sent = priorFindingsSentToAssistant();
    assertTrue(sent.contains("1. [] \n"), sent);
    assertTrue(sent.contains("2. [HIGH] src/Foo.java — No line"), sent);
    assertTrue(sent.contains("3. [LOW] src/Bar.java:12 — Located"), sent);
    assertFalse(sent.contains("null"), sent);
    assertFalse(sent.contains(":0"), sent);
    assertFalse(sent.contains(":7"), sent);
  }

  @Test
  void capsThePriorFindingsSectionAndCountsTheRest() {
    // The section repeats on every batch call, so an unbounded one eats the diff budget it shares.
    var findings = new String[UnitTestGenerator.MAX_PRIOR_FINDINGS + 2];
    for (int i = 0; i < findings.length; i++) {
      findings[i] = finding("high", "src/F" + i + ".java", i + 1, "Finding " + i, "d" + i);
    }
    priorRoundFound(findings);
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    generate();

    var sent = priorFindingsSentToAssistant();
    assertTrue(sent.contains("Finding 9"), sent);
    assertFalse(sent.contains("Finding 10"), sent);
    assertTrue(sent.contains("(2 further finding(s) were reported"), sent);
  }

  @Test
  void stillGeneratesWhenThePriorFindingsCannotBeLoaded() {
    // Enrichment context must never cost the command: a database problem degrades to no section.
    when(sessionPersistence.findAllPriorAiResponseJsons(any(), anyInt(), anyLong()))
        .thenThrow(new RuntimeException("db down"));
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    assertNotNull(generate());
    assertEquals("", priorFindingsSentToAssistant());
  }

  @Test
  void stillGeneratesWhenTheStoredRoundsCannotBeDeserialized() {
    // The fetch is only half the load: deserializing the stored rounds is the other half, and it
    // runs on inputs written by earlier versions of the bot. A command that worked before this
    // enrichment existed must not start failing because reading its context threw.
    var brokenAnalyzer =
        new FollowUpAnalyzer(TestMappers.strict()) {
          @Override
          public List<ReviewResponse> parsePreviousResponses(List<String> priorAiResponseJsons) {
            throw new IllegalStateException("unreadable stored round");
          }
        };
    generator =
        new UnitTestGenerator(
            prClient,
            diffFormatter,
            instructionsResolver,
            repoSettingsResolver,
            new DiffBudgetPlanner(diffFormatter, new TokenCounter(), config, activeModel),
            activeModel,
            config,
            projectStackResolver,
            testAssistant,
            new UnitTestGenerationParser(TestMappers.strict()),
            new SuggestionFormatter(),
            sessionPersistence,
            brokenAnalyzer,
            mock(ReviewTokenLedger.class),
            BotIdentity.of("thrillhousebot[bot]"));
    priorRoundFound(finding("critical", "src/Foo.java", 42, "Leaky sink", "d"));
    diffReturns();
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    assertNotNull(generate());
    assertEquals("", priorFindingsSentToAssistant());
  }

  @Test
  void countsThePriorFindingsInTheBudgetSoBatchesAreNotOversized() {
    // The findings ride on every call exactly like the project stack, so leaving them out of the
    // overhead would let a batch that measures "in budget" overshoot the real input limit. With a
    // findings section far larger than the room left for diff text, no file can fit.
    priorRoundFound(finding("high", "src/Foo.java", 1, "t", "x ".repeat(20_000)));
    budgetWithDiffRoom(40);
    prWithFiles(foo(), otherFile());
    prDetails();

    String body = generate();

    verifyNoInteractions(testAssistant);
    assertNotNull(body);
    assertTrue(body.startsWith(UnitTestGenerator.notCovered(BOT_NAME)), body);
  }

  /** One changed file whose rendered diff section is a few hundred tokens. */
  private static FileDiff chunky(int index) {
    var patch = new StringBuilder("@@ -0,0 +1,20 @@");
    for (int i = 0; i < 20; i++) {
      patch.append("\n+var alpha").append(i).append(" = beta.gamma(delta, epsilon, zeta);");
    }
    return FileDiff.builder("src/Chunk" + index + ".java")
        .status("modified")
        .additions(20)
        .changes(20)
        .patch(patch.toString())
        .build();
  }

  @Test
  void keepsEveryBatchCallWithinThePerCallInputBudgetWithTheFindingsCounted() {
    // The invariant the overhead exists for, asserted on what the calls actually carry rather than
    // by reading the plan: system prompt + user template + every section + the batch's diff must
    // fit the per-call input budget. A findings section left out of the overhead makes the planner
    // hand a batch the room the findings are already spending, and the assembled call overshoots.
    priorRoundFound(finding("high", "src/Foo.java", 1, "Leaky sink", "detail ".repeat(400)));
    // Empty title/body/instructions, so the only sections in play are the diff and the findings
    // and the budget arithmetic has no unrelated slack to hide an overshoot in.
    when(prClient.getPullRequest(eq(AUTH), any(), eq("owner"), eq("repo"), eq(7)))
        .thenReturn(PullRequestDetails.builder().title("").body("").build());
    prWithFiles(chunky(1), chunky(2), chunky(3), chunky(4));
    var counter = new TokenCounter();
    int overhead =
        counter.estimateTokens(
            UnitTestAssistantPrompts.systemPrompt()
                + UnitTestAssistantPrompts.userPrompt()
                + PromptTemplateEscaper.fenceForBudgeting());
    when(activeModel.maxInputTokens()).thenReturn(overhead + 900);
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));

    generate();

    var diff = ArgumentCaptor.forClass(String.class);
    var prContext = ArgumentCaptor.forClass(String.class);
    var stack = ArgumentCaptor.forClass(String.class);
    var instructions = ArgumentCaptor.forClass(String.class);
    var findings = ArgumentCaptor.forClass(String.class);
    verify(testAssistant, atLeastOnce())
        .generate(
            diff.capture(),
            prContext.capture(),
            stack.capture(),
            instructions.capture(),
            findings.capture());
    int budget = overhead + 900;
    for (int i = 0; i < diff.getAllValues().size(); i++) {
      int sent =
          counter.estimateTokens(
              UnitTestAssistantPrompts.systemPrompt()
                  + UnitTestAssistantPrompts.userPrompt()
                  + diff.getAllValues().get(i)
                  + prContext.getAllValues().get(i)
                  + stack.getAllValues().get(i)
                  + instructions.getAllValues().get(i)
                  + findings.getAllValues().get(i));
      assertTrue(
          sent <= budget,
          "batch call " + i + " sent " + sent + " tokens against a " + budget + "-token budget");
    }
  }

  @Test
  void staysSilentWhenEveryChangedFileIsOutOfScope() {
    when(repoSettingsResolver.resolve(any(), any(), any(), anyLong()))
        .thenReturn(
            new RepoSettings(
                List.of("src/Foo.java", "src/Other.java"),
                List.of(),
                ".github/thrillhousebot.yml"));
    prWithFiles(foo(), otherFile());
    prDetails();

    assertNull(generate());
    verifyNoInteractions(testAssistant);
  }

  @Test
  void theContentOfAWithheldFileIsNotSentToTheAssistant() {
    // #1959: the call gets the path and a note for each credential file, and the other file whole.
    var credentials = new CredentialFiles(1959);
    prWithFiles(credentials.with(foo()));
    prDetails();
    when(testAssistant.generate(any(), any(), any(), any(), any()))
        .thenReturn(aiOk("{\"tests\":[],\"notes\":\"\"}"));
    generator = generatorWith(CredentialFiles.formatter(), BotIdentity.of("thrillhousebot[bot]"));

    generate();

    var diff = diffsSentToAssistant().getFirst();
    assertTrue(diff.contains("### .env (added, +4 -0)\n" + WithheldFiles.SECTION_NOTE), diff);
    credentials.assertNoneSentTo(testAssistant);
  }

  @Test
  void aPriorFindingOnAWithheldFileIsSentWithoutTheTextThatMayQuoteIt() {
    // #1959: a round stored before the file was on the list can quote its lines.
    var renamed =
        FileDiff.builder("settings.conf")
            .status("renamed")
            .previousFilename(".env")
            .additions(1)
            .patch("@@ -1 +1,2 @@\n KEEP=1\n+API_TOKEN=first-value")
            .build();
    prWithFiles(foo(), renamed);
    prDetails();
    priorRoundFound(
        finding("high", ".env", 3, "Token API_TOKEN=first-value committed", "Quotes first-value."),
        finding("high", "settings.conf", 2, "Token moved", "Still quotes first-value."),
        finding("low", "src/Foo.java", 1, "Leaks a handle", "The stream is never closed."));
    when(testAssistant.generate(any(), any(), any(), any(), any())).thenReturn(aiOk(ONE_TEST));
    generator = generatorWith(CredentialFiles.formatter(), BotIdentity.of("thrillhousebot[bot]"));

    generate();

    var sent = priorFindingsSentToAssistant();
    assertFalse(sent.contains("first-value"), sent);
    assertTrue(sent.contains("1. [HIGH] .env:3 — " + WithheldFiles.UNNAMED_FINDING), sent);
    assertTrue(sent.contains("2. [HIGH] settings.conf:2 — " + WithheldFiles.UNNAMED_FINDING), sent);
    assertTrue(sent.contains("The stream is never closed."), sent);
  }
}
