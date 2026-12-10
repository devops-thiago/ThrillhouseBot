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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Holding a pt-BR review's findings to the linked issue (#1653): Portuguese citations held to a
 * Portuguese issue as English ones are to an English issue, a citation against an issue in the
 * other language or issues in both left unjudged whatever their numbers (#1678), an English cue
 * making a terse citation English (#1676), Portuguese cuts that never start at an article (#1677)
 * and an issue's language read from its words, not its identifiers (#1679).
 */
class LinkedIssueCitationsPortugueseTest {

  private static final String PT_BR = ReviewLanguage.PT_BR;

  /** ThrillhouseBot-test#228 as a Portuguese issue. */
  private static final String PT_228 =
      """
      Issues this pull request is linked to: #228

      ### Issue #228: Cobrança de assinaturas da newsletter (Kotlin)
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] Assinantes do plano mensal são cobrados pelo preço de tabela uma vez por período, e \
      uma fatura é registrada para cada cobrança bem-sucedida.
      - [ ] Um assinante que já tem fatura para um período não é cobrado de novo nesse período.
      - [ ] Assinantes do plano anual são cobrados apenas no mês de renovação.
      Issue body:
      ## Resumo
      Adiciona um serviço em Kotlin que cobra os assinantes da newsletter a cada período.
      """;

  /** ThrillhouseBot-test#228, in English as it was written. */
  private static final String EN_228 =
      """
      Issues this pull request is linked to: #228

      ### Issue #228: Newsletter subscription billing service (Kotlin)
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] Monthly-plan subscribers are charged their plan's list price once per billing period, \
      and an invoice is recorded for each successful charge.
      - [ ] A subscriber who already has an invoice for a period is not charged again for that \
      period.
      - [ ] Annual-plan subscribers are charged only in their renewal month.
      Issue body:
      ## Summary
      Add a Kotlin service that bills newsletter subscribers each period.
      """;

  /** ThrillhouseBot-test#225 as a Portuguese issue. */
  private static final String PT_225 =
      """
      Issues this pull request is linked to: #225

      ### Issue #225: Serviço de agrupamento de pedidos (Go)
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] `POST /batches` agrupa os pedidos por zona em lotes de no máximo \
      `PICKBATCH_MAX_ORDERS` pedidos e no máximo 40 kg por carrinho.
      - [ ] `POST /batches` rejeita requisições com mais de 1.000 pedidos com HTTP 413.
      """;

  /** Two Portuguese issues. */
  private static final String PT_228_AND_231 =
      """
      Issues this pull request is linked to: #228, #231

      ### Issue #228: Cobrança de assinaturas da newsletter
      Acceptance criteria (from the issue):
      - [ ] Assinantes do plano anual são cobrados apenas no mês de renovação.

      ### Issue #231: Validador de leituras de hidrômetro
      Acceptance criteria (from the issue):
      - [ ] Leituras com valor negativo em litros são rejeitadas com o motivo `negative`.
      """;

  /** #231's English criterion, translated faithfully. */
  private static final String NEGATIVE_READINGS_PT =
      "Leituras com valor negativo em litros são rejeitadas com o motivo `negative`";

  /** A Portuguese billing issue and an English meter issue, under the given numbers. */
  private static String mixed(int portuguese, int english) {
    var first = Math.min(portuguese, english);
    var second = Math.max(portuguese, english);
    var sections =
        List.of(
            """
            ### Issue #%d: Cobrança de assinaturas da newsletter
            Acceptance criteria (from the issue):
            - [ ] Assinantes do plano anual são cobrados apenas no mês de renovação.
            """
                .formatted(portuguese),
            """
            ### Issue #%d: Water meter reading validator
            Acceptance criteria (from the issue):
            - [ ] Readings with a negative litre value are rejected with reason `negative`.
            """
                .formatted(english));
    var ordered = portuguese < english ? sections : sections.reversed();
    return "Issues this pull request is linked to: #%d, #%d\n\n%s\n%s"
        .formatted(first, second, ordered.get(0), ordered.get(1));
  }

  private static ReviewResponse.Finding finding(
      String risk, String confidence, String title, String description) {
    return new ReviewResponse.Finding(
        risk, confidence, "src/Billing.kt", 49, title, description, null, null);
  }

  private static ReviewResponse responseOf(ReviewResponse.Finding... findings) {
    return new ReviewResponse(List.of(findings), List.of(), null);
  }

  private static ReviewResponse.Finding only(ReviewResponse response) {
    assertEquals(1, response.findings().size());
    return response.findings().getFirst();
  }

  private static ReviewResponse inPortuguese(ReviewResponse.Finding finding, String issues) {
    return LinkedIssueCitations.apply(responseOf(finding), issues, PT_BR);
  }

  // A (#1653): Portuguese citations held to a Portuguese issue, as English ones are.

  @ParameterizedTest
  @ValueSource(
      strings = {
        "A issue vinculada exige 'reembolsos são emitidos em até um dia após a recusa'.",
        "As issues relacionadas pedem: \"reembolsos são emitidos em até um dia\".",
        "O critério de aceitação 'reembolsos instantâneos' não é atendido.",
        "Os critérios de aceite 'reembolsos instantâneos' não são atendidos.",
        "O critério da issue 'reembolsos instantâneos' não é atendido.",
        "A issue vinculada #228 exige 'reembolsos instantâneos'.",
        "A issue #228 exige 'reembolsos instantâneos'.",
        "O critério de aceitação de reembolsos instantâneos após recusa não é atendido."
      })
  void aFindingWhoseOnlyClaimIsACriterionTheIssueDoesNotHoldIsDropped(String description) {
    var response = inPortuguese(finding("high", "high", "Reembolsos", description), PT_228);

    assertTrue(response.findings().isEmpty(), description);
  }

  @Test
  void aSentenceCitingAnUnheldCriterionIsCutAndTheOtherClaimsKept() {
    var held =
        only(
            inPortuguese(
                finding(
                    "high",
                    "high",
                    "O laço de cobrança aborta",
                    "O laço de cobrança aborta no primeiro erro. A issue vinculada exige"
                        + " 'reembolsos instantâneos'. Ninguém é cobrado depois."),
                PT_228));

    assertEquals(
        "O laço de cobrança aborta no primeiro erro. Ninguém é cobrado depois.",
        held.description());
    assertEquals("high", held.risk());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O gateway cobra o preço de tabela duas vezes por período, porque o critério de aceitação"
            + " 'reembolsos são instantâneos' nunca foi implementado.",
        "O gateway cobra o preço de tabela duas vezes por período porque o critério de aceitação"
            + " 'reembolsos são instantâneos' nunca foi implementado.",
        "O gateway cobra o preço de tabela duas vezes por período, e o critério de aceitação de"
            + " reembolsos instantâneos após recusa não é atendido."
      })
  void aCitationJoinedByACommaOrASubordinatorLosesOnlyItsClause(String description) {
    var held = only(inPortuguese(finding("high", "high", "Cobrança dupla", description), PT_228));

    assertEquals("O gateway cobra o preço de tabela duas vezes por período.", held.description());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O código cobra todo mês e viola o critério de aceitação 'Assinantes do plano anual são"
            + " cobrados apenas no mês de renovação'.",
        "O critério de aceitação de assinantes do plano anual cobrados no mês de renovação não é"
            + " atendido.",
        "A issue vinculada #228 exige 'Assinantes do plano anual são cobrados apenas no mês de"
            + " renovação', mas o código cobra todo mês."
      })
  void aFindingReportingAnUnmetCriterionTheIssueHoldsIsRaisedOntoAThread(String description) {
    var held =
        only(
            inPortuguese(
                finding("low", "low", "Planos anuais cobrados todo mês", description), PT_228));

    assertEquals("medium", held.risk());
    assertEquals("medium", held.confidence());
    assertEquals(description, held.description());
    assertTrue(Finding.fromAiResponse(held).postsInline());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O limite de 40000 gramas atende ao critério de aceitação 'no máximo 40 kg por carrinho'.",
        "O limite de 40000 gramas cumpre o critério de aceitação 'no máximo 40 kg por carrinho'.",
        "O limite de 40000 gramas implementa o critério de aceitação 'no máximo 40 kg por"
            + " carrinho'.",
        "O limite de 40000 gramas satisfaz o critério de aceitação 'no máximo 40 kg por carrinho'.",
        "O limite está de acordo com a issue vinculada #225: 'no máximo 40 kg por carrinho'.",
        "O limite é de 40000 gramas, conforme o critério de aceitação 'no máximo 40 kg por"
            + " carrinho' exige.",
        "O limite é de 40000 gramas, o que o critério de aceitação 'no máximo 40 kg por carrinho'"
            + " exige.",
        "O critério de aceitação 'no máximo 40 kg por carrinho' é cumprido pela constante de 40000"
            + " gramas."
      })
  void aFindingSayingTheCodeMeetsTheCriterionIsNotRaised(String description) {
    var finding = finding("low", "low", "O comentário fala em 25 kg", description);

    assertSame(finding, only(inPortuguese(finding, PT_225)));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O limite de 60000 gramas não atende ao critério de aceitação 'no máximo 40 kg por"
            + " carrinho'.",
        "O código não limita os carrinhos, o que o critério de aceitação 'no máximo 40 kg por"
            + " carrinho' exige.",
        "O limite de 60000 gramas viola o critério de aceitação 'no máximo 40 kg por carrinho'.",
        "Nada implementa o critério de aceitação 'no máximo 40 kg por carrinho'.",
        "O carrinho aceita 60 kg em vez do critério de aceitação 'no máximo 40 kg por carrinho'."
      })
  void aNegatedOrViolatedCriterionIsRaised(String description) {
    var held =
        only(inPortuguese(finding("low", "low", "Carrinhos com 60 kg", description), PT_225));

    assertEquals("medium", held.risk());
    assertEquals("medium", held.confidence());
  }

  @Test
  void aCriterionNamedInTooFewWordsIsNotJudged() {
    var finding =
        finding(
            "high",
            "high",
            "Reembolso falha",
            "Isso quebra o critério de aceitação para reembolsos.");

    assertSame(finding, only(inPortuguese(finding, PT_228)));
  }

  @Test
  void aNumberedPortugueseAttributionReadsOnlyThatIssue() {
    var criterion = "'Assinantes do plano anual são cobrados apenas no mês de renovação'";
    var wrong = "A issue vinculada #231 exige " + criterion + ".";
    var right = "A issue vinculada #228 exige " + criterion + ".";

    assertTrue(
        inPortuguese(finding("low", "low", "Planos anuais", wrong), PT_228_AND_231)
            .findings()
            .isEmpty());
    assertEquals(
        "medium",
        only(inPortuguese(finding("low", "low", "Planos anuais", right), PT_228_AND_231))
            .confidence());
  }

  /** G: the same finding is held only in a pt-BR review; an English one reads no Portuguese. */
  @Test
  void anEnglishReviewReadsNoPortugueseCitation() {
    var invented =
        finding(
            "high",
            "high",
            "Reembolsos",
            "O critério de aceitação 'reembolsos instantâneos' não é atendido.");
    var unmet =
        finding(
            "low",
            "low",
            "Planos anuais",
            "O código viola o critério de aceitação 'Assinantes do plano anual são cobrados apenas"
                + " no mês de renovação'.");

    assertSame(
        invented,
        only(LinkedIssueCitations.apply(responseOf(invented), PT_228, ReviewLanguage.ENGLISH)));
    assertSame(unmet, only(LinkedIssueCitations.apply(responseOf(unmet), PT_228, "")));
    assertSame(unmet, only(LinkedIssueCitations.apply(responseOf(unmet), PT_228, null)));
    assertTrue(inPortuguese(invented, PT_228).findings().isEmpty());
    assertEquals("medium", only(inPortuguese(unmet, PT_228)).confidence());
  }

  // B (#1678): issues in two languages leave a citation unjudged, whatever their numbers.

  static Stream<Arguments> mixedLanguageCitations() {
    var citations =
        List.of(
            "Segundo as issues #228 e #231, o critério '"
                + NEGATIVE_READINGS_PT
                + "' não é atendido.",
            "Segundo as issues #228 e #231, o critério 'Assinantes do plano anual são cobrados apenas"
                + " no mês de renovação' não é atendido.",
            "Segundo as issues #228 e #231, o critério 'reembolsos são instantâneos' não é atendido.",
            "O critério de aceitação '" + NEGATIVE_READINGS_PT + "' não é atendido.",
            "O critério de aceitação de leituras negativas rejeitadas com motivo negative não é"
                + " atendido.");
    return citations.stream()
        .flatMap(
            citation ->
                Stream.of(
                    Arguments.of(citation, mixed(228, 231)),
                    Arguments.of(citation, mixed(231, 228))));
  }

  @ParameterizedTest
  @MethodSource("mixedLanguageCitations")
  void aCitationAgainstIssuesInBothLanguagesIsLeftUnjudged(String description, String issues) {
    var finding = finding("low", "low", "Leituras negativas aceitas", description);

    assertSame(finding, only(inPortuguese(finding, issues)));
  }

  /**
   * An unnamed citation that one linked issue holds word for word is the one exception: it is held
   * to the issues written in its language (#1653, pinned by {@code
   * aMixedLanguagePairIsJudgedInTheCitationsLanguageWhateverTheSectionOrder}), so it is raised
   * whatever the issues' numbers.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "A issue vinculada exige 'Readings with a negative litre value are rejected with reason"
            + " `negative`'.",
        "A issue vinculada exige 'Assinantes do plano anual são cobrados apenas no mês de"
            + " renovação'."
      })
  void anUnnamedCitationOneOfTheIssuesHoldsIsRaisedWhateverTheirNumbers(String description) {
    var finding = finding("low", "low", "Cobrança incorreta", description);

    var lower = only(inPortuguese(finding, mixed(228, 231)));
    var higher = only(inPortuguese(finding, mixed(231, 228)));

    assertEquals("medium", lower.confidence());
    assertEquals(lower, higher);
  }

  @Test
  void theOutcomeDoesNotDependOnWhichIssueHasTheLowerNumber() {
    var description =
        "Segundo as issues #228 e #231, o critério '" + NEGATIVE_READINGS_PT + "' não é atendido.";
    var finding = finding("low", "low", "Leituras negativas aceitas", description);

    assertEquals(
        inPortuguese(finding, mixed(228, 231)).findings(),
        inPortuguese(finding, mixed(231, 228)).findings());
    assertEquals(
        LinkedIssueCitations.citationsInFoldedText(description, mixed(228, 231), PT_BR),
        LinkedIssueCitations.citationsInFoldedText(description, mixed(231, 228), PT_BR));
  }

  @Test
  void aCitationOfTheOneIssueInItsOwnLanguageIsStillJudged() {
    var invented = "A issue #228 exige 'reembolsos são instantâneos'.";

    // #228 is the Portuguese issue: the invented criterion is dropped.
    assertTrue(
        inPortuguese(finding("high", "high", "Reembolsos", invented), mixed(228, 231))
            .findings()
            .isEmpty());
    // #228 is the English issue: a Portuguese criterion cannot be held to it.
    var finding = finding("high", "high", "Reembolsos", invented);
    assertSame(finding, only(inPortuguese(finding, mixed(231, 228))));
  }

  @Test
  void bothIssuesInPortugueseJudgeTheCitation() {
    var invented =
        "Segundo as issues #228 e #231, o critério 'reembolsos são instantâneos' não é atendido."
            + " O laço aborta.";
    var held = only(inPortuguese(finding("high", "high", "Reembolsos", invented), PT_228_AND_231));

    assertEquals("O laço aborta.", held.description());
  }

  // C (#1676): an English cue in a sentence of no clear language makes the citation English.

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Linked issue's 'instant refunds' criterion unmet",
        "Acceptance criterion 'instant refunds' unmet.",
        "Acceptance criterion for instant refunds unmet."
      })
  void aTerseEnglishCitationOfAnEnglishIssueIsJudgedAsInAnEnglishReview(String title) {
    var finding = finding("high", "high", title, "Nenhum reembolso é emitido após a recusa.");

    assertTrue(inPortuguese(finding, EN_228).findings().isEmpty(), title);
    assertTrue(
        LinkedIssueCitations.apply(responseOf(finding), EN_228, ReviewLanguage.ENGLISH)
            .findings()
            .isEmpty());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O critério de aceitação 'reembolsos instantâneos' não é atendido.",
        "A issue vinculada exige 'Assinantes do plano anual são cobrados apenas no mês de"
            + " renovação'.",
        "O critério de aceitação de reembolsos instantâneos após recusa não é atendido.",
        "Issue #228: 'instant refunds'."
      })
  void aPortugueseCitationOfAnEnglishIssueIsLeftUnjudged(String description) {
    var finding = finding("low", "low", "Reembolsos", description);

    // Left as it is written, except that the one linked issue is named by its number (#1684).
    assertEquals(
        finding(
            "low",
            "low",
            "Reembolsos",
            description.replace("issue vinculada exige", "issue vinculada #228 exige")),
        only(inPortuguese(finding, EN_228)));
  }

  @Test
  void anEnglishCitationInAPortugueseSentenceIsJudgedInEnglish() {
    var held =
        only(
            inPortuguese(
                finding(
                    "low",
                    "low",
                    "Planos anuais",
                    "O código cobra todo mês e viola o acceptance criterion 'Annual-plan subscribers"
                        + " are charged only in their renewal month'."),
                EN_228));

    assertEquals("medium", held.confidence());
  }

  // D (#1677): a Portuguese citation is never cut at an article.

  @Test
  void aPortugueseCutNeverStartsAtTheArticleAs() {
    var exceptions =
        "O handler descarta as exceções que o critério de aceitação 'reembolsos instantâneos'"
            + " exige registrar, então o erro some.";
    var charges =
        "O job processa as cobranças conforme o critério de aceitação de reembolsos instantâneos"
            + " após recusa.";
    var issues =
        "Segundo as issues #228 e #231, o critério 'reembolsos instantâneos' não é atendido.";

    for (var sentence : List.of(exceptions, charges, issues)) {
      var held =
          only(
              inPortuguese(
                  finding("high", "high", "Cobrança", sentence + " A fatura não é gravada."),
                  PT_228_AND_231));
      // No joiner precedes the citation: its sentence goes whole, never "O handler descarta, …".
      assertEquals("A fatura não é gravada.", held.description(), sentence);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O handler descarta as exceções, embora o critério de aceitação 'reembolsos instantâneos'"
            + " exija registrá-las, então o erro some.|O handler descarta as exceções, então o erro"
            + " some.",
        "O job processa as cobranças enquanto o critério de aceitação 'reembolsos instantâneos'"
            + " pede outra ordem.|O job processa as cobranças.",
        "O job processa as cobranças já que a issue vinculada exige 'reembolsos instantâneos'."
            + "|O job processa as cobranças.",
        "O job processa as cobranças apesar do critério de aceitação 'reembolsos instantâneos'."
            + "|O job processa as cobranças."
      })
  void aCutAtAPortugueseJoinerKeepsTheVerbsObject(String description) {
    var parts = description.split("\\|");
    var held = only(inPortuguese(finding("high", "high", "Cobrança", parts[0]), PT_228));

    assertEquals(parts[1], held.description());
  }

  // D (#1677, follow-up): in a pt-BR review "as" joins no citation, whatever its language.

  @Test
  void anEnglishCitationAfterThePortugueseArticleAsTakesItsWholeSentence() {
    var maintainers =
        "O job processa as cobranças e the linked issue's 'instant refunds' criterion is unmet.";
    var finding = finding("high", "high", "Cobrança", maintainers + " A fatura não é gravada.");

    // Never "O job processa.": no other joiner precedes the English citation, so its sentence goes.
    assertEquals("A fatura não é gravada.", only(inPortuguese(finding, EN_228)).description());
    assertTrue(
        inPortuguese(finding("high", "high", "Cobrança", maintainers), EN_228)
            .findings()
            .isEmpty());
  }

  @Test
  void anEnglishCitationAfterThePortugueseArticleAsIsCutAtTheCommaBeforeIt() {
    var bots =
        "O handler descarta as exceções sem registro, e the linked issue's 'instant refunds'"
            + " criterion unmet.";

    assertEquals(
        "O handler descarta as exceções sem registro.",
        only(inPortuguese(finding("high", "high", "Exceções", bots), EN_228)).description());
  }

  @Test
  void onlyAnEnglishReviewCutsAnEnglishCitationAtAs() {
    var description =
        "The loop retries charges as the linked issue's 'refunds are instant' demands.";
    var finding = finding("high", "high", "Charges run twice", description);

    assertEquals(
        "The loop retries charges.",
        only(LinkedIssueCitations.apply(responseOf(finding), EN_228, ReviewLanguage.ENGLISH))
            .description());
    // In a pt-BR review "as" may be the article, so the sentence goes whole, and the finding
    // with it.
    assertTrue(inPortuguese(finding, EN_228).findings().isEmpty());
  }

  @ParameterizedTest
  @MethodSource("englishCitations")
  void anEnglishCitationIsCutAsInAnEnglishReview(String description, String expected) {
    var finding = finding("high", "high", "Charges run twice", description);

    var english =
        only(LinkedIssueCitations.apply(responseOf(finding), EN_228, ReviewLanguage.ENGLISH));
    var portuguese = only(inPortuguese(finding, EN_228));

    assertEquals(expected, english.description());
    assertEquals(english, portuguese);
  }

  static Stream<Arguments> englishCitations() {
    return Stream.of(
        Arguments.of(
            "The gateway charges the plan's list price twice per period because the linked issue's"
                + " 'refunds are instant' criterion was never implemented.",
            "The gateway charges the plan's list price twice per period."),
        Arguments.of(
            "Invoices are not checked, and issue #228 says 'refunds are instant'.",
            "Invoices are not checked."),
        Arguments.of(
            "The charge loop aborts. The acceptance criterion for instant refunds after a decline is"
                + " not met, so nothing is refunded.",
            "The charge loop aborts."));
  }

  // F: an issue too short to tell its language is read as English (ProseLanguage.ofIssue).

  /** An English issue of one terse criterion: one English marker, too few for ProseLanguage.of. */
  private static final String TERSE_300 =
      """
      Issues this pull request is linked to: #300

      ### Issue #300: Charge retries
      Acceptance criteria (from the issue):
      - [ ] Retry failed charges up to three times.
      """;

  @Test
  void anEnglishCitationOfAnIssueTooShortToTellIsJudged() {
    var invented =
        finding(
            "high",
            "high",
            "Acceptance criterion 'instant refunds' unmet.",
            "Nenhum reembolso é emitido após a recusa.");
    var held =
        finding(
            "low",
            "low",
            "Retentativas",
            "O laço desiste no primeiro erro e viola o acceptance criterion 'Retry failed charges"
                + " up to three times'.");

    assertTrue(inPortuguese(invented, TERSE_300).findings().isEmpty());
    assertEquals("medium", only(inPortuguese(held, TERSE_300)).confidence());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "O critério de aceitação 'reembolsos instantâneos' não é atendido.",
        "O código viola o critério de aceitação 'Tentar de novo as cobranças falhas até três"
            + " vezes'."
      })
  void aPortugueseCitationOfAnIssueTooShortToTellIsNotJudged(String description) {
    var finding = finding("high", "high", "Retentativas", description);

    assertSame(finding, only(inPortuguese(finding, TERSE_300)));
  }

  /** An issue with no marker of either language leans to neither, so it judges both. */
  @Test
  void anIssueWithNoMarkerJudgesACitationInEitherLanguage() {
    var issue =
        """
        Issues this pull request is linked to: #42

        ### Issue #42: Limite
        - [ ] Rejeitar valores negativos
        """;
    var held =
        finding(
            "low",
            "low",
            "Limite",
            "O código viola o critério de aceitação 'Rejeitar" + " valores negativos'.");

    assertEquals("medium", only(inPortuguese(held, issue)).confidence());
    for (var invented :
        List.of(
            "O critério de aceitação 'reembolsos instantâneos' não é atendido.",
            "The acceptance criterion 'instant refunds' is not met.")) {
      assertTrue(
          inPortuguese(finding("high", "high", "Limite", invented), issue).findings().isEmpty(),
          invented);
    }
  }

  @Test
  void aGapIsHeldToAnIssueTooShortToTellOnlyInEnglish() {
    var english =
        "Linked issue #300: 'Refunds are issued to the card within a day.' — nenhum arquivo"
            + " implementa isso.";
    var portuguese =
        "Linked issue #300: 'Reembolsos são emitidos para o cartão em até um dia.' — nenhum"
            + " arquivo implementa isso.";

    assertEquals(
        List.of(portuguese),
        LinkedIssueCitations.screenGaps(List.of(english, portuguese), TERSE_300, PT_BR));
  }

  @Test
  void aGapNamingNoLinkedIssueIsKeptWhenTheIssuesAreInBothLanguages() {
    var english =
        "Linked issue #999: 'Refunds are issued to the card within a day.' — nenhum arquivo"
            + " implementa isso.";
    var portuguese =
        "Linked issue #999: 'Reembolsos são emitidos para o cartão em até um dia.' — nenhum"
            + " arquivo implementa isso.";
    var gaps = List.of(english, portuguese);

    // Whatever the issues' numbers, no issue in the other language can hold either criterion.
    assertEquals(gaps, LinkedIssueCitations.screenGaps(gaps, mixed(228, 231), PT_BR));
    assertEquals(gaps, LinkedIssueCitations.screenGaps(gaps, mixed(231, 228), PT_BR));
    // Two Portuguese issues judge the Portuguese criterion, and keep the English one.
    assertEquals(List.of(english), LinkedIssueCitations.screenGaps(gaps, PT_228_AND_231, PT_BR));
  }

  // E (#1679): identifiers in a Portuguese issue do not make it English.

  @Test
  void anInventedCriterionAgainstAPortugueseIssueMentioningIdentifiersIsDropped() {
    var issue =
        """
        Issues this pull request is linked to: #240

        ### Issue #240: Status da assinatura
        Acceptance criteria (from the issue):
        - [ ] O campo is_active deve ser falso quando a assinatura não tem fatura; to_json \
        retorna has_invoice e not_found.
        """;
    var invented =
        finding(
            "high",
            "high",
            "Status",
            "O critério de aceitação 'o campo is_active é sempre verdadeiro' não é atendido.");
    var held =
        finding(
            "low",
            "low",
            "Status",
            "O código viola o critério de aceitação 'O campo is_active deve ser falso quando a"
                + " assinatura não tem fatura'.");

    assertTrue(inPortuguese(invented, issue).findings().isEmpty());
    assertEquals("medium", only(inPortuguese(held, issue)).confidence());
  }

  // Bounded work, as for English (citationPassReadsInputABoundedNumberOfTimes).

  @ParameterizedTest
  @ValueSource(strings = {"quoted", "unquoted", "terse", "absent-quote"})
  void aPortugueseCitationPassReadsInputABoundedNumberOfTimes(String shape) {
    var unit =
        switch (shape) {
          case "quoted" ->
              "A issue #228 exige 'Assinantes do plano anual são cobrados apenas no mês de"
                  + " renovação'. ";
          case "unquoted" ->
              "O critério de aceitação de assinantes do plano anual cobrados no mês de renovação"
                  + " não é atendido; ";
          case "terse" -> "o critério de aceitação 'assinantes anuais' e ";
          default -> "A issue vinculada trata de cobrança. ";
        };
    var text = new CountedText(unit.repeat(2_000));

    var citations = LinkedIssueCitations.citationsInFoldedText(text, PT_228_AND_231, PT_BR);

    assertEquals(2_000, citations.size());
    var expected =
        switch (shape) {
          case "absent-quote" -> LinkedIssueCitations.Verdict.UNJUDGED;
          case "terse" -> LinkedIssueCitations.Verdict.UNMATCHED;
          default -> LinkedIssueCitations.Verdict.MATCHED;
        };
    assertTrue(citations.stream().allMatch(citation -> citation.verdict() == expected));
    assertTrue(
        citations.stream()
            .filter(citation -> citation.verdict() != LinkedIssueCitations.Verdict.UNJUDGED)
            .allMatch(LinkedIssueCitations.Citation::portuguese));
    assertTrue(text.reads[0] < text.length() * 80L, "Input reads: " + text.reads[0]);
  }

  /** Every regex read is counted; subsequences share the same counter. No wall-clock assertion. */
  private static final class CountedText implements CharSequence {
    private final String text;
    private final long[] reads;

    CountedText(String text) {
      this(text, new long[1]);
    }

    private CountedText(String text, long[] reads) {
      this.text = text;
      this.reads = reads;
    }

    @Override
    public int length() {
      return text.length();
    }

    @Override
    public char charAt(int index) {
      reads[0]++;
      return text.charAt(index);
    }

    @Override
    public CharSequence subSequence(int start, int end) {
      return new CountedText(text.substring(start, end), reads);
    }

    @Override
    public String toString() {
      return text;
    }
  }
}
