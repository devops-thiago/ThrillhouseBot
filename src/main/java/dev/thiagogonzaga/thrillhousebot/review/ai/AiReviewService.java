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

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.service.TokenStream;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.AiPricingConfig.ReasoningConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.dashboard.SessionEventBroadcaster;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineNumbers;
import dev.thiagogonzaga.thrillhousebot.review.ai.AiResponses.ModelLane;
import io.quarkiverse.langchain4j.runtime.aiservice.QuarkusAiServiceTokenStream;
import io.quarkus.logging.Log;
import io.quarkus.qute.TemplateData;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.Serial;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Runs PR reviews with streaming output to the dashboard and automatic retries for transient model
 * failures.
 */
@ApplicationScoped
public class AiReviewService {

  private static final int STREAM_TAIL_CHARS = 2_000;
  private static final long STREAM_FLUSH_INTERVAL_MS = 250;
  private static final int STREAM_FLUSH_MIN_CHARS = 512;

  /** The ceiling of the retry schedule, and the whole wait after a provider throttle (#838). */
  private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

  private static final int TOO_MANY_REQUESTS = 429;

  private static final int FIRST_SERVER_ERROR = 500;

  /**
   * How many attempts of one logical call may end at the streaming deadline (#862): the first and
   * one repeat. Every other transient failure keeps the whole {@code max-ai-retries} budget. A
   * timed-out attempt is the most expensive failure the loop can have — it spends {@code
   * ai-timeout-seconds} in full, 15 minutes in production, and the review holds its pull request's
   * place in the dispatcher throughout — and it is the failure least likely to go away on a repeat,
   * because a prompt the model did not finish in 15 minutes is the same prompt on the next attempt.
   * Production saw one 503-file pull request spend 20 such attempts in a day. The repeat is kept
   * because a first token that never arrived can also be the provider queueing the request, which
   * the next attempt need not repeat; at the five retries shipped then the ceiling was 75 minutes
   * of waiting per call, and it is 30 now.
   */
  private static final int MAX_TIMED_OUT_ATTEMPTS = 2;

  /** Wording of Ollama cloud's refusal when no concurrent request slot freed in time (#838). */
  private static final String CONCURRENT_SLOT_REFUSAL = "concurrent request slot";

  /** Dashboard reason for the one repeat at a lower reasoning effort (#839, #1169). */
  static final String REASONING_STEP_DOWN_REASON =
      "Model spent its output allowance reasoning and returned no content; repeating the call"
          + " at a lower reasoning effort";

  private final PrReviewer prReviewer;
  private final PrSummarizer prSummarizer;
  private final ReviewResponseParser parser;
  private final ThrillhouseConfig config;

  private final SessionEventBroadcaster broadcaster;

  private final ReviewTokenLedger tokenLedger;

  private final ModelCallGate callGate;

  private final ResponseCaps responseCaps;

  private final ResponseRepairService repairService;

  @Inject
  public AiReviewService(
      PrReviewer prReviewer,
      PrSummarizer prSummarizer,
      ReviewResponseParser parser,
      ThrillhouseConfig config,
      SessionEventBroadcaster broadcaster,
      ReviewTokenLedger tokenLedger,
      ModelCallGate callGate,
      ResponseCaps responseCaps,
      ResponseRepairService repairService) {
    this.prReviewer = prReviewer;
    this.prSummarizer = prSummarizer;
    this.parser = parser;
    this.config = config;
    this.broadcaster = broadcaster;
    this.tokenLedger = tokenLedger;
    this.callGate = callGate;
    this.responseCaps = responseCaps;
    this.repairService = repairService;
  }

  /**
   * Single-call review (normal-size PRs): streams tokens to the dashboard as they arrive. Once the
   * call answers, the review moves on to checking its findings, which the dashboard is told (#66).
   */
  public ReviewResponse review(ReviewSession session, PromptInputs inputs) {
    var response =
        runWithRetries(
            session, () -> reviewStream(inputs), true, ModelLane.ACTIVE, routedModel(session));
    broadcaster.broadcast(
        SessionEventBroadcaster.SessionEvent.phase(
            session, SessionEventBroadcaster.SessionEvent.Phase.VERIFY));
    return response;
  }

  /**
   * Reviews one batch of a large, multi-call PR. Runs blocking on the caller's thread (map-reduce
   * fans batches out on virtual threads) — no per-token dashboard stream (the live feed would
   * interleave several batches) — and emits a {@code batch index/count} progress event instead. The
   * same retry/timeout scaffolding applies; only the findings of the returned response are used by
   * the caller (PR-level summary comes from the final summary call).
   */
  public ReviewResponse reviewBatch(
      ReviewSession session, PromptInputs inputs, int batchIndex, int batchCount) {
    broadcaster.broadcast(
        SessionEventBroadcaster.SessionEvent.batch(session, batchIndex, batchCount));
    return runWithRetries(
        session, () -> reviewStream(inputs), false, ModelLane.ACTIVE, routedModel(session));
  }

  /**
   * The summary call every review ends with, on both lanes (#664): rolls the verified findings up
   * into the PR-level summary object. Blocking, no token stream; only the returned response's
   * summary is used (its findings list is empty, and previous-finding statuses come from the review
   * calls, which saw the diff). Runs on the {@code concise} named model — the response is one
   * fixed-shape object, so it carries the concise cap rather than the batch review's response
   * allowance. That binding is declared here as the call's {@link ModelLane} and travels to the
   * truncation site, so a cut summary states {@code REVIEW_CONCISE_MAX_OUTPUT_TOKENS} from the
   * outset instead of being raised with the active model's wording and re-marked afterwards (#581).
   * The same lane selects {@link ReviewResponseParser#parseSummary}, which reads a response that
   * omits the findings node or the summary object around its fields (#850).
   */
  public ReviewResponse summarize(ReviewSession session, SummaryInputs inputs) {
    broadcaster.broadcast(
        SessionEventBroadcaster.SessionEvent.phase(
            session, SessionEventBroadcaster.SessionEvent.Phase.SUMMARIZE));
    return runWithRetries(
        session,
        () ->
            prSummarizer.summarizeStream(
                inputs.prContext(),
                inputs.findings(),
                inputs.changedFiles(),
                inputs.previousFindings(),
                inputs.repoInstructions()),
        false,
        ModelLane.CONCISE,
        null);
  }

