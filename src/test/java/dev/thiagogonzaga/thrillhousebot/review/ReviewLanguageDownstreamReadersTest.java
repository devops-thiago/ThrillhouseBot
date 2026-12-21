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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Verifies that downstream summary/prompt readers continue to match their literal English lead-ins
 * when the model follows {@code review.language: pt-BR} and writes the trailing prose in Portuguese
 * (#1255), and that the guards reading the prose itself treat a Portuguese finding or overview as
 * they treat its English form (#1653).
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

  /** The issue in the finding's language: a citation is judged only against one in its own. */
  private static final String ENGLISH_ISSUE =
      """
      Issues this pull request is linked to: #113

      ### Issue #113: Marketplace
      Acceptance criteria (from the issue):
      - [ ] Each seller can publish at most 8 active listings.
      """;

  private static final String PORTUGUESE_ISSUE =
      """
      Issues this pull request is linked to: #113

      ### Issue #113: Marketplace
      Acceptance criteria (from the issue):
      - [ ] Cada vendedor pode publicar no máximo 8 anúncios ativos, e o cadastro não deve aceitar
        o nono.
      """;

  private static ReviewResponse.Finding finding(String description) {
    return ReviewResponse.Finding.builder()
        .risk("low")
        .confidence("low")
        .file("src/Listings.java")
        .line(12)
        .title("Listing cap")
        .description(description)
        .build();
  }

  private static List<ReviewResponse.Finding> held(String description, String issue) {
    var language = issue.equals(ENGLISH_ISSUE) ? ReviewLanguage.ENGLISH : ReviewLanguage.PT_BR;
    return LinkedIssueCitations.apply(
            ReviewResponse.builder().findings(List.of(finding(description))).build(),
            issue,
            language)
        .findings();
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "The linked issue requires 'paid listings stay at the top of the search'."
            + " | A issue vinculada exige 'anúncios pagos ficam no topo da busca'.",
        "The acceptance criterion for paid featuring of premium stores is not met."
            + " | O critério de aceitação de destaque pago para lojas premium não foi atendido."
      })
  void aFindingRestingOnAnInventedCriterionIsDroppedInEitherLanguage(
      String english, String portuguese) {
    assertTrue(held(english, ENGLISH_ISSUE).isEmpty(), english);
    assertTrue(held(portuguese, PORTUGUESE_ISSUE).isEmpty(), portuguese);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "The service accepts a ninth listing, but the linked issue requires 'at most 8 active"
            + " listings'. | O serviço aceita o nono anúncio, mas a issue vinculada exige 'no"
            + " máximo 8 anúncios ativos'.",
        "The acceptance criterion 'at most 8 active listings' is not enforced."
            + " | O critério de aceitação 'no máximo 8 anúncios ativos' não é aplicado."
      })
  void anUnmetCriterionIsFlooredToMediumInEitherLanguage(String english, String portuguese) {
    for (var description : List.of(english, portuguese)) {
      var held = held(description, description.equals(english) ? ENGLISH_ISSUE : PORTUGUESE_ISSUE);
      assertEquals(1, held.size(), description);
      assertEquals("medium", held.getFirst().risk(), description);
      assertEquals("medium", held.getFirst().confidence(), description);
    }
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "Adds retries across +555 lines in 6 files. | Adiciona novas tentativas em +555 linhas em"
            + " 6 arquivos.",
        "One medium finding remains. | Um achado médio permanece.",
        "It touches 6 files. | Altera 6 arquivos.",
        "17 findings were raised. | 17 achados foram levantados."
      })
  void anInventedCountOrSizeIsCutInEitherLanguage(String english, String portuguese) {
    assertEquals(
        "Adds a retry.",
        CountStatements.withoutCounts(
            "Adds a retry. " + english, ReviewLanguage.ENGLISH, PurposeCuts.Sink.NONE));
    assertEquals(
        "Adiciona uma nova tentativa.",
        CountStatements.withoutCounts(
            "Adiciona uma nova tentativa. " + portuguese,
            ReviewLanguage.PT_BR,
            PurposeCuts.Sink.NONE));
  }
}
