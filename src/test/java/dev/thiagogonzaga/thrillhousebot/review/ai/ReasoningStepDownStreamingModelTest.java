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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ReasoningStepDownStreamingModel} (#839): the request is rewritten only for
 * a call bound as reasoning-disabled, and the rewrite keeps what the request already carried.
 */
class ReasoningStepDownStreamingModelTest {

  private static final ChatRequest REQUEST =
      ChatRequest.builder()
          .messages(List.of(UserMessage.from("review this")))
          .parameters(ChatRequestParameters.builder().temperature(0.5).build())
          .build();

  private final List<ChatRequest> seen = new ArrayList<>();
  private final StreamingChatModel delegate =
      new StreamingChatModel() {
        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
          seen.add(request);
        }

        @Override
        public ChatRequestParameters defaultRequestParameters() {
          return OpenAiChatRequestParameters.builder().reasoningEffort("max").build();
        }
      };
  private final ReasoningStepDownStreamingModel model =
      new ReasoningStepDownStreamingModel(delegate);

  @AfterEach
  void clearBinding() {
    ReviewSessionContext.reset();
  }

  @Test
  void aCallUnderAReasoningOverrideGoesOutWithThatEffort() {
    ReviewSessionContext.bind(1L, 1);
    try (var _ = ReasoningRepeat.override("none")) {
      model.chat(REQUEST, handler());
    }
    try (var _ = ReasoningRepeat.override("low")) {
      model.chat(REQUEST, handler());
    }

    var sent = assertInstanceOf(OpenAiChatRequestParameters.class, seen.get(0).parameters());
    assertEquals("none", sent.reasoningEffort());
    assertEquals(
        "low",
        assertInstanceOf(OpenAiChatRequestParameters.class, seen.get(1).parameters())
            .reasoningEffort());
    assertEquals(0.5, sent.temperature(), "the request's own values survive the rewrite");
    assertEquals(REQUEST.messages(), seen.get(0).messages());
  }

  @Test
  void aCallBoundAtTheConfiguredEffortGoesOutUntouched() {
    ReviewSessionContext.bind(1L, 1);

    model.chat(REQUEST, handler());

    assertSame(REQUEST, seen.get(0), "nothing is rebuilt for an ordinary call");
  }

  @Test
  void aCallWithNoBindingAtAllGoesOutUntouched() {
    model.chat(REQUEST, handler());

    assertSame(REQUEST, seen.get(0));
  }

  /**
   * The provider model merges a call's parameters over its builder-level defaults through its own
   * builder; the rewritten value has to win that merge for the effort and lose it for nothing else.
   */
  @Test
  void theRewrittenParametersWinTheProviderMergeForTheEffortOnly() {
    var configured =
        OpenAiChatRequestParameters.builder()
            .reasoningEffort("max")
            .maxOutputTokens(4096)
            .temperature(0.3)
            .build();

    ChatRequest rewritten;
    try (var _ = ReasoningRepeat.override("none")) {
      rewritten = ReasoningRepeat.applied(REQUEST);
    }
    var effective =
        assertInstanceOf(
            OpenAiChatRequestParameters.class, configured.overrideWith(rewritten.parameters()));

    assertEquals("none", effective.reasoningEffort());
    assertEquals(4096, effective.maxOutputTokens());
    assertEquals(0.5, effective.temperature(), "the call's own temperature overrides the default");
  }

  @Test
  void aCallUnderAModelOverrideGoesToThatModelWithItsEffortKept() {
    // #43: a routed or fallback call changes only the model name; a step-down effort set on the
    // same call survives the second rewrite.
    try (var _ = ReasoningRepeat.override("none");
        var _ = ModelOverride.override("cheap-model")) {
      model.chat(REQUEST, handler());
    }
    try (var _ = ModelOverride.override("outer");
        var _ = ModelOverride.override(null)) {
      assertEquals("outer", ModelOverride.current(), "a null override keeps the enclosing one");
      try (var _ = ModelOverride.override("inner")) {
        assertEquals("inner", ModelOverride.current());
      }
      assertEquals("outer", ModelOverride.current(), "closing restores the enclosing override");
    }
    model.chat(REQUEST, handler());

    var sent = assertInstanceOf(OpenAiChatRequestParameters.class, seen.get(0).parameters());
    assertEquals("cheap-model", sent.modelName());
    assertEquals("none", sent.reasoningEffort());
    assertEquals(0.5, sent.temperature());
    assertNull(ModelOverride.current(), "the override ends with its scope");
    assertSame(REQUEST, seen.get(1), "a call after the scope goes out untouched");
  }

  @Test
  void defaultRequestParametersAreTheDelegates() {
    assertEquals(
        "max", ((OpenAiChatRequestParameters) model.defaultRequestParameters()).reasoningEffort());
  }

  @Test
  void bothSuppliersWrapTheModelTheyAreGiven() {
    try (var _ = ReasoningRepeat.override("none")) {
      new ReasoningStepDownStreamingModel.ActiveSupplier(delegate).get().chat(REQUEST, handler());
      new ReasoningStepDownStreamingModel.ConciseSupplier(delegate).get().chat(REQUEST, handler());
    }

    assertEquals(2, seen.size());
    for (var request : seen) {
      assertEquals(
          "none",
          assertInstanceOf(OpenAiChatRequestParameters.class, request.parameters())
              .reasoningEffort());
    }
  }

  /** The delegate above records the request and never calls back, so the handler has no work. */
  private static StreamingChatResponseHandler handler() {
    return new StreamingChatResponseHandler() {
      @Override
      public void onPartialResponse(String partialResponse) {
        // never invoked: the recording delegate does not stream
      }

      @Override
      public void onCompleteResponse(ChatResponse completeResponse) {
        // never invoked: the recording delegate does not complete
      }

      @Override
      public void onError(Throwable error) {
        // never invoked: the recording delegate does not fail
      }
    };
  }
}
