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

import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.bullets;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.issue;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.ribbonCount;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.Round;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.CriterionVerdict;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Where a criterion's record applies and where it does not: one linked issue only, a criterion the
 * round's section lists, a verdict that names it. Everything else is as it was before records.
 */
class CriterionScopeTest {

  private static final String UNKNOWN = "Returns 404 when the store is unknown";

  private static final String DISABLED = "Returns 404 when the store is disabled";

  private static final String PR_TEXT =
      "Title: feat: add the store lookup\nDescription:\nAdds the lookup.\n\nCloses #7";

  private static final String ISSUE_7 = issue(7, "Store lookup", UNKNOWN, "Lists every store");

  private static CriterionVerdict verdict(String criterion, String status, String note) {
    return new CriterionVerdict(criterion, status, note);
  }

  private static Round next(Round round, String issue, CriterionVerdict... verdicts) {
    return round.next(List.of(), List.of(), issue, PR_TEXT, List.of(verdicts));
  }

  private static List<String> counted(Round round) {
    var bullets = bullets(round.posted());
    assertEquals(bullets.size(), ribbonCount(round.posted()), round.posted());
    return bullets;
  }

  private static String line(String criterion, String evidence) {
    return "Linked issue #7: "
        + criterion
        + " — unmet: "
        + evidence
        + ReadBackMarkers.GAP_CRITERION_RECORD;
  }

