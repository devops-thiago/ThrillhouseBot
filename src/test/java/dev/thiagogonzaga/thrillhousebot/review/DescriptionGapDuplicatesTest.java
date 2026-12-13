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
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.holding;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.issue;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.ribbonCount;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.Round;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Two bullets of Description vs. Implementation become one only on identity: a gap that repeats a
 * record's issue and criterion word for word, a {@code Linked issue} gap quoting the criterion up
 * to a word or clause break, or a gap without that opening quoting only the criterion, whole or up
 * to a clause break, and the criterion a finding citing the issue takes the line of. Two gaps are
 * one when the summary's gap-to-gap rule finds the same claim in both, a word with an "un" prefix
 * matching the same word negated (#1770). Words a gap shares with a record's criterion, or a line
 * of code two bullets cite, never make them one: a gap, its evidence or a finding's bullet lost to
 * a wrong match is worse than a gap listed twice. The ribbon's "Description gaps N" counts the
 * bullets shown, whatever they are. Every round runs in the bot's order ({@link
 * DescriptionSectionFixture.Round}).
 */
class DescriptionGapDuplicatesTest {

  private static final String SIZE = "Uploads larger than 10 MB are rejected with HTTP 413";

  private static final String TYPE =
      "Uploads with an unknown content type are rejected with HTTP 415";

  private static final String ISSUE_9 =
      issue(9, "Upload service", SIZE, TYPE, "Each upload is stored once under its checksum")
          + "Issue body:\nFiles larger than a few MB from blocked accounts are refused before any"
          + " byte is stored.\n";

  /** The PR text the two findings below quote, so the section names them. */
  private static final String UPLOAD_PR =
      """
      Title: feat: add the upload service
      Description:
      Failed uploads are retried three times with a short pause between attempts. The client \
      gives up after a 30-second timeout on each request it sends.

      Closes #9""";

  private static final Finding RETRIES =
      new Finding(
          RiskLevel.HIGH,
          "upload.py",
          120,
          "PR description claims retries but none exist",
          "The PR description states \"Failed uploads are retried three times with a short pause"
              + " between attempts\"; no retry loop exists.",
          null,
          null);

  private static final Finding TIMEOUT =
      new Finding(
          RiskLevel.MEDIUM,
          "upload.py",
          120,
          "PR description claims a 30-second timeout but none is set",
          "The PR description states \"The client gives up after a 30-second timeout on each"
              + " request it sends\"; the client is built without one.",
          null,
          null);

  private static final String PAGES_CRITERION =
      "Reminders are loaded for every configured clinic across all pages of the reminder feed";

  /** ThrillhouseBot-test#284, the issue #301 is linked to. */
  private static final String ISSUE_284 =
      issue(
          284,
          "Veterinary vaccination reminder board",
          "The board lists every reminder due from today up to and including the configured"
              + " look-ahead window (in days)",
          PAGES_CRITERION,
          "Staff can snooze a reminder for 1 to 14 days; snooze requests longer than 14 days are"
              + " rejected with a validation error",
          "Owners without a phone number on file are skipped and counted separately when reminder"
              + " texts are sent");

  /** The #301 verdict's evidence, from summary 6315206665. */
  private static final String PAGES_NOTE =
      "reminder-client.ts fetchAll awaits fetchPage(clinicId, 1) and returns 'first.items' only;"
          + " it never reads ReminderPage.nextPage, so pages past one are dropped.";

  /** The line the round before listed for the same criterion, read back from that summary. */
  private static final String PAGES_CARRIED =
      "Linked issue #284: "
          + PAGES_CRITERION
          + " — the review of the diff found it unmet: Client.fetchAll"
          + " (angular/src/app/reminder-client.ts:34-37) awaits only fetchPage(clinicId, 1) and"
          + " returns first.items; ReminderPage.nextPage is never followed, so pages after one"
          + " ar…";

  private static final String RIDER_LIMIT =
      "A rider may hold at most 2 unexpired codes at once; further requests are refused";

  /** ThrillhouseBot-test#282, the issue #302 is linked to. */
  private static final String ISSUE_282 =
      issue(
          282,
          "Bike-share dock unlock code dispenser",
          "Issues a numeric one-time unlock code for an occupied, unreserved dock at a configured"
              + " station and sends it to the rider by SMS",
          RIDER_LIMIT,
          "Locks a dock for 10 minutes after 3 consecutive failed code entries",
          "Refuses requests for stations that are not in the configured station list");

