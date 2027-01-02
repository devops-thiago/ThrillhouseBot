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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import dev.thiagogonzaga.thrillhousebot.review.DiffLineNumbers;
import dev.thiagogonzaga.thrillhousebot.review.IssueTrackerProvider;
import io.quarkus.qute.TemplateData;

/**
 * The prompt sections sent to the model for one review, pre-escaped for templating. The
 * instructions section arrives pre-rendered with its header and source attribution.
 *
 * <p>{@code repoInstructions} is the review call's trailing guidance; {@code summaryInstructions}
 * is the summary call's (#664) — the label and diagram requests, which gate summary fields the
 * review call no longer writes, plus the repository's own instructions. The two are assembled
 * together so each call carries only the guidance its response acts on.
 *
 * <p>{@code reviewSystemPrompt} is the system prompt the review call sends (#665): {@link
 * PrReviewPrompts#SYSTEM} with dimension routing off, otherwise the routed prompt for the call's
 * files. The assembler sets the whole pull request's, which is the largest any batch of it can get
 * and what the budget planner sizes the shared overhead from; the pipeline swaps in each batch's
 * own. {@code null} reads as {@link PrReviewPrompts#SYSTEM}.
 *
 * <p>{@code linkedIssues} is the unfenced linked-issue section (#58) both calls already carry
 * inside their guidance, kept apart as well so the summary's {@code Linked issue #N} entries can be
 * checked against the issues actually linked (#923). {@code null} reads as {@code ""}. {@code
 * linkedIssueSet} holds every issue the pull request links this round, one that could not be read
 * included, and whether that is all of them, so a carried gap on an unread issue is kept (#1846);
 * {@code null} reads as not known. It is read by the summary's carry alone, never by a template.
 *
 * <p>The record itself is the review call's one template variable (#993): {@link
 * PrReviewer#reviewStream} binds it as {@code inputs}, and {@link PrReviewPrompts#USER} and the
 * system message read its components as {@code {{inputs.diff}}} and so on. {@code @TemplateData}
 * has the template engine generate those accessors at build time, so the native image reads them
 * without reflection.
 */
@TemplateData
public record PromptInputs(
    String diff,
    String prContext,
    String baseComparison,
    String projectStack,
    String relatedTests,
    String previousFindings,
    String repoInstructions,
    String summaryInstructions,
    String reviewSystemPrompt,
    String linkedIssues,
    IssueTrackerProvider.LinkedSet linkedIssueSet) {

  public PromptInputs {
    reviewSystemPrompt = reviewSystemPrompt == null ? PrReviewPrompts.SYSTEM : reviewSystemPrompt;
    linkedIssues = linkedIssues == null ? "" : linkedIssues;
    linkedIssueSet =
        linkedIssueSet == null ? IssueTrackerProvider.LinkedSet.NOT_KNOWN : linkedIssueSet;
  }

  /**
   * The rules for reporting on the previous findings, or {@code ""} when there are none. Read by
   * {@link PrReviewPrompts#USER} beside the findings themselves.
   */
  public String previousFindingsRules() {
    return previousFindings == null || previousFindings.isBlank()
        ? ""
        : PrReviewPrompts.PREVIOUS_FINDINGS_RULES;
  }

  /**
   * Starts inputs with every section empty and the monolithic system prompt, every dimension
   * included: no linked-issue section, and no summary-call guidance, so no label section, diagram
   * request or repository instructions reach the summary call, and no linked issue known. There are
   * eleven components, so none is an argument here and each is set by name.
   */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * A builder holding every component of these inputs, for a copy that changes some of them. A
   * component added to the record must be added here too, or a copy carries its default.
   */
  public Builder toBuilder() {
    return new Builder()
        .diff(diff)
        .prContext(prContext)
        .baseComparison(baseComparison)
        .projectStack(projectStack)
        .relatedTests(relatedTests)
        .previousFindings(previousFindings)
        .repoInstructions(repoInstructions)
        .summaryInstructions(summaryInstructions)
        .reviewSystemPrompt(reviewSystemPrompt)
        .linkedIssues(linkedIssues)
        .linkedIssueSet(linkedIssueSet);
  }

  /** Builds {@link PromptInputs} by component name; see {@link PromptInputs#builder}. */
  public static final class Builder {
    private String diff = "";
    private String prContext = "";
    private String baseComparison = "";
    private String projectStack = "";
    private String relatedTests = "";
    private String previousFindings = "";
    private String repoInstructions = "";
    private String summaryInstructions = "";
    private String reviewSystemPrompt = PrReviewPrompts.SYSTEM;
    private String linkedIssues = "";
    private IssueTrackerProvider.LinkedSet linkedIssueSet =
        IssueTrackerProvider.LinkedSet.NOT_KNOWN;

    private Builder() {}

    public Builder diff(String diff) {
      this.diff = diff;
      return this;
    }

    public Builder prContext(String prContext) {
      this.prContext = prContext;
      return this;
    }

    public Builder baseComparison(String baseComparison) {
      this.baseComparison = baseComparison;
      return this;
    }

    public Builder projectStack(String projectStack) {
      this.projectStack = projectStack;
      return this;
    }

    public Builder relatedTests(String relatedTests) {
      this.relatedTests = relatedTests;
      return this;
    }

    public Builder previousFindings(String previousFindings) {
      this.previousFindings = previousFindings;
      return this;
    }

    public Builder repoInstructions(String repoInstructions) {
      this.repoInstructions = repoInstructions;
      return this;
    }

    public Builder summaryInstructions(String summaryInstructions) {
      this.summaryInstructions = summaryInstructions;
      return this;
    }

    /** A null prompt is read as {@link PrReviewPrompts#SYSTEM}, as the record reads it. */
    public Builder reviewSystemPrompt(String reviewSystemPrompt) {
      this.reviewSystemPrompt = reviewSystemPrompt;
      return this;
    }

    /** A null section is read as none, as the record reads it. */
    public Builder linkedIssues(String linkedIssues) {
      this.linkedIssues = linkedIssues;
      return this;
    }

    /** A null set is read as not known, as the record reads it. */
    public Builder linkedIssueSet(IssueTrackerProvider.LinkedSet linkedIssueSet) {
      this.linkedIssueSet = linkedIssueSet;
      return this;
    }

    public PromptInputs build() {
      return new PromptInputs(
          diff,
          prContext,
          baseComparison,
          projectStack,
          relatedTests,
          previousFindings,
          repoInstructions,
          summaryInstructions,
          reviewSystemPrompt,
          linkedIssues,
          linkedIssueSet);
    }
  }

  /**
   * The diff slot as the review call's template renders it: the same text with a new-side line
   * number on every added and context line (#1320), so the model reads {@code line} instead of
   * counting it. {@link #diff} stays the plain patch for the stages that parse it.
   */
  public String numberedDiff() {
    return DiffLineNumbers.annotate(diff);
  }

  /** These inputs with the summary call's guidance replaced; every other slot is kept. */
  public PromptInputs withSummaryInstructions(String replacement) {
    return toBuilder().summaryInstructions(replacement).build();
  }
}
