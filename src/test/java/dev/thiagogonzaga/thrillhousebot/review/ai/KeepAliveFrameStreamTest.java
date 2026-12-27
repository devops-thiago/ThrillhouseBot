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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.github.GitHubInstallationClient;
import io.quarkiverse.langchain4j.ModelName;
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.exc.MismatchedInputException;

/**
 * #1935: a provider keeps a connection open while the model reasons by sending frames that carry
 * nothing. Read through the model beans the bot injects and through its review and summary calls,
 * against a loopback provider, an answer with such frames in it must be the answer without them.
 *
 * <p>Nothing here names how quarkus-langchain4j reads the stream, because that has changed under a
 * test that did: it went on calling a method of the REST client the model had stopped using.
 */
@QuarkusTest
@TestProfile(KeepAliveFrameStreamTest.ScriptedProviderProfile.class)
class KeepAliveFrameStreamTest {

  private static final int DEADLINE_SECONDS = 5;

  private static final String DONE = "data: [DONE]";

  /** An answer with every part a stream can carry, one frame each. */
  private static final List<String> ANSWER =
      List.of(
          delta("{\"role\":\"assistant\",\"reasoning_content\":\"Let me \"}"),
          delta("{\"reasoning_content\":\"think\"}"),
          delta("{\"content\":\"Hello\"}"),
          delta("{\"content\":\" world\"}"),
          delta(
              "{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
                  + "\"function\":{\"name\":\"look\",\"arguments\":\"{\\\"at\\\":\"}}]}"),
          delta("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"1}\"}}]}"),
          "data: {\"id\":\"chatcmpl-1935\",\"model\":\"stub\",\"choices\":[{\"index\":0,"
              + "\"delta\":{},\"finish_reason\":\"tool_calls\"}]}",
          "data: {\"id\":\"chatcmpl-1935\",\"model\":\"stub\",\"choices\":[],\"usage\":"
              + "{\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18}}",
          DONE);

  private static final String REVIEW =
      "{\"findings\":[],\"summary\":{\"pr_purpose\":\"kept alive\"}}";

  @Inject Vertx vertx;

  @Inject StreamingChatModel streamingModel;

  @Inject
  @ModelName("concise")
  StreamingChatModel conciseStreamingModel;

  @Inject ChatModel blockingModel;

  @Inject AiReviewService reviewService;

  @ConfigProperty(name = "quarkus.langchain4j.openai.base-url")
  String providerUrl;

  private Handler<Throwable> quarkusHandler;
  private final List<Throwable> uncaught = new CopyOnWriteArrayList<>();

  @BeforeEach
  void captureUncaughtExceptions() {
    quarkusHandler = vertx.exceptionHandler();
    vertx.exceptionHandler(uncaught::add);
  }

  @AfterEach
  void nothingReachedTheVertxUncaughtHandler() {
    vertx.exceptionHandler(quarkusHandler);
    assertEquals(List.of(), uncaught);
  }

  /** First, between any two frames, last before the end marker, and after it. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        ": ping",
        ": OPENROUTER PROCESSING",
        "data:",
        "data:  ",
        "",
        "event: ping",
        ": ping\n\ndata:\n\n\n\n: ping"
      })
  void anAnswerWithKeepAliveFramesInItArrivesAsWithoutThem(String keepAlive) throws Exception {
    var plain = streamed(streamingModel, sse(ANSWER));
    assertEquals(
        new Outcome(
            List.of("Hello", " world"),
            "Let me think",
            "Hello world",
            FinishReason.TOOL_EXECUTION,
            18,
            List.of(
                ToolExecutionRequest.builder()
                    .id("call_1")
                    .name("look")
                    .arguments("{\"at\":1}")
                    .build()),
            "chatcmpl-1935 stub",
            null),
        plain);

    assertEquals(plain, streamed(streamingModel, sse(withBetween(keepAlive, ANSWER))));
    assertEquals(
        streamed(conciseStreamingModel, sse(ANSWER)),
        streamed(conciseStreamingModel, sse(withBetween(keepAlive, ANSWER))));
  }

  @Test
  void aReviewAndItsSummaryReadAnAnswerWithKeepAliveFramesInIt() {
    var prompt = ScriptedProvider.answering(sse(withBetween(": ping", answerOf(REVIEW))));

    var review = reviewService.review(session(), inputs(prompt));
    var summary = reviewService.summarize(session(), summaryInputs(prompt));

    assertEquals("kept alive", review.summary().prPurpose());
    assertEquals("kept alive", summary.summary().prPurpose());
  }

  @Test
  void aFrameWithBrokenJsonStillFailsTheStream() throws Exception {
    var frames = List.of(delta("{\"content\":\"Hello\"}"), ": ping", "data: {\"id\":", DONE);

    var outcome = streamed(streamingModel, sse(frames));

    assertEquals(List.of("Hello"), outcome.parts());
    assertTrue(outcome.error().contains("Unexpected end-of-input"), outcome.error());
  }

  @Test
  void anErrorObjectInAFrameIsStillAnError() throws Exception {
    var error = "data: {\"error\":{\"message\":\"provider overloaded\"}}";

    var outcome = streamed(streamingModel, sse(List.of(": ping", error, DONE)));

    assertTrue(outcome.error().contains("provider overloaded"), outcome.error());
  }

  /** The provider goes away in the middle: no finish reason, and no answer the bot can read. */
  @Test
  void aStreamThatEndsEarlyIsStillACutStream() throws Exception {
    var cut = List.of(delta("{\"content\":\"{\\\"findings\\\":[\"}"));

    var plain = streamed(streamingModel, sse(cut));

    assertEquals("{\"findings\":[", plain.text());
    assertNull(plain.finishReason());
    assertEquals(plain, streamed(streamingModel, sse(withBetween(": ping", cut))));
    assertReviewFails(sse(withBetween(": ping", cut)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ": ping\n\n", ": ping\n\ndata:\n\ndata: [DONE]\n\n"})
  void anAnswerWithNothingInItStillFailsTheReview(String stream) {
    assertReviewFails(stream);
  }

  @Test
  void aBlankAnswerToABlockingCallStillFails() {
    var prompt = ScriptedProvider.answering("  ");

    assertThrows(MismatchedInputException.class, () -> blockingModel.chat(prompt));
  }

  @Test
  void aBlankAnswerFromGitHubIsLeftAsItIs() {
    var github =
        QuarkusRestClientBuilder.newBuilder()
            .baseUri(URI.create(providerUrl))
            .build(GitHubInstallationClient.class);

    try (var response = github.getRepositoryOnce("Bearer t", "application/json", "octo", "repo")) {
      assertEquals("  ", response.readEntity(String.class));
    }
  }

  /** An attempt ends at {@code ai-timeout-seconds}, however many keep-alive frames arrive. */
  @Test
  void keepAliveFramesDoNotPutOffTheDeadlineOfAnAttempt() {
    var stream = sse(List.of(delta("{\"content\":\"{\"}")));
    var inputs = inputs(ScriptedProvider.answeringThenPinging(stream, DEADLINE_SECONDS + 3));
    var session = session();

    var failure =
        assertThrows(AiReviewException.class, () -> reviewService.review(session, inputs));

    assertInstanceOf(AiReviewTimeoutException.class, failure.getCause());
  }

  private void assertReviewFails(String stream) {
    var session = session();
    var inputs = inputs(ScriptedProvider.answering(stream));

    var failure =
        assertThrows(AiReviewException.class, () -> reviewService.review(session, inputs));

    assertFalse(
        String.valueOf(failure.getCause()).contains("No content to map"), failure::toString);
  }

  /** Everything a caller of the model is handed for one stream. */
  private record Outcome(
      List<String> parts,
      String thinking,
      String text,
      FinishReason finishReason,
      Integer tokens,
      List<ToolExecutionRequest> toolCalls,
      String idAndModel,
      String error) {}

  private static Outcome streamed(StreamingChatModel model, String stream) throws Exception {
    var parts = new CopyOnWriteArrayList<String>();
    var thinking = new CopyOnWriteArrayList<String>();
    var done = new CompletableFuture<Outcome>();
    var request =
        ChatRequest.builder()
            .messages(UserMessage.from(ScriptedProvider.answering(stream)))
            .build();
    // The wrapper the bot puts in front of the model it is handed.
    new ReasoningStepDownStreamingModel(model)
        .chat(
            request,
            new StreamingChatResponseHandler() {
              @Override
              public void onPartialResponse(String part) {
                parts.add(part);
              }

              @Override
              public void onPartialThinking(PartialThinking part) {
                thinking.add(part.text());
              }

              @Override
              public void onCompleteResponse(ChatResponse response) {
                var message = response.aiMessage();
                var usage = response.tokenUsage();
                done.complete(
                    new Outcome(
                        List.copyOf(parts),
                        String.join("", thinking),
                        message.text(),
                        response.finishReason(),
                        usage == null ? null : usage.totalTokenCount(),
                        message.toolExecutionRequests(),
                        response.id() + " " + response.modelName(),
                        null));
              }

              @Override
              public void onError(Throwable error) {
                done.complete(
                    new Outcome(
                        List.copyOf(parts),
                        String.join("", thinking),
                        null,
                        null,
                        null,
                        List.of(),
                        null,
                        error.toString()));
              }
            });
    return done.get(30, TimeUnit.SECONDS);
  }

  private static String delta(String delta) {
    return "data: {\"id\":\"chatcmpl-1935\",\"model\":\"stub\",\"choices\":[{\"index\":0,\"delta\":"
        + delta
        + "}]}";
  }

  /** {@code text} streamed as one frame, then the stop and the end marker. */
  private static List<String> answerOf(String text) {
    return List.of(
        delta("{\"content\":\"" + text.replace("\"", "\\\"") + "\"}"),
        "data: {\"id\":\"chatcmpl-1935\",\"choices\":[{\"index\":0,\"delta\":{},"
            + "\"finish_reason\":\"stop\"}]}",
        DONE);
  }

  private static List<String> withBetween(String keepAlive, List<String> frames) {
    var mixed = new ArrayList<String>();
    for (var frame : frames) {
      mixed.add(keepAlive);
      mixed.add(frame);
    }
    mixed.add(keepAlive);
    return mixed;
  }

  private static String sse(List<String> frames) {
    return frames.stream().map(frame -> frame + "\n\n").collect(Collectors.joining());
  }

  private static PromptInputs inputs(String diff) {
    return PromptInputs.builder()
        .diff(diff)
        .prContext("prContext")
        .baseComparison("baseComparison")
        .projectStack("stack")
        .relatedTests("tests")
        .previousFindings("previous")
        .repoInstructions("instr")
        .build();
  }

  private static AiReviewService.SummaryInputs summaryInputs(String context) {
    return new AiReviewService.SummaryInputs(context, "[]", "files", "", "");
  }

  private static ReviewSession session() {
    var session = new ReviewSession();
    session.id = 1935L;
    session.setRepository("owner/repo");
    session.setPrNumber(1);
    session.setPrTitle("Keep-alive");
    session.setCommitSha("abc");
    session.setTimestamp(Instant.parse("2026-12-27T12:00:00Z"));
    return session;
  }

  public static class ScriptedProviderProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
      var provider = ScriptedProvider.start();
      Runtime.getRuntime().addShutdownHook(new Thread(provider::close));
      return Map.of(
          "quarkus.langchain4j.openai.base-url",
          provider.url(),
          "quarkus.langchain4j.openai.concise.base-url",
          provider.url(),
          "thrillhousebot.dashboard.reasoning-stream-enabled",
          "true",
          "thrillhousebot.review.max-ai-retries",
          "1",
          "thrillhousebot.review.ai-timeout-seconds",
          String.valueOf(DEADLINE_SECONDS));
    }
  }
}
