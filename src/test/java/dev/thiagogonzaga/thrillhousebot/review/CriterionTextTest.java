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

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Which criterion a verdict or a gap speaks about. */
class CriterionTextTest {

  /** Every character Unicode counts as white space. */
  private static final Pattern WHITE_SPACE = Pattern.compile("^\\p{IsWhite_Space}$");

  private static final List<String> CRITERIA =
      List.of(
          "Rejects **batches** larger than `500` readings with “HTTP 413”.",
          "Stale readings (older than 15 minutes) are dropped before smoothing",
          "A rider may hold at most 2 unexpired codes at once; further requests are refused",
          "Batches larger than 5000 rows are rejected with HTTP 400",
          "`GET /history` rejects stores this instance is not configured for with 400",
          "Owners without a phone number on file are skipped and counted separately");

  // A criterion of an issue written with any blank, the ideographic one of a CJK text included,
  // reads as the same criterion copied with a plain space.
  @Test
  void everyBlankReadsAsASpace() {
    var spaced = CriterionText.canonical(CRITERIA.get(1));
    var blanks =
        IntStream.rangeClosed(0, Character.MAX_VALUE)
            .mapToObj(c -> String.valueOf((char) c))
            .filter(WHITE_SPACE.asPredicate())
            .toList();

    for (var blank : blanks) {
      var written = CRITERIA.get(1).replace(" ", blank);
      assertEquals(spaced, CriterionText.canonical(written), Integer.toHexString(blank.charAt(0)));
    }
    assertEquals(25, blanks.size());
  }

  // A character that shows as nothing is no blank: it does not part two words.
  @Test
  void aZeroWidthCharacterIsNoBlank() {
    assertNotEquals("stale readings", CriterionText.canonical("stale\u200Breadings"));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '\0',
      textBlock =
          """
          0 | Rejects **batches** larger than `500` readings with “HTTP 413”.
          0 | - [ ] Rejects **batches** larger than `500` readings with “HTTP 413”.
          0 | [x] Rejects **batches** larger than `500` readings with “HTTP 413”.
          0 | 1. Rejects batches larger than 500 readings with "HTTP 413"
          0 | rejects batches larger than 500 readings with "http 413"
          0 | “Rejects batches larger than 500 readings with HTTP 413.”
          0 | Rejects batches larger than 500 readings with HTTP 413
          0 | Batches larger than 500 readings are rejected with HTTP 413
          1 | Stale readings (older than 15 minutes) are dropped before smoothing.
          1 | * Stale readings (older than 15 minutes) are dropped before smoothing
          1 | Stale readings older than 15 minutes are dropped before smoothing
          2 | A rider may hold at most 2 unexpired codes at once; further requests are refused.
          2 | A rider may hold at most 2 unexpired codes at once – further requests are refused
          2 | a rider may hold at most 2 unexpired codes at once; further requests are refused
          3 | Batches larger than 5000 rows are rejected with HTTP 400
          3 | 'Batches larger than 5000 rows are rejected with HTTP 400'
          4 | GET /history rejects stores this instance is not configured for with 400
          4 | `GET /history` rejects stores this instance is not configured for with 400.
          5 | Owners without a phone number on file are skipped and counted separately
          5 | Owners without a phone number on file are skipped, and counted separately.
          -1 | Rejects batches larger than 500 readings with HTTP 400
          -1 | Batches larger than 500 rows are rejected with HTTP 413
          -1 | Rejects batches larger than 5000 readings with HTTP 413
          -1 | Rejects large batches
          -1 | Stale readings are dropped
          -1 | Readings are smoothed
          -1 | The service exports a nightly CSV
          -1 | A rider may hold at most 3 unexpired codes at once; further requests are refused
          -1 | GET /history rejects unknown stores with 404
          -1 | Owners are skipped
          """)
  void aVerdictNamesTheCriterionItCopiesOrRestatesWithTheSameNumbers(int expected, String stated) {
    assertEquals(expected, CriterionText.ofVerdict(stated, CRITERIA), stated);
  }

  @Test
  void anEmptyOrMissingTextNamesNoCriterion() {
    assertEquals(-1, CriterionText.ofVerdict(null, CRITERIA));
    assertEquals(-1, CriterionText.ofVerdict(" ", CRITERIA));
    assertEquals(-1, CriterionText.ofVerdict("- [ ] ", CRITERIA));
    assertEquals(-1, CriterionText.ofVerdict(CRITERIA.getFirst(), List.of()));
  }

  @Test
  void criteriaWithOneCanonicalFormAreToldApartOnlyByTheirTextAsWritten() {
    var twins = List.of("Export works", "export works", "**Export** works.");

    assertEquals(0, CriterionText.ofVerdict("Export works", twins));
    assertEquals(1, CriterionText.ofVerdict(" export  works ", twins));
    assertEquals(2, CriterionText.ofVerdict("**Export** works.", twins));
    // Written as none of them: no telling which is meant.
    assertEquals(-1, CriterionText.ofVerdict("EXPORT WORKS", twins));
    assertEquals(
        -1, CriterionText.ofVerdict("Export works", List.of("Export works", "Export works")));
  }

