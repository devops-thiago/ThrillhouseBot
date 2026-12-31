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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Aggregated result of a full review orchestration. */
@RegisterForReflection
public record ReviewResult(
    List<Finding> findings,
    int criticalCount,
    int highCount,
    int mediumCount,
    int lowCount,
    RiskLevel highestRisk,
    Verdict verdict,
    boolean isFirstReview,
    String summaryMarkdown,
    List<PreviousFindingStatus> previousStatuses,
    List<CiCheck> offendingCiChecks,
    int omittedFiles,
    boolean ciUnreadable,
    // False when the required-context set could not be resolved; rendered CI copy then drops
    // "required".
    boolean requiredContextsKnown,
    TruncationDetail truncation,
    // How many outstanding findings were severe enough to block but were denied eligibility by
    // their confidence alone, on a review that did not end up requesting changes — see
    // #confidenceHoldNotice(int). Zero whenever the hedge was not what decided the verdict.
    int blockingWithheldByConfidence,
    // Findings from earlier rounds still open after this one (#917): the summary edited in place
    // describes the pull request's current state, so it lists these beside the round's own
    // findings. Not part of findings(), which stays this round's set for the verdict, the check
    // run and the inline comments.
    List<Finding> openPreviousFindings) {

  private static final String STATUS_SUPERSEDED = "superseded";

  public ReviewResult {
    findings = List.copyOf(findings);
    previousStatuses = List.copyOf(previousStatuses);
    openPreviousFindings = List.copyOf(openPreviousFindings);
    offendingCiChecks = offendingCiChecks == null ? List.of() : List.copyOf(offendingCiChecks);
    truncation = truncation == null ? TruncationDetail.EMPTY : truncation;
    if (verdict == null) {
      verdict =
          new Verdict(ReviewState.fromHighestRisk(highestRisk), false, CheckRunSettings.DEFAULT);
    } else if (verdict.reviewState() == null) {
      verdict =
          new Verdict(
              ReviewState.fromHighestRisk(highestRisk),
              verdict.priorRoundsUnreadable(),
              verdict.checkRunSettings(),
              verdict.heldUntilPush(),
              verdict.onlyWithheldFiles());
    }
  }

  @RegisterForReflection
  public record CheckRunSettings(CheckFailOn checkFailOn, BlockingStrictness blockingStrictness) {
    public static final CheckRunSettings DEFAULT =
        new CheckRunSettings(CheckFailOn.BLOCKING, BlockingStrictness.BALANCED);

    public CheckRunSettings {
      checkFailOn = checkFailOn == null ? CheckFailOn.BLOCKING : checkFailOn;
      blockingStrictness =
          blockingStrictness == null ? BlockingStrictness.BALANCED : blockingStrictness;
    }
  }

  /**
   * @param onlyWithheldFiles whether the round was held from APPROVE because every file it could
   *     have read is one whose content the configuration withholds from the model (#1959)
   */
  @RegisterForReflection
  public record Verdict(
      ReviewState reviewState,
      boolean priorRoundsUnreadable,
      CheckRunSettings checkRunSettings,
      boolean heldUntilPush,
      boolean onlyWithheldFiles) {
    public Verdict {
      checkRunSettings = checkRunSettings == null ? CheckRunSettings.DEFAULT : checkRunSettings;
    }

    /** A verdict of a round that read the content of at least one file. */
    public Verdict(
        ReviewState reviewState,
        boolean priorRoundsUnreadable,
        CheckRunSettings checkRunSettings,
        boolean heldUntilPush) {
      this(reviewState, priorRoundsUnreadable, checkRunSettings, heldUntilPush, false);
    }

    /** A verdict whose hold on unreadable rounds, if it has one, is for this round alone. */
    public Verdict(
        ReviewState reviewState, boolean priorRoundsUnreadable, CheckRunSettings checkRunSettings) {
      this(reviewState, priorRoundsUnreadable, checkRunSettings, false);
    }

    /**
     * The verdict of a round whose earlier rounds were all readable, under the default check-run
     * settings. A null state is derived from the result's highest risk.
     */
    public static Verdict of(ReviewState reviewState) {
      return new Verdict(reviewState, false, CheckRunSettings.DEFAULT);
    }
  }

  public ReviewState reviewState() {
    return verdict.reviewState();
  }

  public boolean priorRoundsUnreadable() {
    return verdict.priorRoundsUnreadable();
  }

  /**
   * The banner of a round held for an earlier one that could not be read, or an empty string when
   * it is not: it says how long the hold lasts, and names the threads only when what is missing may
   * have one.
   */
  String priorRoundsNotice() {
    if (!priorRoundsUnreadable()) {
      return "";
    }
    return verdict.heldUntilPush()
        ? PRIOR_ROUNDS_HELD_UNTIL_PUSH_NOTICE
        : PRIOR_ROUNDS_UNREADABLE_NOTICE;
  }

  /** The one-sentence check-run form of {@link #priorRoundsNotice} for a held round. */
  String priorRoundsBrief() {
    return verdict.heldUntilPush()
        ? PRIOR_ROUNDS_HELD_UNTIL_PUSH_BRIEF
        : PRIOR_ROUNDS_UNREADABLE_BRIEF;
  }

  /**
   * True when this round was held from APPROVE because the pull request changes only files whose
   * content is withheld from the model (#1959): no model read anything, so nothing was reviewed
   * beyond what the fixed rules check.
   */
  public boolean onlyWithheldFiles() {
    return verdict.onlyWithheldFiles();
  }

  /** The banner of a round {@linkplain #onlyWithheldFiles() held for that}, or an empty string. */
  String onlyWithheldNotice() {
    return onlyWithheldFiles() ? ONLY_WITHHELD_NOTICE : "";
  }

  public CheckRunSettings checkRunSettings() {
    return verdict.checkRunSettings();
  }

  public CheckFailOn checkFailOn() {
    return checkRunSettings().checkFailOn();
  }

  /**
   * Starts a result from the two components no result may leave to a default: the round's findings
   * and its verdict. A verdict left out would be read as one with every earlier round readable,
   * which can allow an approval that should be held, so both are arguments here and not setters.
   * Every other component starts at the value of a complete review of a clean change: no counts, no
   * risk, an empty summary, nothing omitted, CI readable and its required set known. The result is
   * not a first review unless {@link Builder#firstReview} says so.
   */
  public static Builder builder(List<Finding> findings, Verdict verdict) {
    return new Builder(findings, verdict);
  }

  /**
   * A builder holding every component of this result, for a copy that changes some of them. A
   * component added to the record later is carried by the copy without a change at the call site.
   */
  public Builder toBuilder() {
    return new Builder(findings, verdict)
        .criticalCount(criticalCount)
        .highCount(highCount)
        .mediumCount(mediumCount)
        .lowCount(lowCount)
        .highestRisk(highestRisk)
        .firstReview(isFirstReview)
        .summaryMarkdown(summaryMarkdown)
        .previousStatuses(previousStatuses)
        .offendingCiChecks(offendingCiChecks)
        .omittedFiles(omittedFiles)
        .ciUnreadable(ciUnreadable)
        .requiredContextsKnown(requiredContextsKnown)
        .truncation(truncation)
        .blockingWithheldByConfidence(blockingWithheldByConfidence)
        .openPreviousFindings(openPreviousFindings);
  }

  /** Builds a {@link ReviewResult} by component name; see {@link ReviewResult#builder}. */
  public static final class Builder {
    private List<Finding> findings;
    private Verdict verdict;
    private int criticalCount;
    private int highCount;
    private int mediumCount;
    private int lowCount;
    private RiskLevel highestRisk;
    private boolean firstReview;
    private String summaryMarkdown = "";
    private List<PreviousFindingStatus> previousStatuses = List.of();
    private List<CiCheck> offendingCiChecks = List.of();
    private int omittedFiles;
    private boolean ciUnreadable;
    private boolean requiredContextsKnown = true;
    private TruncationDetail truncation = TruncationDetail.EMPTY;
    private int blockingWithheldByConfidence;
    private List<Finding> openPreviousFindings = List.of();

    private Builder(List<Finding> findings, Verdict verdict) {
      findings(findings);
      verdict(verdict);
    }

    public Builder findings(List<Finding> findings) {
      this.findings = List.copyOf(findings);
      return this;
    }

    public Builder verdict(Verdict verdict) {
      this.verdict = Objects.requireNonNull(verdict, "verdict");
      return this;
    }

    public Builder criticalCount(int criticalCount) {
      this.criticalCount = criticalCount;
      return this;
    }

    public Builder highCount(int highCount) {
      this.highCount = highCount;
      return this;
    }

    public Builder mediumCount(int mediumCount) {
      this.mediumCount = mediumCount;
      return this;
    }

    public Builder lowCount(int lowCount) {
      this.lowCount = lowCount;
      return this;
    }

    public Builder highestRisk(RiskLevel highestRisk) {
      this.highestRisk = highestRisk;
      return this;
    }

    public Builder firstReview(boolean firstReview) {
      this.firstReview = firstReview;
      return this;
    }

    public Builder summaryMarkdown(String summaryMarkdown) {
      this.summaryMarkdown = summaryMarkdown;
      return this;
    }

    public Builder previousStatuses(List<PreviousFindingStatus> previousStatuses) {
      this.previousStatuses = List.copyOf(previousStatuses);
      return this;
    }

    /** A null list is read as no offending check, as the record reads it. */
    public Builder offendingCiChecks(List<CiCheck> offendingCiChecks) {
      this.offendingCiChecks =
          offendingCiChecks == null ? List.of() : List.copyOf(offendingCiChecks);
      return this;
    }

    public Builder omittedFiles(int omittedFiles) {
      this.omittedFiles = omittedFiles;
      return this;
    }

    public Builder ciUnreadable(boolean ciUnreadable) {
      this.ciUnreadable = ciUnreadable;
      return this;
    }

    public Builder requiredContextsKnown(boolean requiredContextsKnown) {
      this.requiredContextsKnown = requiredContextsKnown;
      return this;
    }

    /** A null detail is read as {@link TruncationDetail#EMPTY}, as the record reads it. */
    public Builder truncation(TruncationDetail truncation) {
      this.truncation = truncation == null ? TruncationDetail.EMPTY : truncation;
      return this;
    }

    public Builder blockingWithheldByConfidence(int blockingWithheldByConfidence) {
      this.blockingWithheldByConfidence = blockingWithheldByConfidence;
      return this;
    }

    public Builder openPreviousFindings(List<Finding> openPreviousFindings) {
      this.openPreviousFindings = List.copyOf(openPreviousFindings);
      return this;
    }

    public ReviewResult build() {
      return new ReviewResult(
          findings,
          criticalCount,
          highCount,
          mediumCount,
          lowCount,
          highestRisk,
          verdict,
          firstReview,
          summaryMarkdown,
          previousStatuses,
          offendingCiChecks,
          omittedFiles,
          ciUnreadable,
          requiredContextsKnown,
          truncation,
          blockingWithheldByConfidence,
          openPreviousFindings);
    }
  }

  /**
   * Which files the review left uncovered, by name and by reason: {@code omittedFileNames} were
   * never sent because the diff exceeded the token budget, {@code clippedFileNames} were
   * hunk-clipped and only partially analyzed, {@code patchlessFileNames} had no patch text to
   * review at all — GitHub reports real additions/deletions but returns no content for binary files
   * and for text diffs too large to display, so no budget could have covered them and the rendered
   * copy must not blame the budget (#628) — {@code spendCeilingSkippedFileNames} had their review
   * call skipped because the review's token spend ceiling ({@code REVIEW_MAX_TOKENS_PER_REVIEW})
   * was reached — a different reason with a different fix, so the rendered copy names it separately
   * — and {@code responseCutFileNames} were only partially reviewed because the model's response
   * was cut at its length cap and the findings up to the cut were kept (#500). {@code
   * callFailedFileNames} were sent but their review call failed all its retries (#655) — a
   * different reason again, so the rendered copy must not blame the diff budget for them. {@code
   * summaryDegradation} marks the same degradations on the summary call: the findings are complete,
   * but the prose summary either was salvaged from a length-cap-cut response or replaced by the
   * counts-only fallback ({@link SummaryDegradation#RESPONSE_CUT}), or the call was skipped (or
   * refused mid-call) because the review's token spend ceiling ({@code
   * REVIEW_MAX_TOKENS_PER_REVIEW}) was reached ({@link SummaryDegradation#SKIPPED_AT_CEILING},
   * #518), or the call failed all its retries ({@link SummaryDegradation#SUMMARY_FAILED}, #851).
   * {@code verification} marks how much of the finding set the second-pass verification audit
   * covered (#623): like the summary degradation it is not a file-coverage gap — the verifier fails
   * open by design, so every finding posts either way — but a finding set the audit never (or only
   * partially) screened must say so instead of reading exactly like a verified one. The file
   * classes are all empty on the legacy line-cap path, where only a count is known — the rendered
   * copy then falls back to the numeric clause — but {@code summaryDegradation} (#1372) and {@code
   * verification} are carried on that lane too: the legacy uncapped single call summarizes and
   * verifies like any other, so neither disclosure depends on the plan being budgeted.
   */
  @RegisterForReflection
  public record TruncationDetail(
      List<String> omittedFileNames,
      List<String> clippedFileNames,
      List<String> patchlessFileNames,
      List<String> spendCeilingSkippedFileNames,
      List<String> responseCutFileNames,
      List<String> callFailedFileNames,
      SummaryDegradation summaryDegradation,
      VerificationCoverage verification,
      Map<String, String> callFailureCauses) {
    public static final TruncationDetail EMPTY = builder().build();

    /**
     * Starts a detail with nothing uncovered: no file in any class, a complete summary, every
     * attempted verification completed and no failure cause. Every component has that empty value
     * and {@link #EMPTY} is built from it, so none is an argument here; the six file classes are
     * adjacent lists of names, each one clause of the posted note, and are set by name.
     */
    public static Builder builder() {
      return new Builder();
    }

    /**
     * A builder holding every component of this detail, for a copy that changes some of them. A
     * component added to the record must be added here too, or a copy carries its default.
     */
    public Builder toBuilder() {
      return new Builder()
          .omittedFileNames(omittedFileNames)
          .clippedFileNames(clippedFileNames)
          .patchlessFileNames(patchlessFileNames)
          .spendCeilingSkippedFileNames(spendCeilingSkippedFileNames)
          .responseCutFileNames(responseCutFileNames)
          .callFailedFileNames(callFailedFileNames)
          .summaryDegradation(summaryDegradation)
          .verification(verification)
          .callFailureCauses(callFailureCauses);
    }

    /**
     * Builds a {@link TruncationDetail} by component name; see {@link TruncationDetail#builder}.
     */
    public static final class Builder {
      private List<String> omittedFileNames = List.of();
      private List<String> clippedFileNames = List.of();
      private List<String> patchlessFileNames = List.of();
      private List<String> spendCeilingSkippedFileNames = List.of();
      private List<String> responseCutFileNames = List.of();
      private List<String> callFailedFileNames = List.of();
      private SummaryDegradation summaryDegradation = SummaryDegradation.NONE;
      private VerificationCoverage verification = VerificationCoverage.EMPTY;
      private Map<String, String> callFailureCauses = Map.of();

      private Builder() {}

      /** A null list is read as no file, as the record reads it. */
      public Builder omittedFileNames(List<String> omittedFileNames) {
        this.omittedFileNames =
            omittedFileNames == null ? List.of() : List.copyOf(omittedFileNames);
        return this;
      }

      /** A null list is read as no file, as the record reads it. */
      public Builder clippedFileNames(List<String> clippedFileNames) {
        this.clippedFileNames =
            clippedFileNames == null ? List.of() : List.copyOf(clippedFileNames);
        return this;
      }

      /** A null list is read as no file, as the record reads it. */
      public Builder patchlessFileNames(List<String> patchlessFileNames) {
        this.patchlessFileNames =
            patchlessFileNames == null ? List.of() : List.copyOf(patchlessFileNames);
        return this;
      }

      /** A null list is read as no file, as the record reads it. */
      public Builder spendCeilingSkippedFileNames(List<String> spendCeilingSkippedFileNames) {
        this.spendCeilingSkippedFileNames =
            spendCeilingSkippedFileNames == null
                ? List.of()
                : List.copyOf(spendCeilingSkippedFileNames);
        return this;
      }

      /** A null list is read as no file, as the record reads it. */
      public Builder responseCutFileNames(List<String> responseCutFileNames) {
        this.responseCutFileNames =
            responseCutFileNames == null ? List.of() : List.copyOf(responseCutFileNames);
        return this;
      }

      /** A null list is read as no file, as the record reads it. */
      public Builder callFailedFileNames(List<String> callFailedFileNames) {
        this.callFailedFileNames =
            callFailedFileNames == null ? List.of() : List.copyOf(callFailedFileNames);
        return this;
      }

      /** A null degradation is read as none, as the record reads it. */
      public Builder summaryDegradation(SummaryDegradation summaryDegradation) {
        this.summaryDegradation = summaryDegradation;
        return this;
      }

      /**
       * A null coverage is read as every attempted verification completed, as the record reads it.
       */
      public Builder verification(VerificationCoverage verification) {
        this.verification = verification;
        return this;
      }

      /** A null map is read as no cause known, as the record reads it. */
      public Builder callFailureCauses(Map<String, String> callFailureCauses) {
        this.callFailureCauses =
            callFailureCauses == null ? Map.of() : Map.copyOf(callFailureCauses);
        return this;
      }

      public TruncationDetail build() {
        return new TruncationDetail(
            omittedFileNames,
            clippedFileNames,
            patchlessFileNames,
            spendCeilingSkippedFileNames,
            responseCutFileNames,
            callFailedFileNames,
            summaryDegradation,
            verification,
            callFailureCauses);
      }
    }

    public TruncationDetail {
      omittedFileNames = omittedFileNames == null ? List.of() : List.copyOf(omittedFileNames);
      clippedFileNames = clippedFileNames == null ? List.of() : List.copyOf(clippedFileNames);
      patchlessFileNames = patchlessFileNames == null ? List.of() : List.copyOf(patchlessFileNames);
      spendCeilingSkippedFileNames =
          spendCeilingSkippedFileNames == null
              ? List.of()
              : List.copyOf(spendCeilingSkippedFileNames);
      responseCutFileNames =
          responseCutFileNames == null ? List.of() : List.copyOf(responseCutFileNames);
      callFailedFileNames =
          callFailedFileNames == null ? List.of() : List.copyOf(callFailedFileNames);
      summaryDegradation =
          summaryDegradation == null ? SummaryDegradation.NONE : summaryDegradation;
      verification = verification == null ? VerificationCoverage.EMPTY : verification;
      callFailureCauses = callFailureCauses == null ? Map.of() : Map.copyOf(callFailureCauses);
    }

    public boolean isEmpty() {
      return !hasFileGaps()
          && summaryDegradation == SummaryDegradation.NONE
          && !verification.disclosed();
    }

    /**
     * Whether any per-file coverage gap exists — a name in any of the six file classes. False for a
     * detail whose only content is a summary degradation: the findings then cover the whole diff,
     * so surfaces whose framing is per-file partial coverage (the on-demand disclosure, the delta
     * comment) treat such a detail as empty (#516) while the summary-aware surfaces (banner,
     * coverage clause, check-run brief) still disclose the degradation.
     */
    public boolean hasFileGaps() {
      return !omittedFileNames.isEmpty()
          || !clippedFileNames.isEmpty()
          || !patchlessFileNames.isEmpty()
          || !spendCeilingSkippedFileNames.isEmpty()
          || !responseCutFileNames.isEmpty()
          || !callFailedFileNames.isEmpty();
    }

    /**
     * How many files the six gap classes name in total, the omitted names included. A caller's
     * omitted count can exceed it: the legacy lane knows its line-cap omissions only as a count
     * while naming its patchless files (#785). The clause and the brief render that difference, and
     * only the difference, under the numeric wording, clamped at zero, so a named class never
     * swallows the count of the files it does not name and clipped files never cancel named
     * omissions.
     */
    public int namedFileGaps() {
      return omittedFileNames.size()
          + clippedFileNames.size()
          + patchlessFileNames.size()
          + spendCeilingSkippedFileNames.size()
          + responseCutFileNames.size()
          + callFailedFileNames.size();
    }
  }

  /** How many findings the PR summary lists under "Key Findings". */
  public static final int KEY_FINDINGS_COUNT = 5;

  public boolean hasIssues() {
    return !findings.isEmpty();
  }

  /** GitHub check-run conclusion under the effective threshold and blocking mode. */
  public String checkRunConclusion() {
    var settings = checkRunSettings();
    return settings.checkFailOn().failsCheck(this, settings.blockingStrictness())
        ? "failure"
        : reviewState().checkRunConclusion();
  }

  /**
   * The highest-risk findings the first-review summary comment lists under "Key Findings" (top
   * {@value #KEY_FINDINGS_COUNT} by risk among findings that post inline). Used by {@code
   * PrSummaryGenerator} to render that section. Low-confidence medium/low findings are listed under
   * "Things to double-check" instead ({@link #doubleCheckFindings()}).
   */
  public List<Finding> keyFindings() {
    return keyFindings(f -> false);
  }

  /**
   * {@link #keyFindings()}, ranked over every finding together by severity first. At equal severity
   * a deterministic scan finding comes first (#964: five model HIGHs pushed the scan's HIGH secret
   * out of the list on zig #190 and rust #195, though a pattern match is the most certain finding
   * there is), then a {@code preferred} one, then the more confident. The summary passes the
   * findings open since an earlier review as {@code preferred}: the cap then never cuts one of them
   * for a finding of lower severity, and at equal severity it keeps the one no fresh inline comment
   * on this round already points at (#934). What the cap leaves out is counted by {@link
   * #keyFindingsLeftOut()}.
   */
  public List<Finding> keyFindings(Predicate<Finding> preferred) {
    return findings.stream()
        .filter(Finding::postsInline)
        .sorted(
            Comparator.comparing(Finding::risk)
                .thenComparing(f -> SecurityScan.raisedByScan(f.title(), f.description()) ? 0 : 1)
                .thenComparing(f -> preferred.test(f) ? 0 : 1)
                .thenComparing(Finding::confidence))
        .limit(KEY_FINDINGS_COUNT)
        .toList();
  }

  /**
   * How many findings that post inline the Key Findings cap leaves out, so the section can say so
   * rather than read as the whole list (#964: still-open HIGHs silently dropped out of it).
   */
  public int keyFindingsLeftOut() {
    return Math.max(
        0, (int) findings.stream().filter(Finding::postsInline).count() - KEY_FINDINGS_COUNT);
  }

  /**
   * Findings withheld from inline threads because confidence is low and risk is below high — shown
   * in the PR summary's collapsed "Things to double-check" section instead.
   */
  public List<Finding> doubleCheckFindings() {
    return findings.stream().filter(f -> !f.postsInline()).toList();
  }

  /**
   * How many of the offending checks failed and how many are still pending, as the check-run
   * summary counts them: "1 required CI check(s) failed and 2 are still pending". A check that
   * failed is not pending, so the two are never given as one "pending or failing" count.
   */
  public String offendingCiChecksBrief() {
    long failed = offendingCiChecks.stream().filter(CiCheck::isFailing).count();
    long pending = offendingCiChecks.size() - failed;
    String label = requiredContextsKnown ? " required CI check(s)" : " CI check(s)";
    if (pending == 0) {
      return failed + label + " failed";
    }
    if (failed == 0) {
      return pending + label + " are still pending";
    }
    return failed + label + " failed and " + pending + " are still pending";
  }

  /** How many checks that have not passed a surface names before the rest are counted. */
  static final int MAX_CI_CHECKS_NAMED = 20;

  /** Characters of a check's name a surface repeats; the pull request's workflow writes names. */
  static final int MAX_CI_CHECK_NAME_CHARS = 120;

  /**
   * The checks that have not passed as a surface names them: the first {@link
   * #MAX_CI_CHECKS_NAMED}, each name on one line and clipped, so that what is posted stays bounded
   * whatever the commit's checks are called. {@link #ciChecksNotNamed()} counts the rest.
   */
  public List<CiCheck> namedCiChecks() {
    return offendingCiChecks.stream()
        .limit(MAX_CI_CHECKS_NAMED)
        .map(
            check ->
                new CiCheck(
                    CiFailureContextResolver.clip(
                        MarkdownSafe.oneLine(check.name()), MAX_CI_CHECK_NAME_CHARS),
                    check.type(),
                    check.status(),
                    check.conclusion()))
        .toList();
  }

  /** How many checks {@link #namedCiChecks()} leaves out. */
  public int ciChecksNotNamed() {
    return Math.max(0, offendingCiChecks.size() - MAX_CI_CHECKS_NAMED);
  }

  /** True when CI holds approval back: a required check is offending, or CI could not be read. */
  public boolean ciHoldsApproval() {
    // Reflects the verdict after mode-aware gating: APPROVE means CI did not hold (strict), or the
    // operator chose warn/off. Callers that only need "are there CI issues to surface" should check
    // offendingCiChecks / ciUnreadable instead.
    return reviewState() != ReviewState.APPROVE && (!offendingCiChecks.isEmpty() || ciUnreadable);
  }

  /**
   * True when the CI gate was the only thing between this verdict and APPROVE (#825): no finding,
   * no unresolved previous finding, the whole diff reviewed, and a fail-closed hold on pending,
   * failing or unreadable CI. Such a verdict is held rather than final — once CI reports green on
   * the same head, the APPROVE it already earned can be posted without another review.
   */
  public boolean heldOnCiOnly() {
    return reviewState() == ReviewState.COMMENT
        && ciHoldsApproval()
        && !hasIssues()
        && unresolvedPreviousCount() == 0
        && !truncated()
        && !priorRoundsUnreadable()
        && !onlyWithheldFiles();
  }

  /**
   * True when a diff not reviewed in full was the only thing between this verdict and APPROVE
   * (#1813): no finding, nothing open, no check to name and every earlier round readable. The round
   * then states the hold with {@link #partialReviewHold()}.
   */
  public boolean heldOnCoverageOnly() {
    return reviewState() == ReviewState.COMMENT
        && truncated()
        && !ciHoldsApproval()
        && !hasIssues()
        && unresolvedPreviousCount() == 0
        && !priorRoundsUnreadable()
        && !onlyWithheldFiles();
  }

  /**
   * The sentence that says approval is held because the review is partial. The check run and the
   * review body of a round {@linkplain #heldOnCoverageOnly() held for that alone} both carry it.
   */
  String partialReviewHold() {
    return "No new issues found, but the diff was too large to review in full ("
        + coverageGapBrief()
        + ") — this is a partial review, so approval is held.";
  }

  /** True when the line budget dropped whole files, so this review covers only part of the diff. */
  public boolean truncated() {
    return omittedFiles > 0;
  }

  /**
   * True when a prior finding was superseded this round — its targeted code left the diff (e.g. a
   * force-push removed it), so the finding was auto-closed instead of holding APPROVE. Triggers a
   * summary re-post on follow-up reviews, since the earlier summary may describe removed code.
   */
  public boolean hasSupersededPrevious() {
    return previousStatuses.stream()
        .anyMatch(s -> !s.fromEarlierRound() && STATUS_SUPERSEDED.equalsIgnoreCase(s.status()));
  }

  /**
   * How many previous findings this round gives {@code status} (#1319): the number of statuses, the
   * effective previous round's and the backstop's, each of which is about one open finding. This is
   * the one count the summary's status table, the delta section, the review body and the check run
   * read, so their numbers cannot drift (#1199, #934), and it is never less than the findings that
   * left the open set: a close of an older finding used to go uncounted when the round's own status
   * closed a finding that read like it, so two findings could leave with one counted.
   */
  public long previousCount(String status) {
    return previousStatuses.stream().filter(s -> status.equalsIgnoreCase(s.status())).count();
  }

  /** How many previous findings the model (or the backstop) still reports as unresolved. */
  public long unresolvedPreviousCount() {
    return previousCount("unresolved");
  }

  /**
   * How many previous findings this round closed as fixed: the {@code resolved} statuses, the
   * effective previous round's and the earlier rounds' ({@link #earlierRoundCloses}), each defect
   * once ({@link #previousCount}). {@code justified} is a maintainer's decline, not a fix, and
   * {@code superseded} is an auto-close because the targeted code left the diff; each has its own
   * count ({@link #supersededPreviousCount}), so resolved, still open, justified and superseded add
   * up to the findings carried in (#1318).
   *
   * <p>The round records an earlier round's close with its response, so a later round no longer
   * carries the finding and does not count it again (#470). {@link #hasSupersededPrevious} still
   * leaves earlier rounds out: the summary is edited in place, and a re-post for an older round's
   * close is the noise #470 removed.
   */
  public long resolvedPreviousCount() {
    return previousCount("resolved");
  }

  /**
   * How many previous findings this round closed as justified (#1410): the {@code justified}
   * statuses of the effective previous round's findings, and the {@link #newlyDeclined} ones of the
   * rounds before it, each about one open finding. A decline an earlier round recorded already is
   * left out: the approval backstop works it out again every round, so counting it would repeat one
   * decline on every push. Every surface that shows a justified count reads this one, so resolved,
   * superseded, justified and still open add up to the findings carried in.
   */
  public long justifiedPreviousCount() {
    return previousStatuses.stream()
            .filter(
                s ->
                    s.id() >= 1
                        && !s.fromEarlierRound()
                        && ClosedFindingNames.JUSTIFIED.equalsIgnoreCase(s.status()))
            .count()
        + newlyDeclined().size();
  }

  /**
   * The statuses of the findings raised before the effective previous round that a maintainer
   * declined since the last review (#1410), as opposed to the standing declines of earlier ones.
   */
  List<PreviousFindingStatus> newlyDeclined() {
    return previousStatuses.stream()
        .filter(s -> s.fromEarlierRound() && s.earlierRound().declinedNow())
        .toList();
  }

  /**
   * How many previous findings this round superseded, the effective previous round's and the
   * earlier rounds', each defect once (#1318).
   */
  public long supersededPreviousCount() {
    return previousCount(STATUS_SUPERSEDED);
  }

  /**
   * The earlier rounds' findings this round closed (#1066): each {@code resolved} (a maintainer's
   * clear, its suggested fix landed, the model reported it resolved when its file or a file it
   * names changed, the change is not known, or the PR description dropped what it quotes, #1701, or
   * it reports a secret on lines that assign only an interpolation or a placeholder, #1631) or
   * {@code superseded} (its code left the diff) status the backstop gave a finding raised before
   * the effective previous round, one per finding, in status order. They are named under the
   * round's closures.
   */
  public List<ReviewResponse.Finding> earlierRoundCloses() {
    return previousStatuses.stream()
        .filter(PreviousFindingStatus::closesEarlierRound)
        .map(s -> s.earlierRound().finding())
        .toList();
  }

  /** The {@link #earlierRoundCloses} the backstop gave {@code status}. */
  public List<ReviewResponse.Finding> earlierRoundCloses(String status) {
    return earlierRoundClosingStatuses(status).stream()
        .map(s -> s.earlierRound().finding())
        .toList();
  }

  /** The statuses behind {@link #earlierRoundCloses(String)}, each with its note. */
  List<PreviousFindingStatus> earlierRoundClosingStatuses(String status) {
    return previousStatuses.stream()
        .filter(PreviousFindingStatus::closesEarlierRound)
        .filter(s -> status.equalsIgnoreCase(s.status()))
        .toList();
  }

  /**
   * The findings {@link #earlierRoundCloses} names: what the round persists ({@code
   * ReviewResponse.closedEarlierRound}) so that no later round carries a closed finding and closes
   * or names it again (#1066).
   */
  public List<ReviewResponse.Finding> earlierRoundClosedMembers() {
    return earlierRoundCloses();
  }

  /**
   * {@code response} as the round stores it (#1409): its {@code previous_findings_status} is the
   * round's final status for each of the effective previous round's findings, after the supersede,
   * decline re-check, maintainer clear and replacement passes, not the model's answer, and its
   * {@code closed_earlier_round} is {@link #earlierRoundClosedMembers}. Every later round replays
   * these statuses, so a finding the code closed here stays closed and is not closed, named or
   * counted again; one the code reopened stays open. It also records whether this round was held
   * for an unreadable earlier round ({@link #priorRoundsUnreadable}), which is what ends that hold.
   * The backstop's own statuses are left out, since their ids are relative to the rounds that
   * raised the findings, except the closes among them: beside {@code closed_earlier_round}, each is
   * kept under {@link FollowUpAnalyzer#EARLIER_ROUND_ID}, which names no finding of any round, with
   * the finding's key and the note that says what closed it (#1897). A status keeps the key the
   * model echoed under the same id.
   */
  public ReviewResponse recordedResponse(ReviewResponse response) {
    var echoedKeys =
        response.previousFindingsStatus().stream()
            .filter(status -> status.key() != null)
            .collect(
                Collectors.toMap(
                    ReviewResponse.PreviousFindingStatus::id,
                    ReviewResponse.PreviousFindingStatus::key,
                    (first, ignored) -> first));
    var finalStatuses =
        Stream.concat(
                previousStatuses.stream()
                    .filter(status -> !status.fromEarlierRound())
                    .map(
                        status ->
                            new ReviewResponse.PreviousFindingStatus(
                                status.id(),
                                status.status(),
                                status.note(),
                                echoedKeys.get(status.id()))),
                previousStatuses.stream()
                    .filter(PreviousFindingStatus::closesEarlierRound)
                    .map(
                        status ->
                            new ReviewResponse.PreviousFindingStatus(
                                FollowUpAnalyzer.EARLIER_ROUND_ID,
                                status.status(),
                                status.note(),
                                FindingLedger.Subject.of(status.earlierRound().finding()).key())))
            .toList();
    return response.asRecorded(finalStatuses, earlierRoundClosedMembers(), priorRoundsUnreadable());
  }

  /**
   * The "previous findings are still open" status line. A finding with no review thread is cleared
   * from the pull request conversation (#548); the comment for that is given once per body by
   * {@link OpenFindingNames#clearingInstruction}, under the login the deployment answers to, with
   * the list of what is open, so this sentence no longer spells it out.
   */
  public static String unresolvedPreviousMessage(long unresolved) {
    return UNRESOLVED_PREVIOUS_PREFIX + unresolved + UNRESOLVED_PREVIOUS_SUFFIX;
  }

  private static final String UNRESOLVED_PREVIOUS_PREFIX = "No new issues in this revision, but ";

  private static final String UNRESOLVED_PREVIOUS_SUFFIX =
      " previous finding(s) remain unresolved — fix them, or reply on their review thread with why"
          + " they are deferred.";

  /**
   * The wording up to v0.9.3 and the builds after it, which spelt the clearing comment out under
   * the bot's default login. Kept verbatim for the same reason as {@link
   * #UNRESOLVED_PREVIOUS_SUFFIX_LEGACY}.
   */
  private static final String UNRESOLVED_PREVIOUS_SUFFIX_DEFAULT_LOGIN =
      " previous finding(s) remain unresolved — fix them, or reply on their review thread with why"
          + " they are deferred. A finding listed only under \"Things to double-check\" has no"
          + " thread: clear it by commenting `@thrillhousebot resolved <path>:<line> — <the"
          + " finding's title>` on this PR, with the path and line the summary prints for it.";

  /**
   * The wording every release from #548 until #918 emitted: the same sentence with a Java-shaped
   * example locator, which read as a real file on every pull request in another language. Kept
   * verbatim for the same reason as {@link #UNRESOLVED_PREVIOUS_SUFFIX_LEGACY}.
   */
  private static final String UNRESOLVED_PREVIOUS_SUFFIX_EXAMPLE_PATH =
      " previous finding(s) remain unresolved — fix them, or reply on their review thread with why"
          + " they are deferred. A finding listed only under \"Things to double-check\" has no"
          + " thread: clear it by commenting `@thrillhousebot resolved path/to/File.java:42 —"
          + " <the finding's title>` on this PR.";

  /**
   * The same sentence as the previous release emitted it, before #548 appended the threadless-clear
   * instructions. Review bodies are read back from the pull request, so this recognizer outlives
   * the producer that wrote them: on every round after an upgrade the stored bodies still end this
   * way, and a recognizer pinned to the current wording alone hands the bot its own status sentence
   * back as an issue "flagged in the previous review" — #455's exact failure mode — until a fresh
   * round overwrites it. Kept as a second verbatim suffix rather than a loosened prefix match, so
   * it accepts exactly one more producer and nothing else.
   */
  private static final String UNRESOLVED_PREVIOUS_SUFFIX_LEGACY =
      " previous finding(s) remain unresolved — fix them, or reply on their review thread (where"
          + " one exists) with why they are deferred.";

  /**
   * Whether {@code text} is {@link #unresolvedPreviousMessage(long)} for some count — the bot's own
   * sentence about previous findings, which carries no finding of its own. Recognizing it is what
   * lets the previous-findings context reject a review body the bot wrote itself instead of
   * offering it to the model as an issue "flagged in the previous review" (#455).
   *
   * <p>Both ends are required, because everything this accepts is discarded: a body that only opens
   * with the same words is a human review carrying a real finding. Absent text matches nothing. The
   * tail may be the current wording or {@link #UNRESOLVED_PREVIOUS_SUFFIX_LEGACY}, since the bodies
   * this reads were written by whichever release was deployed when the round ran.
   */
  public static boolean isUnresolvedPreviousMessage(String text) {
    if (text == null) {
      return false;
    }
    var stripped = text.strip();
    return stripped.startsWith(UNRESOLVED_PREVIOUS_PREFIX)
        && (stripped.endsWith(UNRESOLVED_PREVIOUS_SUFFIX)
            || stripped.endsWith(UNRESOLVED_PREVIOUS_SUFFIX_DEFAULT_LOGIN)
            || stripped.endsWith(UNRESOLVED_PREVIOUS_SUFFIX_EXAMPLE_PATH)
            || stripped.endsWith(UNRESOLVED_PREVIOUS_SUFFIX_LEGACY));
  }

  /**
   * Lead-in of the no-new-findings review body posted when CI checks hold approval back, under
   * {@code botName}. The body puts it under {@link ReadBackMarkers#STATUS}, by which a later round
   * knows the body for the bot's own.
   */
  static String noIssuesCiPendingLeadIn(String botName) {
    return botName + " found no issues in this PR, but some checks are still pending or failed:";
  }

  /** Lead-in of the no-new-findings review body posted when the CI status could not be read. */
  static String noIssuesCiUnreadableLeadIn(String botName) {
    return botName
        + " found no issues in this PR, but the CI status could not be read, so approval is held"
        + " until it can be confirmed.";
  }

  /**
   * {@link #noIssuesCiPendingLeadIn} as bodies posted before the status marker (#1260) open, under
   * the product's name: {@code FollowUpAnalyzer.isSelfAuthoredStatusBody} still recognizes them by
   * it, so it stays word for word.
   */
  static final String NO_ISSUES_CI_PENDING_LEAD_IN =
      "ThrillhouseBot found no issues in this PR, but some checks are still pending or failed:";

  /** {@link #noIssuesCiUnreadableLeadIn} as bodies posted before the status marker open. */
  static final String NO_ISSUES_CI_UNREADABLE_LEAD_IN =
      "ThrillhouseBot found no issues in this PR, but the CI status could not be read, so approval"
          + " is held until it can be confirmed.";

  /**
   * Lead-in of the CI-hold section of a no-new-findings review body when earlier findings are still
   * open. That body opens with {@link #unresolvedPreviousMessage(long)}, so this one states only
   * the CI hold: {@link #noIssuesCiPendingLeadIn} says the PR has no issues, which is false while
   * any finding is open (#933).
   */
  static final String CI_PENDING_ALSO_LEAD_IN = "Some checks are also still pending or failed:";

  /**
   * What a review body with findings says when the CI status could not be read at all. It claims no
   * hold, since the findings decide such a verdict.
   */
  static final String CI_UNREADABLE_BESIDE_FINDINGS = "The CI status could not be read.";

  /** {@link #CI_UNREADABLE_BESIDE_FINDINGS} under a list of the checks that could be read. */
  static final String CI_REST_UNREADABLE_BESIDE_FINDINGS =
      "The CI status of the other checks could not be read.";

  /** The unreadable-CI sibling of {@link #CI_PENDING_ALSO_LEAD_IN}. */
  static final String CI_UNREADABLE_ALSO_LEAD_IN =
      "The CI status could not be read either, so approval is held until it can be confirmed.";

  /** Lead-in of {@link #ONLY_WITHHELD_NOTICE}, shared with the recognizer of the bot's bodies. */
  static final String ONLY_WITHHELD_LEAD_IN = "> ⚠️ **No file content was reviewed.**";

  /**
   * Banner of a round held from APPROVE because every file it could have read is one whose content
   * the configuration withholds from the model (#1959). Prepended to the summary and carried in the
   * review body.
   */
  static final String ONLY_WITHHELD_NOTICE =
      ONLY_WITHHELD_LEAD_IN
          + " This pull request changes only files whose content is withheld from AI review by"
          + " configuration. They were checked by the fixed rules for committed keys and"
          + " credentials, and nothing else was read, so approval is held. Review these files"
          + " before merging.\n\n";

  /** The one-sentence check-run form of {@link #ONLY_WITHHELD_NOTICE}. */
  static final String ONLY_WITHHELD_BRIEF =
      "This pull request changes only files whose content is withheld from AI review by"
          + " configuration, so approval is held.";

  /**
   * Lead-in of {@link #PRIOR_ROUNDS_UNREADABLE_NOTICE}. Shared with the recognizer of the bot's own
   * review bodies so the two cannot drift, like {@link #TRUNCATION_NOTICE_LEAD_IN}.
   */
  static final String PRIOR_ROUNDS_UNREADABLE_LEAD_IN =
      "> ⚠️ **Earlier review rounds could not be read.**";

  /**
   * Banner of a round held from APPROVE because earlier rounds are stored for the pull request and
   * one of them could not be read and has had no round held for it. Nothing such a round raised can
   * be listed, reported on or replayed, so a clean round cannot show that what it raised is closed.
   * Prepended to the summary and carried in the review body.
   */
  static final String PRIOR_ROUNDS_UNREADABLE_NOTICE =
      PRIOR_ROUNDS_UNREADABLE_LEAD_IN
          + " The stored result of an earlier review of this pull request could not be"
          + " read, so this review cannot confirm that what it raised is closed, and approval is"
          + " held for this round. Check the earlier review threads before merging.\n\n";

  /** The one-sentence check-run form of {@link #PRIOR_ROUNDS_UNREADABLE_NOTICE}. */
  static final String PRIOR_ROUNDS_UNREADABLE_BRIEF =
      "An earlier review round on this pull request could not be read — holding approval"
          + " for this round.";

  /**
   * {@link #PRIOR_ROUNDS_UNREADABLE_NOTICE} for a finding with no file (#1437): no review can check
   * it, so the hold is given on every review of this head, and it has no thread to look at.
   */
  static final String PRIOR_ROUNDS_HELD_UNTIL_PUSH_NOTICE =
      PRIOR_ROUNDS_UNREADABLE_LEAD_IN
          + " The stored result of an earlier review of this pull request could not be"
          + " read. It raised a finding that names no file, so no review can confirm that it is"
          + " closed, and approval is held until a new commit is pushed. Check what the earlier"
          + " reviews raised before merging.\n\n";

  /** The one-sentence check-run form of {@link #PRIOR_ROUNDS_HELD_UNTIL_PUSH_NOTICE}. */
  static final String PRIOR_ROUNDS_HELD_UNTIL_PUSH_BRIEF =
      "An earlier review round on this pull request could not be read, and a finding it raised"
          + " names no file — holding approval until a new commit is pushed.";

  /** Lead-in of {@link #truncationNotice(int, TruncationDetail)}'s partial-review banner. */
  static final String TRUNCATION_NOTICE_LEAD_IN = "> ⚠️ **Large PR — partial review.**";

  /**
   * Banner prepended to the summary when only the summary response was cut at the model's length
   * cap — no file-coverage gap exists, so the partial-review banner (whose framing says the
   * findings cover only part of the diff) would overstate the damage: here the findings are
   * complete and only the prose summary was salvaged or degraded. When a file-coverage gap exists
   * too, {@link #coverageGapClause(int, TruncationDetail)} folds the summary cut in as one more
   * clause instead and this banner is not used.
   */
  static final String SUMMARY_CUT_NOTICE =
      """
      > ⚠️ **Summary shortened.** The model's summary response was cut at its length cap\
       (max-output-tokens / REVIEW_CONCISE_MAX_OUTPUT_TOKENS) — the findings themselves are\
       complete.

      """;

  /**
   * The ceiling sibling of {@link #SUMMARY_CUT_NOTICE} (#518): the summary call was skipped because
   * the review's token spend ceiling was reached, with every batch already reviewed — the findings
   * are complete, so the partial-review banner would overstate the damage here too, and the knob to
   * raise is named instead. When a file-coverage gap exists as well, {@link #coverageGapClause(int,
   * TruncationDetail)} folds the skip in as one more clause and this banner is not used.
   */
  static final String SUMMARY_SKIPPED_NOTICE =
      """
      > ⚠️ **Summary skipped.** The review's token spend ceiling\
       (REVIEW_MAX_TOKENS_PER_REVIEW) was reached before the summary could be generated — the\
       findings themselves are complete.

      """;

  /**
   * The call-cap sibling of {@link #SUMMARY_SKIPPED_NOTICE} (#664): every review ends with a
   * summary call, and an allowance of one call ({@code REVIEW_MAX_AI_CALLS=1}) is spent by the
   * review call alone whenever one is made (a review whose every file exceeded the budget makes
   * none, and its summary call fits the allowance). The partial-review banner would overstate a
   * skip that affects only the prose, so the knob to raise is named instead. Unlike its siblings it
   * makes no claim that the findings are complete: the one review call may itself have been cut and
   * salvaged, which the response-cut disclosure states on its own. When a file-coverage gap exists
   * as well, {@link #coverageGapClause(int, TruncationDetail)} folds the skip in as one more clause
   * and this banner is not used.
   */
  static final String SUMMARY_CALL_CAP_NOTICE =
      """
      > ⚠️ **Summary skipped.** REVIEW_MAX_AI_CALLS=1 leaves no call for the summary after the\
       review call, so only the finding counts are shown. Raise REVIEW_MAX_AI_CALLS to 2 or more\
       for the full summary.

      """;

  /**
   * The failure sibling of {@link #SUMMARY_CUT_NOTICE} (#851): the summary call failed all its
   * retries (a response the parser refused, a timeout, a dropped connection) after the review calls
   * completed. The findings are complete, so the partial-review banner would overstate the damage;
   * no knob is named, because no setting prevents the failure. When a file-coverage gap exists as
   * well, {@link #coverageGapClause(int, TruncationDetail)} folds the failure in as one more clause
   * and this banner is not used.
   */
  static final String SUMMARY_FAILED_NOTICE =
      """
      > ⚠️ **Summary unavailable.** The summary call failed after its retries, so only the\
       finding counts are shown — the findings themselves are complete.

      """;

  /**
   * The banner of a summary-only degradation: the carried-overview banner when the overview shown
   * is the previous review's (#965), else the one naming the cut, the ceiling, the call cap or the
   * failure; {@code ""} with no degradation.
   */
  static String summaryOnlyNotice(SummaryDegradation degradation, boolean carried) {
    if (carried) {
      return overviewCarriedNotice(degradation);
    }
    return switch (degradation) {
      case RESPONSE_CUT -> SUMMARY_CUT_NOTICE;
      case SKIPPED_AT_CEILING -> SUMMARY_SKIPPED_NOTICE;
      case SKIPPED_AT_CALL_CAP -> SUMMARY_CALL_CAP_NOTICE;
      case SUMMARY_FAILED -> SUMMARY_FAILED_NOTICE;
      case NONE -> "";
    };
  }

  /**
   * The banner of a degraded summary whose overview is carried from the previous review of the same
   * commit (#965), in place of the counts-only banners above, which would say only the counts are
   * shown under an overview that is plainly there. It names the same cause and setting the
   * counts-only banner of {@code degradation} names.
   */
  static String overviewCarriedNotice(SummaryDegradation degradation) {
    var cause =
        switch (degradation) {
          case RESPONSE_CUT ->
              "The model's summary response was cut at its length cap (max-output-tokens /"
                  + " REVIEW_CONCISE_MAX_OUTPUT_TOKENS)";
          case SKIPPED_AT_CEILING ->
              "The review's token spend ceiling (REVIEW_MAX_TOKENS_PER_REVIEW) was reached before"
                  + " the summary could be generated";
          case SKIPPED_AT_CALL_CAP ->
              "REVIEW_MAX_AI_CALLS=1 leaves no call for the summary after the review call";
          case SUMMARY_FAILED -> "The summary call failed after its retries";
          case NONE -> "The summary was not regenerated";
        };
    return """
        > ⚠️ **Summary carried over.** {cause}, so the overview below is carried from the previous \
        review of this same commit and only the finding counts are new.

        """
        .replace("{cause}", cause);
  }

  /**
   * The line added under the partial-review banner when the degraded summary's overview is carried
   * from the previous review of the same commit (#965): that banner names the summary degradation
   * as one of its clauses, and this says what the overview below it is.
   */
  static final String OVERVIEW_CARRIED_LINE =
      """
      > The overview below is carried from the previous review of this same commit; only the \
      finding counts are new.

      """;

  /**
   * True when at least one outstanding finding was severe enough to block but its confidence, not
   * its risk, is why this review is not requesting changes.
   */
  public boolean confidenceHeldTheVerdict() {
    return blockingWithheldByConfidence > 0;
  }

  /**
   * Lead-in of {@link #confidenceHoldNotice(int)}. Shared with the surfaces that render or
   * recognize the banner so the two cannot drift, exactly like {@link #TRUNCATION_NOTICE_LEAD_IN}.
   */
  static final String CONFIDENCE_HOLD_LEAD_IN = "> ⚠️ **Severity did not decide this verdict.**";

  /**
   * The shared "N finding(s) … hedged" clause behind both confidence-hold surfaces, so the summary
   * banner and the check-run summary never drift on the count or on what the hedge means.
   */
  private static String confidenceHoldClause(int withheld) {
    return String.format(
        "%d finding(s) were severe enough to block on their own, but the review hedged its"
            + " confidence in them",
        withheld);
  }

  /**
   * Banner prepended to the summary when confidence, not severity, is why the review did not
   * request changes (#645).
   *
   * <p>Under the default {@code balanced} mode a critical/high finding blocks only when the review
   * is highly confident in it, and the review prompt mandates a hedge whenever a mitigation is not
   * visible in the diff — so the very class the severity floor exists to protect (an injection sink
   * with no visible sanitizer) is hedged by construction and quietly loses the floor's consequence.
   * Round 6 of the dogfood corpus measured that on a stored-XSS sink and a verified build-breaking
   * defect, both non-blocking, with nothing in the review saying why.
   *
   * <p>The gate itself is deliberately left alone: an operator who wants severity alone to decide
   * already has {@code REVIEW_BLOCKING_STRICTNESS=strict}, and widening the default would collapse
   * {@code balanced} into it, leaving no mode that means "only demonstrated findings block". What
   * was wrong was that the choice was invisible, so this states it and names the knob.
   */
  static String confidenceHoldNotice(int withheld) {
    return String.format(
        CONFIDENCE_HOLD_LEAD_IN
            + " %s, so this review comments instead of requesting changes. A hedge means the"
            + " finding could not be confirmed from the diff alone — not that it was disproven —"
            + " so read those findings before merging. Set `REVIEW_BLOCKING_STRICTNESS=strict` to"
            + " let severity alone decide.%n%n",
        confidenceHoldClause(withheld));
  }

  /** The one-sentence check-run form of {@link #confidenceHoldNotice(int)}. */
  static String confidenceHoldBrief(int withheld) {
    return "Not blocking: " + confidenceHoldClause(withheld) + ".";
  }

  /**
   * The shared "N file(s) were omitted …" clause, so the review banner and the on-demand-command
   * disclosure never drift on the omitted count and the reason — only the surrounding framing
   * differs between the two surfaces.
   */
  private static String omittedFilesClause(int omittedFiles) {
    return String.format(
        "%d file(s) were omitted because the diff exceeded the size budget", omittedFiles);
  }

  /**
   * Banner prepended to the summary when the diff was truncated, so a reader knows the review is
   * partial — the verdict is also held back from APPROVE in that case.
   */
  public static String truncationNotice(int omittedFiles) {
    return truncationNotice(omittedFiles, TruncationDetail.EMPTY);
  }

  /**
   * Banner variant that names the uncovered files when the token-budget plan knows them — "reported
   * by name, never silently dropped" must hold on the user-facing surfaces, not only in the model's
   * prompt. Falls back to the numeric clause when only a count is known.
   */
  public static String truncationNotice(int omittedFiles, TruncationDetail detail) {
    return String.format(
        TRUNCATION_NOTICE_LEAD_IN
            + " %s; the findings and verdict below cover only the reviewed portion.%n%n",
        coverageGapClause(omittedFiles, detail));
  }

  /** The truncation banner for this result, carrying the uncovered-file names when known. */
  public String truncationNotice() {
    return truncationNotice(omittedFiles, truncation);
  }

  /**
   * "N file(s) omitted entirely (a.java, …) and M file(s) only partially analyzed (b.java, …)" — or
   * the legacy numeric clause when no names are known. Shared by the review banner and the
   * check-run summary so the two surfaces never drift.
   */
  static String coverageGapClause(int omittedFiles, TruncationDetail detail) {
    if (detail == null || detail.isEmpty()) {
      return omittedFilesClause(omittedFiles);
    }
    var parts = new ArrayList<String>(2);
    if (!detail.omittedFileNames().isEmpty()) {
      parts.add(
          String.format(
              "%d file(s) were omitted entirely (%s)",
              detail.omittedFileNames().size(), nameList(detail.omittedFileNames())));
    }
    if (!detail.clippedFileNames().isEmpty()) {
      parts.add(
          String.format(
              "%d file(s) were only partially analyzed (%s)",
              detail.clippedFileNames().size(), nameList(detail.clippedFileNames())));
    }
    // The spend-ceiling class carries its own reason: these files fit the diff budget fine — the
    // review ran out of tokens to pay for their calls — so the budget wording would misdirect the
    // operator, and the knob to raise is named instead (#499).
    var clauses = new ArrayList<String>(2);
    if (!parts.isEmpty()) {
      clauses.add(String.join(" and ", parts) + " because the diff exceeded the review budget");
    }
    // Patchless files carry their own reason (#628): GitHub returned no patch text for them —
    // binary content, or a text diff too large to display — so there was never anything to
    // review, and the budget wording would point the operator at a knob that changes nothing.
    if (!detail.patchlessFileNames().isEmpty()) {
      clauses.add(
          String.format(
              "%d file(s) could not be reviewed because GitHub provided no diff content for them"
                  + " — binary files, or text diffs too large to display (%s)",
              detail.patchlessFileNames().size(), nameList(detail.patchlessFileNames())));
    }
    if (!detail.spendCeilingSkippedFileNames().isEmpty()) {
      clauses.add(
          String.format(
              "%d file(s) were not reviewed because the review's token spend ceiling"
                  + " (REVIEW_MAX_TOKENS_PER_REVIEW) was reached (%s)",
              detail.spendCeilingSkippedFileNames().size(),
              nameList(detail.spendCeilingSkippedFileNames())));
    }
    // Runtime call failure carries its own reason too (#655): these files fit the diff budget and
    // were sent — the review call for them failed all its retries — so the budget wording would
    // misdirect the operator toward a knob that cannot help, and the summary overview already
    // says the call did not complete; the two surfaces must agree.
    callFailedByCause(detail)
        .forEach(
            (cause, names) ->
                clauses.add(
                    String.format(
                        "%d file(s) were not reviewed because the review call for them did not"
                            + " complete%s (%s)",
                        names.size(), cause.isEmpty() ? "" : ": " + cause, nameList(names))));
    // The response-cut class is partial in a third way: the files were sent and reviewed, but the
    // model's answer was cut at its length cap — the findings produced before the cut were kept,
    // so "not reviewed" would understate the coverage and silence the honest caveat.
    if (!detail.responseCutFileNames().isEmpty()) {
      clauses.add(
          String.format(
              "%d file(s) were only partially reviewed because the model's response was cut at"
                  + " its length cap (max-output-tokens) — findings up to the cut were kept (%s)",
              detail.responseCutFileNames().size(), nameList(detail.responseCutFileNames())));
    }
    // A detail carrying only a summary degradation still owes the reader the legacy omitted-file
    // count (#659): nothing below the fallback reads the int, so the count vanished whenever the
    // summary also degraded — the coverage disclosure this class exists to guarantee. The same
    // holds for the files a partial detail does not name (#785): the legacy lane names its
    // patchless files and knows its line-cap omissions only as a count, so the remainder past the
    // named classes keeps the numeric clause instead of disappearing behind the named one.
    var unnamed = omittedFiles - detail.namedFileGaps();
    if (unnamed > 0) {
      clauses.add(omittedFilesClause(unnamed));
    }
    // A summary degradation affects prose, not findings: the findings are complete, but the
    // summary call either had its response cut at the length cap and was salvaged (or replaced by
    // the counts-only fallback), was skipped outright at the token spend ceiling (#518), or failed
    // all its retries (#851) — three flavors of the same degradation, disclosed with the same
    // shape so no lane stays log-only.
    switch (detail.summaryDegradation()) {
      case RESPONSE_CUT ->
          clauses.add(
              "the summary was shortened because the model's response was cut at its length cap"
                  + " (max-output-tokens / REVIEW_CONCISE_MAX_OUTPUT_TOKENS) — the findings"
                  + " themselves are complete");
      case SKIPPED_AT_CEILING ->
          clauses.add(
              "the summary was skipped because the review's token spend ceiling"
                  + " (REVIEW_MAX_TOKENS_PER_REVIEW) was reached — the findings themselves are"
                  + " complete");
      case SKIPPED_AT_CALL_CAP ->
          clauses.add(
              // No completeness claim: this lane's one review call may itself have been cut and
              // salvaged, and the response-cut clause beside this one says so.
              "the summary was skipped because REVIEW_MAX_AI_CALLS=1 leaves no call for it after"
                  + " the review call");
      case SUMMARY_FAILED ->
          clauses.add(
              "the summary was not generated because the summary call failed after its retries —"
                  + " the findings themselves are complete");
      case NONE -> {
        // Nothing to disclose.
      }
    }
    // Verification coverage affects trust, not coverage (#623): the findings post either way —
    // the verifier fails open by design — but a finding set no second stage screened must not
    // read exactly like a verified one, so the gap is stated here alongside the other
    // degradations instead of staying log-only.
    if (detail.verification().disclosed()) {
      clauses.add(verificationClause(detail.verification()));
    }
    return String.join(", and ", clauses);
  }

  /**
   * The shared "verification covered X of Y finding(s)" clause behind every verification-coverage
   * surface (#623), so the review banner, the check-run summary and the delta comment never drift
   * on the counts or on what an unverified finding means. Only rendered for a {@linkplain
   * VerificationCoverage#disclosed() disclosed} coverage. Neither branch states a cause beyond what
   * is true for every path that reaches it: NONE covers an empty body, a spend-ceiling skip where
   * the call was never made, a cut before the first verdict closed and a generic failure — "no
   * verdicts were returned" is the whole truth they share — while PARTIAL covers a cut response and
   * a complete response that simply omitted a verdict, where only the counts hold. The logs carry
   * the specific reason. The per-finding half — the cap and the note each unverified finding
   * carries — is {@code FindingVerificationService.markUnscreened} (#885); this clause states the
   * same outcome for the set, so the banner and the findings cannot tell the reader different
   * things.
   */
  private static String verificationClause(VerificationCoverage verification) {
    if (verification.outcome() == VerificationCoverage.Outcome.PARTIAL) {
      return String.format(
          "the second-pass finding verification only covered %d of the %d finding(s) — the"
              + " remaining %d post unverified, each marked as such with its confidence capped"
              + " at medium",
          verification.verified(), verification.candidates(), verification.unverified());
    }
    return String.format(
        "the %d finding(s) were NOT verified by the second-pass audit — no verdicts were"
            + " returned, so each posts marked as such with its confidence capped at medium",
        verification.candidates());
  }

  /**
   * Banner prepended to the summary when verification did not cover the whole finding set and no
   * file-coverage gap exists to fold the clause into (#623). Like {@link #SUMMARY_CUT_NOTICE}, it
   * does not hold the verdict: the verifier fails open by design, so the disclosure changes what
   * the review says, never what it decides.
   */
  static String verificationNotice(VerificationCoverage verification) {
    return String.format(
        "> ⚠️ **Findings not fully verified.** %s.%n%n",
        capitalize(verificationClause(verification)));
  }

  /** The one-sentence check-run form of {@link #verificationNotice(VerificationCoverage)}. */
  public static String verificationBrief(VerificationCoverage verification) {
    if (verification.outcome() == VerificationCoverage.Outcome.PARTIAL) {
      return String.format(
          "Verification covered %d of %d finding(s); the rest posted unverified.",
          verification.verified(), verification.candidates());
    }
    return String.format(
        "The %d finding(s) were not verified (no verdicts were returned).",
        verification.candidates());
  }

  /** Sentence-cases a clause; every caller passes a non-empty format-built string. */
  private static String capitalize(String text) {
    return Character.toUpperCase(text.charAt(0)) + text.substring(1);
  }

  /** This result's coverage-gap clause, for surfaces that already hold the record. */
  public String coverageGapClause() {
    return coverageGapClause(omittedFiles, truncation);
  }

  /**
   * Compact per-class counts for the check-run summary: "2 file(s) omitted, 1 partially analyzed" —
   * a clipped file was analyzed in part, so calling it "omitted" would misstate the coverage. Falls
   * back to the plain omitted count when no names are known (legacy line cap).
   */
  public String coverageGapBrief() {
    if (truncation.isEmpty()) {
      return String.format("%d file(s) omitted", omittedFiles);
    }
    var parts = new ArrayList<String>(3);
    // Omissions the detail does not name (the legacy line cap alongside a named patchless file,
    // #785) share the plain omitted label the empty-detail fallback above uses.
    var omittedCount =
        truncation.omittedFileNames().size()
            + Math.max(0, omittedFiles - truncation.namedFileGaps());
    if (omittedCount > 0) {
      parts.add(String.format("%d file(s) omitted", omittedCount));
    }
    if (!truncation.clippedFileNames().isEmpty()) {
      parts.add(
          String.format("%d file(s) partially analyzed", truncation.clippedFileNames().size()));
    }
    if (!truncation.patchlessFileNames().isEmpty()) {
      parts.add(
          String.format(
              "%d file(s) without diff content from GitHub",
              truncation.patchlessFileNames().size()));
    }
    if (!truncation.spendCeilingSkippedFileNames().isEmpty()) {
      parts.add(
          String.format(
              "%d file(s) skipped at the token spend ceiling",
              truncation.spendCeilingSkippedFileNames().size()));
    }
    if (!truncation.responseCutFileNames().isEmpty()) {
      parts.add(
          String.format(
              "%d file(s) partially reviewed (response cut at the length cap)",
              truncation.responseCutFileNames().size()));
    }
    if (!truncation.callFailedFileNames().isEmpty()) {
      parts.add(
          String.format(
              "%d file(s) not reviewed (review call did not complete)",
              truncation.callFailedFileNames().size()));
    }
    switch (truncation.summaryDegradation()) {
      case RESPONSE_CUT -> parts.add("summary shortened (response cut at the length cap)");
      case SKIPPED_AT_CEILING -> parts.add("summary skipped (token spend ceiling reached)");
      case SKIPPED_AT_CALL_CAP -> parts.add("summary skipped (no call left under max-ai-calls)");
      case SUMMARY_FAILED ->
          parts.add("summary not generated (summary call failed after its retries)");
      case NONE -> {
        // Nothing to disclose.
      }
    }
    switch (truncation.verification().outcome()) {
      case NONE ->
          parts.add(
              String.format(
                  "%d finding(s) unverified (no verdicts returned)",
                  truncation.verification().candidates()));
      case PARTIAL ->
          parts.add(
              String.format(
                  "verification covered %d of %d finding(s)",
                  truncation.verification().verified(), truncation.verification().candidates()));
      case FULL -> {
        // Nothing to disclose.
      }
    }
    return String.join(", ", parts);
  }

  /**
   * The call-failed names grouped by why their call failed, in first-seen order; names with no
   * recorded cause are grouped under {@code ""}.
   */
  private static Map<String, List<String>> callFailedByCause(TruncationDetail detail) {
    return detail.callFailedFileNames().stream()
        .collect(
            Collectors.groupingBy(
                name -> detail.callFailureCauses().getOrDefault(name, ""),
                LinkedHashMap::new,
                Collectors.toList()));
  }

  /** Whether the clause for {@code detail} rolls any of its names up as a count. */
  static boolean elidesNames(TruncationDetail detail) {
    return Stream.concat(
            Stream.of(
                detail.omittedFileNames(),
                detail.clippedFileNames(),
                detail.patchlessFileNames(),
                detail.spendCeilingSkippedFileNames(),
                detail.responseCutFileNames()),
            callFailedByCause(detail).values().stream())
        .anyMatch(names -> names.size() > NAMED_FILES_LIMIT);
  }

  /** How many names the rendered copy lists per class before rolling the rest up as a count. */
  private static final int NAMED_FILES_LIMIT = 10;

  /**
   * The first {@value #NAMED_FILES_LIMIT} of {@code names}, each through {@link
   * MarkdownSafe#codeSpan} since a file's name is the pull request author's text, and a count of
   * the rest.
   */
  private static String nameList(List<String> names) {
    var listed =
        names.stream()
            .limit(NAMED_FILES_LIMIT)
            .map(MarkdownSafe::codeSpan)
            .collect(Collectors.joining(", "));
    return names.size() <= NAMED_FILES_LIMIT
        ? listed
        : listed + ", +" + (names.size() - NAMED_FILES_LIMIT) + " more";
  }

  /**
   * Partial-coverage disclosure appended to an on-demand command's comment ({@code /describe},
   * {@code /changelog}, {@code /add-docs}, {@code /generate-tests}) when the diff was truncated, or
   * an empty string when nothing was omitted. Shares the omitted-file clause with {@link
   * #truncationNotice(int)} but drops that banner's review-specific "findings and verdict" framing
   * — a suggested description, changelog entry, doc suggestion, or proposed test has neither — and
   * reads correctly appended below the content.
   */
  public static String truncationDisclosure(int omittedFiles) {
    return truncationDisclosure(omittedFiles, TruncationDetail.EMPTY);
  }

  /**
   * Disclosure variant that names the uncovered files when a token-budget plan knows them, and
   * separates files dropped entirely from files only partially analyzed. Mirrors {@link
   * #truncationNotice(int, TruncationDetail)} so an on-demand command that batches under the token
   * budget upholds the same "reported by name, never silently dropped" contract as the review
   * banner; falls back to the numeric clause when only a count is known.
   *
   * <p>A detail carrying only a summary degradation (no file names) is treated as empty here: this
   * disclosure's framing — "Large PR — partial coverage … covers only part of the diff" — is about
   * per-file gaps, and with the findings complete it would be self-contradictory (#516). The
   * summary-aware surfaces (review banner, check-run suffix) disclose the flag instead.
   */
  public static String truncationDisclosure(int omittedFiles, TruncationDetail detail) {
    if (omittedFiles <= 0 && (detail == null || !detail.hasFileGaps())) {
      return "";
    }
    return "\n\n> ⚠️ **Large PR — partial coverage.** "
        + coverageGapClause(omittedFiles, detail)
        + ", so this covers only part of the diff.";
  }

  public int totalFindings() {
    return findings.size();
  }

  /** Stable degradation reasons derived from {@link #truncation()} in canonical order (#1372). */
  public List<DegradationReason> degradedReasons() {
    return DegradationReason.of(truncation);
  }

  /** Whether this completed review suffered any disclosed degradation (#1372). */
  public boolean isDegraded() {
    return !degradedReasons().isEmpty();
  }

  /**
   * Stable terminal outcome for this completed result: {@link
   * ReviewTerminalOutcome#COMPLETED_DEGRADED} when {@link #isDegraded()}, otherwise {@link
   * ReviewTerminalOutcome#COMPLETED}.
   */
  public ReviewTerminalOutcome terminalOutcome() {
    return isDegraded()
        ? ReviewTerminalOutcome.COMPLETED_DEGRADED
        : ReviewTerminalOutcome.COMPLETED;
  }

  /**
   * One previous finding's status this round.
   *
   * @param earlierRound set on every status the approval backstop gave: its {@code id} is relative
   *     to the round that raised the finding (or {@link FollowUpAnalyzer#EARLIER_ROUND_ID}), which
   *     is usually older than the effective previous round, so consumers read the finding from here
   *     rather than map the id (#959); {@code null} on the model's statuses and the passes that
   *     rewrite them, whose ids name the effective previous round's findings
   */
  @RegisterForReflection
  public record PreviousFindingStatus(
      int id,
      String status, // resolved, unresolved, justified, superseded
      String note,
      EarlierRound earlierRound) {

    public PreviousFindingStatus(int id, String status, String note) {
      this(id, status, note, null);
    }

    /** Whether the approval backstop gave this status (#957, #959). */
    public boolean fromEarlierRound() {
      return earlierRound != null;
    }

    /**
     * Whether this status closes an earlier round's finding (#1066): the backstop's {@code
     * resolved} or {@code superseded}, as opposed to a hold or a standing decline.
     */
    public boolean closesEarlierRound() {
      return fromEarlierRound()
          && ("resolved".equalsIgnoreCase(status) || STATUS_SUPERSEDED.equalsIgnoreCase(status));
    }

    /**
     * This status, marked as a decline this round is the first to record when it is the backstop's
     * {@code justified} on a finding whose key is one of {@code openBefore} (#1410).
     */
    PreviousFindingStatus declinedSince(Set<String> openBefore) {
      if (!fromEarlierRound()
          || !ClosedFindingNames.JUSTIFIED.equalsIgnoreCase(status)
          || !openBefore.contains(FindingLedger.Subject.of(earlierRound.finding()).key())) {
        return this;
      }
      return new PreviousFindingStatus(
          id,
          status,
          note,
          new EarlierRound(earlierRound.finding(), earlierRound.threadRootId(), true));
    }

    /** The same status under another note. */
    public PreviousFindingStatus withNote(String newNote) {
      return new PreviousFindingStatus(id, status, newNote, earlierRound);
    }
  }

  /**
   * What identifies an earlier round's finding where its id cannot: the finding itself and, when a
   * maintainer's decline on its own review thread settled it, that thread's root comment, located
   * by the finding's {@code finding=N} marker and its own content, never by the id alone (#958).
   *
   * @param threadRootId the root comment of the finding's own thread, located by marker and
   *     content: the thread a standing decline was written on, or the thread of a finding the round
   *     closed (cleared or superseded, #1066); {@code null} when there is no such thread
   * @param declinedNow whether this round is the first to record a maintainer's decline of the
   *     finding, which was open until then (#1410)
   */
  @RegisterForReflection
  public record EarlierRound(
      ReviewResponse.Finding finding, Long threadRootId, boolean declinedNow) {

    public EarlierRound(ReviewResponse.Finding finding, Long threadRootId) {
      this(finding, threadRootId, false);
    }
  }

  @RegisterForReflection
  public record CiCheck(String name, String type, String status, String conclusion) {
    public boolean isPending() {
      return "pending".equalsIgnoreCase(status);
    }

    public boolean isFailing() {
      return "failing".equalsIgnoreCase(status);
    }

    /** What the check did, as it follows the check's name: "failed" or "is pending". */
    public String outcome() {
      return isFailing() ? "failed" : "is pending";
    }

    /**
     * The name as a comment posts it. A workflow names its jobs and a status its context, so the
     * name is text a pull request can choose: it is written as {@link MarkdownSafe#codeSpan} writes
     * a name, where nothing is a link, an image, a mention or a reference. A check without a name
     * reads {@code (unnamed)}.
     */
    public String postedName() {
      return MarkdownSafe.codeSpan(name);
    }
  }
}
