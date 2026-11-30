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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.Round;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.CriterionVerdict;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The line of a criterion a review call judged unmet, round after round. It is rebuilt each round
 * from the verdicts stored with the pull request's rounds, so nothing done to the posted comment,
 * and nothing the summary call writes, changes which lines there are. Every round here runs in the
 * bot's order: carry, scrub the response, render from the stored records, scrub the comment.
 */
class CriterionRecordAcrossRoundsTest {

  private static final String SIZE = "Uploads larger than 10 MB are rejected with HTTP 413";

  private static final String TYPE =
      "Uploads with an unknown content type are rejected with HTTP 415";

  private static final String ISSUE_9 =
      issue(9, "Upload service", SIZE, TYPE, "Each upload is stored once under its checksum");

  private static final String PR_TEXT =
      "Title: feat: add the upload service\nDescription:\nAdds the upload endpoint.\n\nCloses #9";

  private static final String RECORD = ReadBackMarkers.GAP_CRITERION_RECORD;

  private static CriterionVerdict verdict(String criterion, String status, String note) {
    return new CriterionVerdict(criterion, status, note);
  }

  private static String line(int issue, String criterion, String evidence) {
    return "Linked issue #" + issue + ": " + criterion + " — unmet: " + evidence + RECORD;
  }

  private static Round next(Round round, String issue, CriterionVerdict... verdicts) {
    return round.next(List.of(), List.of(), issue, PR_TEXT, List.of(verdicts));
  }

  /** The bullets of a round, which the ribbon counts one for one. */
  private static List<String> counted(Round round) {
    var bullets = bullets(round.posted());
    assertEquals(bullets.size(), ribbonCount(round.posted()), round.posted());
    return bullets;
  }

