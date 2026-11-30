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
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A verdict that restates its criterion without one of its numbers: it gets the one kind of line a
 * verdict gets, a record's, bound to the commit it was given on, whatever its evidence says.
 */
class LooseVerdictRecordTest {

  private static final String BATCHES = "Rejects batches larger than 500 readings with HTTP 413";

  private static final String RESTATED = "Rejects batches larger than 500 readings";

  private static final String ISSUE_7 =
      issue(7, "Rail ingest", BATCHES, "Stale readings are dropped before smoothing");

  private static final String PR_TEXT =
      "Title: feat: add the ingester\nDescription:\nAdds the ingester.\n\nCloses #7";

  private static Round on(String head, Round round, CriterionVerdict... verdicts) {
    return round.nextOn(head, List.of(), List.of(), ISSUE_7, PR_TEXT, List.of(verdicts));
  }

  private static List<String> counted(Round round) {
    var bullets = bullets(round.posted());
    assertEquals(bullets.size(), ribbonCount(round.posted()), round.posted());
    return bullets;
  }

  private static String line(String evidence) {
    return "Linked issue #7: "
        + BATCHES
        + " — unmet: "
        + evidence
        + ReadBackMarkers.GAP_CRITERION_RECORD;
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "the handler may skip the size check",
        "possibly missing a size check",
        "the review found no size check in the handler",
        "no size check",
        ""
      })
  void theLineIsTheSameOnTheCommitAndGoneOnTheNextWhateverTheEvidenceSays(String evidence) {
    var first = on("aaaa111", Round.NONE, new CriterionVerdict(RESTATED, "unmet", evidence));
    var again = on("aaaa111", first);
    var pushed = on("bbbb222", again);

    var line = line(evidence.isEmpty() ? LinkedIssueCriteria.NOTHING_MEETS_IT : evidence);
    assertEquals(List.of(line), counted(first));
    assertEquals(List.of(line), counted(again));
    assertEquals(List.of(), counted(pushed));
    assertEquals(
        List.of(new CriterionVerdict(BATCHES, "unmet", evidence, "#7", "aaaa111")),
        first.stored().getFirst().linkedIssueCriteria());
  }

  @Test
  void aRestatedMetClearsNothingAndARestatedUnmetGivesWayToAVerdictOnTheCriterion() {
    var unmet = on("aaaa111", Round.NONE, new CriterionVerdict(BATCHES, "unmet", "no size check"));

    // Only a met verdict on the criterion itself ends its line.
    var loose = on("aaaa111", unmet, new CriterionVerdict(RESTATED, "met", "the handler checks"));
    assertEquals(List.of(line("no size check")), counted(loose));
    assertEquals(List.of(), loose.stored().getFirst().linkedIssueCriteria());
    assertEquals(
        List.of(), counted(on("aaaa111", loose, new CriterionVerdict(BATCHES, "met", "checked"))));

    // In one round a verdict on the criterion outweighs a restated one, whichever came first.
    var both =
        on(
            "aaaa111",
            Round.NONE,
            new CriterionVerdict(RESTATED, "unmet", "restated"),
            new CriterionVerdict(BATCHES, "unmet", "on the criterion"));
    assertEquals(List.of(line("on the criterion")), counted(both));
    var met =
        on(
            "aaaa111",
            Round.NONE,
            new CriterionVerdict(RESTATED, "unmet", "restated"),
            new CriterionVerdict(BATCHES, "met", "checked"));
    assertEquals(List.of(), counted(met));

    // A number the criterion does not hold: the verdict is about something else.
    var other = "Rejects batches larger than 900 readings";
    assertEquals(
        List.of(),
        counted(on("aaaa111", Round.NONE, new CriterionVerdict(other, "unmet", "no size check"))));
  }
}