  private TokenStream reviewStream(PromptInputs inputs) {
    return prReviewer.reviewStream(inputs);
  }

  /**
   * Runs one logical AI call: the transient-failure retry loop at the configured effort, and — once
   * — the same loop again at a lower effort when the first pass ends in a length stop that produced
   * no content at all (#839). The lower effort is {@code low} when reasoning is enabled (#1173),
   * and the lane's own effort ({@code low} unless configured) when it is off in config and the
   * provider default reasoned the cap away (#1169); {@link ReasoningRepeat#effortFor} decides.
   *
   * <p>A length stop comes in two shapes that the retry loop must tell apart. With content, the
   * answer itself outgrew the cap: the identical call would be cut identically, so it is not
   * retried and the salvage path keeps what was produced. With no content, the model never began
   * the answer — the reasoning tail spent the whole output allowance, which is a variable-length
   * thing that the identical call may or may not repeat, and that a call without reasoning cannot.
   * Production saw three reviews in a row fail that way at {@code max}, each billed for the full
   * cap and delivering nothing. The repeat goes straight down to {@code low} rather than one tier
   * down: on the provider where this was measured the tiers barely move the reasoning length, so a
   * tier down burns the cap a second time. Not to {@code none}, which {@code glm-5.3-flash} ignores
   * (#1173), unless {@code AI_REASONING_REPEAT_EFFORT} asks for it. The step-down is per call — the
   * configured effort is not touched, the next call sends it again — and it is noted on the
   * review's ledger entry so the posted summary discloses that the review ran with less reasoning.
   * A repeat that also stops at the cap propagates as before, so the cap is hit at most twice per
   * logical call; a transient failure on either pass keeps the ordinary {@code max-ai-retries}
   * budget, because a provider error on the repeat is the same kind of failure it is on any other
   * call and is retried on the same terms.
   *
   * <p>The premise holds only where the provider keeps reasoning in its own channel. A model that
   * writes its deliberation into the response once reasoning is disabled makes the repeat the same
   * call at the same price (#893), so a repeat at {@code none} is watched by an {@link
   * InlinedDeliberationGuard}: content that runs its bound with no answer begun stops the repeat
   * there, and the call fails with the first call's truncation, whose report states what the repeat
   * showed. That is noted on the ledger apart from a repeat that ran, so the posted summary says
   * which one happened.
   *
   * <p>A repeat at any other tier keeps its reasoning in the provider's channel and is not watched.
   *
   * <p>The repeat's effort is set as the {@link ReasoningRepeat#override} on the thread that starts
   * its calls (see {@link #streamOnce}); {@link ReasoningStepDownStreamingModel} reads it and sends
   * that {@code reasoning_effort} on those calls alone.
   *
   * <p>The timed-out attempts are counted here rather than inside the loop, so the bound of {@link
   * #MAX_TIMED_OUT_ATTEMPTS} is on the logical call and both passes share it (#862). A call that
   * already waited out one deadline before its length stop has one attempt left to wait out
   * another, whether or not reasoning is still on for it.
   */
  private ReviewResponse runWithRetries(
      ReviewSession session,
      Supplier<TokenStream> streamFactory,
      boolean broadcastTokens,
      ModelLane lane,
      String firstModel) {
    var call =
        new Call(
            streamFactory,
            broadcastTokens,
            lane,
            new TimeoutBudget(),
            new CallModel(firstModel, fallbackModel()));
    try {
      return attemptWithRetries(session, call, null);
    } catch (AiResponseTruncatedException e) {
      var effort = repeatEffort(e, lane);
      if (effort.isEmpty()) {
        throw e;
      }
      Log.warnf(
          "AI review for session %d stopped at its response-length cap with no content at"
              + " reasoning_effort=%s (%s): the reasoning tail spent the whole output allowance,"
              + " so the call is repeated once at reasoning_effort=%s%s",
          session.id,
          ReasoningRepeat.firstEffort(config, lane == ModelLane.CONCISE),
          describeUsage(e),
          effort.get(),
          ReasoningRepeat.enableHint(config));
      tokenLedger.recordReasoningStepDown(ReviewTokenLedger.keyFor(session));
      broadcaster.broadcast(
          SessionEventBroadcaster.SessionEvent.retry(
              session, 1, config.review().maxAiRetries(), REASONING_STEP_DOWN_REASON));
      return repeatAtLowerEffort(session, call, e, effort.get());
    }
  }

  /**
   * The model the review was routed to (#43), or {@code null} for {@code AI_MODEL}. Read only by
   * {@link #review} and {@link #reviewBatch}, which pass it to {@link #runWithRetries} as the first
   * model; every other call passes {@code null}, so routing follows the call, not the lane or the
   * ledger entry's lifetime.
   */
  private String routedModel(ReviewSession session) {
    return tokenLedger.routedModel(ReviewTokenLedger.keyFor(session)).orElse(null);
  }

  private String fallbackModel() {
    return config.ai().routing().fallbackModel().filter(m -> !m.isBlank()).orElse(null);
  }