  /** The second bullet of summary 6315288516 (#302). */
  private static final String RIDER_LIMIT_PARAPHRASE =
      "Linked issue #282: the rider limit must further requests after the configured maximum —"
          + " the rider_limit_rejects_third_code test fails in CI and no finding explains it.";

  private static final String RIDER_LIMIT_NOTE =
      "c/src/dock.c:63 gates the limit with `count_active(d, rider, now) >"
          + " d->cfg->max_codes_per_rider`, so the third code is issued";

  /** ThrillhouseBot-test#304's PR text (go). */
  private static final String GO_304 =
      """
      Title: feat(go): add ferry terminal lane allocator
      Description:
      Adds a small Go service that assigns queued vehicles to boarding lanes at a ferry terminal.

      - First-fit lane allocation by vehicle length, with a reservation hold per plate
      - Periodic sweep that releases expired holds
      - Pulls sailing manifests from the booking service and de-duplicates plates
      - SMS notification to the driver with the assigned lane
      - Every allocation decision is written to the audit log as a structured JSON entry
      - Dockerfile, config docs and a CI workflow for the unit tests

      Closes #281
      """;

  /** The first bullet of summary 6324356795 (#304). */
  private static final String AUDIT_GAP =
      "The description says \"Every allocation decision is written to the audit log as a"
          + " structured JSON entry\"; no changed line implements audit logging (already reported"
          + " as G-labeled review feedback but re-affirmed here per the review's finding"
          + " go/handler.go:44).";

  private static ReviewResponse.CriterionVerdict unmet(String criterion, String note) {
    return new ReviewResponse.CriterionVerdict(criterion, "unmet", note);
  }

  /** The line of a record, as the section marks it. */
  private static String line(int issue, String criterion, String evidence) {
    return "Linked issue #"
        + issue
        + ": "
        + criterion
        + " — unmet: "
        + evidence
        + ReadBackMarkers.GAP_CRITERION_RECORD;
  }

  /** A round whose comment listed {@code bullets}: the findings among them stay named (#1074). */
  private static Round after(List<String> bullets) {
    return new Round(
        PrSummaryGenerator.GAPS_HEADING
            + "\nThe PR description or its linked issue does not fully match the change:\n- "
            + String.join("\n- ", bullets)
            + "\n\n### Changes Overview\n",
        List.of());
  }

  private static Round naming(Finding... findings) {
    return after(List.of(findings).stream().map(PrSummaryGenerator::findingBullet).toList());
  }

  /** The bullets of {@code round} in a fixed order; the ribbon counts them one for one. */
  private static List<String> counted(Round round) {
    var bullets = bullets(round.posted());
    assertEquals(bullets.size(), ribbonCount(round.posted()), round.posted());
    return bullets.stream().sorted().toList();
  }

  private static List<String> sorted(String... bullets) {
    return List.of(bullets).stream().sorted().toList();
  }

  @Test
  void aVerdictCitingARangeOfLinesIsNotPointedAtAFindingInsideIt() {
    var note = "nothing in upload.py lines 1-400 checks the size";
    var expected =
        sorted(
            line(9, SIZE, note),
            PrSummaryGenerator.findingBullet(RETRIES),
            PrSummaryGenerator.findingBullet(TIMEOUT));

    // Two findings sit on a line inside the range; whichever comes first, each keeps its bullet
    // and the verdict keeps its evidence.
    for (var findings : List.of(List.of(RETRIES, TIMEOUT), List.of(TIMEOUT, RETRIES))) {
      var round =
          naming(RETRIES, TIMEOUT)
              .next(List.of(), findings, ISSUE_9, UPLOAD_PR, List.of(unmet(SIZE, note)));
      assertEquals(expected, counted(round), round.posted());
    }
  }

  @Test
  void aVerdictCitingAFindingsLineKeepsItsEvidenceBesideTheFindingsBullet() {
    var note = "upload.py:120 reads the whole body before any size check";

    var round =
        naming(RETRIES)
            .next(
                List.of(),
                List.of(RETRIES),
                ISSUE_9,
                UPLOAD_PR,
                List.of(unmet(SIZE, note), unmet(TYPE, note)));

    // One finding is never the stand-in for two criteria either.
    assertEquals(
        sorted(line(9, SIZE, note), line(9, TYPE, note), PrSummaryGenerator.findingBullet(RETRIES)),
        counted(round),
        round.posted());
  }

