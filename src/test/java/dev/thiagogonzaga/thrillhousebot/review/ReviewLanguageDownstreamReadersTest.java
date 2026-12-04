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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies that downstream summary/prompt readers continue to match their literal English lead-ins
 * when the model follows {@code review.language: pt-BR} and writes the trailing prose in Portuguese
 * (#1255).
 */
class ReviewLanguageDownstreamReadersTest {

  @Test
  void readersMatchEnglishLeadInsFollowedByPtBrProse() {
    var linkedGap =
        "Linked issue #113: limitar a 8 anúncios por vendedor — nenhum arquivo implementa o limite.";
    var wrongNumberLinkedGap =
        "Linked issue #999: limitar a 8 anúncios por vendedor — nenhum arquivo implementa o limite.";
    var descriptionGap =
        "The description promete novas tentativas automáticas, mas o código não implementa retry.";
    var linkedIssues =
        """
        Issues this pull request is linked to: #113
        ### Issue #113: Marketplace
        Acceptance criteria (from the issue):
        - [ ] limitar a 8 anúncios por vendedor
        """;

    // 1. DescriptionGapCarryover rewrites wrong Linked issue #N lead-ins even with pt-BR prose.
    assertEquals(
        List.of(linkedGap, descriptionGap),
        DescriptionGapCarryover.withLinkedIssueNumbers(
            List.of(wrongNumberLinkedGap, descriptionGap), linkedIssues));

    // 2. PrSummaryGenerator recognizes the Linked issue #N: lead-in in pt-BR prose.
    assertEquals(
        PrSummaryGenerator.GAPS_INTRO_WITH_ISSUE, PrSummaryGenerator.gapsIntro(List.of(linkedGap)));
    assertNotEquals(
        PrSummaryGenerator.GAPS_INTRO_WITH_ISSUE,
        PrSummaryGenerator.gapsIntro(List.of(descriptionGap)));

    // 3. LinkedIssueCriteria recognizes "Linked issue #N:" when suppressing met criteria.
    assertEquals(
        List.of(descriptionGap),
        LinkedIssueCriteria.withoutMet(
            List.of(linkedGap, descriptionGap),
            linkedIssues,
            List.of(
                new ReviewResponse.CriterionVerdict(
                    "limitar a 8 anúncios por vendedor", "met", ""))));

    // 4. PromptLabelScrubber still strips confidence-rule narration ending in "confidence".
    var scrubbed =
        PromptLabelScrubber.scrub(
            "O método não valida o teto; I am rating this claim at the required confidence.",
            Set.of("src/Service.java"));
    assertEquals("O método não valida o teto.", scrubbed);

    // 5. The narration is recognized as a whole English clause, not by its last word: one
    // translated around the token "confidence" survives the scrubber, which is why the language
    // instruction pins the clause as the review prompt words it rather than the bare token.
    var translatedNarration =
        "O método não valida o teto; estou avaliando esta alegação no nível da required confidence.";
    assertEquals(
        translatedNarration,
        PromptLabelScrubber.scrub(translatedNarration, Set.of("src/Service.java")));
  }
}