  /**
   * The step-down's one repeat. A repeat its {@link InlinedDeliberationGuard} stopped fails the
   * call with {@code firstStop} — the call that was billed at the cap — carrying what the repeat
   * showed, so every surface that reports the truncation states both (#893). Nothing else about the
   * repeat's outcome changes: an answer is the call's, and any other failure propagates as before.
   */
  private ReviewResponse repeatAtLowerEffort(
      ReviewSession session, Call call, AiResponseTruncatedException firstStop, String effort) {
    try {
      return attemptWithRetries(session, call, effort);
    } catch (InlinedDeliberationGuard.Stopped stopped) {
      tokenLedger.recordReasoningRepeatStopped(ReviewTokenLedger.keyFor(session));
      var report = firstStop.report().withInlinedDeliberation(stopped.chars());
      Log.warnf(
          "AI review for session %d: the repeat with reasoning disabled wrote %d characters of"
              + " deliberation into its response with no answer begun, so it was stopped instead"
              + " of billed the cap a second time; this model does not move its reasoning out of"
              + " the output allowance when reasoning is disabled",
          session.id, stopped.chars());
      throw new AiResponseTruncatedException(
          "Model stopped on a length limit (finish_reason=length) with no content, and the"
              + " repeat with reasoning disabled wrote its deliberation into the response"
              + " instead. "
              + report.describe(TruncationReport.PLAIN),
          firstStop.partialBody(),
          report);
    }
  }

  /**
   * The effort a no-content length stop's one repeat goes out at, when there is a repeat to make.
   * Empty for a stop with content (the answer was too long — the salvage path's case, never
   * retried) and when {@link ReasoningRepeat#effortFor} is empty because there is no lower effort
   * to repeat at, as for a lane already at {@code low} or {@code none} with reasoning enabled;
   * otherwise the effort it returns, which is the {@code none} tier only when configured. The lane
   * matters because the concise lane resolves its own effort (#567).
   */
  private Optional<String> repeatEffort(AiResponseTruncatedException e, ModelLane lane) {
    if (!"".equals(e.partialBody())) {
      return Optional.empty();
    }
    return ReasoningRepeat.effortFor(config, lane == ModelLane.CONCISE);
  }

  /**
   * The figures the step-down log states — the licensed cap and what the provider billed, never the
   * model's text. The same figures the truncation's own message carries (#895).
   */
  private static String describeUsage(AiResponseTruncatedException e) {
    return e.report().figures(TruncationReport.PLAIN);
  }

  /**
   * What stays the same across one logical call's attempts and its lower-effort repeat: the
   * prompt's stream, whether tokens are broadcast, the lane, the shared timeout budget and the
   * model the attempts go to.
   */
  private record Call(
      Supplier<TokenStream> streamFactory,
      boolean broadcastTokens,
      ModelLane lane,
      TimeoutBudget timeouts,
      CallModel model) {}

  private ReviewResponse attemptWithRetries(
      ReviewSession session, Call call, String reasoningEffort) {
    var lane = call.lane();
    var model = call.model();
    var maxAttempts = config.review().maxAiRetries();
    RuntimeException lastFailure = null;
    var fellBack = false;

    for (var attempt = 1; attempt <= maxAttempts; attempt++) {
      // Spend-ceiling gate, before EVERY attempt: a retry is a fresh billed call, and the previous
      // attempt's usage is already in the ledger by the time we get here (the observability
      // listener's onResponse runs before the completion handler resolves the stream future — see
      // StreamingChatModelListenerOrderingTest). Deliberately outside the try below, so the typed
      // refusal propagates instead of being mistaken for one more transient failure to retry.
      tokenLedger.ensureCallAllowed(ReviewTokenLedger.keyFor(session));
      if (attempt > 1) {
        waitBeforeRetry(session, attempt, maxAttempts, lastFailure, fellBack);
      }

      try {
        var answer =
            streamOnce(
                session,
                call.streamFactory(),
                attempt,
                call.broadcastTokens(),
                lane,
                reasoningEffort,
                model.current());
        return lane == ModelLane.CONCISE
            ? withReadFileSummaries(session, answer)
            : answer.response();
      } catch (AiResponseTruncatedException e) {
        // Deterministic: the next attempt sends the identical prompt against the identical cap and
        // is cut at the identical point. Retrying only bills the same failure again. The one
        // repeat that changes the call — a lower effort after a no-content stop (#839) — is decided
        // by runWithRetries around this loop, not here.
        Log.warnf(
            "AI review attempt %d/%d for session %d hit the response-length cap; not retrying"
                + " (identical call would truncate identically)",
            attempt, maxAttempts, session.id);
        throw e;
      } catch (InlinedDeliberationGuard.Stopped e) {
        // Deterministic too (#893): the model writes its deliberation into the response with
        // reasoning off, so another attempt would bill the same prose again.
        Log.warnf(
            "AI review attempt %d/%d for session %d was stopped with no answer begun; not"
                + " retrying (the identical call would deliberate identically)",
            attempt, maxAttempts, session.id);
        throw e;
      } catch (RuntimeException e) {
        failIfApiKeyRejected(session, attempt, maxAttempts, e);
        failIfContextWindowExceeded(session, attempt, maxAttempts, e);
        var repaired = repaired(session, attempt, maxAttempts, lane, e);
        if (repaired.isPresent()) {
          return repaired.get();
        }
        lastFailure = e;
        Log.warnf(
            e, "AI review attempt %d/%d failed for session %d", attempt, maxAttempts, session.id);
        broadcaster.broadcast(
            SessionEventBroadcaster.SessionEvent.streamFailed(
                session, attempt, maxAttempts, sanitize(e)));
        failIfTimeoutBudgetSpent(session, attempt, maxAttempts, e, call.timeouts());
        fellBack = attempt < maxAttempts && fellBackOn(session, attempt, maxAttempts, model, e);
      }
    }

    throw new AiReviewException(
        "AI review failed after " + maxAttempts + " attempts", maxAttempts, lastFailure);
  }

