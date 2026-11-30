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
import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * A criterion line's evidence longer than {@link LinkedIssueCriteria#MAX_EVIDENCE_CHARS} is cut
 * between two words when that keeps most of it, and inside a long word otherwise; never inside a
 * character, an entity or an escape, and never leaving a code span open. On ThrillhouseBot-test
 * #302 the posted line ended "for this com…", and on #304 "the default MaxQueue…".
 */
class LinkedIssueEvidenceCutTest {

  private static final int LIMIT = LinkedIssueCriteria.MAX_EVIDENCE_CHARS;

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

  private static final Pattern ENTITY_CUT = Pattern.compile("&#?[0-9A-Za-z]{0,10}…$");

  /** What follows the criterion and the dash in the line {@code note} gets. */
  private static String evidence(String note) {
    var line =
        LinkedIssueCriteria.unmet(
                ISSUE_282,
                List.of(),
                List.of(),
                null,
                Map.of(),
                List.of(new ReviewResponse.CriterionVerdict(CRITERION, "unmet", note)),
                LinkedIssueRecords.standing(
                    LinkedIssueRecords.ofRound(
                        List.of(new ReviewResponse.CriterionVerdict(CRITERION, "unmet", note)),
                        ISSUE_282),
                    List.of(),
                    ISSUE_282))
            .lines()
            .getFirst();
    var lead = "Linked issue #282: " + CRITERION + " — ";
    assertTrue(line.startsWith(lead), line);
    var rest = line.substring(lead.length());
    return rest.substring(rest.indexOf(": ") + 2);
  }

  /** Whether the bullet renders {@code shown} with every backtick in a closed span or escaped. */
  private static boolean spansClosed(String shown) {
    // The renderer writes a backtick run nothing closes, and an escaped backtick, as entities.
    var rendered = MarkdownSafe.proseLine(shown);
    var escaped = shown.split("\\\\`", -1).length - 1;
    return rendered.split("&#96;", -1).length - 1 == escaped;
  }

  @Test
  void theLineOf302EndsOnAWholeWord() {
    assertEquals(
        "c/src/dock.c:63 gates the limit with `count_active(d, rider, now) >"
            + " d->cfg->max_codes_per_rider`, so the third code is issued; the CI job 'test'"
            + " names FAIL rider_limit_rejects_third_code for this…",
        evidence(NOTE_302));
  }

  @Test
  void aNoteThatFitsIsShownWholeAndOneCharacterMoreIsCut() {
    var words = "word ".repeat(LIMIT / 5 - 1);
    var fits = words + "abcde";
    assertEquals(LIMIT, fits.length());
    assertEquals(fits, evidence(fits));

    assertEquals(words.strip() + "…", evidence(fits + "y"));
  }

  @Test
  void aLongWordAfterAShortLeadIsCutInsideItNotDropped() {
    var plain = evidence("See " + "x".repeat(300));
    assertEquals(LIMIT, plain.length(), plain);
    assertTrue(plain.startsWith("See xxx") && plain.endsWith("x…"), plain);

    var span = evidence("the handler in `" + "x".repeat(250) + "` never checks");
    assertTrue(span.startsWith("the handler in `xxx") && span.endsWith("x`…"), span);
    assertTrue(span.length() <= LIMIT && span.length() >= LIMIT - 2, span);

    var dashes = evidence("- - - " + "x".repeat(300));
    assertTrue(dashes.startsWith("- - - xxx") && dashes.endsWith("x…"), dashes);
  }

  @Test
  void punctuationLeftAtAWordCutIsDropped() {
    var lead = "word ".repeat((LIMIT - 10) / 5);

    assertTrue(evidence(lead + "ends; (then some more words follow here").endsWith("ends…"));
  }

  @Test
  void aCutInsideACodeSpanClosesItWithTheRunThatOpenedIt() {
    var lead = "The limit is checked late. ".repeat(6);

    var one = evidence(lead + "It runs `count_active(d, rider, now) > d->cfg->max` and stops.");
    assertTrue(one.endsWith("`…") && one.contains("`count_active(d,"), one);
    assertTrue(spansClosed(one), one);

    var two = evidence(lead + "It runs ``count ` active(d, rider, now) > d->cfg->max`` and stops.");
    assertTrue(two.endsWith("``…") && two.contains("``count ` active(d,"), two);
    assertTrue(spansClosed(two), two);

    // Content that ends in a backtick is set off from the closing run by a blank.
    var tick = evidence(lead + "It runs ``the tick char ` ` ` ` ` ` ` ` ` ` ` ` ` ` `` and stops.");
    assertTrue(tick.endsWith("` ``…"), tick);
    assertTrue(spansClosed(tick), tick);
  }

  @Test
  void aCutAtTheOpeningOfASpanKeepsNothingOfIt() {
    var lead = "word ".repeat((LIMIT - 10) / 5) + "abcdef ";

    var shown = evidence(lead + "```x``` " + "y".repeat(100));

    assertFalse(shown.contains("`"), shown);
    assertTrue(shown.endsWith("abcdef…"), shown);
  }

  @Test
  void anEscapedBacktickAndALoneOneOpenNoSpan() {
    var lead = "The limit is checked late. ".repeat(6);

    var escaped = evidence(lead + "It prints \\` and then `count_active(d, rider, now) > max`.");
    assertTrue(spansClosed(escaped), escaped);
    assertTrue(escaped.contains("It prints \\` and then"), escaped);

    var lone = evidence("The ` character is never escaped. " + lead + lead);
    assertTrue(lone.startsWith("The \\` character"), lone);
    assertTrue(spansClosed(lone), lone);
  }

