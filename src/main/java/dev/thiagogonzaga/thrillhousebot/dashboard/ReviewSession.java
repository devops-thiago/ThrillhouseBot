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
package dev.thiagogonzaga.thrillhousebot.dashboard;

import com.fasterxml.jackson.annotation.JsonIgnore;
import dev.thiagogonzaga.thrillhousebot.github.GitHubUrls;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import dev.thiagogonzaga.thrillhousebot.notification.FailureCategory;
import dev.thiagogonzaga.thrillhousebot.review.DegradationReason;
import dev.thiagogonzaga.thrillhousebot.review.ReviewTerminalOutcome;
import io.quarkus.hibernate.orm.panache.PanacheEntity;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Entity
@Table(
    indexes = {
      @Index(name = "idx_reviewsession_timestamp", columnList = "timestamp"),
      @Index(name = "idx_reviewsession_status", columnList = "status"),
      @Index(name = "idx_reviewsession_repository", columnList = "repository"),
      @Index(
          name = "idx_reviewsession_scope",
          columnList = "installationId, repositoryId, prNumber")
    })
@RegisterForReflection
public class ReviewSession extends PanacheEntity {

  public static final String STATUS_IN_PROGRESS = "in_progress";
  public static final String STATUS_COMPLETED = ReviewTerminalOutcome.COMPLETED.wireName();
  public static final String STATUS_COMPLETED_DEGRADED =
      ReviewTerminalOutcome.COMPLETED_DEGRADED.wireName();
  public static final String STATUS_FAILED = ReviewTerminalOutcome.FAILED.wireName();
  public static final String STATUS_SUPERSEDED = ReviewTerminalOutcome.SUPERSEDED.wireName();
  public static final String STATUS_SKIPPED = ReviewTerminalOutcome.SKIPPED.wireName();

  /** Unguessable identifier for links posted publicly on GitHub — never the sequential id. */
  @Column(name = "public_id", unique = true, updatable = false, length = 36)
  String publicId;

  String repository; // "owner/repo"

  /**
   * GitHub App installation and numeric repository id the review ran under (#1220). Every read
   * matches both, so a repository of the same name under another installation, or a re-created one,
   * never sees these rows. {@code null} on a session from before #1220 that the startup backfill
   * could not match; such a session is never served.
   */
  Long installationId;

  Long repositoryId;
  int prNumber;
  String prTitle;
  String commitSha;
  Instant timestamp;

  String model; // model name
  int inputTokens;
  int outputTokens;
  double cost;

  /**
   * True when the session's cost was recorded as 0 because the model had no {@code
   * thrillhousebot.ai.pricing} entry — distinguishes "pricing not configured" from a genuine $0 so
   * the dashboard can flag under-reported spend. Cleared by {@link SessionCostBackfill} once
   * pricing is added and the cost is recomputed.
   *
   * <p>{@code default false} let the NOT NULL column be added to a populated table; the V1
   * migration keeps it (#22).
   */
  @Column(nullable = false, columnDefinition = "boolean not null default false")
  boolean pricingMissing;

  /**
   * The review's elapsed time, from {@link #timestamp} to its final status (#1417). Written once,
   * by the review's terminal transition: a completed or failed review, or a run superseded while
   * its context loaded. A session still in progress, or one a restart interrupted ({@link
   * InterruptedSessionReconciler}), keeps 0.
   */
  long durationMs;

  /**
   * How many of the review's model calls failed, retried or not (#1417). A failed call does not
   * fail the session: only the review's final outcome sets {@link #status} and {@link
   * #errorMessage}, so a review whose retry succeeded ends completed with this count above 0.
   */
  @Column(nullable = false, columnDefinition = "integer not null default 0")
  int failedModelCalls;

  int criticalFindings;
  int highFindings;
  int mediumFindings;
  int lowFindings;

  String status; // in_progress, completed, completed_degraded, failed, superseded, skipped
  String errorMessage; // sanitized; set by the final failure/stand-down, null once completed

  /** {@link ReviewStart#wireName()} of what started the review; null on rows from before V8. */
  @Column(name = "startedby", length = 16)
  String startedBy;

  @Column(name = "failurecategory", length = 64)
  String failureCategory;

  @Column(name = "degradedreasons", length = 255)
  String degradedReasonsRaw;

  @Column(columnDefinition = "TEXT")
  String aiResponseJson; // serialized ReviewResponse from the model

  public String getPublicId() {
    return publicId;
  }

  public void setPublicId(String publicId) {
    this.publicId = publicId;
  }

  public String getRepository() {
    return repository;
  }

  @JsonIgnore
  public Long getInstallationId() {
    return installationId;
  }

  @JsonIgnore
  public Long getRepositoryId() {
    return repositoryId;
  }

  public int getPrNumber() {
    return prNumber;
  }

  public String getPrTitle() {
    return prTitle;
  }

  /**
   * The pull request's page on the configured GitHub web address, sent with the session so the
   * dashboard links to the right host.
   */
  public String getPullRequestUrl() {
    return GitHubUrls.pullRequest(repository, prNumber);
  }

  public String getCommitSha() {
    return commitSha;
  }

  public Instant getTimestamp() {
    return timestamp;
  }