  /**
   * Announces attempt {@code attempt} and waits before it. The first attempt on the fallback model
   * goes to other capacity, so a throttle on the previous model is no reason to wait out the
   * throttle ceiling before it.
   */
  private void waitBeforeRetry(
      ReviewSession session,
      int attempt,
      int maxAttempts,
      RuntimeException lastFailure,
      boolean fellBack) {
    broadcaster.broadcast(
        SessionEventBroadcaster.SessionEvent.retry(
            session, attempt, maxAttempts, retryFailureReason(lastFailure)));
    sleep(
        fellBack ? backoffDelay(attempt) : retryDelay(session, attempt, maxAttempts, lastFailure));
  }

  /**
   * Moves the call's remaining attempts to the fallback model when {@code failure} is a provider
   * error or a rate limit and the call is not already there (#43). Returns whether it moved.
   */
  private static boolean fellBackOn(
      ReviewSession session,
      int attempt,
      int maxAttempts,
      CallModel model,
      RuntimeException failure) {
    if (!isProviderFailure(failure) || !model.fallBack()) {
      return false;
    }
    Log.warnf(
        "AI review attempt %d/%d for session %d failed with a provider error or rate limit; the"
            + " remaining attempts go to the fallback model %s (AI_FALLBACK_MODEL)",
        attempt, maxAttempts, session.id, model.current());
    return true;
  }

  /**
   * The model one logical call's attempts go to (#43): {@code null} for the lane's configured
   * model, or the routed model, until a provider failure moves it to the fallback model, where it
   * stays for the rest of the call, the lower-effort repeat included. Not thread safe, like {@link
   * TimeoutBudget}: one call's attempts run one after another on a single thread.
   */
  private static final class CallModel {

    private String current;
    private final String fallback;

    CallModel(String first, String fallback) {
      this.current = first;
      this.fallback = fallback;
    }

    String current() {
      return current;
    }

    /** Moves to the fallback model; false when there is none or the call is already on it. */
    boolean fallBack() {
      if (fallback == null || fallback.equals(current)) {
        return false;
      }
      current = fallback;
      return true;
    }
  }

  /**
   * Ends the call when {@code failure} is the provider rejecting the API key (#1329): the next
   * attempt, and the fallback model, would send the same key. No wait and no retry event. Returns
   * for every other failure.
   */
  private static void failIfApiKeyRejected(
      ReviewSession session, int attempt, int maxAttempts, RuntimeException failure) {
    var rejection = AiApiKeyRejectedException.classify(failure);
    if (rejection.isPresent()) {
      Log.errorf(
          "AI review attempt %d/%d for session %d failed: %s; not retrying (every attempt sends"
              + " the same key)",
          attempt, maxAttempts, session.id, rejection.get().getMessage());
      throw rejection.get();
    }
  }

  /**
   * Ends the call when {@code failure} is the provider rejecting the request for exceeding the
   * model's context window. Deterministic like a truncation: the identical request against the
   * identical window is rejected identically, and every attempt here is a fresh full-price call
   * (#622). Returns for every other failure.
   */
  private static void failIfContextWindowExceeded(
      ReviewSession session, int attempt, int maxAttempts, RuntimeException failure) {
    var rejection = AiContextWindowExceededException.classify(failure);
    if (rejection.isPresent()) {
      Log.warnf(
          "AI review attempt %d/%d for session %d was rejected for exceeding the model's"
              + " context window; not retrying (an identical request would be rejected"
              + " identically)",
          attempt, maxAttempts, session.id);
      throw rejection.get();
    }
  }

  /**
   * The answer of one repair call (#1079) when {@code failure} is the parser refusing a non-blank
   * answer: only that answer, the parser's error and the response contract are sent, and the result
   * is read by the lane's parser. Empty for every other failure (a timeout, a provider error, a
   * throttle, an empty answer; a length stop never reaches here), while the step is off, and
   * whenever the repair fails, so the full retry runs exactly as before. A repaired summary answer
   * goes through the same {@code file_summaries} re-ask as one the parser accepted. It runs after
   * the attempt returned its {@link ModelCallGate} slot, and the repair call takes a slot of its
   * own.
   */
  private Optional<ReviewResponse> repaired(
      ReviewSession session,
      int attempt,
      int maxAttempts,
      ModelLane lane,
      RuntimeException failure) {
    var malformed = Throwables.findCause(failure, MalformedAnswer.class);
    if (malformed.isEmpty() || malformed.get().body().isBlank() || !repairService.enabled()) {
      return Optional.empty();
    }
    // The step may still decline (the spend ceiling) or fail; it logs its own outcome.
    Log.warnf(
        "AI review attempt %d/%d for session %d returned an answer that is not review JSON (%s);"
            + " handing it to the repair step before a full retry",
        attempt, maxAttempts, session.id, malformed.get().getMessage());
    return repairService
        .repair(
            ReviewTokenLedger.keyFor(session),
            lane,
            malformed.get().body(),
            malformed.get().parseFailure())
        .map(
            repair ->
                lane == ModelLane.CONCISE
                    ? withReadFileSummaries(session, new Answer(repair.response(), repair.body()))
                    : repair.response());
  }

  /**
   * The summary answer, with its file summaries read by one re-ask for that field alone when the
   * answer wrote {@code file_summaries} as a string the parser read no entry from (#1079); the
   * answer as parsed whenever it has file summaries, or the re-ask returns none.
   */
  private ReviewResponse withReadFileSummaries(ReviewSession session, Answer answer) {
    var response = answer.response();
    var summary = response.summary();
    if (summary == null || !summary.fileSummaries().isEmpty()) {
      return response;
    }
    return parser
        .unreadFileSummaries(answer.body())
        .flatMap(text -> repairService.fileSummaries(ReviewTokenLedger.keyFor(session), text))
        .map(
            rows ->
                new ReviewResponse(
                    response.findings(),
                    response.previousFindingsStatus(),
                    summary.withFileSummaries(rows)))
        .orElse(response);
  }

