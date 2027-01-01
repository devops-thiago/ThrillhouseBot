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
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiReviewService;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerifier;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptVocabulary;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewTokenLedger;
import dev.thiagogonzaga.thrillhousebot.review.ai.SummaryVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.TestResponseCaps;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import dev.thiagogonzaga.thrillhousebot.review.ai.TruncatedResponseSalvager;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * #1959: a review of a pull request that changes files whose content is withheld from the model.
 * What a call is given of such a file, when no call is made at all, and what the verdict and the
 * summary say.
 */
class WithheldFilesReviewTest {

  private static final String MODEL = "test-model";
  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);
  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  private final CredentialFiles credentials = new CredentialFiles(1959);
  private final ReviewDiffFormatter formatter =
      new ReviewDiffFormatter(List.of("**/*.lock"), 0, CredentialFiles.defaultPatterns());
  private final ThrillhouseConfig config = mock(ThrillhouseConfig.class);

  private static FileDiff app() {
    return CredentialFiles.added("src/App.java", "class App {\n  int port = 8080;\n}");
  }

  /** The review's context for {@code listed}, loaded as {@code ReviewContextLoader} loads it. */
  private ReviewContextLoader.ReviewContext context(List<FileDiff> listed) {
    var withheld = formatter.withheld(RepoSettings.EMPTY).screen(listed);
    var reviewable = formatter.reviewableFiles(withheld.files());
    var names = withheld.namesAmong(reviewable);
    var patches = formatter.patchesByReviewableFiles(reviewable);
    var paths = withheld.files().stream().map(FileDiff::filename).toList();
    return ReviewContextLoader.ReviewContext.builder(
            withheld.files(), () -> new DiffLineResolver(patches, paths).withoutTextOf(names))
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .reviewableFiles(reviewable)
        .withheld(withheld.scanning(reviewable))
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  private DiffBudgetPlanner planner() {
    var reviewConfig = mock(ThrillhouseConfig.ReviewConfig.class);
    var aiConfig = mock(ThrillhouseConfig.AiPricingConfig.class);
    lenient().when(config.review()).thenReturn(reviewConfig);
    lenient().when(config.ai()).thenReturn(aiConfig);
    lenient().when(aiConfig.models()).thenReturn(new HashMap<>());
    return new DiffBudgetPlanner(
        formatter, new TokenCounter(), config, new ActiveModelSettings(config, MODEL));
  }

  @Test
  void aCallIsGivenThePathTheChangeAndANoteInPlaceOfTheContent() {
    var ctx = context(List.of(app(), credentials.added(CredentialFiles.ENV)));

    var section = formatter.formatFileSection(ctx.files().get(1), Set.of("src/App.java", ".env"));

    assertEquals("### .env (added, +4 -0)\n" + WithheldFiles.SECTION_NOTE + "\n\n", section);
    credentials.assertNoneIn("the section", section);
    // The note is prompt text: it is held to the wording a pull request's author would read.
    assertEquals(List.of(), PromptVocabulary.violations("the note", section));
    assertEquals("", ReviewDiffFormatter.sentPatch(ctx.files().get(1), section));
  }

  @Test
  void theFileAsGitHubGaveItIsNotRenderedEither() {
    var ctx = context(List.of(credentials.added(CredentialFiles.ENV)));

    var section = formatter.formatFileSection(ctx.scanFiles().getFirst(), Set.of(".env"));

    credentials.assertNoneIn("the section of the original", section);
  }

  @Test
  void aFileOnBothListsStaysIgnored() {
    var both = new ReviewDiffFormatter(List.of(".env"), 0, CredentialFiles.defaultPatterns());
    var withheld =
        both.withheld(RepoSettings.EMPTY).screen(List.of(credentials.added(CredentialFiles.ENV)));

    var reviewable = both.reviewableFiles(withheld.files());

    assertTrue(reviewable.isEmpty());
    assertTrue(withheld.scanning(reviewable).scanFiles().isEmpty());
    assertTrue(withheld.namesAmong(reviewable).isEmpty());
    assertTrue(
        both.formatFileSection(withheld.files().getFirst(), Set.of())
            .contains("skipped: matches ignored pattern"));
    assertEquals(
        "1 file excluded from AI review by the ignore list (.env)\n",
        ReviewDiffFormatter.formatIgnoredFiles(withheld.files(), reviewable));
  }

  @Test
  void theWholeDiffAndTheBaseComparisonCarryTheNote() {
    var ctx = context(List.of(app(), credentials.added(CredentialFiles.NETRC)));
    var key = FileDiff.builder("deploy/id_rsa").status("added").build();
    var compared =
        formatter
            .withheld(RepoSettings.EMPTY)
            .screen(List.of(credentials.added(CredentialFiles.NPMRC), key))
            .files();

    var diff = formatter.buildDiffString(ctx.files());
    var base =
        formatter.buildBaseComparison(
            new GitHubPullRequestClient.CompareResponse(1, compared),
            "a".repeat(40),
            "b".repeat(40));

    assertTrue(diff.contains("### .netrc (added, +1 -0)\n" + WithheldFiles.SECTION_NOTE), diff);
    assertTrue(diff.contains("int port = 8080;"), diff);
    credentials.assertNoneIn("the diff", diff);
    assertTrue(base.contains("### .npmrc"), base);
    assertTrue(base.contains("### deploy/id_rsa (added, +0 -0)\n" + WithheldFiles.SECTION_NOTE));
    credentials.assertNoneIn("the base comparison", base);
  }

  @Test
  void aWithheldFileBesideOthersIsSentAsItsNoteAndHoldsNothing() {
    var ctx = context(List.of(app(), credentials.added(CredentialFiles.ENV)));

    var plan = planner().plan(ctx.reviewableFiles(), 0, 4);

    assertEquals(1, plan.batches().size());
    assertTrue(plan.batches().getFirst().text().contains(WithheldFiles.SECTION_NOTE));
    credentials.assertNoneIn("the batch", plan.batches().getFirst().text());
    assertFalse(plan.truncated());
    assertFalse(ctx.onlyWithheldFiles());
    assertEquals(List.of(".env"), ctx.withheld().namesAmong(ctx.reviewableFiles()));
  }

  /** The verdict of a clean review of {@code listed}, with {@code scan} as the bot's own checks. */
  private ReviewResult cleanVerdict(SecurityScan scan, FileDiff... listed) {
    var ctx = context(List.of(listed));
    var plan = planner().plan(ctx.reviewableFiles(), 10_000, 4);
    return new VerdictBuilder(
            new PrSummaryGenerator(false),
            new FollowUpAnalyzer(TestMappers.strict()),
            BOT,
            CiGatingMode.STRICT,
            BlockingStrictness.BALANCED,
            scan)
        .build(ctx, ReviewResponse.builder().build(), CI_CLEAR, plan);
  }

  private static SecurityScan scanSkipping(String... skipped) {
    return new SecurityScan(false, false, 3.5, List.of(skipped));
  }

  @Test
  void aWithheldFileGitHubGaveNoPatchForHoldsApprovalAndIsNamedAsNotChecked() {
    // The fixed rules read the patch, and GitHub gives none for a diff too large to show.
    var large = FileDiff.builder(".env").status("modified").additions(900).changes(900).build();

    var result = cleanVerdict(scanSkipping(), app(), large);

    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(result.truncated());
    assertEquals(List.of(".env"), result.truncation().patchlessFileNames());
    var summary = result.summaryMarkdown();
    assertFalse(summary.contains("checked by fixed rules only"), summary);
    assertTrue(
        summary.contains(
            "1 file withheld from AI review by configuration and not checked: GitHub provided no"
                + " diff content for it (.env)"),
        summary);
  }

  @Test
  void aKeyStoreThatIsChangedOrCopiedWithNoPatchHoldsApprovalToo() {
    var modified = FileDiff.builder("certs/store.jks").status("modified").build();
    var copied =
        FileDiff.builder("certs/copy.jks").status("copied").previousFilename("certs/a.jks").build();
    var blank = FileDiff.builder("certs/blank.jks").status("modified").patch("").build();

    var result = cleanVerdict(scanSkipping(), app(), modified, copied, blank);

    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertEquals(
        List.of("certs/store.jks", "certs/copy.jks", "certs/blank.jks"),
        result.truncation().patchlessFileNames());
  }

  @Test
  void aWithheldFileOnTheScansSkipListIsNoGapAndIsNotCalledChecked() {
    var fixture = CredentialFiles.added("test/fixtures/.env", "LOG_LEVEL=debug");
    var unread = FileDiff.builder("test/fixtures/a.jks").status("modified").build();

    var result = cleanVerdict(scanSkipping("**/fixtures/**"), app(), fixture, unread);

    assertEquals(ReviewState.APPROVE, result.reviewState());
    var summary = result.summaryMarkdown();
    assertFalse(summary.contains("checked by fixed rules only"), summary);
    assertTrue(
        summary.contains(
            "2 files withheld from AI review by configuration and not checked:"
                + " `REVIEW_SECURITY_SCAN_SKIPPED_FILES` lists them (test/fixtures/.env,"
                + " test/fixtures/a.jks)"),
        summary);
  }

  @Test
  void whatTheRulesReadOrReportedOrHadNothingToReadOfIsNoGap() {
    var read = CredentialFiles.added(".npmrc", "registry=https://registry.npmjs.org/");
    var removed = FileDiff.builder(".netrc").status("removed").deletions(3).build();
    var pureRename =
        FileDiff.builder("config/.env").status("renamed").previousFilename(".env").build();

    var result = cleanVerdict(scanSkipping(), app(), read, removed, pureRename);

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertTrue(result.truncation().patchlessFileNames().isEmpty());
    assertTrue(
        result
            .summaryMarkdown()
            .contains(
                "2 files checked by fixed rules only: the content is withheld from AI review by"
                    + " configuration (.npmrc, .netrc)"),
        result.summaryMarkdown());
  }

  /** The blob of a file with no content, which is the only file GitHub's shape proves empty. */
  private static final String EMPTY_BLOB = "e69de29bb2d1d6434b8b29ae775ad8c2e48c5391";

  @Test
  void anEmptySettingsFileHasNothingToReadAndIsNoGap() {
    var added = FileDiff.builder(".env").status("added").sha(EMPTY_BLOB).build();
    var emptied = FileDiff.builder("web/.npmrc").status("modified").sha(EMPTY_BLOB).build();

    var result = cleanVerdict(scanSkipping(), app(), added, emptied);

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertTrue(result.truncation().patchlessFileNames().isEmpty());
    assertTrue(
        result.summaryMarkdown().contains("2 files checked by fixed rules only"),
        result.summaryMarkdown());
  }

  @Test
  void aSettingsFileWithNoPatchThatIsNotTheEmptyBlobHoldsApproval() {
    // GitHub gives a binary file, a .env saved as UTF-16 say, the shape of an empty one.
    var binary = FileDiff.builder(".env").status("added").sha("0".repeat(40)).build();
    var unknown = FileDiff.builder("web/.npmrc").status("modified").build();

    var result = cleanVerdict(scanSkipping(), app(), binary, unknown);

    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertEquals(List.of(".env", "web/.npmrc"), result.truncation().patchlessFileNames());
  }

  @Test
  void aBinaryFileARepositoryPatternWithholdsHoldsApprovalWhateverItsName() {
    var store =
        FileDiff.builder("android/release.keystore").status("modified").sha("1".repeat(40)).build();
    var formatterWithIt =
        new ReviewDiffFormatter(List.of(), 0, List.of("*.keystore"))
            .withheld(RepoSettings.EMPTY)
            .screen(List.of(app(), store));

    var coverage = scanSkipping().withheldCoverage(formatterWithIt.files());

    assertEquals(List.of("android/release.keystore"), coverage.unread());
    assertEquals(SecurityScan.EMPTY_BLOB, EMPTY_BLOB);
  }

  @Test
  void aKeyFileTheRuleReportsByItsNameIsNoGap() {
    var scan = scanSkipping();
    var key = FileDiff.builder("certs/new.p12").status("added").build();

    var coverage = scan.withheldCoverage(context(List.of(app(), key)).reviewableFiles());

    assertEquals(List.of("certs/new.p12"), coverage.checked());
    assertTrue(coverage.unread().isEmpty());
    assertTrue(coverage.skipped().isEmpty());
  }

  @Test
  void onlyWithheldFilesPlanNoBatch() {
    var ctx = context(credentials.added());

    assertTrue(planner().plan(ctx.reviewableFiles(), 10_000, 4).batches().isEmpty());
    assertTrue(planner().plan(ctx.reviewableFiles(), 0, 4).batches().isEmpty());
    assertFalse(planner().plan(ctx.reviewableFiles(), 0, 4).truncated());
    assertTrue(ctx.onlyWithheldFiles());
    assertFalse(context(List.of()).onlyWithheldFiles());
  }

  private FindingPipeline pipeline(AiReviewService aiReviewService, SecurityScan scan) {
    var quoteValidator = mock(FindingQuoteValidator.class);
    var frameworkFilter = mock(FrameworkFalsePositiveFilter.class);
    var budgetPlanner = mock(DiffBudgetPlanner.class);
    var tokenLedger = mock(ReviewTokenLedger.class);
    var reviewConfig = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(reviewConfig);
    lenient().when(quoteValidator.validate(any(), any())).thenAnswer(inv -> inv.getArgument(0));
    lenient().when(frameworkFilter.filter(any(), any())).thenAnswer(inv -> inv.getArgument(0));
    lenient().when(budgetPlanner.perCallInputBudget()).thenReturn(Integer.MAX_VALUE);
    var verification =
        new FindingVerificationService(
            mock(FindingVerifier.class),
            config,
            TestMappers.strict(),
            tokenLedger,
            new TruncatedResponseSalvager(TestMappers.strict()),
            TestResponseCaps.defaults());
    return FindingPipelines.of(
        aiReviewService,
        FindingScreens.of(
            quoteValidator,
            frameworkFilter,
            new FindingDeduplicator(),
            verification,
            new VerifierRejectionMemory(),
            budgetPlanner,
            new TokenCounter()),
        new FindingDeduplicator(),
        new FollowUpAnalyzer(TestMappers.strict()),
        TestMappers.strict(),
        BOT,
        budgetPlanner,
        new TokenCounter(),
        tokenLedger,
        new TruncatedResponseSalvager(TestMappers.strict()),
        ReviewDimensionRouter.disabled(),
        scan,
        SummaryVerificationService.disabled(),
        mock(ModelRouter.class));
  }

  private static ReviewSession session() {
    var session =
        ReviewSession.create(TestScopes.scope("owner/repo"), "owner/repo", 59, "PR", "sha");
    session.id = 59L;
    return session;
  }

  private ReviewResponse reviewed(
      AiReviewService aiReviewService, ReviewContextLoader.ReviewContext ctx, ReviewSession into) {
    return pipeline(aiReviewService, new SecurityScan(false, false, 3.5, List.of()))
        .run(
            into,
            PromptInputs.builder().diff("").prContext("ctx").build(),
            ctx,
            planner().plan(ctx.reviewableFiles(), 10_000, 4),
            ctx.lineResolver(),
            ReviewEvidence.NONE);
  }

  @Test
  void aPullRequestOfOnlyWithheldFilesIsCheckedWithoutAnyModelCall() {
    var aiReviewService = mock(AiReviewService.class);
    var ctx = context(credentials.added());
    var session = session();

    var response = reviewed(aiReviewService, ctx, session);

    verifyNoInteractions(aiReviewService);
    // One finding for each file that holds a credential or is a key, none of them with a value.
    assertEquals(
        List.of(".env", ".npmrc", ".netrc", "deploy/id_rsa"),
        response.findings().stream().map(ReviewResponse.Finding::file).toList());
    assertEquals(SummaryCall.ONLY_WITHHELD_PURPOSE, response.summary().prPurpose());
    assertEquals(4, response.summary().totalFindings());
    credentials.assertNoneIn("the stored round", session.getAiResponseJson());
  }

  @Test
  void theSummaryCallIsToldThatAFilesContentWasNotIncluded() {
    var aiReviewService = mock(AiReviewService.class);
    when(aiReviewService.review(any(), any())).thenReturn(ReviewResponse.builder().build());
    when(aiReviewService.summarize(any(), any())).thenReturn(ReviewResponse.builder().build());
    var ctx = context(List.of(app(), credentials.added(CredentialFiles.ENV)));

    reviewed(aiReviewService, ctx, session());

    var inputs = ArgumentCaptor.forClass(AiReviewService.SummaryInputs.class);
    verify(aiReviewService).summarize(any(), inputs.capture());
    assertTrue(
        inputs
            .getValue()
            .changedFiles()
            .contains(
                ".env (added, +4 -0; content not included in this review by configuration, so"
                    + " describe it by its path only)"),
        inputs.getValue().changedFiles());
    assertEquals(
        List.of(), PromptVocabulary.violations("the row", inputs.getValue().changedFiles()));
    credentials.assertNoneSentTo(aiReviewService);
  }

  @Test
  void aCleanPullRequestOfOnlyWithheldFilesIsNotApprovedAndSaysWhy() {
    var aiReviewService = mock(AiReviewService.class);
    var npmrc = CredentialFiles.added(".npmrc", "registry=https://registry.npmjs.org/");
    var ctx = context(List.of(npmrc));
    var response = reviewed(aiReviewService, ctx, session());
    var plan = planner().plan(ctx.reviewableFiles(), 10_000, 4);

    var result = verdicts().build(ctx, response, CI_CLEAR, plan);

    verifyNoInteractions(aiReviewService);
    assertTrue(response.findings().isEmpty());
    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(result.onlyWithheldFiles());
    assertFalse(result.heldOnCiOnly());
    assertFalse(result.heldOnCoverageOnly());
    assertTrue(result.summaryMarkdown().startsWith(ReviewResult.ONLY_WITHHELD_NOTICE));
    assertTrue(
        result
            .summaryMarkdown()
            .contains(
                "1 file checked by fixed rules only: the content is withheld from AI review by"
                    + " configuration (.npmrc)"),
        result.summaryMarkdown());
    assertEquals(
        "Held: no file content was reviewed",
        VerdictBuilder.checkTitleForResult(result, BlockingStrictness.BALANCED));
    assertEquals(
        "No new issues found. " + ReviewResult.ONLY_WITHHELD_BRIEF,
        VerdictBuilder.checkSummaryForResult(result, BOT, f -> ManifestThreads.Presence.PRESENT));
    assertEquals(ReviewResult.ONLY_WITHHELD_NOTICE, result.onlyWithheldNotice());
    assertTrue(
        result.summaryMarkdown().contains("The fixed rules found no committed key or credential."),
        result.summaryMarkdown());
    assertTrue(
        result.summaryMarkdown().contains(SummaryCall.ONLY_WITHHELD_PURPOSE),
        result.summaryMarkdown());
    assertEquals(
        ReviewConfidence.Reason.PARTIAL_COVERAGE, ReviewConfidence.of(result, result).reason());
  }

  @Test
  void failingCiDoesNotTurnTheHoldIntoOneACiReadingLifts() {
    var ctx = context(List.of(CredentialFiles.added(".npmrc", "registry=https://r.example/")));
    var response = reviewed(mock(AiReviewService.class), ctx, session());
    var failing =
        new CiStatusEvaluator.CiEvaluation(
            List.of(new ReviewResult.CiCheck("build", "check-run", "failing", "failure")), false);

    var result =
        verdicts().build(ctx, response, failing, planner().plan(ctx.reviewableFiles(), 0, 4));

    assertEquals(ReviewState.COMMENT, result.reviewState());
    assertTrue(result.onlyWithheldFiles());
    assertFalse(result.heldOnCiOnly(), "a green CI must not post the approval");
    assertTrue(
        VerdictBuilder.checkSummaryForResult(result, BOT, f -> ManifestThreads.Presence.PRESENT)
            .endsWith(ReviewResult.ONLY_WITHHELD_BRIEF));
  }

  @Test
  void aMixedPullRequestIsApprovedAndItsScopeNoteNamesTheWithheldFile() {
    var npmrc = CredentialFiles.added(".npmrc", "registry=https://registry.npmjs.org/");
    var ctx = context(List.of(app(), npmrc));
    var plan = planner().plan(ctx.reviewableFiles(), 10_000, 4);

    var result = verdicts().build(ctx, ReviewResponse.builder().build(), CI_CLEAR, plan);

    assertEquals(ReviewState.APPROVE, result.reviewState());
    assertFalse(result.onlyWithheldFiles());
    assertEquals("", result.onlyWithheldNotice());
    assertTrue(
        result
            .summaryMarkdown()
            .contains(
                "1 file checked by fixed rules only: the content is withheld from AI review by"
                    + " configuration (.npmrc)"),
        result.summaryMarkdown());
  }

  @Test
  void aFindingOnAWithheldFileRequestsChangesWithNoHoldBesideIt() {
    var ctx = context(List.of(credentials.added(CredentialFiles.ENV)));
    var response = reviewed(mock(AiReviewService.class), ctx, session());

    var result =
        verdicts().build(ctx, response, CI_CLEAR, planner().plan(ctx.reviewableFiles(), 0, 4));

    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
    assertFalse(result.onlyWithheldFiles(), "the finding is the reason, not the hold");
    // The bot's own finding has a line to stand on, and the resolver holds none of its text.
    var finding = response.findings().getFirst();
    assertTrue(ctx.lineResolver().resolveRightSideLine(".env", finding.line()).isPresent());
    assertEquals("", ctx.lineResolver().getLineText(".env", finding.line()));
    assertTrue(ctx.lineResolver().isFindingPresent(".env", null));
    assertTrue(ctx.lineResolver().isTextWithheld(".env"));
    assertFalse(ctx.lineResolver().isTextWithheld("src/App.java"));
    assertFalse(ctx.lineResolver().isTextWithheld(null));
  }

  @Test
  void theStandInScreenLeavesAFindingOnAWithheldFileAlone() {
    var ctx = context(List.of(credentials.added(CredentialFiles.ENV)));
    var scan = new SecurityScan(true, false, 3.5, List.of());
    var raised = scan.scan(ctx.scanFiles()).detections().getFirst().finding();
    var guess =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(".env")
            .line(raised.line())
            .title("API_TOKEN secret is exposed in the repository")
            .description("The token is committed.")
            .build();

    // Its lines hold no text here, so nothing shows that they assign a stand-in.
    assertFalse(scan.reportsStandInSecret(guess, ctx.lineResolver()));
    assertFalse(scan.reportsCarriedStandInSecret(raised, 0, ctx.lineResolver()));
  }

  private static VerdictBuilder verdicts() {
    return new VerdictBuilder(
        new PrSummaryGenerator(false),
        new FollowUpAnalyzer(TestMappers.strict()),
        BOT,
        BlockingStrictness.BALANCED);
  }

  @Test
  void aLongerFormOfAWithheldPathIsKnownAsTheSameFile() {
    var ctx = context(List.of(credentials.added(CredentialFiles.KEY)));

    assertTrue(ctx.lineResolver().isTextWithheld("repo/deploy/id_rsa"));
    assertFalse(ctx.lineResolver().isTextWithheld("deploy/id_rsa.pub"));
  }

  @Test
  void aHoldOnWithheldFilesIsNotReadAsAHoldOnCoverage() {
    // A line cap can leave out a section of a pull request that changes only withheld files.
    var held =
        ReviewResult.builder(
                List.of(),
                new ReviewResult.Verdict(
                    ReviewState.COMMENT, false, ReviewResult.CheckRunSettings.DEFAULT, false, true))
            .omittedFiles(1)
            .build();

    assertTrue(held.truncated());
    assertFalse(held.heldOnCoverageOnly());
  }

  @Test
  void theHoldsOwnNoticeIsReadAsAStatusBody() {
    assertTrue(FollowUpAnalyzer.isSelfAuthoredStatusBody(ReviewResult.ONLY_WITHHELD_NOTICE));
  }

  @Test
  void theScopeNoteSaysWhenTheRepositorysOwnListCouldNotBeRead() {
    var ctx =
        context(List.of(app())).toBuilder()
            .repoSettings(RepoSettings.EMPTY.withWithheldFiles(List.of(), true))
            .build();
    var plan = planner().plan(ctx.reviewableFiles(), 10_000, 4);

    var unread = verdicts().build(ctx, ReviewResponse.builder().build(), CI_CLEAR, plan);
    var read =
        verdicts().build(context(List.of(app())), ReviewResponse.builder().build(), CI_CLEAR, plan);

    assertTrue(
        unread
            .summaryMarkdown()
            .contains(
                "This repository's own list of files to withhold from AI review could not be"
                    + " fully read, so a file only it names may have been sent"),
        unread.summaryMarkdown());
    assertEquals(ReviewState.APPROVE, unread.reviewState());
    assertFalse(read.summaryMarkdown().contains("could not be read"), read.summaryMarkdown());
  }
}