  @Test
  void theSummaryOf301KeepsTheVerdictsEvidenceBesideTheFindingItRestates() {
    // angular #301: accepted as two bullets. The line an earlier version posted is a gap; it
    // repeats the record's criterion and gives way to the record's line.
    var round =
        after(List.of(PAGES_CARRIED, PrSummaryGenerator.findingBullet(Round20Findings.FETCH_ALL)))
            .next(
                List.of(),
                List.of(Round20Findings.FETCH_ALL),
                ISSUE_284,
                "",
                List.of(unmet(PAGES_CRITERION, PAGES_NOTE)));

    assertEquals(
        sorted(
            line(284, PAGES_CRITERION, PAGES_NOTE),
            PrSummaryGenerator.findingBullet(Round20Findings.FETCH_ALL)),
        counted(round),
        round.posted());
  }

  @Test
  void theSummaryOf305ListsTheVerdictsLineBesideTheFindingEveryRound() {
    var criterion = "A member can see their 1-based position in the queue for a tool.";
    var issue =
        issue(
            289,
            "Tool library waitlist",
            "Members can join the waitlist for a tool listed in the catalog, and blocked members"
                + " are refused.",
            criterion,
            "When a tool is returned, the first member in line is emailed and their entry is"
                + " marked as offered.",
            "A member with 3 or more active waitlist entries is rejected with a 409 when joining"
                + " another.");
    var note =
        "position() returns the enumerate index starting at 0 (python/toollib/waitlist.py:34"
            + " return idx) while its docstring promises 1-based; CI already failed"
            + " test_position_is_one_based on this.";
    var findings = List.of(Round20Findings.EMAILS, Round20Findings.POSITION);
    var expected =
        sorted(
            line(289, criterion, note), PrSummaryGenerator.findingBullet(Round20Findings.POSITION));

    // python #305: accepted as two bullets, on the round the verdict is given and on the next.
    // The finding cites the issue but shares as many words with another criterion, so it takes
    // no criterion's line; whether it and the verdict say one thing is a judgement on words.
    var first = Round.NONE.next(List.of(), findings, issue, "", List.of(unmet(criterion, note)));
    assertEquals(expected, counted(first), first.posted());
    var second = first.next(List.of(), findings, issue, "", List.of());
    assertEquals(expected, counted(second), second.posted());
  }

  @Test
  void criteriaThatDifferOnlyByANumberAreTwoGaps() {
    var small = "Batches larger than 500 rows are rejected with HTTP 413";
    var large = "Batches larger than 5000 rows are rejected with HTTP 400";
    var issue = issue(12, "Batch import", small, large);
    var expected = sorted(line(12, small, "no row count check"), line(12, large, "no cap at all"));

    for (var verdicts :
        List.of(
            List.of(unmet(small, "no row count check"), unmet(large, "no cap at all")),
            List.of(unmet(large, "no cap at all"), unmet(small, "no row count check")))) {
      var round = Round.NONE.next(List.of(), List.of(), issue, "", verdicts);
      assertEquals(expected, counted(round), round.posted());
      var later = round.next(List.of(), List.of(), issue, "", List.of());
      assertEquals(expected, counted(later), later.posted());
    }
  }

  @Test
  void aGapAboutSomethingElseInTheIssueDoesNotStandForACriterionItSharesWordsWith() {
    // The gap is about the issue's body; "larger" and "MB" are also the size criterion's words.
    var body =
        "Linked issue #9: files larger than a few MB from blocked accounts are refused before any"
            + " byte is stored — the handler never looks the account up.";
    var note = "upload.py reads the whole body with no size check";

    var round =
        Round.NONE.next(List.of(body), List.of(), ISSUE_9, UPLOAD_PR, List.of(unmet(SIZE, note)));

    assertEquals(sorted(body, line(9, SIZE, note)), counted(round), round.posted());
  }

  private static final String EXPIRY_422 =
      "Registration rejects any unit whose expiry is more than 42 days after its collection time"
          + " with HTTP 422";

  /** ThrillhouseBot-test#291, the issue #293 is linked to. */
  private static final String ISSUE_291 =
      issue(
          291,
          "Blood bank unit expiry tracker",
          "Units can be registered over HTTP and a duplicate unit id is not registered twice",
          "A scheduled sweep removes expired units and alerts the duty officer",
          "Units expiring within a configurable warning window can be listed",
          EXPIRY_422);