  @Test
  void aLongWordIsNeverCutInsideACharacterAnEntityOrAnEscape() {
    for (var lead : List.of("", "x", "xy")) {
      // One character written as two chars.
      var emoji = evidence(lead + "😀".repeat(LIMIT));
      assertFalse(Character.isHighSurrogate(emoji.charAt(emoji.length() - 2)), emoji);
      // A letter with a combining mark after it.
      var marks = evidence(lead + "é".repeat(LIMIT));
      assertEquals('́', marks.charAt(marks.length() - 2), marks);
      // A person and a skin tone joined to another sign.
      var joined = evidence(lead + "🧑🏽‍💻".repeat(LIMIT));
      assertEquals(0xDCBB, joined.charAt(joined.length() - 2), joined);
      var entity = evidence(lead + "&amp;".repeat(LIMIT));
      assertTrue(entity.endsWith("&amp;…"), entity);
      var numeric = evidence(lead + "&#8203;".repeat(LIMIT));
      assertTrue(numeric.endsWith("&#8203;…"), numeric);
      var slashes = evidence(lead + "\\*".repeat(LIMIT));
      assertTrue(slashes.endsWith("\\*…"), slashes);
      for (var shown : List.of(emoji, marks, joined, entity, numeric, slashes)) {
        assertTrue(shown.length() <= LIMIT && shown.length() >= LIMIT - 12, shown);
      }
    }
  }

  @Test
  void marksOfEveryKindStayWithTheirLetter() {
    // A circle around a letter, a mark that takes room of its own, and a sign with a skin tone.
    for (var mark : List.of("\u20DD", "\u0903", "\uD83C\uDFFD")) {
      for (var lead : List.of("", "x")) {
        var shown = evidence(lead + ("a" + mark).repeat(LIMIT));
        assertTrue(shown.endsWith(mark + "…"), shown);
      }
    }
  }

  @Test
  void whatOnlyLooksLikeAnEntityOrAnEscapeIsCutLikeAnyWord() {
    // An ampersand with no semicolon after it, near and far, and one that the text ends in.
    var open = evidence("x".repeat(LIMIT - 5) + "&abc" + "d".repeat(LIMIT));
    assertTrue(open.endsWith("&abc…") && open.length() == LIMIT, open);
    var ending = evidence("x".repeat(LIMIT - 4) + "&abcd");
    assertTrue(ending.endsWith("&ab…") && ending.length() == LIMIT, ending);

    // Backslashes escaping each other all the way, and one the text ends in.
    var slashes = evidence("\\".repeat(LIMIT + 1));
    assertTrue(slashes.endsWith("\\\\…") && slashes.length() >= LIMIT - 1, slashes);
    assertEquals("the path ends in C:\\", evidence("the path ends in C:\\"));

    // Punctuation all the way back to a semicolon that closes nothing.
    var marks = evidence("; - - " + "x".repeat(300));
    assertTrue(marks.startsWith("; - - xxx") && marks.endsWith("x…"), marks);
  }

  @Test
  void aSpanOpenedByARunLongerThanTheRoomIsKeptAsText() {
    var run = "`".repeat(LIMIT / 2);

    var shown = evidence(run + "x".repeat(LIMIT) + run + " and more words");

    assertFalse(shown.contains("`"), shown);
    assertTrue(shown.startsWith("xxx") && shown.endsWith("x…"), shown);
    assertEquals(LIMIT, shown.length(), shown);
  }

  @Test
  void anyEvidenceIsCutToTheLimitWithItsSpansClosedAndMostOfItKept() {
    var parts =
        List.of(
            "word",
            "a",
            "handler,",
            "(see",
            "x".repeat(70),
            "path/to/some/file.py:12-40",
            "`code`",
            "`a b c`",
            "``two ` ticks``",
            "```three `` ticks```",
            "`" + "y".repeat(90) + "`",
            "`",
            "``",
            "&amp;",
            "&#8203;",
            "&lt;b>",
            "ééé",
            "😀😀",
            "🧑🏽‍💻",
            "-",
            "—",
            ";");
    var random = new Random(302);

    for (var sample = 0; sample < 3000; sample++) {
      var note = new StringBuilder();
      while (note.length() < LIMIT + 2 + random.nextInt(LIMIT)) {
        note.append(parts.get(random.nextInt(parts.size())));
        note.append(random.nextInt(4) == 0 ? "" : " ");
      }
      var shown = evidence(note.toString());
      var message = note + "\n=> " + shown;

      assertTrue(shown.endsWith("…"), message);
      assertTrue(shown.length() <= LIMIT, message);
      assertTrue(shown.length() >= LIMIT * 6 / 10, message);
      assertTrue(spansClosed(shown), message);
      // Nothing is left open to take in what a later text on the line holds.
      assertTrue(MarkdownSafe.proseLine(shown + " `tail`").endsWith(" `tail`"), message);
      assertFalse(ENTITY_CUT.matcher(shown).find(), message);
      assertFalse(Character.isHighSurrogate(shown.charAt(shown.length() - 2)), message);
      assertFalse(shown.endsWith("\\…") && !shown.endsWith("\\\\…"), message);
    }
  }
}
