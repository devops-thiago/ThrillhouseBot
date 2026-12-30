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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.text.Normalizer;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The purpose sentence that credits the change with what the PR description, the title or a linked
 * issue states (#1629), cut while the summary it is rendered in lists the mismatch. The texts are
 * ThrillhouseBot-test#307's and the other round-20 corpus answers.
 */
class PurposeConformityTest {

  /** What the summary call wrote on ThrillhouseBot-test#307 in round 20. */
  private static final String PURPOSE_307 =
      "It implements the billed duration, the payable fee with grace period and rate handling, any"
          + " refund due to the driver, and a formatted receipt line — the features the PR"
          + " description states.";

  /** What that purpose says once the claim is cut at clause level. */
  private static final String FACTS_307 =
      "It implements the billed duration, the payable fee with grace period and rate handling, any"
          + " refund due to the driver, and a formatted receipt line.";

  /** The claim that refuted the paragraph, which the summary's own section contradicted. */
  private static final String CLAIM_307 = "the features the PR description states";

  private static final List<String> PATHS = List.of("src/main/A.java", "src/test/AT.java");

  /**
   * #307: the paragraph ends with the claim the section below it refutes. The facts before the dash
   * stay and the sentence still ends as it did; the paragraph is not given a computed lead, since
   * it still opens with the sentence it opened with. Nothing but the purpose paragraph is read: the
   * findings, gaps and rows come back as they went in.
   */
  @Test
  void aClaimThatClosesTheSentenceIsCutAtClauseLevel() {
    var summary = answer(PURPOSE_307);

    var screened = PurposeConformity.screen(summary, true, PATHS);

    assertEquals(FACTS_307, screened.prPurpose());
    assertFalse(screened.prPurpose().contains(CLAIM_307), screened.prPurpose());
    assertEquals(summary.totalFindings(), screened.totalFindings());
    assertEquals(summary.overallAssessment(), screened.overallAssessment());
    assertEquals(summary.descriptionGaps(), screened.descriptionGaps());
    assertEquals(summary.suggestedLabels(), screened.suggestedLabels());
    assertEquals(summary.fileSummaries(), screened.fileSummaries());
    assertEquals(summary.walkthroughDiagram(), screened.walkthroughDiagram());
    assertEquals(summary.addressedGaps(), screened.addressedGaps());
  }

  /** With no Description vs. Implementation entry and no unmet criterion, nothing is read. */
  @Test
  void nothingIsCutWhileTheSummaryListsNoMismatch() {
    var summary = answer(PURPOSE_307);

    assertSame(summary, PurposeConformity.screen(summary, false, PATHS));
  }

  /** A summary that is not there, or whose purpose says nothing, is returned as it is. */
  @Test
  void anAbsentSummaryOrAnEmptyPurposeIsLeftAlone() {
    assertNull(PurposeConformity.screen(null, true, PATHS));
    var blank = answer("  ");
    assertSame(blank, PurposeConformity.screen(blank, true, PATHS));
    var absent = answer(null);
    assertSame(absent, PurposeConformity.screen(absent, true, PATHS));
  }

  /**
   * Naming the issue as the source of the work is not claiming the work meets it: the sentence
   * holds no verb of stating after the issue, so it stays whatever the section lists.
   */
  @Test
  void aPurposeThatNamesTheIssueAsItsSourceIsKept() {
    var naming = answer("Adds the tool library waitlist from issue ThrillhouseBot-test#289 across");
    var named = answer("Adds the waitlist from issue #289.");

    assertSame(naming, PurposeConformity.screen(naming, true, PATHS));
    assertSame(named, PurposeConformity.screen(named, true, PATHS));
  }

  @ParameterizedTest
  @MethodSource("purposeSentencesWithoutClosingClaim")
  void aPurposeWithoutAClosingConformityClaimIsKept(String purpose) {
    assertKept(purpose);
  }

  static Stream<String> purposeSentencesWithoutClosingClaim() {
    return Stream.of(
        "Adds input validation, rejecting fields the request body expects.",
        "Stores display settings, including the page title the browser specifies.",
        "Uses the field mapping, with the field description the schema requires.",
        "The PR description states that the endpoint returns 400.",
        "The description says the fee is 5%.",
        "The linked issue asks for a waitlist, which the store does not cap.",
        "It implements the fee. The PR description states the cap is a ceiling.",
        "The PR description states everything the linked issue requires.",
        "The PR description says what was asked in issue #289.",
        "It does not implement the features the PR description states.",
        "It implements the fee, not the features the description promises.",
        "Unlike what the issue asks, the store never caps the waitlist.",
        "It cannot do what the description says.",
        "It does not implement what is stated in the PR description.",
        "It never covers whatever was asked in issue #289.",
        "It adds the fee, not what is described in the PR body.",
        "It adds the fee without what is described in the PR body.",
        "Adds a parser without the bounds the PR description requires.",
        "Adds a parser, without the bounds the PR description requires.",
        "Adds a parser, instead of the validation the PR description requires.",
        "Adds the floor, rather than the ceiling the PR description states.",
        "Adds the floor, unlike the ceiling the PR description states.",
        "Adds the floor, contrary to the ceiling the PR description states.",
        "It implements the fee, which is not as described in the PR body.",
        "It implements the fee, not as described in the PR body.",
        "It implements the fee, not as the description describes.",
        "It implements the fee, not quite as the description describes.",
        "It implements the fee, not necessarily as the description describes.",
        "It implements the fee, not arguably as described in the PR body.",
        "It implements the fee, not like the description describes.",
        "It implements the fee, not exactly as described in the PR body.",
        "It implements the fee, not fully as described in the PR body.",
        "It implements the fee, not really as described in the PR body.",
        "It implements the fee, not entirely as described in the PR body.",
        "It implements the fee, not strictly as described in the PR body.",
        "It implements the fee, not just as described in the PR body.",
        "It implements the fee, not even as described in the PR body.",
        "It implements the fee, not much as the issue asks.",
        "It implements the fee, but not just as the PR description states.",
        "It implements the fee, not only as described in the PR body.",
        "It implements the fee, not yet as described in the PR body.",
        "It implements the fee, not even remotely as described in the PR body.",
        "It implements the fee, not so much as described in the PR body.",
        "It implements the fee, not very much as described in the PR body.",
        "It implements the fee, not too much as the issue asks.",
        "It implements the fee, not that much as the issue asks.",
        "It implements the fee, not altogether as described in the PR body.",
        "It implements the fee, not at all as described in the PR body.",
        "It implements the fee, which isn't as described in the PR body.",
        "It implements the fee, which isn’t quite as described in the PR body.",
        "Adds the endpoints the issue requires.",
        "Adds the endpoint that the issue requires.",
        "Implements the retry the issue asks for.",
        "Adds the header the PR description expects.",
        "Adds the fields the description listed.",
        "Implements the billing features the issue requires.",
        "Adds the feature flag the issue requires.",
        "The PR description lists the features the issue requires.",
        "Reverts the change the issue describes.",
        "Adds its features the issue lists.",
        "Adds a \"the features\" toggle the issue lists.",
        "Adds \"the features\" the issue lists.",
        "It implements the fee, not the requirements the issue lists.",
        "Adds a webhook that notifies who the issue lists.",
        "Adds a webhook that notifies whoever the issue lists.",
        "Adds a webhook that notifies whoever is listed in the PR body.");
  }

  /**
   * The rc8 protection: a finding about one case, or a gap, never cuts the statement of what the
   * change does. Only a conformity claim is read, so a sentence with none stays whole.
   */
  @Test
  void aSentenceThatStatesWhatTheChangeDoesIsNeverCut() {
    var doing =
        answer("It implements the billed duration and the payable fee with a grace period.");

    assertSame(doing, PurposeConformity.screen(doing, true, PATHS));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements the daily cap — the features the PR description claims.",
        "It implements the daily cap, as claimed in the PR body."
      })
  void aClosingClaimIsCutWhenItUsesClaimVerbs(String purpose) {
    assertEquals(
        "It implements the daily cap.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /**
   * A claim that sits inside its sentence is left alone: cutting it would break the sentence, or
   * drop the facts that follow it. ThrillhouseBot-test#297's opening is this shape, and the issue
   * leaves it to the maintainer.
   */
  @Test
  void aClaimInsideItsSentenceIsKept() {
    var inside =
        answer(
            "Adds the readings endpoint, as the title and linked issue ThrillhouseBot-test#283"
                + " describe: a `POST /readings` ingest path, plus the store.");

    assertSame(inside, PurposeConformity.screen(inside, true, PATHS));
  }

  @Test
  void aPrepositionalNegationImmediatelyBeforeAnAsLeadClaimIsKept() {
    var summary = answer("It implements the fee, rather than as described in the PR body.");

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements the fee, as\u00a0described in the PR body.",
        "It implements the fee, as described in the PR\u00a0body."
      })
  void aClosingClaimSeparatedByNonBreakingSpacesIsCut(String purpose) {
    assertEquals(
        "It implements the fee.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void aNonBreakingSpaceBeforeAnAsLeadDoesNotHideItsNegation() {
    var purpose = "It implements the fee, which is not\u00a0as described in the PR body.";
    assertKept(purpose);
  }

  /**
   * A denier anywhere before an English "as" claim keeps the sentence: whether it governs the claim
   * or another predicate cannot be told, and a cut may post a denial nobody wrote (#1862).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements the fee, which is not arbitrary, as described in the PR body.",
        "It implements the fee, which is not arbitrary as described in the PR body.",
        "It implements the fee, which is not so arbitrary as described in the PR body.",
        "It does not change the API and implements the fee as the issue asks."
      })
  void aNegationOfAnotherPredicateKeepsAnAsLeadClaim(String purpose) {
    assertKept(purpose);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Adds input validation without changing the route, the fields the PR description requires.",
        "Adds input validation instead of changing the route, the fields the PR description requires."
      })
  void aPrepositionalNegationInAnEarlierClauseDoesNotGovernTheClaim(String purpose) {
    assertEquals(
        purpose.substring(0, purpose.indexOf(", the fields")) + ".",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "It adds the floor rather than the ceiling — the features the PR description states.",
        "It adds the floor, unlike the ceiling — the features the PR description states.",
        "It adds the floor, contrary to the ceiling — the features the PR description states."
      })
  void aContrastMarkerInAnEarlierClauseDoesNotGovernTheClaim(String purpose) {
    assertEquals(
        purpose.substring(0, purpose.indexOf(" —")) + ".",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "It does not add caching — the features the PR description states.",
        "It does not add caching but implements the features the PR description states."
      })
  void aNegationInAnEarlierClauseDoesNotGovernTheClaim(String purpose) {
    assertEquals(
        purpose.substring(0, purpose.indexOf(purpose.contains(" but ") ? " but " : " —")) + ".",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /** Every shape of clause break opens the claim's clause, so the facts before it stay. */
  static Stream<String> closingClaims() {
    return Stream.of(
        "It implements the fee, as the description describes.",
        "It implements the fee; as issue #12 asks.",
        "It implements the fee - as described in the PR body.",
        "It implements the fee: the behaviour the PR title states.",
        "It implements the fee (as the acceptance criteria require).",
        "It implements the fee as the description says.",
        "It implements the fee, as the title and linked issue ThrillhouseBot-test#283 describe.",
        "It implements the fee — everything the linked issue requires.",
        "It implements the fee, — the features the PR description states.",
        "It implements the fee -- the features the PR description states.");
  }

  @ParameterizedTest
  @MethodSource("closingClaims")
  void aClaimAfterEveryKindOfClauseBreakIsCutAtClauseLevel(String purpose) {
    var screened = PurposeConformity.screen(answer(purpose), true, PATHS);

    assertEquals("It implements the fee.", screened.prPurpose());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements the cap, as asked for in issue #289.",
        "It implements the cap, as expected by the PR body.",
        "It implements the cap, as said in the PR body."
      })
  void aPassiveClaimUsesExtendedParticiples(String purpose) {
    assertEquals(
        "It implements the cap.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /**
   * The sentence ends as it did: with its own mark, with none when it had none, and with none added
   * when the facts before the claim already end with a mark no sentence break follows.
   */
  @Test
  void aCutSentenceKeepsTheMarkItEndedWith() {
    assertEquals(
        "It implements the fee!",
        PurposeConformity.screen(
                answer("It implements the fee — the features the PR description states!"),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It implements the fee.",
        PurposeConformity.screen(
                answer("It implements the fee — the features the PR description states**."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It implements the fee",
        PurposeConformity.screen(
                answer("It implements the fee — the features the PR description states"),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It implements the fee",
        PurposeConformity.screen(
                answer("It implements the fee — the features the PR description states**"),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It implements the fee?",
        PurposeConformity.screen(
                answer("It implements the fee?—the features the PR description states."),
                true,
                PATHS)
            .prPurpose());
  }

  @Test
  void aRestrictiveRelativeInTheFactsDoesNotTripTheFactsVeto() {
    var purpose = "Adds the export endpoint the issue requires, as described in the PR body.";

    assertEquals(
        "Adds the export endpoint the issue requires.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements what was asked in issue #289.",
        "It implements everything the issue requires.",
        "It implements whatever the issue requires.",
        "The PR description states the behavior and the change implements everything the issue requires."
      })
  void aFreeRelativeConformityClaimIsCut(String purpose) {
    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void aFreeRelativeClaimFollowedByMoreTextIsKept() {
    var summary = answer("It implements what was asked in issue #289, and adds a retry.");

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
  }

  /**
   * A relative clause on a generic head ("the features", "the requirements") restricts nothing: it
   * says the change delivers what the source states, like a free relative does (#1845). With no
   * clause break before it the sentence goes, as "It implements what the PR description states"
   * does.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements the features the PR description states.",
        "The change delivers the features the description promises.",
        "It implements the requirements the issue lists.",
        "It adds the behaviour the issue asks for.",
        "It adds the behavior that the PR description expects.",
        "It applies the changes the issue requests.",
        "It adds the functionality the issue requires.",
        "It implements all the features the PR description states.",
        "It implements the features which the PR description states.",
        "It delivers everything requested in issue #289.",
        "It delivers everything requested by the issue."
      })
  void aGenericHeadRestrictiveClaimTakesTheSentence(String purpose) {
    var summary = answer(purpose);

    assertEquals("", PurposeConformity.screen(summary, true, PATHS).prPurpose());
    assertSame(summary, PurposeConformity.screen(summary, false, PATHS));
  }

  /**
   * A generic head after a clause break is no concrete noun phrase to keep: the cut falls back to
   * the punctuation that opens the clause, and facts holding such a claim do not stand.
   */
  @Test
  void aGenericHeadAfterAClauseBreakIsCutWithItsConnector() {
    assertEquals(
        "It implements the fee.",
        PurposeConformity.screen(
                answer("It implements the fee, and the features the PR description states."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching.",
        PurposeConformity.screen(
                answer("It adds caching, as well as the requirements the issue lists."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching.",
        PurposeConformity.screen(
                answer("It adds caching, like the behaviour the issue requires."), true, PATHS)
            .prPurpose());
    assertEquals(
        "",
        PurposeConformity.screen(
                answer("It adds caching as the behaviour the issue requires."), true, PATHS)
            .prPurpose());
    assertEquals(
        "",
        PurposeConformity.screen(
                answer("It implements the features the PR description states, as issue #12 asks."),
                true,
                PATHS)
            .prPurpose());
  }

  /** The Portuguese generic heads, also written decomposed, under a pt-BR review only (#1845). */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Implementa os recursos que a descrição do PR afirma.",
        "Implementa os requisitos que a issue exige.",
        "Mantém o comportamento que a issue pede.",
        "Aplica as mudanças que a descrição do PR descreve.",
        "Aplica todas as alterações que a issue pede.",
        "Entrega as funcionalidades que a descrição do PR promete.",
        "Aplica as mudanc\u0327as que a descric\u0327a\u0303o do PR descreve."
      })
  void aPortugueseGenericHeadRestrictiveClaimTakesTheSentence(String purpose) {
    var summary = answer(purpose);

    assertEquals(
        "", PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR).prPurpose());
    assertSame(summary, PurposeConformity.screen(summary, false, PATHS, ReviewLanguage.PT_BR));
    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
  }

  /**
   * "conforme" and "como" open the claim's clause when they lead straight into it, as "as" does,
   * and "como" or "conforme" before the verb reads the source after it (#1845).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Implementa o limite conforme pedido na issue #289.",
        "Implementa o limite como pedido na issue #289.",
        "Implementa o limite como a descrição do PR descreve.",
        "Implementa o limite conforme a issue pede.",
        "Implementa o limite — como pede a issue #289.",
        "Implementa o limite, como afirma a descrição do PR.",
        "Implementa o limite conforme exige a issue.",
        "Implementa o limite, tal como pede a issue #289.",
        "Implementa o limite exatamente como a issue pede.",
        "Implementa o limite como descreve a descric\u0327a\u0303o do PR."
      })
  void aPortugueseConformeOrComoClaimIsCutAtClauseLevel(String purpose) {
    var summary = answer(purpose);

    assertEquals(
        "Implementa o limite.",
        PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR).prPurpose());
    assertSame(summary, PurposeConformity.screen(summary, false, PATHS, ReviewLanguage.PT_BR));
    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
  }

  /**
   * What stays under pt-BR, each case with the rule that keeps it: no closing claim, a "como" that
   * asks how, a negation before the lead, a negated free relative.
   */
  @ParameterizedTest(name = "{0}: {1}")
  @MethodSource("portugueseSentencesKept")
  void aPortugueseSentenceIsKept(String reason, String purpose) {
    var summary = answer(purpose);

    assertSame(
        summary, PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR), reason);
  }

  static Stream<Arguments> portugueseSentencesKept() {
    return Stream.of(
            // What stays under pt-BR: a concrete noun's relative clause, a "como" or "conforme"
            // that leads into something other than the claim, a negated claim, a source report and
            // the article "as".
            keptFor(
                "no closing claim",
                "Adiciona os endpoints que a issue exige.",
                "Adiciona as rotas que a issue exige.",
                "Recebe o limite como parâmetro.",
                "Retorna 400 conforme o RFC 7231.",
                "Retorna 400 conforme o RFC que a issue exige.",
                "Expõe o limite como o parâmetro que a issue exige.",
                "Não implementa o limite como a issue pede.",
                "Implementa a taxa, não como a descrição do PR descreve.",
                "Implementa a taxa, não conforme solicitado na descrição do PR.",
                "Implementa a taxa, mas não exatamente como pede a issue #289.",
                "Implementa a taxa diferente de como pede a issue #289.",
                "Não implementa a taxa como o que foi pedido na issue #289.",
                "Não implementa os recursos que a descrição do PR afirma.",
                "A descrição do PR lista os recursos que a issue exige.",
                "Adiciona o parâmetro conforme pedido.",
                "Adiciona o recurso que a issue pede.",
                "Reverte a mudança que a issue descreve."),
            // After a verb of explaining or showing, "como" asks how, and leads into no claim: the
            // sentence stays, as "Explains how the issue asks." does.
            keptFor(
                "interrogative como",
                "Mostra como pede a issue.",
                "Explica como a issue pede.",
                "Descreve como pede a issue.",
                "Atualiza o README para explicar como a issue pede.",
                "Documenta e mostra como a descrição do PR descreve.",
                "Atualiza o README para explicar exatamente como a issue pede.",
                "Atualiza o README para mostrar bem como a issue pede.",
                "Explica exatamente como a issue pede.",
                "Atualiza o README para documentar como a issue pede.",
                "Atualiza o README para detalhar como a issue pede.",
                "Ilustra como a issue pede.",
                "Adiciona um exemplo demonstrando como a issue pede."),
            // A pt-BR negation anywhere in the clause before the lead keeps the sentence, as on
            // main, even when an "e" or "mas" coordinates a second verb. English cuts "It does not
            // change the API and implements the fee as the issue asks." to its facts: a known
            // difference, kept because keeping a claim is safer than posting a denial the author
            // never wrote.
            keptFor(
                "negation before the lead",
                "Não altera a API e implementa a taxa como a issue pede.",
                "Não altera a API mas implementa a taxa conforme pedido na issue #289.",
                "Não implementa a taxa e limites como a issue pede.",
                "Não implementa a taxa e o limite como a issue pede.",
                "Não implementa a taxa e o limite conforme pedido na issue.",
                "Não implementa o cache e a taxa como pede a issue.",
                "Não implementa a taxa e Redis como a issue pede.",
                "Não implementa a taxa e cache como a issue pede.",
                "Não implementa a taxa e quaisquer limites como a issue pede.",
                "Não implementa a taxa e três limites como a issue pede.",
                "Não implementa a taxa e tre\u0302s limites como a issue pede.",
                "Não implementa cache e retry como a issue pede.",
                "Não implementa a taxa e o que foi pedido na issue #289."),
            keptFor(
                "negated free relative",
                "Não implementa o que foi pedido na issue #289.",
                "Nunca cobre tudo o que a descrição do PR afirma.",
                "Adiciona o campo, sem o que foi pedido na issue #289.",
                "Adiciona o campo, em vez do que foi pedido na issue #289.",
                "Na\u0303o implementa o que foi pedido na issue #289."))
        .flatMap(Function.identity());
  }

  private static Stream<Arguments> keptFor(String reason, String... purposes) {
    return Stream.of(purposes).map(purpose -> Arguments.of(reason, purpose));
  }

  /** The three pt-BR purposes #1845 quotes, word for word, under a pt-BR review only. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Implementa a taxa como a descrição do PR descreve.",
        "Implementa a taxa — como pede a issue #289."
      })
  void theQuotedPortugueseComoClaimsAreCut(String purpose) {
    var summary = answer(purpose);

    assertEquals(
        "Implementa a taxa.",
        PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR).prPurpose());
    assertSame(summary, PurposeConformity.screen(summary, false, PATHS, ReviewLanguage.PT_BR));
    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
  }

  /**
   * Under pt-BR only "as" stops being a restrictive connector; the others still keep their noun
   * phrase, and a claim with no words before it holds no generic head.
   */
  @Test
  void aPortugueseReviewKeepsTheOtherRestrictiveConnectors() {
    assertEquals(
        "It adds caching, including the eviction policy.",
        PurposeConformity.screen(
                answer("It adds caching, including the eviction policy the issue requires."),
                true,
                PATHS,
                ReviewLanguage.PT_BR)
            .prPurpose());
    var bare = answer("The PR description states.");
    assertSame(bare, PurposeConformity.screen(bare, true, PATHS, ReviewLanguage.PT_BR));
    assertEquals(
        "It implements the fee.",
        PurposeConformity.screen(
                answer("It implements the fee (the features the PR description states)."),
                true,
                PATHS,
                ReviewLanguage.PT_BR)
            .prPurpose());
  }

  /**
   * A partitive before a generic head ("none of", "some of", "part of") selects part of what the
   * source states, so it claims nothing whole and the sentence stays, in either language; "all of"
   * is still the whole (#1845).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements none of the features the PR description states.",
        "It implements some of the features the issue lists.",
        "It implements part of the requirements the issue lists.",
        "It implements half of the features the issue lists.",
        "It implements most of the requirements the issue lists.",
        "It implements one of the features the issue lists.",
        "It implements few of the features the issue lists.",
        "It implements only some of the requirements the issue lists.",
        "It implements several of the features the issue lists.",
        "It implements many of the features the issue lists.",
        "It implements a few of the features the issue lists.",
        "It implements not all of the features the issue lists.",
        "It implements nearly all of the features the issue lists.",
        "It implements almost all of the features that the issue lists.",
        "It implements nearly every one of the features the issue lists.",
        "It implements almost each of the features the issue lists.",
        "It implements not both of the requirements the issue lists.",
        "It implements nearly the rest of the features the issue lists.",
        "It implements two of the features the issue lists.",
        "It implements 2 of the features the issue lists.",
        "It implements three of the features the issue lists.",
        "It implements only two of the features the issue lists.",
        "It implements the majority of the features the issue lists.",
        "It implements a number of the features the issue lists.",
        "It implements a third of the features the issue lists.",
        "It implements a lot of the features the issue lists.",
        "It implements lots of the features the issue lists.",
        "It implements a bunch of the features the issue lists.",
        "It implements various of the features the issue lists.",
        "It implements a list of the features the issue lists."
      })
  void aPartitiveBeforeAGenericHeadIsKept(String purpose) {
    var summary = answer(purpose);

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
    assertSame(summary, PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR));
  }

  /**
   * A softened claim admits the match is partial, so the sentence stays. The softener stands right
   * before a whole-list quantifier, however long, or the leader "all"/"todos" of a generic head; or
   * right before the lead word of the claim ("almost as the issue asks"), its paired word included,
   * or before one "sempre" or "always" there (#1864). A contrast marker whose direct object is the
   * claim says the change differs from the source, so that sentence stays too, and so do the
   * sentences a negation already kept, a negated marker included (#1843).
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "en|It delivers almost every single one of the features that the issue lists.",
        "en|It delivers nearly the entire set of the features that the issue lists.",
        "en|It delivers almost all the features that the issue lists.",
        "pt|Entrega quase todos os recursos que a issue pede.",
        "pt|Entrega nem todos os recursos que a issue pede.",
        "en|It delivers **almost** all the features that the issue lists.",
        "en|It delivers **nearly** the entire set of the features that the issue lists.",
        "en|It delivers _nearly_ all of the features that the issue lists.",
        "pt|Entrega **quase** todos os recursos que a issue pede.",
        "pt|Implementa a taxa quase como a issue pede.",
        "pt|Implementa a taxa, quase como a issue pede.",
        "pt|Implementa a taxa quase conforme a issue pede.",
        "pt|Implementa a taxa quase exatamente como a issue pede.",
        "pt|Implementa a taxa quase sempre como a issue pede.",
        "pt|Implementa a taxa praticamente como a issue pede.",
        "pt|Implementa a taxa quase conforme pedido na issue #289.",
        "pt|Implementa a taxa quase\u00A0sempre exatamente como pede a issue #289.",
        "pt|Implementa a taxa nem como a issue pede.",
        "pt|Implementa a taxa não como a issue pede.",
        "pt|It implements the fee almost as the issue asks.",
        "en|It implements the fee almost as the issue asks.",
        "en|It implements the fee, nearly as the issue asks.",
        "en|It implements the fee practically as described in the PR body.",
        "en|It implements the fee virtually like the issue asks.",
        "en|It implements the fee almost always as the issue asks.",
        "en|It implements the fee almost exactly as the issue asks.",
        "en|It implements the fee mostly as the issue asks.",
        "en|It implements the fee largely as described in the PR body.",
        "en|It implements the fee, partly as the issue asks.",
        "en|It implements the fee partially as the issue asks.",
        "pt|Implementa a taxa parcialmente como a issue pede.",
        "pt|Implementa a taxa, em parte como a issue pede.",
        "pt|Implementa a taxa em\u00A0parte conforme pedido na issue #289.",
        "pt|Implementa a taxa em grande parte como a issue pede.",
        "pt|Implementa a taxa, em grande parte conforme pedido na issue #289.",
        "pt|Implementa a taxa na maior parte como a issue pede.",
        "pt|Implementa a taxa em sua maior parte como a issue pede.",
        "pt|Implementa a taxa majoritariamente como a issue pede.",
        "pt|Implementa a taxa virtualmente como a issue pede.",
        "en|It implements the fee, in part as the issue asks.",
        "en|It implements the fee for the most part as the issue asks.",
        "en|It implements the fee **almost** as the issue asks.",
        "en|It implements the fee _mostly_ as described in the PR body.",
        "pt|Implementa a taxa **em parte** como a issue pede.",
        "en|It adds the endpoints the issue requires, mostly as described in the PR body.",
        "en|It implements the fee - mostly as the issue asks.",
        "en|It implements the fee --mostly as the issue asks.",
        "en|It implements the fee, which differs from what the PR description states.",
        "en|It implements the fee, which contradicts what the PR description states.",
        "en|It implements the fee, which deviates from what the PR description states.",
        "en|It implements the fee, the inverse of what the PR description states.",
        "en|It implements the fee, though differently than the PR description states.",
        "en|It implements the fee, in contrast to what the PR description states.",
        "en|It implements the fee — opposite to what the PR description states.",
        "en|It implements the fee, the opposite of what the PR description states.",
        "en|It implements the fee, different from what the PR description states.",
        "en|It implements the fee differently from what the PR description states.",
        "en|The fee and the cap differ from what the PR description states.",
        "en|The fee and the cap deviate from what the issue asks.",
        "en|The fee and the cap contradict all of the features that the issue lists.",
        "en|It implements the fee, differing from what was asked in issue #289.",
        "en|It implements the fee, contradicting everything the issue requires.",
        "en|It implements the fee, which contradicted the behaviour the PR description"
            + " states.",
        "en|It implements the fee as the inverse of what the PR description states.",
        "en|It implements the fee, differently than as the issue asks.",
        "en|It implements the fee differently than as described in the PR body.",
        "en|It implements the fee, which **differs** from *what* the PR description" + " states.",
        "en|It implements the fee, which __DIFFERS from__ what the PR description" + " states.",
        "en|It implements the fee, which differs\u00A0from\u00A0what the PR"
            + " description states.",
        "en|It implements the fee, which not only differs from what the PR description"
            + " states.",
        "en|It no longer adds the cap in contrast to what the issue asks.",
        "en|It implements the fee, which contradicts the requirements which the issue" + " lists.",
        "pt|Implementa a taxa, que difere do que a descrição do PR afirma.",
        "pt|Implementa a taxa, que difere\u00A0de como a issue pede.",
        "pt|Implementa a taxa, que contradiz o que a descrição do PR afirma.",
        "pt|Implementa a taxa, que **CONTRADIZ** o que a descric\u0327a\u0303o do PR" + " afirma.",
        "pt|Implementa a taxa, contradizendo tudo o que foi pedido na issue #289.",
        "pt|Implementa a taxa, que diverge de tudo o que a issue pede.",
        "pt|Implementa a taxa, divergindo dos recursos que a issue pede.",
        "pt|Implementa a taxa, o inverso do que a descrição do PR afirma.",
        "pt|Implementa a taxa, o oposto do que a descrição do PR afirma.",
        "pt|Implementa a taxa, oposta ao que a descrição do PR afirma.",
        "pt|Implementa a taxa, em contraste com o que a descrição do PR afirma.",
        "pt|Implementa a taxa, diferentemente do que a descrição do PR afirma.",
        "pt|Implementa as taxas, diferentes do que a descrição do PR afirma.",
        "pt|Implementa a taxa, que differs from what the PR description states.",
        "en|It adds the fee, different than what the issue asks.",
        "en|It adds the fee, which differed from what the issue asks.",
        "en|It adds the fee, which diverges from what the issue asks.",
        "en|It adds the fee, which diverged from what the issue asks.",
        "en|The caps diverge from what the issue asks.",
        "en|It adds the fee, diverging from what the issue asks.",
        "en|It adds the fee, the exact opposite of what the issue asks.",
        "en|It adds the fee, the direct opposite of what the issue asks.",
        "en|It adds the fee, the complete opposite of what the issue asks.",
        "en|It adds the fee, which differs from how the issue describes.",
        "pt|Implementa a taxa, que contraria o que a issue pede.",
        "pt|Implementa a taxa, contrariando o que a issue pede.",
        "pt|Implementa a taxa, que divergiu do que a issue pede.",
        "pt|Implementa a taxa, que diferiu do que a issue pede.",
        "pt|Implementa a taxa, que contradisse o que a issue pede.",
        "pt|Implementa as taxas, que contrariam o que a issue pede.",
        "pt|Implementa a taxa, que contrariou o que a issue pede.",
        "pt|Implementa as taxas, que contrariaram o que a issue pede.",
        "pt|Implementa a taxa, que contrariava o que a issue pede.",
        "pt|Implementa as taxas, que contradisseram o que a issue pede.",
        "pt|Implementa a taxa, que contradizia o que a issue pede.",
        "pt|Implementa as taxas, que diferiam do que a issue pede.",
        "pt|Implementa as taxas, que divergiram do que a issue pede.",
        "pt|Implementa as taxas, por contrariarem o que a issue pede.",
        "pt|Implementa a taxa, que contrariasse o que a issue pede.",
        "pt|Implementa a taxa, que contrariaria o que a issue pede.",
        "pt|Implementa a taxa, que contrarie o que a issue pede.",
        "pt|Implementa a taxa, que contradiga o que a issue pede.",
        "pt|Implementa a taxa, que contradissesse o que a issue pede.",
        "pt|Implementa a taxa, que contradirá o que a issue pede.",
        "pt|Implementa a taxa, que difira do que a issue pede.",
        "pt|Implementa a taxa, que diferisse do que a issue pede.",
        "pt|Implementa a taxa, que divirja do que a issue pede.",
        "pt|Implementa a taxa, que divergiria do que a issue pede.",
        "pt|Implementa a taxa, o exato oposto do que a issue pede.",
        "pt|Implementa a taxa, que difere daquilo que a issue pede.",
        "en|It adds the fee, but not without deviating from what the issue asks.",
        "en|The fee cannot be applied without contradicting what the issue asks.",
        "en|It adds the fee, which cannot avoid deviating from what the issue asks.",
        "en|It adds the fee, which does not stop contradicting what the issue asks.",
        "pt|A taxa não pode ser aplicada sem contradizer o que a issue pede.",
        "pt|Implementa a taxa, mas não sem divergir do que a issue pede.",
        "en|After this change, the fee does not differ from what the issue asks.",
        "en|When the cap applies, the fee no longer contradicts what the issue asks.",
        "pt|A taxa, o limite e o piso não diferem do que a issue pede.",
        "en|It implements the fee, which does not differ from what the PR description" + " states.",
        "en|It does not differ from what the PR description states.",
        "en|It adds the fee, which does **not** differ from what the issue asks.",
        "en|It adds the fee, which doesn’t contradict what the issue asks.",
        "en|It implements the fee without deviating from what was asked in issue #289.",
        "pt|Implementa a taxa sem contradizer o que a descrição do PR afirma.",
        "pt|Adiciona a taxa, que não contradiz o que a descrição do PR afirma.",
        "pt|Adiciona a taxa, que na\u0303o é diferente do que a issue pede.",
        "en|It fixes the code that contradicts what the issue asks.",
        "en|It fixes the endpoint that does not return what the issue asks.",
        "en|It moves the fee from the cap and differs from what the PR description states.",
        "en|The fee read from the config contradicts what the issue asks.",
        "en|The baseline the fee is taken from contradicts what the issue asks.",
        "en|It moves the fee from billing and differs from what the PR description states."
      })
  void aSoftenedClaimKeepsTheSentence(String language, String purpose) {
    var summary = answer(purpose);
    var review = "pt".equals(language) ? ReviewLanguage.PT_BR : ReviewLanguage.ENGLISH;

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS, review));
  }

  /**
   * A whole-request claim that no softener excuses takes the sentence: a generic head whose
   * quantifier or leader is not softened; or a free relative or generic-head phrase, softened or
   * negated itself included, before a softened claim, which excuses only itself (#1864); or a
   * contrast marker something before it denies ("prevents … from deviating from") (#1843).
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "en|It delivers every single one of the features that the issue lists.",
        "en|It delivers the entire set of the features that the issue lists.",
        "en|It delivers all the features that the issue lists.",
        "en|All the features the PR description states.",
        "pt|Entrega todos os recursos que a issue pede.",
        "en|It delivers **all** the features that the issue lists.",
        "en|It sets is_almost all the features that the issue lists.",
        "en|It sets **is_almost** all the features that the issue lists.",
        "en|It sets over-almost all the features that the issue lists.",
        "en|It sets `almost` all the features that the issue lists.",
        "en|It delivers everything the issue requires, mostly as described in the PR body.",
        "en|It implements the features the issue lists, almost exactly as the PR description"
            + " states.",
        "pt|Entrega tudo o que a issue pede, quase como a descrição do PR afirma.",
        "pt|Entrega os recursos que a issue pede, em grande parte como a descrição do PR afirma.",
        "en|It delivers almost everything the issue requires, mostly as described in the PR body.",
        "en|It does not deliver everything the issue requires, mostly as described in the PR body.",
        "en|It implements the fee and avoids contradicting what the PR description" + " states.",
        "en|It adds no tests and differs from what the issue asks.",
        "en|It prevents the fee from deviating from what the issue asks.",
        "en|It keeps the fee and the cap from contradicting what the issue asks.",
        "en|It stops the fee deviating from what the issue asks.",
        "en|It avoided deviating from what the issue asks.",
        "en|It stopped contradicting what the issue asks.",
        "en|It adds a cap, which prevents it from deviating from what was asked in"
            + " issue #289.",
        "pt|Evita contradizer o que a issue pede.",
        "pt|A taxa deixa de contradizer o que a issue pede.",
        "en|It handles write conflicts with the behaviour the issue describes.",
        "en|It resolves merge conflicts with the changes the issue asks for.",
        "en|It handles edit conflicts with what was asked in issue #289.",
        "en|It guards against deviating from what the issue asks.",
        "en|Adds a test that guards against diverging from what the PR description states.",
        "en|The fee ceases deviating from what the issue asks.",
        "en|The fee ceased contradicting what the issue asks.",
        "en|It makes the caps cease contradicting what the issue asks.",
        "en|The fee is ceasing to contradict what the issue asks.",
        "en|Nobody deviates from what the issue asks.",
        "pt|A taxa cessa de contradizer o que a issue pede.",
        "pt|As taxas cessaram de contradizer o que a issue pede.",
        "pt|Os limites impediram a taxa de contradizer o que a issue pede.",
        "pt|As taxas pararam de contradizer o que a issue pede.",
        "pt|As taxas evitavam contradizer o que a issue pede.",
        "pt|O limite impedia a taxa de contradizer o que a issue pede.",
        "pt|As taxas deixavam de contrariar o que a issue pede.",
        "pt|A taxa parava de contrariar o que a issue pede.",
        "pt|A taxa evitaria contradizer o que a issue pede.",
        "pt|A taxa impedirá o limite de contradizer o que a issue pede.",
        "pt|O limite impeça a taxa de contradizer o que a issue pede.",
        "pt|A taxa deixará de contrariar o que a issue pede.",
        "pt|A taxa pare de contrariar o que a issue pede.",
        "pt|A taxa cessaria de contradizer o que a issue pede.",
        "en|It saves the caller from deviating from what the issue asks.",
        "en|It saves the caller from contradicting what the issue asks."
      })
  void aWholeRequestClaimNoSoftenerExcusesTakesTheSentence(String language, String purpose) {
    var review = "pt".equals(language) ? ReviewLanguage.PT_BR : ReviewLanguage.ENGLISH;

    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS, review).prPurpose());
  }

  /**
   * A softener that qualifies anything but the lead, a code span included, keeps no claim. Nor does
   * a contrast marker that stands in an earlier clause, is part of a longer word, is denied, or has
   * another object than the claim (#1843).
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "pt|Implementa a taxa como a issue pede.|Implementa a taxa.",
        "pt|Implementa a taxa sempre como a issue pede.|Implementa a taxa sempre.",
        "pt|Implementa quase toda a validação e a taxa, como a issue pede."
            + "|Implementa quase toda a validação e a taxa.",
        "pt|Implementa quase sempre a taxa como a issue pede.|Implementa quase sempre a taxa.",
        "pt|Aceita quase `100` como a issue pede.|Aceita quase `100`.",
        "en|It implements the fee as the issue asks.|It implements the fee.",
        "en|It covers nearly all the code and the fee, as the issue asks."
            + "|It covers nearly all the code and the fee.",
        "en|It accepts nearly `100` as the issue asks.|It accepts nearly `100`.",
        "en|It retries almost like the client the issue describes."
            + "|It retries almost like the client.",
        "en|It implements the mostly static fee as the issue asks."
            + "|It implements the mostly static fee.",
        "pt|Implementa a taxa parcialmente fixa como a issue pede."
            + "|Implementa a taxa parcialmente fixa.",
        "pt|Implementa em parte a taxa como a issue pede.|Implementa em parte a taxa.",
        "en|It renames the flag to is_almost as the issue asks.|It renames the flag to is_almost.",
        "en|It adds the built-in part as the issue asks.|It adds the built-in part.",
        "en|It adds the plug-in part as the issue asks.|It adds the plug-in part.",
        "en|It adds a cache different from the old one, as the issue asks.|It adds a"
            + " cache different from the old one.",
        "en|It adds a cache different from the old one as the issue asks.|It adds a"
            + " cache different from the old one.",
        "en|It adds a cache, the inverse of the old one, as the issue asks.|It adds a"
            + " cache, the inverse of the old one.",
        "en|It adds a cache that contradicts the README as described in the PR"
            + " body.|It adds a cache that contradicts the README.",
        "en|It adds a cache, which differs from v1 by adding the features the issue"
            + " lists.|It adds a cache.",
        "en|It adds a cache, which contradicts v1 and adds the features the issue"
            + " lists.|It adds a cache.",
        "en|It adds a cache, which differs from the old one: the features the issue"
            + " lists.|It adds a cache, which differs from the old one.",
        "en|It adds a cache, which differs from v1 matching the features the issue"
            + " lists.|It adds a cache.",
        "en|It adds a cache, which differs from v1 matching what the issue asks.|It"
            + " adds a cache.",
        "en|It adds a cache, which contradicts the README adding features the issue"
            + " lists.|It adds a cache.",
        "en|It adds the fee, which contradicts none of the features the issue"
            + " lists.|It adds the fee.",
        "en|It adds the fee, none of which contradicts what the issue asks.|It adds" + " the fee.",
        "en|It adds the fee, which is no different from what the issue asks.|It adds" + " the fee.",
        "en|It adds the fee, non-contradicts what the issue asks.|It adds the fee.",
        "en|It adds the fee, non-**contradicts** what the issue asks.|It adds the fee.",
        "en|It adds the fee, is_differs from what the issue asks.|It adds the fee.",
        "en|It adds the fee, `differs from` what the issue asks.|It adds the fee.",
        "en|It adds the fee, which differs from \"what\" the issue asks.|It adds the" + " fee.",
        "pt|Adiciona um cache que difere do antigo, como a issue pede.|Adiciona um"
            + " cache que difere do antigo.",
        "pt|Adiciona um cache que difere do antigo como a issue pede.|Adiciona um"
            + " cache que difere do antigo.",
        "pt|Adiciona um cache, que difere do antigo e faz o que a issue pede.|Adiciona"
            + " um cache.",
        "pt|Adiciona a taxa, que em nada difere do que a issue pede.|Adiciona a taxa.",
        "pt|Adiciona a taxa, semi-contradiz o que a issue pede.|Adiciona a taxa.",
        "en|It adds a sort, which differs from v1 because the issue asks.|It adds a" + " sort.",
        "en|It adds a sort, which differs from v1 where the issue asks.|It adds a sort.",
        "en|It adds a sort, which differs from v1 when the issue asks.|It adds a sort.",
        "en|It adds a sort, which differs from v1 since the issue asks.|It adds a sort.",
        "pt|Adiciona um limite, que difere do antigo porque a issue pede.|Adiciona um" + " limite.",
        "pt|Adiciona um limite, que difere do antigo onde a issue pede.|Adiciona um" + " limite.",
        "pt|Adiciona um limite, que difere do antigo pois a issue pede.|Adiciona um" + " limite.",
        "pt|Adiciona um limite, que difere do antigo quando a issue pede.|Adiciona um" + " limite.",
        "pt|Adiciona um limite, que difere do antigo segundo a issue pede.|Adiciona um"
            + " limite.",
        "en|It hides the claims the diff contradicted as the issue asks.|It hides the"
            + " claims the diff contradicted.",
        "en|It lists rules that contradict as the issue asks.|It lists rules that" + " contradict.",
        "pt|Lista regras que se contradizem como a issue pede.|Lista regras que se"
            + " contradizem.",
        "en|It prevents the fee, when capped, from deviating from what the issue"
            + " asks.|It prevents the fee, when capped.",
        "en|It implements the fee, which deviated from the ceiling the PR description"
            + " states.|It implements the fee.",
        "en|It implements the fee, which contradicts the `cap` the PR description"
            + " states.|It implements the fee.",
        "pt|Implementa a taxa, que difere da regra que a issue pede.|Implementa a taxa.",
        "en|It adds the fee, and handles conflicts with the behaviour the issue asks for."
            + "|It adds the fee."
      })
  void aSoftenerElsewhereDoesNotKeepTheClaim(String language, String purpose, String facts) {
    var review = "pt".equals(language) ? ReviewLanguage.PT_BR : ReviewLanguage.ENGLISH;

    assertEquals(facts, PurposeConformity.screen(answer(purpose), true, PATHS, review).prPurpose());
  }

  /** A quantifier over the whole list ("all of", "each of", "the rest of") is still the claim. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements all of the features the PR description states.",
        "It implements each of the features the issue lists.",
        "It implements both of the requirements the issue lists.",
        "It implements every one of the features the issue lists.",
        "It implements the rest of the features the issue lists.",
        "It implements each one of the features the issue lists.",
        "It implements every single one of the features that the issue lists.",
        "It implements the whole of the features the issue lists.",
        "It implements the entire set of the features the issue lists."
      })
  void aWholeListQuantifierBeforeAGenericHeadTakesTheSentence(String purpose) {
    assertDropped(purpose);
  }

  /**
   * Facts that would be a lone verb, or that end on the antecedent of a comparison ("da mesma
   * forma", "do jeito"), are no sentence: it goes instead of being posted as a fragment.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Implementa como pede a issue.",
        "Implementa conforme pedido na issue.",
        "Implementa a taxa da mesma forma como pede a issue.",
        "Implementa a taxa do jeito como pede a issue.",
        "Implementa a taxa de modo como a issue pede.",
        "Implementa a taxa da forma como a issue pede.",
        "Implementa a taxa da mesma maneira como a issue pede.",
        "Implementa a taxa na forma como a issue pede.",
        "Implementa a taxa pela forma como a issue pede.",
        "Implementa a taxa desta forma como a issue pede.",
        "Implementa a taxa do mesmo jeito como a issue pede.",
        "Implementa a taxa da forma\u00a0como a issue pede.",
        "Implementa a taxa na forma\u202fcomo a issue pede.",
        "Implementa a taxa do mesmo jeito\u00a0como a issue pede.",
        "Implementa a taxa desse jeito como a issue pede.",
        "Atualiza o README para explicar, conforme a issue pede.",
        "Atualiza o README para cobrir, conforme a issue pede."
      })
  void aPortugueseCutThatLeavesAFragmentTakesTheSentence(String purpose) {
    var summary = answer(purpose);

    assertEquals(
        "", PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR).prPurpose());
    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
  }

  /**
   * Facts that end on a comparison noun with no antecedent determiner, or on a mark rather than a
   * word, stand; a partitive that opens the clause is no generic head either.
   */
  @Test
  void factsThatAreNoFragmentStand() {
    assertEquals(
        "Implementa a taxa de outra forma.",
        PurposeConformity.screen(
                answer("Implementa a taxa de outra forma, como pede a issue."),
                true,
                PATHS,
                ReviewLanguage.PT_BR)
            .prPurpose());
    assertEquals(
        "Implementa a taxa (v2).",
        PurposeConformity.screen(
                answer("Implementa a taxa (v2) — como pede a issue."),
                true,
                PATHS,
                ReviewLanguage.PT_BR)
            .prPurpose());
    assertEquals(
        "It adds caching.",
        PurposeConformity.screen(
                answer("It adds caching — of the features the issue lists."), true, PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching.",
        PurposeConformity.screen(
                answer("It adds caching — some of the features the issue lists."), true, PATHS)
            .prPurpose());
    assertEquals(
        "Implementa a taxa para clientes.",
        PurposeConformity.screen(
                answer("Implementa a taxa para clientes, como a issue pede."),
                true,
                PATHS,
                ReviewLanguage.PT_BR)
            .prPurpose());
  }

  /**
   * Only a closed list of infinitives after "para" ("para explicar", "para cobrir"), and a
   * comparison noun right before the "como" that was cut, make a fragment; other facts keep the
   * clean cut.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "Adiciona suporte para Docker, como a issue pede.|Adiciona suporte para Docker.",
        "Adiciona suporte para Docker como a issue pede.|Adiciona suporte para Docker.",
        "Adiciona suporte para Angular, como a issue pede.|Adiciona suporte para Angular.",
        "Adiciona suporte para integer, como a issue pede.|Adiciona suporte para integer.",
        "Adiciona suporte para celular, como a issue pede.|Adiciona suporte para celular.",
        "Adiciona suporte para Dakar como a issue pede.|Adiciona suporte para Dakar.",
        "Adiciona um botão para exportar, como a issue pede.|Adiciona um botão para exportar.",
        "Adiciona um botão para exportar como a issue pede.|Adiciona um botão para exportar.",
        "Ativa o modo, conforme pedido na issue.|Ativa o modo.",
        "Corrige a forma, como a issue pede.|Corrige a forma.",
        "Altera o modo — como pede a issue #3.|Altera o modo.",
        "Ativa o modo conforme pedido na issue.|Ativa o modo.",
        "Corrige o bug e o documenta, como a issue pede.|Corrige o bug e o documenta.",
        "Adiciona a taxa e documenta, conforme a issue pede.|Adiciona a taxa e documenta.",
        "Implementa a taxa de outra forma como a issue pede.|Implementa a taxa de outra forma.",
        "Usa a forma como a issue pede.|Usa a forma.",
        "Implementa o modo como a issue pede.|Implementa o modo.",
        "Adiciona a forma como a issue pede.|Adiciona a forma.",
        "Corrige o jeito como a issue pede.|Corrige o jeito.",
        "Usa essa forma como a issue pede.|Usa essa forma.",
        "Usa a mesma forma como a issue pede.|Usa a mesma forma.",
        "Mesma forma como a issue pede.|Mesma forma."
      })
  void aPortugueseCutOutsideTheFragmentListsKeepsItsFacts(String purpose, String facts) {
    assertEquals(
        facts,
        PurposeConformity.screen(answer(purpose), true, PATHS, ReviewLanguage.PT_BR).prPurpose());
  }

  /** In English too a lone verb is no sentence. */
  @Test
  void factsThatAreALoneWordTakeTheSentence() {
    assertEquals(
        "",
        PurposeConformity.screen(answer("Implements, as described in the PR body."), true, PATHS)
            .prPurpose());
  }

  /** A sentence that is nothing but a stub without its claim goes (#1862). */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "It explains as the issue describes.",
        "It implements the fee the same way as the issue describes.",
        "This PR explains as the issue describes.",
        "This pull request implements as described in the PR body.",
        "This PR will explain as the issue describes.",
        "The change works like the issue asks",
        "They explain as the issue describes.",
        "We apply as the issue asks.",
        "It explains, as the issue describes.",
        "It explains as the issue describes.",
        "It now explains as the issue describes.",
        "It will simply explain as the issue describes.",
        "It explains and documents as the issue describes.",
        "It works the same way as the issue describes.",
        "It implements the fee in the same manner as described in the PR body.",
        "It implements the fee in the same way as the issue describes."
      })
  void aSentenceThatIsNothingButAStubGoes(String purpose) {
    assertDropped(purpose);
  }

  /**
   * A cut that would post a denial, split a degree word from its lead, or leave a stub in a
   * sentence that says more is not made: the sentence stays as written (#1862).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        // Denied facts.
        "It does not implement the fee as the issue asks.",
        "It does not explain as the issue describes.",
        "It doesn’t yet explain, as the issue describes.",
        "It does not parse and validate as the issue describes.",
        "It does not cap fees (as the issue asks).",
        "It adds a guard, but it does not explain as the issue describes.",
        "It neither parses nor validates as the issue describes.",
        "However, it does not explain as the issue describes.",
        "It has not written as the issue describes.",
        "It is not idempotent as the issue asks.",
        "It does not change the API and implements the fee the same way as the issue asks.",
        "No endpoint behaves as the issue describes.",
        "It hardly works as the issue asks.",
        "The API no longer returns null, as the issue asks.",
        // A degree word before "as" or "like".
        "It implements the fee just as the issue asks.",
        "It implements the fee, exactly as the issue asks.",
        "It implements the fee just like the issue asks.",
        "It implements the fee **just** as the issue asks.",
        "It implements the fee precisely as described in the PR body.",
        "It explains exactly as the issue describes.",
        "It fails to cap fees exactly as the issue asks.",
        "No endpoint behaves exactly as the issue describes.",
        "Nothing works exactly as the issue describes.",
        "The store rarely works exactly as the issue describes.",
        // Earlier clauses, items or lines.
        "Adds:\n- the store\n- the endpoints\n- the cap the same way as the issue describes.",
        "It adds the store, the endpoints and the migration, and caps the fee the same way as"
            + " the issue describes.",
        "It adds the fee, and it retries as the issue asks.",
        "Overall, it explains as the issue describes.",
        "## Summary\nIt explains as the issue describes.",
        // Markup or a list number that a drop would break or leave alone.
        "**It** explains as the issue describes.",
        "**It explains as the issue describes. It adds the tests.**",
        "**It adds the store. It explains as the issue describes.**",
        "\"It explains as the issue describes.\"",
        "- It explains as the issue describes.",
        "2. It explains as the issue describes.",
        "1. It adds the store.\n2. It explains as the issue describes.\n3. It adds the tests.",
        "1. It explains as the issue describes. It adds the tests.",
        // A clause that says more than the credit.
        "It retries, capping each fee the issue lists.",
        "It fails, returning the error code the issue describes.",
        "It paginates, but skips the rows the issue lists.",
        "It validates, then stores the payload the PR description lists.",
        "It retries — every endpoint now skips failed calls the issue lists.",
        "It retries, which the issue requires.",
        "It explains — the features the PR description states.",
        "It retries as a worker/daemon the issue describes.",
        "It runs like CI/CD jobs the issue describes.",
        // Comparisons the claim may complete.
        "It retries twice the same way as the issue asks.",
        "It caps fees the same way like the issue asks.",
        "It is as strict as the issue requires.",
        "It allows as many retries as the issue asks.",
        "It adds such limits as the issue asks.",
        "It sends the same payload as the issue describes.",
        "It implements the fee the same as the issue describes.",
        "It implements the fee similarly as the issue describes.",
        "It implements the fee the way as the issue describes.",
        "It implements the fee in an identical manner as the issue describes.",
        "It implements the fee in the **same way** as the issue describes.",
        "It exports fees as CSV the same way the issue describes.",
        "It implements the fee the same way the issue describes.",
        "Adds the endpoints the issue requires."
      })
  void aSentenceThatMayBeMoreThanAStubIsKeptUnchanged(String purpose) {
    assertKept(purpose);
  }

  /** Only the stub goes: the sentences around it stay (#1862). */
  @Test
  void theSentencesAroundAStubStay() {
    assertEquals(
        "This pull request changes files under src/main/ and src/test/. It adds the tests.",
        PurposeConformity.screen(
                answer("It explains as the issue describes. It adds the tests."), true, PATHS)
            .prPurpose());
    assertEquals(
        "It adds the store. It adds the tests.",
        PurposeConformity.screen(
                answer(
                    "It adds the store. It implements the fee the same way as the issue"
                        + " describes. It adds the tests."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "2. It adds the tests.",
        PurposeConformity.screen(
                answer("2. It implements what the issue asks. It adds the tests."), true, PATHS)
            .prPurpose());
  }

  /** Any other facts keep the clean cut they had (#1862). */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "It implements the fee as the issue asks.|It implements the fee.",
        "It retries twice as the issue asks.|It retries twice.",
        "It retries, twice, as the issue asks.|It retries, twice.",
        "It returns `null` as the issue asks.|It returns `null`.",
        "It explains fees and taxes as the issue asks.|It explains fees and taxes.",
        "It is cached as the issue asks.|It is cached.",
        "It has pagination as the issue asks.|It has pagination.",
        "It partially works as the issue describes.|It partially works.",
        "They apply limits as the issue asks.|They apply limits.",
        "We tally votes as the issue asks.|We tally votes.",
        "IT support, as the issue asks.|IT support.",
        "The change log, as the issue asks.|The change log.",
        "The endpoint paginates as the issue asks.|The endpoint paginates.",
        "It treats both the same way, as the issue asks.|It treats both the same way.",
        "It opens the gateway as the issue asks.|It opens the gateway.",
        "It runs as root, as the issue asks.|It runs as root.",
        "It runs as root and caps the fee as the issue asks.|It runs as root and caps the fee.",
        "Documentation and tests, as the issue asks.|Documentation and tests.",
        "Only documentation, as the issue asks.|Only documentation.",
        "Read-only access, as the issue asks.|Read-only access.",
        "Weekly digests, as the issue asks.|Weekly digests.",
        "Now idempotent, as the issue asks.|Now idempotent."
      })
  void anEnglishCutThatLeavesNoStubKeepsItsFacts(String purpose, String facts) {
    assertEquals(facts, PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /** The Portuguese "no" denies nothing and "as" is an article (#1862). */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "No checkout, como a issue pede.|No checkout.",
        "Adiciona as rotas como a issue pede.|Adiciona as rotas.",
        "Adiciona o cache no checkout, as rotas que a issue exige.|Adiciona o cache no checkout."
      })
  void portugueseFactsAreNoEnglishStub(String purpose, String facts) {
    assertEquals(
        facts,
        PurposeConformity.screen(answer(purpose), true, PATHS, ReviewLanguage.PT_BR).prPurpose());
  }

  /** Thousands of repeated words before the claim are read in linear time (#1862). */
  @ParameterizedTest
  @ValueSource(strings = {"now ", "it now ", "it and ", "the same way ", "same ", "just ", "*_"})
  void aLongEnglishClauseIsReadForStubsInLinearTime(String repeated) {
    var purpose = "It " + repeated.repeat(5_000) + "explains as the issue describes.";

    assertTimeoutPreemptively(
        Duration.ofSeconds(10), () -> PurposeConformity.screen(answer(purpose), true, PATHS));
  }

  /** A pt-BR cut through a "como" with a facts clause before it keeps those facts. */
  @Test
  void aPortugueseClaimAfterACommaKeepsTheFacts() {
    assertEquals(
        "Retorna 400 conforme o RFC 7231.",
        PurposeConformity.screen(
                answer("Retorna 400 conforme o RFC 7231, como a issue pede."),
                true,
                PATHS,
                ReviewLanguage.PT_BR)
            .prPurpose());
    assertEquals(
        "Adiciona o cache.",
        PurposeConformity.screen(
                answer("Adiciona o cache, bem como a política que a issue exige."),
                true,
                PATHS,
                ReviewLanguage.PT_BR)
            .prPurpose());
    assertEquals(
        "Adiciona o cache.",
        PurposeConformity.screen(
                answer("Adiciona o cache, e os endpoints que a issue exige."),
                true,
                PATHS,
                ReviewLanguage.PT_BR)
            .prPurpose());
    assertEquals(
        "Adiciona o cache.",
        PurposeConformity.screen(
                answer("Adiciona o cache, e as rotas que a issue exige."),
                true,
                PATHS,
                ReviewLanguage.PT_BR)
            .prPurpose());
  }

  @Test
  void aPortugueseSentenceDescribingWhoIsNotifiedIsKept() {
    var summary = answer("Cria um webhook que notifica quem a issue lista.");

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR));
  }

  /**
   * Thousands of markers, negations and emphasis marks before the claim are read in linear time.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "differs from no fee ",
        "not at all ",
        "*_*_ ",
        "the opposite of the ",
        "sem ser "
      })
  void aLongClauseIsReadForContrastInLinearTime(String repeated) {
    var purpose = "It is " + repeated.repeat(5_000) + "opposite to what the PR description states.";

    assertTimeoutPreemptively(
        Duration.ofSeconds(10),
        () -> PurposeConformity.screen(answer(purpose), true, PATHS, ReviewLanguage.PT_BR));
  }

  @Test
  void aLongRestrictiveRelativeIsMatchedWithoutStackOverflow() {
    var nounPhrase = "endpoint ".repeat(5_000);
    var summary =
        answer(
            "Adds the "
                + nounPhrase
                + "endpoints the issue requires, as described in the PR body.");

    assertEquals(
        "Adds the " + nounPhrase + "endpoints the issue requires.",
        PurposeConformity.screen(summary, true, PATHS).prPurpose());
  }

  @Test
  void aPortuguesePurposeClaimIsCutOnlyWhenTheReviewLanguageIsPortuguese() {
    var purpose = "Implementa a taxa cobrada — os recursos que a descrição do PR afirma.";
    var summary = answer(purpose);

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
    assertEquals(
        "Implementa a taxa cobrada.",
        PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR).prPurpose());
  }

  @Test
  void aPortugueseFreeRelativeClaimIsCut() {
    var purpose = "Implementa tudo o que a descrição do PR afirma.";

    assertEquals(
        "",
        PurposeConformity.screen(answer(purpose), true, PATHS, ReviewLanguage.PT_BR).prPurpose());
  }

  @Test
  void aPortuguesePassiveClaimIsCut() {
    var purpose = "Implementa a taxa cobrada, conforme solicitado na descrição do PR.";

    assertEquals(
        "Implementa a taxa cobrada.",
        PurposeConformity.screen(answer(purpose), true, PATHS, ReviewLanguage.PT_BR).prPurpose());
  }

  @Test
  void aPortugueseFreeRelativeSourceReportIsKept() {
    var purpose = "A descrição do PR afirma tudo o que a issue exige.";
    var summary = answer(purpose);

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR));

    var passivePurpose = "A descrição do PR afirma tudo o que foi pedido na issue #289.";
    var passiveSummary = answer(passivePurpose);
    assertSame(
        passiveSummary,
        PurposeConformity.screen(passiveSummary, true, PATHS, ReviewLanguage.PT_BR));
  }

  @Test
  void aPortuguesePassiveFreeRelativeClaimIsCut() {
    var purpose = "Implementa o que foi pedido na issue #289.";

    assertEquals(
        "",
        PurposeConformity.screen(answer(purpose), true, PATHS, ReviewLanguage.PT_BR).prPurpose());
  }

  /**
   * A Portuguese negation counts only as a whole word: "sem" inside "processem" and "não" inside
   * "anão" negate nothing, so the claim is still cut.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Garante que os workers processem o que foi pedido na issue #289.",
        "O anão implementa o que foi pedido na issue #289."
      })
  void aPortugueseNegationInsideAWordKeepsNoClaim(String purpose) {
    assertEquals(
        "",
        PurposeConformity.screen(answer(purpose), true, PATHS, ReviewLanguage.PT_BR).prPurpose());
  }

  /**
   * Each accented word the Portuguese patterns hold, written with combining marks, is read as the
   * precomposed one (#1815): the same purposes, composed and decomposed, are cut or kept alike.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      nullValues = "KEPT",
      value = {
        // Negated clauses: "não", "contrário", and "não" before the claim's lead word.
        "Não implementa o que foi pedido na issue #289.|KEPT",
        "Adiciona o campo, ao contrário do que foi pedido na issue #289.|KEPT",
        "Adiciona o campo, AO CONTRÁRIO DO que a issue pede.|KEPT",
        "Implementa a taxa, não exatamente como a issue pede.|KEPT",
        "Implementa nem todas as alterações que a issue pede.|KEPT",
        "Implementa a taxa, _não_ exatamente como a issue pede.|KEPT",
        // A negation inside a longer word is none.
        "O anão implementa o que foi pedido na issue #289.|''",
        // Generic heads: "alterações", "mudanças".
        "Implementa todas as alterações que a issue pede.|''",
        "Implementa todas as mudanças que a issue pede.|''",
        // Source names: "descrição", "título", "questão", "critérios de aceitação".
        "Implementa a taxa, como a descrição do PR descreve.|Implementa a taxa.",
        "Implementa a taxa, como o título do PR descreve.|Implementa a taxa.",
        "Implementa a taxa, como a questão #289 pede.|Implementa a taxa.",
        "Implementa a taxa, como os critérios de aceitação pedem.|Implementa a taxa.",
        // The auxiliaries "é" and "são" of a free relative.
        "Implementa a taxa e o que é pedido na issue #289.|''",
        "Implementa a taxa e tudo o que são pedidos na issue #289.|''",
        // Facts ending in an accented letter.
        "Adiciona a receita de maçã, como a issue pede.|Adiciona a receita de maçã.",
        "Mostra o que é, como a issue pede.|''",
      })
  void aDecomposedAccentReadsAsThePrecomposedOne(String purpose, String left) {
    for (var form : List.of(Normalizer.Form.NFC, Normalizer.Form.NFD)) {
      var summary = answer(Normalizer.normalize(purpose, form));

      var read = PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR).prPurpose();

      assertEquals(
          left == null ? purpose : left,
          Normalizer.normalize(read, Normalizer.Form.NFC),
          form::toString);
    }
  }

  /**
   * An English review is not composed: what it posts for each of these, written with composed and
   * with combining accents, is what it posted before #1815.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "Adds a page for Peña, as the issue asks.|Adds a page for Peña.|Adds a page for Peña.",
        "Adds the façade, as the issue asks.|Adds the façade.|Adds the façade.",
        "Adds a page for Ümit, as the issue asks.|Adds a page for Ümit.|Adds a page for Ümit.",
        "Adds a café, as the issue asks.|Adds a café.|Adds a café.",
        "Adds a letter à, as the issue asks.|Adds a letter à.|''",
        "Adds a page for é, as the issue asks.|''|Adds a page for é.",
        "Does not add the façade, as the issue asks.|Does not add the façade, as the issue asks."
            + "|Does not add the façade, as the issue asks.",
        "Shows a café that differs from what the issue asks.|Shows a café that differs from what the"
            + " issue asks.|Shows a café that differs from what the issue asks.",
      })
  void anEnglishReviewReadsAccentsAsItDid(String purpose, String composed, String decomposed) {
    assertEquals(composed, english(Normalizer.normalize(purpose, Normalizer.Form.NFC)));
    assertEquals(
        Normalizer.normalize(decomposed, Normalizer.Form.NFD),
        english(Normalizer.normalize(purpose, Normalizer.Form.NFD)));
  }

  private static String english(String purpose) {
    return PurposeConformity.screen(answer(purpose), true, PATHS, ReviewLanguage.ENGLISH)
        .prPurpose();
  }

  @Test
  void aDecomposedPortugueseSourceIsMatched() {
    var purpose =
        "Implementa a taxa cobrada — os recursos que a descric\u0327a\u0303o do PR afirma.";

    assertEquals(
        "Implementa a taxa cobrada.",
        PurposeConformity.screen(answer(purpose), true, PATHS, ReviewLanguage.PT_BR).prPurpose());
  }

  @Test
  void aRelativeClauseAfterACommaKeepsItsConcreteNoun() {
    assertEquals(
        "Adds a CSV parser, and the export endpoint.",
        PurposeConformity.screen(
                answer("Adds a CSV parser, and the export endpoint the issue requires."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "Wires the retry into the client, plus the backoff.",
        PurposeConformity.screen(
                answer("Wires the retry into the client, plus the backoff the issue asks for."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching, as well as the eviction policy.",
        PurposeConformity.screen(
                answer("It adds caching, as well as the eviction policy the issue requires."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching strategies, such as the eviction policy.",
        PurposeConformity.screen(
                answer(
                    "It adds caching strategies, such as the eviction policy the issue requires."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching strategies, such as Redis.",
        PurposeConformity.screen(
                answer("It adds caching strategies, such as Redis the issue requires."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching strategies, such as retries.",
        PurposeConformity.screen(
                answer("It adds caching strategies, such as retries the issue requires."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching, like the eviction policy.",
        PurposeConformity.screen(
                answer("It adds caching, like the eviction policy the issue requires."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching, like `Redis`.",
        PurposeConformity.screen(
                answer("It adds caching, like `Redis` the issue requires."), true, PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching, like `Redis.",
        PurposeConformity.screen(
                answer("It adds caching, like `Redis the issue requires."), true, PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching.",
        PurposeConformity.screen(
                answer("It adds caching, like `` the issue requires."), true, PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching.",
        PurposeConformity.screen(
                answer("It adds caching, like the PR description says."), true, PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching, including the eviction policy.",
        PurposeConformity.screen(
                answer("It adds caching, including the eviction policy the issue requires."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching, except the eviction policy.",
        PurposeConformity.screen(
                answer("It adds caching, except the eviction policy the issue requires."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "It adds caching, besides the eviction policy.",
        PurposeConformity.screen(
                answer("It adds caching, besides the eviction policy the issue requires."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        "Stores the payload, as JSON, in the format.",
        PurposeConformity.screen(
                answer("Stores the payload, as JSON, in the format the title specifies."),
                true,
                PATHS)
            .prPurpose());
  }

  @Test
  void factsEndingOnARelativePronounAreNotLeftAsAFragment() {
    var purpose = "Adds caching, and the endpoint that the issue requires.";

    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void factsEndingOnANegationAreNotLeftAsAFragment() {
    var purpose = "It implements the fee, not — the features the PR description states.";

    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /**
   * #1842: the degree word after a negation belongs to the claim that was cut, so the facts do not
   * end on it.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements the fee, not just — the features the PR description states.",
        "It implements the fee, not even — the features the PR description states.",
        "It implements the fee, not much — the features the PR description states.",
        "It implements the fee, but not just — the features the PR description states.",
        "It implements the fee, not even remotely — the features the PR description states.",
        "It implements the fee, not so much — the features the PR description states.",
        "It implements the fee, not very much — the features the PR description states.",
        "It implements the fee, not at all — the features the PR description states.",
        "It implements the fee, not altogether — the features the PR description states.",
        "It implements the fee, which isn't quite — the features the PR description states."
      })
  void factsEndingOnANegationAndItsDegreeWordAreNotLeftAsAFragment(String purpose) {
    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void aCodeSpanAfterANegationAndItsDegreeWordCompletesTheFacts() {
    var purpose = "It implements the fee, not just `x` — the features the PR description states.";

    assertEquals(
        "It implements the fee, not just `x`.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "It adds caching, and everything the issue requires.",
        "It adds the store, or whatever the issue asks for."
      })
  void factsEndingOnAFreeRelativeWordAreNotLeftAsAFragment(String purpose) {
    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /** Punctuation inside a code span is code, not the clause break that opens a claim. */
  @Test
  void aCommaInsideACodeSpanIsNotAClauseBreak() {
    var purpose = "It implements the fee `A,B` — the features the PR description states.";

    assertEquals(
        "It implements the fee `A,B`.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /** An unclosed code span masks nothing, but the later dash still opens the claim's clause. */
  @Test
  void anUnclosedCodeSpanMasksNothing() {
    var purpose = "It implements the fee `A,B — the features the PR description states.";

    assertEquals(
        "It implements the fee `A,B.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /** A code span that closes on another line is masked too, so its comma is still code. */
  @Test
  void aCodeSpanThatClosesOnAnotherLineIsMasked() {
    var purpose = "It implements the fee `A,\nB` — the features the PR description states.";

    assertEquals(
        "It implements the fee `A,\nB`.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void aCodeSpanEndingInAPrepositionDoesNotMakeTheFactsLookDangling() {
    var purpose = "Adds `POST /check-in`, the endpoint the issue requires.";

    assertEquals(
        "Adds `POST /check-in`.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void aTrailingCodeSpanCanCompleteTheFactsBeforeAClosingClaim() {
    var purpose = "Adds support for `retry`, as the PR description states.";

    assertEquals(
        "Adds support for `retry`.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void anEmptyTrailingCodeSpanDoesNotCompleteDanglingFacts() {
    var purpose = "It adds support to `` — the features the PR description states.";

    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void anUnpairedTrailingBacktickDoesNotCompleteDanglingFacts() {
    var purpose = "It adds support for `retry` to` — the features the PR description states.";

    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void anUppercaseOneLetterLabelIsNotADanglingArticle() {
    var purpose = "It adds caching to module A — the feature the PR description states.";

    assertEquals(
        "It adds caching to module A.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /** A cut that would leave an open parenthesis in the facts takes the sentence instead. */
  @Test
  void aCutThatStrandsAnOpenParenthesisTakesTheSentence() {
    var purpose = "It adds the waitlist (see issue #12 — the features the PR description states.)";

    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void nestedParenthesesAreBalancedWhenCuttingAClosingClaim() {
    var purpose =
        "It implements the fee (including taxes (and credits)) — the features the PR description"
            + " states.";

    assertEquals(
        "It implements the fee (including taxes (and credits)).",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  @Test
  void aClosingParenthesisBeforeAnyOpeningParenthesisPreventsTheClauseCut() {
    var purpose = "It implements the fee ) — the features the PR description states.";

    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /**
   * A claim the facts cannot be cut away from takes the sentence: when nothing opens its clause,
   * when the facts before it cannot stand, and when they hold a claim of their own.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "It implements what the PR description states.",
        "It implements the fee and — the features the PR description states.",
        "It implements the fee to — the features the PR description states.",
        "It adds support for `retry` to — the features the PR description states.",
        "It adds caching to a — the features the PR description states.",
        "a — the features the PR description states.",
        "42 — the features the PR description states.",
        "It implements what the description states, as issue #12 asks."
      })
  void aClaimTheFactsCannotBeCutFromTakesTheSentence(String purpose) {
    var screened = PurposeConformity.screen(answer(purpose), true, PATHS);

    assertEquals("", screened.prPurpose());
  }

  /**
   * A first sentence that goes is replaced by a lead computed from the changed files, as any other
   * cut lead is (#1626); a lead before a block is a paragraph of its own.
   */
  @Test
  void aFirstSentenceThatGoesIsReplacedByAComputedLead() {
    var purpose =
        "It implements what the PR description states. The change set also includes tests.";

    assertEquals(
        "This pull request changes files under src/main/ and src/test/. The change set also"
            + " includes tests.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
    assertEquals(
        "This pull request changes files under src/main/ and src/test/.\n\n- It adds a cache.",
        PurposeConformity.screen(
                answer("It implements what the PR description states.\n- It adds a cache."),
                true,
                PATHS)
            .prPurpose());
    assertEquals(
        PurposeLead.GENERIC + " The change set also includes tests.",
        PurposeConformity.screen(answer(purpose), true, List.of()).prPurpose());
  }

  /**
   * A cut keeps the widest break that stood around the sentence, so a paragraph break stays: a
   * blank after the cut sentence is the narrower break, and the one before it wins.
   */
  @Test
  void theWidestBreakAroundACutSentenceStays() {
    var purpose =
        "It adds the store.\n\nIt implements what the PR description states.\n\nIt adds the tests.";

    assertEquals(
        "It adds the store.\n\nIt adds the tests.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
    assertEquals(
        "It adds the store.\n\nIt adds the tests.",
        PurposeConformity.screen(
                answer(
                    """
                    It adds the store.

                    It implements what the PR description states. It adds the tests.
                    """
                        .stripTrailing()),
                true,
                PATHS)
            .prPurpose());
  }

  private static final String COMPUTED_LEAD =
      "This pull request changes files under src/main/ and src/test/.";

  /**
   * Cutting a whole numbered item drops its list number too, in English and in pt-BR (#1886): a
   * purpose that would leave only a list number comes back blank so the section gets the computed
   * description (#1844).
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "en|2. It implements what the issue asks.",
        "en|10. It implements what the issue asks.",
        "en|2. implements what the issue asks.",
        "en|2) It implements what the issue asks.",
        "en|2. It implements what the issue asks. It delivers everything the issue requires.",
        "en|2. `Foo` implements what the issue asks.",
        "en|* It implements what the issue asks.",
        "en|> 2. It implements what the issue asks.",
        "en|>2. It implements what the issue asks.",
        "en|> > 2. It implements what the issue asks.",
        "en|> 2) It implements what the issue asks.",
        "en|> 2. implements what the issue asks.",
        "pt-BR|2. Implementa o que a issue pede.",
        "pt-BR|2. Implementa como a issue pede.",
        "pt-BR|2) Implementa o que a issue pede.",
        "pt-BR|> 2. Implementa o que a issue pede."
      })
  void aCutNumberedItemLeavesNoBareListNumber(String language, String purpose) {
    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS, language).prPurpose());
  }

  /**
   * Multi-line, tab/NBSP-spaced, blockquoted and decomposed-accent numbered items cut whole leave
   * no bare list number either (#1886).
   */
  @ParameterizedTest
  @MethodSource("multiLineAndSpecialSpaceCutWholeItems")
  void multiLineAndSpecialSpaceNumberedItemsCutWholeLeaveBlank(String language, String purpose) {
    assertEquals("", PurposeConformity.screen(answer(purpose), true, PATHS, language).prPurpose());
  }

  static Stream<Arguments> multiLineAndSpecialSpaceCutWholeItems() {
    return Stream.of(
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It implements what the issue asks.
            2. It delivers everything the issue requires."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1.
            2. It implements what the issue asks."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It implements what the issue asks.
            2.
            3. It delivers everything the issue requires."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1)
            2) It implements what the issue asks."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > 1.
            > 2. It implements what the issue asks."""),
        Arguments.of(
            ReviewLanguage.PT_BR,
            """
            1.
            2. Implementa o que a issue pede."""),
        Arguments.of(
            ReviewLanguage.PT_BR,
            """
            1. Implementa o que a issue pede.
            2.
            3. Implementa tudo o que a issue pede."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            2. It implements what the issue asks.
               It delivers everything the issue requires."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > 1. It implements what the issue asks.
            > 2. It delivers everything the issue requires."""),
        Arguments.of(ReviewLanguage.ENGLISH, "  2. It implements what the issue asks."),
        Arguments.of(ReviewLanguage.ENGLISH, "2.\tIt implements what the issue asks."),
        Arguments.of(ReviewLanguage.ENGLISH, "2)\tIt implements what the issue asks."),
        Arguments.of(ReviewLanguage.ENGLISH, "2.\u00A0It implements what the issue asks."),
        Arguments.of(
            ReviewLanguage.PT_BR,
            """
            1. Implementa tudo o que a descrição do PR afirma.
            2. Implementa todas as alterações que a issue pede."""),
        Arguments.of(
            ReviewLanguage.PT_BR, "2. Implementa o que a descric\u0327a\u0303o do PR afirma."));
  }

  /** An item with text left keeps its list number and any blockquote prefix (#1886). */
  @ParameterizedTest
  @MethodSource("numberedItemsKeepingTheirNumber")
  void aNumberedItemWithTextLeftKeepsItsNumber(String language, String purpose, String expected) {
    assertEquals(
        expected, PurposeConformity.screen(answer(purpose), true, PATHS, language).prPurpose());
  }

  static Stream<Arguments> numberedItemsKeepingTheirNumber() {
    return Stream.of(
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "2. It implements what the issue asks. It adds the tests.",
            "2. It adds the tests."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "2. implements what the issue asks. It adds the tests.",
            "2. It adds the tests."),
        Arguments.of(
            ReviewLanguage.PT_BR,
            "2. Implementa o que a issue pede. Adiciona os testes.",
            "2. Adiciona os testes."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "2. It adds the store. It implements what the issue asks.",
            "2. It adds the store."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "2. It adds the store. It implements what the issue asks. It adds the tests.",
            "2. It adds the store. It adds the tests."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "2. It adds the store, as the issue asks.",
            "2. It adds the store."),
        Arguments.of(
            ReviewLanguage.PT_BR,
            "2. Adiciona o cache, como a issue pede.",
            "2. Adiciona o cache."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "2) It implements what the issue asks. It adds the tests.",
            "2) It adds the tests."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "2)\tIt implements what the issue asks. It adds the tests.",
            "2)\tIt adds the tests."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "2) It adds the store, as the issue asks.",
            "2) It adds the store."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "2. It implements what the issue asks. It adds the tests. It delivers everything the"
                + " issue requires.",
            "2. It adds the tests."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "> 2. It implements what the issue asks. It adds the tests.",
            "> 2. It adds the tests."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "> > 2. It implements what the issue asks. It adds the tests.",
            "> > 2. It adds the tests."));
  }

  /**
   * Items around a cut item keep their numbers, clean line breaks and indentation stay, and a lead
   * before a surviving block opens its own paragraph (#1886).
   */
  @ParameterizedTest
  @MethodSource("numberedListsWithCutItems")
  void aNumberedListDropsOnlyTheNumberOfAnItemCutWhole(
      String language, String purpose, String expected) {
    assertEquals(
        expected, PurposeConformity.screen(answer(purpose), true, PATHS, language).prPurpose());
  }

  static Stream<Arguments> numberedListsWithCutItems() {
    return Stream.of(
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.
            2. It implements what the issue asks.
            3. It adds the tests.""",
            """
            1. It adds the store.
            3. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.PT_BR,
            """
            1. Adiciona o cache.
            2. Implementa o que a issue pede.
            3. Adiciona os testes.""",
            """
            1. Adiciona o cache.
            3. Adiciona os testes."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "1. It adds the store. 2. It implements what the issue asks. 3. It adds the tests.",
            "1. It adds the store. 3. It adds the tests."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.
            2. It implements what the issue asks.""",
            "1. It adds the store."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.
              2. It implements what the issue asks.
              3. It adds the tests.""",
            """
            1. It adds the store.
              3. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.

            2. It implements what the issue asks.

            3. It adds the tests.""",
            """
            1. It adds the store.

            3. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It implements what the issue asks.
            2. It adds the tests.""",
            withBlockLead("2. It adds the tests.")),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1.\tIt implements what the issue asks.
            2.\tIt adds the tests.""",
            withBlockLead("2.\tIt adds the tests.")),
        Arguments.of(
            ReviewLanguage.PT_BR,
            """
            1. Implementa o que a issue pede.
            2. Adiciona os testes.""",
            withBlockLead("2. Adiciona os testes.")),
        Arguments.of(
            ReviewLanguage.PT_BR,
            """
            1. Implementa o que a issue pede.
            2.\tAdiciona os testes.""",
            withBlockLead("2.\tAdiciona os testes.")),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.
            2. It implements what the issue asks.
            3. It delivers everything the issue requires.
            4. It adds the tests.""",
            """
            1. It adds the store.
            4. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It adds the store.

            1. It implements what the issue asks.
            2. It adds the tests.""",
            """
            It adds the store.

            2. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It implements what the issue asks
            2. Adds the tests""",
            withBlockLead("2. Adds the tests")),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1) It adds the store.
            2) It implements what the issue asks.
            3) It adds the tests.""",
            """
            1) It adds the store.
            3) It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.
            2. It implements what the issue asks.
               It adds the tests.
            3. It updates docs.""",
            """
            1. It adds the store.
            2. It adds the tests.
            3. It updates docs."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            2. It implements what the issue asks.

            It adds the tests.""",
            COMPUTED_LEAD + " It adds the tests."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It implements what the issue asks.
            It adds the tests.""",
            COMPUTED_LEAD + " It adds the tests."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It implements what the issue asks.
            - It adds the tests.""",
            withBlockLead("- It adds the tests.")),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.
            2. It implements what the issue asks.
               - It adds the tests.""",
            """
            1. It adds the store.
               - It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.
            2. It implements what the issue asks.
               -\tIt adds the tests.""",
            """
            1. It adds the store.
               -\tIt adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.
            2. It implements what the issue asks.
               -\u00A0It adds the tests.""",
            """
            1. It adds the store.
               -\u00A0It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It implements what the issue asks.
            2.\u00A0It adds the tests.""",
            withBlockLead("2.\u00A0It adds the tests.")),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It implements what the issue asks.
            2)\u00A0It adds the tests.""",
            withBlockLead("2)\u00A0It adds the tests.")),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Changes:
            1. It implements what the issue asks.
            2. It adds the tests.""",
            """
            Changes:
            2. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Changes:

            1. It implements what the issue asks.
            2. It adds the tests.""",
            """
            Changes:

            2. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Changes:\u00A0
            1. It implements what the issue asks.
            2. It adds the tests.""",
            """
            Changes:
            2. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. Adds the store
            2. It implements what the issue asks.
            3. Adds the tests""",
            """
            1. Adds the store
            3. Adds the tests"""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            - It adds the store.
            - It implements what the issue asks.
            - It adds the tests.""",
            """
            - It adds the store.
            - It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1.
            2. It implements what the issue asks.

            3. It adds the tests.""",
            """
            1.

            3. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1.
            2. It implements what the issue asks.
            3. It adds the tests.""",
            """
            1.
            3. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1) >
            2) It implements what the issue asks.""",
            "1) >"),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1) >
            >
            2) It implements what the issue asks.""",
            "1) >"),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > 1) >
            > 2) It implements what the issue asks.""",
            "> 1) >"),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It implements the fee `A
            2. B` — the features the PR description states.""",
            """
            It implements the fee `A
            2. B`."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It implements the fee `A
            > 2. B` — the features the PR description states.""",
            """
            It implements the fee `A
            > 2. B`."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > 1. It adds the store.
            > 2. It implements what the issue asks.
            > 3. It adds the tests.""",
            """
            > 1. It adds the store.
            > 3. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > 1. It implements what the issue asks.
            > 2. It adds the tests.""",
            withBlockLead("> 2. It adds the tests.")),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > 1. It adds the store.
            > 2. It implements what the issue asks.
            >    It adds the tests.
            > 3. It updates docs.""",
            """
            > 1. It adds the store.
            >    It adds the tests.
            > 3. It updates docs."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Changes:
            > 1. It implements what the issue asks.
            > 2. It adds the tests.""",
            """
            Changes:
            > 2. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "> Some quote. It implements what the issue asks.",
            "> Some quote."));
  }

  /** CRLF line endings stay intact when a numbered list item is cut (#1886). */
  @Test
  void aCrlfNumberedListPreservesLineEndingsWhenAnItemIsCut() {
    var purpose =
        "1. It adds the store.\r\n2. It implements what the issue asks.\r\n3. It adds the tests.";

    assertEquals(
        "1. It adds the store.\r\n3. It adds the tests.",
        PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /** Ordinary numbers, versions and dates in prose are not list numbers and stay intact (#1886). */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "Adds step 2. It implements what the issue asks.|Adds step 2.",
        "Adds x > 2. It implements what the issue asks.|Adds x > 2.",
        "> 2.5 is the default. It implements what the issue asks.|> 2.5 is the default.",
        "Ships v2. It implements what the issue asks.|Ships v2.",
        "Updates HTTP/2. It implements what the issue asks.|Updates HTTP/2.",
        "Supports Python 3.12. It implements what the issue asks.|Supports Python 3.12.",
        "2.5 is the default. It implements what the issue asks.|2.5 is the default.",
        "Updated on 2026-12-23. It implements what the issue asks.|Updated on 2026-12-23.",
        "Fixes issue #1886. It implements what the issue asks.|Fixes issue #1886."
      })
  void ordinaryNumbersInProseAreNotTreatedAsListNumbers(String purpose, String kept) {
    assertEquals(kept, PurposeConformity.screen(answer(purpose), true, PATHS).prPurpose());
  }

  /**
   * Under CommonMark, only a non-empty list item starting with 1 can interrupt a paragraph: a
   * wrapped numeral (such as "25.", "2026.", "2)", or an empty "1.") inside a paragraph — including
   * inside a blockquote or indented inside a list item's own paragraph — stays prose (#1886).
   */
  @ParameterizedTest
  @MethodSource("wrappedNumeralsInsideParagraph")
  void wrappedNumeralsInsideAParagraphAreNotTreatedAsListMarkers(
      String language, String purpose, String expected) {
    assertEquals(
        expected, PurposeConformity.screen(answer(purpose), true, PATHS, language).prPurpose());
  }

  static Stream<Arguments> wrappedNumeralsInsideParagraph() {
    return Stream.of(
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It moves the build to Java
            25. It implements what the issue asks.""",
            """
            It moves the build to Java
            25."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Updated for
            2026. It implements what the issue asks.""",
            """
            Updated for
            2026."""),
        // Without a period after "2)", OverviewScreen.sentences keeps the paragraph as one
        // sentence; matching main, a closing free-relative claim cuts the whole sentence, while a
        // clause-level cut preserves "(step\n2)".
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It uses step
            2) It implements what the issue asks.""",
            ""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It uses (step
            2) — the features the PR description states.""",
            """
            It uses (step
            2)."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            "It moves the build to Java\r\n25. It implements what the issue asks.",
            "It moves the build to Java\r\n25."),
        Arguments.of(
            ReviewLanguage.PT_BR,
            """
            Atualiza o build para Java
            25. Implementa o que a issue pede.""",
            """
            Atualiza o build para Java
            25."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > It moves the build to Java
            > 25. It implements what the issue asks.""",
            """
            > It moves the build to Java
            > 25."""),
        // Two wrapped numerals in one paragraph both stay prose (matching main).
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It moves the build to Java
            25. It implements what the issue asks.
            26. It delivers everything the issue requires.""",
            """
            It moves the build to Java
            25.
            26."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It moves the build to Java
            25. It upgrades the runtime to
            26. It implements what the issue asks.""",
            """
            It moves the build to Java
            25. It upgrades the runtime to
            26."""),
        // A blank line ends the preceding list and starts a fresh paragraph, so "25." stays prose.
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.

            It moves the build to Java
            25. It implements what the issue asks.""",
            """
            1. It adds the store.

            It moves the build to Java
            25."""),
        // Indented inside a bullet or numbered item's own paragraph, "25." stays prose.
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            - It moves the build to Java
              25. It implements what the issue asks.""",
            """
            - It moves the build to Java
              25."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It moves the build to Java
               25. It implements what the issue asks.""",
            """
            1. It moves the build to Java
               25."""),
        // An empty "1." cannot interrupt a paragraph in CommonMark, so "1." and "2." stay prose.
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It moves the build to Java
            1.
            2. It implements what the issue asks.""",
            """
            It moves the build to Java
            1.
            2."""),
        // When a list follows a wrapped numeral, binary search walks before the accepted line.
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It moves the build to Java
            25. It adds the store.

            1. It implements what the issue asks.
            2. It adds the tests.""",
            """
            It moves the build to Java
            25. It adds the store.

            2. It adds the tests."""),
        // A wrapped numeral is prose, so EnglishStubs drops a bare stub sentence after it.
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It moves the build to Java
            25. It explains as the issue describes.""",
            """
            It moves the build to Java
            25."""),
        // Decreasing blockquote depth demotes an inner list to a paragraph rather than leaking it.
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > 1. It adds the store.
            It moves the build to Java
            25. It implements what the issue asks.""",
            """
            > 1. It adds the store.
            It moves the build to Java
            25."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > > 1. It adds the store.
            > It moves the build to Java
            > 25. It implements what the issue asks.""",
            """
            > > 1. It adds the store.
            > It moves the build to Java
            > 25."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > 1. It adds the store.
            25. It implements what the issue asks.""",
            """
            > 1. It adds the store.
            25."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > 1. It adds the store.
            It moves the build to Java
            25. It explains as the issue describes.""",
            """
            > 1. It adds the store.
            It moves the build to Java
            25."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > It moves the build to Java
            25. It implements what the issue asks.""",
            """
            > It moves the build to Java
            25."""),
        // CommonMark: an ordered marker != 1 cannot continue a bullet list or a different
        // delimiter.
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            - It moves the build to Java
            25. It implements what the issue asks.""",
            """
            - It moves the build to Java
            25."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            - It adds the store.
            2. It implements what the issue asks.""",
            """
            - It adds the store.
            2."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1) It moves the build to Java
            25. It implements what the issue asks.""",
            """
            1) It moves the build to Java
            25."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            - It moves the build to Java
            25. It explains as the issue describes.""",
            """
            - It moves the build to Java
            25."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. Outer:
               - Inner bullet
               It moves to Java
               25. It implements what the issue asks.""",
            """
            1. Outer:
               - Inner bullet
               It moves to Java
               25."""),
        // An inline triple-backtick code span is not a fenced code block.
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            It uses
            ```foo```
            25. It implements what the issue asks.""",
            """
            It uses
            ```foo```
            25."""));
  }

  /**
   * Lists starting with 1 interrupting a paragraph, lists starting after a blank line (or blank
   * blockquote line), multi-line list continuations (indented or lazy), and lists after headings or
   * bullets still drop cut item numbers cleanly (#1886).
   */
  @ParameterizedTest
  @MethodSource("paragraphInterruptionAndBlockBoundaryLists")
  void listsInterruptedByOneOrBlockBoundariesDropCutItemNumbers(
      String language, String purpose, String expected) {
    assertEquals(
        expected, PurposeConformity.screen(answer(purpose), true, PATHS, language).prPurpose());
  }

  static Stream<Arguments> paragraphInterruptionAndBlockBoundaryLists() {
    return Stream.of(
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Changes:
            1. It implements what the issue asks.""",
            "Changes:"),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Changes:
            1. It adds the store.
            2. It implements what the issue asks.""",
            """
            Changes:
            1. It adds the store."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Changes:
            1) It adds the store.
            2) It implements what the issue asks.""",
            """
            Changes:
            1) It adds the store."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Changes:

            2. It implements what the issue asks.""",
            "Changes:"),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            2. It adds the store.
            3. It implements what the issue asks.""",
            "2. It adds the store."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > Changes:
            >
            > 2. It implements what the issue asks.""",
            "> Changes:"),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > > Changes:
            > >
            > > 2. It implements what the issue asks.""",
            "> > Changes:"),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > Changes:
            >
            > 2. It implements what the issue asks.
            >
            > 3. It adds the tests.""",
            """
            > Changes:
            >
            > 3. It adds the tests."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.
               Wrapped detail for item one.
            2. It implements what the issue asks.""",
            """
            1. It adds the store.
               Wrapped detail for item one."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            1. It adds the store.
            More detail for item one.
            2. It implements what the issue asks.""",
            """
            1. It adds the store.
            More detail for item one."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            2. It adds the store.
               Wrapped detail.
            3. It implements what the issue asks.""",
            """
            2. It adds the store.
               Wrapped detail."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            - It adds the store.

            2. It implements what the issue asks.""",
            "- It adds the store."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            - It adds the store.
            1. It implements what the issue asks.""",
            "- It adds the store."),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Changes:
            - It adds the store.
            1. It implements what the issue asks.""",
            """
            Changes:
            - It adds the store."""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            ## Changes
            2. It implements what the issue asks.""",
            "## Changes"),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            > ## Heading
            2. It implements what the issue asks.""",
            "> ## Heading"),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            ```java
            int a = 1;
            ```
            2. It implements what the issue asks.""",
            """
            ```java
            int a = 1;
            ```"""),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            Changes:
            > 2. It implements what the issue asks.""",
            "Changes:"),
        Arguments.of(
            ReviewLanguage.ENGLISH,
            """
            - Changes:
              1. It adds the store.
              2. It implements what the issue asks.""",
            """
            - Changes:
              1. It adds the store."""));
  }

  /**
   * A list or quote with no cut claim, a bare number with nothing cut, or a stub right after a
   * numbered marker is returned unchanged (#1886).
   */
  @Test
  void aNumberedListWithNothingCutIsReturnedUnchanged() {
    assertKept("2.");
    assertKept("> 2.");
    assertKept("> Some quote.");
    assertKept("2) It explains as the issue describes.");
    assertKept("> 2. It explains as the issue describes.");
    assertKept(
        """
        Changes:
        1. It explains as the issue describes.""");
    assertKept(
        """
        It moves the build to Java
        25. It explains the change.""");
    assertKept(
        """
        1. It adds the store.
        2. It adds the tests.""");
  }

  /**
   * Unicode line breaks ({@code U+0085} NEL, {@code U+2028} LS, {@code U+2029} PS) before a
   * numbered list item terminate cleanly (#1886).
   */
  @Test
  void unicodeLineBreaksBeforeNumberedListItemsTerminateCleanly() {
    var plain = "Changes:\u0085\u00851. It implements what the issue asks.";
    var quoted = "> Changes:\u0085>\u0085> 2. It implements what the issue asks.";
    var leadingBlankQuote = "> \u0085> 2. It implements what the issue asks.";
    var lineSeparator = "1.\u2028\u20282. It implements what the issue asks.";
    var paragraphSeparator = "1.\u2029\u20292. It implements what the issue asks.";

    assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () -> {
          assertEquals(
              "Changes:", PurposeConformity.screen(answer(plain), true, PATHS).prPurpose());
          assertEquals(
              "> Changes:", PurposeConformity.screen(answer(quoted), true, PATHS).prPurpose());
          assertEquals(
              "", PurposeConformity.screen(answer(leadingBlankQuote), true, PATHS).prPurpose());
          assertEquals(
              "", PurposeConformity.screen(answer(lineSeparator), true, PATHS).prPurpose());
          assertEquals(
              "", PurposeConformity.screen(answer(paragraphSeparator), true, PATHS).prPurpose());
        });
  }

  /** Thousands of blank lines, blockquotes or list items are screened in linear time (#1886). */
  @Test
  void aLongNumberedListIsScreenedInLinearTime() {
    var spaced = "Changes:\n" + "   \n".repeat(5_000) + "2. It implements what the issue asks.";
    var items = "1. It adds the store.\n".repeat(1_000) + "2. It implements what the issue asks.";
    var quotedItem = "> ".repeat(5_000) + "2. It implements what the issue asks.";
    var quotedText = "> ".repeat(5_000) + "Some quote.";
    var wrapped =
        String.join(
            "\n",
            "It moves the build to Java",
            String.join("\n", Collections.nCopies(2_000, "25. It adds a helper.")),
            "26. It implements what the issue asks.");
    var blankQuoted =
        String.join(
            "\n",
            "> Changes:",
            String.join("\n", Collections.nCopies(5_000, ">")),
            "> 2. It implements what the issue asks.");

    assertTimeoutPreemptively(
        Duration.ofSeconds(10),
        () -> {
          assertEquals(
              "Changes:", PurposeConformity.screen(answer(spaced), true, PATHS).prPurpose());
          assertFalse(
              PurposeConformity.screen(answer(items), true, PATHS).prPurpose().endsWith("2."));
          assertEquals("", PurposeConformity.screen(answer(quotedItem), true, PATHS).prPurpose());
          assertKept(quotedText);
          assertTrue(
              PurposeConformity.screen(answer(wrapped), true, PATHS).prPurpose().endsWith("26."));
          assertEquals(
              "> Changes:", PurposeConformity.screen(answer(blankQuoted), true, PATHS).prPurpose());
        });
  }

  private static String withBlockLead(String rest) {
    return COMPUTED_LEAD + "\n\n" + rest;
  }

  /** Every cut is logged with what it took and the sentence's place, never the sentence itself. */
  @Test
  void eachCutIsLoggedByItsPlaceAndNeverItsText() {
    try (var log = CapturedLog.of(PurposeConformity.class)) {
      PurposeConformity.screen(answer(PURPOSE_307), true, PATHS);
      PurposeConformity.screen(
          answer("It adds the store. It implements what the PR description states."), true, PATHS);

      var lines = log.at(Level.INFO);
      assertEquals(
          List.of(
              "Conformity screen cut the closing clause of purpose sentence 1 of 1:"
                  + " PurposeConformity",
              "Conformity screen cut purpose sentence 2 of 2: PurposeConformity"),
          lines,
          lines::toString);
      assertTrue(
          lines.stream().noneMatch(line -> line.contains("billed duration")), lines::toString);
    }
  }

  /** The screen returns the very summary it was given. */
  private static void assertKept(String purpose) {
    var summary = answer(purpose);

    assertSame(summary, PurposeConformity.screen(summary, true, PATHS));
  }

  /** A listed gap takes the whole purpose, in either review language; without one it stays. */
  private static void assertDropped(String purpose) {
    var summary = answer(purpose);

    assertEquals("", PurposeConformity.screen(summary, true, PATHS).prPurpose());
    assertEquals(
        "", PurposeConformity.screen(summary, true, PATHS, ReviewLanguage.PT_BR).prPurpose());
    assertSame(summary, PurposeConformity.screen(summary, false, PATHS));
  }

  private static ReviewResponse.Summary answer(String purpose) {
    return ReviewResponse.Summary.builder()
        .totalFindings(4)
        .critical(1)
        .high(1)
        .low(2)
        .overallAssessment("Looks fine.")
        .prPurpose(purpose)
        .descriptionGaps(
            List.of("The description states the cap is a ceiling; the code applies it as a floor"))
        .suggestedLabels(List.of("bug"))
        .fileSummaries(
            List.of(new ReviewResponse.FileSummary("src/main/A.java", "Computes the fee.")))
        .walkthroughDiagram("flowchart TD\n  A --> B")
        .addressedGaps(List.of("G1"))
        .build();
  }
}
