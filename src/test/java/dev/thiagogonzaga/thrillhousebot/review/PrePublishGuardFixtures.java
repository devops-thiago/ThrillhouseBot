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

import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;

/** The finished run the {@link PrePublishGuard} tests hand to a guard or to the stand-down. */
final class PrePublishGuardFixtures {

  static final String AUTH = "Bearer test";
  static final String DETAILS = "https://bot.example/s";

  /** A finding the run verified and, if it stands down for a moved head, hands on (#806). */
  static final ReviewResponse.Finding VERIFIED =
      ReviewResponse.Finding.builder()
          .risk("high")
          .confidence("high")
          .file("src/Main.java")
          .line(10)
          .title("Carried null dereference")
          .description("the guard was removed")
          .suggestionOld("new")
          .suggestionNew("fixed")
          .build();

  private PrePublishGuardFixtures() {}

  static ReviewOrchestrator.ReviewRequest request(boolean manual) {
    return ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 42)
        .commitSha("abcdefgh")
        .prTitle("T")
        .prDescription("")
        .baseSha("base")
        .defaultBranch("main")
        .installationId(1L)
        .repositoryId(TestScopes.REPOSITORY_ID)
        .manualTrigger(manual)
        .build();
  }

  static PrePublishGuard.Review review(boolean manual, long checkRunId) {
    return new PrePublishGuard.Review(
        AUTH,
        request(manual),
        checkRunId,
        DETAILS,
        context(List.of(), SupersededFindingsCarryover.Carried.NONE),
        ReviewResponse.builder().findings(List.of(VERIFIED)).build(),
        result(List.of()));
  }

  static ReviewContextLoader.ReviewContext context(
      List<ReviewResponse> previousResponses, SupersededFindingsCarryover.Carried carried) {
    return ReviewContextLoader.ReviewContext.builder(
            List.of(), () -> new DiffLineResolver(Map.of()))
        .diff("diff")
        .priorAiResponseJsons(List.of("{}"))
        .priorAiResponses(previousResponses)
        .firstVisibleReview(false)
        .hasContext(true)
        .previousAiResponseJson("{}")
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .carried(carried)
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  static ReviewResult result(List<ReviewResult.PreviousFindingStatus> statuses) {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
        .previousStatuses(statuses)
        .build();
  }
}