  @Test
  void withTwoIssuesLinkedNoCriterionLineIsShownAndNoRecordIsStored() {
    // As before records: which issue a verdict means is a guess. A verdict on one issue's
    // criterion would otherwise reach the other's, which differs by one word.
    var both =
        "Issues this pull request is linked to: #7, #8\n\n"
            + issue(7, "Store lookup", UNKNOWN).split("\n\n", 2)[1]
            + "\n"
            + issue(8, "Store admin", DISABLED).split("\n\n", 2)[1];

    var first = next(Round.NONE, both, verdict(UNKNOWN, "unmet", "the handler returns 500"));
    var second = next(first, both, verdict(DISABLED, "met", "a 404 for a disabled store"));

    assertEquals(List.of(), counted(first));
    assertEquals(List.of(), counted(second));
    assertEquals(List.of(), first.stored().getFirst().linkedIssueCriteria());
    assertEquals(List.of(), second.stored().getFirst().linkedIssueCriteria());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "AC1: Returns 404 when the store is unknown",
        "Criterion 1: Returns 404 when the store is unknown",
        "(1) Returns 404 when the store is unknown",
        // A reference or a number before a colon is no label; these two name the criterion by
        // its words and its number.
        "#1 Returns 404 when the store is unknown",
        "1: Returns 404 when the store is unknown",
        "Returns 404 when the store is unknown (currently 500)"
      })
  void aVerdictThatLabelsTheCriterionOrAddsANumberStillNamesIt(String stated) {
    assertEquals(0, CriterionText.ofVerdict(stated, List.of(UNKNOWN, "Lists every store")));

    var round = next(Round.NONE, ISSUE_7, verdict(stated, "unmet", "the handler returns 500"));
    assertEquals(List.of(line(UNKNOWN, "the handler returns 500")), counted(round));
  }

  @Test
  void aVerdictNamesNoCriterionItLacksANumberOfOrDisagreesWithInNegation() {
    var limits =
        List.of(
            "Rejects batches larger than 500 readings with HTTP 413",
            "Admins can delete shifts",
            "Admins cannot delete shifts that have sign-ups");

    // A number of the criterion is missing, or another stands in its place.
    assertEquals(
        -1,
        CriterionText.ofVerdict("Rejects batches larger than 500 readings with HTTP 400", limits));
    assertEquals(
        -1,
        CriterionText.ofVerdict("Rejects batches larger than two readings with HTTP 413", limits));
    assertEquals(
        0,
        CriterionText.ofVerdict(
            "Rejects batches larger than 500 readings with an HTTP 413 answer (was 200)", limits));
    // A negation counts wherever it stands, an aside included.
    assertEquals(
        -1,
        CriterionText.ofVerdict(
            "Rejects batches larger than 500 readings with an HTTP 413 answer (not 200)", limits));

    // "can" restated with the other criterion's words is not "cannot", either way round.
    assertEquals(
        -1,
        CriterionText.ofVerdict(
            "Admins can delete shifts (including ones that have sign-ups)", limits));
    assertEquals(
        2, CriterionText.ofVerdict("Admins can not delete shifts that have any sign-ups", limits));
    assertEquals(
        -1,
        CriterionText.ofVerdict(
            "Admins can't delete any shifts", List.of("Admins can delete any of the shifts")));
  }

  @Test
  void numbersAreComparedAsNumbersAndDecimalsAsWritten() {
    var criteria =
        List.of(
            "A day with more than 2,000,000 readings is rejected",
            "Version 5.1 of the protocol is spoken");

    assertEquals(
        0, CriterionText.ofVerdict("Rejects a day with more than 2000000 readings", criteria));
    assertEquals(-1, CriterionText.ofVerdict("The protocol is spoken in version 1.5", criteria));
    assertEquals(1, CriterionText.ofVerdict("The protocol is spoken in version 5.1", criteria));
  }

  @Test
  void aGapNamesItsCriterionBeforeAColonOrAButAsBeforeADash() {
    var criteria = List.of(UNKNOWN, "Lists every store");

    // What follows the criterion negates, so the whole would not pass for the criterion by its
    // words; what stands before the colon or the "but" is the criterion itself.
    assertEquals(0, CriterionText.ofGap(UNKNOWN + ": the handler never returns it", criteria));
    assertEquals(0, CriterionText.ofGap(UNKNOWN + ", but the handler never does", criteria));
    assertEquals(-1, CriterionText.ofGap(UNKNOWN + " and the handler never does", criteria));
    assertEquals(-1, CriterionText.ofGap("The lookup: the handler returns 500", criteria));
    // Three words are not the opening of a criterion; four are.
    assertEquals(-1, CriterionText.ofGap("Returns 404 when — the handler returns 500", criteria));
    assertEquals(
        0, CriterionText.ofGap("Returns 404 when the — the handler returns 500", criteria));
    // Two criteria alike but for their marks: only the text as written tells which is meant.
    var twins = List.of("Export works", "export works.");
    assertEquals(0, CriterionText.ofGap("Export works — nothing exports", twins));
    assertEquals(-1, CriterionText.ofGap("EXPORT WORKS — nothing exports", twins));
  }

  @Test
  void aCallThatCannotTellChangesNothing() {
    var first = next(Round.NONE, ISSUE_7, verdict(UNKNOWN, "unmet", "handler.go:40 returns 500"));

    var unclear =
        next(first, ISSUE_7, verdict(UNKNOWN, "unclear", "the handler is not in this diff"));

    assertEquals(List.of(line(UNKNOWN, "handler.go:40 returns 500")), counted(unclear));
    assertEquals(List.of(), unclear.stored().getFirst().linkedIssueCriteria());
  }

  @Test
  void aRecordWaitsWhileItsCriterionIsNotListedAndShowsAgainWhenItIs() {
    var first = next(Round.NONE, ISSUE_7, verdict(UNKNOWN, "unmet", "the handler returns 500"));
    var expected = List.of(line(UNKNOWN, "the handler returns 500"));
    assertEquals(expected, counted(first));

    // The issue cannot be read for a round: no line that round, back the next.
    var unread = next(first, "");
    assertEquals(List.of(), counted(unread));
    assertEquals(expected, counted(next(unread, ISSUE_7)));

    // The section's cap cuts the criterion off: not shown while cut, back when listed.
    var cut = issue(7, "Store lookup", "Lists every store") + "- (1 more not shown)\n";
    var capped = next(first, cut);
    assertEquals(List.of(), counted(capped));
    assertEquals(expected, counted(next(capped, ISSUE_7)));

    // The criterion is edited: the verdict on the old text never shows under the new one.
    var edited = issue(7, "Store lookup", UNKNOWN.replace("404", "410"), "Lists every store");
    assertEquals(List.of(), counted(next(first, edited)));
    assertEquals(List.of(), counted(next(next(first, edited), edited)));
  }

  @Test
  void onlyTheOpeningOfALongTextIsRead() {
    // A model's text has no size limit; a criterion has, so nothing past it can name one.
    var long_ = "- ".repeat(500_000) + UNKNOWN;
    assertEquals(-1, CriterionText.ofVerdict(long_, List.of(UNKNOWN)));
    assertEquals("", CriterionText.canonical("- ".repeat(500_000) + "x"));
    // What stands past the first characters read decides nothing: here a negation.
    var scanned = "Uploads are virus scanned today";
    assertEquals(
        0, CriterionText.ofVerdict(scanned + " as well as".repeat(50) + " not", List.of(scanned)));
    // The number that would tie a restated verdict to its criterion stands past what is read.
    var restated = "An unknown store returns the code " + "x".repeat(CriterionText.MAX_TEXT_CHARS);
    assertEquals(
        0, CriterionText.ofVerdict("An unknown store returns the code 404", List.of(UNKNOWN)));
    assertEquals(-1, CriterionText.ofVerdict(restated + " 404", List.of(UNKNOWN)));
    assertEquals(
        CriterionText.MAX_TEXT_CHARS, CriterionText.canonical("x".repeat(1_000_000)).length());
    // Marks, quotes and punctuation in any number are walked once, from both ends.
    var wrapped = "- [ ] 1. \"'".repeat(20) + "kept" + ".'\"!".repeat(20);
    assertEquals(
        "kept", CriterionText.canonical(wrapped.replace("\"'", "\"").replace("'\"", "\"")));
  }

  @Test
  void aGapInTheSummarysOwnWordsLeavesWhenItsCriterionIsJudgedMet() {
    // The gap neither copies nor shortens the criterion; it shares half its words, as before.
    var criterion = "The rider limit rejects requests after the configured maximum";
    var section = issue(7, "Dispenser", criterion, "Lists every store");
    var gap = "Linked issue #7: rider limit rejects requests after the maximum — no check is made";
    var other = "Linked issue #7: Lists every store — nothing lists them";

    assertEquals(
        List.of(other),
        LinkedIssueCriteria.withoutMet(
            List.of(gap, other), section, List.of(verdict(criterion + ".", "met", "limit.go:12"))));
    assertEquals(
        List.of(gap, other),
        LinkedIssueCriteria.withoutMet(
            List.of(gap, other), section, List.of(verdict(criterion, "unmet", "no"))));

    // A gap that leaves the criterion's numbers out names it for no record, but still leaves.
    var batches = "Rejects manifest batches larger than 500 vehicles with HTTP 413";
    var short_ = "Linked issue #7: Rejects manifest batches — nothing limits them";
    assertEquals(-1, CriterionText.ofGap(" Rejects manifest batches — x", List.of(batches)));
    assertEquals(
        List.of(),
        LinkedIssueCriteria.withoutMet(
            List.of(short_),
            issue(7, "Allocator", batches, "Lists every lane"),
            List.of(verdict(batches, "met", "maxManifestVehicles"))));
  }

  /**
   * A met verdict on one of two criteria that differ by a word: where it lands. A copy lands on its
   * criterion; a restatement lands on it or on nothing, and none of these on the other. Since a
   * stored verdict speaks only for the commit it was given on, a miss lasts for that commit and the
   * criterion is judged afresh on the next.
   */
  @Test
  void whereAVerdictOnOneOfTwoSiblingCriteriaLands() {
    var siblings = List.of(UNKNOWN, DISABLED);
    var landed = new LinkedHashMap<String, Integer>();
    for (var stated :
        List.of(
            UNKNOWN,
            "- [x] " + UNKNOWN + ".",
            "AC1: " + UNKNOWN,
            "Returns 404 when the store is unknown or missing",
            "404 is returned when the store is unknown",
            "An unknown store returns 404",
            "Unknown stores get a 404",
            "Returns 404 for unknown stores",
            "The store lookup returns 404",
            "Returns 404 when the store is not known",
            "Returns 404 when the store is unknown, unlike a disabled one",
            "Returns a 404 when the store cannot be found")) {
      landed.put(stated, CriterionText.ofVerdict(stated, siblings));
    }

    assertEquals(
        List.of(0, 0, 0, 0, 0, 0, 0, 0, -1, -1, -1, -1),
        List.copyOf(landed.values()),
        landed.toString());
  }
}