  /** One attempt's parsed answer and the text it was read from. */
  private record Answer(ReviewResponse response, String body) {}

  /**
   * The parser's refusal of an answer, carrying the answer so one repair call can reshape it
   * (#1079). Its message is the parser's own, so every surface that reported the refusal reads as
   * before.
   */
  static final class MalformedAnswer extends IllegalArgumentException {

    @Serial private static final long serialVersionUID = 1L;

    private final String body;

    private final IllegalArgumentException parseFailure;

    MalformedAnswer(IllegalArgumentException parseFailure, String body) {
      super(parseFailure.getMessage(), parseFailure);
      this.body = body;
      this.parseFailure = parseFailure;
    }

    String body() {
      return body;
    }

    /** The parser's own exception, whose cause carries the JSON parser's detail. */
    IllegalArgumentException parseFailure() {
      return parseFailure;
    }
  }

  /**
   * Ends the call when this failure is the streaming deadline and the call has no timed-out attempt
   * left (#862), after the attempt has been logged and broadcast like any other transient failure.
   * Returns for every other failure, and for a timeout the call may still repeat.
   *
   * <p>Only the client-side deadline counts. A call that found no free model call slot (#838) was
   * never sent, and a timeout the provider itself reports arrives as a stream error; both are
   * ordinary transient failures and keep the ordinary budget.
   *
   * @throws AiReviewTimeoutException naming the attempts made and the wall clock they spent, when
   *     the bound is reached
   */
  private static void failIfTimeoutBudgetSpent(
      ReviewSession session,
      int attempt,
      int maxAttempts,
      RuntimeException failure,
      TimeoutBudget timeouts) {
    if (!(failure instanceof AiReviewTimeoutException timeout)
        || !timeouts.spend(timeout.waited())) {
      return;
    }
    Log.warnf(
        "AI review attempt %d/%d for session %d timed out after %s; that is the last of the %d"
            + " timed-out attempts one call may have (%s of waiting in all), so the call fails"
            + " here instead of spending its remaining attempts on a request that already did not"
            + " finish inside the deadline",
        attempt,
        maxAttempts,
        session.id,
        timeout.waited(),
        MAX_TIMED_OUT_ATTEMPTS,
        timeouts.waited());
    throw new AiReviewTimeoutException(
        "AI review failed after "
            + attempt
            + " attempts, "
            + timeouts.timedOut()
            + " of which timed out",
        attempt,
        timeouts.waited(),
        timeout);
  }

  /**
   * The timed-out attempts of one logical call and the wall clock they spent (#862). Not thread
   * safe by design: one logical call runs its attempts one after another on a single thread, and
   * parallel batches each run their own call with a budget of their own.
   */
  private static final class TimeoutBudget {

    private int timedOut;
    private Duration waited = Duration.ZERO;

    /** Records a timed-out attempt and reports whether the call has none left. */
    boolean spend(Duration wait) {
      timedOut++;
      waited = waited.plus(wait);
      return timedOut >= MAX_TIMED_OUT_ATTEMPTS;
    }

    int timedOut() {
      return timedOut;
    }