  @Test
  void theSummaryOf293ListsTheCriterionOnceWhenAGapQuotesItWithoutTheLinkedIssueOpening() {
    // #1770: round 22 listed the gap and the record's line for the one criterion.
    var gap =
        "The description and issue list no behavior for the acceptance criterion that \""
            + EXPIRY_422
            + "\"; no changed file declares a validation returning HTTP 422.";
    var note = "register() stores the unit without comparing its expiry to its collection time";

    var round =
        Round.NONE.next(List.of(gap), List.of(), ISSUE_291, "", List.of(unmet(EXPIRY_422, note)));

    assertEquals(List.of(line(291, EXPIRY_422, note)), counted(round), round.posted());
  }

  private static final String SNOOZE =
      "Staff can snooze a reminder for 1 to 14 days; snooze requests longer than 14 days are"
          + " rejected with a validation error";

  /** The #301 gap carried from round 21 (#1770): the criterion quoted up to its semicolon. */
  private static final String SNOOZE_GAP =
      "Linked issue #284: \"Staff can snooze a reminder for 1 to 14 days\" — no changed file"
          + " declares any snooze handling or validation.";

  @Test
  void theSummaryOf301ListsTheSnoozeCriterionOnceWhetherItsGapIsFreshOrCarried() {
    var note = "no changed file reads a snooze length";
    var expected = List.of(line(284, SNOOZE, note));

    var fresh =
        Round.NONE.next(
            List.of(SNOOZE_GAP), List.of(), ISSUE_284, "", List.of(unmet(SNOOZE, note)));
    assertEquals(expected, counted(fresh), fresh.posted());
    var carried =
        after(List.of(SNOOZE_GAP))
            .next(List.of(), List.of(), ISSUE_284, "", List.of(unmet(SNOOZE, note)));
    assertEquals(expected, counted(carried), carried.posted());
  }

  /** ThrillhouseBot-test#288, the issue #299 is linked to. */
  private static final String ISSUE_288 =
      issue(
              288,
              "Conference talk proposal review service",
              "Reviewers can submit a score for a proposal and the service reports the mean score"
                  + " per proposal",
              "The service returns the top N ranked proposals for a track",
              "Proposals are imported from the CFP API across all result pages",
              "A reviewer cannot score a proposal they authored; the attempt is rejected with a"
                  + " conflict-of-interest error")
          + "Issue body:\nReviewers score submitted talk proposals, the service ranks them per"
          + " track, and organisers export a track's accepted talks and notify speakers.\n";

  @Test
  void theSummaryOf299ListsTheNotificationGapOnceWhenOneCopySaysUnnotified() {
    var unnotified =
        "Linked issue #288: \"organisers export a track's accepted talks and notify speakers\" —"
            + " decide() notifies only the first accepted proposal's speaker, leaving other"
            + " speakers of an accepted track unnotified.";
    var notNotified =
        "Linked issue #288: \"organisers ... notify speakers\" — decide() notifies only the first"
            + " accepted proposal's speaker, so other speakers of an accepted track are not"
            + " notified.";

    var round =
        Round.NONE.next(List.of(unnotified, notNotified), List.of(), ISSUE_288, "", List.of());

    assertEquals(1, counted(round).size(), round.posted());
    assertEquals(1, holding(counted(round), "unnotified"), round.posted());
  }

  @Test
  void theSummaryOf302KeepsTheParaphraseAndTheVerdictOfTheRiderLimit() {
    // c #302: accepted as two bullets. The gap's wording is not the criterion's, nor its opening
    // words, and it lacks the criterion's number: whether it means this criterion is a judgement
    // on words, which nothing here makes (CriterionText.ofGap).
    var round =
        Round.NONE.next(
            List.of(RIDER_LIMIT_PARAPHRASE),
            List.of(),
            ISSUE_282,
            "",
            List.of(unmet(RIDER_LIMIT, RIDER_LIMIT_NOTE)));

    assertEquals(
        sorted(RIDER_LIMIT_PARAPHRASE, line(282, RIDER_LIMIT, RIDER_LIMIT_NOTE)),
        counted(round),
        round.posted());
  }

