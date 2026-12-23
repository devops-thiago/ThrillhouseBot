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

import dev.thiagogonzaga.thrillhousebot.config.ReviewExecutor;
import dev.thiagogonzaga.thrillhousebot.github.GitHubWriteBudget;
import dev.thiagogonzaga.thrillhousebot.github.PullRequestClosure;
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dispatches PR reviews on a dedicated executor with per-PR serialization. Rapid webhook events for
 * the same PR are coalesced so only the latest head SHA is reviewed after the in-flight run
 * completes. A CI re-evaluation of a held verdict (#825) rides the same per-PR worker, after any
 * review in flight, so it can never race a review of the pull request. So does the withdrawal of
 * the bot's approval when commits are pushed ({@link ApprovalOnPush}), which the worker runs before
 * the review the same push queued.
 *
 * <p>An automatic review also takes one of its repository's slots ({@link AutoReviewSlots}) and
 * waits on its worker for one while as many run as may, so the pull requests of one repository are
 * reviewed a few at a time. A manual review takes no slot and never waits.
 *
 * <p>An automatic review the rate window holds back for a head the last automatic review did not
 * cover, or a full repository queue turns away, is kept in {@link DeferredReviews}, one per pull
 * request for its latest head, and dispatched again when the window closes or after {@link
 * #QUEUE_FULL_RETRY}. It is skipped instead of kept when the window holds back the head already
 * reviewed, and when the store refuses it: as many pull requests have a review kept as {@link
 * DeferredReviews#MAX_PENDING} allows, or the same head has been coming back for {@link
 * DeferredReviews#GIVE_UP_AFTER}. A kept review is not certain to run either: it is held in memory,
 * so a restart forgets it, a later event for the pull request replaces or drops it (a newer head,
 * the head already reviewed, a close, a pause or a filter), a request that comes back gives way to
 * a newer head an event kept since, and {@link DeferredReviewRelease} drops it when the pull
 * request was paused or the executor refuses it. One that was handed back and has not started is
 * stopped by an event that rules the pull request out ({@link #ruleOut(RepoScope, int,
 * ReviewSkipReason, String)}), and is not started for a pull request that is a draft while drafts
 * are skipped ({@link HeldReviewDraftCheck}, read on the pull request's own worker once the review
 * has its slot).
 *
 * <p>A manual {@code /review} that arrives while a review is running reads the pull request's head
 * first (#1152). When it is the head under review, the running review already covers it: the
 * command gets a reply and no second run is queued. A moved head, a head the dispatcher cannot
 * read, or a running review whose head is not known yet queues the command as before.
 *
 * <p>A head is not reviewed a second time because a review of it was asked for twice. When a review
 * is posted, the review a limit held back for that same head is dropped ({@link
 * DeferredReviews#reviewed}). After a manual review, which names its head only once it has run, the
 * automatic request queued behind it for that head is dropped too, and inside an open rate window
 * the head counts as the one covered ({@link AutoReviewRateLimiter#coverHead}), so a later event
 * for it is skipped and not kept. All of it is decided by the commit id the review reports.
 *
 * <p>Each review and CI re-evaluation runs in a span of its own (#1263), the root of a trace that
 * holds every span the run makes, its model calls included. The span links to the span that was
 * current when each request it serves was dispatched, normally the webhook delivery's: a review
 * outlives the delivery's 200 by minutes, and coalesced deliveries share one review, which a link
 * can show and a parent cannot.
 */
@ApplicationScoped
public final class ReviewDispatcher {

  private static final Logger log = LoggerFactory.getLogger(ReviewDispatcher.class);

  /**
   * At most this many dispatching spans are linked from one run; a burst of coalesced deliveries
   * past it links the first ones, and {@link #REQUESTS} still counts every one.
   */
  static final int MAX_LINKED_TRIGGERS = 32;

  /**
   * How many requests a run serves: every coalesced delivery, and every {@code /review} the running
   * review covers. The links stop at {@link #MAX_LINKED_TRIGGERS}; this count does not.
   */
  static final AttributeKey<Long> REQUESTS = AttributeKey.longKey("thrillhouse.review.requests");

  /** How long a review a full repository queue turned away waits before it asks again. */
  static final Duration QUEUE_FULL_RETRY = Duration.ofSeconds(30);

  static final String REVIEW_SPAN = "review";
  static final String CI_RECHECK_SPAN = "review.ci-recheck";
  static final String APPROVAL_WITHDRAWAL_SPAN = "review.approval-withdrawal";

  private final ExecutorService reviewExecutor;
  private final ReviewOrchestrator orchestrator;
  private final AutoReviewRateLimiter autoReviewRateLimiter;
  private final AutoReviewSlots autoReviewSlots;
  private final DeferredReviews deferredReviews;
  private final ReviewSkipEmitter skipEmitter;
  private final CiHoldRevisit ciHoldRevisit;
  private final ApprovalOnPush approvalOnPush;
  private final RunningReviewCoverage coverage;
  private final HeldReviewDraftCheck heldDraftCheck;
  private final Tracer tracer;

  private final ConcurrentHashMap<PrKey, PerPrState> states = new ConcurrentHashMap<>();

  /**
   * How long the worker waits before each further attempt of one run at a withdrawal: three
   * attempts a run, 12 seconds of waiting at most. The wait is on the pull request's own worker, a
   * virtual thread, and a withdrawal never runs while that worker holds a repository slot, so it
   * delays that pull request's queued review and nothing else.
   */
  static final List<Duration> WITHDRAWAL_RETRY_DELAYS =
      List.of(Duration.ofSeconds(2), Duration.ofSeconds(10));

  private final WithdrawalTiming withdrawalTiming;
  private final WithdrawalRetries withdrawalRetries;

  @Inject
  public ReviewDispatcher(
      @ReviewExecutor ExecutorService reviewExecutor,
      ReviewOrchestrator orchestrator,
      AutoReviewRateLimiter autoReviewRateLimiter,
      AutoReviewSlots autoReviewSlots,
      DeferredReviews deferredReviews,
      ReviewSkipEmitter skipEmitter,
      CiHoldRevisit ciHoldRevisit,
      ApprovalOnPush approvalOnPush,
      RunningReviewCoverage coverage,
      HeldReviewDraftCheck heldDraftCheck,
      OpenTelemetry openTelemetry,
      WithdrawalTiming withdrawalTiming) {
    this.reviewExecutor = reviewExecutor;
    this.orchestrator = orchestrator;
    this.autoReviewRateLimiter = autoReviewRateLimiter;
    this.autoReviewSlots = autoReviewSlots;
    this.deferredReviews = deferredReviews;
    this.skipEmitter = skipEmitter;
    this.ciHoldRevisit = ciHoldRevisit;
    this.approvalOnPush = approvalOnPush;
    this.coverage = coverage;
    this.heldDraftCheck = heldDraftCheck;
    this.tracer = openTelemetry.getTracer("thrillhousebot");
    this.withdrawalTiming = withdrawalTiming;
    this.withdrawalRetries = new WithdrawalRetries(withdrawalTiming::now);
  }

  /**
   * Queues a review for the request's PR, coalescing rapid same-PR events into the in-flight run. A
   * manual {@code /review} for the head a running review covers is answered instead (#1152).
   *
   * @return {@code true} if the review was queued, coalesced into a running worker, or covered by
   *     the running review; {@code false} if the executor rejected the task (it is shutting down)
   *     so no review will run. Callers use this to roll back webhook dedup state so a redelivery
   *     can retry.
   */
  public boolean dispatch(ReviewOrchestrator.ReviewRequest req) {
    if (!req.isManualTrigger()) {
      // A newer automatic event replaces whatever a limit held back for the pull request, and it
      // does so before it is queued, so a review handed back late cannot be queued over it. When
      // the executor then refuses the event, the kept review is not restored: the caller counts
      // DISPATCH_REJECTED once, for this event, which carries the pull request's newest head, and
      // the executor refuses only once it is shut down, when the store is emptied anyway.
      deferredReviews.forget(req);
    }
    return enqueue(req, false);
  }

  /**
   * Queues a review {@link DeferredReviews} handed back, like {@link #dispatch}. Its entry there is
   * left alone, so a request a limit turns away again is counted as the same one.
   *
   * <p>{@link DeferredReviews#handBack} calls this while it updates that entry, so that a newer
   * event cannot be queued in between. Nothing on this path may call into {@link DeferredReviews},
   * and the review must start on another thread, as the executor's tasks do.
   *
   * <p>The request stays known as a held one until its review starts, so an event that rules the
   * pull request out meanwhile stops it ({@link #ruleOut(RepoScope, int, ReviewSkipReason,
   * String)}) and the pull request is read for a draft before it starts ({@link #heldMayStart}).
   */
  public boolean dispatchDeferred(ReviewOrchestrator.ReviewRequest req) {
    return enqueue(req, true);
  }

  /**
   * Queues the re-run of a review a restart interrupted (#1879), unless the pull request has a
   * review queued or running: an event or a command since the start asked for that one, so the pull
   * request gets its review and the event's newer head is not replaced. An approval withdrawal is
   * no review. From here the re-run is like any other: its slot, its rate window and the events
   * that replace it apply.
   *
   * @return whether it was queued
   */
  public boolean dispatchRerun(ReviewOrchestrator.ReviewRequest req) {
    if (reviewExecutor.isShutdown()) {
      return false;
    }
    var key = new PrKey(req.owner(), req.repo(), req.prNumber());
    var trigger = Span.current().getSpanContext();
    while (true) {
      var state = states.computeIfAbsent(key, ignored -> new PerPrState());
      var result = state.onDispatchRerun(req, trigger);
      if (result.isEmpty()) {
        return false;
      }
      if (result.get().removeAndRetry()) {
        states.remove(key, state);
        continue;
      }
      logQueued(req);
      return !result.get().startWorker() || startWorker(req, key, state);
    }
  }

  /** What the rate window did with an automatic review. */
  public enum RateWindowHold {
    /** The window is not open: the review goes ahead. */
    NOT_HELD,
    /**
     * The window holds the review back, and a review is kept to run when the window closes: this
     * one, or, for a request that came back on its worker, the newer head an event kept since.
     */
    KEPT,
    /**
     * The window holds the review back and nothing is kept, so the caller records the skip: the
     * last automatic review covered this head, or {@link DeferredReviews} refused it.
     */
    NOT_KEPT
  }

  /**
   * Asks the rate window about the automatic review of an event that just arrived, once, and keeps
   * the review to run when the window closes if the window holds back a head its last automatic
   * review did not cover and {@link DeferredReviews} takes it; {@link RateWindowHold#NOT_KEPT} says
   * it did not. An event for the head that review covered needs no review, and says the pull
   * request is back on that head, so a review kept for another head is dropped ({@link
   * #ruleOutForCoveredHead}).
   */
  public RateWindowHold holdForRateWindow(ReviewOrchestrator.ReviewRequest req) {
    var hold = windowHold(req);
    if (hold.throttled() && hold.reviewDueAt().isEmpty() && hasHead(req)) {
      ruleOutForCoveredHead(req);
    }
    return held(req, hold, deferredReviews::defer);
  }

  /**
   * An event for the head the window covers needs no review. What is kept in {@link
   * DeferredReviews} for the pull request is dropped, as before: the event says the pull request is
   * back on the covered head. A held review the dispatcher has taken is stopped only when it is of
   * that same head. One of another head is left to run: a delivery can be late or out of order, so
   * the event does not prove the pull request left that head, and a review that starts on a head
   * the pull request has left finds out for itself and stands down. The caller records the skip of
   * the event; nothing more is counted.
   */
  private void ruleOutForCoveredHead(ReviewOrchestrator.ReviewRequest req) {
    deferredReviews.forget(req);
    states
        .values()
        .forEach(
            state ->
                state.ruleOutHeld(req.scope(), req.prNumber(), req.commitSha()::equalsIgnoreCase));
  }

  private static boolean hasHead(ReviewOrchestrator.ReviewRequest req) {
    return req.commitSha() != null && !req.commitSha().isBlank();
  }

  private AutoReviewRateLimiter.Hold windowHold(ReviewOrchestrator.ReviewRequest req) {
    return autoReviewRateLimiter.hold(req.owner(), req.repo(), req.prNumber(), req.commitSha());
  }

  /**
   * How a review the rate window holds back is kept: {@code false} when the pull request is left
   * with no review kept.
   */
  private interface Keeper {
    boolean keep(ReviewOrchestrator.ReviewRequest req, long dueAt);
  }

  private static RateWindowHold held(
      ReviewOrchestrator.ReviewRequest req, AutoReviewRateLimiter.Hold hold, Keeper keeper) {
    if (!hold.throttled()) {
      return RateWindowHold.NOT_HELD;
    }
    var dueAt = hold.reviewDueAt();
    return dueAt.isPresent() && keeper.keep(req, dueAt.getAsLong())
        ? RateWindowHold.KEPT
        : RateWindowHold.NOT_KEPT;
  }

  /**
   * Rules out the review a limit held back for the pull request, wherever it is, for an event that
   * records a skip of its own (a pause, a trigger filter, a head the window already covers). Like
   * {@link #ruleOut(RepoScope, int, ReviewSkipReason, String)}, and nothing is recorded for the
   * review that is dropped: the event's skip stands for it.
   */
  public void ruleOut(RepoScope scope, int prNumber) {
    dropUnstarted(scope, prNumber, null);
  }

  /**
   * Rules out the review a limit held back for the pull request, for every reason the pull request
   * stops being one to review: closed or merged, converted to a draft that is skipped, paused,
   * filtered out, back on a head already reviewed. It is the one place that does, and it does not
   * depend on where the review is. One that still waits in {@link DeferredReviews}, or is on its
   * way from there, is dropped with its entry. One the dispatcher has taken and not started, queued
   * or waiting for a repository slot, is stopped on its pull request's worker, whether or not it
   * still has an entry: the entry is given up an hour after the first hand-out, and the review can
   * wait longer than that. One that has started runs on.
   *
   * <p>When a review that had not started is dropped, {@code reason} is recorded for it, once: a
   * second event finds nothing left to drop.
   */
  public void ruleOut(RepoScope scope, int prNumber, ReviewSkipReason reason, String detail) {
    dropUnstarted(scope, prNumber, reason)
        .ifPresent(
            dropped ->
                skipEmitter.recordSkip(
                    reason,
                    dropped.installationId(),
                    dropped.owner(),
                    dropped.repo(),
                    dropped.prNumber(),
                    detail));
  }

  /** A closed or merged pull request needs no review. In memory only: it runs on the ack path. */
  void onClosure(@Observes PullRequestClosure closure) {
    if (closure.closed()) {
      ruleOut(
          closure.scope(),
          closure.prNumber(),
          ReviewSkipReason.PULL_REQUEST_CLOSED,
          "the pull request was closed or merged before the review a limit held back for it"
              + " started");
    }
  }

  /**
   * Drops the pull request's held review that has not started, in the store and on its worker. Both
   * are always asked: the worker's mark does not depend on the store still having the entry. So is
   * the re-run of an interrupted review, which {@code reason} may or may not stop ({@link
   * PerPrState#ruleOutRerun}).
   *
   * @return the review that was dropped and will not run, if there was one
   */
  private Optional<ReviewOrchestrator.ReviewRequest> dropUnstarted(
      RepoScope scope, int prNumber, ReviewSkipReason reason) {
    var notWithAWorker =
        deferredReviews
            .forget(scope, prNumber)
            .filter(kept -> !kept.handedBack())
            .map(DeferredReviews.Forgotten::request);
    // Every state is asked, not only the first that answers: states are kept by name, and a
    // repository renamed while its reviews wait has one under each name for the same pull request.
    var stoppedOnTheirWorkers =
        states.values().stream()
            .flatMap(
                state ->
                    Stream.of(
                        state.ruleOutHeld(scope, prNumber, anyHead -> true),
                        state.ruleOutRerun(scope, prNumber, reason)))
            .flatMap(Optional::stream)
            .toList();
    return stoppedOnTheirWorkers.stream().findFirst().or(() -> notWithAWorker);
  }

  private boolean enqueue(ReviewOrchestrator.ReviewRequest req, boolean held) {
    if (reviewExecutor.isShutdown()) {
      return false;
    }
    var key = new PrKey(req.owner(), req.repo(), req.prNumber());
    var trigger = Span.current().getSpanContext();
    var coveredHead = req.isManualTrigger() ? headUnderReview(key, req) : null;

    while (true) {
      var state = states.computeIfAbsent(key, ignored -> new PerPrState());
      var result =
          held ? state.onDispatchHeld(req, trigger) : state.onDispatch(req, coveredHead, trigger);
      if (result.removeAndRetry()) {
        states.remove(key, state);
        continue;
      }
      if (result.covered()) {
        answerCovered(
            req, Objects.requireNonNull(coveredHead, "only a head read for the request covers it"));
        return true;
      }
      if (result.coalescedCount() > 0) {
        logCoalesced(req, result.coalescedCount());
        // The pull request's worker may be waiting for a repository slot with the request this
        // one replaces; it gives the place up, so a manual review is not held behind it.
        autoReviewSlots.recheckWaiters(req.installationId(), req.repositoryId());
      } else {
        logQueued(req);
      }

      return !result.startWorker() || startWorker(req, key, state);
    }
  }

  /**
   * Hands the pull request's worker to the review executor; {@code false}, with the state retired,
   * when the executor turns it away.
   */
  private boolean startWorker(ReviewOrchestrator.ReviewRequest req, PrKey key, PerPrState state) {
    try {
      reviewExecutor.execute(() -> runSerialized(key, state));
      return true;
    } catch (RejectedExecutionException e) {
      log.warn(
          "Failed to queue review for {}/{} #{} — executor rejected task",
          req.owner(),
          req.repo(),
          req.prNumber(),
          e);
      retire(key, state);
      return false;
    }
  }

  /**
   * The head a running review of the PR is reviewing, when the PR's current head is that same
   * commit; {@code null} when no review is running, its head is not known, the head moved, or the
   * head could not be read. The read happens outside the state lock, so {@link
   * PerPrState#onDispatch(ReviewOrchestrator.ReviewRequest, String, SpanContext)} checks the
   * running head again before dropping the request.
   */
  private String headUnderReview(PrKey key, ReviewOrchestrator.ReviewRequest req) {
    var state = states.get(key);
    var reviewing = state != null ? state.reviewingSha() : null;
    if (reviewing == null) {
      return null;
    }
    if (reviewing.isBlank()) {
      log.info(
          "A review of {}/{} #{} is running on a head not resolved yet — queueing the /review",
          req.owner(),
          req.repo(),
          req.prNumber());
      return null;
    }
    var head = coverage.currentHead(req);
    if (head.isEmpty()) {
      return null;
    }
    if (!head.get().equalsIgnoreCase(reviewing)) {
      if (log.isInfoEnabled()) {
        log.info(
            "Head of {}/{} #{} moved to {} from {} under review — queueing the /review",
            req.owner(),
            req.repo(),
            req.prNumber(),
            abbreviateSha(head.get()),
            abbreviateSha(reviewing));
      }
      return null;
    }
    return reviewing;
  }

  /**
   * Answers a {@code /review} the running review of {@code head} covers, instead of queueing it.
   */
  private void answerCovered(ReviewOrchestrator.ReviewRequest req, String head) {
    if (log.isInfoEnabled()) {
      log.info(
          "Not queueing /review for {}/{} #{} — the running review covers its head {}",
          req.owner(),
          req.repo(),
          req.prNumber(),
          abbreviateSha(head));
    }
    coverage.notifyCovered(req, head);
  }

  /**
   * Queues a CI re-evaluation for the pull request's held verdict (#825), serialized with its
   * reviews: the worker runs every queued review first and the re-evaluation after them. It is
   * never dropped for a queued review, because a queued review is not guaranteed to read the CI
   * gate — the rate-limit re-check in {@link #runReviewBatch} can skip or defer it, and a review
   * can fail before its gate read — and a re-evaluation that finds the review already released or
   * replaced the hold is a cheap no-op. Repeated completions for the same pull request collapse
   * into one pending re-evaluation.
   *
   * @return {@code true} if the re-evaluation was queued or coalesced; {@code false} if the
   *     executor rejected the task, so the caller can roll back the webhook dedup state and a
   *     redelivery can retry.
   */
  public boolean dispatchCiRecheck(CiHoldRevisit.Recheck task) {
    var key = new PrKey(task.owner(), task.repo(), task.prNumber());
    var trigger = Span.current().getSpanContext();
    return queueOnWorker(
        key, "CI re-evaluation", task.headSha(), state -> state.onRecheck(task, trigger));
  }

  /**
   * Queues the withdrawal of the bot's approval for a push ({@link ApprovalOnPush}), serialized
   * with the pull request's reviews: the worker runs it after a review in flight, whose approval it
   * must see, and before the review the same push queues, which may approve the new head. It makes
   * no model call and takes no repository slot, and it runs whether or not a review follows: the
   * rate window, a full queue and the trigger filters hold back reviews, not this. Pushes that
   * arrive while one waits collapse into the event that arrived last. That need not be the event
   * for the newest head, and it does not have to be: the withdrawal reads the pull request's head
   * itself and takes no head from the event, whose commit only names the push in what is logged.
   *
   * <p>It does not wait for a slot either. When the worker is waiting for one with an earlier
   * review of the pull request, it is woken, runs the withdrawal and goes back to waiting ({@link
   * #reviewWithinRepositoryLimit}); the withdrawal then runs a second time after that review, which
   * is of a head from before the push and may still post an approval.
   *
   * @return {@code true} if the withdrawal was queued or coalesced; {@code false} if the executor
   *     rejected the task, so the caller can roll back the webhook dedup state and a redelivery can
   *     retry.
   */
  public boolean dispatchApprovalWithdrawal(ApprovalOnPush.Push task) {
    // The run for this event takes over from one that waits to be made again for an earlier one.
    withdrawalRetries.settle(new PrKey(task.owner(), task.repo(), task.prNumber()));
    return queueWithdrawal(task);
  }

  /**
   * Whether an approval withdrawal that did not conclude waits to be run again ({@link
   * WithdrawalRetryTimer}).
   */
  public boolean hasWithdrawalsWaiting() {
    return !withdrawalRetries.isEmpty();
  }

  /**
   * Queues every approval withdrawal that is due to be run again ({@link WithdrawalRetries}). Time
   * is the only thing that brings one back: no event on the pull request does. One the executor
   * turns away counts as a run that did not conclude, as any withdrawal does whose worker is
   * retired before it ran ({@link #retire}).
   */
  public void retryDueWithdrawals() {
    // Each is handed over by itself: one the executor does not take goes back to waiting through
    // the retiring of its worker ({@link #queueOnWorker}), and the rest are still handed over.
    withdrawalRetries.takeDue().forEach(this::queueWithdrawal);
  }

  private boolean queueWithdrawal(ApprovalOnPush.Push task) {
    var key = new PrKey(task.owner(), task.repo(), task.prNumber());
    var trigger = Span.current().getSpanContext();
    // The pull request's worker may be waiting for a repository slot with an earlier review. The
    // withdrawal needs no slot, so the worker is woken to run it now. The wait is read from the
    // state the withdrawal was queued on, after it is queued: a worker that starts to wait later
    // sees the withdrawal before it waits.
    var waiting = new AtomicReference<ReviewOrchestrator.ReviewRequest>();
    var queued =
        queueOnWorker(
            key,
            "Approval withdrawal",
            task.headSha(),
            state -> {
              var outcome = state.onWithdrawal(task, trigger);
              waiting.set(state.waitingForSlot());
              return outcome;
            });
    var review = waiting.get();
    if (review != null) {
      autoReviewSlots.recheckWaiters(review.installationId(), review.repositoryId());
    }
    return queued;
  }

  /** Hands work other than a review to the pull request's worker, starting one when none runs. */
  private boolean queueOnWorker(
      PrKey key, String work, String headSha, Function<PerPrState, PerPrState.RecheckOutcome> add) {
    while (true) {
      var state = states.computeIfAbsent(key, ignored -> new PerPrState());
      var outcome = add.apply(state);
      if (outcome == PerPrState.RecheckOutcome.RETRY) {
        states.remove(key, state);
        continue;
      }
      if (log.isInfoEnabled()) {
        log.info(
            "{} for {}/{} #{} (sha: {}): {}",
            work,
            key.owner(),
            key.repo(),
            key.prNumber(),
            abbreviateSha(headSha),
            outcome);
      }
      if (outcome == PerPrState.RecheckOutcome.STARTED) {
        try {
          reviewExecutor.execute(() -> runSerialized(key, state));
        } catch (RuntimeException e) {
          // A rejection, or anything else that kept the executor from taking the task: no worker
          // runs, so the state must not stay behind as one that does.
          log.warn(
              "Failed to queue {} for {}/{} #{} — the executor did not take the task",
              work,
              key.owner(),
              key.repo(),
              key.prNumber(),
              e);
          retire(key, state);
          return false;
        }
      }
      return true;
    }
  }

  private void runSerialized(PrKey key, PerPrState state) {
    var completed = false;
    try {
      drainReviews(key, state);
      completed = true;
    } catch (Exception e) {
      completed = true;
      log.error("Review worker aborted for {}/{} #{}", key.owner(), key.repo(), key.prNumber(), e);
      retire(key, state);
    } finally {
      // Even when an Error propagates, the state must be retired or later dispatches for this
      // PR would be coalesced forever.
      if (!completed) {
        log.error(
            "Review worker aborted fatally for {}/{} #{}", key.owner(), key.repo(), key.prNumber());
        retire(key, state);
      }
    }
  }

  private void drainReviews(PrKey key, PerPrState state) {
    while (true) {
      var next = reviewExecutor.isShutdown() ? state.takeWithdrawal() : state.takeNext();
      if (next == null) {
        break;
      }
      if (next.withdrawal() != null) {
        withdrawWithoutInterrupt(key, state, next);
      } else if (next.recheck() != null) {
        var task = next.recheck();
        inRunSpan(CI_RECHECK_SPAN, key, task.headSha(), next.served(), () -> recheckCi(task));
      } else {
        var batch = next.review();
        inRunSpan(
            REVIEW_SPAN,
            key,
            batch.request().commitSha(),
            next.served(),
            () -> runReviewBatch(state, batch, next.served()));
      }

      if (state.tryRetireIfIdle()) {
        states.remove(key, state);
        return;
      }
    }
    retire(key, state);
  }

  /**
   * Withdraws the approval with the interrupt flag a shutdown drain may have left on this thread
   * cleared, so the GitHub call does not fail on it and land in the in-memory retries a stopping
   * process loses. The flag is set again after, for the worker's own end.
   */
  private void withdrawWithoutInterrupt(PrKey key, PerPrState state, PerPrState.Next next) {
    var interrupted = Thread.interrupted();
    try {
      withdrawApproval(key, state, next);
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Runs {@code work} in a new root span linked to the spans its requests were dispatched under, so
   * the spans the run makes, on this thread or handed on with the context, share one trace.
   */
  private void inRunSpan(
      String name, PrKey key, String headSha, PerPrState.Served served, Runnable work) {
    var builder =
        tracer
            .spanBuilder(name)
            .setNoParent()
            .setAttribute("vcs.owner.name", key.owner())
            .setAttribute("vcs.repository.name", key.repo())
            .setAttribute("vcs.change.id", String.valueOf(key.prNumber()));
    if (headSha != null && !headSha.isBlank()) {
      builder.setAttribute("vcs.ref.head.revision", headSha);
    }
    builder.setAttribute(REQUESTS, (long) served.requests());
    served.links().forEach(builder::addLink);
    var span = builder.startSpan();
    try (var _ = span.makeCurrent()) {
      work.run();
    } finally {
      span.end();
    }
  }

  /** Marks the run's span failed; the caller logs the failure and carries on. */
  private static void recordFailure(RuntimeException e) {
    Span.current().recordException(e).setStatus(StatusCode.ERROR);
  }

  private void runReviewBatch(
      PerPrState state, PerPrState.ReviewBatch batch, PerPrState.Served served) {
    // Re-check after dispatch: a request can pass the controller gate then reach here once the
    // window closed (coalesce or recordCompletion gap).
    var req = batch.request();
    try {
      if (req.isManualTrigger()) {
        withdrawWhatArrivedSince(state, req);
        if (notRuledOut(state, req)) {
          reviewBatch(state, batch, served);
        }
      } else if (!skippedAsThrottled(state, req)) {
        withdrawWhatArrivedSince(state, req);
        reviewWithinRepositoryLimit(state, batch, served);
      }
    } finally {
      // However the request ended, it is no longer a held review that an event could still stop.
      state.leaveHeld(req);
    }
  }

  /**
   * Runs an approval withdrawal that arrived after the worker took the review it is about to start.
   * Here, before a repository slot is asked for, so no slot is ever held while a withdrawal waits
   * between attempts or a dismissal waits out a throttle; it runs again after the review. One that
   * arrives later still, while the slot is taken or the review runs, waits for the review like any
   * withdrawal behind a review in flight.
   */
  private void withdrawWhatArrivedSince(PerPrState state, ReviewOrchestrator.ReviewRequest req) {
    var due = state.withdrawalDueBeforeReview();
    if (due != null) {
      withdrawApproval(new PrKey(req.owner(), req.repo(), req.prNumber()), state, due);
    }
  }

  private boolean skippedAsThrottled(PerPrState state, ReviewOrchestrator.ReviewRequest req) {
    var window = windowHold(req);
    if (!window.throttled()) {
      return false;
    }
    var held = state.leaveHeld(req);
    if (held == PerPrState.Held.RULED_OUT) {
      logRuledOut(req);
      return true;
    }
    // On the worker the request can be older than the head an event deferred while it waited for
    // its turn, so it is put back without displacing that head.
    Keeper keeper = held == PerPrState.Held.YES ? this::backToItsEntry : deferredReviews::requeue;
    if (held(req, window, keeper) == RateWindowHold.NOT_KEPT && !replacedByANewerRequest(state)) {
      skipEmitter.recordSkip(
          ReviewSkipReason.RATE_LIMITED,
          req.installationId(),
          req.owner(),
          req.repo(),
          req.prNumber(),
          "within the auto-review rate window after dispatch (manual /review bypasses)");
    }
    return true;
  }

  /**
   * Puts a review {@link DeferredReviews} handed out, and that the rate window turns away on its
   * worker, back to wait. It goes back to its own entry and to no other ({@link
   * DeferredReviews#waitUntil}), unlike a request an event dispatched, which is kept unless a newer
   * head waits ({@link DeferredReviews#requeue}). The caller has made sure no event ruled the pull
   * request out ({@link PerPrState#leaveHeld}).
   *
   * @return {@code false} when no review is left waiting for the pull request, so the caller
   *     records the skip
   */
  private boolean backToItsEntry(ReviewOrchestrator.ReviewRequest req, long dueAt) {
    return stillKept(deferredReviews.waitUntil(req, dueAt));
  }

  /**
   * Whether a review still waits for the pull request after a handed-out request was turned away:
   * this one again, or the newer head an event kept in its place. Not when it was given up after an
   * hour, with its entry or after its entry was: that review is lost, and counted as skipped.
   */
  private static boolean stillKept(DeferredReviews.HandedOut fate) {
    return fate == DeferredReviews.HandedOut.WAITS_AGAIN
        || fate == DeferredReviews.HandedOut.SUPERSEDED;
  }

  /**
   * Keeps a review the full repository queue turned away, unless an event ruled its pull request
   * out or a newer head an event kept since waits in its place, and records the skip when no review
   * is left waiting for the pull request.
   */
  private void deferQueueFull(PerPrState state, ReviewOrchestrator.ReviewRequest req) {
    var held = state.leaveHeld(req);
    if (held == PerPrState.Held.RULED_OUT) {
      logRuledOut(req);
      return;
    }
    var kept =
        held == PerPrState.Held.YES
            ? stillKept(deferredReviews.waitAgain(req, QUEUE_FULL_RETRY))
            : deferredReviews.requeueFor(req, QUEUE_FULL_RETRY);
    if (kept || replacedByANewerRequest(state)) {
      return;
    }
    skipEmitter.recordSkip(
        ReviewSkipReason.REPOSITORY_QUEUE_FULL,
        req.installationId(),
        req.owner(),
        req.repo(),
        req.prNumber(),
        "as many automatic reviews of the repository wait as AUTO_REVIEW_MAX_QUEUED_PER_REPO"
            + " allows, and the review could not be kept for later (a later push or a manual"
            + " /review reviews it)");
  }

  /**
   * Whether a newer request of the pull request waits on its worker. The review a limit turns away
   * is then replaced, not skipped: the newer request is the pull request's review, and whatever
   * becomes of it is counted for it.
   */
  private static boolean replacedByANewerRequest(PerPrState state) {
    return state.replacedInSlotWait();
  }

  /** The event that ruled the pull request out recorded the skip, where one was due. */
  private void logRuledOut(ReviewOrchestrator.ReviewRequest req) {
    log.info(
        "Not running the review that waited for {}/{} #{}: the pull request was ruled out"
            + " meanwhile",
        req.owner(),
        req.repo(),
        req.prNumber());
  }

  /**
   * Runs an automatic review inside its repository's slot limit, waiting for a slot when as many
   * reviews of the repository run as may. The slot is returned however the review ends. The rate
   * window is read again once the slot is held, because the wait can outlast another review of the
   * pull request. A request that arrives for the pull request during the wait replaces this one:
   * the wait ends and the worker takes the newer request next, at once when it is a manual review.
   *
   * <p>An approval withdrawal that arrives during the wait interrupts it too, without replacing the
   * review: the slot can be minutes away, and until the withdrawal runs the approval of the old
   * head counts. The worker runs it and goes back to waiting. It keeps its place among the waiters
   * meanwhile, so the queue limit cannot turn it away on the way back, but it waits behind the
   * reviews that were waiting with it.
   */
  private void reviewWithinRepositoryLimit(
      PerPrState state, PerPrState.ReviewBatch batch, PerPrState.Served served) {
    var req = batch.request();
    var outcome = acquireSlot(state, req);
    switch (outcome) {
      case ACQUIRED -> reviewHoldingSlot(state, batch, served);
      case QUEUE_FULL -> deferQueueFull(state, req);
      // Replaced by a newer request for the pull request, which the worker takes next, or
      // interrupted by a shutdown.
      default ->
          log.info(
              "Not running the review of {}/{} #{} that waited for a review slot: {}",
              req.owner(),
              req.repo(),
              req.prNumber(),
              outcome);
    }
  }

  /**
   * Asks for a repository slot for {@code req}, running each approval withdrawal that arrives while
   * the worker waits and then going back to waiting. The worker keeps its place in the repository's
   * queue while the withdrawal runs ({@link AutoReviewSlots.Outcome#STEPPED_OUT}), so a review that
   * arrives meanwhile cannot fill the queue and have this one turned away when it comes back. The
   * state knows the wait for as long as it lasts, so {@link #dispatchApprovalWithdrawal} can wake
   * the worker.
   */
  private AutoReviewSlots.Outcome acquireSlot(
      PerPrState state, ReviewOrchestrator.ReviewRequest req) {
    var key = new PrKey(req.owner(), req.repo(), req.prNumber());
    state.beginSlotWait(req);
    var steppedOut = false;
    try {
      while (true) {
        var outcome = waitForSlot(state, req, steppedOut);
        steppedOut = outcome == AutoReviewSlots.Outcome.STEPPED_OUT;
        if (!steppedOut) {
          return outcome;
        }
        var due = state.withdrawalDueInSlotWait();
        if (due != null) {
          withdrawApproval(key, state, due);
        }
      }
    } finally {
      if (steppedOut) {
        // The withdrawal did not return: the place it left in the queue is given up.
        autoReviewSlots.leave(req.installationId(), req.repositoryId());
      }
      state.endSlotWait();
    }
  }

  private AutoReviewSlots.Outcome waitForSlot(
      PerPrState state, ReviewOrchestrator.ReviewRequest req, boolean steppedOut) {
    return steppedOut
        ? autoReviewSlots.resume(
            req.installationId(),
            req.repositoryId(),
            state::replacedInSlotWait,
            state::withdrawalDueNow)
        : autoReviewSlots.acquire(
            req.installationId(),
            req.repositoryId(),
            state::replacedInSlotWait,
            state::withdrawalDueNow);
  }

  /**
   * Runs the review whose slot is held, unless shutdown has begun, the rate window now covers it
   * or, for a review a limit held back, the pull request was ruled out since ({@link
   * #heldMayStart}), then frees it.
   */
  private void reviewHoldingSlot(
      PerPrState state, PerPrState.ReviewBatch batch, PerPrState.Served served) {
    var req = batch.request();
    try {
      if (!reviewExecutor.isShutdown()
          && !skippedAsThrottled(state, req)
          && heldMayStart(state, req)) {
        reviewBatch(state, batch, served);
      }
    } finally {
      autoReviewSlots.release(req.installationId(), req.repositoryId());
    }
  }

  /**
   * Whether the review may start, asked once it has its slot. Any review but one {@link
   * DeferredReviews} handed back may. That one passed the trigger filters when its event arrived,
   * possibly long ago, so two things are looked at again here, on the pull request's own worker:
   * whether an event ruled the pull request out after the hand-back ({@link #ruleOut(RepoScope,
   * int, ReviewSkipReason, String)}), and whether the pull request is a draft now while drafts are
   * skipped, in case the {@code converted_to_draft} delivery was missed.
   *
   * <p>The draft is read from GitHub, once for each held review that gets this far and only while
   * drafts are skipped: one credential and one read of the pull request, which the client repeats
   * once on a rejected credential. A head a full queue or the rate window turns away does not get
   * here, so it costs no read, and no event causes one. The repository slot is held while the read
   * is made, so a slow read can delay the repository's other reviews by that one read, and nothing
   * else. A read that fails lets the review start ({@link HeldReviewDraftCheck}); an event that
   * ruled the pull request out stops it whatever the read said.
   */
  private boolean heldMayStart(PerPrState state, ReviewOrchestrator.ReviewRequest req) {
    if (!state.holdsUnstarted(req)) {
      return notRuledOut(state, req);
    }
    var draft = heldDraftCheck.skipFor(req);
    if (state.leaveHeld(req) == PerPrState.Held.RULED_OUT) {
      logRuledOut(req);
      return false;
    }
    if (draft.isEmpty()) {
      return true;
    }
    // Counted unless a newer head an event kept meanwhile waits: that one is read for itself.
    if (deferredReviews.dropHandedOut(req) != DeferredReviews.HandedOut.SUPERSEDED) {
      skipEmitter.recordSkip(
          draft.get().reason(),
          req.installationId(),
          req.owner(),
          req.repo(),
          req.prNumber(),
          draft.get().detail() + "; the review a limit held back for it is dropped");
    }
    return false;
  }

  /**
   * Whether no event ruled out the re-run of an interrupted review while it waited; true of any
   * other request, which is not one an event stops.
   */
  private boolean notRuledOut(PerPrState state, ReviewOrchestrator.ReviewRequest req) {
    if (state.leaveHeld(req) != PerPrState.Held.RULED_OUT) {
      return true;
    }
    logRuledOut(req);
    return false;
  }

  private void recheckCi(CiHoldRevisit.Recheck task) {
    try {
      ciHoldRevisit.revisit(task);
    } catch (RuntimeException e) {
      recordFailure(e);
      log.error(
          "CI re-evaluation failed for {}/{} #{}", task.owner(), task.repo(), task.prNumber(), e);
    }
  }

  /**
   * Makes one run at the approval withdrawal {@code next} holds: up to three attempts, with {@link
   * #WITHDRAWAL_RETRY_DELAYS} between them. A run that concludes ends the matter ({@link
   * ApprovalOnPush} says what concludes one; a dismissal GitHub refused for want of permission
   * does). A run that does not conclude, because reads or dismissals failed, is handed to {@link
   * WithdrawalRetries}, which has it made again later, a bounded number of times, and logs what
   * becomes of it. It never costs the pull request its queued review.
   *
   * <p>Runs that fail in a row are therefore at most {@code 1 + WithdrawalRetries.BACKOFF.size()},
   * five, of {@code 1 + WITHDRAWAL_RETRY_DELAYS.size()} attempts each: 15 attempts, each of them
   * what {@link ApprovalOnPush} states, however many events arrive for the pull request meanwhile.
   * Only a run that concludes ends the count. The run made before or in the middle of a review of
   * the old head and the run made after that review are two runs of the same count: when the first
   * fails, the second is its next one.
   */
  private void withdrawApproval(PrKey key, PerPrState state, PerPrState.Next next) {
    var push = next.withdrawal();
    var reported = false;
    try {
      var ended = new AtomicReference<Throwable>();
      inRunSpan(
          APPROVAL_WITHDRAWAL_SPAN,
          key,
          push.headSha(),
          next.served(),
          () -> ended.set(runWithdrawal(push)));
      var failure = ended.get();
      reported = true;
      if (failure == null) {
        withdrawalRetries.settle(key);
      } else if (withdrawalRetries.failed(key, push, failure)) {
        // No later run is made for the push, so the copy a review that waits kept for the run
        // after it is not made either: that run would book the push afresh and start its count
        // again after it was given up.
        state.forgetWithdrawal(push);
      }
    } finally {
      if (!reported) {
        // An Error is on its way up and ends the worker. The withdrawal goes back to the state,
        // so that retiring it reports the run once, whether or not it was still queued there.
        state.putBack(push);
      }
    }
  }

  /**
   * Makes the attempts of one run; {@code null} when one concluded, else the last failure. They
   * share one retry ledger (#1799), so a listing GitHub keeps failing cannot hold the pull
   * request's slot for every attempt's backoff; the dismissals inside rejoin it.
   */
  private Throwable runWithdrawal(ApprovalOnPush.Push push) {
    return GitHubWriteBudget.within(
        push.owner() + "/" + push.repo() + " #" + push.prNumber(),
        withdrawalTiming.retryBudget(),
        () -> attempts(push));
  }

  private Throwable attempts(ApprovalOnPush.Push push) {
    var failure = attempt(push);
    for (var delay : WITHDRAWAL_RETRY_DELAYS) {
      // A failure the withdrawal did not expect is not one that a moment's wait clears.
      if (!(failure instanceof ApprovalOnPush.NotConcluded) || !withdrawalTiming.pause(delay)) {
        return failure;
      }
      failure = attempt(push);
    }
    return failure;
  }

  /**
   * One attempt: {@code null} when it concluded the withdrawal, else what stopped it. A failure the
   * shutdown drain's interrupt caused, because it landed while the call was in flight, is tried
   * once more with the flag cleared, so it does not fall into the in-memory retries a stopping
   * process loses. The flag is set again after, for the worker's own end.
   */
  private Throwable attempt(ApprovalOnPush.Push push) {
    var failure = tryWithdraw(push);
    if (failure != null && ReviewOrchestrator.interruptedDuring(failure)) {
      failure = tryWithdraw(push);
      Thread.currentThread().interrupt();
    }
    return failure;
  }

  private Throwable tryWithdraw(ApprovalOnPush.Push push) {
    try {
      approvalOnPush.withdraw(push);
      return null;
    } catch (RuntimeException e) {
      recordFailure(e);
      return e;
    }
  }

  private void reviewBatch(
      PerPrState state, PerPrState.ReviewBatch batch, PerPrState.Served served) {
    logReviewStart(batch.request(), batch.coalesced(), batch.queueWaitMs());
    // The run's span, current here, also serves a /review this review covers (#1263).
    state.beginReview(batch.request().commitSha(), Span.current(), served);
    try {
      orchestrator
          .review(batch.request())
          .ifPresent(head -> afterPosted(state, batch.request(), head));
    } catch (RuntimeException e) {
      recordFailure(e);
      log.error(
          "Review failed for {}/{} #{}",
          batch.request().owner(),
          batch.request().repo(),
          batch.request().prNumber(),
          e);
    } finally {
      state.endReview();
    }
  }

  /**
   * Records that a review of {@code head} was posted, so the head is not reviewed again for a
   * request made before. An automatic review opens the rate window, as before. The review a limit
   * held back for that head is dropped, whoever asked for the one that ran. A manual review names
   * its head only now, so two things an automatic one settles when it is dispatched are settled
   * here: the request queued behind it for that head is dropped, a held review of that head that
   * has not started is stopped under any name of the repository, and an open rate window takes the
   * head as the one covered, without being moved. The automatic review a manual one makes
   * unnecessary is counted as skipped once, whether it waited in {@link DeferredReviews}, in the
   * queue or in both.
   */
  private void afterPosted(PerPrState state, ReviewOrchestrator.ReviewRequest req, String head) {
    if (!req.isManualTrigger()) {
      autoReviewRateLimiter.recordCompletion(
          req.owner(), req.repo(), req.prNumber(), req.commitSha());
    }
    if (head.isBlank()) {
      return;
    }
    var heldDropped = deferredReviews.reviewed(req.scope(), req.prNumber(), head);
    if (req.isManualTrigger()) {
      autoReviewRateLimiter.coverHead(req.owner(), req.repo(), req.prNumber(), head);
      var queuedDropped = state.dropQueuedFor(head);
      // Every state is asked, as when an event rules the pull request out: a repository renamed
      // while a held review of this head waited has it under the other name.
      var heldStopped =
          states.values().stream()
              .map(other -> other.ruleOutHeld(req.scope(), req.prNumber(), head::equalsIgnoreCase))
              .flatMap(Optional::stream)
              .findAny()
              .isPresent();
      // One an event had already ruled out is counted by that event, not again here.
      if (heldDropped
          || heldStopped
          || queuedDropped.filter(dropped -> !dropped.ruledOut()).isPresent()) {
        skipEmitter.recordSkip(
            ReviewSkipReason.ALREADY_REVIEWED,
            req.installationId(),
            req.owner(),
            req.repo(),
            req.prNumber(),
            "a manual /review of the same commit was posted before this automatic review started");
      }
      // The command that had been merged into the dropped request is run by no review of its own,
      // and is told that a review of the commit was just posted.
      queuedDropped
          .flatMap(PerPrState.DroppedQueued::mergedCommand)
          .ifPresent(command -> coverage.notifyPosted(command, head));
    }
  }

  private void logCoalesced(ReviewOrchestrator.ReviewRequest req, int coalesced) {
    if (log.isInfoEnabled()) {
      log.info(
          "Coalescing review for {}/{} #{} — {} superseded request(s), latest sha: {}",
          req.owner(),
          req.repo(),
          req.prNumber(),
          coalesced,
          abbreviateSha(req.commitSha()));
    }
  }

  private void logQueued(ReviewOrchestrator.ReviewRequest req) {
    if (log.isInfoEnabled()) {
      log.info(
          "Queued review for {}/{} #{} (sha: {})",
          req.owner(),
          req.repo(),
          req.prNumber(),
          abbreviateSha(req.commitSha()));
    }
  }

  private void logReviewStart(
      ReviewOrchestrator.ReviewRequest req, int coalesced, long queueWaitMs) {
    if (log.isInfoEnabled()) {
      if (coalesced > 0) {
        log.info(
            "Starting review for {}/{} #{} after coalescing {} superseded request(s), "
                + "dispatch latency: {}ms, sha: {}",
            req.owner(),
            req.repo(),
            req.prNumber(),
            coalesced,
            queueWaitMs,
            abbreviateSha(req.commitSha()));
      } else if (queueWaitMs > 0) {
        log.info(
            "Starting review for {}/{} #{} — dispatch latency: {}ms, sha: {}",
            req.owner(),
            req.repo(),
            req.prNumber(),
            queueWaitMs,
            abbreviateSha(req.commitSha()));
      }
    }
  }

  /** Marks the state dead so a racing dispatch never revives it, then unmaps it. */
  private void retire(PrKey key, PerPrState state) {
    var dropped = state.markRetired();
    if (dropped != null) {
      // A withdrawal that waited on this worker is not lost with it: it is run again later.
      withdrawalRetries.failed(
          key, dropped, new IllegalStateException("its worker stopped before it ran"));
    }
    states.remove(key, state);
  }

  /** Seeds a per-PR state for tests that simulate dispatch races, without exposing the map. */
  void seedState(PrKey key, PerPrState state) {
    states.put(key, state);
  }

  /** Visible for tests that assert dispatcher state lifecycle. */
  int stateCount() {
    return states.size();
  }

  private static String abbreviateSha(String sha) {
    if (sha == null || sha.isEmpty()) {
      return "(manual)";
    }
    return sha.length() > 7 ? sha.substring(0, 7) : sha;
  }

  record PrKey(String owner, String repo, int prNumber) {}

  static final class PerPrState {
    private final Object lock = new Object();
    ReviewOrchestrator.ReviewRequest latestRequest;

    /** At most one CI re-evaluation waits per PR; it runs after every queued review (#825). */
    CiHoldRevisit.Recheck pendingRecheck;

    /**
     * At most one approval withdrawal waits per PR, for the event that arrived last, which need not
     * be the event for the newest head. The worker runs it before anything else that waits.
     */
    ApprovalOnPush.Push pendingWithdrawal;

    /**
     * Whether the pending withdrawal has not run at all yet. It runs once in the middle of a wait
     * for a repository slot ({@link #withdrawalDueInSlotWait}) and stays pending, so that it runs
     * again after the review that waited; this says the first of the two is still owed.
     */
    private boolean withdrawalDue;

    /** The review the worker is waiting for a repository slot with, {@code null} otherwise. */
    private ReviewOrchestrator.ReviewRequest waitingForSlot;

    /**
     * Whether the worker has done nothing since it started but withdraw approvals. A review
     * dispatched meanwhile replaces no other request, so it is not counted as coalesced.
     */
    private boolean onlyWithdrawing;

    /**
     * The review {@link DeferredReviews} handed back that is queued here and that the worker has
     * not taken; {@code null} when none is, once the worker took it, and once another request
     * replaced it in the queue.
     */
    private ReviewOrchestrator.ReviewRequest heldQueued;

    /** Whether an event ruled {@link #heldQueued} out after it was handed back. */
    private boolean heldQueuedRuledOut;

    /**
     * The held review the worker took and has not started: it waits for its turn or a repository
     * slot. Kept apart from {@link #heldQueued}, so that a newer held review handed back meanwhile
     * does not take over its mark. {@code null} once it started or ended otherwise.
     */
    private ReviewOrchestrator.ReviewRequest heldInHand;

    /** Whether an event ruled {@link #heldInHand} out, before or after the worker took it. */
    private boolean heldInHandRuledOut;

    /**
     * The re-run of an interrupted review that was dispatched here and has not started, queued or
     * in the worker's hand; {@code null} once it started, ended otherwise or was replaced. One is
     * enough: a re-run is dispatched only to a pull request with no review to run. It has no entry
     * in {@link DeferredReviews} to go back to, so it is no held review; one a limit put there is.
     */
    private ReviewOrchestrator.ReviewRequest rerunUnstarted;

    /** Whether an event ruled {@link #rerunUnstarted} out. */
    private boolean rerunRuledOut;

    /**
     * The last {@code /review} that a later request replaced in the queue, {@code null} when none
     * was or once the worker took the queued request. Whatever runs for the queued request serves
     * that command too; when the queued request is dropped instead, the command is answered.
     */
    private ReviewOrchestrator.ReviewRequest replacedCommand;

    /** The requests the next review serves, and the spans they were dispatched under (#1263). */
    private final Triggers reviewTriggers = new Triggers();

    /** The pending CI re-evaluation's requests and their dispatching spans (#1263). */
    private final Triggers recheckTriggers = new Triggers();

    /** The pending approval withdrawal's requests and their dispatching spans. */
    private final Triggers withdrawalTriggers = new Triggers();

    /**
     * The running review's span, invalid while no review runs. A {@code /review} it covers is
     * linked to it and counted, up to the same limit as the requests it started with (#1263).
     */
    private Span reviewingSpan = Span.getInvalid();

    private int reviewingRequests;
    private int reviewingLinks;

    /**
     * The head the orchestrator is reviewing right now, blank for a manual run that resolves its
     * head itself, and {@code null} while no review runs — a CI re-evaluation or a rate-limit skip
     * reviews nothing (#1152).
     */
    String reviewingSha;

    boolean running = false;
    boolean retired = false;
    int coalesced = 0;
    long queuedAtMs;

    record DispatchResult(
        boolean removeAndRetry, boolean startWorker, int coalescedCount, boolean covered) {}

    record ReviewBatch(ReviewOrchestrator.ReviewRequest request, int coalesced, long queueWaitMs) {}

    /**
     * What the worker runs next: an approval withdrawal when one waits, else a review batch, or a
     * CI re-evaluation when no review waits, with the requests it serves.
     */
    record Next(
        ReviewBatch review,
        CiHoldRevisit.Recheck recheck,
        ApprovalOnPush.Push withdrawal,
        Served served) {}

    /**
     * The requests a run serves: how many, and the spans the first {@link #MAX_LINKED_TRIGGERS} of
     * them were dispatched under.
     */
    record Served(List<SpanContext> links, int requests) {}

    /** The requests queued for one run, gathered under the state lock. */
    private static final class Triggers {
      private final List<SpanContext> links = new ArrayList<>();
      private int requests;

      void add(SpanContext trigger) {
        requests++;
        if (trigger.isValid() && links.size() < MAX_LINKED_TRIGGERS) {
          links.add(trigger);
        }
      }

      Served peek() {
        return new Served(List.copyOf(links), requests);
      }

      Served drain() {
        var served = peek();
        links.clear();
        requests = 0;
        return served;
      }
    }

    enum RecheckOutcome {
      /** The state was retired under the caller; look the PR up again. */
      RETRY,
      /** No worker was running; the caller starts one. */
      STARTED,
      /** A worker is running; the re-evaluation runs after it and any review it has queued. */
      QUEUED
    }

    DispatchResult onDispatch(ReviewOrchestrator.ReviewRequest req, SpanContext trigger) {
      synchronized (lock) {
        // A finishing worker can retire the state between the map lookup and this
        // lock — reviving it would let two workers run for the same PR.
        if (retired) {
          return new DispatchResult(true, false, 0, false);
        }
        var first = latestRequest == null && onlyWithdrawing;
        if (latestRequest == heldQueued) {
          // The held review that was queued is replaced by this request, and never starts.
          heldQueued = null;
        }
        if (latestRequest == rerunUnstarted) {
          rerunUnstarted = null;
        }
        if (latestRequest != null && latestRequest.isManualTrigger()) {
          replacedCommand = latestRequest;
        }
        latestRequest = req;
        reviewTriggers.add(trigger);
        if (running) {
          if (!first) {
            coalesced++;
          }
          return new DispatchResult(false, false, coalesced, false);
        }
        running = true;
        queuedAtMs = System.currentTimeMillis();
        return new DispatchResult(false, true, 0, false);
      }
    }

    /**
     * Drops the request when {@code coveredHead} is set, the review running now is still of that
     * head and nothing else waits; otherwise dispatches it like any other. The head was read
     * outside this lock, so a review that finished in between leaves the request to run.
     */
    DispatchResult onDispatch(
        ReviewOrchestrator.ReviewRequest req, String coveredHead, SpanContext trigger) {
      synchronized (lock) {
        if (coveredHead != null
            && !retired
            && latestRequest == null
            && reviewingSha != null
            && reviewingSha.equalsIgnoreCase(coveredHead)) {
          serveFromRunningReview(trigger);
          return new DispatchResult(false, false, 0, true);
        }
        return onDispatch(req, trigger);
      }
    }

    /**
     * What {@link #dropQueuedFor} dropped with the queued request.
     *
     * @param mergedCommand the command ({@code /review}, {@code /summary}) that had been replaced
     *     in the queue by the dropped request or by one it replaced, if any: it is run by no review
     *     of its own
     * @param ruledOut whether the dropped request was a held review an event had already ruled out,
     *     which is counted as skipped already
     */
    record DroppedQueued(
        Optional<ReviewOrchestrator.ReviewRequest> mergedCommand, boolean ruledOut) {}

    /**
     * Drops the queued request when it names {@code head}, the commit the review that just ran was
     * of, with what was counted for it: the requests merged into it and the spans they came under.
     * Called by the worker as that review ends, so the queued request is not in hand.
     *
     * @return what was dropped with the request, if one was dropped
     */
    Optional<DroppedQueued> dropQueuedFor(String head) {
      synchronized (lock) {
        var queued = latestRequest;
        if (queued == null || !head.equalsIgnoreCase(queued.commitSha())) {
          return Optional.empty();
        }
        var dropped =
            new DroppedQueued(
                Optional.ofNullable(replacedCommand), queued == heldQueued && heldQueuedRuledOut);
        latestRequest = null;
        replacedCommand = null;
        coalesced = 0;
        reviewTriggers.drain();
        // A held review that is queued can only be the request dropped here, and it is no longer
        // one an event could stop.
        heldQueued = null;
        return Optional.of(dropped);
      }
    }

    /**
     * Dispatches a review {@link DeferredReviews} handed back, and keeps it as the held one that is
     * queued. Not on a state that was retired under the caller: the caller dispatches again on a
     * new state, and a mark left here would let an event that scans the states in between count a
     * review that then runs there.
     */
    DispatchResult onDispatchHeld(ReviewOrchestrator.ReviewRequest req, SpanContext trigger) {
      synchronized (lock) {
        var result = onDispatch(req, trigger);
        if (!result.removeAndRetry()) {
          heldQueued = req;
          heldQueuedRuledOut = false;
        }
        return result;
      }
    }

    /**
     * Dispatches the re-run of an interrupted review, unless a worker has anything but approval
     * withdrawals to do; empty then, with nothing changed.
     */
    Optional<DispatchResult> onDispatchRerun(
        ReviewOrchestrator.ReviewRequest req, SpanContext trigger) {
      synchronized (lock) {
        if (running && !(onlyWithdrawing && latestRequest == null)) {
          return Optional.empty();
        }
        var result = onDispatch(req, trigger);
        if (!result.removeAndRetry()) {
          rerunUnstarted = req;
          rerunRuledOut = false;
        }
        return Optional.of(result);
      }
    }

    /** What the worker finds when it takes a request off the mark of the held review. */
    enum Held {
      /** The request is not the held review that has not started. */
      NO,
      /** It is, and no event ruled its pull request out. */
      YES,
      /** It is, and an event ruled its pull request out: it must not run or be kept again. */
      RULED_OUT
    }

    /**
     * Rules out the held reviews that have not started, queued or in the worker's hand, when they
     * are of the pull request {@code prNumber} of {@code scope} and {@code ofHead} accepts the
     * commit they name.
     *
     * @return a review that is now certain not to run, the queued one when both were stopped (the
     *     one in hand had been replaced by it); empty when there is none, when it started or ended
     *     already, and when an earlier event ruled it out
     */
    Optional<ReviewOrchestrator.ReviewRequest> ruleOutHeld(
        RepoScope scope, int prNumber, Predicate<String> ofHead) {
      synchronized (lock) {
        ReviewOrchestrator.ReviewRequest stopped = null;
        if (!heldInHandRuledOut && isOf(heldInHand, scope, prNumber, ofHead)) {
          heldInHandRuledOut = true;
          stopped = heldInHand;
        }
        if (!heldQueuedRuledOut && isOf(heldQueued, scope, prNumber, ofHead)) {
          heldQueuedRuledOut = true;
          stopped = heldQueued;
        }
        return Optional.ofNullable(stopped);
      }
    }

    /**
     * Rules out the re-run that has not started, when it is of the pull request {@code prNumber} of
     * {@code scope}. The re-run of a command is stopped only by what stops a command, a pause or a
     * closed pull request: the filters never applied to it. {@code reason} is {@code null} for an
     * event that recorded the skip itself.
     *
     * @return the re-run when this call stopped it
     */
    Optional<ReviewOrchestrator.ReviewRequest> ruleOutRerun(
        RepoScope scope, int prNumber, ReviewSkipReason reason) {
      synchronized (lock) {
        if (rerunRuledOut
            || !isOf(rerunUnstarted, scope, prNumber, anyHead -> true)
            || (rerunUnstarted.isManualTrigger()
                && reason != ReviewSkipReason.PAUSED
                && reason != ReviewSkipReason.PULL_REQUEST_CLOSED)) {
          return Optional.empty();
        }
        rerunRuledOut = true;
        return Optional.of(rerunUnstarted);
      }
    }

    private static boolean isOf(
        ReviewOrchestrator.ReviewRequest held,
        RepoScope scope,
        int prNumber,
        Predicate<String> ofHead) {
      return held != null
          && held.prNumber() == prNumber
          && held.scope().equals(scope)
          && ofHead.test(held.commitSha());
    }

    /**
     * Takes {@code req} off the mark of the re-run that has not started, like {@link #leaveHeld}.
     *
     * @return whether an event ruled its pull request out, so that it must not run
     */
    private boolean leaveRerun(ReviewOrchestrator.ReviewRequest req) {
      if (req != rerunUnstarted) {
        return false;
      }
      rerunUnstarted = null;
      return rerunRuledOut;
    }

    /** Whether {@code req}, which the worker has in hand, is a held review not started yet. */
    boolean holdsUnstarted(ReviewOrchestrator.ReviewRequest req) {
      synchronized (lock) {
        return req == heldInHand;
      }
    }

    /**
     * Takes {@code req} off the mark of the held review in the worker's hand, in one step with
     * reading whether an event ruled its pull request out. The worker calls it as the review starts
     * and at every other way a held review ends, so an event either stops the review before this or
     * finds it gone after, and never counts a review that the worker then starts, keeps again or
     * counts itself. The re-run of an interrupted review is asked the same way, and answers {@link
     * Held#NO} when no event ruled it out: it is then kept like any request an event dispatched.
     */
    Held leaveHeld(ReviewOrchestrator.ReviewRequest req) {
      synchronized (lock) {
        if (req != heldInHand) {
          return leaveRerun(req) ? Held.RULED_OUT : Held.NO;
        }
        heldInHand = null;
        return heldInHandRuledOut ? Held.RULED_OUT : Held.YES;
      }
    }

    String reviewingSha() {
      synchronized (lock) {
        return reviewingSha;
      }
    }

    /**
     * Whether a newer request replaces the review that waits for a repository slot, which ends the
     * wait and gives the place in the queue up.
     */
    boolean replacedInSlotWait() {
      synchronized (lock) {
        return latestRequest != null;
      }
    }

    /**
     * Whether an approval withdrawal arrived that has not run yet. It needs no slot and must not
     * wait for one, so the worker steps out of the wait to run it and keeps its place.
     */
    boolean withdrawalDueNow() {
      synchronized (lock) {
        return withdrawalDue;
      }
    }

    /**
     * The approval withdrawal to run now, in the middle of a wait for a repository slot, with the
     * requests it serves; {@code null} when none is owed, or when a newer request replaces the
     * review that waits, since the worker then takes the withdrawal next anyway. The withdrawal
     * stays pending: the review that waits is of a head from before the push, so the worker runs
     * the withdrawal again after it, as it does after any review in flight.
     */
    Next withdrawalDueInSlotWait() {
      synchronized (lock) {
        if (latestRequest != null || !withdrawalDue) {
          return null;
        }
        withdrawalDue = false;
        return new Next(null, null, pendingWithdrawal, withdrawalTriggers.peek());
      }
    }

    /**
     * The approval withdrawal to run now, before the worker goes on with a review it took: one that
     * arrived after the worker took that review. It stays pending, as in {@link
     * #withdrawalDueInSlotWait}, and a newer request does not hold it back, since the review about
     * to start runs either way.
     */
    Next withdrawalDueBeforeReview() {
      synchronized (lock) {
        if (!withdrawalDue) {
          return null;
        }
        withdrawalDue = false;
        return new Next(null, null, pendingWithdrawal, withdrawalTriggers.peek());
      }
    }

    void beginSlotWait(ReviewOrchestrator.ReviewRequest req) {
      synchronized (lock) {
        waitingForSlot = req;
      }
    }

    void endSlotWait() {
      synchronized (lock) {
        waitingForSlot = null;
      }
    }

    ReviewOrchestrator.ReviewRequest waitingForSlot() {
      synchronized (lock) {
        return waitingForSlot;
      }
    }

    void beginReview(String headSha, Span span, Served served) {
      synchronized (lock) {
        reviewingSha = headSha != null ? headSha : "";
        reviewingSpan = span;
        reviewingRequests = served.requests();
        reviewingLinks = served.links().size();
      }
    }

    void endReview() {
      synchronized (lock) {
        reviewingSha = null;
        reviewingSpan = Span.getInvalid();
      }
    }

    /** Counts a covered request on the running review's span and links it (#1263). */
    private void serveFromRunningReview(SpanContext trigger) {
      reviewingRequests++;
      reviewingSpan.setAttribute(REQUESTS, (long) reviewingRequests);
      if (trigger.isValid() && reviewingLinks < MAX_LINKED_TRIGGERS) {
        reviewingSpan.addLink(trigger);
        reviewingLinks++;
      }
    }

    RecheckOutcome onRecheck(CiHoldRevisit.Recheck task, SpanContext trigger) {
      synchronized (lock) {
        if (retired) {
          return RecheckOutcome.RETRY;
        }
        pendingRecheck = task;
        recheckTriggers.add(trigger);
        if (running) {
          return RecheckOutcome.QUEUED;
        }
        running = true;
        queuedAtMs = System.currentTimeMillis();
        return RecheckOutcome.STARTED;
      }
    }

    RecheckOutcome onWithdrawal(ApprovalOnPush.Push task, SpanContext trigger) {
      synchronized (lock) {
        if (retired) {
          return RecheckOutcome.RETRY;
        }
        pendingWithdrawal = task;
        withdrawalDue = true;
        withdrawalTriggers.add(trigger);
        if (running) {
          return RecheckOutcome.QUEUED;
        }
        running = true;
        onlyWithdrawing = true;
        queuedAtMs = System.currentTimeMillis();
        return RecheckOutcome.STARTED;
      }
    }

    /**
     * The queued approval withdrawal, or {@code null} when none waits. A worker that has been told
     * to stop takes only these: a withdrawal is a short call that keeps the bot's approval off a
     * head it did not review, and the in-memory retry it would otherwise fall back to is lost on
     * exit.
     */
    Next takeWithdrawal() {
      synchronized (lock) {
        if (pendingWithdrawal == null) {
          return null;
        }
        var push = pendingWithdrawal;
        pendingWithdrawal = null;
        withdrawalDue = false;
        return new Next(null, null, push, withdrawalTriggers.drain());
      }
    }

    Next takeNext() {
      synchronized (lock) {
        if (pendingWithdrawal != null) {
          return takeWithdrawal();
        }
        onlyWithdrawing = false;
        if (latestRequest == null) {
          var task = pendingRecheck;
          pendingRecheck = null;
          return new Next(null, task, null, recheckTriggers.drain());
        }
        var req = latestRequest;
        latestRequest = null;
        replacedCommand = null;
        if (req == heldQueued) {
          // The mark goes with the review into the worker's hand, ruled out or not.
          heldInHand = req;
          heldInHandRuledOut = heldQueuedRuledOut;
          heldQueued = null;
        }
        var batch = new ReviewBatch(req, coalesced, System.currentTimeMillis() - queuedAtMs);
        coalesced = 0;
        queuedAtMs = System.currentTimeMillis();
        return new Next(batch, null, null, reviewTriggers.drain());
      }
    }

    boolean tryRetireIfIdle() {
      synchronized (lock) {
        if (latestRequest != null || pendingRecheck != null || pendingWithdrawal != null) {
          return false;
        }
        retired = true;
        running = false;
        return true;
      }
    }

    /**
     * Forgets {@code push} when it is still the withdrawal that waits, kept for the run after a
     * review ({@link #withdrawalDueInSlotWait}); a newer push that replaced it stays.
     */
    void forgetWithdrawal(ApprovalOnPush.Push push) {
      synchronized (lock) {
        if (pendingWithdrawal == push) {
          pendingWithdrawal = null;
          withdrawalDue = false;
          withdrawalTriggers.drain();
        }
      }
    }

    /**
     * Puts back a withdrawal whose run an Error ended, for {@link #markRetired} to hand over,
     * unless a withdrawal waits already: that is the run's own push, kept for a run after a review,
     * or a newer push that arrived while the run was under way, which takes its place.
     */
    void putBack(ApprovalOnPush.Push push) {
      synchronized (lock) {
        if (pendingWithdrawal == null) {
          pendingWithdrawal = push;
        }
      }
    }

    /** Retires the state and hands over the approval withdrawal that waited on it, if any. */
    ApprovalOnPush.Push markRetired() {
      synchronized (lock) {
        retired = true;
        running = false;
        var dropped = pendingWithdrawal;
        pendingWithdrawal = null;
        return dropped;
      }
    }
  }
}