  @Test
  void theCanonicalFormLeavesMarksOutAndKeepsWordsAndDigits() {
    // An issue reference and a number before a colon are what the criterion says.
    assertEquals("#3 done", CriterionText.canonical("#3 done"));
    // A label may be written with a blank or a dash inside.
    for (var labelled :
        List.of(
            "AC3: done",
            "AC 3: done",
            "AC-3: done",
            "ac3) done",
            "AC 3 - done",
            "AC3. done",
            "Criterion 3: done",
            "Criterion 3 - done",
            "criterion 3) done",
            "Criterion 3. done")) {
      assertEquals("done", CriterionText.canonical(labelled), labelled);
    }
    // What opens like a list mark but is a number or a sign stays.
    assertEquals(
        "1.5 mb uploads are accepted", CriterionText.canonical("1.5 MB uploads are accepted"));
    assertEquals(
        "-5 degrees or lower is flagged",
        CriterionText.canonical("-5 degrees or lower is flagged"));
    assertEquals("#12 is fixed", CriterionText.canonical("#12 is fixed."));
    assertEquals(
        "404: returned when unknown", CriterionText.canonical("404: returned when unknown"));
    assertEquals(
        "returned when unknown", CriterionText.canonical("(2) AC3: 1. Returned when unknown"));
    assertEquals(
        "rejects batches larger than 500 readings with \"http 413\"",
        CriterionText.canonical(
            "  - [ ] Rejects __batches__ larger than `500` readings with “HTTP 413”…!"));
    assertEquals(
        "max_codes_per_rider is read", CriterionText.canonical("`max_codes_per_rider` is read."));
    assertEquals("it's done", CriterionText.canonical("'It’s done'"));
    assertEquals("a - b", CriterionText.canonical("\"a — b\";"));
    assertEquals("", CriterionText.canonical(null));
    assertEquals(
        Set.of("15", "500"), CriterionText.numbers("500 readings in 15 minutes, 500 again"));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '\0',
      textBlock =
          """
          0 | Rejects batches larger than 500 readings — no path in the change touches the ingest handler
          0 | "Rejects batches larger than 500 readings with HTTP 413" — nothing answers 413
          0 | Rejects **batches** larger than `500` readings with “HTTP 413”. — the review of the diff found it unmet: no check
          3 | Batches larger than 5000 rows - no cap
          2 | A rider may hold at most 2 unexpired codes... — the third code is issued
          -1 | Rejects batches larger than 50 — a number cut short
          -1 | Rejects batches — too few words to be the opening of one
          -1 | Rejects batches larger than 500 rows — other words
          -1 | The rider limit must refuse further requests after the configured maximum — in other words
          -1 | Exports a nightly CSV of every lane — not a criterion
          """)
  void aGapNamesTheCriterionItStatesOrShortens(int expected, String afterTheColon) {
    assertEquals(expected, CriterionText.ofGap(" " + afterTheColon, CRITERIA), afterTheColon);
  }

  /** ThrillhouseBot-test#284's criteria, the issue #301 is linked to. */
  private static final List<String> REMINDERS =
      List.of(
          "The board lists every reminder due from today up to and including the configured"
              + " look-ahead window (in days) of each clinic",
          "Staff can snooze a reminder for 1 to 14 days; snooze requests longer than 14 days are"
              + " rejected with a validation error",
          "Uploads up to 1.5 MB are attached to a reminder, and larger ones are refused",
          "A reminder over 1,500 characters is cut, and the cut is logged");

