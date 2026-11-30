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

import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.issue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.CriterionVerdict;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What a round stores of its criterion verdicts, and what the stored rounds leave unmet. */
class LinkedIssueRecordsTest {

  private static final String SIZE = "Uploads larger than 10 MB are rejected with HTTP 413";

  private static final String TYPE =
      "Uploads with an unknown content type are rejected with HTTP 415";

  private static final String ISSUE_9 = issue(9, "Upload service", SIZE, TYPE);

  private static CriterionVerdict verdict(String criterion, String status, String note) {
    return new CriterionVerdict(criterion, status, note);
  }

  private static CriterionVerdict stored(
      String issue, String criterion, String status, String note) {
    return new CriterionVerdict(criterion, status, note, issue);
  }

  private static ReviewResponse round(CriterionVerdict... stored) {
    return new ReviewResponse(List.of(), List.of(), null).withLinkedIssueCriteria(List.of(stored));
  }

  @Test
  void aRoundStoresEachVerdictUnderTheIssuesKeyAndTheCriterionAsTheIssueListsIt() {
    var round =
        LinkedIssueRecords.ofRound(
            List.of(
                verdict("  " + TYPE + " \n", " UNMET ", "no type\ncheck"),
                verdict(SIZE, "met", "MAX_BYTES")),
            ISSUE_9);

    // In the issue's order, on the issue's text, with the status in lower case and one line.
    assertEquals(
        List.of(
            stored("#9", SIZE, "met", "MAX_BYTES"), stored("#9", TYPE, "unmet", "no type check")),
        round);
  }

  @Test
  void aVerdictThatJudgesNoCriterionIsNotStored() {
    assertEquals(
        List.of(),
        LinkedIssueRecords.ofRound(
            List.of(
                verdict("Uploads larger than 10 MB are rejected", "unmet", "a number is missing"),
                verdict(SIZE.replace("413", "400"), "unmet", "another number"),
                verdict("Exports a nightly CSV", "unmet", "not a criterion"),
                verdict(null, "unmet", "no criterion"),
                verdict(SIZE, "partly", "no known status"),
                verdict(SIZE, null, "no status")),
            ISSUE_9));
    assertEquals(List.of(), LinkedIssueRecords.ofRound(List.of(verdict(SIZE, "unmet", "x")), ""));
  }

  @Test
  void aCriterionOnlyCalledUnclearIsStoredAsThatAndLeavesAnOlderVerdictWithoutItsEvidence() {
    var unclear = LinkedIssueRecords.ofRound(List.of(verdict(SIZE, "Unclear", "?")), ISSUE_9);
    assertEquals(List.of(stored("#9", SIZE, "unclear", "")), unclear);
    // Beside a judgement in the same round it says nothing.
    assertEquals(
        List.of(stored("#9", SIZE, "unmet", "none")),
        LinkedIssueRecords.ofRound(
            List.of(verdict(SIZE, "unclear", "?"), verdict(SIZE, "unmet", "none")), ISSUE_9));

    // After an unmet verdict: still unmet, the evidence no longer shown as current.
    var afterUnmet =
        LinkedIssueRecords.latest(unclear, List.of(round(stored("#9", SIZE, "unmet", "l.40"))));
    assertEquals(List.of(stored("#9", SIZE, "unmet", "")), afterUnmet);
    // After a met verdict, or after nothing, it changes nothing.
    assertEquals(
        List.of(stored("#9", SIZE, "met", "ok")),
        LinkedIssueRecords.latest(unclear, List.of(round(stored("#9", SIZE, "met", "ok")))));
    assertEquals(List.of(), LinkedIssueRecords.latest(unclear, List.of()));
  }

  @Test
  void ofTheVerdictsOfOneRoundMetWinsAndTheFirstEvidenceGivenIsKept() {
    var without = verdict(SIZE, "unmet", null);
    var with = verdict(SIZE, "unmet", "api.py:3 lacks it");
    var later = verdict(SIZE, "unmet", "a second batch says the same");

    for (var verdicts : List.of(List.of(without, with, later), List.of(with, without, later))) {
      assertEquals(
          List.of(stored("#9", SIZE, "unmet", "api.py:3 lacks it")),
          LinkedIssueRecords.ofRound(verdicts, ISSUE_9));
    }
    assertEquals(
        List.of(stored("#9", SIZE, "unmet", "")),
        LinkedIssueRecords.ofRound(List.of(without), ISSUE_9));
    assertEquals(
        List.of(stored("#9", SIZE, "met", "another batch has the check")),
        LinkedIssueRecords.ofRound(
            List.of(with, verdict(SIZE, "met", "another batch has the check"), later), ISSUE_9));
  }

