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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.util.List;
import java.util.Objects;

@RegisterForReflection
public record ReviewResponse(
    List<Finding> findings,
    @JsonProperty("previous_findings_status") List<PreviousFindingStatus> previousFindingsStatus,
    Summary summary,
    // The findings of rounds older than the effective previous one that this round closed (their
    // code left the diff, or a maintainer cleared them), recorded so a later round does not close
    // and name them again (#1066). Never written by the model: ReviewResponseParser drops the field
    // from every answer, the two steps that persist a response (SummaryCall.persistWithSummary and
    // PromptLabelScrubber.scrub) rebuild it through builder() without naming it, and the
    // orchestrator sets it only after the verdict. The steps before them that name it carry on
    // what the response they were handed had (StoredRoundRecordsTest lists them).
    @JsonProperty("closed_earlier_round") List<Finding> closedEarlierRound,
    // What the review calls judged of each acceptance criterion of the linked issue (#1200). On a
    // call's answer: its verdicts as the model wrote them, read by ReviewResponseParser on its
    // own, leniently, and taken by FindingPipeline as soon as the call returns; the steps that
    // rebuild the response through builder() without naming them drop them. On a stored round: the
    // verdicts that name a criterion of the one linked issue, under the issue's key and the
    // criterion as the issue listed it, set by ReviewOrchestrator (LinkedIssueRecords.ofRound)
    // and read back by later rounds.
    @JsonInclude(JsonInclude.Include.NON_EMPTY) @JsonProperty("linked_issue_criteria")
        List<CriterionVerdict> linkedIssueCriteria,
    // Whether this round found nothing, was held from approving because an earlier stored round
    // could not be read, and said so. Each unreadable round is owed one such round; this records
    // that it was given. Never written by the model: ReviewResponseParser drops the field from
    // every answer, and the orchestrator sets it only after the verdict.
    @JsonInclude(JsonInclude.Include.NON_DEFAULT) @JsonProperty("held_for_unreadable_round")
        boolean heldForUnreadableRound,
    // Findings that only their stored rows know, since the round that raised them was not stored
    // (#1437). UnrecordedFindings hands them to the follow-up as rounds of their own. Every other
    // response has none, and they are never stored, sent or read from an answer.
    @JsonIgnore List<Finding> unrecordedFindings) {
  public ReviewResponse {
    findings = List.copyOf(findings != null ? findings : List.of());
    previousFindingsStatus =
        List.copyOf(previousFindingsStatus != null ? previousFindingsStatus : List.of());
    closedEarlierRound = List.copyOf(closedEarlierRound != null ? closedEarlierRound : List.of());
    linkedIssueCriteria = List.copyOf(Summary.withoutNulls(linkedIssueCriteria));
    unrecordedFindings = List.copyOf(unrecordedFindings != null ? unrecordedFindings : List.of());
  }

  /**
   * Starts a response with nothing in it: no findings, no statuses, no summary, and none of the
   * three records of a stored round ({@code closedEarlierRound}, {@code linkedIssueCriteria},
   * {@code heldForUnreadableRound}). {@code findings} and {@code closedEarlierRound} share a type,
   * so none is an argument here and each is set by name.
   *
   * <p>This is how a step rebuilds a response: it names what it keeps, and what it does not name is
   * dropped. The lanes rely on that for the three records, which the model must never write. A step
   * that keeps one names it; a copy that keeps them all is one of the {@code with} methods below or
   * {@link #asRecorded}.
   */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * A builder holding every component of this response, for the copies below. It is private so that
   * no step outside this record can rebuild a response and carry on, without naming it, a record
   * the rebuild dropped before. A component added to the record must be added here too, or a copy
   * carries its default.
   */
  private Builder toBuilder() {
    return new Builder()
        .findings(findings)
        .previousFindingsStatus(previousFindingsStatus)
        .summary(summary)
        .closedEarlierRound(closedEarlierRound)
        .linkedIssueCriteria(linkedIssueCriteria)
        .heldForUnreadableRound(heldForUnreadableRound)
        .unrecordedFindings(unrecordedFindings);
  }

  /**
   * Builds a {@link ReviewResponse} by component name; see {@link ReviewResponse#builder}. Each
   * list is copied when it is set, as the record copies it, so a later change to the caller's list
   * does not reach the builder.
   */
  public static final class Builder {
    private List<Finding> findings = List.of();
    private List<PreviousFindingStatus> previousFindingsStatus = List.of();
    private Summary summary;
    private List<Finding> closedEarlierRound = List.of();
    private List<CriterionVerdict> linkedIssueCriteria = List.of();
    private boolean heldForUnreadableRound;
    private List<Finding> unrecordedFindings = List.of();

    private Builder() {}

    public Builder findings(List<Finding> findings) {
      this.findings = List.copyOf(findings != null ? findings : List.of());
      return this;
    }

    public Builder previousFindingsStatus(List<PreviousFindingStatus> previousFindingsStatus) {
      this.previousFindingsStatus =
          List.copyOf(previousFindingsStatus != null ? previousFindingsStatus : List.of());
      return this;
    }

    public Builder summary(Summary summary) {
      this.summary = summary;
      return this;
    }

    public Builder closedEarlierRound(List<Finding> closedEarlierRound) {
      this.closedEarlierRound =
          List.copyOf(closedEarlierRound != null ? closedEarlierRound : List.of());
      return this;
    }

    public Builder linkedIssueCriteria(List<CriterionVerdict> linkedIssueCriteria) {
      this.linkedIssueCriteria = List.copyOf(Summary.withoutNulls(linkedIssueCriteria));
      return this;
    }

    public Builder heldForUnreadableRound(boolean heldForUnreadableRound) {
      this.heldForUnreadableRound = heldForUnreadableRound;
      return this;
    }

    public Builder unrecordedFindings(List<Finding> unrecordedFindings) {
      this.unrecordedFindings = List.copyOf(unrecordedFindings);
      return this;
    }

    public ReviewResponse build() {
      return new ReviewResponse(
          findings,
          previousFindingsStatus,
          summary,
          closedEarlierRound,
          linkedIssueCriteria,
          heldForUnreadableRound,
          unrecordedFindings);
    }
  }

  /** This response recording {@code closed} as the earlier rounds' findings it closed. */
  public ReviewResponse withClosedEarlierRound(List<Finding> closed) {
    return toBuilder().closedEarlierRound(closed).build();
  }

  /**
   * This response with {@code statuses} as its {@code previous_findings_status}, {@code closed} as
   * the earlier rounds' findings it closed, and whether the round was held for an unreadable
   * earlier round: the round as stored once its verdict is final (#1409).
   */
  public ReviewResponse asRecorded(
      List<PreviousFindingStatus> statuses, List<Finding> closed, boolean heldForUnreadableRound) {
    return toBuilder()
        .previousFindingsStatus(statuses)
        .closedEarlierRound(closed)
        .heldForUnreadableRound(heldForUnreadableRound)
        .build();
  }

  /** This response with {@code replaced} as its findings; every other field is kept. */
  public ReviewResponse withFindings(List<Finding> replaced) {
    return toBuilder().findings(replaced).build();
  }

  /** This response with its summary replaced and everything else as it is. */
  public ReviewResponse withSummary(Summary replaced) {
    return toBuilder().summary(replaced).build();
  }

  /** This response carrying {@code verdicts} as its criterion verdicts. */
  public ReviewResponse withLinkedIssueCriteria(List<CriterionVerdict> verdicts) {
    return toBuilder().linkedIssueCriteria(verdicts).build();
  }

  /**
   * The review call's verdict on one acceptance criterion of the linked issue (#1200).
   *
   * @param criterion the criterion as the call copied it from the issue's list
   * @param status {@code met}, {@code unmet} or {@code unclear}, as the call wrote it
   * @param note one line on what the call looked for, written as {@code evidence}, or {@code null}
   * @param issueKey the key of the issue listing the criterion, on a stored round; {@code null} on
   *     a call's answer and on a round stored before the key was kept
   * @param verdictHead the head commit the verdict was given on, on a stored round; {@code null}
   *     else
   */
  @RegisterForReflection
  public record CriterionVerdict(
      String criterion,
      String status,
      @JsonProperty("evidence") String note,
      // The key of the issue that lists the criterion. Written only on a stored round, by the bot,
      // from the linked-issue section (LinkedIssueRecords); never read from a model answer, which
      // ReviewResponseParser builds through the three-argument constructor.
      @JsonProperty("issue") @JsonInclude(JsonInclude.Include.NON_NULL) String issueKey,
      // The head commit the round that gave the verdict reviewed, written with the issue's key:
      // a stored verdict speaks only for that commit.
      @JsonProperty("head") @JsonInclude(JsonInclude.Include.NON_NULL) String verdictHead) {

    /** The prose is cut; the issue's key and the commit are the bot's own and stay as written. */
    public CriterionVerdict {
      status = CombiningMarks.bounded(status);
      criterion = CombiningMarks.bounded(criterion);
      note = CombiningMarks.bounded(note);
    }

    /** A verdict as a review call gives it: on a criterion, with no issue or commit named. */
    public CriterionVerdict(String criterion, String status, String note) {
      this(criterion, status, note, null, null);
    }
  }

  /**
   * One finding.
   *
   * @param carriedId set only on a finding a superseded review handed to this one: the identity of
   *     the record it was carried as ({@code SupersededFindingsCarryover.Verified#id}). It is not
   *     part of the finding: it is never read from or written to JSON, and two findings that differ
   *     only in it are equal and print alike. It travels with the object so that the review can
   *     tell, from the findings it ends with, what became of each carried one, whatever a step in
   *     between changed. A step that changes a finding uses {@link #with}, which keeps it.
   */
  @RegisterForReflection
  public record Finding(
      String risk, // critical, high, medium, low
      String confidence, // high, medium, low — null on pre-confidence responses
      String file,
      int line,
      String title,
      String description,
      @JsonProperty("suggestion_old") String suggestionOld,
      @JsonProperty("suggestion_new") String suggestionNew,
      @JsonIgnore String carriedId) {

    /**
     * The title and the description are prose that word-boundary patterns read, so their runs of
     * combining marks are cut here ({@link CombiningMarks}), on every path that builds a finding: a
     * parsed answer, one read back from an earlier round, a revised copy. The file and the two
     * suggestion fields stay as written: they are compared with the diff and committed as code.
     */
    public Finding {
      risk = CombiningMarks.bounded(risk);
      confidence = CombiningMarks.bounded(confidence);
      title = CombiningMarks.bounded(title);
      description = CombiningMarks.bounded(description);
    }

    /**
     * Starts a finding of this review's own with nothing set: no risk, confidence, file, title,
     * description or suggestion, line 0, and no carried record, so it is one no superseded review
     * handed over. Seven of the nine components are strings, with the risk beside the confidence,
     * the title beside the description and the two suggestion fields together, so none is an
     * argument here and each is set by name.
     */
    public static Builder builder() {
      return new Builder();
    }

    /**
     * A builder holding every component of this finding, the carried record included, for a copy
     * that changes some of them. A component added to the record must be added here too, or a copy
     * carries its default.
     */
    public Builder toBuilder() {
      return new Builder()
          .risk(risk)
          .confidence(confidence)
          .file(file)
          .line(line)
          .title(title)
          .description(description)
          .suggestionOld(suggestionOld)
          .suggestionNew(suggestionNew)
          .carriedId(carriedId);
    }

    /** Builds a {@link Finding} by component name; see {@link Finding#builder}. */
    public static final class Builder {
      private String risk;
      private String confidence;
      private String file;
      private int line;
      private String title;
      private String description;
      private String suggestionOld;
      private String suggestionNew;
      private String carriedId;

      private Builder() {}

      public Builder risk(String risk) {
        this.risk = risk;
        return this;
      }

      public Builder confidence(String confidence) {
        this.confidence = confidence;
        return this;
      }

      public Builder file(String file) {
        this.file = file;
        return this;
      }

      public Builder line(int line) {
        this.line = line;
        return this;
      }

      public Builder title(String title) {
        this.title = title;
        return this;
      }

      public Builder description(String description) {
        this.description = description;
        return this;
      }

      public Builder suggestionOld(String suggestionOld) {
        this.suggestionOld = suggestionOld;
        return this;
      }

      public Builder suggestionNew(String suggestionNew) {
        this.suggestionNew = suggestionNew;
        return this;
      }

      public Builder carriedId(String carriedId) {
        this.carriedId = carriedId;
        return this;
      }

      public Finding build() {
        return new Finding(
            risk,
            confidence,
            file,
            line,
            title,
            description,
            suggestionOld,
            suggestionNew,
            carriedId);
      }
    }

    /**
     * This finding with other values: what every step that changes a finding builds its result
     * with, so a carried finding stays the record it was carried as.
     */
    public Finding with(
        String risk,
        String confidence,
        String file,
        int line,
        String title,
        String description,
        String suggestionOld,
        String suggestionNew) {
      return toBuilder()
          .risk(risk)
          .confidence(confidence)
          .file(file)
          .line(line)
          .title(title)
          .description(description)
          .suggestionOld(suggestionOld)
          .suggestionNew(suggestionNew)
          .build();
    }

    /** This finding as the carried record {@code id}, or as no carried record for {@code null}. */
    public Finding carriedAs(String id) {
      return toBuilder().carriedId(id).build();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Finding that
          && line == that.line
          && Objects.equals(risk, that.risk)
          && Objects.equals(confidence, that.confidence)
          && Objects.equals(file, that.file)
          && Objects.equals(title, that.title)
          && Objects.equals(description, that.description)
          && Objects.equals(suggestionOld, that.suggestionOld)
          && Objects.equals(suggestionNew, that.suggestionNew);
    }

    /** The value a record of the eight fields of a finding has, so no hashed order changes. */
    @Override
    public int hashCode() {
      int hash = Objects.hashCode(risk);
      hash = 31 * hash + Objects.hashCode(confidence);
      hash = 31 * hash + Objects.hashCode(file);
      hash = 31 * hash + Integer.hashCode(line);
      hash = 31 * hash + Objects.hashCode(title);
      hash = 31 * hash + Objects.hashCode(description);
      hash = 31 * hash + Objects.hashCode(suggestionOld);
      return 31 * hash + Objects.hashCode(suggestionNew);
    }

    @Override
    public String toString() {
      return "Finding[risk="
          + risk
          + ", confidence="
          + confidence
          + ", file="
          + file
          + ", line="
          + line
          + ", title="
          + title
          + ", description="
          + description
          + ", suggestionOld="
          + suggestionOld
          + ", suggestionNew="
          + suggestionNew
          + "]";
    }
  }

  /**
   * The model's status for one prior finding. {@code id} is the number the prompt lists the finding
   * under, and {@code key} the finding's key the model echoes beside it (the thread marker's key,
   * #1322): a status whose key is not the listed finding's is dropped, so a swapped id cannot close
   * the wrong finding. Statuses the code writes itself, and every round stored before #1322, carry
   * no key.
   */
  @RegisterForReflection
  public record PreviousFindingStatus(
      int id,
      String status, // resolved, unresolved, justified
      String note,
      @JsonInclude(JsonInclude.Include.NON_NULL) String key) {

    public PreviousFindingStatus {
      status = CombiningMarks.bounded(status);
      key = CombiningMarks.bounded(key);
      note = CombiningMarks.bounded(note);
    }

    /** A status with no echoed key: every status the code writes itself. */
    public PreviousFindingStatus(int id, String status, String note) {
      this(id, status, note, null);
    }
  }

  /** One changed file the model summarized: its path and a one-line description of the change. */
  @RegisterForReflection
  public record FileSummary(String path, String summary) {
    public FileSummary {
      summary = CombiningMarks.bounded(summary);
    }
  }

  @RegisterForReflection
  public record Summary(
      @JsonProperty("total_findings") int totalFindings,
      int critical,
      int high,
      int medium,
      int low,
      @JsonProperty("overall_assessment") String overallAssessment,
      @JsonProperty("pr_purpose") String prPurpose,
      @JsonProperty("description_gaps") List<String> descriptionGaps,
      @JsonProperty("suggested_labels") List<String> suggestedLabels,
      @JsonProperty("file_summaries") List<FileSummary> fileSummaries,
      // Optional Mermaid source (no ``` fences); null/blank unless the diagram feature is enabled
      // and the change is non-trivial.
      @JsonProperty("walkthrough_diagram") String walkthroughDiagram,
      // The already-reported description gaps (#923) the summary call judges resolved, each by its
      // "G<n>" label; written only when the prompt lists such gaps, and consumed before the
      // response is persisted.
      @JsonProperty("addressed_gaps") List<String> addressedGaps) {
    public Summary {
      // The AI may emit null elements inside these arrays; drop them before List.copyOf. copyOf
      // stays inline so SpotBugs sees the defensive copy (EI_EXPOSE_REP).
      // Every path that builds a summary — the parsed answer, the carried gaps, the scrubbers —
      // comes through here, so no carried-gap label the model echoed survives to a surface (#970).
      // The runs of combining marks are cut first (CombiningMarks): the label patterns below and
      // every screen of the summary read these fields with word boundaries.
      overallAssessment = CombiningMarks.bounded(overallAssessment);
      prPurpose = CombiningMarks.bounded(prPurpose);
      walkthroughDiagram = CombiningMarks.bounded(walkthroughDiagram);
      descriptionGaps = List.copyOf(DescriptionGapLabels.stripAll(bounded(descriptionGaps)));
      suggestedLabels = List.copyOf(bounded(suggestedLabels));
      fileSummaries = List.copyOf(withoutNulls(fileSummaries));
      addressedGaps = List.copyOf(bounded(addressedGaps));
    }

    private static List<String> bounded(List<String> values) {
      return withoutNulls(values).stream().map(CombiningMarks::bounded).toList();
    }

    /**
     * Starts a summary with nothing in it: no counts, no assessment or purpose, no gaps, labels,
     * file summaries or diagram. Every component has that empty value, so none is an argument here;
     * the five counts are adjacent {@code int}s and are set by name.
     */
    public static Builder builder() {
      return new Builder();
    }

    /**
     * A builder holding every component of this summary, for a copy that changes some of them. A
     * component added to the record must be added here too, or a copy carries its default.
     */
    public Builder toBuilder() {
      return new Builder()
          .totalFindings(totalFindings)
          .critical(critical)
          .high(high)
          .medium(medium)
          .low(low)
          .overallAssessment(overallAssessment)
          .prPurpose(prPurpose)
          .descriptionGaps(descriptionGaps)
          .suggestedLabels(suggestedLabels)
          .fileSummaries(fileSummaries)
          .walkthroughDiagram(walkthroughDiagram)
          .addressedGaps(addressedGaps);
    }

    /** Builds a {@link Summary} by component name; see {@link Summary#builder}. */
    public static final class Builder {
      private int totalFindings;
      private int critical;
      private int high;
      private int medium;
      private int low;
      private String overallAssessment;
      private String prPurpose;
      private List<String> descriptionGaps = List.of();
      private List<String> suggestedLabels = List.of();
      private List<FileSummary> fileSummaries = List.of();
      private String walkthroughDiagram;
      private List<String> addressedGaps = List.of();

      private Builder() {}

      public Builder totalFindings(int totalFindings) {
        this.totalFindings = totalFindings;
        return this;
      }

      public Builder critical(int critical) {
        this.critical = critical;
        return this;
      }

      public Builder high(int high) {
        this.high = high;
        return this;
      }

      public Builder medium(int medium) {
        this.medium = medium;
        return this;
      }

      public Builder low(int low) {
        this.low = low;
        return this;
      }

      public Builder overallAssessment(String overallAssessment) {
        this.overallAssessment = overallAssessment;
        return this;
      }

      public Builder prPurpose(String prPurpose) {
        this.prPurpose = prPurpose;
        return this;
      }

      /** A null list, or a null element, is dropped as the record drops it. */
      public Builder descriptionGaps(List<String> descriptionGaps) {
        this.descriptionGaps = withoutNulls(descriptionGaps);
        return this;
      }

      public Builder suggestedLabels(List<String> suggestedLabels) {
        this.suggestedLabels = withoutNulls(suggestedLabels);
        return this;
      }

      public Builder fileSummaries(List<FileSummary> fileSummaries) {
        this.fileSummaries = withoutNulls(fileSummaries);
        return this;
      }

      public Builder walkthroughDiagram(String walkthroughDiagram) {
        this.walkthroughDiagram = walkthroughDiagram;
        return this;
      }

      public Builder addressedGaps(List<String> addressedGaps) {
        this.addressedGaps = withoutNulls(addressedGaps);
        return this;
      }

      public Summary build() {
        return new Summary(
            totalFindings,
            critical,
            high,
            medium,
            low,
            overallAssessment,
            prPurpose,
            descriptionGaps,
            suggestedLabels,
            fileSummaries,
            walkthroughDiagram,
            addressedGaps);
      }
    }

    /** This summary with its description gaps replaced and no addressed gaps left to apply. */
    public Summary withDescriptionGaps(List<String> gaps) {
      return toBuilder().descriptionGaps(gaps).addressedGaps(List.of()).build();
    }

    /** This summary with its file summaries replaced; every other field is kept. */
    public Summary withFileSummaries(List<FileSummary> rows) {
      return toBuilder().fileSummaries(rows).build();
    }

    static <T> List<T> withoutNulls(List<T> values) {
      return values == null ? List.of() : values.stream().filter(Objects::nonNull).toList();
    }
  }
}
