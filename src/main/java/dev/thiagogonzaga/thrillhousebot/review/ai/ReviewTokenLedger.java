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

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Per-review accumulator of the tokens the provider reports as actually consumed — input plus
 * output, across every AI call the review makes, retries included — and the enforcement point for
 * the {@code REVIEW_MAX_TOKENS_PER_REVIEW} spend ceiling.
 *
 * <p>Usage is fed by {@link OtelObservabilityListener#onResponse}: the listener correlates each
 * provider response back to its review via the session id that {@link AiReviewService} binds
 * through {@link ReviewSessionContext} before starting a stream, and the langchain4j contract
 * pinned by {@code StreamingChatModelListenerOrderingTest} guarantees the listener's {@code
 * onResponse} runs before the call's own completion handler resolves — so by the time the review
 * path decides whether to make its <em>next</em> call, the previous call's spend is already in the
 * ledger. The one review-path call that never runs under that bind — the blocking finding-verifier
 * call — records its {@code Result}-reported usage directly from {@link
 * FindingVerificationService}, which also gates it on {@link #ceilingReached}.
 *
 * <p>Entries follow an open/record/clear lifecycle keyed by session id: {@link
 * dev.thiagogonzaga.thrillhousebot.review.FindingPipeline} opens the entry before its first call
 * and clears it when the review path is done, and {@link #record} drops usage for a session with no
 * open entry — so a stale provider callback landing after its review finished cannot re-create a
 * row that would never be cleaned up. A stale callback landing <em>during</em> the review (e.g. a
 * timed-out attempt whose response still arrives) is counted: those tokens were billed, which is
 * exactly what the ceiling meters. Counters are {@link LongAdder}s in a {@link ConcurrentHashMap}
 * because parallel map-reduce batches record from concurrent virtual threads.
 *
 * <p>The entry also notes whether one of the review's calls had to run with reasoning disabled
 * (#839): a call whose reasoning tail spent the whole output allowance is repeated with reasoning
 * off, and the posted summary must say so. The note lives here rather than on the response because
 * it is per review, not per call — any batch or the summary can take the step-down — and this is
 * the one per-review record that exists exactly while the calls are made. The review path copies it
 * onto its plan before clearing the entry. A repeat that was stopped because the model wrote its
 * deliberation into the response (#893) is noted too, and counted apart, so the summary can tell a
 * review produced with reasoning off from one whose repeat delivered nothing.
 *
 * <p>An on-request command or a maintainer reply is not a review, but its blocking calls get the
 * same one repeat (#1175), metered and skipped at the same ceiling. Each such run takes its own
 * entry through {@link #openRun} and records its calls' {@code Result}-reported usage directly;
 * those calls are never bound to a session, so the listener does not count them a second time.
 *
 * <p>The entry also holds the model the review's calls were routed to (#43), for the same reason:
 * the route is decided once per review and read by every batch, each on its own thread.
 */
@ApplicationScoped
public class ReviewTokenLedger {

  private final ConcurrentHashMap<Long, Entry> entries = new ConcurrentHashMap<>();
  private final AtomicLong lastRunKey = new AtomicLong();
  private final long maxTokensPerReview;

  /** One review's row: tokens spent so far, and how many calls stepped down and how they ended. */
  private static final class Entry {
    private final LongAdder spent = new LongAdder();
    private final AtomicInteger reasoningStepDowns = new AtomicInteger();
    private final AtomicInteger stoppedRepeats = new AtomicInteger();
    private volatile String routedModel;
  }

  @Inject
  public ReviewTokenLedger(ThrillhouseConfig config) {
    this.maxTokensPerReview = config.review().maxTokensPerReview();
  }

  /** Opens the ledger entry for a review so its calls' usage is accumulated. Idempotent. */
  public void open(long sessionId) {
    entries.computeIfAbsent(sessionId, id -> new Entry());
  }

  /**
   * Opens an entry for a run that is not a review, an on-request command or a maintainer reply, and
   * returns its key. Keys count down from {@code -1}, so they never meet a session's persisted id
   * or the {@link #keyFor} sentinel. The caller clears it when the run is done.
   */
  public long openRun() {
    var key = lastRunKey.decrementAndGet();
    open(key);
    return key;
  }

  /**
   * Adds one call's provider-reported usage to its review's total. Null counts (providers that omit
   * a side of the usage) count as zero; a session with no open entry is ignored (see class doc).
   */
  public void recordUsage(long sessionId, Integer inputTokens, Integer outputTokens) {
    var entry = entries.get(sessionId);
    if (entry == null) {
      return;
    }
    entry.spent.add(
        (inputTokens == null ? 0L : inputTokens) + (outputTokens == null ? 0L : outputTokens));
  }

  /**
   * Notes that one of the review's calls stopped at the response-length cap with no content and was
   * repeated with reasoning disabled (#839). Dropped for a session with no open entry, like {@link
   * #recordUsage}: a note nobody can read must not create a row nobody clears.
   */
  public void recordReasoningStepDown(long sessionId) {
    var entry = entries.get(sessionId);
    if (entry != null) {
      entry.reasoningStepDowns.incrementAndGet();
    }
  }

  /**
   * Notes that a repeat recorded through {@link #recordReasoningStepDown} was stopped because the
   * model wrote its deliberation into the response with no answer begun (#893). Dropped for a
   * session with no open entry, on the same terms.
   */
  public void recordReasoningRepeatStopped(long sessionId) {
    var entry = entries.get(sessionId);
    if (entry != null) {
      entry.stoppedRepeats.incrementAndGet();
    }
  }

  /**
   * How the review's step-downs have gone so far: whether any repeat ran to its end with reasoning
   * disabled, and whether any was stopped. {@link ReasoningStepDown#NONE} for a session with no
   * open entry.
   */
  public ReasoningStepDown reasoningStepDown(long sessionId) {
    var entry = entries.get(sessionId);
    if (entry == null) {
      return ReasoningStepDown.NONE;
    }
    var stopped = entry.stoppedRepeats.get();
    return new ReasoningStepDown(entry.reasoningStepDowns.get() > stopped, stopped > 0);
  }

  /**
   * Routes the review's calls to {@code model} instead of {@code AI_MODEL} (#43). Dropped for a
   * session with no open entry, like {@link #recordUsage}.
   */
  public void routeTo(long sessionId, String model) {
    var entry = entries.get(sessionId);
    if (entry != null) {
      entry.routedModel = model;
    }
  }

  /** The model the review's calls were routed to; empty when they go to {@code AI_MODEL}. */
  public Optional<String> routedModel(long sessionId) {
    var entry = entries.get(sessionId);
    return entry == null ? Optional.empty() : Optional.ofNullable(entry.routedModel);
  }

  /** Total tokens (input + output) recorded for this review so far; 0 when nothing is open. */
  public long tokensSpent(long sessionId) {
    var entry = entries.get(sessionId);
    return entry == null ? 0L : entry.spent.sum();
  }

  /** The configured ceiling in tokens; {@code <= 0} means the ceiling is off. */
  public long ceiling() {
    return maxTokensPerReview;
  }

  /**
   * True when the ceiling is enabled and this review's recorded spend has reached it. "Reached" is
   * {@code >=}: a review that consumed exactly its budget has nothing left to pay the next call
   * with.
   */
  public boolean ceilingReached(long sessionId) {
    return maxTokensPerReview > 0 && tokensSpent(sessionId) >= maxTokensPerReview;
  }

  /**
   * The ledger key for a session: its persisted id, or a sentinel for a session that has none. In
   * production the orchestrator persists the session before the pipeline runs, so the sentinel
   * exists for unpersisted sessions (unit tests, defensive callers) — mapping them here, at the
   * ledger boundary, means no call site ever unboxes the nullable {@code ReviewSession.id} itself.
   */
  public static long keyFor(ReviewSession session) {
    return session.id == null ? Long.MIN_VALUE : session.id;
  }

  /**
   * Refuses the next AI call once the ceiling is reached, logging spent-vs-ceiling and throwing the
   * typed error; a no-op while the ceiling is off or not yet reached.
   */
  public void ensureCallAllowed(long sessionId) {
    if (!ceilingReached(sessionId)) {
      return;
    }
    var spent = tokensSpent(sessionId);
    Log.warnf(
        "AI call for review session %d refused: %d tokens spent >= the %d-token per-review ceiling"
            + " (REVIEW_MAX_TOKENS_PER_REVIEW)",
        sessionId, spent, maxTokensPerReview);
    throw new TokenSpendCeilingExceededException(spent, maxTokensPerReview);
  }

  /** Drops the review's entry. Recording for the session stops until it is opened again. */
  public void clear(long sessionId) {
    entries.remove(sessionId);
  }
}
