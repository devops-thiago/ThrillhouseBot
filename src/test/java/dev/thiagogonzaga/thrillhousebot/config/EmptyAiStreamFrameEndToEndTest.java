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
package dev.thiagogonzaga.thrillhousebot.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import io.quarkiverse.langchain4j.ModelName;
import io.quarkiverse.langchain4j.openai.common.OpenAiRestApi;
import io.quarkus.arc.Arc;
import io.quarkus.rest.client.reactive.runtime.AnnotationRegisteredProviders;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;

/**
 * End-to-end proof of #1935 (and #237/#552) through the real {@link StreamingChatModel} beans the
 * bot wires and calls, against a loopback OpenAI-compatible provider.
 */
@QuarkusTest
@TestProfile(EmptyAiStreamFrameEndToEndTest.LoopbackProviderProfile.class)
class EmptyAiStreamFrameEndToEndTest {

  private static final String FIRST_CHUNK =
      "data: {\"id\":\"chatcmpl-1935\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"}}]}";

  private static final String SECOND_CHUNK =
      "data: {\"id\":\"chatcmpl-1935\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" world\"}}]}";

  private static final String BLOCKING_BODY =
      "{\"id\":\"chatcmpl-blocking\",\"choices\":[{\"index\":0,"
          + "\"message\":{\"role\":\"assistant\",\"content\":\"blocking ok\"},"
          + "\"finish_reason\":\"stop\"}]}";

  /**
   * Every filler shape providers send during reasoning pauses — comments, bare {@code data:},
   * whitespace-only {@code data:}, and stray blank lines — both before the first real chunk and in
   * the middle of the answer.
   */
  private static final List<String> KEEP_ALIVE_BLOCKS =
      List.of(
          ": OPENROUTER PROCESSING",
          "data:",
          "",
          FIRST_CHUNK,
          ": ping",
          ": keep-alive",
          "data:",
          "data:   ",
          "",
          SECOND_CHUNK,
          "data: [DONE]");

  private static final List<String> BROKEN_JSON_BLOCKS =
      List.of(": ping", FIRST_CHUNK, "data: {broken", SECOND_CHUNK, "data: [DONE]");

  @Inject StreamingChatModel streamingChatModel;

  @Inject
  @ModelName("concise")
  StreamingChatModel conciseStreamingChatModel;

  @Inject ChatModel chatModel;

  @Inject Vertx vertx;

  private Handler<Throwable> quarkusHandler;
  private final List<Throwable> uncaught = new CopyOnWriteArrayList<>();

  @BeforeEach
  void captureUncaughtExceptions() {
    uncaught.clear();
    quarkusHandler = vertx.exceptionHandler();
    vertx.exceptionHandler(uncaught::add);
  }

  @AfterEach
  void restore() {
    vertx.exceptionHandler(quarkusHandler);
  }

  @Test
  void keepAliveFramesFirstAndMidStreamAreSkippedAndAnswerArrivesComplete() throws Exception {
    var outcome = stream(streamingChatModel, "keepalive");

    assertNull(outcome.error(), () -> "unexpected stream error: " + outcome.error());
    assertNotNull(outcome.response());
    assertEquals("Hello world", outcome.response().aiMessage().text());
    assertEquals(List.of("Hello", " world"), outcome.tokens());
    assertEquals(List.of(), uncaught, () -> "reached the Vert.x uncaught handler: " + uncaught);
  }

  @Test
  void conciseStreamingModelAlsoSkipsKeepAliveFrames() throws Exception {
    var outcome = stream(conciseStreamingChatModel, "keepalive");

    assertNull(outcome.error(), () -> "unexpected stream error: " + outcome.error());
    assertNotNull(outcome.response());
    assertEquals("Hello world", outcome.response().aiMessage().text());
    assertEquals(List.of("Hello", " world"), outcome.tokens());
    assertEquals(List.of(), uncaught, () -> "reached the Vert.x uncaught handler: " + uncaught);
  }

  @Test
  void keepAliveFramesWithCrlfBomAndSplitWritesArriveComplete() throws Exception {
    var outcome = stream(streamingChatModel, "split-crlf");

    assertNull(outcome.error(), () -> "unexpected stream error: " + outcome.error());
    assertNotNull(outcome.response());
    assertEquals("Olá café", outcome.response().aiMessage().text());
    assertEquals(List.of("Olá", " café"), outcome.tokens());
    assertEquals(List.of(), uncaught, () -> "reached the Vert.x uncaught handler: " + uncaught);
  }

  @Test
  void aFrameWithBrokenJsonStillFailsTheStreamWithoutReachingTheVertxUncaughtHandler()
      throws Exception {
    var outcome = stream(streamingChatModel, "broken-json");

    assertNull(outcome.response(), "broken JSON must not complete the stream");
    assertNotNull(outcome.error(), "broken JSON must fail the stream");
    assertEquals(List.of("Hello"), outcome.tokens());
    assertInstanceOf(JacksonException.class, rootCause(outcome.error()));
    assertEquals(List.of(), uncaught, () -> "reached the Vert.x uncaught handler: " + uncaught);
  }

  @Test
  void theFilterIsRegisteredOnTheAiRestClient() {
    var providers =
        Arc.container()
            .instance(AnnotationRegisteredProviders.class)
            .get()
            .getProviders(OpenAiRestApi.class);

    assertEquals(
        EmptyAiStreamFrameFilter.PRIORITY,
        providers.get(EmptyAiStreamFrameFilter.class),
        () -> "not registered on the AI client: " + providers.keySet());
  }

  @Test
  void nonStreamingBlockingCallIsUntouched() {
    var response =
        chatModel.chat(ChatRequest.builder().messages(UserMessage.from("blocking")).build());

    assertEquals("blocking ok", response.aiMessage().text());
    assertEquals(List.of(), uncaught, () -> "reached the Vert.x uncaught handler: " + uncaught);
  }

  private record StreamOutcome(List<String> tokens, ChatResponse response, Throwable error) {}

  private static StreamOutcome stream(StreamingChatModel model, String prompt) throws Exception {
    var tokens = new CopyOnWriteArrayList<String>();
    var done = new CompletableFuture<StreamOutcome>();
    model.chat(
        ChatRequest.builder().messages(UserMessage.from(prompt)).build(),
        new StreamingChatResponseHandler() {
          @Override
          public void onPartialResponse(String partialResponse) {
            tokens.add(partialResponse);
          }

          @Override
          public void onCompleteResponse(ChatResponse completeResponse) {
            done.complete(new StreamOutcome(List.copyOf(tokens), completeResponse, null));
          }

          @Override
          public void onError(Throwable error) {
            done.complete(new StreamOutcome(List.copyOf(tokens), null, error));
          }
        });
    return done.get(30, TimeUnit.SECONDS);
  }

  private static Throwable rootCause(Throwable throwable) {
    var cause = throwable;
    while (cause.getCause() != null) {
      cause = cause.getCause();
    }
    return cause;
  }

  public static class LoopbackProviderProfile implements QuarkusTestProfile {
    @Override
    public List<TestResourceEntry> testResources() {
      return List.of(new TestResourceEntry(LoopbackProviderResource.class));
    }
  }

  public static class LoopbackProviderResource implements QuarkusTestResourceLifecycleManager {

    private HttpServer server;
    private ExecutorService executor;

    @Override
    public Map<String, String> start() {
      try {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handleChatCompletions);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.start();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      var baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
      return Map.of(
          "quarkus.langchain4j.openai.base-url", baseUrl,
          "quarkus.langchain4j.openai.concise.base-url", baseUrl);
    }

    @Override
    public void stop() {
      if (server != null) {
        server.stop(0);
        server = null;
      }
      if (executor != null) {
        executor.close();
        executor = null;
      }
    }

    private void handleChatCompletions(HttpExchange exchange) throws IOException {
      var requestBody =
          new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      if (requestBody.contains("blocking")) {
        var bytes = BLOCKING_BODY.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
          out.write(bytes);
        }
        return;
      }
      if (requestBody.contains("split-crlf")) {
        streamSplitCrlf(exchange);
        return;
      }
      var blocks = requestBody.contains("broken-json") ? BROKEN_JSON_BLOCKS : KEEP_ALIVE_BLOCKS;
      exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
      exchange.sendResponseHeaders(200, 0);
      try (OutputStream out = exchange.getResponseBody()) {
        for (String block : blocks) {
          out.write((block + "\n\n").getBytes(StandardCharsets.UTF_8));
          out.flush();
        }
      }
    }

    private void streamSplitCrlf(HttpExchange exchange) throws IOException {
      exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
      exchange.sendResponseHeaders(200, 0);
      var payload =
          "\uFEFF: keep-alive\r\n\r\n"
              + "data:\r\n\r\n"
              + "\r\n"
              + "data: {\"id\":\"chatcmpl-crlf\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Olá\"}}]}\r\n\r\n"
              + ": ping\r\n\r\n"
              + "data: {\"id\":\"chatcmpl-crlf\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" café\"}}]}\r\n\r\n"
              + "data: [DONE]\r\n\r\n";
      var bytes = payload.getBytes(StandardCharsets.UTF_8);
      try (OutputStream out = exchange.getResponseBody()) {
        // Flush in tiny odd-sized chunks to split BOM, CRLF pairs, and multi-byte UTF-8 sequences.
        for (int i = 0; i < bytes.length; i += 3) {
          int len = Math.min(3, bytes.length - i);
          out.write(bytes, i, len);
          out.flush();
        }
      }
    }
  }
}
