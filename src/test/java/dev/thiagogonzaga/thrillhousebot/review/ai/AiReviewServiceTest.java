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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.TokenStream;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.dashboard.SessionEventBroadcaster;
import dev.thiagogonzaga.thrillhousebot.review.PromptTemplateEscaper;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AiReviewServiceTest {

  @Mock private PrReviewer prReviewer;

  @Mock private PrSummarizer prSummarizer;

  @Mock private ReviewResponseParser parser;

  @Mock private ThrillhouseConfig config;

  @Mock private ThrillhouseConfig.ReviewConfig reviewConfig;

  @Mock private ThrillhouseConfig.AiPricingConfig aiConfig;

  @Mock private ThrillhouseConfig.AiPricingConfig.ReasoningConfig reasoning;

  /** No routed or fallback model unless a test says so (#43). */
  @Mock private ThrillhouseConfig.AiPricingConfig.RoutingConfig routing;

  @Mock private ThrillhouseConfig.DashboardConfig dashboardConfig;

  @Mock private SessionEventBroadcaster broadcaster;

  @Mock private ReviewTokenLedger tokenLedger;

  /** No ceiling, the shipped default; the #838 tests build their own gate with one. */
  @Spy
  private ModelCallGate callGate = new ModelCallGate(0, Duration.ofSeconds(5), System::nanoTime);

  /** The shipped shape: no active-model cap, the concise lane at its 8192 default. */
  @Spy private ResponseCaps responseCaps = TestResponseCaps.defaults();

  /** Repairs nothing unless a test says so: every refused answer goes to the full retry. */
  @Mock private ResponseRepairService repairService;

  private static final AiReviewService.PromptInputs PROMPT_INPUTS =
      AiReviewService.PromptInputs.builder().diff("diff").baseComparison("base").build();

  @InjectMocks private AiReviewService service;

  @BeforeEach
  void setUp() {
    ReviewSessionContext.reset();
    lenient().when(config.review()).thenReturn(reviewConfig);
    lenient().when(reviewConfig.maxAiRetries()).thenReturn(3);
    lenient().when(reviewConfig.aiRetryBaseDelayMs()).thenReturn(1L);
    lenient().when(reviewConfig.aiTimeoutSeconds()).thenReturn(5);
    // Reasoning on at max, the production shape behind #839; the concise lane resolves to low.
    lenient().when(config.ai()).thenReturn(aiConfig);
    lenient().when(config.dashboard()).thenReturn(dashboardConfig);
    lenient().when(aiConfig.reasoning()).thenReturn(reasoning);
    lenient().when(aiConfig.routing()).thenReturn(routing);
    lenient().when(reasoning.enabled()).thenReturn(true);
    lenient().when(reasoning.effort()).thenReturn("max");
    lenient().when(reasoning.conciseEffort()).thenReturn(Optional.empty());
    lenient().when(repairService.enabled()).thenReturn(true);
  }

  @Test
  void theReviewCallSendsTheSystemPromptTheInputsCarry() {
    // #665: the system prompt is a per-call value — the monolith by default, the routed prompt
    // the assembler or the pipeline picked otherwise — and it must reach the model unchanged.
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(inv -> new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);
    service.review(
        session,
        AiReviewService.PromptInputs.builder()
            .diff("diff")
            .baseComparison("base")
            .reviewSystemPrompt("ROUTED_PROMPT")
            .build());

    verify(prReviewer)
        .reviewStream(
            argThat(inputs -> PrReviewPrompts.SYSTEM.equals(inputs.reviewSystemPrompt())));
    verify(prReviewer)
        .reviewStream(argThat(inputs -> "ROUTED_PROMPT".equals(inputs.reviewSystemPrompt())));
  }

  @Test
  void aNullSystemPromptReadsAsTheMonolith() {
    assertEquals(
        PrReviewPrompts.SYSTEM,
        AiReviewService.PromptInputs.builder()
            .diff("d")
            .reviewSystemPrompt(null)
            .build()
            .reviewSystemPrompt());
  }

  @Test
  void aRetryAfterAnInvalidResponseSendsTheFirstAttemptsInputsAndFollowUpContextAgain() {
    // #939: a follow-up round whose first answer was not review JSON is retried with the same
    // prompt, previous findings included — the retry is not a first review.
    ReviewSession session = reviewSession();
    var followUp =
        AiReviewService.PromptInputs.builder()
            .diff("DIFF")
            .prContext("PR_CONTEXT")
            .baseComparison("BASE")
            .projectStack("STACK")
            .relatedTests("TESTS")
            .previousFindings("1. [HIGH] src/a.rs:22 — sync fetches only the first page")
            .repoInstructions("REPO_INSTRUCTIONS")
            .summaryInstructions("SUMMARY_INSTRUCTIONS")
            .reviewSystemPrompt("SYSTEM_PROMPT")
            .build();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(inv -> new FakeTokenStream("not json"))
        .thenAnswer(inv -> new FakeTokenStream("{\"findings\":[]}"));
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parse(anyString()))
        .thenThrow(new IllegalArgumentException("Model response is not valid review JSON"))
        .thenReturn(parsed);

    assertSame(parsed, service.review(session, followUp));

    verify(prReviewer, times(2)).reviewStream(followUp);
    verifyNoMoreInteractions(prReviewer);
  }

  @Test
  void withTheReasoningStreamOnTheReviewCallsReasoningReachesTheDashboardAheadOfItsOutput() {
    when(dashboardConfig.reasoningStreamEnabled()).thenReturn(true);
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}").withThinking("Check the null path."));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());
    var types =
        captor.getAllValues().stream().map(SessionEventBroadcaster.SessionEvent::type).toList();
    assertEquals(List.of("review.reasoning", "review.stream", "review.phase"), types);
    var thinking = captor.getAllValues().get(0);
    assertEquals("Check the null path.", thinking.data().get("tail"));
    assertEquals(1, thinking.data().get("chunkIndex"));
    assertEquals("verify", captor.getAllValues().get(2).data().get("phase"));
  }

  @Test
  void withTheReasoningStreamOffNoReasoningIsSent() {
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}").withThinking("Check the null path."));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());
    assertTrue(captor.getAllValues().stream().noneMatch(e -> "review.reasoning".equals(e.type())));
  }

  @Test
  void aBatchCallSendsNoReasoningEvenWithTheStreamOn() {
    lenient().when(dashboardConfig.reasoningStreamEnabled()).thenReturn(true);
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}").withThinking("Check the null path."));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.reviewBatch(session, PROMPT_INPUTS, 1, 2);

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());
    assertEquals(
        List.of("review.batch"),
        captor.getAllValues().stream().map(SessionEventBroadcaster.SessionEvent::type).toList());
  }

  @Test
  void shouldUseUnknownErrorReasonOnRetryAfterNullMessageFailure() {
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new ErrorTokenStream(new AiReviewException(null, 1, new RuntimeException())))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());
    assertTrue(
        captor.getAllValues().stream()
            .anyMatch(
                e ->
                    "review.retry".equals(e.type())
                        && "Unknown error".equals(e.data().get("reason"))));
  }

  @Test
  void shouldUseFailureMessageOnRetryWhenPresent() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(2);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new ErrorTokenStream(new RuntimeException("provider down")))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());
    assertTrue(
        captor.getAllValues().stream()
            .anyMatch(
                e ->
                    "review.retry".equals(e.type())
                        && "provider down".equals(e.data().get("reason"))));
  }

  @Test
  void reviewBatchInvalidatesOnlyItsOwnActiveCall() {
    ReviewSession session = reviewSession();
    ReviewSessionContext.bind(session.id, 1);
    var siblingCall = ReviewSessionContext.currentCallId();
    ReviewSessionContext.clear();

    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.reviewBatch(session, PROMPT_INPUTS, 1, 2);

    assertTrue(ReviewSessionContext.isActiveCall(session.id, siblingCall));
    ReviewSessionContext.invalidate(session.id, siblingCall);
  }

  @Test
  void reviewBatchEmitsBatchProgressAndSuppressesTokenStream() {
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    var response = service.reviewBatch(session, PROMPT_INPUTS, 2, 4);

    assertNotNull(response);
    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());
    var events = captor.getAllValues();
    assertTrue(
        events.stream()
            .anyMatch(
                e ->
                    "review.batch".equals(e.type())
                        && Integer.valueOf(2).equals(e.data().get("batchIndex"))
                        && Integer.valueOf(4).equals(e.data().get("batchCount"))),
        "expected a review.batch progress event for batch 2/4");
    assertTrue(
        events.stream().noneMatch(e -> "review.stream".equals(e.type())),
        "a blocking batch must not broadcast per-token stream events");
  }

  @Test
  void summarizeCallsSummaryStreamBlockingAndReturnsParsedResponse() {
    ReviewSession session = reviewSession();
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parseSummary(anyString()))
        .thenReturn(new ReviewResponse(List.of(), List.of(), null));

    var response =
        service.summarize(session, new AiReviewService.SummaryInputs("ctx", "[]", "files", "", ""));

    assertNotNull(response);
    // #850: the summary is read with the summary lane's tolerances, never the batch refusal.
    verify(parser, never()).parse(anyString());
    verify(prSummarizer)
        .summarizeStream(anyString(), anyString(), anyString(), anyString(), anyString());
    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeast(0)).broadcast(captor.capture());
    assertTrue(
        captor.getAllValues().stream().noneMatch(e -> "review.stream".equals(e.type())),
        "the summary call must not broadcast a per-token stream");
    // #66: the live activity page shows the review is on its summary.
    assertEquals("review.phase", captor.getAllValues().get(0).type());
    assertEquals("summarize", captor.getAllValues().get(0).data().get("phase"));
  }

  @Test
  void shouldWrapStreamErrorWithNullMessage() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new ErrorTokenStream(new RuntimeException()));

    AiReviewException ex =
        assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    assertNotNull(ex.getCause());
    assertEquals("AI review failed", ex.getCause().getMessage());
  }

  @Test
  void shouldRetryUntilSuccess() {
    ReviewSession session = reviewSession();

    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}"))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}"))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}"));

    when(parser.parse(anyString()))
        .thenThrow(new IllegalArgumentException("bad json"))
        .thenThrow(new IllegalArgumentException("bad json"))
        .thenReturn(new ReviewResponse(List.of(), List.of(), null));

    var response = service.review(session, PROMPT_INPUTS);

    assertNotNull(response);
    verify(prReviewer, times(3)).reviewStream(any(AiReviewService.PromptInputs.class));

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());
    assertTrue(captor.getAllValues().stream().anyMatch(e -> "review.retry".equals(e.type())));
  }

  @Test
  void shouldStopBroadcastingAfterStreamError() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new OrphanedAfterErrorTokenStream(100));

    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    clearInvocations(broadcaster);
    verify(broadcaster, after(300).never()).broadcast(any());
  }

  @Test
  void shouldIgnoreLateCompletionAfterTimeout() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new OrphanedAfterCompleteTokenStream(2_000));
    // Timeout wins before parse; stub is present to document the intended happy-path return value.
    lenient()
        .when(parser.parse(anyString()))
        .thenReturn(new ReviewResponse(List.of(), List.of(), null));

    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    verify(parser, never()).parse(anyString());
  }

  @Test
  void shouldStopBroadcastingAfterTimeout() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new OrphanedTokenStream(100));

    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    clearInvocations(broadcaster);
    verify(broadcaster, after(300).never()).broadcast(any());
  }

  @Test
  void streamBufferShouldHandleFallbacksAndPendingChunks() {
    var buffer = new AiReviewService.StreamBuffer();

    assertEquals("", buffer.textOrFallback(null));
    assertEquals("fallback", buffer.textOrFallback("fallback"));
    assertNull(buffer.takePending());

    buffer.append("streamed");
    assertEquals("streamed", buffer.textOrFallback("fallback"));

    var pending = buffer.takePending();
    assertEquals("streamed", pending.chunk());
    assertEquals("streamed", pending.tail());
    assertEquals(8, pending.totalChars());
    assertNull(buffer.takePending());
  }

  @Test
  void asAiReviewExceptionShouldDefaultMessageWhenCauseIsMissing() {
    AiReviewException ex =
        AiReviewService.asAiReviewException(new ExecutionException((Throwable) null));

    assertEquals("AI review failed", ex.getMessage());
    assertInstanceOf(ExecutionException.class, ex.getCause());
  }

  @Test
  void shouldIgnoreLateErrorAfterTimeout() throws Exception {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    var stream = new LateErrorTokenStream(1_500);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class))).thenReturn(stream);

    AiReviewException ex =
        assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    // The failure is the timeout — the stale error landing afterwards is gated out
    assertTrue(ex.getCause().getMessage().contains("timed out"));

    clearInvocations(broadcaster);
    // A fixed verify window can close before the ~1.5s late error fires; wait for the
    // delivery itself so the never() check actually observes the gated callback
    assertTrue(stream.awaitErrorDelivered(5, TimeUnit.SECONDS));
    verify(broadcaster, never()).broadcast(any());
  }

  @Test
  void shouldInterruptDuringStreamWait() throws Exception {
    ReviewSession session = reviewSession();
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(30);
    var streamWaitStarted = new CountDownLatch(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(
            invocation -> {
              streamWaitStarted.countDown();
              return new HangingTokenStream();
            });

    var thrown = new AtomicReference<Throwable>();
    var worker =
        new Thread(
            () -> {
              try {
                service.review(session, PROMPT_INPUTS);
              } catch (RuntimeException e) {
                thrown.set(e);
              }
            });

    worker.start();
    assertTrue(streamWaitStarted.await(2, TimeUnit.SECONDS));
    worker.interrupt();
    worker.join(5_000);

    assertFalse(worker.isAlive());
    assertInstanceOf(AiReviewException.class, thrown.get());
    assertTrue(thrown.get().getMessage().contains("interrupted"));
  }

  @Test
  void shouldTimeoutWhenStreamNeverCompletes() {
    ReviewSession session = reviewSession();
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new HangingTokenStream());

    AiReviewException ex =
        assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    assertNotNull(ex.getCause());
    assertTrue(ex.getCause().getMessage().contains("timed out"));
  }

  @Test
  void repeatedTimeoutsEndTheCallInsteadOfSpendingTheRetryBudget() {
    // #862: every attempt spends the whole deadline while the review holds its pull request's
    // dispatcher slot, so one repeat is all a call gets before the deadline is taken as the
    // answer. The five configured retries used to be spent on it, 75 minutes in production.
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(5);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    stubReviewStreams(new HangingTokenStream());

    AiReviewException ex =
        assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    assertEquals(2, ex.attempts());
    assertTrue(ex.getCause().getMessage().contains("timed out"));
    verifyReviewStreamCalls(2);
  }

  /**
   * A pull request that reliably times out has to be visible without reading every line, so the
   * decision to end the call names the session, the attempt and the wait (#862). The records arrive
   * already formatted, so the assertions read the rendered line.
   */
  @Test
  void theCallEndedByRepeatedTimeoutsIsLoggedWithSessionAttemptAndWait() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(5);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    stubReviewStreams(new HangingTokenStream());
    var logger = Logger.getLogger(AiReviewService.class.getName());
    var logged = new CopyOnWriteArrayList<LogRecord>();
    var capture =
        new Handler() {
          @Override
          public void publish(LogRecord entry) {
            logged.add(entry);
          }

          @Override
          public void flush() {
            // Nothing is buffered.
          }

          @Override
          public void close() {
            // Nothing to release.
          }
        };
    logger.addHandler(capture);

    try {
      assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));
    } finally {
      logger.removeHandler(capture);
    }

    var decision =
        logged.stream()
            .filter(entry -> Level.WARNING.equals(entry.getLevel()))
            .map(LogRecord::getMessage)
            .filter(line -> line.contains("fails here"))
            .findFirst();
    assertTrue(decision.isPresent(), "expected a WARN naming the decision to end the call");
    assertTrue(decision.get().contains("attempt 2/5"), decision.get());
    assertTrue(decision.get().contains("session 42"), decision.get());
    assertTrue(decision.get().contains("PT2S"), decision.get());
  }

  @Test
  void aTimeoutFollowedByASuccessfulAttemptStillSucceeds() {
    // The repeat is why the bound is two and not one: a first token that never arrived can be the
    // provider queueing the request, and the next attempt need not repeat it.
    ReviewSession session = reviewSession();
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    stubReviewStreams(new HangingTokenStream(), new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    assertNotNull(service.review(session, PROMPT_INPUTS));

    verifyReviewStreamCalls(2);
  }

  @Test
  void aTimeoutDoesNotShortenTheBudgetOfOtherTransientFailures() {
    // Only the deadline is bounded (#862). A provider error says nothing about the request, so a
    // call that timed out once keeps all five attempts for the failures that are worth repeating.
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(5);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    stubReviewStreams(
        new ErrorTokenStream(new RuntimeException("provider down")),
        new HangingTokenStream(),
        new ErrorTokenStream(new RuntimeException("provider down")),
        new ErrorTokenStream(new RuntimeException("provider down")),
        new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    assertNotNull(service.review(session, PROMPT_INPUTS));

    verifyReviewStreamCalls(5);
  }

  @Test
  void repeatedTimeoutsEndTheSummaryCallOnTheSameTerms() {
    // The summary call shares the retry loop, so it is bounded by the same count; its failure
    // still degrades to the counts-only summary that keeps the paid findings (#851).
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(5);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(new HangingTokenStream());
    var inputs = new AiReviewService.SummaryInputs("ctx", "[]", "files", "", "");

    AiReviewException ex =
        assertThrows(AiReviewException.class, () -> service.summarize(session, inputs));

    assertEquals(2, ex.attempts());
    verify(prSummarizer, times(2))
        .summarizeStream(anyString(), anyString(), anyString(), anyString(), anyString());
  }

  @Test
  void shouldParseFromCompleteResponseWhenNoPartialTokens() {
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new CompleteOnlyTokenStream("{\"findings\":[]}"));
    when(parser.parse("{\"findings\":[]}"))
        .thenReturn(new ReviewResponse(List.of(), List.of(), null));

    var response = service.review(session, PROMPT_INPUTS);

    assertNotNull(response);
    verify(parser).parse("{\"findings\":[]}");
    // #850: a review batch keeps the #805 refusal; the summary lane's tolerances never reach it.
    verify(parser, never()).parseSummary(anyString());
  }

  @Test
  void shouldCoalesceStreamBroadcastsForManySmallTokens() {
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream("abcdefghij", 1));
    when(parser.parse("abcdefghij")).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());

    var streamEvents =
        captor.getAllValues().stream().filter(e -> "review.stream".equals(e.type())).count();
    assertTrue(streamEvents < 10, "expected coalesced stream events, got " + streamEvents);

    var lastStream =
        captor.getAllValues().stream()
            .filter(e -> "review.stream".equals(e.type()))
            .reduce((first, second) -> second)
            .orElseThrow();
    assertEquals(10, lastStream.data().get("totalChars"));
    assertEquals("abcdefghij", lastStream.data().get("chunk"));
  }

  @Test
  void shouldFlushPendingChunkOnStreamError() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(
            new PartialThenErrorTokenStream(
                "partial-output", new RuntimeException("stream failed")));

    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());

    var streamEvent =
        captor.getAllValues().stream()
            .filter(e -> "review.stream".equals(e.type()))
            .findFirst()
            .orElseThrow();
    assertEquals("partial-output", streamEvent.data().get("chunk"));
  }

  @Test
  void shouldFlushOnCharThresholdBeforeCompletion() {
    ReviewSession session = reviewSession();
    var payload = "x".repeat(768);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream(payload, 256));
    when(parser.parse(payload)).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());

    var streamEvents =
        captor.getAllValues().stream().filter(e -> "review.stream".equals(e.type())).count();
    assertTrue(streamEvents >= 2, "expected mid-stream flush before completion");
  }

  @Test
  void shouldFlushOnTimeIntervalBeforeCompletion() {
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new DelayedChunkTokenStream("abcdef", 1, 300));
    when(parser.parse("abcdef")).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());

    var streamEvents =
        captor.getAllValues().stream().filter(e -> "review.stream".equals(e.type())).count();
    assertTrue(streamEvents >= 2, "expected time-based mid-stream flush");
  }

  @Test
  void shouldFlushPendingChunkOnTimeout() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new PartialHangingTokenStream("partial-output"));

    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());

    assertTrue(
        captor.getAllValues().stream().anyMatch(e -> "review.stream".equals(e.type())),
        "expected pending stream chunk flushed before timeout failure");
  }

  @Test
  void shouldTruncateStreamTailForLargeResponses() {
    ReviewSession session = reviewSession();
    var chunk = "x".repeat(500);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream(chunk + chunk + chunk + chunk + chunk));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());

    var streamEvent =
        captor.getAllValues().stream()
            .filter(e -> "review.stream".equals(e.type()))
            .reduce((first, second) -> second)
            .orElseThrow();
    var tail = (String) streamEvent.data().get("tail");
    assertEquals(2000, tail.length());
    assertEquals(2500, streamEvent.data().get("totalChars"));
  }

  @Test
  void shouldSanitizeBlankErrorMessagesOnStreamFailure() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenThrow(new RuntimeException());

    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());

    var failedEvent =
        captor.getAllValues().stream()
            .filter(e -> "review.stream.failed".equals(e.type()))
            .findFirst()
            .orElseThrow();
    assertEquals("RuntimeException", failedEvent.data().get("reason"));
  }

  @Test
  void shouldRethrowAiReviewExceptionFromStream() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(
            new ErrorTokenStream(
                new AiReviewException("model unavailable", 1, new RuntimeException())));

    AiReviewException ex =
        assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    assertNotNull(ex.getCause());
    assertEquals("model unavailable", ex.getCause().getMessage());
  }

  @Test
  void shouldWrapNonRuntimeStreamErrors() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new ErrorTokenStream(new Exception("checked failure")));

    AiReviewException ex =
        assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    assertNotNull(ex.getCause());
    assertEquals("AI review failed", ex.getCause().getMessage());
  }

  @Test
  void shouldTruncateLongSanitizedErrorMessages() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    var longMessage = "x".repeat(250);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenThrow(new RuntimeException(longMessage));

    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());

    var reason =
        (String)
            captor.getAllValues().stream()
                .filter(e -> "review.stream.failed".equals(e.type()))
                .findFirst()
                .orElseThrow()
                .data()
                .get("reason");
    assertEquals(203, reason.length());
    assertTrue(reason.endsWith("..."));
  }

  @Test
  void shouldThrowWhenRetryDelayInterrupted() throws Exception {
    var sleepStarted = new CountDownLatch(1);
    var spiedService = spy(service);
    doAnswer(
            invocation -> {
              sleepStarted.countDown();
              return invocation.callRealMethod();
            })
        .when(spiedService)
        .sleep(any(Duration.class));

    var thrown = new AtomicReference<Throwable>();
    var worker =
        new Thread(
            () -> {
              try {
                spiedService.sleep(Duration.ofSeconds(5));
              } catch (RuntimeException e) {
                thrown.set(e);
              }
            });

    worker.start();
    assertTrue(sleepStarted.await(2, TimeUnit.SECONDS));
    worker.interrupt();
    worker.join(5000);

    assertFalse(worker.isAlive());
    assertInstanceOf(AiReviewException.class, thrown.get());
    assertTrue(thrown.get().getMessage().contains("Retry delay interrupted"));
  }

  @Test
  void shouldUseUnknownErrorReasonOnRetryWhenFailureHasNoMessage() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(2);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenThrow(new RuntimeException())
        .thenReturn(new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);

    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(captor.capture());

    var retryEvent =
        captor.getAllValues().stream()
            .filter(e -> "review.retry".equals(e.type()))
            .findFirst()
            .orElseThrow();
    assertEquals("Unknown error", retryEvent.data().get("reason"));
  }

  @Test
  void shouldSanitizeNullErrors() {
    assertEquals("Unknown error", AiReviewService.sanitize(null));
  }

  @Test
  void retryFailureReasonUsesMessageOrFallsBack() {
    assertEquals("Unknown error", AiReviewService.retryFailureReason(null));
    assertEquals("Unknown error", AiReviewService.retryFailureReason(new RuntimeException()));
    assertEquals(
        "provider down", AiReviewService.retryFailureReason(new RuntimeException("provider down")));
  }

  @Test
  void shouldThrowAfterExhaustingRetries() {
    ReviewSession session = reviewSession();

    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream("not-json"));
    when(parser.parse(anyString())).thenThrow(new IllegalArgumentException("still bad"));

    AiReviewException ex =
        assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    assertEquals(3, ex.attempts());
    verify(prReviewer, times(3)).reviewStream(any(AiReviewService.PromptInputs.class));
  }

  @Test
  void shouldCancelStreamingHandleOnTimeout() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new HangingTokenStream());
    StreamingHandle handle = mock(StreamingHandle.class);
    var cancellableService =
        new AiReviewService(
            prReviewer,
            prSummarizer,
            parser,
            config,
            broadcaster,
            tokenLedger,
            callGate,
            responseCaps,
            repairService) {
          @Override
          StreamingHandle streamingHandleOf(TokenStream stream) {
            return handle;
          }
        };

    assertThrows(AiReviewException.class, () -> cancellableService.review(session, PROMPT_INPUTS));

    verify(handle).cancel();
  }

  @Test
  void shouldSurviveTimeoutWhenNoStreamingHandleAvailable() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new HangingTokenStream());

    // HangingTokenStream is not a Quarkus stream, so no handle exists — timeout must still work
    AiReviewException ex =
        assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    assertNotNull(ex.getCause());
    assertTrue(ex.getCause().getMessage().contains("timed out"));
  }

  @Test
  void shouldSurviveStreamingHandleCancelFailure() {
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new HangingTokenStream());
    StreamingHandle handle = mock(StreamingHandle.class);
    doThrow(new IllegalStateException("already closed")).when(handle).cancel();
    var cancellableService =
        new AiReviewService(
            prReviewer,
            prSummarizer,
            parser,
            config,
            broadcaster,
            tokenLedger,
            callGate,
            responseCaps,
            repairService) {
          @Override
          StreamingHandle streamingHandleOf(TokenStream stream) {
            return handle;
          }
        };

    AiReviewException ex =
        assertThrows(
            AiReviewException.class, () -> cancellableService.review(session, PROMPT_INPUTS));

    assertNotNull(ex.getCause());
    assertTrue(ex.getCause().getMessage().contains("timed out"));
  }

  @Test
  void streamingHandleOfShouldUnwrapQuarkusStreamsOnly() {
    var quarkusStream =
        mock(io.quarkiverse.langchain4j.runtime.aiservice.QuarkusAiServiceTokenStream.class);
    StreamingHandle handle = mock(StreamingHandle.class);
    when(quarkusStream.getStreamingHandle()).thenReturn(handle);

    assertSame(handle, service.streamingHandleOf(quarkusStream));
    assertNull(service.streamingHandleOf(new FakeTokenStream("{\"findings\":[]}")));
  }

  @Test
  void shouldStopRetryingOnceTheSpendCeilingIsReached() {
    // #499(b): a retry is a fresh billed call, so the ceiling is checked before EVERY attempt —
    // a retry loop that would spend past it stops instead of re-calling.
    ReviewSession session = reviewSession();
    doNothing()
        .doThrow(new TokenSpendCeilingExceededException(120_000, 100_000))
        .when(tokenLedger)
        .ensureCallAllowed(42L);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new ErrorTokenStream(new RuntimeException("provider down")));

    var thrown =
        assertThrows(
            TokenSpendCeilingExceededException.class, () -> service.review(session, PROMPT_INPUTS));

    assertTrue(thrown.getMessage().contains("REVIEW_MAX_TOKENS_PER_REVIEW"), thrown.getMessage());
    verify(prReviewer, times(1)).reviewStream(any(AiReviewService.PromptInputs.class));
  }

  @Test
  void shouldMakeNoCallWhenTheSpendCeilingIsAlreadyExceeded() {
    // #499: when the ceiling is already exceeded before the first attempt, no call is made and
    // the typed error names the knob.
    ReviewSession session = reviewSession();
    doThrow(new TokenSpendCeilingExceededException(120_000, 100_000))
        .when(tokenLedger)
        .ensureCallAllowed(42L);

    var thrown =
        assertThrows(
            TokenSpendCeilingExceededException.class, () -> service.review(session, PROMPT_INPUTS));

    assertTrue(thrown.getMessage().contains("REVIEW_MAX_TOKENS_PER_REVIEW"), thrown.getMessage());
    verify(prReviewer, never()).reviewStream(any(AiReviewService.PromptInputs.class));
  }

  @Test
  void aDisabledCeilingNeverBlocksACallEvenWithHugeRecordedSpend() {
    // #499(d) characterization: REVIEW_MAX_TOKENS_PER_REVIEW=0 (the ceiling off) leaves the call
    // and
    // retry behavior exactly as before the ceiling existed.
    ReviewSession session = reviewSession();
    when(reviewConfig.maxTokensPerReview()).thenReturn(0L);
    var realLedger = new ReviewTokenLedger(config);
    realLedger.open(42L);
    realLedger.recordUsage(42L, 900_000, 100_000);
    var uncappedService =
        new AiReviewService(
            prReviewer,
            prSummarizer,
            parser,
            config,
            broadcaster,
            realLedger,
            callGate,
            responseCaps,
            repairService);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new ErrorTokenStream(new RuntimeException("transient")))
        .thenReturn(new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    var response = uncappedService.review(session, PROMPT_INPUTS);

    assertNotNull(response);
    verify(prReviewer, times(2)).reviewStream(any(AiReviewService.PromptInputs.class));
  }

  @Test
  void aRetryStormStopsWhenItsAccumulatedBilledUsageCrossesTheCeiling() {
    // #508's shape end-to-end with a real ledger: a deterministic mapping failure is billed on
    // every attempt (the provider answered — usage is recorded before the completion handler
    // parses), and pre-#499 it burned max-ai-retries full-price calls producing nothing. With a
    // 100K ceiling and ~53K billed per attempt, attempt 3 must be refused, not made.
    ReviewSession session = reviewSession();
    when(reviewConfig.maxTokensPerReview()).thenReturn(100_000L);
    var realLedger = new ReviewTokenLedger(config);
    realLedger.open(42L);
    var cappedService =
        new AiReviewService(
            prReviewer,
            prSummarizer,
            parser,
            config,
            broadcaster,
            realLedger,
            callGate,
            responseCaps,
            repairService);
    when(reviewConfig.maxAiRetries()).thenReturn(5);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(invocation -> new FakeTokenStream("{\"schema\":\"unexpected\"}"));
    when(parser.parse(anyString()))
        .thenAnswer(
            invocation -> {
              // The listener's onResponse runs before this handler (pinned by
              // StreamingChatModelListenerOrderingTest), so the attempt's usage is on the ledger
              // by the time the retry loop decides whether to call again.
              realLedger.recordUsage(42L, 50_000, 3_000);
              throw new IllegalArgumentException("response does not match the review schema");
            });

    var thrown =
        assertThrows(
            TokenSpendCeilingExceededException.class,
            () -> cappedService.review(session, PROMPT_INPUTS));

    assertTrue(thrown.getMessage().contains("REVIEW_MAX_TOKENS_PER_REVIEW"), thrown.getMessage());
    assertEquals(106_000L, realLedger.tokensSpent(42L), "two attempts billed, not five");
    verify(prReviewer, times(2)).reviewStream(any(AiReviewService.PromptInputs.class));
  }

  @Test
  void shouldNotRetryAResponseTruncatedAtTheLengthCap() {
    // A length stop is deterministic: the same prompt against the same cap is cut at the same
    // point. Retrying it bills maxAiRetries identical failures, so exactly one call must be made.
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(invocation -> new TruncatedTokenStream("{\"findings\":[{\"file\":\"A", starts));

    var thrown =
        assertThrows(
            AiResponseTruncatedException.class, () -> service.review(session, PROMPT_INPUTS));

    assertEquals(1, starts.get(), "a deterministic truncation must be attempted exactly once");
    assertTrue(
        thrown.getMessage().contains("max-output-tokens"),
        "the message must name the knob an operator has to change: " + thrown.getMessage());
    verify(parser, never()).parse(anyString());
  }

  @Test
  void shouldNotRetryAProviderContextWindowRejection() {
    // #622: a context-length rejection is deterministic — the identical request against the
    // identical window is rejected identically — so exactly one full-price call must be made.
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(
            new ErrorTokenStream(
                new RuntimeException(
                    "This model's maximum context length is 128000 tokens, however you requested"
                        + " 190000 tokens")));

    var thrown =
        assertThrows(
            AiContextWindowExceededException.class, () -> service.review(session, PROMPT_INPUTS));

    assertTrue(
        thrown.getMessage().contains("context window"),
        "the message must name the deterministic cause: " + thrown.getMessage());
    verify(prReviewer, times(1)).reviewStream(any(AiReviewService.PromptInputs.class));
  }

  @Test
  void shouldNotBroadcastRetryEventsForAContextWindowRejection() {
    // The dashboard must not show a retry that never happens.
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new ErrorTokenStream(new RuntimeException("prompt is too long: 250000")));

    assertThrows(
        AiContextWindowExceededException.class, () -> service.review(session, PROMPT_INPUTS));

    verify(broadcaster, never())
        .broadcast(
            argThat(
                event ->
                    SessionEventBroadcaster.SessionEvent.TYPE_RETRY.equals(event.type())
                        || SessionEventBroadcaster.SessionEvent.TYPE_STREAM_FAILED.equals(
                            event.type())));
  }

  /**
   * #839 — a length stop with no content at all is the reasoning tail exhausting the output cap,
   * not an answer that was too long: the reasoning field carried everything the model produced.
   * That call is repeated once at low (#1173), and the repeat's answer is the review's. The repeat
   * is told apart on the thread that starts it: the model wrapper reads the session binding, so the
   * binding is what the stub records at each call.
   */
  @Test
  void aNoContentLengthStopIsRetriedOnceAtLowEffort() {
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    var effortPerCall = new java.util.ArrayList<String>();
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(
            invocation -> {
              effortPerCall.add(ReasoningRepeat.current());
              return effortPerCall.size() == 1
                  ? TruncatedTokenStream.reasoningExhausted(starts)
                  : new FakeTokenStream("{\"findings\":[]}");
            });
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parse("{\"findings\":[]}")).thenReturn(parsed);

    var response = service.review(session, PROMPT_INPUTS);

    assertSame(parsed, response, "the answer of the repeat at low is the review's");
    assertEquals(1, starts.get(), "the exhausted call is not repeated at the same effort");
    assertEquals(
        java.util.Arrays.asList(null, "low"),
        effortPerCall,
        "the first call runs at the configured effort, the repeat at low");
    assertNull(
        ReasoningRepeat.current(), "the override ends with the call; nothing later inherits it");
    verify(tokenLedger).recordReasoningStepDown(42L);
    var events = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeastOnce()).broadcast(events.capture());
    assertTrue(
        events.getAllValues().stream()
            .anyMatch(
                e ->
                    "review.retry".equals(e.type())
                        && AiReviewService.REASONING_STEP_DOWN_REASON.equals(
                            e.data().get("reason"))),
        "the dashboard is told why the call restarted");
  }

  /**
   * #839 — the step-down is one repeat, not a second retry lane: a repeat without reasoning that
   * also stops at the cap fails the call exactly as a truncation did before.
   */
  @Test
  void aSecondCapOnTheRepeatWithoutReasoningFailsTheCall() {
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        // No usage reported on the first stop: the step-down log must cope without counts.
        .thenReturn(new TruncatedTokenStream("", starts))
        .thenReturn(TruncatedTokenStream.reasoningExhausted(starts));

    var thrown =
        assertThrows(
            AiResponseTruncatedException.class, () -> service.review(session, PROMPT_INPUTS));

    assertEquals(2, starts.get(), "one repeat with reasoning off, then no further retries");
    assertEquals("", thrown.partialBody());
    assertEquals(30_000, thrown.inputTokens(), "the cut call's usage rides the failure");
    assertEquals(65_536, thrown.outputTokens());
    verify(parser, never()).parse(anyString());
  }

  /** Deliberation prose, the shape #893's repeat wrote into content: no object opens in it. */
  private static String deliberation(int chars) {
    var prose = new StringBuilder();
    while (prose.length() < chars) {
      prose.append(
          "Let me look at the diff again. Wait, the guard in `func load()` returns early. ");
    }
    return prose.substring(0, chars);
  }

  /**
   * Stubs the review stream: a no-content cap first, then {@code repeat} for the step-down, which
   * goes out at none so the guard watches it (#893).
   */
  private java.util.concurrent.atomic.AtomicInteger stubStepDownRepeat(TokenStream repeat) {
    when(reasoning.repeatEffort()).thenReturn(Optional.of("none"));
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(
            invocation ->
                calls.incrementAndGet() == 1
                    ? TruncatedTokenStream.reasoningExhausted(starts)
                    : repeat);
    return calls;
  }

  /**
   * #893 — the inlined shape: with reasoning disabled the model writes its deliberation into
   * content, charged to the same allowance. The repeat is stopped once its content runs the guard's
   * bound with no answer begun, instead of being billed the cap a second time, and the call fails
   * with the first call's truncation — the one billed at the cap — stating what the repeat showed.
   */
  @Test
  void aRepeatThatWritesItsDeliberationIntoContentIsStoppedInsteadOfBilledTheCapAgain() {
    ReviewSession session = reviewSession();
    var calls =
        stubStepDownRepeat(
            new FakeTokenStream(
                deliberation(4 * InlinedDeliberationGuard.BOUND_CHARS) + "{\"findings\":[]}", 400));

    var thrown =
        assertThrows(
            AiResponseTruncatedException.class, () -> service.review(session, PROMPT_INPUTS));

    assertEquals(2, calls.get(), "one repeat, stopped, and never retried");
    assertEquals(
        InlinedDeliberationGuard.BOUND_CHARS,
        thrown.report().inlinedDeliberationChars(),
        "stopped at the bound, not at the cap");
    assertEquals(65_536, thrown.outputTokens(), "the figures are the call billed at the cap");
    assertEquals(30_000, thrown.inputTokens());
    assertEquals("", thrown.partialBody(), "nothing of the deliberation is offered for salvage");
    assertTrue(
        thrown.getMessage().contains("wrote its deliberation into the response instead, and the"),
        thrown.getMessage());
    verify(parser, never()).parse(anyString());
    verify(tokenLedger).recordReasoningStepDown(42L);
    verify(tokenLedger).recordReasoningRepeatStopped(42L);
  }

  /**
   * #893 — the shape where today's step-down works: reasoning lives in its own channel, so the
   * repeat's content is the answer from its first characters. An answer longer than the guard's
   * bound, behind a short lead-in and a code fence, is not mistaken for deliberation.
   */
  @Test
  void aRepeatWhoseContentIsTheAnswerRunsPastTheBoundUntouched() {
    ReviewSession session = reviewSession();
    var answer =
        "Here is the review.\n```json\n{\"findings\": [{\"title\": \""
            + "x".repeat(2 * InlinedDeliberationGuard.BOUND_CHARS)
            + "\"}]}\n```";
    var calls = stubStepDownRepeat(new FakeTokenStream(answer, 400));
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parse(answer)).thenReturn(parsed);

    assertSame(parsed, service.review(session, PROMPT_INPUTS));

    assertEquals(2, calls.get());
    verify(tokenLedger).recordReasoningStepDown(42L);
    verify(tokenLedger, never()).recordReasoningRepeatStopped(anyLong());
  }

  /**
   * #893 — the guard leans towards letting the repeat run: deliberation that quotes an object
   * before the bound is not told apart from an answer, and ends as the repeat always did.
   */
  @Test
  void aRepeatWhoseDeliberationQuotesAnObjectBeforeTheBoundIsLeftToRun() {
    ReviewSession session = reviewSession();
    var content =
        "Let me check package.json: {\"name\": \"app\"} changed its version. "
            + deliberation(2 * InlinedDeliberationGuard.BOUND_CHARS);
    var calls = stubStepDownRepeat(new FakeTokenStream(content, 400));
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parse(content)).thenReturn(parsed);

    assertSame(parsed, service.review(session, PROMPT_INPUTS));

    assertEquals(2, calls.get());
    verify(tokenLedger, never()).recordReasoningRepeatStopped(anyLong());
  }

  /**
   * #1173 — a repeat at low keeps its reasoning in the provider's channel, so it is not watched:
   * prose past the bound is parsed as any other answer.
   */
  @Test
  void aRepeatAtLowIsNotWatchedForItsProse() {
    ReviewSession session = reviewSession();
    var content = deliberation(2 * InlinedDeliberationGuard.BOUND_CHARS);
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(
            invocation ->
                calls.incrementAndGet() == 1
                    ? TruncatedTokenStream.reasoningExhausted(starts)
                    : new FakeTokenStream(content, 400));
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parse(content)).thenReturn(parsed);

    assertSame(parsed, service.review(session, PROMPT_INPUTS));

    assertEquals(2, calls.get());
    verify(tokenLedger).recordReasoningStepDown(anyLong());
    verify(tokenLedger, never()).recordReasoningRepeatStopped(anyLong());
  }

  /**
   * #893 — only the step-down's repeat is watched: a call at the configured effort that opens with
   * prose past the bound is parsed (and rejected, if it must be) exactly as before.
   */
  @Test
  void aCallAtTheConfiguredEffortIsNeverStoppedForItsProse() {
    ReviewSession session = reviewSession();
    var content = deliberation(2 * InlinedDeliberationGuard.BOUND_CHARS);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenReturn(new FakeTokenStream(content, 400));
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parse(content)).thenReturn(parsed);

    assertSame(parsed, service.review(session, PROMPT_INPUTS));

    verify(tokenLedger, never()).recordReasoningStepDown(anyLong());
    verify(tokenLedger, never()).recordReasoningRepeatStopped(anyLong());
  }

  /**
   * #893 — the summary call on the concise lane steps down on the same terms, so its repeat is
   * watched the same way, and the report names the concise lane's own effort setting.
   */
  @Test
  void aConciseRepeatThatDeliberatesInContentIsStoppedToo() {
    when(reasoning.repeatEffort()).thenReturn(Optional.of("none"));
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    ReviewSession session = reviewSession();
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenAnswer(
            invocation ->
                calls.incrementAndGet() == 1
                    ? TruncatedTokenStream.reasoningExhausted(starts)
                    : new FakeTokenStream(deliberation(InlinedDeliberationGuard.BOUND_CHARS)));
    var inputs = new AiReviewService.SummaryInputs("ctx", "[]", "files", "", "");

    var thrown =
        assertThrows(AiResponseTruncatedException.class, () -> service.summarize(session, inputs));

    assertEquals(2, calls.get());
    assertTrue(thrown.conciseModelImplicated());
    assertTrue(
        thrown.report().describe(TruncationReport.PLAIN).contains("AI_REASONING_EFFORT_CONCISE"),
        thrown.getMessage());
    verify(parser, never()).parseSummary(anyString());
    verify(tokenLedger).recordReasoningRepeatStopped(42L);
  }

  /** #839 — a length stop that produced content is the answer outgrowing the cap; no repeat. */
  @Test
  void aLengthStopWithContentIsNotRepeatedWithReasoningDisabled() {
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(invocation -> new TruncatedTokenStream("{\"findings\":[", starts));

    assertThrows(AiResponseTruncatedException.class, () -> service.review(session, PROMPT_INPUTS));

    assertEquals(1, starts.get());
    verify(tokenLedger, never()).recordReasoningStepDown(anyLong());
  }

  /**
   * #1169 — with reasoning off in config nothing is sent and the provider's default effort applies;
   * a model that reasons by default can spend the whole cap that way. The repeat sends the lane's
   * effort as it would go out with reasoning on, not {@code none}, which glm-5.3-flash ignored.
   */
  @Test
  void aNoContentLengthStopWhileReasoningIsOffInConfigIsRepeatedAtTheLanesEffort() {
    when(reasoning.enabled()).thenReturn(false);
    when(reasoning.effort()).thenReturn("Low");
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    var effortPerCall = new java.util.ArrayList<String>();
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(
            invocation -> {
              effortPerCall.add(ReasoningRepeat.current());
              return effortPerCall.size() == 1
                  ? TruncatedTokenStream.reasoningExhausted(starts)
                  : new FakeTokenStream("{\"findings\":[]}");
            });
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parse("{\"findings\":[]}")).thenReturn(parsed);

    var response = service.review(session, PROMPT_INPUTS);

    assertSame(parsed, response, "the repeat's answer is the review's");
    assertEquals(java.util.Arrays.asList(null, "low"), effortPerCall);
    verify(tokenLedger).recordReasoningStepDown(42L);
  }

  /**
   * #1169 — the summary call on the concise lane, with reasoning off in config, repeats at the
   * concise lane's own effort ({@code low} when unset), whatever the active lane's effort is.
   */
  @Test
  void aNoContentSummaryCapWhileReasoningIsOffIsRepeatedAtTheConciseEffort() {
    when(reasoning.enabled()).thenReturn(false);
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    var effortPerCall = new java.util.ArrayList<String>();
    ReviewSession session = reviewSession();
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenAnswer(
            invocation -> {
              effortPerCall.add(ReasoningRepeat.current());
              return effortPerCall.size() == 1
                  ? TruncatedTokenStream.reasoningExhausted(starts)
                  : new FakeTokenStream("{\"findings\":[]}");
            });
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parseSummary("{\"findings\":[]}")).thenReturn(parsed);

    var response =
        service.summarize(session, new AiReviewService.SummaryInputs("ctx", "[]", "files", "", ""));

    assertSame(parsed, response);
    assertEquals(java.util.Arrays.asList(null, "low"), effortPerCall);
  }

  /** #839 — a lane already at {@code none} would repeat the identical call; it does not. */
  @Test
  void aNoContentLengthStopAtEffortNoneIsNotRepeated() {
    when(reasoning.effort()).thenReturn("None");
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(invocation -> TruncatedTokenStream.reasoningExhausted(starts));

    assertThrows(AiResponseTruncatedException.class, () -> service.review(session, PROMPT_INPUTS));

    assertEquals(1, starts.get());
    verify(tokenLedger, never()).recordReasoningStepDown(anyLong());
  }

  /**
   * #839 — the final summary call shares the loop, so a no-content cap on the concise lane steps
   * down the same way, from the lane's own effort (#567) to low (#1173).
   */
  @Test
  void aNoContentSummaryCapIsRepeatedAtLowOnTheConciseLane() {
    when(reasoning.conciseEffort()).thenReturn(Optional.of("high"));
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    var effortPerCall = new java.util.ArrayList<String>();
    ReviewSession session = reviewSession();
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenAnswer(
            invocation -> {
              effortPerCall.add(ReasoningRepeat.current());
              return effortPerCall.size() == 1
                  ? TruncatedTokenStream.reasoningExhausted(starts)
                  : new FakeTokenStream("{\"findings\":[]}");
            });
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parseSummary("{\"findings\":[]}")).thenReturn(parsed);

    var response =
        service.summarize(session, new AiReviewService.SummaryInputs("ctx", "[]", "files", "", ""));

    assertSame(parsed, response);
    assertEquals(1, starts.get());
    assertEquals(java.util.Arrays.asList(null, "low"), effortPerCall);
    verify(tokenLedger).recordReasoningStepDown(42L);
  }

  @Test
  void shouldNotBroadcastRetryEventsForATruncatedResponse() {
    // The dashboard must not show a retry that never happens.
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(invocation -> new TruncatedTokenStream("{\"findings\":[", starts));

    assertThrows(AiResponseTruncatedException.class, () -> service.review(session, PROMPT_INPUTS));

    verify(broadcaster, never())
        .broadcast(
            argThat(
                event ->
                    SessionEventBroadcaster.SessionEvent.TYPE_RETRY.equals(event.type())
                        || SessionEventBroadcaster.SessionEvent.TYPE_STREAM_FAILED.equals(
                            event.type())));
  }

  @Test
  void aTruncationCarriesTheBufferedPartialBody() {
    // #500: the streamed text received before the cut is the salvage input — well-formed JSON up
    // to the cut point. It must travel on the typed exception; today it is buffered and then
    // discarded, leaving the disclose step nothing to salvage from.
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    ReviewSession session = reviewSession();
    var partial = "{\"findings\":[{\"file\":\"A";
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(invocation -> new TruncatedTokenStream(partial, starts));

    var thrown =
        assertThrows(
            AiResponseTruncatedException.class, () -> service.review(session, PROMPT_INPUTS));

    assertEquals(partial, thrown.partialBody());
    assertFalse(thrown.conciseModelImplicated(), "the single-call review runs on the active model");
  }

  @Test
  void aTruncatedSummaryImplicatesTheConciseModel() {
    // #500 scope B: the summary call runs on the concise named model, whose cap is
    // REVIEW_CONCISE_MAX_OUTPUT_TOKENS — downstream copy must be able to name that knob rather
    // than only the active model's max-output-tokens.
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    ReviewSession session = reviewSession();
    var partial = "{\"summary\":{\"total_findings\":2,\"cri";
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenAnswer(invocation -> new TruncatedTokenStream(partial, starts));

    var inputs = new AiReviewService.SummaryInputs("ctx", "[]", "files", "", "");
    var thrown =
        assertThrows(AiResponseTruncatedException.class, () -> service.summarize(session, inputs));

    assertEquals(1, starts.get(), "no-retry must hold on the summary lane too");
    assertTrue(thrown.conciseModelImplicated());
    assertEquals(partial, thrown.partialBody(), "the marked copy must keep the salvage input");
  }

  @Test
  void aTruncatedSummarysMessageNamesTheSameCapItsConciseFlagDoes() {
    // #581: the message and the concise flag are two halves of one statement about which cap cut
    // the call. Built apart — active-model wording at the stream site, the flag patched on after
    // the throw — they drifted: a summary truncation carried conciseModelImplicated=true next to
    // a message telling the operator to raise a knob that, per that very flag, does not cap it.
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    ReviewSession session = reviewSession();
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenAnswer(
            invocation -> new TruncatedTokenStream("{\"summary\":{\"total_findings\":2", starts));

    var inputs = new AiReviewService.SummaryInputs("ctx", "[]", "files", "", "");
    var thrown =
        assertThrows(AiResponseTruncatedException.class, () -> service.summarize(session, inputs));

    assertTrue(thrown.conciseModelImplicated(), "the summary call runs on the concise named model");
    assertTrue(
        thrown.getMessage().contains("raise REVIEW_CONCISE_MAX_OUTPUT_TOKENS"),
        "the message must name the cap its own flag points at: " + thrown.getMessage());
    assertFalse(
        thrown.getMessage().contains("Raise the active model's max-output-tokens"),
        "the active model's cap does not bound the concise binding: " + thrown.getMessage());
  }

  @Test
  void aStreamedStopShortOfTheLicensedCapStatesTheFiguresAndDoesNotAdviseRaisingIt() {
    // #895, the production shape: the request licensed 96000, the provider billed 65536 and
    // stopped. The message states both next to the prompt tokens, keeps the character count only
    // as the size of what reached the salvage step, and does not name the setting as a remedy.
    var capped =
        new AiReviewService(
            prReviewer,
            prSummarizer,
            parser,
            config,
            broadcaster,
            tokenLedger,
            callGate,
            TestResponseCaps.of(96_000, 8192),
            repairService);
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(
            invocation ->
                TruncatedTokenStream.withUsage(
                    "{\"findings\":[", new TokenUsage(163_342, 65_536), starts));

    var session = reviewSession();

    var thrown =
        assertThrows(
            AiResponseTruncatedException.class, () -> capped.review(session, PROMPT_INPUTS));

    var message = thrown.getMessage();
    assertTrue(message.contains("13 characters arrived before the cut"), message);
    assertTrue(
        message.contains(
            "licensed max_tokens=96000 (from thrillhousebot.ai.models.\""
                + TestResponseCaps.MODEL
                + "\".max-output-tokens); billed 65536 completion tokens, 163342 prompt tokens"),
        message);
    assertTrue(message.contains("30464 tokens short of the licensed cap"), message);
    assertFalse(message.contains("Raise the active model's"), message);
    assertEquals(TruncationReport.Stop.SHORT_OF_CAP, thrown.report().stop());
  }

  @Test
  void aTruncatedReviewKeepsTheActiveModelsRemedy() {
    // The other half of the same guarantee: the review lane is bound to the active model, so its
    // truncation must keep naming max-output-tokens — the lane decides the wording, not a default.
    var starts = new java.util.concurrent.atomic.AtomicInteger();
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(invocation -> new TruncatedTokenStream("{\"findings\":[", starts));

    var thrown =
        assertThrows(
            AiResponseTruncatedException.class, () -> service.review(session, PROMPT_INPUTS));

    assertFalse(thrown.conciseModelImplicated());
    assertTrue(
        thrown.getMessage().contains("Raise the active model's max-output-tokens"),
        thrown.getMessage());
    assertFalse(
        thrown.getMessage().contains("REVIEW_CONCISE_MAX_OUTPUT_TOKENS"), thrown.getMessage());
  }

  /** The body Ollama cloud answers with when no concurrent request slot freed in time (#838). */
  private static final String SLOT_REFUSAL =
      "{\"error\":\"timed out waiting for a concurrent request slot\"}";

  @Test
  void aSecondCallWaitsForTheOnlySlotAndNeverOverlapsTheFirst() throws Exception {
    // #838: two batches of one review (or two reviews) against a ceiling of 1. The first holds its
    // stream open until the test ends it, so the second call's only options are to queue on the
    // gate or to open a second stream beside it; which one happened is read, not timed.
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));
    var gate = new ModelCallGate(1, Duration.ofSeconds(30), System::nanoTime);
    var limited = serviceGatedBy(gate);
    var inFlight = new AtomicInteger();
    var maxInFlight = new AtomicInteger();
    var first = new ControlledTokenStream(inFlight, maxInFlight, gate::availableSlots);
    var second = new ControlledTokenStream(inFlight, maxInFlight, gate::availableSlots);
    stubReviewStreams(first, second);
    var session = reviewSession();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var firstCall = executor.submit(() -> limited.reviewBatch(session, PROMPT_INPUTS, 1, 2));
      assertTrue(first.started().await(10, TimeUnit.SECONDS), "the first call must open a stream");
      var secondCall = executor.submit(() -> limited.reviewBatch(session, PROMPT_INPUTS, 2, 2));

      awaitCondition(() -> gate.queuedCalls() > 0 || second.hasStarted());
      assertFalse(
          second.hasStarted(),
          "the second call opened its stream while the first held the only slot");

      first.complete("{\"findings\":[]}");
      assertNotNull(firstCall.get(10, TimeUnit.SECONDS));
      assertTrue(
          second.started().await(10, TimeUnit.SECONDS),
          "the freed slot must go to the waiting call");
      second.complete("{\"findings\":[]}");
      assertNotNull(secondCall.get(10, TimeUnit.SECONDS));
    }
    assertEquals(1, maxInFlight.get(), "no two streams may be open at once under a ceiling of 1");
    assertEquals(1, gate.availableSlots(), "both calls must return the slot");
  }

  @Test
  void aCallHoldsItsSlotWhileItRunsAndReturnsItWhenTheStreamFails() {
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    var gate = new ModelCallGate(1, Duration.ofSeconds(30), System::nanoTime);
    var slotsWhileRunning = new AtomicInteger(-1);
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(
            invocation -> {
              slotsWhileRunning.set(gate.availableSlots());
              return new ErrorTokenStream(new RuntimeException("provider down"));
            });
    var limited = serviceGatedBy(gate);
    var session = reviewSession();

    assertThrows(AiReviewException.class, () -> limited.review(session, PROMPT_INPUTS));

    assertEquals(0, slotsWhileRunning.get(), "the call must hold the only slot while it runs");
    assertEquals(1, gate.availableSlots(), "a failed call must return its slot");
  }

  @Test
  void aCallThatTimesOutReturnsItsSlot() {
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    var gate = new ModelCallGate(1, Duration.ofSeconds(30), System::nanoTime);
    var hanging =
        new ControlledTokenStream(new AtomicInteger(), new AtomicInteger(), gate::availableSlots);
    stubReviewStreams(hanging);
    var limited = serviceGatedBy(gate);
    var session = reviewSession();

    assertThrows(AiReviewException.class, () -> limited.reviewBatch(session, PROMPT_INPUTS, 1, 1));

    assertEquals(0, hanging.slotsAtStart(), "the call must hold the only slot while it runs");
    assertEquals(1, gate.availableSlots(), "a call that timed out must return its slot");
  }

  @Test
  void anInterruptedCallReturnsItsSlot() throws Exception {
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    var gate = new ModelCallGate(1, Duration.ofSeconds(30), System::nanoTime);
    var hanging =
        new ControlledTokenStream(new AtomicInteger(), new AtomicInteger(), gate::availableSlots);
    stubReviewStreams(hanging);
    var limited = serviceGatedBy(gate);
    var session = reviewSession();
    var thrown = new AtomicReference<Throwable>();

    var worker =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    limited.reviewBatch(session, PROMPT_INPUTS, 1, 1);
                  } catch (RuntimeException e) {
                    thrown.set(e);
                  }
                });
    assertTrue(hanging.started().await(10, TimeUnit.SECONDS), "the call must open its stream");
    worker.interrupt();
    worker.join(10_000);

    assertFalse(worker.isAlive());
    assertInstanceOf(AiReviewException.class, thrown.get());
    assertEquals(0, hanging.slotsAtStart(), "the call must hold the only slot while it runs");
    assertEquals(1, gate.availableSlots(), "an interrupted call must return its slot");
  }

  @Test
  void aCallThatFindsNoFreeSlotInTimeIsNeverSent() {
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    var gate = new ModelCallGate(1, Duration.ofMillis(50), System::nanoTime);
    var limited = serviceGatedBy(gate);
    var session = reviewSession();

    try (var _ = gate.acquire("a call holding the only slot")) {
      var thrown =
          assertThrows(AiReviewException.class, () -> limited.review(session, PROMPT_INPUTS));

      verify(prReviewer, never()).reviewStream(any(AiReviewService.PromptInputs.class));
      assertTrue(
          thrown.getCause().getMessage().contains("AI_MAX_CONCURRENT_CALLS=1"),
          thrown.getCause().getMessage());
    }
  }

  @Test
  void aConcurrentSlotRefusalWaitsTheBackoffCeilingBeforeTheNextAttempt() {
    // #838: the provider already queued this request and gave up on it, so the slot it needs is
    // not seconds away. The exponential schedule would retry after its base delay (1 ms here).
    var slept =
        retrySleepsAfter(
            new ErrorTokenStream(new RateLimitException(new HttpException(429, SLOT_REFUSAL))));

    assertEquals(List.of(Duration.ofSeconds(30)), slept);
  }

  @Test
  void aSlotRefusalSentWithAnotherStatusIsStillAThrottle() {
    var slot503 = new InternalServerException(new HttpException(503, SLOT_REFUSAL));

    assertEquals(List.of(Duration.ofSeconds(30)), retrySleepsAfter(new ErrorTokenStream(slot503)));
  }

  @Test
  void anyRateLimitRefusalWaitsTheBackoffCeiling() {
    var rateLimited = new RateLimitException(new HttpException(429, "Too Many Requests"));

    assertEquals(
        List.of(Duration.ofSeconds(30)), retrySleepsAfter(new ErrorTokenStream(rateLimited)));
  }

  @Test
  void anOrdinaryFailureKeepsTheExponentialBackoff() {
    assertEquals(
        List.of(Duration.ofMillis(1)),
        retrySleepsAfter(new ErrorTokenStream(new RuntimeException("connection reset"))));
  }

  @Test
  void aBare429IsAThrottle() {
    assertEquals(
        List.of(Duration.ofSeconds(30)),
        retrySleepsAfter(new ErrorTokenStream(new HttpException(429, "Too Many Requests"))));
  }

  @Test
  void anotherHttpErrorKeepsTheExponentialBackoff() {
    assertEquals(
        List.of(Duration.ofMillis(1)),
        retrySleepsAfter(new ErrorTokenStream(new HttpException(502, "Bad Gateway"))));
  }

  @Test
  void anInterruptDuringTheThrottleWaitEndsTheCallAndKeepsTheFlag() throws Exception {
    when(reviewConfig.maxAiRetries()).thenReturn(2);
    stubReviewStreams(
        new ErrorTokenStream(new RateLimitException(new HttpException(429, SLOT_REFUSAL))));
    var sleeping = new CountDownLatch(1);
    var spiedService = spy(service);
    doAnswer(
            invocation -> {
              sleeping.countDown();
              return invocation.callRealMethod();
            })
        .when(spiedService)
        .sleep(any(Duration.class));
    var session = reviewSession();
    var thrown = new AtomicReference<Throwable>();
    var stillInterrupted = new AtomicBoolean();

    var worker =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    spiedService.review(session, PROMPT_INPUTS);
                  } catch (RuntimeException e) {
                    thrown.set(e);
                    stillInterrupted.set(Thread.currentThread().isInterrupted());
                  }
                });
    assertTrue(sleeping.await(10, TimeUnit.SECONDS), "the refusal must lead to a wait");
    worker.interrupt();
    worker.join(10_000);

    assertFalse(worker.isAlive());
    assertInstanceOf(AiReviewException.class, thrown.get());
    assertEquals("Retry delay interrupted", thrown.get().getMessage());
    assertTrue(stillInterrupted.get(), "the interrupt flag must survive the wrapped exception");
  }

  /** The model override each review stream was opened under (#43), in order. */
  private List<String> recordReviewModels(TokenStream first, TokenStream... then) {
    var models = new CopyOnWriteArrayList<String>();
    var streams = new ArrayDeque<TokenStream>();
    streams.add(first);
    streams.addAll(List.of(then));
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(
            inv -> {
              models.add(String.valueOf(ModelOverride.current()));
              return streams.size() > 1 ? streams.poll() : streams.peek();
            });
    return models;
  }

  @Test
  void aRoutedReviewCallGoesToTheRoutedModelAndTheSummaryDoesNot() {
    // #43: the route is the review's, decided once and read off the ledger by every review call.
    when(tokenLedger.routedModel(42L)).thenReturn(Optional.of("cheap"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));
    var models =
        recordReviewModels(
            new FakeTokenStream("{\"findings\":[]}"), new FakeTokenStream("{\"findings\":[]}"));
    var summaryModels = new CopyOnWriteArrayList<String>();
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenAnswer(
            inv -> {
              summaryModels.add(String.valueOf(ModelOverride.current()));
              return new FakeTokenStream("{\"summary\":{}}");
            });
    when(parser.parseSummary(anyString()))
        .thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(reviewSession(), PROMPT_INPUTS);
    service.reviewBatch(reviewSession(), PROMPT_INPUTS, 1, 2);
    service.summarize(
        reviewSession(), new AiReviewService.SummaryInputs("ctx", "[]", "files", "", ""));

    assertEquals(List.of("cheap", "cheap"), models);
    assertEquals(List.of("null"), summaryModels, "the summary keeps the concise model");
    assertNull(ModelOverride.current(), "no override outlives the call");
  }

  @Test
  void aRateLimitMovesTheRemainingAttemptsToTheFallbackModelWithoutTheThrottleWait() {
    when(routing.fallbackModel()).thenReturn(Optional.of("backup"));
    when(reviewConfig.maxAiRetries()).thenReturn(3);
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));
    var models =
        recordReviewModels(
            new ErrorTokenStream(new RateLimitException(new HttpException(429, "slow down"))),
            new ErrorTokenStream(new HttpException(503, "Service Unavailable")),
            new FakeTokenStream("{\"findings\":[]}"));
    var slept = new CopyOnWriteArrayList<Duration>();
    var spiedService = spy(service);
    doAnswer(
            invocation -> {
              slept.add(invocation.getArgument(0));
              return null;
            })
        .when(spiedService)
        .sleep(any(Duration.class));

    spiedService.review(reviewSession(), PROMPT_INPUTS);

    assertEquals(List.of("null", "backup", "backup"), models, "once moved, the call stays");
    assertEquals(
        List.of(Duration.ofMillis(1), Duration.ofMillis(2)),
        slept,
        "the first fallback attempt goes to other capacity, so no 30 s throttle wait");
  }

  @Test
  void aFailureThatIsNotTheProvidersKeepsTheFirstModel() {
    when(routing.fallbackModel()).thenReturn(Optional.of("backup"));
    when(reviewConfig.maxAiRetries()).thenReturn(2);
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));
    var models =
        recordReviewModels(
            new ErrorTokenStream(new RuntimeException("connection reset")),
            new FakeTokenStream("{\"findings\":[]}"));

    service.review(reviewSession(), PROMPT_INPUTS);

    assertEquals(List.of("null", "null"), models);
  }

  @Test
  void aProviderFailureWithNoFallbackOrNoAttemptLeftStaysPut() {
    var session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(2);
    var models =
        recordReviewModels(new ErrorTokenStream(new HttpException(500, "Internal Server Error")));

    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));
    assertEquals(List.of("null", "null"), models, "no fallback configured");

    when(routing.fallbackModel()).thenReturn(Optional.of("backup"));
    when(reviewConfig.maxAiRetries()).thenReturn(1);
    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));
    assertEquals(List.of("null", "null", "null"), models, "the last attempt has nothing to move");
  }

  @Test
  void aBlankFallbackModelIsNoFallback() {
    var session = reviewSession();
    when(routing.fallbackModel()).thenReturn(Optional.of("  "));
    when(reviewConfig.maxAiRetries()).thenReturn(2);
    var models = recordReviewModels(new ErrorTokenStream(new HttpException(503, "Unavailable")));

    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    assertEquals(List.of("null", "null"), models);
  }

  @Test
  void aRoutedCallFallsBackFromTheRoutedModel() {
    var session = reviewSession();
    when(tokenLedger.routedModel(42L)).thenReturn(Optional.of("cheap"));
    when(routing.fallbackModel()).thenReturn(Optional.of("cheap"));
    when(reviewConfig.maxAiRetries()).thenReturn(2);
    var models =
        recordReviewModels(new ErrorTokenStream(new ModelNotFoundException("no such model")));

    assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    assertEquals(
        List.of("cheap", "cheap"), models, "a fallback that is the current model moves nothing");
  }

  @Test
  void providerFailuresAreThrottlesServerErrorsAndUnknownModels() {
    assertTrue(AiReviewService.isProviderFailure(new RateLimitException("slow down")));
    assertTrue(
        AiReviewService.isProviderFailure(
            new AiReviewException("wrapped", 1, new InternalServerException("boom"))));
    assertTrue(AiReviewService.isProviderFailure(new HttpException(502, "Bad Gateway")));
    assertTrue(AiReviewService.isProviderFailure(new ModelNotFoundException("gone")));
    assertFalse(AiReviewService.isProviderFailure(new HttpException(400, "Bad Request")));
    assertFalse(AiReviewService.isProviderFailure(new RuntimeException("connection reset")));
  }

  /**
   * #1329: a rejected key is sent again by every attempt and by the fallback model, so the call
   * ends on its first attempt with no wait, no retry event, no repair and no fallback move.
   */
  @Test
  void aRejectedKeyEndsTheReviewCallOnItsFirstAttempt() {
    for (var rejection :
        List.<RuntimeException>of(
            new HttpException(401, "Incorrect API key provided: sk-abc***"),
            new HttpException(403, "Forbidden"),
            new AuthenticationException("invalid key"),
            new RuntimeException("wrapped", new HttpException(401, "Unauthorized")))) {
      reset(prReviewer, broadcaster, repairService);
      when(routing.fallbackModel()).thenReturn(Optional.of("backup"));
      var models = recordReviewModels(new ErrorTokenStream(rejection));
      var spiedService = spy(service);
      var session = reviewSession();

      var thrown =
          assertThrows(
              AiApiKeyRejectedException.class, () -> spiedService.review(session, PROMPT_INPUTS));

      assertTrue(
          thrown.getMessage().startsWith("The AI provider rejected the API key"),
          thrown.getMessage());
      assertTrue(thrown.getMessage().endsWith("check AI_API_KEY"), thrown.getMessage());
      assertFalse(thrown.getMessage().contains("sk-abc"), "the provider body is never echoed");
      assertEquals(List.of("null"), models, "one attempt, never on the fallback model");
      verify(spiedService, never()).sleep(any(Duration.class));
      verifyNoInteractions(repairService);
      verify(broadcaster, never())
          .broadcast(
              argThat(
                  event -> SessionEventBroadcaster.SessionEvent.TYPE_RETRY.equals(event.type())));
    }
  }

  @Test
  void aFailedCallGetsThreeAttemptsByDefault() throws Exception {
    // #1329: down from 5, in the config interface and in the shipped properties alike.
    var declared =
        ThrillhouseConfig.ReviewConfig.class
            .getMethod("maxAiRetries")
            .getAnnotation(io.smallrye.config.WithDefault.class)
            .value();
    assertEquals("3", declared);
    var shipped = new java.util.Properties();
    try (var in =
        java.nio.file.Files.newInputStream(
            java.nio.file.Path.of("src/main/resources/application.properties"))) {
      shipped.load(in);
    }
    assertEquals("3", shipped.getProperty("thrillhousebot.review.max-ai-retries"));
  }

  @Test
  void aRejectedKeyNamesItsStatusWhenTheProviderSentOne() {
    assertEquals(
        "The AI provider rejected the API key (HTTP 403); check AI_API_KEY",
        AiApiKeyRejectedException.classify(new HttpException(403, "Forbidden"))
            .orElseThrow()
            .getMessage());
    assertEquals(
        "The AI provider rejected the API key; check AI_API_KEY",
        AiApiKeyRejectedException.classify(new AuthenticationException("bad key"))
            .orElseThrow()
            .getMessage());
    var existing = new AiApiKeyRejectedException("rejected", null);
    assertSame(
        existing,
        AiApiKeyRejectedException.classify(new RuntimeException("wrapped", existing))
            .orElseThrow());
  }

  @Test
  void onlyA401A403OrAnAuthenticationFailureIsARejectedKey() {
    assertTrue(AiApiKeyRejectedException.isRejectedKey(new HttpException(401, "Unauthorized")));
    assertTrue(AiApiKeyRejectedException.isRejectedKey(new AuthenticationException("bad key")));
    assertFalse(AiApiKeyRejectedException.isRejectedKey(new HttpException(400, "Bad Request")));
    assertFalse(AiApiKeyRejectedException.isRejectedKey(new HttpException(429, "slow down")));
    assertFalse(AiApiKeyRejectedException.isRejectedKey(new HttpException(500, "Server Error")));
    assertFalse(AiApiKeyRejectedException.isRejectedKey(new RuntimeException("connection reset")));
    assertFalse(AiApiKeyRejectedException.findIn(new RuntimeException("x")).isPresent());
  }

  @Test
  void aRejectedKeyEndsTheSummaryCallOnItsFirstAttempt() {
    ReviewSession session = reviewSession();
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(new ErrorTokenStream(new HttpException(401, "Unauthorized")));
    var spiedService = spy(service);
    var inputs = new AiReviewService.SummaryInputs("ctx", "[]", "files", "", "");

    var thrown =
        assertThrows(
            AiApiKeyRejectedException.class, () -> spiedService.summarize(session, inputs));

    assertEquals(1, thrown.attempts());
    verify(prSummarizer, times(1))
        .summarizeStream(anyString(), anyString(), anyString(), anyString(), anyString());
    verify(spiedService, never()).sleep(any(Duration.class));
  }

  @Test
  void aRepairRejectedForItsKeyEndsTheCallInsteadOfTakingTheFullRetry() {
    ReviewSession session = reviewSession();
    stubReviewStreams(new FakeTokenStream("not json"), new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString()))
        .thenThrow(new IllegalArgumentException("Model response is not valid review JSON"));
    var rejection =
        AiApiKeyRejectedException.classify(new HttpException(401, "Unauthorized")).orElseThrow();
    when(repairService.repair(anyLong(), any(), anyString(), any())).thenThrow(rejection);
    var spiedService = spy(service);

    assertSame(
        rejection,
        assertThrows(
            AiApiKeyRejectedException.class, () -> spiedService.review(session, PROMPT_INPUTS)));

    verifyReviewStreamCalls(1);
    verify(spiedService, never()).sleep(any(Duration.class));
  }

  @Test
  void otherFailuresStillTakeTheRetryBudget() {
    for (var failure :
        List.<RuntimeException>of(
            new HttpException(500, "Internal Server Error"),
            new RateLimitException(new HttpException(429, "slow down")),
            new HttpException(400, "Bad Request"))) {
      reset(prReviewer);
      var models = recordReviewModels(new ErrorTokenStream(failure));
      var spiedService = spy(service);
      doNothing().when(spiedService).sleep(any(Duration.class));
      var session = reviewSession();

      var thrown =
          assertThrows(AiReviewException.class, () -> spiedService.review(session, PROMPT_INPUTS));

      assertFalse(thrown instanceof AiApiKeyRejectedException);
      assertEquals(3, models.size(), "the whole budget of three attempts");
      verify(spiedService, times(2)).sleep(any(Duration.class));
    }
  }

  /** Runs a two-attempt review whose first stream is {@code failing}; returns the waits between. */
  private List<Duration> retrySleepsAfter(TokenStream failing) {
    when(reviewConfig.maxAiRetries()).thenReturn(2);
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));
    stubReviewStreams(failing, new FakeTokenStream("{\"findings\":[]}"));
    var slept = new CopyOnWriteArrayList<Duration>();
    var spiedService = spy(service);
    doAnswer(
            invocation -> {
              slept.add(invocation.getArgument(0));
              return null;
            })
        .when(spiedService)
        .sleep(any(Duration.class));

    spiedService.review(reviewSession(), PROMPT_INPUTS);
    return slept;
  }

  private AiReviewService serviceGatedBy(ModelCallGate gate) {
    return new AiReviewService(
        prReviewer,
        prSummarizer,
        parser,
        config,
        broadcaster,
        tokenLedger,
        gate,
        responseCaps,
        repairService);
  }

  @Test
  void aRepairedAnswerContinuesTheReviewWithoutAFullRetry() {
    // #1079: the failed answer goes to one repair call, and its result is the call's answer.
    ReviewSession session = reviewSession();
    stubReviewStreams(new FakeTokenStream("{\"findings\": [{\"title\": \"t\",}]}"));
    var refusal = new IllegalArgumentException("Model response is not valid review JSON");
    when(parser.parse(anyString())).thenThrow(refusal);
    var repaired = new ReviewResponse(List.of(), List.of(), null);
    when(repairService.repair(anyLong(), any(), anyString(), any()))
        .thenReturn(Optional.of(new ResponseRepairService.Repair(repaired, "{}")));

    assertSame(repaired, service.review(session, PROMPT_INPUTS));

    verifyReviewStreamCalls(1);
    verify(repairService)
        .repair(
            ReviewTokenLedger.keyFor(session),
            AiResponses.ModelLane.ACTIVE,
            "{\"findings\": [{\"title\": \"t\",}]}",
            refusal);
    var captor = ArgumentCaptor.forClass(SessionEventBroadcaster.SessionEvent.class);
    verify(broadcaster, atLeast(0)).broadcast(captor.capture());
    assertTrue(captor.getAllValues().stream().noneMatch(e -> "review.retry".equals(e.type())));
  }

  @Test
  void aFailedRepairLeavesTheFullRetryAsItWas() {
    ReviewSession session = reviewSession();
    stubReviewStreams(new FakeTokenStream("not json"), new FakeTokenStream("{\"findings\":[]}"));
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parse(anyString()))
        .thenThrow(new IllegalArgumentException("Model response is not valid review JSON"))
        .thenReturn(parsed);
    when(repairService.repair(anyLong(), any(), anyString(), any())).thenReturn(Optional.empty());

    assertSame(parsed, service.review(session, PROMPT_INPUTS));

    verifyReviewStreamCalls(2);
    verify(repairService, times(1)).repair(anyLong(), any(), anyString(), any());
  }

  @Test
  void aRejectedRepairTakesTheFullRetryAndNoneOfItsFindingsAreKept() {
    // #1176: a repair that writes A twice in place of A and B is rejected, and the retry answers.
    ReviewSession session = reviewSession();
    var failed = "{\"findings\": [{\"title\": \"A\"}, {\"title\": \"B\"},]}";
    stubReviewStreams(new FakeTokenStream(failed), new FakeTokenStream("{\"findings\":[]}"));
    var reviewParser = new ReviewResponseParser(new ObjectMapper());
    var retried = reviewParser.parse("{\"findings\": [{\"title\": \"A\"}, {\"title\": \"B\"}]}");
    when(parser.parse(anyString()))
        .thenThrow(new IllegalArgumentException("Model response is not valid review JSON"))
        .thenReturn(retried);
    when(reviewConfig.responseRepairEnabled()).thenReturn(true);
    var repairer = mock(ResponseRepairer.class);
    when(repairer.repair(anyString(), anyString(), anyString()))
        .thenReturn(AiResults.aiOk("{\"findings\": [{\"title\": \"A\"}, {\"title\": \"A\"}]}"));
    var repairing =
        new AiReviewService(
            prReviewer,
            prSummarizer,
            parser,
            config,
            broadcaster,
            tokenLedger,
            callGate,
            responseCaps,
            new ResponseRepairService(
                repairer,
                mock(SummaryResponseRepairer.class),
                reviewParser,
                new ObjectMapper(),
                tokenLedger,
                responseCaps,
                config));

    assertSame(retried, repairing.review(session, PROMPT_INPUTS));

    verifyReviewStreamCalls(2);
    verify(repairer)
        .repair(
            anyString(),
            anyString(),
            argThat(answer -> failed.equals(PromptTemplateEscaper.unfence(answer))));
  }

  @Test
  void eachRefusedAttemptGetsOneRepairAndTheLastFailureStaysTheParsersRefusal() {
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(inv -> new FakeTokenStream("not json"));
    when(parser.parse(anyString()))
        .thenThrow(new IllegalArgumentException("Model response is not valid review JSON"));

    var thrown =
        assertThrows(AiReviewException.class, () -> service.review(session, PROMPT_INPUTS));

    verify(repairService, times(3)).repair(anyLong(), any(), anyString(), any());
    var refusal = Throwables.findCause(thrown, IllegalArgumentException.class).orElseThrow();
    assertEquals("Model response is not valid review JSON", refusal.getMessage());
  }

  @Test
  void anEmptyAnswerIsNotRepaired() {
    ReviewSession session = reviewSession();
    stubReviewStreams(new FakeTokenStream(""), new FakeTokenStream("{\"findings\":[]}"));
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parse(anyString()))
        .thenThrow(new IllegalArgumentException("Model returned an empty response"))
        .thenReturn(parsed);

    assertSame(parsed, service.review(session, PROMPT_INPUTS));

    verifyNoInteractions(repairService);
  }

  @Test
  void transientFailuresAreNotRepaired() {
    // Timeouts, provider errors and throttles are retried as before, never handed to the repair.
    ReviewSession session = reviewSession();
    when(reviewConfig.maxAiRetries()).thenReturn(4);
    stubReviewStreams(
        new ErrorTokenStream(new InternalServerException("503 Service Unavailable")),
        new ErrorTokenStream(new RuntimeException("connection reset")),
        new ErrorTokenStream(new RateLimitException(new HttpException(429, SLOT_REFUSAL))),
        new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));
    var quick =
        new AiReviewService(
            prReviewer,
            prSummarizer,
            parser,
            config,
            broadcaster,
            tokenLedger,
            callGate,
            responseCaps,
            repairService) {
          @Override
          void sleep(Duration delay) {
            // The throttle's 30 s wait is not what this test is about.
          }
        };

    quick.review(session, PROMPT_INPUTS);

    verifyReviewStreamCalls(4);
    verifyNoInteractions(repairService);
  }

  @Test
  void aTimedOutAttemptIsNotRepaired() {
    ReviewSession session = reviewSession();
    when(reviewConfig.aiTimeoutSeconds()).thenReturn(1);
    stubReviewStreams(new HangingTokenStream(), new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString())).thenReturn(new ReviewResponse(List.of(), List.of(), null));

    service.review(session, PROMPT_INPUTS);

    verifyNoInteractions(repairService);
  }

  @Test
  void aLengthStopIsNotRepaired() {
    ReviewSession session = reviewSession();
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class)))
        .thenAnswer(
            invocation ->
                new TruncatedTokenStream("{\"findings\":[{\"file\":\"A", new AtomicInteger()));

    assertThrows(AiResponseTruncatedException.class, () -> service.review(session, PROMPT_INPUTS));

    verifyNoInteractions(repairService);
  }

  @Test
  void aRefusedSummaryAnswerIsRepairedOnTheConciseLane() {
    ReviewSession session = reviewSession();
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(new FakeTokenStream("{\"summary\": ["));
    when(parser.parseSummary(anyString()))
        .thenThrow(new IllegalArgumentException("Model response is not valid review JSON"));
    var repaired = new ReviewResponse(List.of(), List.of(), null);
    when(repairService.repair(anyLong(), eq(AiResponses.ModelLane.CONCISE), anyString(), any()))
        .thenReturn(Optional.of(new ResponseRepairService.Repair(repaired, "{}")));

    assertSame(
        repaired,
        service.summarize(
            session, new AiReviewService.SummaryInputs("ctx", "[]", "files", "", "")));
    verify(prSummarizer, times(1))
        .summarizeStream(anyString(), anyString(), anyString(), anyString(), anyString());
  }

  @Test
  void aRepairedSummaryAnswerGetsTheSameFileSummariesReAsk() {
    // rc15 review of #1168: the repaired answer skipped the re-ask a parsed one gets.
    ReviewSession session = reviewSession();
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(new FakeTokenStream("{\"summary\": {\"pr_purpose\": \"p\",}"));
    when(parser.parseSummary(anyString()))
        .thenThrow(new IllegalArgumentException("Model response is not valid review JSON"));
    var repairedBody = "{\"summary\": {\"pr_purpose\": \"p\", \"file_summaries\": \"a.py: x\"}}";
    var repaired =
        new ReviewResponse(
            List.of(),
            List.of(),
            ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose("p").build());
    when(repairService.repair(anyLong(), eq(AiResponses.ModelLane.CONCISE), anyString(), any()))
        .thenReturn(Optional.of(new ResponseRepairService.Repair(repaired, repairedBody)));
    when(parser.unreadFileSummaries(repairedBody)).thenReturn(Optional.of("a.py: x"));
    var rows = List.of(new ReviewResponse.FileSummary("a.py", "X"));
    when(repairService.fileSummaries(ReviewTokenLedger.keyFor(session), "a.py: x"))
        .thenReturn(Optional.of(rows));

    var response =
        service.summarize(session, new AiReviewService.SummaryInputs("ctx", "[]", "files", "", ""));

    assertEquals(rows, response.summary().fileSummaries());
    assertEquals("p", response.summary().prPurpose());
  }

  @Test
  void withTheStepOffNoRepairIsAnnouncedOrAsked() {
    // rc15 review of #1168: the log said a repair was asked for while the step was off.
    ReviewSession session = reviewSession();
    when(repairService.enabled()).thenReturn(false);
    stubReviewStreams(new FakeTokenStream("not json"), new FakeTokenStream("{\"findings\":[]}"));
    var parsed = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parse(anyString()))
        .thenThrow(new IllegalArgumentException("Model response is not valid review JSON"))
        .thenReturn(parsed);
    var logged = new CopyOnWriteArrayList<String>();
    var logger = Logger.getLogger(AiReviewService.class.getName());
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord entry) {
            logged.add(String.valueOf(entry.getMessage()));
          }

          @Override
          public void flush() {
            // nothing buffered
          }

          @Override
          public void close() {
            // nothing to release
          }
        };
    logger.addHandler(handler);
    try {
      assertSame(parsed, service.review(session, PROMPT_INPUTS));
    } finally {
      logger.removeHandler(handler);
    }

    verify(repairService, never()).repair(anyLong(), any(), anyString(), any());
    assertTrue(logged.stream().noneMatch(line -> line.contains("repair")), "logged: " + logged);
  }

  @Test
  void aSummaryWhoseFileSummariesArrivedAsAStringGetsThemFromOneReAsk() {
    // #1079, react ThrillhouseBot-test#273: 19 of 20 rows rendered "Not summarized".
    ReviewSession session = reviewSession();
    var raw = "{\"summary\": {\"pr_purpose\": \"p\", \"file_summaries\": \"a.py: adds X\"}}";
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenReturn(new FakeTokenStream(raw));
    var parsed =
        new ReviewResponse(
            List.of(),
            List.of(),
            ReviewResponse.Summary.builder()
                .overallAssessment("ok")
                .prPurpose("p")
                .descriptionGaps(List.of("gap"))
                .build());
    when(parser.parseSummary(raw)).thenReturn(parsed);
    when(parser.unreadFileSummaries(raw)).thenReturn(Optional.of("a.py: adds X"));
    var rows = List.of(new ReviewResponse.FileSummary("a.py", "Adds X"));
    when(repairService.fileSummaries(ReviewTokenLedger.keyFor(session), "a.py: adds X"))
        .thenReturn(Optional.of(rows));

    var response =
        service.summarize(session, new AiReviewService.SummaryInputs("ctx", "[]", "files", "", ""));

    assertEquals(rows, response.summary().fileSummaries());
    assertEquals("p", response.summary().prPurpose());
    assertEquals(List.of("gap"), response.summary().descriptionGaps());
  }

  @Test
  void aSummaryWithFileSummariesOrNoneToReadMakesNoReAsk() {
    ReviewSession session = reviewSession();
    when(prSummarizer.summarizeStream(
            anyString(), anyString(), anyString(), anyString(), anyString()))
        .thenAnswer(inv -> new FakeTokenStream("{}"));
    var withRows =
        new ReviewResponse(
            List.of(),
            List.of(),
            ReviewResponse.Summary.builder()
                .overallAssessment("ok")
                .prPurpose("p")
                .fileSummaries(List.of(new ReviewResponse.FileSummary("a.py", "x")))
                .build());
    var noRows =
        new ReviewResponse(
            List.of(),
            List.of(),
            ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose("p").build());
    var noSummary = new ReviewResponse(List.of(), List.of(), null);
    when(parser.parseSummary(anyString())).thenReturn(withRows, noRows, noSummary, noRows);
    when(parser.unreadFileSummaries(anyString()))
        .thenReturn(Optional.empty(), Optional.of("a.py: x"));
    var inputs = new AiReviewService.SummaryInputs("ctx", "[]", "files", "", "");

    assertSame(withRows, service.summarize(session, inputs));
    assertSame(noRows, service.summarize(session, inputs));
    assertSame(noSummary, service.summarize(session, inputs));
    assertSame(noRows, service.summarize(session, inputs), "a re-ask that reads nothing");

    verify(parser, times(2)).unreadFileSummaries(anyString());
    verify(repairService, times(1)).fileSummaries(anyLong(), anyString());
  }

  @Test
  void aReviewBatchNeverAsksForFileSummaries() {
    ReviewSession session = reviewSession();
    stubReviewStreams(new FakeTokenStream("{\"findings\":[]}"));
    when(parser.parse(anyString()))
        .thenReturn(
            new ReviewResponse(
                List.of(),
                List.of(),
                ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose("p").build()));

    service.review(session, PROMPT_INPUTS);

    verify(parser, never()).unreadFileSummaries(anyString());
    verifyNoInteractions(repairService);
  }

  private void stubReviewStreams(TokenStream first, TokenStream... then) {
    when(prReviewer.reviewStream(any(AiReviewService.PromptInputs.class))).thenReturn(first, then);
  }

  private void verifyReviewStreamCalls(int expected) {
    verify(prReviewer, times(expected)).reviewStream(any(AiReviewService.PromptInputs.class));
  }

  /**
   * Spins until {@code condition} holds. A bounded poll on observable state rather than a timed
   * sleep, so what the test then asserts never depends on how long a thread took to be scheduled.
   */
  private static void awaitCondition(BooleanSupplier condition) {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "condition not reached within 10 seconds");
      Thread.onSpinWait();
    }
  }

  private static ReviewSession reviewSession() {
    var session = new ReviewSession();
    session.id = 42L;
    session.setRepository("owner/repo");
    session.setPrNumber(1);
    session.setPrTitle("Test");
    session.setCommitSha("abc");
    session.setTimestamp(Instant.parse("2025-06-01T12:00:00Z"));
    return session;
  }
}
