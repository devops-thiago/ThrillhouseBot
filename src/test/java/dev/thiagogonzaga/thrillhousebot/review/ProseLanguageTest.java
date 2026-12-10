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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Telling a review's prose languages apart by their function words (#1653). */
class ProseLanguageTest {

  @Test
  void aTextWithoutEnoughMarkersOfEitherLanguageIsUnknown() {
    assertEquals(ProseLanguage.UNKNOWN, ProseLanguage.of(""));
    assertEquals(ProseLanguage.UNKNOWN, ProseLanguage.of("limitar a 8 anúncios por vendedor"));
    // As many of each: neither wins.
    assertEquals(ProseLanguage.UNKNOWN, ProseLanguage.of("the and que não"));
  }

  @Test
  void aMarkOnItsOwnAndEveryLetterCategoryStayOutOfTheMarkerLists() {
    // A mark before any letter, a titlecase letter, a modifier letter, an other letter, an
    // enclosing mark and a spacing mark. None of them is a marker.
    assertEquals(
        ProseLanguage.UNKNOWN, ProseLanguage.of("\u0301A a \u01C5 \u02B0 \u05D0 e\u20DD \u0903"));
  }

  @Test
  void aDecomposedAccentReadsAsThePrecomposedMarker() {
    assertEquals(ProseLanguage.PORTUGUESE, ProseLanguage.of("Não é permitido."));
    assertEquals(ProseLanguage.PORTUGUESE, ProseLanguage.of("Na\u0303o e\u0301 permitido."));
    assertEquals(ProseLanguage.UNKNOWN, ProseLanguage.of("Reported by Jose\u0301."));
  }

  @Test
  void onlyTwoKnownDifferentLanguagesDiffer() {
    assertTrue(ProseLanguage.PORTUGUESE.differsFrom(ProseLanguage.ENGLISH));
    assertFalse(ProseLanguage.PORTUGUESE.differsFrom(ProseLanguage.PORTUGUESE));
    assertFalse(ProseLanguage.UNKNOWN.differsFrom(ProseLanguage.ENGLISH));
    assertFalse(ProseLanguage.ENGLISH.differsFrom(ProseLanguage.UNKNOWN));
  }

  @Test
  void anUnknownLanguageFallsBack() {
    assertEquals(ProseLanguage.ENGLISH, ProseLanguage.UNKNOWN.or(ProseLanguage.ENGLISH));
    assertEquals(ProseLanguage.PORTUGUESE, ProseLanguage.PORTUGUESE.or(ProseLanguage.ENGLISH));
  }

  @Test
  void theSectionsFixedEnglishLinesAreNotTheIssuesProse() {
    var section =
        TicketContextResolver.LINKED_HEADER
            + "#113\n\n"
            + "### Issue #113: Limite\n"
            + "Linked by: closing keyword in the PR body\n"
            + TicketContextResolver.NO_CRITERIA
            + "\n"
            + "Issue body:\n"
            + "Cada vendedor pode publicar no máximo 8 anúncios.\n"
            + TicketContextResolver.TRUNCATION_NOTE
            + "\n";

    assertEquals(
        "\n### Issue #113: Limite\nCada vendedor pode publicar no máximo 8 anúncios.\n\n",
        ProseLanguage.issueProse(section));
    assertEquals(ProseLanguage.PORTUGUESE, ProseLanguage.of(ProseLanguage.issueProse(section)));
  }

  /** #1679: the parts of snake_case identifiers are not English words. */
  @Test
  void aPortugueseIssueMentioningIdentifiersReadsAsPortuguese() {
    var issue =
        "- [ ] O campo is_active deve ser falso quando a assinatura não tem fatura; to_json"
            + " retorna has_invoice e not_found.";

    assertEquals(ProseLanguage.PORTUGUESE, ProseLanguage.of(issue));
  }