  @Test
  void criteriaThatOpenAlikeOrDifferByCaseANumberOrADashAreEachTheirOwn() {
    var criteria =
        List.of(
            "Export works",
            "Export works — unmet: is shown in red",
            "export works",
            "**Export** works.",
            "Export - CSV is offered",
            "Export - PDF is offered",
            "Batches larger than 500 rows are rejected with HTTP 413",
            "Batches larger than 5000 rows are rejected with HTTP 400");
    var issue = issue(12, "Export", criteria.toArray(String[]::new));

    for (var judged : criteria) {
      var round = LinkedIssueRecords.ofRound(List.of(verdict(judged, "unmet", "no")), issue);

      assertEquals(List.of(stored("#12", judged, "unmet", "no")), round);
      assertEquals(
          round, LinkedIssueRecords.current(round, TicketContextResolver.Linked.of(issue)));
    }
  }

  @Test
  void theNewestRoundThatJudgedACriterionDecides() {
    var newest = round(stored("#9", SIZE, "unmet", "still none"));
    var silent = round();
    var middle = round(stored("#9", SIZE, "met", "fixed"), stored("#9", TYPE, "unmet", "v2"));
    var oldest = round(stored("#9", SIZE, "unmet", "none"), stored("#9", TYPE, "unmet", "v1"));
    var earlier = List.of(newest, silent, middle, oldest);

    // Stored rounds come newest first; a round that judged nothing changes nothing. The order
    // is the newest round's that stored each criterion.
    assertEquals(
        List.of(stored("#9", TYPE, "unmet", "v2"), stored("#9", SIZE, "unmet", "still none")),
        LinkedIssueRecords.latest(List.of(), earlier));
    // This round's verdict is newer than any stored one.
    var now = List.of(stored("#9", TYPE, "met", "has it now"));
    var latest = LinkedIssueRecords.latest(now, earlier);
    assertEquals(
        List.of(stored("#9", SIZE, "unmet", "still none"), stored("#9", TYPE, "met", "has it now")),
        latest);

    // What this round is stored with: every judged criterion of the issue in the issue's order,
    // and the end of the record of a criterion the issue was read without.
    var edited = issue(9, "Upload service", TYPE, SIZE.replace("413", "414"));
    assertEquals(
        List.of(stored("#9", TYPE, "met", "has it now"), stored("#9", SIZE, "withdrawn", "")),
        LinkedIssueRecords.toStore(List.of(verdict(TYPE, "met", "has it now")), edited, earlier));
    assertEquals(
        List.of(stored("#9", SIZE, "unmet", "still none"), stored("#9", TYPE, "unmet", "v2")),
        LinkedIssueRecords.toStore(List.of(), ISSUE_9, earlier));
    assertEquals(List.of(), LinkedIssueRecords.toStore(List.of(), "", earlier));
    // Only what the newest verdict leaves unmet stands.
    assertEquals(
        List.of(stored("#9", SIZE, "unmet", "still none")),
        LinkedIssueRecords.current(latest, TicketContextResolver.Linked.of(ISSUE_9)));
  }

  @Test
  void aCriterionTheIssueNoLongerListsOrAnIssueNoLongerLinkedHasNoRecord() {
    var latest =
        List.of(
            stored("#9", SIZE, "unmet", "none"),
            stored("#9", "Uploads larger than 10 MB are rejected with HTTP 414", "unmet", "old"),
            stored("#10", SIZE, "unmet", "another issue"));

    assertEquals(
        List.of(latest.getFirst()),
        LinkedIssueRecords.current(latest, TicketContextResolver.Linked.of(ISSUE_9)));
    assertEquals(
        List.of(),
        LinkedIssueRecords.current(
            latest, TicketContextResolver.Linked.of(issue(9, "Upload service", TYPE))));
  }

