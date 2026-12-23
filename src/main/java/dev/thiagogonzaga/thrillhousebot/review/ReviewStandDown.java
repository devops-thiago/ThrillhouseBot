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

import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Optional;

/**
 * Runs the {@link PrePublishGuard}s right before a finished run's first write, in a fixed order,
 * and stands the run down on the first that rejects it. The order is {@link HeadMovedGuard} (#704,
 * #806), then {@link LabelGateGuard} (#1021): a run whose head moved is superseded whatever its
 * labels say. A stand-down counts the skip under the guard's reason and concludes the check run as
 * skipped; nothing is posted to the pull request, and the caller closes out the session with the
 * returned {@link PrePublishGuard.StandDown}. A new guard is added to the list here, not to the
 * orchestrator. A run that was not stood down says so once it has posted ({@link #published}).
 *
 * <p>It is also where a run meets the ones before it that a restart interrupted (#1879, {@link
 * InterruptedRounds}): a re-run nobody needs any more stands down before it starts ({@link
 * #mayStart}), what an interrupted run posted is settled before the earlier rounds are read ({@link
 * #settleInterrupted}), and the run stores its own result before its first write ({@link
 * #keepResult}).
 */
@ApplicationScoped
public class ReviewStandDown {

  private final List<PrePublishGuard> guards;
  private final ReviewSkipEmitter skipEmitter;
  private final CheckRunManager checkRunManager;
  private final SupersededFindingsCarryover carryover;
  private final InterruptedRounds interruptedRounds;

  @Inject
  public ReviewStandDown(
      HeadMovedGuard headMoved,
      LabelGateGuard labelGate,
      ReviewSkipEmitter skipEmitter,
      CheckRunManager checkRunManager,
      SupersededFindingsCarryover carryover,
      InterruptedRounds interruptedRounds) {
    this(List.of(headMoved, labelGate), skipEmitter, checkRunManager, carryover, interruptedRounds);
  }

  /** The guards run in list order. Visible for tests. */
  ReviewStandDown(
      List<PrePublishGuard> guards,
      ReviewSkipEmitter skipEmitter,
      CheckRunManager checkRunManager,
      SupersededFindingsCarryover carryover,
      InterruptedRounds interruptedRounds) {
    this.guards = List.copyOf(guards);
    this.skipEmitter = skipEmitter;
    this.checkRunManager = checkRunManager;
    this.carryover = carryover;
    this.interruptedRounds = interruptedRounds;
  }

  /** {@link InterruptedRounds#open}: stores the run's session, unless it is a re-run not needed. */
  boolean mayStart(ReviewSession session, ReviewOrchestrator.ReviewRequest req) {
    return interruptedRounds.open(session, req);
  }

  /** {@link InterruptedRounds#settle}, before the run reads the earlier rounds. */
  void settleInterrupted(String auth, ReviewOrchestrator.ReviewRequest req) {
    interruptedRounds.settle(auth, req);
  }

  /** {@link InterruptedRounds#storeResult}, once no guard stood the run down. */
  void keepResult(ReviewSession session) {
    interruptedRounds.storeResult(session);
  }

  /**
   * Asks each guard in order and stands the run down on the first that rejects it; later guards are
   * not asked.
   *
   * @return the stand-down, or empty when the run may post
   */
  public Optional<PrePublishGuard.StandDown> beforeFirstWrite(PrePublishGuard.Review review) {
    for (var guard : guards) {
      var standDown = guard.check(review);
      if (standDown.isPresent()) {
        apply(review, standDown.get());
        return standDown;
      }
    }
    return Optional.empty();
  }

  /**
   * Stands down a run whose head moved before its context finished loading (#1412): nothing was
   * reviewed yet, so the run has no findings of its own to hand over, and the dispatcher already
   * queued the review of the new head. Findings an earlier superseded run left stay where they are,
   * for the next review of the pull request (#1576). The consequences are those of a pre-publish
   * stand-down.
   *
   * @return the stand-down the caller closes the session with
   */
  public PrePublishGuard.StandDown supersededWhileLoading(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      long checkRunId,
      String detailsUrl,
      String freshHead) {
    var standDown = HeadMovedGuard.supersededWhileLoading(req, freshHead);
    apply(auth, req, checkRunId, detailsUrl, standDown);
    return standDown;
  }

  /**
   * Records that the run did post: the findings a superseded run left for the pull request were
   * taken by this run and need not be carried further ({@link SupersededFindingsCarryover#posted}).
   * Until then they stay, so a run that fails or stands down leaves them to the next one.
   */
  public void published(ReviewOrchestrator.ReviewRequest req) {
    carryover.posted(req.scope(), req.prNumber());
  }

  private void apply(PrePublishGuard.Review review, PrePublishGuard.StandDown standDown) {
    apply(review.auth(), review.req(), review.checkRunId(), review.detailsUrl(), standDown);
  }

  /**
   * Counts the skip and concludes the check run as skipped. Concluding the check run is
   * best-effort: the stand-down is already decided and nothing was posted.
   */
  private void apply(
      String auth,
      ReviewOrchestrator.ReviewRequest req,
      long checkRunId,
      String detailsUrl,
      PrePublishGuard.StandDown standDown) {
    skipEmitter.recordSkip(
        standDown.reason(),
        req.installationId(),
        req.owner(),
        req.repo(),
        req.prNumber(),
        standDown.skipDetail());
    if (checkRunId <= 0) {
      return;
    }
    try {
      checkRunManager.updateCheckRun(
          new CheckRunManager.CheckRunUpdate(
              auth,
              req.owner(),
              req.repo(),
              checkRunId,
              "completed",
              "skipped",
              standDown.checkTitle(),
              standDown.checkSummary(),
              detailsUrl));
    } catch (RuntimeException checkRunError) {
      Log.warnf(
          checkRunError,
          "Failed to mark %s check run %d of %s/%s #%d as skipped",
          standDown.kind(),
          checkRunId,
          req.owner(),
          req.repo(),
          req.prNumber());
    }
  }
}
