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
package dev.thiagogonzaga.thrillhousebot.restart;

import dev.thiagogonzaga.thrillhousebot.config.JsonMappers;
import dev.thiagogonzaga.thrillhousebot.github.GitHubStub;
import dev.thiagogonzaga.thrillhousebot.github.GitHubStub.Answer;
import dev.thiagogonzaga.thrillhousebot.github.GitHubStub.Received;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.ObjectMapper;

/** A loopback model that gives every review the same two findings. */
final class FakeModel implements AutoCloseable {

  /** Two unrelated findings on {@link FakeGitHub#FILE}, on lines 5 and 11. */
  private static final List<Map<String, Object>> FINDINGS =
      List.of(
          Map.of(
              "risk", "high",
              "confidence", "high",
              "file", FakeGitHub.FILE,
              "line", 5,
              "title", "Request without a body stops the parser",
              "description", "body() is null for an empty request, so strip() throws.",
              "suggestion_old", "var body = request.body().strip();",
              "suggestion_new", "var body = request.bodyOrEmpty().strip();"),
          Map.of(
              "risk", "medium",
              "confidence", "high",
              "file", FakeGitHub.FILE,
              "line", 11,
              "title", "Pooled connection is never returned",
              "description", "Every call takes one, so the pool runs dry and later calls hang.",
              "suggestion_old", "var connection = pool.take();",
              "suggestion_new", "var connection = pool.takeFor(this);"));

  private final ObjectMapper mapper = JsonMappers.create();
  private final GitHubStub stub = GitHubStub.start();
  private final Set<String> held = ConcurrentHashMap.newKeySet();
  private final Set<String> clean = ConcurrentHashMap.newKeySet();
  private final List<String> prompts = new CopyOnWriteArrayList<>();

  FakeModel() {
    stub.otherwise(this::answer);
  }

  String url() {
    return stub.url();
  }

  /** Calls whose prompt holds {@code text} get no answer until {@link #release}. */
  void hold(String text) {
    held.add(text);
  }

  void release(String text) {
    held.remove(text);
  }

  /** Calls whose prompt holds {@code text} find nothing from now on. */
  void findsNothing(String text) {
    clean.add(text);
  }

  /** The review calls made with {@code text} in their prompt; a summary call is not counted. */
  long callsWith(String text) {
    return prompts.stream()
        .filter(
            prompt -> prompt.contains(text) && !prompt.contains("roll them up into the PR-level"))
        .count();
  }

  /** The body of every request made so far, in the order they came. */
  List<String> prompts() {
    return List.copyOf(prompts);
  }

  private Answer answer(Received request) {
    prompts.add(request.body());
    if (held.stream().anyMatch(request.body()::contains)) {
      return stub.silent();
    }
    var content =
        mapper.writeValueAsString(
            Map.of(
                "findings",
                    clean.stream().anyMatch(request.body()::contains) ? List.of() : FINDINGS,
                "previous_findings_status", List.of(),
                "summary",
                    Map.of("purpose", "Changes the application.", "description_gaps", List.of())));
    return mapper.readTree(request.body()).path("stream").asBoolean(false)
        ? streamed(content)
        : GitHubStub.json(200, mapper.writeValueAsString(completion("message", content)));
  }

  private Map<String, Object> completion(String part, String content) {
    return Map.of(
        "id",
        "chatcmpl-1",
        "model",
        "stub",
        "choices",
        List.of(
            Map.of(
                "index",
                0,
                "finish_reason",
                "stop",
                part,
                Map.of("role", "assistant", "content", content))),
        "usage",
        Map.of("prompt_tokens", 100, "completion_tokens", 50, "total_tokens", 150));
  }

  private Answer streamed(String content) {
    var chunk = mapper.writeValueAsString(completion("delta", content));
    return exchange -> {
      exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
      exchange.sendResponseHeaders(200, 0);
      try (var out = exchange.getResponseBody()) {
        out.write(("data: " + chunk + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
      }
    };
  }

  @Override
  public void close() {
    stub.close();
  }
}