    Duration waited() {
      return waited;
    }
  }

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
   * files. The assembler sets the whole pull request's, which is the largest any batch of it can
   * get and what the budget planner sizes the shared overhead from; the pipeline swaps in each
   * batch's own. {@code null} reads as {@link PrReviewPrompts#SYSTEM}.
   *
   * <p>{@code linkedIssues} is the unfenced linked-issue section (#58) both calls already carry
   * inside their guidance, kept apart as well so the summary's {@code Linked issue #N} entries can
   * be checked against the issues actually linked (#923). {@code null} reads as {@code ""}.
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
      String linkedIssues) {

    public PromptInputs {
      reviewSystemPrompt = reviewSystemPrompt == null ? PrReviewPrompts.SYSTEM : reviewSystemPrompt;
      linkedIssues = linkedIssues == null ? "" : linkedIssues;
    }

    /**
     * Starts inputs with every section empty and the monolithic system prompt, every dimension
     * included: no linked-issue section, and no summary-call guidance, so no label section, diagram
     * request or repository instructions reach the summary call. All ten components are strings, so
     * none is an argument here and each section is set by name.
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
          .linkedIssues(linkedIssues);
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
            linkedIssues);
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

  /**
   * The prompt sections for the final summary call, pre-escaped for templating: the
   * already-computed findings to roll up, the changed-files overview, and the PR-level context.
   */
  public record SummaryInputs(
      String prContext,
      String findings,
      String changedFiles,
      String previousFindings,
      String repoInstructions) {}

  /**
   * One attempt, holding a {@link ModelCallGate} slot from before the stream opens until the
   * attempt ends (#838). The wait comes before the session binding and the stream factory, so a
   * call that finds no slot is never sent and binds nothing; that failure is an ordinary transient
   * one and is retried on the usual terms.
   *
   * <p>The slot is returned when the attempt returns, not when the provider's stream reports its
   * end. On success and on a stream error those are the same moment, because the attempt waits for
   * the handler. On a timeout or an interrupt the attempt cancels the stream first, which closes
   * the connection and frees the provider's slot with it, and only then returns the local one. A
   * stream with no handle to cancel (a runtime other than Quarkus', or one that never started
   * streaming) can run on after the attempt until the HTTP client's {@code AI_TIMEOUT} ends it, so
   * the ceiling can be overshot by that stream for that long. Holding the slot until the handler
   * fires instead would lose it for good whenever a cancelled stream never reports back, and at a
   * ceiling of 1 that stops every model call in the process; a bounded overshoot is the lesser
   * failure.
   */
  private Answer streamOnce(
      ReviewSession session,
      Supplier<TokenStream> streamFactory,
      int attempt,
      boolean broadcastTokens,
      ModelLane lane,
      String reasoningEffort,
      String model) {
    try (var _ = callGate.acquire("AI review call for session " + session.id)) {
      return streamInSlot(
          session, streamFactory, attempt, broadcastTokens, lane, reasoningEffort, model);
    }
  }

  private Answer streamInSlot(
      ReviewSession session,
      Supplier<TokenStream> streamFactory,
      int attempt,
      boolean broadcastTokens,
      ModelLane lane,
      String reasoningEffort,
      String model) {
    var result = new CompletableFuture<Answer>();
    var buffer = new StreamBuffer();
    var chunkCount = new AtomicInteger();
    var lastFlushNanos = new AtomicLong(System.nanoTime());
    var cancelled = new AtomicBoolean(false);
    // Only the step-down's repeat is watched for deliberation written into the response (#893);
    // a call at the configured effort streams exactly as before.
    var deliberationGuard =
        ReasoningConfig.EFFORT_NONE.equals(reasoningEffort) ? new InlinedDeliberationGuard() : null;

    var reasoning = new ReasoningFeed(session, attempt, broadcastTokens);

    // The reasoning still pending goes out ahead of the output that follows it.
    Runnable flushStream =
        broadcastTokens
            ? () -> {
              reasoning.flush();
              flushPendingStream(session, buffer, chunkCount, attempt, lastFlushNanos);
            }
            : () -> {};

    // The binding travels on this thread into the model's chat call, where the observability
    // listener reads the session off it; the step-down model reads the reasoning override (#839)
    // and the model override (#43) the same way. All run before the stream returns, on this same
    // thread.
    ReviewSessionContext.bind(session.id, attempt);
    var callId = ReviewSessionContext.currentCallId();
    var deadline = streamTimeout();
    TokenStream stream = null;
    try {
      try (var _ = ReasoningRepeat.override(reasoningEffort);
          var _ = ModelOverride.override(model)) {
        stream = streamFactory.get();
        reasoning.attach(stream, cancelled);

        stream
            .onPartialResponse(
                token -> {
                  handlePartialToken(token, buffer, flushStream, cancelled, lastFlushNanos);
                  stopOnInlinedDeliberation(deliberationGuard, buffer, result, cancelled);
                })
            .onCompleteResponse(
                response ->
                    handleCompleteResponse(response, result, buffer, flushStream, cancelled, lane))
            // langchain4j requires exactly one of onError/ignoreErrors; start() rejects both.
            .onError(error -> handleStreamError(error, result, flushStream, cancelled))
            .start();
      }

      return result.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      cancelled.set(true);
      cancelStream(stream, session.id, attempt);
      flushStream.run();
      // Typed apart from the other transient failures: the retry loop bounds how many attempts of
      // one call may spend the deadline, and it needs the wait this one spent to say so (#862).
      throw new AiReviewTimeoutException("AI review timed out after " + deadline, 1, deadline, e);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof InlinedDeliberationGuard.Stopped) {
        // The guard ended the attempt, not the provider: close the connection so the model stops
        // generating billed deliberation, exactly as an abandoned stream is closed on a timeout.
        cancelStream(stream, session.id, attempt);
        flushStream.run();
      }
      throw asAiReviewException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      cancelled.set(true);
      cancelStream(stream, session.id, attempt);
      throw new AiReviewException("AI review interrupted", 1, e);
    } finally {
      cancelled.set(true);
      // Invalidate this call only — parallel map-reduce batches share the session id and must
      // keep their own in-flight callIds active. Safe on success: langchain4j notifies
      // ChatModelListener.onResponse before completing the handler that resolves the future.
      ReviewSessionContext.invalidate(session.id, callId);
      ReviewSessionContext.clear();
    }
  }

  private static void handlePartialToken(
      String token,
      StreamBuffer buffer,
      Runnable flushStream,
      AtomicBoolean cancelled,
      AtomicLong lastFlushNanos) {
    if (cancelled.get()) {
      return;
    }
    var pendingChars = buffer.append(token);
    if (pendingChars >= STREAM_FLUSH_MIN_CHARS) {
      flushStream.run();
      return;
    }
    var elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastFlushNanos.get());
    if (elapsedMs >= STREAM_FLUSH_INTERVAL_MS) {
      flushStream.run();
    }
  }

  /**
   * Stops the step-down's repeat once its {@link InlinedDeliberationGuard} finds deliberation with
   * no answer begun (#893). A no-op for every other call ({@code guard} is null) and once the guard
   * has decided. An attempt that already ended adds nothing to the buffer, and completing its
   * settled result again changes nothing. The stream itself is cancelled by the waiting thread,
   * which holds its handle.
   */
  private static void stopOnInlinedDeliberation(
      InlinedDeliberationGuard guard,
      StreamBuffer buffer,
      CompletableFuture<Answer> result,
      AtomicBoolean cancelled) {
    // Checked before the buffer is read: the guard decides once, and a snapshot of the whole
    // buffer on every later token would cost a copy per token for the rest of a long response.
    if (guard == null || guard.decided()) {
      return;
    }
    var stoppedAt = guard.check(buffer.textOnceAtLeast(InlinedDeliberationGuard.BOUND_CHARS));
    if (stoppedAt.isPresent()) {
      cancelled.set(true);
      result.completeExceptionally(new InlinedDeliberationGuard.Stopped(stoppedAt.getAsInt()));
    }
  }

