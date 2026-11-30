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
 * Which criterion a verdict or a gap speaks about is decided in one place ({@link CriterionText}),
 * so storing a record, clearing it and listing a gap beside it can never disagree. A model rarely
 * copies a criterion byte for byte: it keeps the list mark, drops the full stop, straightens the
 * quotes.
 */
class CriterionResolutionRoundsTest {

  private static final String BATCHES =
      "Rejects **batches** larger than `500` readings with “HTTP 413”.";

  private static final String ISSUE_7 =
      issue(7, "Rail ingest", BATCHES, "Stale readings are dropped before smoothing");

  private static final String PR_TEXT =
      "Title: feat: add the ingester\nDescription:\nAdds the ingester.\n\nCloses #7";

  private static final String LINE =
      "Linked issue #7: "
          + BATCHES
          + " — unmet: the ingest handler has no size check"
          + ReadBackMarkers.GAP_CRITERION_RECORD;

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

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Rejects **batches** larger than `500` readings with “HTTP 413”.",
        "- [ ] Rejects **batches** larger than `500` readings with “HTTP 413”.",
        "[ ] Rejects **batches** larger than `500` readings with “HTTP 413”.",
        "- Rejects **batches** larger than `500` readings with “HTTP 413”.",
        "Rejects **batches** larger than `500` readings with “HTTP 413”",
        "Rejects **batches** larger than `500` readings with \"HTTP 413\".",
        "Rejects batches larger than 500 readings with “HTTP 413”.",
        "Rejects **batches** larger than `500` readings with “HTTP 413”.",
        "rejects **batches** larger than `500` readings with “http 413”.",
        "\"Rejects **batches** larger than `500` readings with “HTTP 413”.\"",
        "'Rejects batches larger than 500 readings with \"HTTP 413\"'"
      })
  void aVerdictOnACriterionCopiedTheWayAModelCopiesItStoresAndClearsTheRecord(String copy) {
    var unmet =
        next(Round.NONE, ISSUE_7, verdict(copy, "unmet", "the ingest handler has no size check"));
    assertEquals(List.of(LINE), counted(unmet));
    assertEquals(List.of(LINE), counted(next(unmet, ISSUE_7)));

    var met = next(next(unmet, ISSUE_7), ISSUE_7, verdict(copy, "met", "MAX_BATCH in ingest.rs"));
    assertEquals(List.of(), counted(met));
    assertEquals(List.of(), counted(next(met, ISSUE_7)));
  }

  @Test
  void aMetVerdictOfAnotherBatchWinsHoweverItCopiesTheCriterion() {
    // One call copies the criterion exactly, the other drops the full stop.
    var round =
        next(
            Round.NONE,
            ISSUE_7,
            verdict(BATCHES, "unmet", "the ingest handler has no size check"),
            verdict(BATCHES.substring(0, BATCHES.length() - 1), "met", "MAX_BATCH in ingest.rs"));

    assertEquals(List.of(), counted(round));
  }

  @Test
  void aSummaryGapShorteningARecordedCriterionGivesWayToTheRecordsLine() {
    // The summary prompt asks for "Linked issue #N: <criterion, shortened> — …".
    var gap =
        "Linked issue #7: Rejects batches larger than 500 readings — no path in the change"
            + " touches the ingest handler";

    var round =
        Round.NONE.next(
            List.of(gap),
            List.of(),
            ISSUE_7,
            PR_TEXT,
            List.of(verdict(BATCHES, "unmet", "the ingest handler has no size check")));

    assertEquals(List.of(LINE), counted(round));
    assertEquals(List.of(LINE), counted(next(round, ISSUE_7)));
  }

  @Test
  void aRecordIsShownOnlyWhileItsIssueIsLinked() {
    var first =
        next(
            Round.NONE, ISSUE_7, verdict(BATCHES, "unmet", "the ingest handler has no size check"));

    // The link is taken out of the PR body: nothing is linked, so nothing is listed.
    var unlinked = next(first, "");
    assertEquals(List.of(), counted(unlinked));
    // Linked again: the record is still the newest judgement of the criterion.
    assertEquals(List.of(LINE), counted(next(unlinked, ISSUE_7)));
  }

  private static final String STALE = "Stale readings are dropped before smoothing";

  private static String line(int issue, String criterion, String evidence) {
    return "Linked issue #"
        + issue
        + ": "
        + criterion
        + " — unmet: "
        + evidence
        + ReadBackMarkers.GAP_CRITERION_RECORD;
  }

  @Test
  void aVerdictInOtherWordsGetsItsLineForTheRoundAndIsThenAGapLikeAnyOther() {
    // No number the criterion lacks, but not all of its numbers: it judges nothing.
    var round =
        next(
            Round.NONE,
            ISSUE_7,
            verdict("Rejects batches larger than 500 readings", "unmet", "no size check"));

    var unmarked = "Linked issue #7: " + BATCHES + " — unmet: no size check";
    assertEquals(List.of(unmarked), counted(round));
    assertEquals(List.of(), round.stored().getFirst().linkedIssueCriteria());
    assertEquals(List.of(unmarked), counted(next(round, ISSUE_7)));

    // A number the criterion does not hold: the verdict is about something else.
    var other =
        next(
            Round.NONE,
            ISSUE_7,
            verdict("Rejects batches larger than 900 readings", "unmet", "no size check"));
    assertEquals(List.of(), counted(other));
  }

  @Test
  void aGapOpeningLikeTwoCriteriaStaysBesideTheRecord() {
    var uploads =
        issue(
            9,
            "Upload service",
            "Uploads larger than 10 MB are rejected with HTTP 413",
            "Uploads larger than 10 MB are logged with their size");
    var gap =
        "Linked issue #9: Uploads larger than 10 MB — nothing in the change looks at the size";

    var round =
        Round.NONE.next(
            List.of(gap),
            List.of(),
            uploads,
            PR_TEXT,
            List.of(
                verdict(
                    "Uploads larger than 10 MB are rejected with HTTP 413", "unmet", "no check")));

    assertEquals(
        List.of(gap, line(9, "Uploads larger than 10 MB are rejected with HTTP 413", "no check")),
        counted(round));
  }

  @Test
  void aLineAnEarlierVersionPostedGivesWayToTheRecordWhenItsCriterionHoldsEntities() {
    // The criterion holds literal entity text; the posted line reads back with the characters.
    var criterion = "Escapes &amp; and &lt; in sensor names";
    var issue = issue(7, "Rail ingest", criterion, STALE);
    var earlier =
        new Round(
            PrSummaryGenerator.GAPS_HEADING
                + "\nThe PR description or its linked issue does not fully match the change:\n"
                + "- Linked issue #7: Escapes & and < in sensor names — the review of the diff found"
                + " it unmet: names are written raw\n\n### Changes Overview\n",
            List.of());

    var round = next(earlier, issue, verdict(criterion, "unmet", "names are written raw"));

    assertEquals(1, counted(round).size(), round.posted());
    assertEquals(true, counted(round).getFirst().endsWith(ReadBackMarkers.GAP_CRITERION_RECORD));
  }
}