  /**
   * The review's elapsed time so far, from the session's start to now (#1417); 0 for a session with
   * no start time or a start in the future. Read once per terminal write, so the row and the event
   * broadcast from the in-memory session carry the same value.
   */
  public long elapsedMs() {
    if (timestamp == null) {
      return 0L;
    }
    return Math.max(0L, Duration.between(timestamp, Instant.now()).toMillis());
  }

  public String getModel() {
    return model;
  }

  public int getInputTokens() {
    return inputTokens;
  }

  public int getOutputTokens() {
    return outputTokens;
  }

  public double getCost() {
    return cost;
  }

  public boolean isPricingMissing() {
    return pricingMissing;
  }

  public long getDurationMs() {
    return durationMs;
  }

  public int getCriticalFindings() {
    return criticalFindings;
  }

  public int getHighFindings() {
    return highFindings;
  }

  public int getMediumFindings() {
    return mediumFindings;
  }

  public int getLowFindings() {
    return lowFindings;
  }

  public String getStatus() {
    return status;
  }

  public String getErrorMessage() {
    return errorMessage;
  }

  public String getFailureCategory() {
    return failureCategory;
  }

  /**
   * What started the review ({@link ReviewStart}): {@code event}, {@code command} or {@code
   * restart}; {@code null} on a session from before this was recorded (#1879).
   */
  public String getStartedBy() {
    return startedBy;
  }

  public void setStartedBy(ReviewStart start) {
    this.startedBy = start.wireName();
  }

  /**
   * Stable degradation reasons recorded for this session (#1372), parsed from the persisted
   * comma-separated column into an unmodifiable list.
   */
  public List<String> getDegradedReasons() {
    if (degradedReasonsRaw == null || degradedReasonsRaw.isBlank()) {
      return List.of();
    }
    return Arrays.stream(degradedReasonsRaw.split(","))
        .map(String::strip)
        .filter(s -> !s.isEmpty())
        .toList();
  }

  @JsonIgnore
  public String getAiResponseJson() {
    return aiResponseJson;
  }

  public void setRepository(String repository) {
    this.repository = repository;
  }

  public void setScope(RepoScope scope) {
    this.installationId = scope.installationId();
    this.repositoryId = scope.repositoryId();
  }

  public void setPrNumber(int prNumber) {
    this.prNumber = prNumber;
  }

  public void setPrTitle(String prTitle) {
    this.prTitle = prTitle;
  }

  public void setCommitSha(String commitSha) {
    this.commitSha = commitSha;
  }

  public void setTimestamp(Instant timestamp) {
    this.timestamp = timestamp;
  }

  public void setModel(String model) {
    this.model = model;
  }

  public void setInputTokens(int inputTokens) {
    this.inputTokens = inputTokens;
  }

  public void setOutputTokens(int outputTokens) {
    this.outputTokens = outputTokens;
  }

  public void setCost(double cost) {
    this.cost = cost;
  }

  public void setPricingMissing(boolean pricingMissing) {
    this.pricingMissing = pricingMissing;
  }

  public void setDurationMs(long durationMs) {
    this.durationMs = durationMs;
  }

  public int getFailedModelCalls() {
    return failedModelCalls;
  }

  public void setFailedModelCalls(int failedModelCalls) {
    this.failedModelCalls = failedModelCalls;
  }

  public void setCriticalFindings(int criticalFindings) {
    this.criticalFindings = criticalFindings;
  }

  public void setHighFindings(int highFindings) {
    this.highFindings = highFindings;
  }

  public void setMediumFindings(int mediumFindings) {
    this.mediumFindings = mediumFindings;
  }

  public void setLowFindings(int lowFindings) {
    this.lowFindings = lowFindings;
  }

  public void setStatus(String status) {
    this.status = status;
  }

  public void setErrorMessage(String errorMessage) {
    this.errorMessage = errorMessage;
  }

  public void setFailureCategory(String failureCategory) {
    this.failureCategory = failureCategory;
  }

  /** Sets {@link #failureCategory} from its canonical enum value, or clears it when null. */
  public void setFailureCategory(FailureCategory category) {
    this.failureCategory = category == null ? null : category.wireName();
  }

  /** Stores canonical {@link DegradationReason} wire names, or clears the column when empty. */
  public void setDegradedReasons(List<DegradationReason> reasons) {
    if (reasons == null || reasons.isEmpty()) {
      this.degradedReasonsRaw = null;
      return;
    }
    this.degradedReasonsRaw =
        reasons.stream().map(DegradationReason::wireName).collect(Collectors.joining(","));
  }

  public void setAiResponseJson(String aiResponseJson) {
    this.aiResponseJson = aiResponseJson;
  }

  public static ReviewSession create(
      RepoScope scope, String repository, int prNumber, String prTitle, String commitSha) {
    var session = new ReviewSession();
    session.setPublicId(UUID.randomUUID().toString());
    session.setScope(scope);
    session.setRepository(repository);
    session.setPrNumber(prNumber);
    session.setPrTitle(prTitle);
    session.setCommitSha(commitSha);
    session.setTimestamp(Instant.now());
    session.setStatus(STATUS_IN_PROGRESS);
    return session;
  }
}