  private void handleCompleteResponse(
      ChatResponse response,
      CompletableFuture<Answer> result,
      StreamBuffer buffer,
      Runnable flushStream,
      AtomicBoolean cancelled,
      ModelLane lane) {
    if (cancelled.get()) {
      return;
    }
    try {
      flushStream.run();
      // ChatResponse guarantees a non-null aiMessage; its text may still be null.
      var text = buffer.textOrFallback(response.aiMessage().text());
      // A length stop means the body is cut mid-structure. Naming it here is what keeps it out of
      // the transient-retry path below — parsing it first would surface only "not valid review
      // JSON", which is indistinguishable from a malformed response and gets retried.
      if (response.finishReason() == FinishReason.LENGTH) {
        // The buffered partial text travels with the exception: it is well-formed up to the cut,
        // and the disclose step can salvage its complete leading elements (#500) instead of
        // discarding output that was already paid for. The remedy wording and the concise flag
        // both come from the call's lane (#581) — this site used to state the active model's knob
        // unconditionally and let the summary lane re-mark the flag afterwards, which left a
        // concise-model truncation naming a cap that does not bound it.
        // The provider's usage rides along too: a stop after 0 characters is the reasoning tail
        // spending the whole allowance, and the step-down that repeats it logs the counts (#839).
        // It is stated against the cap the request licensed, so the message advises raising the
        // cap only when the billed completion reached it (#895). The character count stays only
        // as the size of what the salvage step has to work with — never the sole figure.
        result.completeExceptionally(
            AiResponses.truncation(
                "Model stopped on a length limit (finish_reason=length), so the response is"
                    + " incomplete; "
                    + text.length()
                    + " characters arrived before the cut.",
                text,
                response.tokenUsage(),
                responseCaps.forLane(lane)));
        return;
      }
      // The summary is the one call on the concise lane that streams through here (the verifier
      // and reply calls block and read their own shapes), and it is read with the summary lane's
      // tolerances; every batch keeps the #805 refusal of a root with no findings node (#850).
      result.complete(new Answer(parsed(text, lane), text));
    } catch (RuntimeException e) {
      result.completeExceptionally(e);
    }
  }

  /**
   * {@code text} read by the lane's parser; a refusal is rethrown as a {@link MalformedAnswer}
   * carrying the text, for the repair step (#1079).
   */
  private ReviewResponse parsed(String text, ModelLane lane) {
    try {
      return lane == ModelLane.CONCISE ? parser.parseSummary(text) : parser.parse(text);
    } catch (IllegalArgumentException e) {
      throw new MalformedAnswer(e, text);
    }
  }

  private static void handleStreamError(
      Throwable error,
      CompletableFuture<Answer> result,
      Runnable flushStream,
      AtomicBoolean cancelled) {
    if (cancelled.get()) {
      return;
    }
    flushStream.run();
    result.completeExceptionally(error);
  }

  /** Visible for tests. */
  static AiReviewException asAiReviewException(ExecutionException e) {
    Throwable cause = e.getCause() != null ? e.getCause() : e;
    if (cause instanceof AiReviewException aiReviewException) {
      return aiReviewException;
    }
    if (cause instanceof RuntimeException runtimeException) {
      return new AiReviewException(
          runtimeException.getMessage() != null
              ? runtimeException.getMessage()
              : "AI review failed",
          1,
          runtimeException);
    }
    return new AiReviewException("AI review failed", 1, cause);
  }

  private void flushPendingStream(
      ReviewSession session,
      StreamBuffer buffer,
      AtomicInteger chunkCount,
      int attempt,
      AtomicLong lastFlushNanos) {
    var pending = buffer.takePending();
    if (pending == null) {
      return;
    }
    broadcaster.broadcast(
        SessionEventBroadcaster.SessionEvent.stream(
            session,
            pending.chunk(),
            pending.tail(),
            pending.totalChars(),
            chunkCount.incrementAndGet(),
            attempt));
    lastFlushNanos.set(System.nanoTime());
  }

  /**
   * The call's reasoning on its way to the dashboard's live activity page (#66), apart from its
   * output. Only a call that streams its output there sends it, and only with {@code
   * DASHBOARD_REASONING_STREAM_ENABLED} on; otherwise nothing is attached to the stream. It flushes
   * on the output's cadence, and whatever is pending when the output flushes goes first.
   */
  private final class ReasoningFeed {

    private final ReviewSession session;
    private final int attempt;
    private final boolean enabled;
    private final StreamBuffer buffer = new StreamBuffer();
    private final AtomicInteger chunkCount = new AtomicInteger();
    private final AtomicLong lastFlushNanos = new AtomicLong(System.nanoTime());

    ReasoningFeed(ReviewSession session, int attempt, boolean broadcastTokens) {
      this.session = session;
      this.attempt = attempt;
      this.enabled = broadcastTokens && config.dashboard().reasoningStreamEnabled();
    }

    void attach(TokenStream stream, AtomicBoolean cancelled) {
      if (enabled) {
        stream.onPartialThinking(
            thinking ->
                handlePartialToken(
                    thinking.text(), buffer, this::flush, cancelled, lastFlushNanos));
      }
    }

    void flush() {
      var pending = buffer.takePending();
      if (pending == null) {
        return;
      }
      broadcaster.broadcast(
          SessionEventBroadcaster.SessionEvent.reasoning(
              session,
              pending.chunk(),
              pending.tail(),
              pending.totalChars(),
              chunkCount.incrementAndGet(),
              attempt));
      lastFlushNanos.set(System.nanoTime());
    }
  }

  /**
   * Cancels the provider connection of an abandoned stream so it stops generating billed tokens,
   * instead of running until the provider-side timeout with only client-side muting.
   */
  private void cancelStream(TokenStream stream, long sessionId, int attempt) {
    var handle = streamingHandleOf(stream);
    if (handle == null) {
      Log.debugf(
          "No streaming handle to cancel for session %d attempt %d — relying on provider timeout",
          sessionId, attempt);
      return;
    }
    try {
      handle.cancel();
      Log.infof("Cancelled abandoned AI stream for session %d attempt %d", sessionId, attempt);
    } catch (RuntimeException e) {
      Log.warnf(e, "Failed to cancel AI stream for session %d attempt %d", sessionId, attempt);
    }
  }

