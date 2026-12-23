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

import static dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage.ENGLISH;
import static dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage.PT_BR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** #1323: the overview's prose states no count of findings and no size of the change. */
class CountStatementsTest {

  @Test
  void theSentenceFromPr1315IsCutAndTheRestKept() {
    assertEquals(
        "Adds a retry to the uploader. It also logs each attempt.",
        CountStatements.withoutCounts(
            "Adds a retry to the uploader. One medium finding remains. It also logs each"
                + " attempt.",
            ENGLISH,
            PurposeCuts.Sink.NONE));
  }

  @Test
  void textWithNoCountIsReturnedAsItIs() {
    var text = "Adds a retry to the uploader.  It logs each attempt.";

    assertSame(text, CountStatements.withoutCounts(text, ENGLISH, PurposeCuts.Sink.NONE));
  }

  @Test
  void nullAndBlankTextAreLeftAlone() {
    assertNull(CountStatements.withoutCounts(null, ENGLISH, PurposeCuts.Sink.NONE));
    assertEquals(" ", CountStatements.withoutCounts(" ", ENGLISH, PurposeCuts.Sink.NONE));
  }

  @Test
  void aPurposeOfCountsAloneIsCutToNothing() {
    assertEquals(
        "",
        CountStatements.withoutCounts("17 findings remain open.", ENGLISH, PurposeCuts.Sink.NONE));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "One medium finding remains.",
        "17 findings were raised.",
        "Two high-severity findings are still open.",
        "The review leaves 3 findings open.",
        "Two of the findings concern the parser.",
        "It leaves one finding",
        "One finding is still open.",
        "It is a feature-sized change (+555 lines across 6 directories).",
        "+555 lines in total.",
        "The change is +40/−20.",
        "A 555-line change to the parser.",
        "It touches 6 files.",
        "It spans about 600 lines.",
        "It adds two new files.",
        "Refactors the parser (12 files).",
        "Roughly 1,204 lines changed in the parser.",
        "Splits twenty-three files across the modules.",
        "It touches twenty-three files.",
        "It touches 6 files today.",
        "The parser shrinks by \u221220.",
        "The parser shrinks by -20.",
        "It is +40/-20 overall.",
        "Adds 4 config files.",
        "Touches 2 schema directories.",
        "Adds 3 new migration files.",
        "It leaves 3 findings",
        "Seventeen open high-severity findings remain in the parser.",
        "It adds two new high-density files.",
        "It holds 40 changed lines.",
        "One finding remaining.",
        "It leaves one finding unaddressed.",
        "Adds thirty two new migration files.",
        "It adds +12 to the parser.",
        "It ends at +40/-20.",
        "One medium finding holds: ExpiryTracker declares MAX_UNITS but register() never enforces"
            + " it.",
        "One medium finding stands: ExpiryTracker declares MAX_UNITS.",
        "One medium finding: ExpiryTracker declares MAX_UNITS but register() never enforces it.",
        "One finding held.",
        "One high finding still stood after the fix.",
        "One finding survives the rewrite.",
        "One finding persists.",
        "One finding applies to the parser.",
        "It leaves one finding; the parser is unchanged.",
        "One medium finding — the cap is never enforced.",
        "One medium finding - the cap is never enforced.",
        "One medium finding -- the cap is never enforced.",
        "One medium finding--the cap is never enforced.",
        "One medium finding – the cap is never enforced.",
        "One medium finding—the cap is never enforced."
      })
  void aCountOrSizeIsStated(String sentence) {
    assertTrue(CountStatements.statesCount(sentence), sentence);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Merges the passes into one finding stage.",
        "One finding stage reads the diff.",
        "Adds one finding filter to the pipeline.",
        "Adds one finding-level filter to the pipeline.",
        "Adds one finding–level filter to the pipeline.",
        "Caps the walkthrough table at 50 files.",
        "Moves the build to Java 17.",
        "Retries two times before giving up.",
        "Keeps the configuration in 6 files.",
        "Bumps C++17 support.",
        "Adds version 2",
        "Adds 2 new",
        "Reads the findings and posts them.",
        "Fixes issue #1315 where the parser failed.",
        "One of the many open and stale findings.",
        "Sets the offset to x+5.",
        "Fixes #1315 where findings were miscounted.",
        "Since v0.9.2 findings carry a stable id.",
        "Screens the P1 findings first.",
        "Replaces the old pass with a new one, findings included.",
        "Moves the v2 files across to the new module.",
        "Ships schema 6, files across the tree keep it.",
        "6 files are new.",
        "Adds a one-line guard to the parser.",
        "Keeps a single-file layout.",
        "Sets the offset to x-5.",
        "Accepts Java 17-21.",
        "Adds 2 checks for missing files.",
        "Merges the two findings columns into one query.",
        "Splits 3 findings tables by severity.",
        "Introduces the two findings screens used by the pipeline.",
        "Merges the three findings passes into one.",
        "Sets the offset to -5.",
        "Allows a retry limit of -1 to disable it.",
        "Accepts negative offsets of -1.",
        "+5 is the default offset.",
        "Shifts the offsets +4 -2 apart."
      })
  void noCountOrSizeIsStated(String sentence) {
    assertFalse(CountStatements.statesCount(sentence), sentence);
  }

  /** With {@code review.language: pt-BR} the overview is written in Portuguese (#1653). */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Um achado médio permanece.",
        "17 achados foram levantados.",
        "Dois achados de alta severidade continuam abertos.",
        "A revisão deixa 3 achados em aberto.",
        "Um achado de alta severidade continua aberto.",
        "Uma constatação permanece pendente.",
        "Uma constatac\u0327a\u0303o permanece pendente.",
        "Adiciona novas tentativas em +555 linhas em 6 arquivos.",
        "+555 linhas no total.",
        "+1.204 linhas no total.",
        "Altera 6 arquivos.",
        "Abrange cerca de 600 linhas.",
        "Adiciona dois novos arquivos.",
        "Refatora o parser (12 arquivos).",
        "Cerca de 1.204 linhas alteradas no parser.",
        "São 6 arquivos modificados.",
        "Toca vinte e três arquivos.",
        "Toca vinte e três novos arquivos.",
        "Exclui 3 diretórios.",
        "Exclui 3 direto\u0301rios."
      })
  void aCountOrSizeIsStatedInPortuguese(String sentence) {
    assertTrue(statesCountInPortuguese(sentence), sentence);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Adiciona um arquivo de configuração.",
        "Adiciona uma linha de log ao parser.",
        "Corrige um achado sobre o parser.",
        "Limita a tabela do resumo a 50 arquivos.",
        "Migra o build para o Java 17.",
        "As duas colunas de achados passam a ser ordenadas.",
        "Define o deslocamento como -5.",
        "Lê até 3 linhas do cabeçalho.",
        "Mantém a configuração em 6 arquivos.",
        "1.204",
        "Publica a versão 1.204 do cliente.",
        "Publica a versa\u0303o 1.204 do cliente.",
        "Lê os achados e os publica.",
        "Mantém um achado: o parser permanece.",
        "Mantém dois, achados à parte.",
        "E 3 novos arquivos ficam no cache.",
        "Guarda logs e 3 novos arquivos de cache.",
        "Um erro achado no parser foi corrigido.",
        "Corrigimos um achado aberto na revisão anterior.",
        "Havia uma constatação pendente que foi resolvida.",
        "Lets the job remove 3 files per run."
      })
  void noCountOrSizeIsStatedInPortuguese(String sentence) {
    assertFalse(statesCountInPortuguese(sentence), sentence);
  }

  /** Whether a pt-BR review's count screen cuts {@code sentence}. */
  private static boolean statesCountInPortuguese(String sentence) {
    return !sentence.equals(CountStatements.withoutCounts(sentence, PT_BR, PurposeCuts.Sink.NONE));
  }

  @Test
  void theComputedSentenceOnAFailingCheckIsNeverCut() {
    var text =
        "Adds a cache. "
            + CiFailureCitations.SENTENCE_OPENING
            + "'test' (2 findings explain it across 3 files).";

    assertSame(text, CountStatements.withoutCounts(text, ENGLISH, PurposeCuts.Sink.NONE));
  }

  @Test
  void aSummaryHasItsPurposeAndAssessmentScreened() {
    var gaps = List.of("The description says X.");
    var files = List.of(new ReviewResponse.FileSummary("a.java", "adds the cache"));
    var summary =
        ReviewResponse.Summary.builder()
            .totalFindings(4)
            .high(1)
            .medium(3)
            .overallAssessment("Looks solid. 4 findings need attention.")
            .prPurpose("Adds a cache layer. It touches 6 files.")
            .descriptionGaps(gaps)
            .suggestedLabels(List.of("enhancement"))
            .fileSummaries(files)
            .walkthroughDiagram("flowchart TD")
            .addressedGaps(List.of("G1: done"))
            .build();

    var screened = CountStatements.screen(summary, PurposeCuts.logged(), ENGLISH);

    assertEquals("Looks solid.", screened.overallAssessment());
    assertEquals("Adds a cache layer.", screened.prPurpose());
    assertEquals(4, screened.totalFindings());
    assertEquals(1, screened.high());
    assertEquals(3, screened.medium());
    assertEquals(gaps, screened.descriptionGaps());
    assertEquals(List.of("enhancement"), screened.suggestedLabels());
    assertEquals(files, screened.fileSummaries());
    assertEquals("flowchart TD", screened.walkthroughDiagram());
    assertEquals(List.of("G1: done"), screened.addressedGaps());
  }

  @Test
  void aSummaryWithNoCountIsReturnedAsItIs() {
    var summary =
        ReviewResponse.Summary.builder()
            .overallAssessment("Looks solid.")
            .prPurpose("Adds a cache.")
            .build();

    assertSame(summary, CountStatements.screen(summary, PurposeCuts.logged(), ENGLISH));
    assertNull(CountStatements.screen(null, PurposeCuts.logged(), ENGLISH));
  }

  @Test
  void anAssessmentAloneWithACountIsScreened() {
    var summary =
        ReviewResponse.Summary.builder()
            .overallAssessment("Two findings remain.")
            .prPurpose("Adds a cache.")
            .build();

    var screened = CountStatements.screen(summary, PurposeCuts.logged(), ENGLISH);

    assertEquals("", screened.overallAssessment());
    assertEquals("Adds a cache.", screened.prPurpose());
  }

  /**
   * #1667: a period inside a code span ends no sentence, so the cut takes the sentence the span is
   * in whole and never leaves half a span to pair with a later one.
   */
  @Test
  void aPeriodInsideACodeSpanEndsNoSentence() {
    var purpose = "Adds `retry(3 files changed. Then` backoff to `Client`. It retries reads.";

    var kept = CountStatements.withoutCounts(purpose, ENGLISH, PurposeCuts.Sink.NONE);

    assertEquals("It retries reads.", kept);
    assertEquals("It retries reads.", MarkdownSafe.proseLine(kept));
    assertEquals(
        "Adds `retry(a. Then` backoff to `Client`.",
        CountStatements.withoutCounts(
            "Adds `retry(a. Then` backoff to `Client`. Shows 3 findings.",
            ENGLISH,
            PurposeCuts.Sink.NONE));
  }
}