  @Test
  void aRecordStandsOnlyForAnIssueLinkedNow() {
    var latest =
        List.of(
            stored("#10", "Downloads resume", "unmet", "no Range"),
            stored("#9", TYPE, "unmet", "no type check"),
            stored("#9", SIZE, "unmet", "none"),
            stored("#9", "A criterion since removed", "unmet", "old"),
            stored("#9", "Another one judged met", "met", "ok"));
    var unmet = latest.subList(0, 4);

    // Nothing linked, or the feature off: no record is shown.
    assertEquals(
        List.of(), LinkedIssueRecords.current(latest, TicketContextResolver.Linked.NOTHING));
    // Linked and not read: the issue's records as they were stored, in that order.
    assertEquals(
        List.of(unmet.get(1), unmet.get(2), unmet.get(3)),
        LinkedIssueRecords.current(
            latest, new TicketContextResolver.Linked("", List.of("#9"), true)));
    // Both linked, #10 first, neither read.
    assertEquals(
        unmet,
        LinkedIssueRecords.current(
            latest, new TicketContextResolver.Linked("", List.of("#10", "#9"), true)));
    // #9 read: its records by what it lists now, in its order; #10 unread, linked after it.
    assertEquals(
        List.of(unmet.get(2), unmet.get(1), unmet.get(0)),
        LinkedIssueRecords.current(
            latest, new TicketContextResolver.Linked(ISSUE_9, List.of("#9", "#10"), true)));
    // #10 unlinked in favour of #9.
    assertEquals(
        List.of(unmet.get(2), unmet.get(1)),
        LinkedIssueRecords.current(latest, TicketContextResolver.Linked.of(ISSUE_9)));
    // Which issues are linked could not be found out: a record is not dropped on a guess, and
    // the issues not known to be linked come after, by key.
    assertEquals(
        List.of(unmet.get(2), unmet.get(1), unmet.get(0)),
        LinkedIssueRecords.current(
            latest, new TicketContextResolver.Linked(ISSUE_9, List.of("#9"), false)));
  }

  @Test
  void eachOfSeveralLinkedIssuesKeepsItsOwnRecords() {
    var both =
        "Issues this pull request is linked to: #9, #10\n\n"
            + issue(9, "Upload service", SIZE, TYPE).split("\n\n", 2)[1]
            + "\n"
            + issue(10, "Download service", SIZE, "Downloads resume").split("\n\n", 2)[1];

    var round =
        LinkedIssueRecords.ofRound(
            List.of(verdict(SIZE, "unmet", "no limit"), verdict("Downloads resume", "met", "ok")),
            both);

    // The same text listed by two issues is a criterion of each.
    assertEquals(
        List.of(
            stored("#9", SIZE, "unmet", "no limit"),
            stored("#10", SIZE, "unmet", "no limit"),
            stored("#10", "Downloads resume", "met", "ok")),
        round);
    assertEquals(
        round.subList(0, 2),
        LinkedIssueRecords.current(round, TicketContextResolver.Linked.of(both)));
    assertEquals(
        round.subList(0, 1),
        LinkedIssueRecords.current(round, TicketContextResolver.Linked.of(ISSUE_9)));
  }

  @Test
  void aStoredRoundIsWrittenAndReadWithItsRecordsAndAnOlderOneReadsAsHavingNone() throws Exception {
    var mapper = new ObjectMapper();
    var response = round(stored("#9", SIZE, "unmet", "none"));

    var json = mapper.writeValueAsString(response);
    assertEquals(
        response.linkedIssueCriteria(),
        mapper.readValue(json, ReviewResponse.class).linkedIssueCriteria());

    // A build before this one stored no verdicts, or at most a call's own, with no issue named.
    var older =
        List.of(
            mapper.readValue("{\"findings\":[]}", ReviewResponse.class),
            mapper.readValue(
                "{\"findings\":[],\"linked_issue_criteria\":[{\"criterion\":\""
                    + SIZE
                    + "\",\"status\":\"unmet\",\"evidence\":\"none\"}]}",
                ReviewResponse.class));
    assertNull(older.get(1).linkedIssueCriteria().getFirst().issue());
    assertEquals(List.of(), LinkedIssueRecords.latest(List.of(), older));
    // Nor is an entry with an issue and no criterion one.
    assertEquals(
        List.of(), LinkedIssueRecords.latest(List.of(stored("#9", null, "unmet", "x")), List.of()));
    // A verdict without an issue serialises without the field, as a released build wrote it.
    assertFalse(
        mapper.writeValueAsString(round(verdict(SIZE, "unmet", "none"))).contains("\"issue\""));
  }
}
