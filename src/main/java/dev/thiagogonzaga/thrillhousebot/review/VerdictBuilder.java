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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewDimension;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.stream.Stream;

/**
 * Builds the {@link ReviewResult} verdict from the model response and the review's gating inputs,
 * and derives the check-run conclusion/title/summary. The decision core: a review approves only
 * when there are no outstanding new findings AND no unresolved previous findings (backstop), no
 * offending CI checks (when CI gating is {@link CiGatingMode#STRICT}), and the diff was not
 * truncated.
 */
@ApplicationScoped
public class VerdictBuilder {

  private final PrSummaryGenerator summaryGenerator;
  private final FollowUpAnalyzer followUpAnalyzer;
  private final BotIdentity botIdentity;
  private final CiGatingMode ciGating;
  private final ReviewResult.CheckRunSettings checkRunSettings;
  private final SecurityScan securityScan;
  private final IntSupplier maxReviewComments;

  /** The cap the test convenience constructors fall back to when no explicit supplier is given. */
  private static final IntSupplier UNLIMITED_REVIEW_COMMENTS = () -> Integer.MAX_VALUE;

  @Inject
  public VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      ThrillhouseConfig config,
      SecurityScan securityScan) {
    this(
        summaryGenerator,
        followUpAnalyzer,
        botIdentity,
        CiGatingMode.parse(config.review().ciGating()),
        new ReviewResult.CheckRunSettings(
            CheckFailOn.fromString(config.review().checkFailOn()).orElse(CheckFailOn.BLOCKING),
            BlockingStrictness.fromString(config.review().blockingStrictness())
                .orElse(BlockingStrictness.BALANCED)),
        securityScan,
        () -> config.review().maxReviewComments());
  }

  /** Visible for tests: the configured gating and blocking modes, with the security scan off. */
  VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      ThrillhouseConfig config) {
    this(summaryGenerator, followUpAnalyzer, botIdentity, config, SecurityScan.disabled());
  }

  /** Visible for tests; defaults to fail-closed CI gating and balanced blocking. */
  VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity) {
    this(
        summaryGenerator,
        followUpAnalyzer,
        botIdentity,
        CiGatingMode.STRICT,
        BlockingStrictness.BALANCED);
  }

  /** Visible for tests: pins CI gating; blocking stays {@link BlockingStrictness#BALANCED}. */
  VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      CiGatingMode ciGating) {
    this(summaryGenerator, followUpAnalyzer, botIdentity, ciGating, BlockingStrictness.BALANCED);
  }

  /** Visible for tests: pins blocking mode; CI gating stays {@link CiGatingMode#STRICT}. */
  VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      BlockingStrictness blockingStrictness) {
    this(summaryGenerator, followUpAnalyzer, botIdentity, CiGatingMode.STRICT, blockingStrictness);
  }

  /**
   * Visible for tests: pins check-fail-on mode; CI gating stays {@link CiGatingMode#STRICT} and
   * blocking stays {@link BlockingStrictness#BALANCED}.
   */
  VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      CheckFailOn checkFailOn) {
    this(
        summaryGenerator,
        followUpAnalyzer,
        botIdentity,
        CiGatingMode.STRICT,
        new ReviewResult.CheckRunSettings(checkFailOn, BlockingStrictness.BALANCED),
        SecurityScan.disabled());
  }

  /** Visible for tests: pins both modes, with the security scan off. */
  VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      CiGatingMode ciGating,
      BlockingStrictness blockingStrictness) {
    this(
        summaryGenerator,
        followUpAnalyzer,
        botIdentity,
        ciGating,
        blockingStrictness,
        SecurityScan.disabled());
  }

  VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      CiGatingMode ciGating,
      BlockingStrictness blockingStrictness,
      SecurityScan securityScan) {
    this(
        summaryGenerator,
        followUpAnalyzer,
        botIdentity,
        ciGating,
        new ReviewResult.CheckRunSettings(CheckFailOn.BLOCKING, blockingStrictness),
        securityScan,
        UNLIMITED_REVIEW_COMMENTS);
  }

  /**
   * @param maxReviewComments the cap on inline comments a round posts, which decides which of the
   *     round's findings are set to get a thread ({@link ManifestThreads#setToPost})
   */
  VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      CiGatingMode ciGating,
      BlockingStrictness blockingStrictness,
      SecurityScan securityScan,
      IntSupplier maxReviewComments) {
    this(
        summaryGenerator,
        followUpAnalyzer,
        botIdentity,
        ciGating,
        new ReviewResult.CheckRunSettings(CheckFailOn.BLOCKING, blockingStrictness),
        securityScan,
        maxReviewComments);
  }

  VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      CiGatingMode ciGating,
      ReviewResult.CheckRunSettings checkRunSettings,
      SecurityScan securityScan) {
    this(
        summaryGenerator,
        followUpAnalyzer,
        botIdentity,
        ciGating,
        checkRunSettings,
        securityScan,
        UNLIMITED_REVIEW_COMMENTS);
  }

  VerdictBuilder(
      PrSummaryGenerator summaryGenerator,
      FollowUpAnalyzer followUpAnalyzer,
      BotIdentity botIdentity,
      CiGatingMode ciGating,
      ReviewResult.CheckRunSettings checkRunSettings,
      SecurityScan securityScan,
      IntSupplier maxReviewComments) {
    this.summaryGenerator = summaryGenerator;
    this.followUpAnalyzer = followUpAnalyzer;
    this.botIdentity = botIdentity;
    this.ciGating = ciGating == null ? CiGatingMode.STRICT : ciGating;
    this.checkRunSettings =
        checkRunSettings == null ? ReviewResult.CheckRunSettings.DEFAULT : checkRunSettings;
    this.securityScan = securityScan;
    this.maxReviewComments = maxReviewComments;
  }

  /**
   * Builds the verdict from the loaded context and the refined model response: derives the diff
   * stats and changed-file rows, the unresolved previous findings, and the deterministic backstop
   * (the bot's own prior findings the model silently dropped but that are still present in this
   * diff — gated on {@code hasContext}, spanning every prior round), then delegates to {@link
   * #buildResult}. Keeps the APPROVE-gating guards in one place.
   */
  ReviewResult build(
      ReviewContextLoader.ReviewContext ctx,
      ReviewResponse aiResponse,
      CiStatusEvaluator.CiEvaluation ciEvaluation,
      DiffBudgetPlanner.BudgetPlan plan) {
    return build(ctx, aiResponse, ciEvaluation, plan, "");
  }

  /**
   * {@link #build(ReviewContextLoader.ReviewContext, ReviewResponse,
   * CiStatusEvaluator.CiEvaluation, DiffBudgetPlanner.BudgetPlan)}, with the Description vs.
   * Implementation section held to {@code claimText}, the PR title and description and the
   * linked-issue section the review read (#1074); blank for none known.
   */
  ReviewResult build(
      ReviewContextLoader.ReviewContext ctx,
      ReviewResponse aiResponse,
      CiStatusEvaluator.CiEvaluation ciEvaluation,
      DiffBudgetPlanner.BudgetPlan plan,
      String claimText) {
    return build(ctx, aiResponse, ciEvaluation, plan, claimText, CiFailureCitations.NONE);
  }

  /**
   * {@link #build(ReviewContextLoader.ReviewContext, ReviewResponse,
   * CiStatusEvaluator.CiEvaluation, DiffBudgetPlanner.BudgetPlan, String)} for a review given a
   * CI-failure section: {@code ciCitations} reads it back, and the summary's sentence on each
   * failing check is computed from it (#1075).
   */
  ReviewResult build(
      ReviewContextLoader.ReviewContext ctx,
      ReviewResponse aiResponse,
      CiStatusEvaluator.CiEvaluation ciEvaluation,
      DiffBudgetPlanner.BudgetPlan plan,
      String claimText,
      CiFailureCitations ciCitations) {
    return build(ctx, aiResponse, ciEvaluation, plan, claimText, ciCitations, "");
  }

  /**
   * {@link #build(ReviewContextLoader.ReviewContext, ReviewResponse,
   * CiStatusEvaluator.CiEvaluation, DiffBudgetPlanner.BudgetPlan, String, CiFailureCitations)}
   * given the linked-issue section on its own: with one issue linked, the summary names each
   * criterion the round states unmet (#1093).
   */
  ReviewResult build(
      ReviewContextLoader.ReviewContext ctx,
      ReviewResponse aiResponse,
      CiStatusEvaluator.CiEvaluation ciEvaluation,
      DiffBudgetPlanner.BudgetPlan plan,
      String claimText,
      CiFailureCitations ciCitations,
      String linkedIssues) {
    return build(
        ctx,
        aiResponse,
        ciEvaluation,
        plan,
        claimText,
        ciCitations,
        new LinkedIssueContext(linkedIssues, BaseCodeCitations.NONE));
  }

  /**
   * The linked-issue section a review read and the code its PR description cites (#1148).
   *
   * @param section the unfenced linked-issue section, {@code ""} when none
   * @param baseCode the description's citations; a linked-issue criterion it shows met on the base
   *     branch is listed as met by existing code, not as unmet
   * @param verdicts the review calls' verdicts on the issue's criteria (#1200); a criterion they
   *     judge unmet gets its line even when nothing else the round wrote names it
   * @param head the head commit under review, {@code ""} when not known; a stored verdict gives its
   *     criterion's line only on the commit it was given on ({@link LinkedIssueRecords})
   */
  record LinkedIssueContext(
      String section,
      BaseCodeCitations baseCode,
      List<ReviewResponse.CriterionVerdict> verdicts,
      String head) {

    LinkedIssueContext {
      verdicts = List.copyOf(Objects.requireNonNullElse(verdicts, List.of()));
    }

    /** The context of a review whose calls judged no criterion. */
    LinkedIssueContext(String section, BaseCodeCitations baseCode) {
      this(section, baseCode, List.of(), "");
    }
  }

  /**
   * Orchestrator-level pipeline settings and context flags for the clean-pass "What was checked"
   * summary (#1586).
   */
  record CheckedInputs(
      boolean verifierEnabled,
      boolean dimensionRoutingEnabled,
      int learningsCount,
      boolean staticAnalysisUsed,
      boolean ciFailureContextUsed) {
    static final CheckedInputs EMPTY = new CheckedInputs(false, false, 0, false, false);
  }

  /**
   * What the summary is held to and reports beside the response: the claim text the Description vs.
   * Implementation section is held to, the CI-failure section read back, the linked-issue context,
   * the pipeline's checked inputs and, for the summary footer, the dashboard session URL and the
   * reviewed head commit (#1452). Also the PR title and description the review read, alone and
   * unfenced ({@code prText}), from which the older findings the prompt numbered are listed again
   * (#1701); blank for none known, which lists none for what the description no longer says. The
   * claim text cannot stand in for it: it adds the linked-issue section, which the prompt's listing
   * did not read.
   */
  record RoundSources(
      String claimText,
      CiFailureCitations ciCitations,
      LinkedIssueContext linked,
      CheckedInputs checkedInputs,
      String sessionUrl,
      String commitSha,
      String prText) {

    RoundSources {
      claimText = Objects.requireNonNullElse(claimText, "");
      ciCitations = Objects.requireNonNullElse(ciCitations, CiFailureCitations.NONE);
      linked =
          Objects.requireNonNullElse(linked, new LinkedIssueContext("", BaseCodeCitations.NONE));
      checkedInputs = Objects.requireNonNullElse(checkedInputs, CheckedInputs.EMPTY);
      prText = Objects.requireNonNullElse(prText, "");
    }

    RoundSources(
        String claimText,
        CiFailureCitations ciCitations,
        LinkedIssueContext linked,
        CheckedInputs checkedInputs,
        String sessionUrl,
        String commitSha) {
      this(claimText, ciCitations, linked, checkedInputs, sessionUrl, commitSha, "");
    }

    RoundSources(
        String claimText,
        CiFailureCitations ciCitations,
        LinkedIssueContext linked,
        String sessionUrl,
        String commitSha) {
      this(claimText, ciCitations, linked, CheckedInputs.EMPTY, sessionUrl, commitSha);
    }
  }

  /**
   * {@link #build(ReviewContextLoader.ReviewContext, ReviewResponse,
   * CiStatusEvaluator.CiEvaluation, DiffBudgetPlanner.BudgetPlan, String, CiFailureCitations,
   * String)} given the linked-issue section together with the code the PR description cites.
   */
  ReviewResult build(
      ReviewContextLoader.ReviewContext ctx,
      ReviewResponse aiResponse,
      CiStatusEvaluator.CiEvaluation ciEvaluation,
      DiffBudgetPlanner.BudgetPlan plan,
      String claimText,
      CiFailureCitations ciCitations,
      LinkedIssueContext linked) {
    return build(
        ctx,
        aiResponse,
        ciEvaluation,
        plan,
        new RoundSources(claimText, ciCitations, linked, CheckedInputs.EMPTY, null, null));
  }

  ReviewResult build(
      ReviewContextLoader.ReviewContext ctx,
      ReviewResponse aiResponse,
      CiStatusEvaluator.CiEvaluation ciEvaluation,
      DiffBudgetPlanner.BudgetPlan plan,
      RoundSources inputs) {
    var claimText = inputs.claimText();
    var ciCitations = inputs.ciCitations();
    var linked = inputs.linked();
    var checkedInputs = inputs.checkedInputs();
    // Budgeted: plan omitted + clipped files, with any file a failed batch left uncovered folded
    // into the omitted set (effective*); legacy: line-cap count — never sum both. Patchless files
    // are the one class both lanes carry (#785): the line cap counts sections it dropped, and a
    // file GitHub returned no content for is a gap whether or not its bare header fit, so the
    // legacy lane adds that class to its count rather than losing it. Files skipped at
    // the token spend ceiling gate approval through the same omitted set but are pulled out into
    // their own class here, so the disclosure names the ceiling — a different cause with a
    // different fix — instead of blaming the diff budget (and never lists a file twice). Files
    // whose batch response was cut but salvaged (#500) are a further class: partially reviewed,
    // holding approval like the others, disclosed with the response cut as the reason — and a file
    // both clipped and response-cut is disclosed once, under the stronger (output-side) statement.
    // Files a failed review call left uncovered are pulled out the same way (#655): they gate
    // approval through the omitted set, but the disclosure says the call did not complete rather
    // than blaming the diff budget.
    var ceilingSkipped = plan.spendCeilingSkippedFiles();
    var callFailed = withoutNames(plan.runtimeUncoveredFiles(), ceilingSkipped);
    var responseCut = plan.responseCutFiles();
    var clipped = withoutNames(plan.effectiveClippedFiles(), responseCut);
    // Verification coverage rides on the detail whichever lane built it (#623): unlike the file
    // classes it does not depend on the plan being budgeted — the legacy uncapped single call
    // verifies its findings too, and an unverified set must disclose on that lane as well.
    var verificationCoverage = postedCoverage(plan.verificationCoverage(), aiResponse.findings());
    // #1959: a withheld file with a change that GitHub gave no diff content for was read by
    // nothing, the fixed rules included, so it holds approval and is named as any such file is.
    var withheldCoverage = securityScan.withheldCoverage(ctx.reviewableFiles());
    var patchless = withNames(plan.patchlessFiles(), withheldCoverage.unread());
    var truncation =
        plan.budgeted()
            ? ReviewResult.TruncationDetail.builder()
                .omittedFileNames(
                    withoutNames(
                        withoutNames(plan.effectiveOmittedFiles(), ceilingSkipped), callFailed))
                .clippedFileNames(clipped)
                // Patchless files are their own class (#628): they hold approval like an omission,
                // but the disclosure must say GitHub returned no content, not blame the budget.
                .patchlessFileNames(patchless)
                .spendCeilingSkippedFileNames(ceilingSkipped)
                .responseCutFileNames(responseCut)
                .callFailedFileNames(callFailed)
                .summaryDegradation(plan.summaryDegradation())
                .verification(verificationCoverage)
                .callFailureCauses(plan.callFailureCauses())
                .build()
            : ReviewResult.TruncationDetail.builder()
                .patchlessFileNames(patchless)
                .summaryDegradation(plan.summaryDegradation())
                .verification(verificationCoverage)
                .build();
    var omitted =
        plan.budgeted()
            ? plan.effectiveOmittedFiles().size()
                + clipped.size()
                + responseCut.size()
                + patchless.size()
            : ctx.omittedFiles() + patchless.size();
    // GitHub PR-level totals when available; ignore-glob drops can undercount diff-derived stats.
    // Pure renames are excluded from reviewableFiles for AI budget (#386) but still belong in the
    // fallback file count / walkthrough when PR totals could not be fetched.
    var overviewFiles = overviewFiles(ctx);
    var diffStats =
        DiffStats.fromFiles(overviewFiles, omitted, truncation)
            .withAuthoritativeTotals(ctx.prTotals());
    // Rows are dropped for every never-reviewed class — planned/runtime omissions AND ceiling
    // skips (the detail keeps them separate only so the disclosure names the ceiling) — while
    // clipped and response-cut files keep theirs: those were partially reviewed.
    var omittedNames = new HashSet<>(truncation.omittedFileNames());
    omittedNames.addAll(truncation.patchlessFileNames());
    omittedNames.addAll(truncation.spendCeilingSkippedFileNames());
    omittedNames.addAll(truncation.callFailedFileNames());
    var changedFiles =
        toChangedFiles(
            overviewFiles.stream()
                .filter(f -> !ReviewDiffFormatter.namesContain(omittedNames, f.filename()))
                .toList());
    // A model-reported "unresolved" whose targeted code left the diff (force-push) becomes
    // "superseded" before the gates run, so a vanished finding never holds APPROVE (#336).
    // Skip the DiffLineResolver when there are no statuses — first reviews and empty-status
    // paths must not pay for a patch re-parse (#135).
    // #1319: a status on an older round's finding the prompt numbered after the effective round's
    // is not the effective round's; its "resolved" goes to the backstop by the finding's key.
    // A "justified" stands only with a maintainer behind it: the model reads every thread reply,
    // and one from an author without confirmed write access cannot close a finding.
    // The model's statuses are taken in here on every lane: anything it may not give, such as
    // the bot's own "superseded", is an "unresolved" before it is weighed or stored.
    var modelStatuses =
        FollowUpAnalyzer.asTheModelMayGive(aiResponse.previousFindingsStatus(), botIdentity);
    var rawStatuses =
        FollowUpAnalyzer.withoutUnconfirmedDeclines(
            ctx.previousFindingsList(),
            FollowUpAnalyzer.effectiveRoundStatuses(
                ctx, modelStatuses, botIdentity, inputs.prText()),
            ctx.inlineComments(),
            botIdentity,
            ctx.verifiedWriters());
    var earlierResolutions =
        FollowUpAnalyzer.earlierRoundResolutions(ctx, modelStatuses, botIdentity, inputs.prText());
    // #1318/#1319: nothing whose file is unchanged since the round that raised it is superseded.
    var previousRound = FollowUpAnalyzer.effectivePreviousRoundIndex(ctx.priorAiResponses());
    var currentRenameTargets = renameTargets(ctx.files());
    // Ids a newer round already closed must not be re-superseded — that phantom supersede would
    // pin hasSupersededPrevious on and re-post the summary every push (#470).
    var settledIds = FollowUpAnalyzer.settledPreviousIds(ctx.priorAiResponses());
    var effectiveStatuses =
        followUpAnalyzer.supersedeVanished(
            ctx.previousAiResponseJson(),
            rawStatuses,
            rawStatuses.isEmpty() ? null : ctx.lineResolver(),
            currentRenameTargets,
            settledIds,
            previousRound);
    if (ctx.hasContext()) {
      effectiveStatuses =
          followUpAnalyzer.addUnreportedVanished(
              ctx.previousFindingsList(),
              effectiveStatuses,
              ctx.lineResolver(),
              currentRenameTargets,
              settledIds,
              previousRound);
    }
    // Nothing can have left the diff when the head is the one the findings were raised on: an
    // anchor that did not match there (a redacted secret quote, a drifted quote) stays open (#932).
    effectiveStatuses =
        FollowUpAnalyzer.holdSupersededOnUnchangedHead(
            effectiveStatuses, ctx.previousRoundHeadUnchanged());
    // A maintainer's decline is a claim, not ground truth: a "justified" whose stated reason the
    // reviewed code plainly contradicts goes back to "unresolved" for one more round (#169). A
    // decline written on the PR conversation — the only place a finding with no thread can be
    // declined — is applied and re-checked the same way here (#709).
    // Read at most once for the re-check here and the backstop's own below (#947).
    var reviewedCode = ReviewContextLoader.memoize(() -> reviewedCode(ctx, plan));
    var directiveRound = FollowUpAnalyzer.PreviousRound.over(ctx.priorAiResponses());
    effectiveStatuses =
        followUpAnalyzer.recheckDeclines(
            directiveRound,
            effectiveStatuses,
            ctx.inlineComments(),
            ctx.conversationComments(),
            botIdentity,
            ctx.verifiedWriters(),
            reviewedCode);
    // A finding that never posted inline has no thread to reply on, so the only maintainer action
    // that can close it is an "@thrillhousebot resolved" comment naming it on the PR conversation
    // (#548). The model never sees that conversation, so its "unresolved" is rewritten here. The
    // same directive replied on the finding's own thread is applied too (#1066).
    effectiveStatuses =
        followUpAnalyzer.clearNamedInConversation(
            directiveRound,
            effectiveStatuses,
            ConversationComments.of(ctx, botIdentity),
            ctx.inlineComments(),
            botIdentity,
            ctx.verifiedWriters());
    // #1410: the model may report a finding an earlier round recorded declined, and the directive
    // that declined it then answers again. That is the decline already counted, not a new one.
    effectiveStatuses = withoutRepeatedDeclines(ctx, effectiveStatuses);
    // "Still present" counts these statuses and the summary lists one finding per id, so an id
    // reported unresolved twice, or one naming no finding, must not be counted either (#934).
    effectiveStatuses =
        FollowUpAnalyzer.withoutPhantomUnresolved(ctx.previousFindingsList(), effectiveStatuses);
    // #1631: a finding carried open that reports a secret on lines assigning only an interpolation
    // or a placeholder is closed, as a new one is dropped, with three more rails for a line read a
    // round or more later. The effective round's close is recorded by its id here, after the
    // duplicates above are gone so each id is closed once, and later rounds settle it; an older
    // round's is the backstop's. Whatever a maintainer said keeps its weight.
    BiPredicate<ReviewResponse.Finding, Integer> standIns =
        (finding, round) ->
            securityScan.reportsCarriedStandInSecret(finding, round, ctx.lineResolver());
    if (ctx.hasContext()) {
      effectiveStatuses =
          FollowUpAnalyzer.closeStandInSecrets(ctx, effectiveStatuses, botIdentity, standIns);
    }
    // A double-check item that a later round, or this one, raised again as a thread, or as an
    // item rated no lower, is one defect with its later copy, which is the one counted (#951). A
    // stored round's copy counts as a thread only when its thread is on the pull request. An
    // earlier round's replacement already carries it, so its status and hold leave; this round's
    // own replacement carries it below.
    // An item this round's own finding replaced was still open coming in, so it keeps a "still
    // present" status, carried by that finding, and the finding is listed as open since an
    // earlier review rather than as new (#969).
    var setToPost = ReviewContextLoader.memoize(() -> setToPost(aiResponse.findings(), ctx));
    var threads =
        new FollowUpAnalyzer.Threads(
            ctx.inlineComments(),
            botIdentity,
            f -> setToPost.get().contains(ManifestThreads.manifestKey(Finding.fromAiResponse(f))));
    var replaced =
        FollowUpAnalyzer.replacedPriors(ctx.priorAiResponses(), aiResponse.findings(), threads);
    var replacedNow =
        FollowUpAnalyzer.replacedThisRound(ctx.priorAiResponses(), aiResponse.findings(), threads);
    effectiveStatuses =
        FollowUpAnalyzer.withoutReplaced(
            ctx.previousFindingsList(), effectiveStatuses, replaced, replacedNow);
    var effectiveResponse =
        ReviewResponse.builder()
            .findings(aiResponse.findings())
            .previousFindingsStatus(effectiveStatuses)
            .summary(aiResponse.summary())
            .build();
    // Lazily resolve the shared DiffLineResolver only when the backstop runs — first reviews and
    // other no-context paths never pay for a patch re-parse here (FindingPipeline / postReview
    // still share the same memoized supplier when they need it).
    var held =
        ctx.hasContext()
            ? followUpAnalyzer
                .heldPreviousFindings(
                    ctx,
                    Stream.concat(effectiveStatuses.stream(), earlierResolutions.stream()).toList(),
                    botIdentity,
                    currentRenameTargets,
                    reviewedCode,
                    standIns)
                .stream()
                .map(hold -> FollowUpAnalyzer.carriedByReplacement(hold, replaced, replacedNow))
                .filter(Objects::nonNull)
                .toList()
            : List.<FollowUpAnalyzer.HeldPrevious>of();
    var backstopStatuses =
        held.stream().map(hold -> hold.status().declinedSince(ctx.openBefore())).toList();
    // The summary is edited in place every round (#868), so it must describe the pull request as
    // it stands, not only this round: every earlier finding still open, beside the new ones (#917).
    // Taken from the same statuses and holds the gate and the "Still present" count use, one entry
    // per open finding by identity, so the lists and that count cannot disagree about what is open
    // (#934). The verdict is computed over this same set (#948): the model's unresolved ids alone
    // missed every finding only the backstop holds — all of an older round's, once a later round
    // raised anything — so a round could list an open CRITICAL and still end as COMMENT.
    // A finding raised again under its own file, line and title is listed as the earlier copy
    // while that copy blocks and the later does not, or is the double-check item whose thread
    // never reached the pull request.
    var listedAs = new IdentityHashMap<>(replacedNow);
    listedAs.putAll(FollowUpAnalyzer.listedAsEarlierCopy(ctx.priorAiResponses(), threads));
    var openPrevious =
        FollowUpAnalyzer.stillOpenFindings(
            ctx.previousFindingsList(), effectiveStatuses, held, listedAs);
    return buildResult(
        effectiveResponse,
        ctx.isFirstVisibleReview(),
        diffStats,
        new SummaryInputs(
            changedFiles,
            ReviewDiffFormatter.formatPureRenameRollup(
                ReviewDiffFormatter.pureRenameFiles(ctx.files())),
            ReviewDiffFormatter.formatIgnoredFiles(ctx.files(), ctx.reviewableFiles()),
            ReviewDiffFormatter.formatUnmatchedIgnoreGlobs(ctx.unmatchedIgnoreGlobs()),
            PatchCoverageResolver.formatScopeNote(ctx.coverageArtifactRefusal()),
            SupersededFindingsCarryover.formatScopeNote(
                ctx.carried(), effectiveResponse.findings()),
            plan.reasoningStepDown().scopeNote(),
            securityScan.formatWaivers(ctx.scanFiles()),
            openPrevious,
            PriorOverviewCarryover.carried(effectiveResponse.summary(), ctx),
            ciCitations,
            new PrSummaryGenerator.SummaryInputs(
                PrSummaryGenerator.DescriptionSources.builder()
                    .claimText(claimText)
                    // On the head the previous round reviewed, the findings it named stay named
                    // while open (#1074): nothing the section is about has changed there.
                    .previouslyNamed(
                        ctx.previousRoundHeadUnchanged()
                            ? DescriptionGapCarryover.previousFindingReferences(
                                ctx.conversationComments(), botIdentity)
                            : Set.of())
                    .linkedIssues(linked.section())
                    .baseCode(linked.baseCode())
                    .criterionVerdicts(linked.verdicts())
                    .previousFindings(ctx.previousFindingsList())
                    .addedCode(addedCode(ctx.files()))
                    // The criteria the rounds on this head leave unmet, as data: never read back
                    // from the posted comment. The response carries this round's own verdicts.
                    .records(
                        LinkedIssueRecords.standing(
                            aiResponse.linkedIssueCriteria(),
                            ctx.priorAiResponses(),
                            linked.section(),
                            linked.head()))
                    .checked(
                        checkedScope(
                            ctx,
                            omitted,
                            verificationCoverage,
                            ciEvaluation,
                            linked,
                            checkedInputs))
                    .build(),
                inputs.sessionUrl(),
                inputs.commitSha(),
                "",
                ctx.reviewLanguage(),
                ctx.files().stream().map(GitHubPullRequestClient.FileDiff::filename).toList()),
            new ReviewResult.CheckRunSettings(
                effectiveCheckFailOn(ctx.repoCheckFailOn()), checkRunSettings.blockingStrictness()),
            ctx.heldUntilPush(),
            WithheldFiles.formatScopeNote(withheldCoverage)
                + WithheldFiles.formatUnreadList(ctx.repoSettings()),
            ctx.onlyWithheldFiles()),
        ciEvaluation,
        backstopStatuses,
        ctx.priorRoundsUnreadable());
  }

  /**
   * {@code statuses} without a {@code justified} on a finding of the effective previous round whose
   * row said a maintainer declined it before this round started (#1410): what the round has when
   * the model says nothing of a settled finding. One reopened since is open in its row and keeps
   * its status, and so does every one when the rows could not be read.
   */
  private static List<ReviewResponse.PreviousFindingStatus> withoutRepeatedDeclines(
      ReviewContextLoader.ReviewContext ctx, List<ReviewResponse.PreviousFindingStatus> statuses) {
    var previous = ctx.previousFindingsList();
    var declinedBefore = new HashSet<Integer>();
    for (var i = 0; i < previous.size(); i++) {
      var key = FindingLedger.Subject.of(previous.get(i)).key();
      if (ctx.declinedBefore().contains(key) && !ctx.openBefore().contains(key)) {
        declinedBefore.add(i + 1);
      }
    }
    return statuses.stream()
        .filter(
            status ->
                !ClosedFindingNames.JUSTIFIED.equalsIgnoreCase(status.status())
                    || !declinedBefore.contains(status.id()))
        .toList();
  }

  private PrSummaryGenerator.CheckedScope checkedScope(
      ReviewContextLoader.ReviewContext ctx,
      int omitted,
      VerificationCoverage verificationCoverage,
      CiStatusEvaluator.CiEvaluation ciEvaluation,
      LinkedIssueContext linked,
      CheckedInputs checkedInputs) {
    var inputs = Objects.requireNonNullElse(checkedInputs, CheckedInputs.EMPTY);
    int pureRenames = ReviewDiffFormatter.pureRenameFiles(ctx.files()).size();
    var reviewableNames = ReviewDiffFormatter.namesOf(ctx.reviewableFiles());
    int ignoredFiles =
        (int)
            ctx.files().stream()
                .filter(
                    f ->
                        !ReviewDiffFormatter.isPureRename(f)
                            && !reviewableNames.contains(f.filename()))
                .count();
    int reviewedFiles = Math.max(0, ctx.reviewableFiles().size() - omitted);
    List<String> dimensions;
    if (reviewedFiles <= 0) {
      dimensions = List.of();
    } else if (inputs.dimensionRoutingEnabled()) {
      var routed = ReviewDimensionRouter.routeFiles(ctx.reviewableFiles()).dimensions();
      dimensions =
          Arrays.stream(ReviewDimension.values())
              .filter(routed::contains)
              .map(ReviewDimension::dimensionName)
              .toList();
    } else {
      dimensions =
          Arrays.stream(ReviewDimension.values()).map(ReviewDimension::dimensionName).toList();
    }
    boolean verifierRan =
        inputs.verifierEnabled()
            && verificationCoverage.candidates() > 0
            && !verificationCoverage.disclosed();
    int verifierCandidates = verifierRan ? verificationCoverage.candidates() : 0;
    boolean secretScanRan = securityScan.secretsEnabled() && !ctx.reviewableFiles().isEmpty();
    boolean iacScanRan = securityScan.iacEnabled() && !ctx.reviewableFiles().isEmpty();
    String ciGatingStatus =
        ciGating != CiGatingMode.OFF
                && !ciEvaluation.unreadable()
                && ciEvaluation.offendingChecks().isEmpty()
            ? ciGating.name().toLowerCase(Locale.ROOT)
            : "";
    int linkedIssuesCount = TicketContextResolver.linkedKeys(linked.section()).size();
    boolean patchCoverageUsed = ctx.patchCoverage() != null && !ctx.patchCoverage().isBlank();
    int pathRulesCount =
        ctx.pathInstructions() == null ? 0 : ctx.pathInstructions().scopes().size();
    String instructionsSource =
        ctx.instructions() != null
                && ctx.instructions().content() != null
                && !ctx.instructions().content().isBlank()
            ? ctx.instructions().source()
            : "";
    boolean configKeyContextUsed =
        ctx.configKeyContext() != null && !ctx.configKeyContext().isBlank();
    return new PrSummaryGenerator.CheckedScope(
        reviewedFiles,
        pureRenames,
        ignoredFiles,
        dimensions,
        inputs.dimensionRoutingEnabled(),
        verifierRan,
        verifierCandidates,
        secretScanRan,
        iacScanRan,
        ciGatingStatus,
        inputs.staticAnalysisUsed(),
        inputs.ciFailureContextUsed(),
        linkedIssuesCount,
        patchCoverageUsed,
        inputs.learningsCount(),
        pathRulesCount,
        instructionsSource,
        configKeyContextUsed);
  }

  private CheckFailOn effectiveCheckFailOn(CheckFailOn repoOverride) {
    return repoOverride != null ? repoOverride : checkRunSettings.checkFailOn();
  }

  /**
   * The keys of this round's findings the publisher is set to open a thread for ({@link
   * ManifestThreads#setToPost}: rated for one, on a file the pull request changes, within the
   * comment cap). The verdict is built before anything is posted, so a thread GitHub then refuses
   * is found missing only by the next round ({@link FollowUpAnalyzer.Threads}).
   */
  private Set<String> setToPost(
      List<ReviewResponse.Finding> raised, ReviewContextLoader.ReviewContext ctx) {
    return ManifestThreads.setToPost(
        raised.stream().map(Finding::fromAiResponse).toList(),
        ctx.lineResolver(),
        maxReviewComments);
  }

  /**
   * The pull request's added lines, every file's {@code +} lines inside its hunks: what the
   * Description vs. Implementation screen checks a gap's "nothing shows it" against (#1387). A
   * {@code +++} file header can only come before the first {@code @@} hunk header, so a line inside
   * a hunk is an added line whatever it starts with ({@code +++index;} adds {@code ++index;}). A
   * file with no patch adds nothing here.
   */
  static String addedCode(List<GitHubPullRequestClient.FileDiff> files) {
    var added = new StringBuilder();
    for (var file : files) {
      if (file.patch() == null) {
        continue;
      }
      var inHunk = false;
      for (var line : file.patch().split("\n", -1)) {
        inHunk = inHunk || line.startsWith("@@");
        if (inHunk && line.startsWith("+")) {
          added.append(line, 1, line.length()).append('\n');
        }
      }
    }
    return added.toString();
  }

  /**
   * Whether CI alone keeps a clean verdict from APPROVE under the configured gating mode: an
   * offending (pending, failing or missing) check, or a CI source that could not be read, and only
   * when the mode fails closed. The verdict and the CI-hold re-evaluation (#825) share this one
   * decision, so the completion that lifts a hold is judged exactly as the review that placed it.
   */
  boolean ciHoldsApproval(CiStatusEvaluator.CiEvaluation ciEvaluation) {
    return ciGating.holdsApproval()
        && (!ciEvaluation.offendingChecks().isEmpty() || ciEvaluation.unreadable());
  }

  /** The check run's title under this builder's blocking mode. */
  String checkTitle(ReviewResult result) {
    return checkTitleForResult(result, checkRunSettings.blockingStrictness());
  }

  /**
   * The verdict and its count, which a pull request's check list shows beside the check's name
   * (#1541). The name is not repeated: GitHub already prints it, and branch protection matches it.
   * The count is the number of findings {@link PrSummaryGenerator#currentState} lists. A comment
   * round takes {@link ReviewResult#unresolvedPreviousCount()} when that is larger, so a status
   * that is still unresolved with no finding to list never leaves the title saying nothing is open.
   */
  static String checkTitleForResult(ReviewResult result, BlockingStrictness strictness) {
    var open = WeighedFindings.of(result, strictness);
    var title =
        switch (result.reviewState()) {
          case APPROVE -> "Approved ✅";
          case REQUEST_CHANGES -> changesRequestedTitle(open.blocking().size());
          case COMMENT ->
              commentTitle(
                  result, Math.max(open.listed().size(), result.unresolvedPreviousCount()));
        };
    return title + result.checkRunSettings().checkFailOn().titleSuffix();
  }

  private static String changesRequestedTitle(long blocking) {
    if (blocking == 0) {
      return "Changes requested";
    }
    return "Changes requested: " + blocking + " blocking finding" + (blocking == 1 ? "" : "s");
  }

  /**
   * Open findings that block nothing, or else what held the approval back. CI is named only when it
   * is the sole hold: such a title is rewritten once the checks pass, and under a gating mode that
   * does not hold, offending checks never leave a clean round at Comment.
   */
  private static String commentTitle(ReviewResult result, long open) {
    if (open > 0) {
      return open + (open == 1 ? " finding" : " findings") + ", none blocking";
    }
    if (result.heldOnCiOnly()) {
      if (result.offendingCiChecks().isEmpty()) {
        return "Held: CI could not be read";
      }
      return result.requiredContextsKnown()
          ? "Held: required checks not green"
          : "Held: checks not green";
    }
    if (result.truncated()) {
      return "Held: partial review";
    }
    if (result.priorRoundsUnreadable()) {
      return "Held: earlier rounds could not be read";
    }
    if (result.onlyWithheldFiles()) {
      return "Held: no file content was reviewed";
    }
    return "No new findings";
  }

  /**
   * Whether a finding carried from an earlier round has its thread among {@code inlineComments},
   * the pull request's inline comments as the round read them, under the login this builder's
   * deployment answers to ({@link ManifestThreads#onThePullRequest}).
   */
  Function<Finding, ManifestThreads.Presence> carriedThread(InlineComments inlineComments) {
    return ManifestThreads.onThePullRequest(inlineComments, botIdentity);
  }

  /**
   * The check run's summary under the login this builder's deployment answers to, the threads of
   * the findings still open looked for among {@code inlineComments}.
   */
  String checkSummary(ReviewResult result, InlineComments inlineComments) {
    return checkSummaryForResult(result, botIdentity, carriedThread(inlineComments));
  }

  /**
   * The check-run summary line, ending with the sentence on clearing a finding with no thread,
   * under the login of {@code bot}, when the line says findings remain unresolved and one of them
   * has none: the check run is read without the review body. The sentence is given once, last, and
   * never when every open finding has a thread. {@code carriedThread} says which of them has one.
   */
  static String checkSummaryForResult(
      ReviewResult result,
      BotIdentity bot,
      Function<Finding, ManifestThreads.Presence> carriedThread) {
    var summary = summaryWithoutInstruction(result);
    return leavesAnUnthreadedFindingOpen(result, carriedThread)
        ? summary + " " + OpenFindingNames.clearingInstruction(bot)
        : summary;
  }

  /**
   * Whether a round with nothing new says findings remain unresolved of which one has no thread to
   * reply on: one {@code carriedThread} finds no thread for (a double-check item, or a finding
   * rated for a thread that never reached the pull request), or a status with no finding to list,
   * where nothing tells. The findings are asked about as they are posted, as the review body's open
   * list asks. A finding whose thread is not known ({@link ManifestThreads.Presence#UNKNOWN}) gets
   * the sentence too: it says how to clear an item that has no thread, and states of no item that
   * it has none. A round that raised findings names what is open in its review body instead.
   */
  private static boolean leavesAnUnthreadedFindingOpen(
      ReviewResult result, Function<Finding, ManifestThreads.Presence> carriedThread) {
    if (result.hasIssues() || result.unresolvedPreviousCount() == 0) {
      return false;
    }
    var open = PromptLabelScrubber.scrubFindings(result.openPreviousFindings());
    return open.isEmpty()
        || open.stream()
            .anyMatch(finding -> carriedThread.apply(finding) != ManifestThreads.Presence.PRESENT);
  }

  /**
   * The check-run summary line. Every branch below explains a verdict, so the confidence-hold
   * clause is appended once around all of them rather than woven into each: a critical/high finding
   * kept from blocking by its confidence can be a new finding (the counts branch) or an unresolved
   * previous one (the no-new-findings branches), and #645's whole complaint is that the effect was
   * silent. Empty whenever confidence was not what decided the verdict, so no existing summary
   * changes.
   */
  private static String summaryWithoutInstruction(ReviewResult result) {
    if (result.priorRoundsUnreadable()) {
      return unreadableRoundsSummaryFor(result);
    }
    if (result.onlyWithheldFiles()) {
      return result.ciHoldsApproval()
          ? verdictSummaryFor(result) + " " + ReviewResult.ONLY_WITHHELD_BRIEF
          : "No new issues found. " + ReviewResult.ONLY_WITHHELD_BRIEF;
    }
    if (!result.confidenceHeldTheVerdict()) {
      return verdictSummaryFor(result);
    }
    return verdictSummaryFor(result)
        + " "
        + ReviewResult.confidenceHoldBrief(result.blockingWithheldByConfidence());
  }

  /**
   * The summary line of a round held because a stored earlier round could not be read. Such a round
   * raised nothing and holds nothing else open, so the hold is the whole story unless CI or diff
   * coverage holds too, and then it follows their sentence.
   */
  private static String unreadableRoundsSummaryFor(ReviewResult result) {
    if (result.ciHoldsApproval() || result.truncated()) {
      return verdictSummaryFor(result) + " " + result.priorRoundsBrief();
    }
    return "No new issues found. " + result.priorRoundsBrief();
  }

  private static String verdictSummaryFor(ReviewResult result) {
    var truncationSuffix = truncationSuffixFor(result);
    if (result.hasIssues()) {
      return newFindingsSummary(result) + ciBesideFindings(result) + truncationSuffix;
    }
    boolean approvedDespiteCi = result.reviewState() == ReviewState.APPROVE;
    // "No new issues found, but CI …" alone read as the whole story on a follow-up round whose
    // earlier findings are still open (#933); the open count rides along on every held branch.
    var openSuffix = openPreviousSuffix(result.unresolvedPreviousCount());
    String unreadableSuffix = "";
    if (result.ciUnreadable()) {
      unreadableSuffix =
          approvedDespiteCi
              ? " Note: the CI status for some checks could not be read."
              : " The CI status for some checks could not be read — holding approval until it can"
                  + " be confirmed.";
    }
    if (!result.offendingCiChecks().isEmpty()) {
      if (approvedDespiteCi) {
        return "No new issues found. Note: "
            + result.offendingCiChecksBrief()
            + "."
            + unreadableSuffix
            + truncationSuffix;
      }
      return "No new issues found, but "
          + result.offendingCiChecksBrief()
          + "."
          + unreadableSuffix
          + openSuffix
          + truncationSuffix;
    }
    if (result.ciUnreadable()) {
      if (approvedDespiteCi) {
        return "No new issues found. Note: the CI status could not be read." + truncationSuffix;
      }
      return "No new issues found, but the CI status could not be read — holding approval until it"
          + " can be confirmed."
          + openSuffix
          + truncationSuffix;
    }
    if (result.truncated()) {
      return result.partialReviewHold() + openSuffix;
    }
    var unresolved = result.unresolvedPreviousCount();
    if (unresolved == 0) {
      return PrSummaryGenerator.ZERO_ISSUES_MESSAGE + truncationSuffix;
    }
    return ReviewResult.unresolvedPreviousMessage(unresolved) + truncationSuffix;
  }

  /**
   * What CI did not confirm, after the counts line of a round with findings: how many checks failed
   * or are pending, and that the status could not be read. Empty when every check passed. The
   * counts line used to stand alone, so the check run of a round that raised or promoted one
   * finding said nothing of a failed check that the same line named on a round that raised none. It
   * claims no hold: the findings decide such a verdict.
   */
  private static String ciBesideFindings(ReviewResult result) {
    var clause = new StringBuilder();
    if (!result.offendingCiChecks().isEmpty()) {
      clause.append(". ").append(result.offendingCiChecksBrief()).append('.');
    }
    if (result.ciUnreadable()) {
      clause.append(
          clause.isEmpty()
              ? ". The CI status could not be read."
              : " The CI status for some checks could not be read.");
    }
    return clause.toString();
  }

  /**
   * The counts line of a round that raised findings. With earlier findings still open it leads with
   * the open total and keeps the new count and its grades separate (#952): a follow-up that raised
   * one finding on a pull request with twenty open read "1 findings" on the check run, while the
   * summary comment and the verdict counted twenty-one. The still-open count is {@link
   * ReviewResult#unresolvedPreviousCount()}, the one every other surface states. The open total and
   * the new findings come from the summary's own fold ({@link PrSummaryGenerator#currentState}), so
   * a finding that replaces or re-raises an earlier one is counted once, as still open, on all
   * three surfaces (#1199).
   */
  private static String newFindingsSummary(ReviewResult result) {
    var stillOpen = result.unresolvedPreviousCount();
    if (stillOpen == 0) {
      return result.totalFindings()
          + " findings: "
          + grades(
              result.criticalCount(), result.highCount(), result.mediumCount(), result.lowCount());
    }
    var fresh = PrSummaryGenerator.newFindings(result);
    return String.format(
        "%d open findings: %d new (%s), %d still open from earlier rounds",
        fresh.size() + stillOpen,
        fresh.size(),
        grades(
            countAt(fresh, RiskLevel.CRITICAL),
            countAt(fresh, RiskLevel.HIGH),
            countAt(fresh, RiskLevel.MEDIUM),
            countAt(fresh, RiskLevel.LOW)),
        stillOpen);
  }

  private static String grades(long critical, long high, long medium, long low) {
    return String.format("%d critical, %d high, %d medium, %d low", critical, high, medium, low);
  }

  private static long countAt(List<Finding> findings, RiskLevel risk) {
    return findings.stream().filter(f -> f.risk() == risk).count();
  }

  /**
   * The still-open clause of a held check-run summary, or an empty string when nothing earlier is
   * open. The count is {@link ReviewResult#unresolvedPreviousCount()}, the one the review body and
   * the delta comment state.
   */
  private static String openPreviousSuffix(long unresolved) {
    return unresolved == 0 ? "" : " " + unresolved + " previous finding(s) remain unresolved.";
  }

  /**
   * The coverage suffix of the check-run summary: the partial-review brief when file coverage was
   * truncated (that brief already folds a summary degradation in as one of its counts), the
   * summary-only marker when just the summary response was cut, skipped at the token spend ceiling
   * (#518) or lost to a summary call that failed its retries (#851), and empty otherwise.
   */
  private static String truncationSuffixFor(ReviewResult result) {
    if (result.truncated()) {
      return " The diff was also too large to review in full ("
          + result.coverageGapBrief()
          + ") — partial review.";
    }
    var suffix =
        switch (result.truncation().summaryDegradation()) {
          case RESPONSE_CUT -> " The summary was shortened (response cut at the length cap).";
          case SKIPPED_AT_CEILING -> " The summary was skipped (token spend ceiling reached).";
          case SKIPPED_AT_CALL_CAP ->
              " The summary was skipped (REVIEW_MAX_AI_CALLS=1 leaves no call for it).";
          case SUMMARY_FAILED ->
              " The summary was not generated (summary call failed after its retries).";
          case NONE -> "";
        };
    // The truncated() branch above already carries the verification counts inside the coverage
    // brief; this appends them on the reviews with no file gap, so the check run states the
    // unverified finding set on every path the posted review does (#623).
    if (result.truncation().verification().disclosed()) {
      suffix += " " + ReviewResult.verificationBrief(result.truncation().verification());
    }
    return suffix;
  }

  /**
   * The verification coverage restated over the findings this round posts (#964): the verifier
   * counts every candidate it was handed, rejected ones included, so "covered 15 of the 16
   * finding(s)" was disclosed over 15 posted findings. The candidates become the model findings
   * that remain (deterministic scan findings never reach the verifier), and the uncovered ones the
   * findings among them still marked unverified. A disclosure whose unverified findings were all
   * dropped later in the chain discloses nothing.
   */
  static VerificationCoverage postedCoverage(
      VerificationCoverage screened, List<ReviewResponse.Finding> posted) {
    if (!screened.disclosed()) {
      return screened;
    }
    var model =
        posted.stream()
            .filter(f -> !SecurityScan.raisedByScan(f.title(), f.description()))
            .toList();
    var unverified =
        model.stream()
            .filter(
                f ->
                    f.description() != null
                        && f.description().contains(FindingVerificationService.UNVERIFIED_NOTE))
            .count();
    return new VerificationCoverage(model.size(), model.size() - (int) unverified);
  }

  /**
   * {@code body} under the coverage banners: the partial-review banner when files were not covered
   * (with the carried-overview line when the degraded summary shows the previous review's overview,
   * #965), else the summary-only banner and the verification notice.
   */
  private static String withCoverageBanners(
      String body, DiffStats diffStats, boolean overviewCarried) {
    var summaryMarkdown = body;
    // #965: a degraded summary on the head the previous round reviewed shows that round's overview,
    // so its banner says the overview is carried rather than that only the counts are shown.
    var degradation = diffStats.truncation().summaryDegradation();
    var carriedOverview = overviewCarried && degradation != SummaryDegradation.NONE;
    if (diffStats.truncated()) {
      summaryMarkdown =
          ReviewResult.truncationNotice(diffStats.omittedFiles(), diffStats.truncation())
              + (carriedOverview ? ReviewResult.OVERVIEW_CARRIED_LINE : "")
              + UncoveredFileList.section(diffStats.truncation())
              + summaryMarkdown;
    } else {
      // Summary-only degradation (no file gap): the findings are complete, so the partial-review
      // banner (and the approval hold that goes with file gaps) would overstate it — a dedicated
      // banner names the cut, the token spend ceiling (#518) or the failed summary call (#851),
      // without holding the verdict.
      summaryMarkdown =
          ReviewResult.summaryOnlyNotice(degradation, carriedOverview) + summaryMarkdown;
      // Verification-only degradation (#623): the findings post either way — the verifier fails
      // open by design — but a finding set no second stage screened must say so. When a
      // file-coverage gap exists the truncation banner above already folds this clause in.
      if (diffStats.truncation().verification().disclosed()) {
        summaryMarkdown =
            ReviewResult.verificationNotice(diffStats.truncation().verification())
                + summaryMarkdown;
      }
    }
    return summaryMarkdown;
  }

  record DiffStats(
      int filesChanged,
      int additions,
      int deletions,
      int omittedFiles,
      ReviewResult.TruncationDetail truncation) {
    DiffStats {
      truncation = truncation == null ? ReviewResult.TruncationDetail.EMPTY : truncation;
    }

    DiffStats(int filesChanged, int additions, int deletions) {
      this(filesChanged, additions, deletions, 0);
    }

    DiffStats(int filesChanged, int additions, int deletions, int omittedFiles) {
      this(filesChanged, additions, deletions, omittedFiles, ReviewResult.TruncationDetail.EMPTY);
    }

    /** True when the line budget dropped whole files, so the model never saw part of the change. */
    boolean truncated() {
      return omittedFiles > 0;
    }

    /**
     * Replaces the file/line counts with GitHub's authoritative PR-level totals, keeping the
     * reviewed diff's omitted-file count. Returns {@code this} unchanged when {@code totals} is
     * {@code null} (totals couldn't be fetched), so the summary falls back to the diff-derived
     * counts. Only the overview counts change; {@link #truncated()} and {@link #omittedFiles()} —
     * which gate approval and drive the truncation disclosure — still reflect the reviewed diff.
     */
    DiffStats withAuthoritativeTotals(ReviewContextLoader.PrTotals totals) {
      if (totals == null) {
        return this;
      }
      return new DiffStats(
          totals.filesChanged(), totals.additions(), totals.deletions(), omittedFiles, truncation);
    }

    static DiffStats fromFiles(List<GitHubPullRequestClient.FileDiff> files, int omittedFiles) {
      return fromFiles(files, omittedFiles, ReviewResult.TruncationDetail.EMPTY);
    }

    static DiffStats fromFiles(
        List<GitHubPullRequestClient.FileDiff> files,
        int omittedFiles,
        ReviewResult.TruncationDetail truncation) {
      var additions = 0;
      var deletions = 0;
      for (var file : files) {
        additions += file.additions();
        deletions += file.deletions();
      }
      return new DiffStats(files.size(), additions, deletions, omittedFiles, truncation);
    }
  }

  /**
   * Reviewable files plus pure renames — the fallback set for Changes Overview counts when GitHub
   * PR totals are unavailable. Pure renames are omitted from AI input but still part of the PR.
   */
  static List<GitHubPullRequestClient.FileDiff> overviewFiles(
      ReviewContextLoader.ReviewContext ctx) {
    var pureRenames = ReviewDiffFormatter.pureRenameFiles(ctx.files());
    if (pureRenames.isEmpty()) {
      return ctx.reviewableFiles();
    }
    var merged =
        new ArrayList<GitHubPullRequestClient.FileDiff>(
            ctx.reviewableFiles().size() + pureRenames.size());
    merged.addAll(ctx.reviewableFiles());
    merged.addAll(pureRenames);
    return merged;
  }

  /**
   * The diff text the review call(s) actually saw — the only material a decline may be re-checked
   * against. With token budgeting on, {@code ctx.diff()} is empty and the planned batches are
   * authoritative for what the model received, so they are concatenated; with budgeting disabled
   * the legacy single diff is it. Resolved lazily by {@link FollowUpAnalyzer#recheckDeclines}, so a
   * round with no declined finding never pays for the concatenation.
   */
  static String reviewedCode(
      ReviewContextLoader.ReviewContext ctx, DiffBudgetPlanner.BudgetPlan plan) {
    if (!plan.budgeted() || plan.batches().isEmpty()) {
      return ctx.diff();
    }
    var sb = new StringBuilder();
    for (var batch : plan.batches()) {
      sb.append(batch.text()).append('\n');
    }
    return sb.toString();
  }

  /** {@code names} minus {@code excluded}, preserving order — empty exclusion returns as-is. */
  private static List<String> withoutNames(List<String> names, List<String> excluded) {
    if (excluded.isEmpty()) {
      return names;
    }
    var excludedSet = Set.copyOf(excluded);
    return names.stream().filter(n -> !excludedSet.contains(n)).toList();
  }

  /** {@code names} then those of {@code more} it lacks; an empty addition returns it as it is. */
  private static List<String> withNames(List<String> names, List<String> more) {
    if (more.isEmpty()) {
      return names;
    }
    var all = new LinkedHashSet<>(names);
    all.addAll(more);
    return List.copyOf(all);
  }

  /**
   * Maps a prior path to its current rename target; blank means a content-identical pure rename.
   */
  static Map<String, String> renameTargets(List<GitHubPullRequestClient.FileDiff> files) {
    var targets = new HashMap<String, String>();
    for (var file : files) {
      if (file != null
          && "renamed".equalsIgnoreCase(file.status())
          && file.previousFilename() != null
          && !file.previousFilename().isBlank()) {
        targets.putIfAbsent(
            file.previousFilename(), ReviewDiffFormatter.isPureRename(file) ? "" : file.filename());
      }
    }
    return targets;
  }

  /**
   * Projects the reviewed diff onto the (path, change type, pure-rename) rows the summary
   * walkthrough renders. The pure-rename flag travels with the row so the walkthrough can say why
   * such a file carries no model summary instead of rendering a bare dash (#536).
   */
  static List<PrSummaryGenerator.ChangedFile> toChangedFiles(
      List<GitHubPullRequestClient.FileDiff> files) {
    return files.stream()
        .map(
            f ->
                new PrSummaryGenerator.ChangedFile(
                    f.filename(), f.status(), ReviewDiffFormatter.isPureRename(f)))
        .toList();
  }

  /**
   * Inputs that only shape the summary: the file rows, the pure-rename rollup, the
   * unmatched-ignore-glob note, the refused-coverage-artifact note, the superseded-run carry-over
   * note, the reasoning step-down note, the note listing lines an allow marker exempted from the
   * security scan, the note naming the files whose content was withheld from the model, and the
   * earlier rounds' findings still open. The notes share the review-scope blockquote — each answers
   * "what did this review look at, or not, and why". The still-open findings shape the verdict too:
   * it is computed over the same set the summary lists (#948).
   */
  private record SummaryInputs(
      List<PrSummaryGenerator.ChangedFile> changedFiles,
      String pureRenameRollup,
      String ignoredFiles,
      String unmatchedIgnoreGlobs,
      String coverageArtifactNotRead,
      String carriedFromSupersededRun,
      String reasoningStepDown,
      String securityScanWaivers,
      List<Finding> openPrevious,
      boolean overviewCarried,
      CiFailureCitations ciCitations,
      PrSummaryGenerator.SummaryInputs summaryInputs,
      ReviewResult.CheckRunSettings checkRunSettings,
      boolean heldUntilPush,
      String withheldFiles,
      boolean onlyWithheldFiles) {}

  /**
   * The verdict of a round given its inputs directly, with no loaded context: the entry the tests
   * use to judge the verdict rules on their own. It has no stored round to read, so the hold on
   * earlier rounds that cannot be read ({@link
   * ReviewContextLoader.ReviewContext#priorRoundsUnreadable()}) never applies here. A review that
   * posts goes through {@link #build(ReviewContextLoader.ReviewContext, ReviewResponse,
   * CiStatusEvaluator.CiEvaluation, DiffBudgetPlanner.BudgetPlan, RoundSources)}, which passes that
   * state on; {@code VerdictBuilderEntryPointInvariantTest} fails when production code calls this
   * one.
   */
  ReviewResult buildResult(
      ReviewResponse aiResponse,
      boolean isFirstReview,
      DiffStats diffStats,
      List<PrSummaryGenerator.ChangedFile> changedFiles,
      List<Finding> unresolvedPrevious,
      CiStatusEvaluator.CiEvaluation ciEvaluation,
      List<ReviewResult.PreviousFindingStatus> backstopStatuses) {
    return buildResult(
        aiResponse,
        isFirstReview,
        diffStats,
        new SummaryInputs(
            changedFiles,
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            unresolvedPrevious,
            false,
            CiFailureCitations.NONE,
            PrSummaryGenerator.SummaryInputs.NONE,
            checkRunSettings,
            false,
            "",
            false),
        ciEvaluation,
        backstopStatuses,
        false);
  }

  private ReviewResult buildResult(
      ReviewResponse aiResponse,
      boolean isFirstReview,
      DiffStats diffStats,
      SummaryInputs summaryInputs,
      CiStatusEvaluator.CiEvaluation ciEvaluation,
      List<ReviewResult.PreviousFindingStatus> backstopStatuses,
      boolean priorRoundsUnreadable) {
    var changedFiles = summaryInputs.changedFiles();
    var offendingCiChecks = ciEvaluation.offendingChecks();
    var ciUnreadable = ciEvaluation.unreadable();
    var requiredContextsKnown = ciEvaluation.requiredContextsKnown();
    var tally = tallyFindings(aiResponse);

    // The set the summary lists (#948).
    var open =
        WeighedFindings.of(
            tally.findings(),
            summaryInputs.openPrevious(),
            summaryInputs.checkRunSettings().blockingStrictness());
    var outstanding = open.listed();
    var state =
        ReviewState.fromFindings(
            outstanding, summaryInputs.checkRunSettings().blockingStrictness());
    // #645: count the outstanding findings whose severity cleared the mode's bar but whose
    // confidence did not, and only when the review is not requesting changes anyway — that is
    // exactly when the hedge, not the risk, is what produced the verdict a maintainer is looking
    // at. On a review that already blocks the same hedge changed nothing, and a banner that
    // changes nothing is the noise a check run cannot afford.
    var withheldByConfidence =
        state == ReviewState.REQUEST_CHANGES ? 0 : open.withheldByConfidence().size();
    // The backstop's findings are already in `outstanding` on the review path (#948): the caller
    // passes the whole still-open set the summary lists. Its statuses join the model's for the
    // counts and the gate below, which keys on the status value alone: its `unresolved` holds hold
    // APPROVE, and a `justified` standing decline (#947) counts in the table and holds nothing.
    // Keep the toStatuses list as-is on the common no-backstop path — no ArrayList wrap/copy when
    // there is nothing to append.
    var previousStatuses =
        mergePreviousStatuses(
            followUpAnalyzer.toStatuses(aiResponse.previousFindingsStatus()), backstopStatuses);
    if (state == ReviewState.APPROVE && followUpAnalyzer.hasUnresolved(previousStatuses)) {
      state = ReviewState.COMMENT;
    }

    // An earlier stored round could not be read and none was held for it: nothing it raised was
    // listed to
    // the model, so no status of it survived the screen and the backstop did not replay it. A clean
    // round then says nothing about what that round left open, so it does not approve. Judged
    // before the CI and coverage holds, which a later reading can lift; this one they cannot.
    var heldOnUnreadableRounds = state == ReviewState.APPROVE && priorRoundsUnreadable;
    if (heldOnUnreadableRounds) {
      state = ReviewState.COMMENT;
    }

    // #1959: every file the review could have read is one whose content is withheld, so no model
    // read anything. The fixed rules raising nothing does not make that an approval, and no later
    // CI reading lifts it.
    var heldOnWithheldOnly = state == ReviewState.APPROVE && summaryInputs.onlyWithheldFiles();
    if (heldOnWithheldOnly) {
      state = ReviewState.COMMENT;
    }

    if (state == ReviewState.APPROVE && ciHoldsApproval(ciEvaluation)) {
      state = ReviewState.COMMENT;
    }

    if (state == ReviewState.APPROVE && diffStats.truncated()) {
      state = ReviewState.COMMENT;
    }

    // The overview's sentence on each failing check is computed over every finding the summary
    // lists, the earlier rounds' still open included (#1075).
    var overview =
        CiFailureOverview.apply(aiResponse.summary(), summaryInputs.ciCitations(), outstanding);
    var prSummaryInputs = summaryInputs.summaryInputs();
    var footerInputs =
        new PrSummaryGenerator.SummaryInputs(
            prSummaryInputs.descriptionSources(),
            prSummaryInputs.sessionUrl(),
            prSummaryInputs.commitSha(),
            overview.ciSentences(),
            prSummaryInputs.reviewLanguage(),
            prSummaryInputs.purposePaths());
    var summaryRound =
        ReviewResult.builder(
                tally.findings(),
                new ReviewResult.Verdict(
                    state,
                    heldOnUnreadableRounds,
                    summaryInputs.checkRunSettings(),
                    summaryInputs.heldUntilPush(),
                    heldOnWithheldOnly))
            .criticalCount(tally.critical())
            .highCount(tally.high())
            .mediumCount(tally.medium())
            .lowCount(tally.low())
            .highestRisk(tally.highest())
            .firstReview(isFirstReview)
            .previousStatuses(previousStatuses)
            .offendingCiChecks(offendingCiChecks)
            .omittedFiles(diffStats.omittedFiles())
            .ciUnreadable(ciUnreadable)
            .requiredContextsKnown(requiredContextsKnown)
            .truncation(diffStats.truncation())
            .blockingWithheldByConfidence(withheldByConfidence)
            .openPreviousFindings(summaryInputs.openPrevious())
            .build();
    var summaryMarkdown =
        summaryGenerator.generate(
            new PrSummaryGenerator.SummaryRequest(
                diffStats.filesChanged(),
                diffStats.additions(),
                diffStats.deletions(),
                changedFiles,
                overview.summary(),
                summaryRound),
            footerInputs);
    var scopeNote = reviewScopeNote(summaryInputs);
    if (!scopeNote.isEmpty()) {
      summaryMarkdown =
          AgentNextSteps.embedAfterHeading(summaryMarkdown, "> **AI review scope:** " + scopeNote);
    }
    // Prepended before the coverage banners so those stay outermost: a diff the review never saw
    // in full is the larger caveat, and it is the first thing a reader should meet.
    if (withheldByConfidence > 0) {
      summaryMarkdown = ReviewResult.confidenceHoldNotice(withheldByConfidence) + summaryMarkdown;
    }
    summaryMarkdown =
        summaryRound.priorRoundsNotice() + summaryRound.onlyWithheldNotice() + summaryMarkdown;
    summaryMarkdown =
        withCoverageBanners(summaryMarkdown, diffStats, summaryInputs.overviewCarried());

    return summaryRound.toBuilder().summaryMarkdown(summaryMarkdown).build();
  }

  /**
   * The summary's review-scope blockquote: what the review did not look at, and why — after a
   * superseded run, what it looked at that a fresh pass would not have (#806) — and whether it ran
   * at a lower reasoning effort after the model spent its output allowance reasoning (#839). Every
   * note is optional and any can stand alone; when several apply they are separate paragraphs of
   * one blockquote, so a reader meets one scope caveat rather than competing banners.
   */
  private static String reviewScopeNote(SummaryInputs summaryInputs) {
    var notes = new ArrayList<String>(4);
    addScopeNote(notes, summaryInputs.pureRenameRollup());
    addScopeNote(notes, summaryInputs.ignoredFiles());
    summaryInputs.withheldFiles().lines().forEach(note -> addScopeNote(notes, note));
    addScopeNote(notes, summaryInputs.unmatchedIgnoreGlobs());
    addScopeNote(notes, summaryInputs.coverageArtifactNotRead());
    addScopeNote(notes, summaryInputs.carriedFromSupersededRun());
    addScopeNote(notes, summaryInputs.reasoningStepDown());
    addScopeNote(notes, summaryInputs.securityScanWaivers());
    return String.join("\n>\n> ", notes);
  }

  /** Adds one note if there is one to add; a null or blank formatter result contributes nothing. */
  private static void addScopeNote(List<String> notes, String note) {
    if (note != null && !note.isBlank()) {
      notes.add(note.strip());
    }
  }

  /**
   * Merges model-reported previous-finding statuses with the deterministic backstop. Returns {@code
   * modelStatuses} unchanged when the backstop is empty so the common path does not allocate a
   * fresh {@link ArrayList}.
   */
  static List<ReviewResult.PreviousFindingStatus> mergePreviousStatuses(
      List<ReviewResult.PreviousFindingStatus> modelStatuses,
      List<ReviewResult.PreviousFindingStatus> backstopStatuses) {
    if (backstopStatuses == null || backstopStatuses.isEmpty()) {
      return modelStatuses;
    }
    var merged = new ArrayList<>(modelStatuses);
    merged.addAll(backstopStatuses);
    return merged;
  }

  /** Findings parsed from the model response, with per-severity counts and the highest risk. */
  private record FindingTally(
      List<Finding> findings, int critical, int high, int medium, int low, RiskLevel highest) {}

  private static FindingTally tallyFindings(ReviewResponse aiResponse) {
    var findings = new ArrayList<Finding>();
    var critical = 0;
    var high = 0;
    var medium = 0;
    var low = 0;
    RiskLevel highest = null;
    // RiskLevel has exactly four values; the catch-all counts LOW and avoids an unreachable
    // extra branch that coverage would report as unhit.
    for (var ai : aiResponse.findings()) {
      Finding f = Finding.fromAiResponse(ai);
      findings.add(f);
      switch (f.risk()) {
        case CRITICAL -> critical++;
        case HIGH -> high++;
        case MEDIUM -> medium++;
        default -> low++;
      }
      if (highest == null || f.risk().compareTo(highest) < 0) {
        highest = f.risk();
      }
    }
    return new FindingTally(findings, critical, high, medium, low, highest);
  }
}
