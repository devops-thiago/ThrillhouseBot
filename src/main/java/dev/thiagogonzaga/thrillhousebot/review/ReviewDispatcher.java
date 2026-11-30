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
import dev.thiagogonzaga.thrillhousebot.github.RepoScope;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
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
 * request was paused or the executor refuses it.
 *
 * <p>A manual {@code /review} that arrives while a review is running reads the pull request's head
 * first (#1152). When it is the head under review, the running review already covers it: the
 * command gets a reply and no second run is queued. A moved head, a head the dispatcher cannot
 * read, or a running review whose head is not known yet queues the command as before.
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
  private final Tracer tracer;

  private final ConcurrentHashMap<PrKey, PerPrState> states = new ConcurrentHashMap<>();

  /**
   * How long the worker waits before each further attempt at a withdrawal that did not conclude:
   * three attempts in all, 12 seconds of waiting at most. Each attempt costs what {@link
   * ApprovalOnPush} states: one listing of the reviews, one read of the head when the bot has an
   * approval, one call per approval dismissed. The wait is on the pull request's own worker, a
   * virtual thread, and never while that worker holds a repository slot, so it delays that pull
   * request's queued review and nothing else: a withdrawal that runs right before a review, with
   * the slot held, makes one attempt and leaves the rest to the run after the review.
   */
  static final List<Duration> WITHDRAWAL_RETRY_DELAYS =
      List.of(Duration.ofSeconds(2), Duration.ofSeconds(10));

  /** A wait between two attempts; {@code false} when it was interrupted. */
  interface Pause {
    boolean pause(Duration delay);
  }

  private final OwedWithdrawals owedWithdrawals = new OwedWithdrawals();
  private Pause withdrawalRetryPause = ReviewDispatcher::sleep;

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
      OpenTelemetry openTelemetry) {
    this.reviewExecutor = reviewExecutor;
    this.orchestrator = orchestrator;
    this.autoReviewRateLimiter = autoReviewRateLimiter;
    this.autoReviewSlots = autoReviewSlots;
    this.deferredReviews = deferredReviews;
    this.skipEmitter = skipEmitter;
    this.ciHoldRevisit = ciHoldRevisit;
    this.approvalOnPush = approvalOnPush;
    this.coverage = coverage;
    this.tracer = openTelemetry.getTracer("thrillhousebot");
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
    return enqueue(req);
  }

  /**
   * Queues a review {@link DeferredReviews} handed back, like {@link #dispatch}. Its entry there is
   * left alone, so a request a limit turns away again is counted as the same one.
   *
   * <p>{@link DeferredReviews#handBack} calls this while it updates that entry, so that a newer
   * event cannot be queued in between. Nothing on this path may call into {@link DeferredReviews},
   * and the review must start on another thread, as the executor's tasks do.
   */
  public boolean dispatchDeferred(ReviewOrchestrator.ReviewRequest req) {
    return enqueue(req);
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
    NOT_KEPT,
    /**
     * The last automatic review covered this head, and a withdrawal of the bot's approval is still
     * to conclude for the pull request. Whether the head needs a review depends on what that
     * withdrawal does, so the worker decides once it has concluded: it keeps the review, runs it or
     * records the skip. The caller records nothing.
     */
    AFTER_WITHDRAWAL
  }

  /**
   * Asks the rate window about the automatic review of an event that just arrived, once, and keeps
   * the review to run when the window closes if the window holds back a head its last automatic
   * review did not cover and {@link DeferredReviews} takes it; {@link RateWindowHold#NOT_KEPT} says
   * it did not. An event for the head that review covered needs no review, and says the pull
   * request is back on that head, so a review kept for another head is dropped.
   */
  public RateWindowHold holdForRateWindow(ReviewOrchestrator.ReviewRequest req) {
    var hold = windowHold(req);
    if (coveredHead(hold) && hasHead(req)) {
      deferredReviews.forget(req);
      if (leftToThePendingWithdrawal(req)) {
        return RateWindowHold.AFTER_WITHDRAWAL;
      }
      // No withdrawal is pending, or it concluded just now and may have changed the answer.
      hold = windowHold(req);
    }
    return held(req, hold, deferredReviews::defer);
  }

  /** Whether the window holds the review back because its last review covered this head. */
  private static boolean coveredHead(AutoReviewRateLimiter.Hold hold) {
    return hold.throttled() && hold.reviewDueAt().isEmpty();
  }

  /**
   * Hands a review the rate window would skip as covered to the withdrawal that is still to
   * conclude for its pull request, if there is one. A withdrawal that dismisses the approval of the
   * covered head makes the window forget that head, which comes too late for a skip decided when
   * the event arrived.
   */
  private boolean leftToThePendingWithdrawal(ReviewOrchestrator.ReviewRequest req) {
    var state = states.get(new PrKey(req.owner(), req.repo(), req.prNumber()));
    return state != null && state.leaveToWithdrawal(req);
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

  /** Drops the review a limit held back for the pull request; a newer event ruled it out. */
  public void forgetDeferred(RepoScope scope, int prNumber) {
    deferredReviews.forget(scope, prNumber);
  }

  /**
   * Drops the review a limit held back for the pull request, like {@link #forgetDeferred}, for an
   * event that records no skip of its own.
   *
   * @return whether a review that still waited for the limit was dropped, so the caller counts it
   */
  public boolean dropDeferred(RepoScope scope, int prNumber) {
    return deferredReviews.forgetWaiting(scope, prNumber);
  }

  private boolean enqueue(ReviewOrchestrator.ReviewRequest req) {
    var key = new PrKey(req.owner(), req.repo(), req.prNumber());
    var trigger = Span.current().getSpanContext();
    var coveredHead = req.isManualTrigger() ? headUnderReview(key, req) : null;

    while (true) {
      var state = states.computeIfAbsent(key, ignored -> new PerPrState());
      var result = state.onDispatch(req, coveredHead, trigger);
      if (result.removeAndRetry()) {
        states.remove(key, state);
        continue;
      }
      if (result.covered()) {
        answerCovered(req, coveredHead);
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

      if (result.startWorker()) {
        try {
          reviewExecutor.execute(() -> runSerialized(key, state));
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
      return true;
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
   * itself and takes nothing but a fallback from the event.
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
        } catch (RejectedExecutionException e) {
          log.warn(
              "Failed to queue {} for {}/{} #{} — executor rejected task",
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
      var next = state.takeNext();
      if (next.withdrawal() != null) {
        withdrawApproval(key, state, next);
      } else if (next.recheck() != null) {
        withdrawWhatIsOwed(key, state);
        var task = next.recheck();
        inRunSpan(CI_RECHECK_SPAN, key, task.headSha(), next.served(), () -> recheckCi(task));
      } else {
        withdrawWhatIsOwed(key, state);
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
    if (req.isManualTrigger()) {
      reviewBatch(state, batch, served);
    } else if (!skippedAsThrottled(req)) {
      reviewWithinRepositoryLimit(state, batch, served);
    }
  }

  private boolean skippedAsThrottled(ReviewOrchestrator.ReviewRequest req) {
    // On the worker the request can be older than the head an event deferred while it waited for
    // its turn, so it is put back without displacing that head.
    var hold = held(req, windowHold(req), deferredReviews::requeue);
    if (hold == RateWindowHold.NOT_HELD) {
      return false;
    }
    if (hold == RateWindowHold.NOT_KEPT) {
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
   * Keeps a review the full repository queue turned away, unless a newer head an event kept since
   * waits in its place, and records the skip when {@link DeferredReviews} refuses it.
   */
  private void deferQueueFull(ReviewOrchestrator.ReviewRequest req) {
    if (deferredReviews.requeueFor(req, QUEUE_FULL_RETRY)) {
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
      case QUEUE_FULL -> deferQueueFull(req);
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

  /** Runs the review whose slot is held, unless the rate window now covers it, then frees it. */
  private void reviewHoldingSlot(
      PerPrState state, PerPrState.ReviewBatch batch, PerPrState.Served served) {
    var req = batch.request();
    try {
      if (!skippedAsThrottled(req)) {
        reviewBatch(state, batch, served);
      }
    } finally {
      autoReviewSlots.release(req.installationId(), req.repositoryId());
    }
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
   * Runs the approval withdrawal {@code next} holds to its conclusion, or leaves it owed. It is
   * written down as owed before it runs and struck off only when an attempt concludes, so a failed
   * read, a failed dismissal or a worker that dies in between never drops it. An attempt that does
   * not conclude is made again after each of {@link #WITHDRAWAL_RETRY_DELAYS}; a head that could
   * not be read on the last of them ends in {@link ApprovalOnPush#withdrawWithHeadUnconfirmed}.
   * What is still owed after that is run first by the pull request's next review or CI
   * re-evaluation ({@link #withdrawWhatIsOwed}) and by its next event ({@link
   * #retryOwedWithdrawal}). It never costs the pull request its queued review.
   */
  private void withdrawApproval(PrKey key, PerPrState state, PerPrState.Next next) {
    withdrawApproval(key, state, next, true);
  }

  /**
   * {@link #withdrawApproval(PrKey, PerPrState, PerPrState.Next)}, with one attempt only when
   * {@code again} is {@code false}: no wait, and no dismissal for a head that could not be read.
   */
  private void withdrawApproval(PrKey key, PerPrState state, PerPrState.Next next, boolean again) {
    var push = next.withdrawal();
    var owed = owedWithdrawals.owe(key, push, null);
    inRunSpan(
        APPROVAL_WITHDRAWAL_SPAN,
        key,
        push.headSha(),
        next.served(),
        () -> {
          boolean concluded =
              again ? concluded(push) : attempt(push, approvalOnPush::withdraw) == null;
          // A review skipped as covered while this was pending is decided with what is true now.
          var skipped = state.endWithdrawal();
          if (skipped == null) {
            skipped = owed.skippedAsCovered();
          }
          if (!concluded) {
            owedWithdrawals.owe(key, push, skipped);
            log.warn(
                "The withdrawal of the bot's approval on {}/{} #{} after the event for {} is"
                    + " still owed: it runs again before the pull request's next review and when"
                    + " its next event arrives",
                push.owner(),
                push.repo(),
                push.prNumber(),
                abbreviateSha(push.headSha()));
            return;
          }
          owedWithdrawals.settle(key);
          if (skipped != null) {
            reviewUnlessTheWindowStillHolds(skipped);
          }
        });
  }

  /** Makes the attempts at one withdrawal and says whether one of them concluded it. */
  private boolean concluded(ApprovalOnPush.Push push) {
    var unconcluded = attempt(push, approvalOnPush::withdraw);
    for (var delay : WITHDRAWAL_RETRY_DELAYS) {
      if (unconcluded == null
          || unconcluded == ApprovalOnPush.Unconcluded.REFUSED
          || !withdrawalRetryPause.pause(delay)) {
        return unconcluded == null;
      }
      unconcluded = attempt(push, approvalOnPush::withdraw);
    }
    if (unconcluded == ApprovalOnPush.Unconcluded.HEAD_UNREAD) {
      // The head could not be read on any attempt: the approval is not left to stand on it.
      unconcluded = attempt(push, approvalOnPush::withdrawWithHeadUnconfirmed);
    }
    return unconcluded == null;
  }

  /**
   * One attempt: {@code null} when it concluded the withdrawal, else why it did not. A failure
   * {@link ApprovalOnPush} did not expect counts as one that another attempt now would meet again.
   */
  private static ApprovalOnPush.Unconcluded attempt(
      ApprovalOnPush.Push push, Consumer<ApprovalOnPush.Push> withdrawal) {
    try {
      withdrawal.accept(push);
      return null;
    } catch (ApprovalOnPush.NotConcluded e) {
      recordFailure(e);
      return e.reason();
    } catch (RuntimeException e) {
      recordFailure(e);
      log.warn(
          "Could not withdraw the bot's approval on {}/{} #{} after the push of {} — an approval it"
              + " gave still counts until a later push or review withdraws it",
          push.owner(),
          push.repo(),
          push.prNumber(),
          abbreviateSha(push.headSha()),
          e);
      return ApprovalOnPush.Unconcluded.REFUSED;
    }
  }

  private static boolean sleep(Duration delay) {
    try {
      Thread.sleep(delay);
      return true;
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** Visible for tests: what stands in for the wait between two attempts at a withdrawal. */
  void pauseWithdrawalRetriesWith(Pause pause) {
    withdrawalRetryPause = pause;
  }

  /** Visible for tests: whether a withdrawal is owed for the pull request. */
  boolean owesWithdrawal(String owner, String repo, int prNumber) {
    return owedWithdrawals.owedFor(new PrKey(owner, repo, prNumber)) != null;
  }

  /** Runs the withdrawal owed for the pull request, if one is, before the worker's next work. */
  private void withdrawWhatIsOwed(PrKey key, PerPrState state) {
    var owed = owedWithdrawals.owedFor(key);
    if (owed != null) {
      withdrawApproval(key, state, state.owedWithdrawal(owed.push()));
    }
  }

  /**
   * Queues the withdrawal owed for the pull request, if one is. Called for every event that names
   * the pull request, so a withdrawal that did not conclude is tried again as soon as anything
   * happens there, not only on its next push.
   *
   * @return {@code false} only when one was owed and the executor rejected it
   */
  public boolean retryOwedWithdrawal(String owner, String repo, int prNumber) {
    var owed = owedWithdrawals.owedFor(new PrKey(owner, repo, prNumber));
    return owed == null || dispatchApprovalWithdrawal(owed.push());
  }

  /**
   * Decides again on a review the rate window skipped as covered, now that the withdrawal that was
   * pending has concluded: it is kept for the window's end when its head lost its approval, run
   * when the window closed meanwhile, and recorded as skipped when the head is still covered.
   */
  private void reviewUnlessTheWindowStillHolds(ReviewOrchestrator.ReviewRequest req) {
    if (!skippedAsThrottled(req)) {
      enqueue(req);
    }
  }

  private void reviewBatch(
      PerPrState state, PerPrState.ReviewBatch batch, PerPrState.Served served) {
    var due = state.withdrawalDueBeforeReview();
    if (due != null) {
      // It arrived after the worker took this review: it does not wait for the review to end.
      // One attempt, since a repository slot may be held here; it runs again after the review.
      var req = batch.request();
      withdrawApproval(new PrKey(req.owner(), req.repo(), req.prNumber()), state, due, false);
    }
    logReviewStart(batch.request(), batch.coalesced(), batch.queueWaitMs());
    // The run's span, current here, also serves a /review this review covers (#1263).
    state.beginReview(batch.request().commitSha(), Span.current(), served);
    try {
      var surfaced = orchestrator.review(batch.request());
      if (surfaced && !batch.request().isManualTrigger()) {
        autoReviewRateLimiter.recordCompletion(
            batch.request().owner(),
            batch.request().repo(),
            batch.request().prNumber(),
            batch.request().commitSha());
      }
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
    state.markRetired();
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

    /** Whether the worker is running an approval withdrawal now. */
    private boolean withdrawing;

    /**
     * The review the rate window would have skipped as covered while a withdrawal was pending or
     * running, {@code null} when none. The worker decides on it when that withdrawal concludes.
     */
    private ReviewOrchestrator.ReviewRequest skippedAsCovered;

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
        withdrawing = true;
        return new Next(null, null, pendingWithdrawal, withdrawalTriggers.peek());
      }
    }

    /**
     * The approval withdrawal to run now, right before a review starts: one that arrived after the
     * worker took that review. It stays pending, as in {@link #withdrawalDueInSlotWait}, and a
     * newer request does not hold it back, since the review about to start runs either way.
     */
    Next withdrawalDueBeforeReview() {
      synchronized (lock) {
        if (!withdrawalDue) {
          return null;
        }
        withdrawalDue = false;
        withdrawing = true;
        return new Next(null, null, pendingWithdrawal, withdrawalTriggers.peek());
      }
    }

    /** A withdrawal that is owed from an earlier run, for the worker to run now. */
    Next owedWithdrawal(ApprovalOnPush.Push push) {
      synchronized (lock) {
        withdrawing = true;
        return new Next(null, null, push, new Served(List.of(), 0));
      }
    }

    /**
     * Leaves the decision on a review the rate window would skip as covered to the withdrawal that
     * is pending or running; {@code false} when there is none, so the caller decides.
     */
    boolean leaveToWithdrawal(ReviewOrchestrator.ReviewRequest req) {
      synchronized (lock) {
        if (retired || (pendingWithdrawal == null && !withdrawing)) {
          return false;
        }
        skippedAsCovered = req;
        return true;
      }
    }

    /** Ends a withdrawal's run and hands over the review that was left to it, if any. */
    ReviewOrchestrator.ReviewRequest endWithdrawal() {
      synchronized (lock) {
        withdrawing = false;
        var skipped = skippedAsCovered;
        skippedAsCovered = null;
        return skipped;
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

    Next takeNext() {
      synchronized (lock) {
        if (pendingWithdrawal != null) {
          var push = pendingWithdrawal;
          pendingWithdrawal = null;
          withdrawalDue = false;
          withdrawing = true;
          return new Next(null, null, push, withdrawalTriggers.drain());
        }
        onlyWithdrawing = false;
        if (latestRequest == null) {
          var task = pendingRecheck;
          pendingRecheck = null;
          return new Next(null, task, null, recheckTriggers.drain());
        }
        var req = latestRequest;
        latestRequest = null;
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

    void markRetired() {
      synchronized (lock) {
        retired = true;
        running = false;
      }
    }
  }
}
