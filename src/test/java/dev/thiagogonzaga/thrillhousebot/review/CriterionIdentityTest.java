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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.Round;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.CriterionVerdict;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Two criteria an issue lists are never one: not in a record, not in what a verdict answers. */
class CriterionIdentityTest {

  private static final String PR_TEXT =
      "Title: feat: add the store lookup\nDescription:\nAdds the lookup.\n\nCloses #7";

  private static CriterionVerdict verdict(String criterion, String status, String note) {
    return new CriterionVerdict(criterion, status, note);
  }

  private static List<String> lines(String issue, CriterionVerdict... verdicts) {
    return bullets(
        Round.NONE.next(List.of(), List.of(), issue, PR_TEXT, List.of(verdicts)).posted());
  }

  private static String line(String criterion, String evidence) {
    return "Linked issue #7: "
        + criterion
        + " — unmet: "
        + evidence
        + ReadBackMarkers.GAP_CRITERION_RECORD;
  }

  @Test
  void criteriaThatDifferByWhatLooksLikeALabelOrByMarksEachKeepTheirOwnRecord() {
    // An issue reference and a status code open these criteria; they are content, not labels.
    for (var pair :
        List.of(
            List.of("#12 is fixed", "#13 is fixed"),
            List.of(
                "404: returned when the store is unknown",
                "410: returned when the store is unknown"),
            List.of("The flag `Verbose` is read", "The flag `verbose` is read"),
            List.of("Stores are *listed*", "Stores are listed"))) {
      var first = pair.get(0);
      var second = pair.get(1);
      var section = issue(7, "Store lookup", first, second);

      assertEquals(
          List.of(line(second, "the second is broken")),
          lines(
              section,
              verdict(first, "met", "done"),
              verdict(second, "unmet", "the second is broken")),
          pair.toString());
      assertEquals(
          List.of(line(first, "the first is broken")),
          lines(
              section,
              verdict(second, "met", "done"),
              verdict(first, "unmet", "the first is broken")),
          pair.toString());
    }
  }

  @Test
  void aNegationInAnAsideCountsAsANegation() {
    var criteria = List.of("Returns 404 when the store is disabled", "Lists every store");

    assertEquals(-1, CriterionText.ofVerdict("Returns 404 (not for disabled stores)", criteria));
    // An aside on a copied criterion resolves by nothing but the criterion's own words.
    assertEquals(
        -1, CriterionText.ofVerdict("Returns 404 when the store is disabled (not 500)", criteria));
    assertEquals(
        0, CriterionText.ofVerdict("AC1: Returns 404 when the store is disabled.", criteria));
  }

  @Test
  void aMarkBetweenDigitsOrInsideAWordIsNotEmphasis() {
    assertNotEquals(
        CriterionText.canonical("Retry up to 2*3 times"),
        CriterionText.canonical("Retry up to 23 times"));
    assertNotEquals(CriterionText.canonical("a~b is kept"), CriterionText.canonical("ab is kept"));
    assertEquals(
        CriterionText.canonical("Rejects batches larger than 500"),
        CriterionText.canonical("Rejects **batches** larger than `500`"));
    assertEquals("snake_case stays", CriterionText.canonical("_snake_case_ ~~stays~~"));
  }

  @Test
  void aRoundIsStoredWithEvidenceNoLongerThanTheLineShows() {
    var criterion = "Returns 404 when the store is unknown";
    var round =
        Round.NONE.next(
            List.of(),
            List.of(),
            issue(7, "Store lookup", criterion),
            PR_TEXT,
            List.of(verdict(criterion, "unmet", "word ".repeat(20_000))));

    var stored = round.stored().getFirst().linkedIssueCriteria().getFirst().note();
    assertTrue(stored.length() <= LinkedIssueCriteria.MAX_EVIDENCE_CHARS, stored.length() + "");
    assertTrue(bullets(round.posted()).getFirst().contains(" — unmet: " + stored));
  }
}
