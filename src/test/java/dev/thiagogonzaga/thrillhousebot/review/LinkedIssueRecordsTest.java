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

  private static final String TWO_ISSUES =
      "Issues this pull request is linked to: #9, #10\n\n"
          + issue(9, "Upload service", SIZE, TYPE).split("\n\n", 2)[1]
          + "\n"
          + issue(10, "Download service", "Downloads resume").split("\n\n", 2)[1];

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
                verdict("- [ ] " + TYPE + ". \n", " UNMET ", "no type\ncheck"),
                verdict(SIZE, "met", "MAX_BYTES")),
            ISSUE_9);

    // In the issue's order, on the issue's text, with the status in lower case and one line.
    assertEquals(
        List.of(
            stored("#9", SIZE, "met", "MAX_BYTES"), stored("#9", TYPE, "unmet", "no type check")),
        round);
  }

  @Test
  void aVerdictThatJudgesNoCriterionOrNothingIsNotStored() {
    assertEquals(
        List.of(),
        LinkedIssueRecords.ofRound(
            List.of(
                verdict("Uploads larger than 10 MB are rejected", "unmet", "a number is missing"),
                verdict(SIZE.replace("413", "400"), "unmet", "another number"),
                verdict("Exports a nightly CSV", "unmet", "not a criterion"),
                verdict(null, "unmet", "no criterion"),
                verdict(SIZE, "unclear", "cannot tell"),
                verdict(SIZE, "partly", "no known status"),
                verdict(SIZE, null, "no status")),
            ISSUE_9));
  }

  @Test
  void withNoIssueOrSeveralLinkedNothingIsStoredAndNothingStands() {
    var verdicts = List.of(verdict(SIZE, "unmet", "x"), verdict("Downloads resume", "unmet", "y"));
    var earlier = List.of(round(stored("#9", SIZE, "unmet", "x")));

    for (var section : List.of("", TWO_ISSUES)) {
      assertEquals(List.of(), LinkedIssueRecords.ofRound(verdicts, section));
      assertEquals(
          List.of(),
          LinkedIssueRecords.standing(List.of(stored("#9", TYPE, "unmet", "z")), earlier, section));
    }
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
    for (var verdicts :
        List.of(
            List.of(with, verdict(SIZE + ".", "met", "another batch has the check"), later),
            List.of(verdict(SIZE + ".", "met", "another batch has the check"), with))) {
      assertEquals(
          List.of(stored("#9", SIZE, "met", "another batch has the check")),
          LinkedIssueRecords.ofRound(verdicts, ISSUE_9));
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
    // is the section's.
    assertEquals(
        List.of(stored("#9", SIZE, "unmet", "still none"), stored("#9", TYPE, "unmet", "v2")),
        LinkedIssueRecords.standing(List.of(), earlier, ISSUE_9));
    // This round's verdict is newer than any stored one, and a met one leaves nothing standing.
    assertEquals(
        List.of(stored("#9", SIZE, "unmet", "still none")),
        LinkedIssueRecords.standing(
            List.of(stored("#9", TYPE, "met", "has it now")), earlier, ISSUE_9));
    assertEquals(
        List.of(stored("#9", TYPE, "unmet", "v2")),
        LinkedIssueRecords.standing(
            List.of(stored("#9", SIZE, "met", "has it now")), earlier, ISSUE_9));
  }

  @Test
  void aRecordStandsOnlyWhileTheSectionListsItsCriterionUnderItsIssue() {
    var earlier =
        List.of(
            round(
                stored("#9", SIZE, "unmet", "none"),
                stored("#9", "A criterion since removed", "unmet", "old"),
                stored("#10", TYPE, "unmet", "another issue's")));

    assertEquals(
        List.of(stored("#9", SIZE, "unmet", "none")),
        LinkedIssueRecords.standing(List.of(), earlier, ISSUE_9));
    // Edited: the verdict on the old text does not stand for the new one.
    assertEquals(
        List.of(),
        LinkedIssueRecords.standing(
            List.of(), earlier, issue(9, "Upload service", SIZE.replace("413", "414"), TYPE)));
    // Rewritten in its marks only, it is the same criterion, shown as the issue writes it now.
    var marked = "**Uploads** larger than `10 MB` are rejected with HTTP 413.";
    assertEquals(
        List.of(stored("#9", marked, "unmet", "none")),
        LinkedIssueRecords.standing(List.of(), earlier, issue(9, "Upload service", marked)));
    // Left out by the section's cap, or the issue not read: nothing stands, nothing is lost.
    assertEquals(
        List.of(),
        LinkedIssueRecords.standing(
            List.of(), earlier, issue(9, "Upload service", TYPE) + "- (1 more not shown)\n"));
    assertEquals(List.of(), LinkedIssueRecords.standing(List.of(), earlier, ""));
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
    assertEquals(List.of(), LinkedIssueRecords.standing(List.of(), older, ISSUE_9));
    // Nor is an entry with an issue and no criterion one.
    assertEquals(
        List.of(),
        LinkedIssueRecords.standing(List.of(stored("#9", null, "unmet", "x")), List.of(), ISSUE_9));
    // A verdict without an issue serialises without the field, as a released build wrote it.
    assertFalse(
        mapper.writeValueAsString(round(verdict(SIZE, "unmet", "none"))).contains("\"issue\""));
  }
}
