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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubLabelClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrReviewPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs;
import dev.thiagogonzaga.thrillhousebot.review.ai.PromptVocabulary;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewDimension;
import dev.thiagogonzaga.thrillhousebot.review.ai.TicketContextPrompts;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The wording rule of {@code PromptVocabularyTest}, held over the prompts as they are sent: the
 * review call and the summary call assembled with every optional section on. A sentence the
 * assembler or a section builder adds is read here, where a scan of the prompt constants cannot see
 * it. The notice for files whose content is not sent is built by the pipeline and is held to the
 * same list in {@code FindingPipelineTest}.
 */
class AssembledPromptVocabularyTest {

  private static final String TEST_FILE = "payments/src/test/java/ChargeTest.java";

  private static final String DIFF =
      """
      --- a/payments/Charge.java
      +++ b/payments/Charge.java
      @@ -1,2 +1,3 @@
      +  private static final Pattern P = Pattern.compile("/pause");
      """;

  private static PromptInputs assembled() {
    var files =
        List.of(
            GitHubPullRequestClient.FileDiff.builder("payments/Charge.java")
                .status("modified")
                .additions(1)
                .changes(1)
                .patch("@@ -1 +1 @@\n+x")
                .build(),
            GitHubPullRequestClient.FileDiff.builder(TEST_FILE)
                .status("modified")
                .additions(1)
                .changes(1)
                .patch("@@ -1 +1 @@\n+when(x.m()).thenReturn(1);")
                .build());
    var settings =
        new RepoSettings(
            List.of(),
            List.of(new RepoSettings.PathInstructions("payments/**", "Money is in cents.")),
            ".github/thrillhousebot.yml");
    var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
    when(config.review().diagram().enabled()).thenReturn(true);
    var labeler = mock(PrLabeler.class);
    when(labeler.allowNewLabels()).thenReturn(false);
    var assembler =
        new ReviewPromptAssembler(
            config,
            labeler,
            new ReviewDiffFormatter(List.of(), 5000),
            ReviewDimensionRouter.disabled());
    var ctx =
        ReviewContextLoader.ReviewContext.builder(files, () -> new DiffLineResolver(Map.of()))
            .diff(DIFF)
            .baseComparison("base comparison")
            .firstVisibleReview(false)
            .hasContext(true)
            .previousFindings("1. (key ab12cd34) Charge rounds down — payments/Charge.java:3")
            .instructions(
                new InstructionsResolver.ResolvedInstructions(
                    "Prefer small diffs.", ".github/thrillhousebot.md"))
            .pathInstructions(
                PathScopedInstructions.resolve(settings, List.of("payments/Charge.java")))
            .repoLabels(
                List.of(new GitHubLabelClient.Label("bug", "Something is broken", "d73a4a")))
            .projectStack("pom.xml: quarkus 3")
            .linkedIssuesContext("### Linked issue #7\nCharges are rounded half up.")
            .configKeyContext(
                ConfigKeyContextResolver.SECTION_HEADING + "\npayments/Config.java: CHARGE_UNIT")
            .patchCoverage(PatchCoverageResolver.SECTION_HEADING + "\n- payments/Charge.java: 3-4")
            .build()
            .withVerifiedWriters(KnownWriters.ALL);
    var req =
        ReviewOrchestrator.ReviewRequest.builder("o", "r", 1)
            .commitSha("headsha")
            .prTitle("Round charges half up")
            .prDescription("Fixes #7")
            .baseSha("basesha")
            .defaultBranch("main")
            .installationId(1L)
            .repositoryId(TestScopes.REPOSITORY_ID)
            .baseRef("main")
            .build();
    return assembler.assemble(
        ctx,
        req,
        new ReviewPromptAssembler.TrailingContext(
            "### unit-tests (conclusion: failure)",
            "### CodeQL (conclusion: success)",
            TicketContextResolver.LinkedIssues.allRead("### Issue #7: Round charges half up"),
            "- [L4] Convention on the whole repository: threads are flat."));
  }

  /**
   * The review call as sent, part by part, with the routed prompt of a call that left areas out.
   */
  private static Map<String, String> reviewCall(PromptInputs inputs) {
    var parts = new LinkedHashMap<String, String>();
    parts.put("review system prompt", inputs.reviewSystemPrompt());
    parts.put(
        "routed review system prompt",
        PrReviewPrompts.reviewSystemPrompt(EnumSet.noneOf(ReviewDimension.class)));
    parts.put("review user template", PrReviewPrompts.USER);
    parts.put("review trailing guidance", inputs.repoInstructions());
    return parts;
  }

  /**
   * The summary call as sent, part by part, with the request for the gaps an earlier round listed.
   */
  private static Map<String, String> summaryCall(PromptInputs inputs) {
    var parts = new LinkedHashMap<String, String>();
    parts.put("summary system prompt", PrReviewPrompts.SUMMARY_SYSTEM);
    parts.put("summary user template", PrReviewPrompts.SUMMARY_USER);
    parts.put("summary guidance", inputs.summaryInstructions());
    parts.put("carried gaps request", PrReviewPrompts.CARRIED_GAPS_REQUEST);
    return parts;
  }

  @Test
  void everyOptionalSectionIsInTheAssembledPrompts() {
    var inputs = assembled();
    var review = inputs.repoInstructions();
    for (var section :
        List.of(
            PrReviewPrompts.MOCK_FIDELITY_REQUEST,
            PrReviewPrompts.BUG_FIX_EFFICACY_REQUEST,
            ConfigKeyContextResolver.SECTION_HEADING,
            PrReviewPrompts.HEURISTIC_FAILURE_MODES_REQUEST,
            PrReviewPrompts.PATCH_COVERAGE_REQUEST,
            PrReviewPrompts.CI_FAILURES_REQUEST,
            PrReviewPrompts.STATIC_ANALYSIS_REQUEST,
            TicketContextPrompts.REVIEW_REQUEST,
            PrReviewPrompts.LEARNINGS_REQUEST,
            "## Project-Specific Instructions",
            "## Path-Scoped Instructions",
            "must quote the sentence of the rule it rests on")) {
      assertTrue(review.contains(section), section);
    }
    var summary = inputs.summaryInstructions();
    for (var section :
        List.of(
            "## Available Repository Labels",
            PrReviewPrompts.DIAGRAM_REQUEST,
            "## Project-Specific Instructions",
            TicketContextPrompts.SUMMARY_REQUEST,
            PrReviewPrompts.CI_FAILURES_SUMMARY_REQUEST)) {
      assertTrue(summary.contains(section), section);
    }
    assertTrue(
        reviewCall(inputs)
            .get("routed review system prompt")
            .contains(PrReviewPrompts.ROUTED_OUT_NOTE));
  }

  @Test
  void theAssembledReviewCallNamesNothingInWordsAReaderWouldNotKnow() {
    assertEquals(List.of(), violations(reviewCall(assembled())));
  }

  @Test
  void theAssembledSummaryCallNamesNothingInWordsAReaderWouldNotKnow() {
    assertEquals(List.of(), violations(summaryCall(assembled())));
  }

  private static List<String> violations(Map<String, String> parts) {
    return parts.entrySet().stream()
        .flatMap(part -> PromptVocabulary.violations(part.getKey(), part.getValue()).stream())
        .toList();
  }
}
