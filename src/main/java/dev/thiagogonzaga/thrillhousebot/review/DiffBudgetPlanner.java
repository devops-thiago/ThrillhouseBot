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

import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrReviewPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReasoningStepDown;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * Splits a PR's reviewable files into token-budgeted batches so every file is covered by some model
 * call, replacing the old silent line cap. Files are ordered highest-impact-first and packed
 * First-Fit-Decreasing into at most {@code maxBatches} bins, each within the per-call token budget;
 * a single file larger than one budget is hunk-clipped (via {@link ReviewDiffFormatter}) to fit,
 * and anything that still does not fit — once every bin is full — is reported {@link
 * BudgetPlan#omittedFiles() by name} rather than dropped silently.
 *
 * <p>The budget passed here is the share left for diff text after the caller subtracts the fixed
 * prompt overhead (system prompt, project stack, previous findings, instructions). Token estimates
 * come from {@link TokenCounter}; the caller applies its safety margin to the budget.
 */
@ApplicationScoped
public class DiffBudgetPlanner {

  /**
   * Share of the per-call input budget the previous-findings block may occupy before {@link
   * #boundPreviousFindings} condenses it. It is shared overhead — repeated in full by every batch
   * call — so it is charged against the whole per-call budget, not against one batch's diff. A
   * quarter is deliberately generous: condensation costs the model the prose it uses to judge a
   * finding resolved, so the bound should bite on the accumulation this exists to stop, not on an
   * ordinary follow-up round.
   */
  private static final double PREVIOUS_FINDINGS_BUDGET_SHARE = 0.25;

  /**
   * Opening shape of a numbered previous finding: {@code "12. [HIGH] path/File.java:7 — Title"}.
   */
  private static final Pattern NUMBERED_ENTRY = Pattern.compile("^\\d+\\. \\[");

  /** The first part of {@link #elisionNotice}, written whatever the cut dropped. */
  private static final String CONDENSED_NOTICE =
      "(The previous findings above were condensed to id, location and title to fit this"
          + " review's token budget; their descriptions and comment threads are not shown. Judge"
          + " each by its location and title; one you cannot see in full is still open unless"
          + " this diff shows it fixed. An entry with no id, written \"- file:line — title\", was"
          + " answered in an earlier round: do not raise it again and do not include it in"
          + " previous_findings_status.)";

  /** What follows the number of dropped entries in {@link #elisionNotice}. */
  private static final String OMITTED_NOTICE =
      " further previous finding(s) did not fit and were omitted entirely. Never report a"
          + " finding you cannot see as resolved, and do not re-raise one as if it were new.)";

  /**
   * The floor of the previous-findings bound, exactly as {@link #assembled} writes a block with no
   * line left: the two fence lines around an empty body, or no fence, then the disclosure.
   */
  private static final Pattern PREVIOUS_FINDINGS_FLOOR =
      Pattern.compile(
          "(?:("
              + Pattern.quote(PromptTemplateEscaper.fencePrefix())
              + "[^\n]*\n)\n\\1|\n)"
              + Pattern.quote(CONDENSED_NOTICE)
              + "(?:\n\\([1-9]\\d*"
              + Pattern.quote(OMITTED_NOTICE)
              + ")?");

  /**
   * Stand-in for a coverage gap on a file GitHub gave no name. It keeps the gap counted — the
   * omitted/clipped list sizes are what hold APPROVE — while naming it as honestly as the input
   * allows. See {@link #recordName}.
   */
  static final String UNNAMED_FILE = "(unnamed file)";

  private final ReviewDiffFormatter formatter;
  private final TokenCounter tokenCounter;
  private final ThrillhouseConfig config;
  private final ActiveModelSettings activeModel;

  @Inject
  public DiffBudgetPlanner(
      ReviewDiffFormatter formatter,
      TokenCounter tokenCounter,
      ThrillhouseConfig config,
      ActiveModelSettings activeModel) {
    this.formatter = formatter;
    this.tokenCounter = tokenCounter;
    this.config = config;
    this.activeModel = activeModel;
  }

  /** One in-budget batch: its rendered diff text, the files it covers, and the token estimate. */
  public record DiffBatch(
      String text, List<GitHubPullRequestClient.FileDiff> files, int estimatedTokens) {
    public DiffBatch {
      files = List.copyOf(files);
    }
  }

  /**
   * The batching plan: ordered in-budget batches, files that did not fit at all (by name), and
   * files that were hunk-clipped to fit their batch — covered, but only partially analyzed, so the
   * summary must not present them as fully reviewed. {@code budgeted} is false only for an explicit
   * {@code max-input-tokens=0} (legacy single uncapped batch) — consumers use it to pick between
   * the plan's omissions and the legacy line-cap count.
   *
   * <p>{@code runtimeUncoveredFiles} is a live, mutable accumulator, distinct from the planned
   * omissions: the plan is built before the review runs, and the same instance flows to both the
   * review pass and the verdict, so a batch that fails all its retries records its files here
   * rather than aborting the whole review — the verdict still holds APPROVE and discloses the gap,
   * but every batch that succeeded keeps its findings. Written only through {@link
   * #recordUncoveredFiles(List)}; its accessor returns a defensive copy so the mutable backing
   * never escapes. The {@code effective*} accessors fold it into the planned omissions.
   *
   * <p>{@code patchlessFiles} names the reviewable files GitHub reported with real changes but no
   * patch text (binary, or a text diff too large to display). They hold APPROVE and are disclosed
   * exactly like budget omissions, but they were never candidates for a batch — there was nothing
   * to read — so they are carried as their own class (#628): disclosing them as "exceeded the
   * review budget" would send the operator at a knob that cannot help. The class is carried on both
   * lanes: whether a file has content to review is a property of the file, not of the budget, so an
   * unbudgeted plan names them too (#785).
   *
   * <p>{@code reasoningStepDownRef} records whether one of the review's model calls had to run with
   * reasoning disabled after a length stop with no content (#839), and whether such a repeat was
   * stopped because the model wrote its deliberation into the response (#893). Like the summary
   * degradation it is written by the review pass onto this shared instance and read by the verdict,
   * which discloses it in the summary's review-scope note.
   */
  public record BudgetPlan(
      List<DiffBatch> batches,
      List<String> omittedFiles,
      List<String> clippedFiles,
      List<String> patchlessFiles,
      boolean budgeted,
      List<String> runtimeUncoveredFiles,
      List<String> spendCeilingSkippedFiles,
      List<String> responseCutFiles,
      java.util.concurrent.atomic.AtomicReference<SummaryDegradation> summaryDegradationRef,
      java.util.concurrent.atomic.AtomicReference<VerificationCoverage> verificationCoverageRef,
      java.util.concurrent.atomic.AtomicReference<ReasoningStepDown> reasoningStepDownRef,
      Map<String, String> callFailureCauses,
      java.util.concurrent.atomic.AtomicReference<String> modelNameRef) {
    public BudgetPlan {
      batches = List.copyOf(batches);
      omittedFiles = List.copyOf(omittedFiles);
      clippedFiles = List.copyOf(clippedFiles);
      patchlessFiles = patchlessFiles == null ? List.of() : List.copyOf(patchlessFiles);
      // Kept mutable on purpose (not List.copyOf): the review pass records runtime batch failures
      // onto this shared instance after the plan is built.
      runtimeUncoveredFiles =
          runtimeUncoveredFiles == null ? new CopyOnWriteArrayList<>() : runtimeUncoveredFiles;
      spendCeilingSkippedFiles =
          spendCeilingSkippedFiles == null
              ? new CopyOnWriteArrayList<>()
              : spendCeilingSkippedFiles;
      responseCutFiles = responseCutFiles == null ? new CopyOnWriteArrayList<>() : responseCutFiles;
      summaryDegradationRef =
          summaryDegradationRef == null
              ? new java.util.concurrent.atomic.AtomicReference<>(SummaryDegradation.NONE)
              : summaryDegradationRef;
      verificationCoverageRef =
          verificationCoverageRef == null
              ? new java.util.concurrent.atomic.AtomicReference<>(VerificationCoverage.EMPTY)
              : verificationCoverageRef;
      reasoningStepDownRef =
          reasoningStepDownRef == null
              ? new java.util.concurrent.atomic.AtomicReference<>(ReasoningStepDown.NONE)
              : reasoningStepDownRef;
      callFailureCauses = callFailureCauses == null ? new ConcurrentHashMap<>() : callFailureCauses;
      modelNameRef =
          modelNameRef == null ? new java.util.concurrent.atomic.AtomicReference<>() : modelNameRef;
    }

    /**
     * Convenience constructor for plans built before the active-model slot existed (the planner and
     * tests): the slot starts empty until the review pass records the routed or default model.
     */
    @SuppressWarnings("java:S107")
    public BudgetPlan(
        List<DiffBatch> batches,
        List<String> omittedFiles,
        List<String> clippedFiles,
        List<String> patchlessFiles,
        boolean budgeted,
        List<String> runtimeUncoveredFiles,
        List<String> spendCeilingSkippedFiles,
        List<String> responseCutFiles,
        java.util.concurrent.atomic.AtomicReference<SummaryDegradation> summaryDegradationRef,
        java.util.concurrent.atomic.AtomicReference<VerificationCoverage> verificationCoverageRef,
        java.util.concurrent.atomic.AtomicReference<ReasoningStepDown> reasoningStepDownRef,
        Map<String, String> callFailureCauses) {
      this(
          batches,
          omittedFiles,
          clippedFiles,
          patchlessFiles,
          budgeted,
          runtimeUncoveredFiles,
          spendCeilingSkippedFiles,
          responseCutFiles,
          summaryDegradationRef,
          verificationCoverageRef,
          reasoningStepDownRef,
          callFailureCauses,
          null);
    }

    /**
     * Starts a plan from the two components that have no value meaning "none": its batches and
     * whether a token budget applied, which picks between the plan's omissions and the legacy
     * line-cap count. The omitted, clipped and patchless files start empty.
     *
     * <p>The builder reads a null list as the record does: null batches, omitted files or clipped
     * files are rejected, and only null patchless files are read as none.
     *
     * <p>The builder sets only what the planner decides. The slots the review pass writes while it
     * runs (the runtime file classes, the summary degradation, the verification coverage, the
     * reasoning step-down and the failure causes) always start empty and are filled through the
     * plan's {@code record*} methods. There is no {@code toBuilder()}: a copy would either share
     * those live slots with the plan it was made from or lose what was recorded on them.
     */
    public static Builder builder(List<DiffBatch> batches, boolean budgeted) {
      return new Builder(batches, budgeted);
    }

    /** Builds a {@link BudgetPlan} by component name; see {@link BudgetPlan#builder}. */
    public static final class Builder {
      private final List<DiffBatch> batches;
      private final boolean budgeted;
      private List<String> omittedFiles = List.of();
      private List<String> clippedFiles = List.of();
      private List<String> patchlessFiles = List.of();

      private Builder(List<DiffBatch> batches, boolean budgeted) {
        this.batches = List.copyOf(batches);
        this.budgeted = budgeted;
      }

      /** A null list is rejected, as the record rejects it. */
      public Builder omittedFiles(List<String> omittedFiles) {
        this.omittedFiles = List.copyOf(omittedFiles);
        return this;
      }

      /** A null list is rejected, as the record rejects it. */
      public Builder clippedFiles(List<String> clippedFiles) {
        this.clippedFiles = List.copyOf(clippedFiles);
        return this;
      }

      /** A null list is read as no patchless file, as the record reads it. */
      public Builder patchlessFiles(List<String> patchlessFiles) {
        this.patchlessFiles = patchlessFiles == null ? List.of() : List.copyOf(patchlessFiles);
        return this;
      }

      public BudgetPlan build() {
        return new BudgetPlan(
            batches,
            omittedFiles,
            clippedFiles,
            patchlessFiles,
            budgeted,
            null,
            null,
            null,
            null,
            null,
            null,
            null);
      }
    }

    /**
     * Accumulates one verification call's coverage onto the review-wide total, so a multi-batch
     * review — one verifier call per batch — discloses the summed candidate and verified counts
     * (#623). Recorded by the review pass onto this shared instance, exactly like the runtime file
     * classes above; {@code VerificationCoverage.plus} is commutative, so the parallel batch lanes
     * may record in any order.
     */
    void recordVerificationCoverage(VerificationCoverage coverage) {
      if (coverage == null) {
        return;
      }
      verificationCoverageRef.accumulateAndGet(coverage, VerificationCoverage::plus);
    }

    /** The review-wide verification coverage recorded so far — the disclosure's counts. */
    public VerificationCoverage verificationCoverage() {
      return verificationCoverageRef.get();
    }

    /**
     * Defensive snapshot, like {@link #summaryDegradationRef()}: the live slot is only written
     * through {@link #recordVerificationCoverage} and read through {@link #verificationCoverage()}.
     */
    @Override
    public java.util.concurrent.atomic.AtomicReference<VerificationCoverage>
        verificationCoverageRef() {
      return new java.util.concurrent.atomic.AtomicReference<>(verificationCoverageRef.get());
    }

    /**
     * Records how the review's summary prose degraded — response cut at the model's length cap
     * (#500 scope A) or call skipped (or refused mid-call) at the token spend ceiling (#518) — so
     * the posted review discloses the degradation instead of leaving it log-only. The two flavors
     * arise on disjoint control paths, so a single slot suffices and the meaningless both-at-once
     * state stays unrepresentable.
     */
    void recordSummaryDegradation(SummaryDegradation degradation) {
      summaryDegradationRef.set(degradation);
    }

    /** How the summary prose degraded, if at all — the disclosure names the flavor. */
    public SummaryDegradation summaryDegradation() {
      return summaryDegradationRef.get();
    }

    /**
     * Records how the review's reasoning step-downs went (#839, #893), so the summary's
     * review-scope note discloses that the review ran at less than the configured effort, or that a
     * repeat was stopped with no answer begun. Written once by the review pass, from the ledger's
     * note, when its calls are done. A {@code null} note reads as no step-down, so the slot is
     * never empty for the verdict.
     */
    void recordReasoningStepDown(ReasoningStepDown stepDown) {
      reasoningStepDownRef.set(stepDown == null ? ReasoningStepDown.NONE : stepDown);
    }

    /** How the review's reasoning step-downs went; {@link ReasoningStepDown#NONE} when none ran. */
    public ReasoningStepDown reasoningStepDown() {
      return reasoningStepDownRef.get();
    }

    /**
     * Defensive snapshot, like {@link #summaryDegradationRef()}: the live slot is only written
     * through {@link #recordReasoningStepDown} and read through {@link #reasoningStepDown()}.
     */
    @Override
    public java.util.concurrent.atomic.AtomicReference<ReasoningStepDown> reasoningStepDownRef() {
      return new java.util.concurrent.atomic.AtomicReference<>(reasoningStepDownRef.get());
    }

    /** Records the active review model name (routed low-risk or default) for the summary footer. */
    void recordModelName(String modelName) {
      modelNameRef.set(modelName);
    }

    /** The active review model name recorded by the review pass, if any. */
    public Optional<String> modelName() {
      var name = modelNameRef.get();
      return name == null || name.isBlank() ? Optional.empty() : Optional.of(name);
    }

    /**
     * Defensive snapshot, like {@link #summaryDegradationRef()}: the live slot is only written
     * through {@link #recordModelName} and read through {@link #modelName()}.
     */
    @Override
    public java.util.concurrent.atomic.AtomicReference<String> modelNameRef() {
      return new java.util.concurrent.atomic.AtomicReference<>(modelNameRef.get());
    }

    /** Defensive copy: the mutable runtime-gap backing must never escape the plan. */
    @Override
    public List<String> runtimeUncoveredFiles() {
      return List.copyOf(runtimeUncoveredFiles);
    }

    /** Defensive copy, like {@link #runtimeUncoveredFiles()}. */
    @Override
    public List<String> spendCeilingSkippedFiles() {
      return List.copyOf(spendCeilingSkippedFiles);
    }

    /** Defensive copy, like {@link #runtimeUncoveredFiles()}. */
    @Override
    public List<String> responseCutFiles() {
      return List.copyOf(responseCutFiles);
    }

    /**
     * Defensive snapshot, like {@link #runtimeUncoveredFiles()}: the live slot is only written
     * through {@link #recordSummaryDegradation} and read through {@link #summaryDegradation()}.
     */
    @Override
    public java.util.concurrent.atomic.AtomicReference<SummaryDegradation> summaryDegradationRef() {
      return new java.util.concurrent.atomic.AtomicReference<>(summaryDegradationRef.get());
    }

    /** Why each file a failed call left unreviewed was not covered, by filename. */
    @Override
    public Map<String, String> callFailureCauses() {
      return Map.copyOf(callFailureCauses);
    }

    /** Records files a failed call left unreviewed, with why it failed (#1472). */
    void recordUncoveredFiles(List<String> filenames, String cause) {
      recordUncoveredFiles(filenames);
      filenames.stream()
          .filter(Objects::nonNull)
          .forEach(name -> callFailureCauses.putIfAbsent(name, cause));
    }

    /** Records files a batch left unreviewed at runtime, ignoring nulls and duplicates. */
    void recordUncoveredFiles(List<String> filenames) {
      recordDistinct(runtimeUncoveredFiles, filenames);
    }

    /**
     * Appends every non-null name of {@code filenames} that {@code into} does not already hold,
     * preserving first-seen order.
     *
     * <p>Both accumulators are {@link CopyOnWriteArrayList copy-on-write} lists, whose {@code
     * contains} <em>and</em> {@code add} are linear, so a scan-then-append-per-name pass was
     * quadratic twice over in the batch's file count — a count nothing bounds, since a
     * token-budgeted batch can hold hundreds of small files, and every failed or refused batch runs
     * another pass. Both halves are removed here: membership is tested against a {@link HashSet}
     * snapshot taken once per call, and the new names are appended in one {@code addAll}, which
     * copies the backing array once rather than once per appended name.
     *
     * <p>Neither change weakens the existing concurrency contract: {@code contains}-then-{@code
     * add} was never atomic either, so two threads recording the same name concurrently could
     * already both append it. The snapshot only widens that same window within a single call, and
     * the batched append narrows it back; the next call re-reads the live list regardless.
     */
    private static void recordDistinct(List<String> into, List<String> filenames) {
      var known = new HashSet<>(into);
      into.addAll(
          filenames.stream()
              .filter(name -> name != null && !known.contains(name))
              .distinct()
              .toList());
    }

    /**
     * Records files whose review call was skipped because the review's token spend ceiling was
     * reached. They flow through {@link #recordUncoveredFiles} — so the verdict holds and the
     * summary discloses them exactly like any other runtime coverage gap — and are additionally
     * remembered here so the disclosure can name the spend ceiling as the reason, distinct from the
     * token-budget omissions.
     */
    void recordSpendCeilingSkippedFiles(List<String> filenames) {
      recordUncoveredFiles(filenames);
      recordDistinct(spendCeilingSkippedFiles, filenames);
    }

    /**
     * Records files whose batch response the model cut at its length cap but whose complete leading
     * findings were salvaged (#500) — partially reviewed, a state distinct from {@link
     * #recordUncoveredFiles not reviewed}: the salvaged findings are kept and the disclosure says
     * the response was cut, not that the files were never seen. Deliberately <em>not</em> folded
     * into {@code runtimeUncoveredFiles}: these files keep their walkthrough rows and partial
     * findings; only approval is withheld ({@link #truncated()}).
     */
    void recordResponseCutFiles(List<String> filenames) {
      recordDistinct(responseCutFiles, filenames);
    }

    public boolean truncated() {
      // Clipped unseen hunks, files a failed batch never covered, files whose response was cut
      // mid-body, and files GitHub gave no patch for all withhold coverage like omitted files —
      // each holds APPROVE.
      return !omittedFiles.isEmpty()
          || !clippedFiles.isEmpty()
          || !patchlessFiles.isEmpty()
          || !runtimeUncoveredFiles.isEmpty()
          || !responseCutFiles.isEmpty();
    }

    /**
     * Files with no usable coverage: the planned omissions plus any file a failed batch left
     * unreviewed at runtime, each listed once. Consumers gating and disclosing coverage use this,
     * not {@link #omittedFiles()}, so a runtime batch failure is accounted for like an omission.
     */
    public List<String> effectiveOmittedFiles() {
      if (runtimeUncoveredFiles.isEmpty()) {
        return omittedFiles;
      }
      var merged = new LinkedHashSet<>(omittedFiles);
      merged.addAll(runtimeUncoveredFiles);
      return List.copyOf(merged);
    }

    /**
     * Clipped (partially analyzed) files minus any a failed batch left wholly uncovered — those are
     * reported as omitted, not merely clipped, so a runtime failure never has a file counted twice
     * nor its coverage overstated.
     */
    public List<String> effectiveClippedFiles() {
      if (runtimeUncoveredFiles.isEmpty()) {
        return clippedFiles;
      }
      var gapSet = new HashSet<>(runtimeUncoveredFiles);
      return clippedFiles.stream().filter(n -> !gapSet.contains(n)).toList();
    }

    public boolean multiCall() {
      return batches.size() > 1;
    }
  }

  /**
   * Plans batches for a review from its fully assembled prompt inputs. Owns the budget math: the
   * per-call input budget is {@code max-input-tokens * token-safety-margin - output-buffer-tokens},
   * one call of the {@code max-ai-calls} cap is reserved for the final summary, and the shared
   * overhead is sized from the prompt templates plus every non-diff section the batch calls
   * actually repeat — including PR context, related tests, and trailing guidance, whose omission
   * would let "in-budget" batches overshoot the real input limit. The base comparison is counted
   * too: the budgeted single-batch call keeps it (multi-batch calls drop it, so they under-fill
   * slightly, which errs safe). An explicit {@code max-input-tokens <= 0} disables budgeting.
   *
   * <p>Both lanes account for calls the same way (#664): every review ends with the summary call,
   * whether it made one review call or several, so the reservation holds for a one-batch plan as
   * much as for a many-batch one. The one allowance too small to hold both, {@code max-ai-calls=1},
   * still plans its one review call, and {@link #callCapLeavesNoSummaryCall()} tells the pipeline
   * to skip the summary rather than exceed the cap. The overhead is the review call's own: {@code
   * summaryInstructions} rides the summary call, whose overview and findings the pipeline clamps
   * against {@link #perCallInputBudget()} with that guidance counted. The system prompt counted is
   * {@code inputs.reviewSystemPrompt()} — the monolith with dimension routing off, the pull
   * request's routed prompt with it on (#665).
   */
  public BudgetPlan plan(List<GitHubPullRequestClient.FileDiff> reviewable, PromptInputs inputs) {
    var review = config.review();
    if (activeModel.maxInputTokens() <= 0) {
      return plan(reviewable, 0, 1);
    }
    // Size the overhead from the same bounded block the calls actually carry (#583): planning
    // against the raw block and sending a bounded one — or the reverse — would make the estimate
    // a fiction. A caller that applied boundPreviousFindings first did so under this same budget,
    // so it gets the same block back here.
    var bounded = boundPreviousFindings(inputs);
    return plan(
        reviewable,
        sharedOverhead(bounded),
        perCallInputBudget(),
        Math.max(1, review.maxAiCalls() - 1));
  }

  /** The text every review call of a plan repeats: its system prompt and every non-diff section. */
  private static String sharedOverhead(PromptInputs inputs) {
    // The two fence lines the pipeline wraps each batch in are counted too — small, but the safety
    // margin should absorb estimate error, not known constants. Sized from the fixed-width stand-in
    // rather than a live fence(" "): a random token's BPE width varies by tens of tokens, which
    // made the diff budget for one input a random variable and the plan non-reproducible (#604).
    // The system prompt is the one the inputs carry (#665): with routing on, the whole pull
    // request's — never smaller than any batch's, since routing a subset of the files can only
    // leave more out — so no batch overshoots on its prompt, and a pull request with no
    // configuration, test or API code gets that much more diff per call. Sizing each batch from its
    // own prompt would make the packing circular (the prompt depends on the files, the files on
    // the budget) for a saving that only exists on pull requests whose batches differ in kind.
    // The sections arrive fenced with a fresh draw each review; each is sized on its own with its
    // fences at the fixed width, so a plan is a function of its input (#1627).
    return inputs.reviewSystemPrompt()
        + PrReviewPrompts.USER
        + PromptTemplateEscaper.fenceForBudgeting()
        + PromptTemplateEscaper.forBudgeting(inputs.prContext())
        + PromptTemplateEscaper.forBudgeting(inputs.baseComparison())
        + PromptTemplateEscaper.forBudgeting(inputs.projectStack())
        + PromptTemplateEscaper.forBudgeting(inputs.relatedTests())
        + PromptTemplateEscaper.forBudgeting(inputs.previousFindings())
        + PromptTemplateEscaper.forBudgeting(inputs.repoInstructions());
  }

  /**
   * The tokens {@link #plan(List, PromptInputs)} charges every call of a review with {@code inputs}
   * before any diff. {@link PromptBudgetCheck} measures an empty review with it at start-up.
   */
  int sharedOverheadTokens(PromptInputs inputs) {
    return tokenCounter.estimateTokens(sharedOverhead(boundPreviousFindings(inputs)));
  }

  /**
   * The tokens of one call to set aside for the text a pull request brings along. For its previous
   * findings that is their limit ({@link #PREVIOUS_FINDINGS_BUDGET_SHARE}). For its title and
   * description it is an allowance, not a limit: {@link PrContextBudget} bounds them to that share
   * on the verifier and summary calls, while the review call carries them whole.
   */
  int pullRequestTextAllowance() {
    var budget = perCallInputBudget();
    return previousFindingsCap(budget) + PrContextBudget.cap(budget);
  }

  private static int previousFindingsCap(int perCallInputBudget) {
    return Math.max(1, (int) (perCallInputBudget * PREVIOUS_FINDINGS_BUDGET_SHARE));
  }

  /**
   * Whether {@code max-ai-calls} is spent by the review call alone, leaving none for the summary
   * call — the allowance of 1, the smallest the startup validator accepts. The plan keeps its one
   * review call there (a review with no review call reviews nothing), so the summary is the call
   * that gives way, disclosed as {@link SummaryDegradation#SKIPPED_AT_CALL_CAP}. Every larger
   * allowance holds the review calls and the summary call, as {@link #plan} reserves.
   */
  public boolean callCapLeavesNoSummaryCall() {
    return config.review().maxAiCalls() < 2;
  }

  /** The configured default review model name ({@code AI_MODEL}). */
  public String activeModelName() {
    return activeModel.modelName();
  }

  /**
   * Bounds the previous-findings block to {@link #PREVIOUS_FINDINGS_BUDGET_SHARE} of the per-call
   * input budget, returning the inputs the review should actually be run with (#583).
   *
   * <p>The block is the one section of the shared overhead that grows monotonically: every round
   * appends the previous round's findings, their prose and their whole comment threads, and nothing
   * ever retires them on a long-lived PR whose head keeps advancing. Because the overhead is
   * <em>shared</em> — repeated verbatim in every batch call — adding batches multiplies it instead
   * of dividing it, so the planner's only other lever (shrinking the diff budget) starves the
   * review of the code it is supposed to read, and past that, the request is rejected outright. On
   * this repository's own release PR the block reached ~437K tokens against 57–74K for a normal
   * review.
   *
   * <p>The bound is deliberately <em>not</em> a blind truncation. What the follow-up pass needs
   * from a previous finding is its identity and location — the id it must report a status for, the
   * file and line it must look at, and the title it matches against — not the prose. So the block
   * degrades by <em>condensation</em>: every entry keeps its own line (id, risk, {@code file:line},
   * title) and loses only its continuation lines (description, quoted code, thread replies). No
   * finding disappears, no id shifts, and the deterministic machinery that decides resolved /
   * unresolved is untouched by this — it runs off the structured previous-findings list, never off
   * this prompt text.
   *
   * <p>Only if the condensed block still does not fit are entries dropped, from the tail, so the
   * numbered findings whose ids {@code previous_findings_status} is keyed to outlive the advisory
   * "answered in earlier rounds" list that follows them. That is real forgetting, so it degrades
   * the safe way: an unreported finding is held open by the approve backstop rather than counted
   * resolved, and the elision is disclosed — in-band to the model, which is the consumer of the
   * block, and at {@code WARN} to the operator, the same channel the existing overhead shortfall
   * uses.
   *
   * <p>The fences and the disclosure are the floor of a cut: under a share too small for them, the
   * block becomes its fence lines around an empty body, then the disclosure, which is over the
   * share by at most their size.
   *
   * <p>Idempotent under one budget: a block at or under its share, or already cut to the floor, is
   * left as it is and the very same {@code inputs} instance is returned.
   */
  public PromptInputs boundPreviousFindings(PromptInputs inputs) {
    var previousFindings = inputs.previousFindings();
    if (previousFindings == null || previousFindings.isBlank()) {
      return inputs;
    }
    if (activeModel.maxInputTokens() <= 0) {
      // Budgeting is explicitly off: the operator asked for no cap, and this is not the place to
      // reintroduce one.
      return inputs;
    }
    var cap = previousFindingsCap(perCallInputBudget());
    var before = tokenCounter.estimateTokens(PromptTemplateEscaper.forBudgeting(previousFindings));
    if (before <= cap || PREVIOUS_FINDINGS_FLOOR.matcher(previousFindings).matches()) {
      return inputs;
    }
    var bounded = condensePreviousFindings(previousFindings, cap);
    Log.warnf(
        "Previous-findings context (%d tokens) exceeds its %d-token share of the input budget;"
            + " condensed %d finding(s) to id, location and title%s",
        before,
        cap,
        bounded.keptEntries(),
        bounded.droppedEntries() == 0
            ? ""
            : " and omitted " + bounded.droppedEntries() + " that still did not fit");
    return inputs.toBuilder().previousFindings(bounded.text()).build();
  }

  /** A bounded previous-findings block: its text and what the bounding cost. */
  private record BoundedFindings(String text, int keptEntries, int droppedEntries) {}

  /**
   * Condenses the block to entry lines only and, if that still overruns {@code capTokens}, keeps
   * the longest prefix of entries that fits. The fence lines are structural, not entries: they are
   * carried across the cut so the untrusted region can never end up unterminated with the trailing
   * notice — our own instruction — swallowed inside it.
   */
  private BoundedFindings condensePreviousFindings(String block, int capTokens) {
    var all = block.split("\n", -1);
    var fenced = isFenced(all);
    var body = fenced ? List.of(all).subList(1, all.length - 1) : List.of(all);

    var condensed = entryLinesOnly(body);

    // The disclosure has to survive the cap that forced it, so its cost — and the fences' — comes
    // off the top rather than being what gets dropped.
    var reserve = tokenCounter.estimateTokens(elisionNotice(condensed.entries()));
    if (fenced) {
      // Both fence lines at the fixed width, as the block is sized before and after the cut.
      reserve +=
          tokenCounter.estimateTokens(PromptTemplateEscaper.forBudgeting(all[0] + "\n" + all[0]));
    }
    var capped = longestPrefixWithin(condensed.lines(), capTokens, reserve);
    var kept = new ArrayList<>(capped.lines());
    var dropped = capped.dropped();
    var text = assembled(fenced ? all[0] : null, kept, dropped);
    // The lines were measured one at a time; the block is sized whole, as the next bound sizes it,
    // and the tail gives way until it fits or no line is left, which is the floor. Bounding either
    // again under the same budget leaves it as it is.
    while (!kept.isEmpty()
        && tokenCounter.estimateTokens(PromptTemplateEscaper.forBudgeting(text)) > capTokens) {
      if (startsEntry(kept.removeLast())) {
        dropped++;
      }
      text = assembled(fenced ? all[0] : null, kept, dropped);
    }
    return new BoundedFindings(text, condensed.entries() - dropped, dropped);
  }

  /**
   * The bounded block: {@code lines} inside the fence line {@code fence} (none when {@code null}),
   * then the disclosure for {@code dropped} entries outside it.
   */
  private static String assembled(String fence, List<String> lines, int dropped) {
    var text = new StringBuilder();
    if (fence != null) {
      text.append(fence).append('\n');
    }
    text.append(String.join("\n", lines));
    if (fence != null) {
      text.append('\n').append(fence);
    }
    return text.append('\n').append(elisionNotice(dropped)).toString();
  }

  /**
   * Whether the block is wrapped in the untrusted-data fence, which is only true when the first and
   * last lines are the same fence line and there is a body between them.
   */
  private static boolean isFenced(String[] lines) {
    return lines.length > 2
        && lines[0].startsWith(PromptTemplateEscaper.fencePrefix())
        && lines[0].equals(lines[lines.length - 1]);
  }

  /** The condensation pass's output: the surviving lines and how many entries they open. */
  private record CondensedBody(List<String> lines, int entries) {}

  /**
   * Drops every line that continues an entry — description, quoted code, thread reply — keeping the
   * entry lines themselves and any preamble that precedes the first entry.
   */
  private static CondensedBody entryLinesOnly(List<String> body) {
    var condensed = new ArrayList<String>(body.size());
    var entries = 0;
    var inEntry = false;
    for (var line : body) {
      var startsEntry = startsEntry(line);
      if (startsEntry) {
        entries++;
        inEntry = true;
      }
      if (startsEntry || !inEntry) {
        condensed.add(line);
      }
    }
    return new CondensedBody(condensed, entries);
  }

  /** The capping pass's output: the lines that fit and how many entries the cut dropped. */
  private record CappedBody(List<String> lines, int dropped) {}

  /**
   * The longest leading run of {@code lines} whose estimated cost, on top of {@code reserve}, stays
   * within {@code capTokens}. Cutting is one-way: once a line does not fit, nothing after it is
   * reconsidered, so the kept entries are a prefix and their ids never shift.
   */
  private CappedBody longestPrefixWithin(List<String> lines, int capTokens, int reserve) {
    var kept = new ArrayList<String>(lines.size());
    var used = reserve;
    var dropped = 0;
    var cutting = false;
    for (var line : lines) {
      if (!cutting) {
        // With the line break that joins it to the next: a line alone holds no fence pair.
        var cost = tokenCounter.estimateTokens(line + "\n");
        if (used + cost <= capTokens) {
          kept.add(line);
          used += cost;
          continue;
        }
        cutting = true;
      }
      if (startsEntry(line)) {
        dropped++;
      }
    }
    return new CappedBody(kept, dropped);
  }

  /**
   * Whether the line opens a previous-findings entry: a numbered finding ({@code "3. [HIGH] …"},
   * the id space {@code previous_findings_status} references) or an answered-earlier bullet. Detail
   * lines — descriptions, quoted code, thread replies — are indented under their entry, so they
   * never match; an untrusted description line that mimics the shape at most survives condensation,
   * which is what it already did before it.
   */
  private static boolean startsEntry(String line) {
    return line.startsWith("- ") || NUMBERED_ENTRY.matcher(line).find();
  }

  /**
   * The elision disclosure, appended outside the fence so it reads as instruction rather than as
   * more untrusted data. It tells the model what it is looking at (identity only) and forbids the
   * one dangerous inference — that a finding it cannot see in full has been dealt with.
   *
   * <p>It also restates what the block's own section header used to say about the unnumbered
   * entries. That header is a detail line under the entry above it and condenses away with the
   * rest; saying it here instead makes the meaning survive the elision, keeps it out of the
   * untrusted region, and does not make the bound depend on matching another class's prose.
   */
  private static String elisionNotice(int droppedEntries) {
    if (droppedEntries <= 0) {
      return CONDENSED_NOTICE;
    }
    return CONDENSED_NOTICE + "\n(" + droppedEntries + OMITTED_NOTICE;
  }

  /**
   * The per-call input-token budget every review-path AI call must fit — {@code max-input-tokens *
   * token-safety-margin - reserved-output-tokens} — or {@link Integer#MAX_VALUE} when budgeting is
   * disabled. Each term is the active model's effective value ({@link ActiveModelSettings}): the
   * max input tokens are the global budget bounded by the model's input cap, the margin honors the
   * per-model override, and the reservation is the (per-model-overridable) output buffer on a
   * shared window but zero for a model marked {@code separate-output-budget} — its response never
   * draws on this pool. Shared with the pipeline so the summary call is bounded by the same ceiling
   * as the batch calls.
   */
  public int perCallInputBudget() {
    var maxInputTokens = activeModel.maxInputTokens();
    if (maxInputTokens <= 0) {
      return Integer.MAX_VALUE;
    }
    return (int) (maxInputTokens * activeModel.tokenSafetyMargin())
        - activeModel.reservedOutputTokens();
  }

  /**
   * Plans batches given the per-call input budget and the shared prompt overhead that every batch
   * call repeats. The diff budget is what remains of {@code inputBudgetTokens} after that overhead,
   * so each call's full prompt (shared + one batch's diff) stays within the model's input limit.
   * Overhead consuming the whole budget must not silently disable budgeting (the operator
   * configured a limit; the prompt is at its largest exactly then), so the diff budget is floored
   * at 1 token — most files then overflow into {@link BudgetPlan#omittedFiles()} and the partial
   * review is disclosed.
   */
  BudgetPlan plan(
      List<GitHubPullRequestClient.FileDiff> reviewable,
      String sharedPromptOverhead,
      int inputBudgetTokens,
      int maxBatches) {
    // The caller sizes each fenced section at the fence's fixed width (#604, #1627).
    var overheadTokens = tokenCounter.estimateTokens(sharedPromptOverhead);
    var diffBudget = inputBudgetTokens - overheadTokens;
    if (diffBudget <= 0) {
      Log.warnf(
          "Shared prompt overhead (%d tokens) consumes the whole input budget (%d tokens);"
              + " batching with a minimal diff budget — most files will be omitted by name",
          overheadTokens, inputBudgetTokens);
      diffBudget = 1;
    }
    return plan(reviewable, diffBudget, maxBatches);
  }

  /**
   * Plans batches for the already-ignore-glob-filtered {@code reviewable} files. A {@code
   * diffBudgetTokens <= 0} disables budgeting — every file with a patch lands in a single batch
   * (the legacy "no cap" behaviour for an explicit {@code max-input-tokens=0}); overload above
   * never passes it. A patchless file is classified on that lane as well (#785): nothing about a
   * missing budget puts content into a diff GitHub returned none for.
   */
  BudgetPlan plan(
      List<GitHubPullRequestClient.FileDiff> reviewable, int diffBudgetTokens, int maxBatches) {
    var budgeted = diffBudgetTokens > 0;
    if (reviewable.isEmpty()) {
      return BudgetPlan.builder(List.of(), budgeted).build();
    }

    var rendered = renderAndSize(reviewable, diffBudgetTokens);

    if (!budgeted) {
      // One uncapped batch, and no budget omission or clip can exist without a budget. The
      // patchless class is still real here: the plan carries it so the verdict holds approval
      // and names the file the model never read (#785).
      return BudgetPlan.builder(List.of(toBatch(rendered.sized())), false)
          .patchlessFiles(rendered.patchless())
          .build();
    }
    return pack(rendered, diffBudgetTokens, Math.max(1, maxBatches));
  }

  /** A file rendered to its diff section with a token estimate (oversized files pre-clipped). */
  private record Sized(GitHubPullRequestClient.FileDiff file, String text, int tokens) {}

  /**
   * Rendered sections plus the files no clipping could fit (omitted by name, never packed) and the
   * files that were clipped to fit (covered, but only partially analyzed).
   */
  private record Rendered(
      List<Sized> sized, List<String> unclippable, List<String> clipped, List<String> patchless) {}

  private Rendered renderAndSize(
      List<GitHubPullRequestClient.FileDiff> reviewable, int diffBudgetTokens) {
    var ordered = new ArrayList<>(reviewable);
    // The name tie-break only fires between files of equal size, and natural ordering on a null
    // key throws. Unnamed last: packing is impact-descending, so whatever sorts last is what the
    // bin cap omits first, and a degenerate entry must never displace a well-formed file — a
    // finding on a file the model cannot name has no path to anchor an inline comment to anyway.
    // Build manifests go first (#935): they are small, so impact-descending packing put them last,
    // where the bin cap omits first, yet they decide what the build produces — the proof of a
    // Dockerfile copying a jar the pom never builds sits in the pom. With triage on (#666), the
    // high-risk paths follow them and the low-risk paths go last.
    ordered.sort(
        priority()
            .thenComparing(
                Comparator.comparingInt(
                        (GitHubPullRequestClient.FileDiff f) -> f.additions() + f.deletions())
                    .reversed())
            .thenComparing(
                GitHubPullRequestClient.FileDiff::filename,
                Comparator.nullsLast(Comparator.naturalOrder())));

    var reviewableNames = ReviewDiffFormatter.namesOf(reviewable);
    var rendered =
        new Rendered(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    for (var file : ordered) {
      if (isPatchlessWithChanges(file)) {
        // GitHub returns a null/blank patch for binary files and for text diffs too large to
        // display, while still reporting real additions/deletions. Its rendered section is a bare
        // header with no ```diff``` body — there is nothing for the model to read — so packing it
        // would count the file as fully reviewed and let an unbacked "resolved" claim through.
        // Never packed, holds APPROVE, disclosed — but as its own class, not as a budget omission:
        // the file did not exceed anything, GitHub simply returned no content (#628). Decided
        // ahead of the budget branch because it is a property of the file, not of the budget:
        // the disabled-budgeting path below used to pack such a file as reviewed (#785).
        recordName(rendered.patchless(), file.filename());
        continue;
      }
      var section = formatter.formatFileSection(file, reviewableNames);
      if (diffBudgetTokens <= 0) {
        // The disabled-budgeting path never reads the estimates; skip the BPE pass entirely.
        rendered.sized().add(new Sized(file, section, 0));
      } else {
        sizeWithinBudget(file, section, diffBudgetTokens, rendered);
      }
    }
    return rendered;
  }

  /**
   * The first sort key of the packing order: {@link FileTriage}'s tiers with {@code
   * REVIEW_TRIAGE_ENABLED} on, else build manifests ahead of every other file.
   */
  private Comparator<GitHubPullRequestClient.FileDiff> priority() {
    if (config.review().triageEnabled()) {
      return FileTriage.of(config).byTier();
    }
    return Comparator.comparing(
        (GitHubPullRequestClient.FileDiff f) -> !ReviewDiffFormatter.isBuildManifest(f.filename()));
  }

  /**
   * Estimates (clipping if oversized) one file section into the rendered result. A clipped file is
   * recorded so the summary can disclose the partial coverage; a file no clip fits is recorded as
   * unclippable — content the model would never see must not count as reviewed, so it is reported
   * by name (holds APPROVE, disclosed) instead of packing a placeholder as coverage. Patchless
   * files never reach here; {@link #renderAndSize} classifies them on both lanes.
   */
  private void sizeWithinBudget(
      GitHubPullRequestClient.FileDiff file,
      String section,
      int diffBudgetTokens,
      Rendered rendered) {
    var tokens = promptTokens(section);
    if (tokens <= diffBudgetTokens) {
      rendered.sized().add(new Sized(file, section, tokens));
      return;
    }
    var clipped = clipToBudget(section, tokens, diffBudgetTokens);
    if (clipped == null) {
      recordName(rendered.unclippable(), file.filename());
      return;
    }
    recordName(rendered.clipped(), file.filename());
    rendered.sized().add(new Sized(file, clipped.text(), clipped.tokens()));
  }

  /**
   * Records a coverage-gap filename, standing in for a null one. {@code FileDiff.filename()} is not
   * validated at construction, and a null name reaching the plan's name lists makes the {@code
   * List.copyOf} in the {@link BudgetPlan} constructor throw — failing the whole review at plan
   * time for a file the disclosure could not have named anyway.
   *
   * <p>Dropping the entry instead would be worse than the crash it avoids, and silently: these
   * lists are not only display text, their <em>size</em> is what {@link BudgetPlan#truncated()}
   * gates APPROVE on. If the unnamed file were the only gap, the count would fall to zero and a
   * file the model never read would stop withholding approval — the bot approving a PR it did not
   * fully see. So the gap keeps a slot and the disclosure names it as best it can (#473).
   *
   * <p>Two unnamed gaps in different classes can collide on the placeholder and be deduplicated by
   * the omitted/clipped disjointness filter. Both are gaps and both hold approval, so the outcome
   * stays honest in the direction that matters.
   */
  private static void recordName(List<String> names, String filename) {
    names.add(filename == null ? UNNAMED_FILE : filename);
  }

  /**
   * A reviewable file GitHub reported with real additions/deletions but no patch text (binary, or a
   * text diff too large to display). It survives {@link ReviewDiffFormatter#isPureRename} (which
   * needs a zero change count) yet has no diff to review, so it must be omitted, not packed.
   */
  private static boolean isPatchlessWithChanges(GitHubPullRequestClient.FileDiff file) {
    var patch = file.patch();
    return (patch == null || patch.isBlank()) && file.additions() + file.deletions() > 0;
  }

  private static DiffBatch toBatch(List<Sized> sized) {
    var text = new StringBuilder();
    var files = new ArrayList<GitHubPullRequestClient.FileDiff>(sized.size());
    var tokens = 0;
    for (var s : sized) {
      text.append(s.text());
      files.add(s.file());
      tokens += s.tokens();
    }
    return new DiffBatch(text.toString(), files, tokens);
  }

  private static BudgetPlan pack(Rendered rendered, int diffBudgetTokens, int maxBatches) {
    var binSections = new ArrayList<List<Sized>>();
    var binTokens = new ArrayList<Integer>();
    var omitted = new ArrayList<>(rendered.unclippable());
    var packed = new ArrayList<Sized>();

    for (var s : rendered.sized()) {
      int target = firstFit(binTokens, s.tokens(), diffBudgetTokens);
      if (target < 0 && binSections.size() < maxBatches) {
        binSections.add(new ArrayList<>());
        binTokens.add(0);
        target = binSections.size() - 1;
      }
      if (target < 0) {
        recordName(omitted, s.file().filename());
        continue;
      }
      binSections.get(target).add(s);
      binTokens.set(target, binTokens.get(target) + s.tokens());
      packed.add(s);
    }

    var batches =
        keepTestsWithSources(packed, binSections, diffBudgetTokens).stream()
            .map(DiffBudgetPlanner::toBatch)
            .toList();
    // A clipped file can still overflow every bin and end up omitted; each file must land in
    // exactly one class or the disclosure would list it twice and the verdict double-count it.
    var omittedSet = new HashSet<>(omitted);
    var clipped = rendered.clipped().stream().filter(n -> !omittedSet.contains(n)).toList();
    return BudgetPlan.builder(batches, true)
        .omittedFiles(omitted)
        .clippedFiles(clipped)
        .patchlessFiles(rendered.patchless())
        .build();
  }

  /**
   * Test-source pairs tried per plan, in priority order. Each try re-packs every file, so an
   * uncapped diff would cost the square of its file count.
   */
  private static final int MAX_REGROUPED_PAIRS = 200;

  /**
   * Regroups the files that already made it into a batch so a test shares one with its source
   * (#1472). Links are tried one at a time in priority order, and one is kept only while every file
   * still fits in no more bins than {@code bins} has, so neither what is reviewed nor how many
   * calls it takes changes.
   */
  private static List<List<Sized>> keepTestsWithSources(
      List<Sized> packed, List<List<Sized>> bins, int diffBudgetTokens) {
    if (bins.size() < 2) {
      return bins;
    }
    var links = TestSourcePairs.link(packed.stream().map(s -> s.file().filename()).toList());
    var testsBySource = new HashMap<Integer, List<Integer>>();
    var result = bins;
    for (var link : links.entrySet().stream().limit(MAX_REGROUPED_PAIRS).toList()) {
      var tests = testsBySource.computeIfAbsent(link.getValue(), k -> new ArrayList<>());
      tests.add(link.getKey());
      var regrouped = packGroups(packed, testsBySource, diffBudgetTokens, bins.size());
      if (regrouped.isPresent()) {
        result = regrouped.get();
      } else {
        tests.removeLast();
      }
    }
    return result;
  }

  /**
   * First-fit over groups, each a source with its tests or a file on its own, ordered by the
   * group's highest-priority member. Empty when some group has no room within {@code maxBins}.
   */
  private static Optional<List<List<Sized>>> packGroups(
      List<Sized> packed,
      Map<Integer, List<Integer>> testsBySource,
      int diffBudgetTokens,
      int maxBins) {
    var sourceByTest = new HashMap<Integer, Integer>();
    testsBySource.forEach((source, tests) -> tests.forEach(t -> sourceByTest.put(t, source)));
    var groups = new LinkedHashMap<Integer, List<Sized>>();
    for (var i = 0; i < packed.size(); i++) {
      groups
          .computeIfAbsent(sourceByTest.getOrDefault(i, i), k -> new ArrayList<>())
          .add(packed.get(i));
    }
    var bins = new ArrayList<List<Sized>>();
    var binTokens = new ArrayList<Integer>();
    for (var group : groups.values()) {
      var tokens = group.stream().mapToInt(Sized::tokens).sum();
      int target = firstFit(binTokens, tokens, diffBudgetTokens);
      if (target < 0 && bins.size() < maxBins && tokens <= diffBudgetTokens) {
        bins.add(new ArrayList<>());
        binTokens.add(0);
        target = bins.size() - 1;
      }
      if (target < 0) {
        return Optional.empty();
      }
      bins.get(target).addAll(group);
      binTokens.set(target, binTokens.get(target) + tokens);
    }
    return Optional.of(bins);
  }

  /** Index of the first open bin with room for {@code tokens}, or -1 if none. */
  private static int firstFit(List<Integer> binTokens, int tokens, int budget) {
    for (var i = 0; i < binTokens.size(); i++) {
      if (binTokens.get(i) + tokens <= budget) {
        return i;
      }
    }
    return -1;
  }

  /**
   * The tokens a section costs in the review prompt, which carries it with each line's number
   * (#1320). The batch keeps the plain section; only its size is measured on the numbered text.
   */
  private int promptTokens(String section) {
    return tokenCounter.estimateTokens(DiffLineNumbers.annotate(section));
  }

  /**
   * Hunk-clips a single oversized file section down to {@code budgetTokens}. Converts the token
   * budget to a line budget by ratio and re-clips from the original a few times until it fits — a
   * bounded loop, since {@link ReviewDiffFormatter#truncateSection} is monotonic in line count.
   * Returns {@code null} when even a one-line clip stays over budget (pathologically small
   * budgets): the caller must omit the file by name rather than present a stub as coverage.
   *
   * <p>{@code sectionTokens} is the size the caller already measured, and the result carries the
   * clip's measured size, so each candidate text is annotated and counted once.
   */
  private Clip clipToBudget(String section, int sectionTokens, int budgetTokens) {
    var target = Math.max(1, (int) (budgetTokens * 0.9));
    var lines = ReviewDiffFormatter.lineCount(section);
    var clipped = section;
    var clippedTokens = sectionTokens;
    for (var i = 0; i < 8 && clippedTokens > budgetTokens; i++) {
      var ratio = Math.min(0.95, (double) target / Math.max(1, clippedTokens));
      lines = Math.max(1, (int) (lines * ratio));
      clipped = ReviewDiffFormatter.truncateSection(section, lines);
      clippedTokens = promptTokens(clipped);
    }
    if (clippedTokens > budgetTokens) {
      Log.warnf(
          "File section exceeds the %d-token budget even after clipping; omitting the file by name",
          budgetTokens);
      return null;
    }
    return new Clip(clipped, clippedTokens);
  }

  /** A clipped section and its size in the review prompt. */
  private record Clip(String text, int tokens) {}
}