  /** Three more rounds with no verdict, each listing what {@code round} lists. */
  private static void staysListed(Round round, String issue) {
    var expected = counted(round);
    var current = round;
    for (var later = 1; later <= 3; later++) {
      current = next(current, issue);
      assertEquals(expected, counted(current), "round +" + later + "\n" + current.posted());
    }
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "upload.py has no check for the body before it is stored",
        "the handler may accept any size",
        "it might, could, probably and likely does store files of any size",
        "the review found no limit check",
        "as the reviewer noted, no limit check exists",
        "the finding on upload.py reports no limit check",
        "flagged in the review: no limit check",
        "no changed line shows a limit check in `store_upload`"
      })
  void twoLinesAreListedOnEveryLaterRoundWhateverTheirEvidenceSays(String note) {
    var first =
        next(Round.NONE, ISSUE_9, verdict(SIZE, "unmet", note), verdict(TYPE, "unmet", note));
    var evidence = note == null ? "no change in the diff meets it" : note;

    assertEquals(List.of(line(9, SIZE, evidence), line(9, TYPE, evidence)), counted(first));
    staysListed(first, ISSUE_9);
  }

  @Test
  void aLineWhoseCriterionTheScrubbersRewriteIsListedTheSameEveryRound() {
    // Criteria holding words the prompt-label scrubber rewrites wherever it meets them, and
    // tokens the rendering escapes: the posted line no longer reads as the issue does.
    var criteria =
        List.of(
            "The export rejects the provided material when it is empty",
            "Sorting follows review dimension 4 of the style guide",
            "The config keys definitions from the repository are all read",
            "Skipped files (omitted from review by the ignore list) are counted",
            "The digest lists decisions [L12] and [L13]",
            "The report is built (as provided with this review) from the CSV",
            "The handler, as the guidance notes, rejects empty input",
            "The queue drains (see [L12]) before shutdown",
            "The config key definition for POLL_INTERVAL is honoured",
            "The limit, as provided with this review, is 10 MB",
            "The log line — wait, the audit line — is written once",
            "Escapes &lt;b&gt; and &#96; in names",
            "Keeps a \\` and a \\< as typed",
            "Mentions @​ops only once",
            "Uses the ` character as the field separator");
    var issue = issue(9, "Export service", criteria.toArray(String[]::new));
    var verdicts = new ArrayList<CriterionVerdict>();
    criteria.forEach(criterion -> verdicts.add(verdict(criterion, "unmet", "not done in `run()`")));
    var rewritten = criteria.stream().filter(c -> !PromptLabelScrubber.scrub(c).equals(c)).count();
    assertTrue(rewritten >= 10, "criteria the scrubber rewrites: " + rewritten);

    var first = next(Round.NONE, issue, verdicts.toArray(CriterionVerdict[]::new));

    var listed = counted(first);
    assertEquals(criteria.size(), listed.size(), first.posted());
    assertTrue(listed.stream().allMatch(bullet -> bullet.endsWith(RECORD)), first.posted());
    staysListed(first, issue);
    // And a new verdict still finds its criterion: the line is rewritten, not doubled.
    var again = next(first, issue, verdict(criteria.getFirst(), "unmet", "still not done"));
    assertEquals(criteria.size(), counted(again).size(), again.posted());
    assertTrue(counted(again).getFirst().endsWith(" — unmet: still not done" + RECORD));
  }

  @Test
  void aGapInRecordShapeFromTheSummaryCallIsNoRecord() {
    // No call judged the criterion. A guess is screened; a plain one is listed as the gap it is,
    // unmarked, and leaves like any gap once a real record stands for its criterion.
    var guess =
        "Linked issue #9: "
            + SIZE
            + " — unmet: it may be that the limit is possibly enforced elsewhere, as the reviewer"
            + " noted";
    var plain = "Linked issue #9: " + SIZE + " — unmet: the limit is not enforced";

    var guessed = Round.NONE.next(List.of(guess), List.of(), ISSUE_9, PR_TEXT, List.of());
    assertEquals(List.of(), counted(guessed));

    var forged = Round.NONE.next(List.of(plain), List.of(), ISSUE_9, PR_TEXT, List.of());
    assertEquals(List.of(plain), counted(forged));
    assertEquals(List.of(), forged.stored().getFirst().linkedIssueCriteria());

    var judged = next(forged, ISSUE_9, verdict(SIZE, "unmet", "upload.py:40 has no size check"));
    assertEquals(List.of(line(9, SIZE, "upload.py:40 has no size check")), counted(judged));
    staysListed(judged, ISSUE_9);
  }

  @Test
  void aLineAnEarlierVersionPostedIsAGapUntilACallJudgesItsCriterion() {
    // An existing pull request after the upgrade: the comment holds the earlier wording and no
    // stored round holds a verdict. The line credits the review, so it is screened as any gap
    // that does; the next verdict writes the record.
    var earlier =
        "Linked issue #9: " + SIZE + " — the review of the diff found it unmet: no limit check";
    var posted =
        new Round(
            PrSummaryGenerator.GAPS_HEADING
                + "\nThe PR description or its linked issue does not fully match the change:\n- "
                + earlier
                + "\n\n### Changes Overview\n",
            List.of(new ReviewResponse(List.of(), List.of(), null)));

    assertEquals(List.of(), counted(next(posted, ISSUE_9)));

    var judged = next(posted, ISSUE_9, verdict(SIZE, "unmet", "upload.py:40 has no size check"));
    assertEquals(List.of(line(9, SIZE, "upload.py:40 has no size check")), counted(judged));
  }

  @Test
  void theNewestRoundsVerdictIsTheOneShown() {
    var first = next(Round.NONE, ISSUE_9, verdict(SIZE, "unmet", "upload.py:40 has no size check"));

    var moved = next(first, ISSUE_9, verdict(SIZE, "unmet", "upload.py:77 moved; still no check"));
    assertEquals(List.of(line(9, SIZE, "upload.py:77 moved; still no check")), counted(moved));

    // Without evidence the line says so; the older evidence may cite a line that is gone.
    var bare = next(moved, ISSUE_9, verdict(SIZE, "unmet", " "));
    assertEquals(List.of(line(9, SIZE, "no change in the diff meets it")), counted(bare));

    // A verdict on another criterion's words, or on a number the criterion does not hold, judges
    // nothing here.
    var other =
        next(
            bare,
            ISSUE_9,
            verdict("Uploads larger than 20 MB are rejected with HTTP 413", "met", "close"),
            verdict("Each upload is stored once under its checksum", "met", "sha256"));
    assertEquals(counted(bare), counted(other));

    var met = next(other, ISSUE_9, verdict(SIZE + ".", "met", "MAX_BYTES in upload.py:12"));
    assertEquals(List.of(), counted(met));
    staysListed(met, ISSUE_9);
  }

  @Test
  void anEditedOrRemovedCriterionHasNoLineUntilTheNewTextIsJudged() {
    var first = next(Round.NONE, ISSUE_9, verdict(SIZE, "unmet", "no size check"));
    var edited = SIZE.replace("413", "414");
    var editedIssue = issue(9, "Upload service", edited, TYPE);

    // The stored verdict is on text the issue no longer lists.
    var afterEdit = next(first, editedIssue);
    assertEquals(List.of(), counted(afterEdit));
    staysListed(afterEdit, editedIssue);

    var judged = next(afterEdit, editedIssue, verdict(edited, "unmet", "still no size check"));
    assertEquals(List.of(line(9, edited, "still no size check")), counted(judged));

    // Removed altogether: the record ends with the round that read the issue without it. Listed
    // again in the same words it is a criterion no call has judged since.
    var removed = next(judged, issue(9, "Upload service", TYPE));
    assertEquals(List.of(), counted(removed));
    var listedAgain = next(removed, editedIssue);
    assertEquals(List.of(), counted(listedAgain));
    assertEquals(
        List.of(line(9, edited, "no size check yet")),
        counted(next(listedAgain, editedIssue, verdict(edited, "unmet", "no size check yet"))));
  }

  @Test
  void aRoundThatCannotReadTheIssueKeepsTheLinesAsTheyWere() {
    var first =
        next(
            Round.NONE,
            ISSUE_9,
            verdict(SIZE, "unmet", "no size check"),
            verdict(TYPE, "unmet", "no type check"));

    // The issue is linked and could not be read: the list cannot be checked, so nothing changes,
    // order included.
    var unread =
        first.next(
            List.of(),
            List.of(),
            new TicketContextResolver.Linked("", List.of("#9"), true),
            PR_TEXT,
            List.of());

    assertEquals(counted(first), counted(unread));
    assertEquals(counted(first), counted(next(unread, ISSUE_9)));
  }

  @Test
  void eachOfTwoLinkedIssuesHasItsOwnLines() {
    var both =
        "Issues this pull request is linked to: #9, #10\n\n"
            + issue(9, "Upload service", SIZE, TYPE).split("\n\n", 2)[1]
            + "\n"
            + issue(10, "Download service", "Downloads resume after a drop").split("\n\n", 2)[1];

    var first =
        next(
            Round.NONE,
            both,
            verdict("Downloads resume after a drop", "unmet", "no Range header is read"),
            verdict(TYPE, "unmet", "no type check"));

    // In the order the issues are linked in.
    assertEquals(
        List.of(
            line(9, TYPE, "no type check"),
            line(10, "Downloads resume after a drop", "no Range header is read")),
        counted(first));
    staysListed(first, both);

    // One issue unlinked: its line leaves, the other's stays.
    var one = next(first, issue(10, "Download service", "Downloads resume after a drop"));
    assertEquals(
        List.of(line(10, "Downloads resume after a drop", "no Range header is read")),
        counted(one));
  }

  @Test
  void aGapRepeatingARecordGivesWayButOneOnALongerCriterionDoesNot() {
    var issue = issue(12, "Export", "Export works", "Export works — unmet: is shown in red");
    var first = next(Round.NONE, issue, verdict("Export works", "unmet", "no export"));
    var copy = "Linked issue #12: Export works — nothing exports.";
    var longer = "Linked issue #12: Export works — unmet: is shown in red — no colour is set.";

    var rendered = first.next(List.of(copy, longer), List.of(), issue, PR_TEXT, List.of());

    assertEquals(List.of(longer, line(12, "Export works", "no export")), counted(rendered));
  }
}
