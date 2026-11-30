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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A criterion line's evidence longer than {@link LinkedIssueCriteria#MAX_EVIDENCE_CHARS} is cut
 * between two words, never inside one. On ThrillhouseBot-test#302 the posted line ended "for this
 * com…", and on #304 "the default MaxQueue…".
 */
class LinkedIssueEvidenceCutTest {

  private static final String CRITERION =
      "A rider may hold at most 2 unexpired codes at once; further requests are refused";

  private static final String ISSUE_282 =
      DescriptionSectionFixture.issue(
          282,
          "Bike-share dock unlock code dispenser",
          CRITERION,
          "Locks a dock for 10 minutes after 3 consecutive failed code entries");

  /**
   * The #302 verdict note. The posted line (summary 6315288516) was cut after "com"; the word is
   * completed here, since the note itself was not kept.
   */
  private static final String NOTE_302 =
      "c/src/dock.c:63 gates the limit with `count_active(d, rider, now) >"
          + " d->cfg->max_codes_per_rider`, so the third code is issued; the CI job 'test' names"
          + " FAIL rider_limit_rejects_third_code for this commit.";

  /** What follows the criterion and the dash in the line {@code note} gets. */
  private static String evidence(String note) {
    var line =
        LinkedIssueCriteria.unmet(
                ISSUE_282,
                List.of(),
                List.of(),
                null,
                Map.of(),
                List.of(new ReviewResponse.CriterionVerdict(CRITERION, "unmet", note)))
            .lines()
            .getFirst();
    var lead = "Linked issue #282: " + CRITERION + " — ";
    assertTrue(line.startsWith(lead), line);
    var rest = line.substring(lead.length());
    return rest.substring(rest.indexOf(": ") + 2);
  }

  /** {@code shown} without its ellipsis and without a backtick added to close a code span. */
  private static String kept(String shown) {
    assertTrue(shown.endsWith("…"), shown);
    return shown.substring(0, shown.length() - 1);
  }

  @Test
  void theLineOf302EndsOnAWholeWord() {
    var shown = evidence(NOTE_302);

    assertFalse(shown.endsWith("com…"), shown);
    assertEquals(
        "c/src/dock.c:63 gates the limit with `count_active(d, rider, now) >"
            + " d->cfg->max_codes_per_rider`, so the third code is issued; the CI job 'test'"
            + " names FAIL rider_limit_rejects_third_code for this…",
        shown);
  }

  @Test
  void aCutFallsBetweenTwoWordsWhereverTheLimitLands() {
    // Words of every length from 1 to 12, so the limit lands at each offset inside a word.
    var note = new StringBuilder();
    for (var i = 0; note.length() < 2 * LinkedIssueCriteria.MAX_EVIDENCE_CHARS; i++) {
      note.append("abcdefghijkl", 0, 1 + i % 12).append(i % 5 == 0 ? ", " : " ");
    }
    for (var drop = 0; drop < 40; drop++) {
      var text = note.substring(drop).strip();
      var shown = evidence(text);
      var kept = kept(shown);

      assertTrue(shown.length() <= LinkedIssueCriteria.MAX_EVIDENCE_CHARS, shown);
      assertTrue(text.startsWith(kept), shown);
      assertFalse(Character.isLetterOrDigit(text.charAt(kept.length())), shown);
      assertTrue(Character.isLetter(kept.charAt(kept.length() - 1)), shown);
      // Most of the room is used: a cut gives up one word at most.
      assertTrue(kept.length() >= LinkedIssueCriteria.MAX_EVIDENCE_CHARS - 16, shown);
    }
  }

  @Test
  void aNoteThatFitsIsShownWholeAndOneCharacterMoreIsCut() {
    var words = "word ".repeat(LinkedIssueCriteria.MAX_EVIDENCE_CHARS / 5 - 1);
    var fits = words + "abcde";
    assertEquals(LinkedIssueCriteria.MAX_EVIDENCE_CHARS, fits.length());
    assertEquals(fits, evidence(fits));

    assertEquals(words.strip() + "…", evidence(fits + "y"));
  }

  @Test
  void aCutInsideACodeSpanClosesTheSpan() {
    var lead = "The limit is checked late. ".repeat(6);
    var shown = evidence(lead + "It runs `count_active(d, rider, now) > d->cfg->max` and stops.");

    assertTrue(shown.endsWith("`…"), shown);
    assertEquals(0, shown.chars().filter(c -> c == '`').count() % 2, shown);
    assertTrue(shown.contains("`count_active(d,"), shown);
  }

  @Test
  void aCutBeforeTheFirstWordOfASpanKeepsNothingOfTheSpan() {
    var lead = "word ".repeat((LinkedIssueCriteria.MAX_EVIDENCE_CHARS - 10) / 5);

    // The limit lands inside the span's first word.
    var inFirstWord = evidence(lead + "`count_active_for_rider(d)` is called once.");
    assertFalse(inFirstWord.contains("`"), inFirstWord);
    assertTrue(inFirstWord.endsWith("word…"), inFirstWord);

    // The limit lands after a backtick that stands alone: no empty span is left behind.
    var afterBacktick = evidence(lead + "abc ` count_active_for_rider(d) is called once.");
    assertFalse(afterBacktick.contains("`"), afterBacktick);
    assertTrue(afterBacktick.endsWith("word abc…"), afterBacktick);
  }

  @Test
  void aSpanClosedBeforeTheCutIsLeftAsItIs() {
    var shown = evidence("`count_active(d)` is called. " + "The limit is checked late. ".repeat(8));

    assertTrue(shown.startsWith("`count_active(d)` is called."), shown);
    assertEquals(2, shown.chars().filter(c -> c == '`').count(), shown);
  }

  @Test
  void oneWordLongerThanTheLimitIsCutInsideItButNeverInsideACharacter() {
    // Each of these is one character written as two chars; with or without a letter before
    // them, the limit lands inside one.
    for (var lead : List.of("", "x")) {
      var shown = evidence(lead + "\uD83D\uDE00".repeat(LinkedIssueCriteria.MAX_EVIDENCE_CHARS));
      var kept = kept(shown);

      assertFalse(Character.isHighSurrogate(kept.charAt(kept.length() - 1)), shown);
      assertTrue(shown.length() <= LinkedIssueCriteria.MAX_EVIDENCE_CHARS, shown);
      assertTrue(kept.length() >= LinkedIssueCriteria.MAX_EVIDENCE_CHARS - 4, shown);
    }
  }

  @Test
  void aLongWordAfterNothingButPunctuationIsCutInsideItToo() {
    // Ending at the only blank would keep the dash alone, and then nothing.
    var shown = evidence("- " + "x".repeat(2 * LinkedIssueCriteria.MAX_EVIDENCE_CHARS));

    assertTrue(shown.startsWith("- xxx"), shown);
    assertTrue(shown.endsWith("x…"), shown);
    assertTrue(shown.length() >= LinkedIssueCriteria.MAX_EVIDENCE_CHARS - 2, shown);
  }

  @Test
  void punctuationLeftAtTheCutIsDropped() {
    var lead = "word ".repeat((LinkedIssueCriteria.MAX_EVIDENCE_CHARS - 10) / 5);
    var shown = evidence(lead + "ends; (then a_very_long_identifier_follows_here) and more.");

    assertTrue(shown.endsWith("ends…"), shown);
  }
}
