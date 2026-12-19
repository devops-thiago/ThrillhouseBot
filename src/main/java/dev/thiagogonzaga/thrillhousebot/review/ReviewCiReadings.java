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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.config.ReviewExecutor;
import dev.thiagogonzaga.thrillhousebot.github.GitHubWriteBudget;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * The CI readings a review is built from: the early reading that runs beside the context load or
 * the model call, the CI-failure (#59) and static-analysis (#34) sections taken from it, the
 * re-read when that reading held approval (#853), and the CI-failure section refreshed for the
 * summary after the model call (#1092).
 */
@ApplicationScoped
public class ReviewCiReadings {

  private final CiStatusEvaluator ciStatusEvaluator;
  private final CiFailureContextResolver ciFailureContext;
  private final StaticAnalysisContextResolver staticAnalysis;
  private final VerdictBuilder verdictBuilder;
  private final ExecutorService reviewExecutor;

  @Inject
  public ReviewCiReadings(
      CiStatusEvaluator ciStatusEvaluator,
      CiFailureContextResolver ciFailureContext,
      StaticAnalysisContextResolver staticAnalysis,
      VerdictBuilder verdictBuilder,
      @ReviewExecutor ExecutorService reviewExecutor) {
    this.ciStatusEvaluator = ciStatusEvaluator;
    this.ciFailureContext = ciFailureContext;
    this.staticAnalysis = staticAnalysis;
    this.verdictBuilder = verdictBuilder;
    this.reviewExecutor = reviewExecutor;
  }

  /**
   * Whether CI is read before the prompt is assembled: with the CI-failure or the static-analysis
   * section on, the early reading feeds the prompt.
   */
  boolean readsEarly() {
    return ciFailureContext.enabled() || staticAnalysis.enabled();
  }

  /**
   * Resolves the CI evaluation for a request: the required-context lookup unioned across rulesets
   * and classic protection, then the per-check evaluation on the head commit. Runs off the review
   * executor concurrently with the blocking AI call — it depends only on the commit and base branch
   * carried on the request, not the model response — and again after the call when that early
   * reading held approval ({@link #rereadIfHeld}).
   */
  CompletableFuture<CiStatusEvaluator.CiEvaluation> start(
      String auth, ReviewOrchestrator.ReviewRequest req) {
    try {
      return CompletableFuture.supplyAsync(
          GitHubWriteBudget.carrying(() -> resolve(auth, req)), reviewExecutor);
    } catch (RejectedExecutionException shuttingDown) {
      return CompletableFuture.supplyAsync(() -> resolve(auth, req), Runnable::run);
    }
  }

  private CiStatusEvaluator.CiEvaluation resolve(
      String auth, ReviewOrchestrator.ReviewRequest req) {
    return ciStatusEvaluator.evaluate(
        auth, req.owner(), req.repo(), req.commitSha(), req.baseRef());
  }

  /**
   * The CI reading the verdict is built from (#853). The early reading is taken concurrently with a
   * model call that routinely runs for minutes, so a required check that was pending, failing or
   * unreadable then may well have finished green by the time the verdict is built. When the early
   * reading holds approval under the configured gating — the same decision the verdict makes — CI
   * is read once more and the fresh reading wins; otherwise the early reading stands and nothing
   * else is fetched. A fresh reading that still holds leads to the CI hold (#825) exactly as the
   * early one did, and one that no longer holds lets the verdict approve without placing a hold.
   */
  CiStatusEvaluator.CiEvaluation rereadIfHeld(
      String auth, ReviewOrchestrator.ReviewRequest req, CiStatusEvaluator.CiEvaluation early) {
    if (!verdictBuilder.ciHoldsApproval(early)) {
      return early;
    }
    var fresh = resolve(auth, req);
    if (!verdictBuilder.ciHoldsApproval(fresh)) {
      Log.infof(
          "CI for %s/%s #%d no longer holds approval after the model call — building the verdict"
              + " from the re-read (held earlier by: %s)",
          req.owner(), req.repo(), req.prNumber(), heldByNames(early));
    }
    return fresh;
  }

  /**
   * The CI-failure section the summary is rendered with (#1092). The section the review call read
   * was built from the review-start reading, and a check still running then often fails before the
   * review posts. The re-read {@link #rereadIfHeld} took is used when there is one (a required
   * check not yet reported at review start holds approval without counting as pending); otherwise,
   * when the early reading counted a pending check or saw no check at all, the check runs are read
   * with one call: GitHub often creates a pull request's check suites a minute after the event that
   * started the review, and on all 12 round-19 corpus PRs the review-start reading saw none.
   * Nothing is read when every check it saw had finished, and a failed read keeps the review-start
   * section.
   */
  String refreshFailures(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      String section,
      CiStatusEvaluator.CiEvaluation early,
      CiStatusEvaluator.CiEvaluation verdictReading) {
    if (!ciFailureContext.enabled() || (verdictReading == early && settled(early.failures()))) {
      return section;
    }
    var fresh =
        verdictReading == early
            ? ciStatusEvaluator.checkRunFailures(auth, req.owner(), req.repo(), req.commitSha())
            : Optional.of(verdictReading.failures());
    return fresh
        .map(
            failures ->
                ciFailureContext.refresh(
                    auth, req.owner(), req.repo(), section, early.failures(), failures))
        .orElse(section);
  }

  /** Whether a CI reading saw checks and none of them was still running. */
  private static boolean settled(CiStatusEvaluator.CiFailures failures) {
    return failures.pending() == 0 && failures.reported() > 0;
  }

  /** The failed checks of the early CI reading (#59); "" when CI was not read early. */
  String failuresIn(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      CiStatusEvaluator.CiEvaluation earlyReading) {
    return earlyReading == null
        ? ""
        : ciFailureContext.resolve(auth, req.owner(), req.repo(), earlyReading);
  }

  /**
   * The annotations completed checks attached to the changed files (#34); "" when CI was not read
   * early, the feature is off or there are none.
   */
  String staticFindingsIn(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      CiStatusEvaluator.CiEvaluation earlyReading,
      ReviewContextLoader.ReviewContext ctx) {
    return earlyReading == null
        ? ""
        : staticAnalysis.resolve(
            auth, req.owner(), req.repo(), earlyReading, ctx.reviewableFiles());
  }

  /** The check names an early CI reading held approval on, flattened for one log line. */
  private static String heldByNames(CiStatusEvaluator.CiEvaluation evaluation) {
    if (evaluation.offendingChecks().isEmpty()) {
      return "an unreadable CI source";
    }
    return String.join(
        ", ",
        evaluation.offendingChecks().stream().map(check -> LogSafe.oneLine(check.name())).toList());
  }
}