  @Test
  void theBulletsDoNotDependOnTheOrderOfGapsFindingsOrVerdicts() {
    var gaps =
        List.of(
            "Linked issue #9: files larger than a few MB from blocked accounts are refused"
                + " before any byte is stored — the handler never looks the account up.",
            "Linked issue #9: " + TYPE + " — the summary call's own line on the type check.",
            "The description says uploads are resumable; nothing stores an offset.");
    var findings = List.of(RETRIES, TIMEOUT);
    var verdicts =
        List.of(
            unmet(SIZE, "upload.py:77 reads it all"),
            unmet(TYPE, "upload.py:60 trusts it"),
            unmet(SIZE, "a second batch found the same"));
    List<String> expected = null;
    var random = new Random(20);

    for (var round = 0; round < 40; round++) {
      var someGaps = new ArrayList<>(gaps);
      var someFindings = new ArrayList<>(findings);
      Collections.shuffle(someGaps, random);
      Collections.shuffle(someFindings, random);
      var rendered =
          naming(RETRIES, TIMEOUT).next(someGaps, someFindings, ISSUE_9, UPLOAD_PR, verdicts);
      var bullets = counted(rendered);
      expected = expected == null ? bullets : expected;
      assertEquals(expected, bullets, rendered.posted());
    }
    // Two gaps (the one repeating the type criterion gives way), two records, two findings.
    assertEquals(6, expected.size(), expected.toString());
  }

  @Test
  void aFindingNamedInTheSectionStaysNamedRoundAfterRound() {
    // #1074: a finding the round before named is named again while it is open.
    var note = "upload.py:120 reads the whole body before any size check";
    var expected = sorted(line(9, SIZE, note), PrSummaryGenerator.findingBullet(RETRIES));

    var round =
        naming(RETRIES)
            .next(List.of(), List.of(RETRIES), ISSUE_9, UPLOAD_PR, List.of(unmet(SIZE, note)));
    assertEquals(expected, counted(round), round.posted());
    for (var later = 0; later < 3; later++) {
      round = round.next(List.of(), List.of(RETRIES), ISSUE_9, UPLOAD_PR, List.of());
      assertEquals(expected, counted(round), round.posted());
    }
  }

  @Test
  void aCriterionAndTheFindingCitingItAreOneBulletWhicheverCameFirst() {
    var limit =
        new Finding(
            RiskLevel.HIGH,
            "upload.py",
            40,
            "Uploads larger than 10 MB are stored, not rejected with HTTP 413",
            "The linked issue's acceptance criterion asks for a 413 on uploads larger than 10 MB;"
                + " the handler stores any size.",
            null,
            null);
    var verdict = List.of(unmet(SIZE, "upload.py:40 has no size check"));
    var pointing =
        List.of(
            "Linked issue #9: "
                + SIZE
                + LinkedIssueCriteria.FINDING_SEPARATOR
                + PrSummaryGenerator.findingReference(limit)
                + ReadBackMarkers.GAP_CRITERION_FINDING);

    // Both in the first round.
    var together = Round.NONE.next(List.of(), List.of(limit), ISSUE_9, UPLOAD_PR, verdict);
    assertEquals(pointing, counted(together), together.posted());

    // The record first, the finding a round later.
    var recordFirst =
        Round.NONE
            .next(List.of(), List.of(), ISSUE_9, UPLOAD_PR, verdict)
            .next(List.of(), List.of(limit), ISSUE_9, UPLOAD_PR, List.of());
    assertEquals(pointing, counted(recordFirst), recordFirst.posted());

    // The finding first, the verdict a round later.
    var findingFirst =
        Round.NONE
            .next(List.of(), List.of(limit), ISSUE_9, UPLOAD_PR, List.of())
            .next(List.of(), List.of(limit), ISSUE_9, UPLOAD_PR, verdict);
    assertEquals(pointing, counted(findingFirst), findingFirst.posted());

    // Once the finding is closed the record's line is back, since the criterion is still unmet.
    var closed = findingFirst.next(List.of(), List.of(), ISSUE_9, UPLOAD_PR, List.of());
    assertEquals(
        List.of(line(9, SIZE, "upload.py:40 has no size check")), counted(closed), closed.posted());
  }

  @Test
  void aGapAndTheFindingItSharesWordsWithStayTwoBulletsAfterAnEarlierDescriptionMatch() {
    // go #304: accepted as two bullets, as before. The gap shares three words in a row with the
    // SQL injection finding's description, which comes first and which the section does not
    // name, so the gap is not given to the audit-log finding it also restates.
    var round =
        Round.NONE.next(
            List.of(AUDIT_GAP),
            List.of(
                Round20Findings.SQL_INJECTION,
                Round20Findings.VEHICLE_LENGTH,
                Round20Findings.AUDIT_LOG),
            "",
            GO_304,
            List.of());

    assertEquals(
        sorted(AUDIT_GAP, PrSummaryGenerator.findingBullet(Round20Findings.AUDIT_LOG)),
        counted(round),
        round.posted());
  }
}