  // #1770: ThrillhouseBot-test#301 quoted the snooze criterion up to its semicolon. A quote that
  // opens one criterion and stops at that criterion's clause break states it, as one stopping
  // between two words does.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '\0',
      textBlock =
          """
          1 | "Staff can snooze a reminder for 1 to 14 days" — no changed file declares any snooze handling or validation.
          1 | Staff can snooze a reminder for 1 to 14 days; — nothing validates the range
          2 | "Uploads up to 1.5 MB are attached to a reminder" — no attachment handling
          3 | "A reminder over 1,500 characters is cut" — nothing cuts it
          -1 | "Uploads up to 1" — a quote cut inside a number
          -1 | "A reminder over 1" — a quote cut inside a number
          """)
  void aQuoteEndingAtTheCriterionsClauseBreakStatesIt(int expected, String afterTheColon) {
    assertEquals(expected, CriterionText.ofGap(" " + afterTheColon, REMINDERS), afterTheColon);
  }

  /** Criteria a period inside a sentence runs through: an abbreviation and a title. */
  private static final List<String> ABBREVIATED =
      List.of(
          "Larger uploads are refused, e.g. files over 5 MB, with a message",
          "Reports are signed by Dr. Smith before they are sent",
          "Exports end each row. A blank line separates two exports");

  // A period that closes an abbreviation or a title is no clause break, so a gap that stops
  // before it quotes a fragment of the criterion, which is a claim of its own; a period that ends
  // a sentence still is one.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '\0',
      textBlock =
          """
          -1 | "Larger uploads are refused, e.g" — nothing checks the size limit
          -1 | "Reports are signed by Dr" — nothing signs them
          2 | "Exports end each row" — rows run together
          """)
  void aPeriodClosingAnAbbreviationIsNoClauseBreak(int expected, String afterTheColon) {
    assertEquals(expected, CriterionText.ofGap(" " + afterTheColon, ABBREVIATED), afterTheColon);
  }

  // #1770: a gap without the "Linked issue #N:" opening states a criterion only by quoting the
  // whole of it, and quoting nothing else; an opening, the word rule and a first clause play no
  // part, since such a gap may report another defect of the same feature.
  @Test
  void quotedPassagesNameACriterionOnlyWhenEachIsThatWholeCriterion() {
    var whole = REMINDERS.get(1);
    var firstClause = "Staff can snooze a reminder for 1 to 14 days";
    var board = "The board lists every reminder due from today";

    assertEquals(1, CriterionText.ofQuotes(List.of(whole), REMINDERS));
    assertEquals(1, CriterionText.ofQuotes(List.of(whole, "**" + whole + "**"), REMINDERS));
    assertEquals(-1, CriterionText.ofQuotes(List.of(firstClause), REMINDERS));
    assertEquals(-1, CriterionText.ofQuotes(List.of(board), REMINDERS));
    assertEquals(-1, CriterionText.ofQuotes(List.of(whole, REMINDERS.get(0)), REMINDERS));
    assertEquals(-1, CriterionText.ofQuotes(List.of(whole, "snooze"), REMINDERS));
    assertEquals(-1, CriterionText.ofQuotes(List.of(), REMINDERS));
    // Two criteria written alike name neither.
    assertEquals(-1, CriterionText.ofQuotes(List.of(whole), List.of(whole, whole + ".")));
  }

  @Test
  void anOpeningSharedByTwoCriteriaNamesNeitherAndAWholeCriterionWithItsDashNamesTheLongest() {
    var uploads =
        List.of(
            "Uploads larger than 10 MB are rejected with HTTP 413",
            "Uploads larger than 10 MB are logged with their size");
    assertEquals(-1, CriterionText.ofGap("Uploads larger than 10 MB — nothing checks", uploads));
    assertEquals(1, CriterionText.ofGap("Uploads larger than 10 MB are logged — no log", uploads));

    var exports = List.of("Export works", "Export works — unmet: is shown in red");
    assertEquals(0, CriterionText.ofGap("Export works — nothing exports", exports));
    assertEquals(
        1,
        CriterionText.ofGap("Export works — unmet: is shown in red — no colour is set", exports));
    // Whichever of the two the issue lists first.
    assertEquals(
        0,
        CriterionText.ofGap(
            "Export works — unmet: is shown in red — x",
            List.of("Export works — unmet: is shown in red", "Export works")));
  }

  @Test
  void aVerdictInOtherWordsIsOneThatJudgesNoneAndHoldsNoNumberTheCriterionLacks() {
    assertEquals(
        0, CriterionText.inOtherWords("Rejects batches larger than 500 readings", CRITERIA));
    // It judges the criterion, so it is not merely in other words.
    assertEquals(-1, CriterionText.inOtherWords(CRITERIA.getFirst(), CRITERIA));
    assertEquals(
        -1,
        CriterionText.inOtherWords(
            "Rejects batches larger than 500 readings with HTTP 400", CRITERIA));
    assertEquals(-1, CriterionText.inOtherWords("Exports a nightly CSV", CRITERIA));
  }

  // A point or a comma before exactly three digits is a thousands separator, whichever mark it is,
  // so a criterion's "1.500" and a verdict's "1,500" or "1500" are one number; a decimal with three
  // digits after the point is read the same way. Any other decimal is read as written.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          over 1.500 rows | 1500
          over 1,500 rows | 1500
          over 1500 rows | 1500
          over 1.500.000 rows | 1500000
          version 5.100 | 5100
          version 5.1 | 5.1
          version 5.10 | 5.10
          version 5.1000 | 5.1000
          2.5 seconds | 2.5
          """)
  void aSeparatorBeforeThreeDigitsReadsAsThousandsAndAnyOtherDecimalAsWritten(
      String text, String number) {
    assertEquals(Set.of(number), CriterionText.numbers(text));
  }
}
