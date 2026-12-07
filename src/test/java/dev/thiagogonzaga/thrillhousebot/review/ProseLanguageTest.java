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
}