  /**
   * The handle only exists once the runtime has started streaming; before that — and for runtimes
   * other than Quarkus' — this returns null and cancellation degrades to client-side muting.
   */
  StreamingHandle streamingHandleOf(TokenStream stream) {
    if (stream instanceof QuarkusAiServiceTokenStream quarkusStream) {
      return quarkusStream.getStreamingHandle();
    }
    return null;
  }

  private Duration streamTimeout() {
    return Duration.ofSeconds(config.review().aiTimeoutSeconds());
  }

  /**
   * The wait before a retry. A refusal for rate or concurrency is a throttle (#838): the provider
   * either queued the request and gave up waiting for a slot, or counted it over a limit, so the
   * capacity the retry needs is not a couple of seconds away, and the exponential schedule's first
   * steps would send it into the same full queue. Production on Ollama cloud saw such refusals
   * recover on retry, but each immediate retry was a gamble on a slot freeing within the base
   * delay. A throttle waits the schedule's ceiling, {@link #MAX_BACKOFF}, instead; every other
   * failure keeps the exponential step. The wait goes through {@link #sleep} either way, so an
   * interrupt ends it by restoring the flag and throwing.
   */
  private Duration retryDelay(
      ReviewSession session, int attempt, int maxAttempts, RuntimeException lastFailure) {
    if (!isThrottle(lastFailure)) {
      return backoffDelay(attempt);
    }
    Log.infof(
        "AI review attempt %d/%d for session %d follows a provider throttle (a rate limit or no"
            + " free concurrent request slot); waiting %d s before it",
        attempt, maxAttempts, session.id, MAX_BACKOFF.toSeconds());
    return MAX_BACKOFF;
  }

  /**
   * Whether a failure is the provider refusing for rate or concurrency: a langchain4j {@link
   * RateLimitException} (how the OpenAI client maps an HTTP 429), a bare 429, or the concurrent
   * slot refusal's wording under whatever status the provider sent it with. Visible for tests.
   */
  static boolean isThrottle(Throwable failure) {
    return Throwables.findCause(failure, AiReviewService::namesAThrottle).isPresent();
  }

  /** Whether a call ended on an answer the parser refused (#1472). */
  public static boolean isUnreadableAnswer(Throwable failure) {
    return Throwables.findCause(failure, MalformedAnswer.class).isPresent();
  }

  /**
   * Whether a failure is one the fallback model can help with (#43): a {@linkplain #isThrottle
   * throttle}, a server error (HTTP 5xx), or the provider not knowing the model. Visible for tests.
   */
  static boolean isProviderFailure(Throwable failure) {
    return isThrottle(failure)
        || Throwables.findCause(failure, AiReviewService::namesAServerFailure).isPresent();
  }

  private static boolean namesAServerFailure(Throwable cause) {
    return cause instanceof InternalServerException
        || cause instanceof ModelNotFoundException
        || (cause instanceof HttpException http && http.statusCode() >= FIRST_SERVER_ERROR);
  }

  private static boolean namesAThrottle(Throwable cause) {
    if (cause instanceof RateLimitException) {
      return true;
    }
    if (cause instanceof HttpException http && http.statusCode() == TOO_MANY_REQUESTS) {
      return true;
    }
    var message = cause.getMessage();
    return message != null && message.contains(CONCURRENT_SLOT_REFUSAL);
  }

  private Duration backoffDelay(int attempt) {
    var baseMs = config.review().aiRetryBaseDelayMs();
    var delay = baseMs * (1L << Math.min(attempt - 2, 4));
    return Duration.ofMillis(Math.min(delay, MAX_BACKOFF.toMillis()));
  }

  void sleep(Duration delay) {
    try {
      Thread.sleep(delay.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AiReviewException("Retry delay interrupted", 1, e);
    }
  }

  /**
   * Accumulates streamed tokens and tracks the flush watermark. Owns its synchronization: the
   * streaming thread appends while the timeout path may flush from the waiting thread.
   */
  static final class StreamBuffer {

    private final StringBuilder text = new StringBuilder();
    private int flushedLength;

    /** Appends a token and returns how many characters are pending since the last flush. */
    synchronized int append(String token) {
      text.append(token);
      return text.length() - flushedLength;
    }

    /** Takes the unflushed delta with a tail/total snapshot, or null when nothing is pending. */
    synchronized PendingChunk takePending() {
      if (flushedLength >= text.length()) {
        return null;
      }
      var chunk = text.substring(flushedLength);
      flushedLength = text.length();
      var totalChars = text.length();
      var tail = text.substring(Math.max(0, totalChars - STREAM_TAIL_CHARS));
      return new PendingChunk(chunk, tail, totalChars);
    }

    /** The accumulated text once it holds at least {@code chars} characters; null before that. */
    synchronized String textOnceAtLeast(int chars) {
      return text.length() >= chars ? text.toString() : null;
    }

    /** Returns the accumulated text, or the fallback when nothing was streamed. */
    synchronized String textOrFallback(String fallback) {
      return text.isEmpty() && fallback != null ? fallback : text.toString();
    }

    record PendingChunk(String chunk, String tail, int totalChars) {}
  }

  static String sanitize(Throwable error) {
    if (error == null) {
      return "Unknown error";
    }
    var message = error.getMessage();
    if (message == null || message.isBlank()) {
      return error.getClass().getSimpleName();
    }
    return message.length() > 200 ? message.substring(0, 200) + "..." : message;
  }

  static String retryFailureReason(RuntimeException lastFailure) {
    if (lastFailure == null || lastFailure.getMessage() == null) {
      return "Unknown error";
    }
    return lastFailure.getMessage();
  }
}