  @Test
  void englishProseMentioningIdentifiersStillReadsAsEnglish() {
    assertEquals(
        ProseLanguage.ENGLISH,
        ProseLanguage.of(
            "The is_active flag must be false when to_json omits has_invoice and não_é."));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "is_a to_b not_c the_d",
        "não_x x_é que_y",
        "is1 to2 3not 4the",
        "obj.is to.json e.g. i.e. x.the não.json",
        "de-duplicate e-mail to-do the-end pode-se",
        "O(n) e(x) the(y) is(z) não(w) é(v)",
        "OS AND NOT THE IS DOS DE NÃO ESTÁ",
        "e\u0301.não e\u0301-que"
      })
  void identifierPartsCallsAndCapitalRunsAreNotWords(String text) {
    assertEquals(ProseLanguage.UNKNOWN, ProseLanguage.of(text));
  }

  @ParameterizedTest
  @ValueSource(strings = {"catch (e) when o is null", "Add um retry to the job"})
  void englishCodeTalkWithAPortugueseLookingWordReadsAsEnglish(String text) {
    assertEquals(ProseLanguage.ENGLISH, ProseLanguage.of(text));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "-não é",
        ".não é",
        "x -não é",
        "``x`` não é",
        "`x` não é",
        "~~ não é",
        "~x não é",
        "não é `x`",
        "Um `solto não é código",
        "É cobrado e não é devolvido.",
        "não é. The"
      })
  void aStrayMarkOrAShortRunOfFenceCharactersLeavesTheWordsBesideIt(String text) {
    assertEquals(ProseLanguage.PORTUGUESE, ProseLanguage.of(text));
  }

  @Test
  void codeSpansAndFencedBlocksAreNotProse() {
    assertEquals(
        ProseLanguage.PORTUGUESE,
        ProseLanguage.of(
            "O campo `the value is not set in the map` não deve ser falso, ``and is the`` sempre."));
    assertEquals(
        ProseLanguage.PORTUGUESE,
        ProseLanguage.of(
            """
            O campo não deve ser falso quando não há fatura.
            ```java
            if (the && is && not && this && with) return;
            ~~~
            the of and is
            ```
               ~~~
            the of and is when must
            ~~~
            """));
    // A block opened by four marks is not closed by three, and one nothing closes runs to the end.
    assertEquals(
        ProseLanguage.PORTUGUESE, ProseLanguage.of("Não é.\n````\nthe of\n```\nthat this when\n"));
    // Three backticks with another backtick after them on the line open a code span, not a block.
    assertEquals(ProseLanguage.PORTUGUESE, ProseLanguage.of("``` the is not ``` não é"));
    // Four blanks make an indented line, not a fence.
    assertEquals(ProseLanguage.ENGLISH, ProseLanguage.of("não\n    ```\nthe value is not set"));
  }

  @Test
  void anIssueIsJudgedInTheLanguageItsMarkersLeanTo() {
    // Too short for of, read in the language it leans to: one English marker.
    assertEquals(
        ProseLanguage.UNKNOWN, ProseLanguage.of("Retry failed charges up to three times."));
    assertEquals(
        ProseLanguage.ENGLISH,
        ProseLanguage.ofIssue(issue("Retry failed charges up to three times.")));
    // One Portuguese marker and no English one.
    assertEquals(
        ProseLanguage.PORTUGUESE,
        ProseLanguage.ofIssue(issue("Leituras com valor negativo em litros são rejeitadas.")));
    assertEquals(
        ProseLanguage.PORTUGUESE,
        ProseLanguage.ofIssue(issue("Cada vendedor pode publicar no máximo 8 anúncios.")));
    assertEquals(
        ProseLanguage.ENGLISH,
        ProseLanguage.ofIssue(issue("Each seller can publish at most 8 listings.")));
    // No marker, or as many of each, leans nowhere: a citation in either language is judged.
    assertEquals(ProseLanguage.UNKNOWN, ProseLanguage.ofIssue(issue("Rejeitar valores negativos")));
    assertEquals(ProseLanguage.UNKNOWN, ProseLanguage.ofIssue(issue("the que")));
    assertEquals(ProseLanguage.UNKNOWN, ProseLanguage.ofIssue(""));
  }

  /** A linked-issue section around {@code body}, whose fixed lines hold English markers. */
  private static String issue(String body) {
    return TicketContextResolver.LINKED_HEADER
        + "#300\n\n### Issue #300: Retentativas\nLinked by: a closing keyword in the PR body\n"
        + TicketContextResolver.CRITERIA_HEADING
        + "\n- [ ] "
        + body
        + "\n";
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "is_a ",
        "`",
        "`` x ` ",
        "``` x\n",
        "~~~\nthe\n",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "não é ",
        "\u0303",
        "e.",
        "x(",
        "AB",
        "\n"
      })
  void anAdversarialTextIsReadOnce(String unit) {
    var text = new CountedText(unit.repeat(200_000 / unit.length()));

    ProseLanguage.of(text);

    assertEquals(text.length(), text.reads[0]);
  }

  /** Every read is counted; subsequences share the same counter. No wall-clock assertion. */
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
