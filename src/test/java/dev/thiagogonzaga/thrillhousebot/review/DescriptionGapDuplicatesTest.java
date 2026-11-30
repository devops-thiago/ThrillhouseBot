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
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.nextRound;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.render;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.ribbonCount;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient.IssueComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Two bullets of Description vs. Implementation become one only when they are the same line of the
 * bot's own: two records of one criterion a review call judged unmet. Words two bullets share, or a
 * line of code both cite, never make them one: a gap, its evidence or a finding's bullet lost to a
 * wrong match is worse than a gap listed twice. The ribbon's "Description gaps N" counts the
 * bullets shown, whatever they are.
 */
class DescriptionGapDuplicatesTest {

  private static final BotIdentity BOT = BotIdentity.of("thrillhousebot[bot]");

  private static final String SIZE = "Uploads larger than 10 MB are rejected with HTTP 413";

  private static final String TYPE =
      "Uploads with an unknown content type are rejected with HTTP 415";

  private static final String ISSUE_9 =
      issue(9, "Upload service", SIZE, TYPE, "Each upload is stored once under its checksum");

  private static final Finding RETRIES =
      new Finding(
          RiskLevel.HIGH,
          "upload.py",
          120,
          "PR description claims retries but none exist",
          "The PR description states uploads are retried three times; no retry loop exists.",
          null,
          null);

  private static final Finding TIMEOUT =
      new Finding(
          RiskLevel.MEDIUM,
          "upload.py",
          120,
          "PR description claims a 30-second timeout but none is set",
          "The PR description states a timeout; the client is built without one.",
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

  private static String line(int issue, String criterion, String evidence) {
    return "Linked issue #" + issue + ": " + criterion + " — unmet: " + evidence;
  }

  /** Sources whose previous round named {@code listed} in the section, so this one does too. */
  private static PrSummaryGenerator.DescriptionSources sources(
      String prText,
      String issue,
      List<Finding> listed,
      ReviewResponse.CriterionVerdict... verdicts) {
    return new PrSummaryGenerator.DescriptionSources(
        prText,
        Set.copyOf(listed.stream().map(PrSummaryGenerator::findingReference).toList()),
        issue,
        BaseCodeCitations.NONE,
        List.of(verdicts));
  }

  /** The bullets of {@code rendered} in a fixed order; the ribbon counts them one for one. */
  private static List<String> counted(String rendered) {
    var bullets = bullets(rendered);
    assertEquals(bullets.size(), ribbonCount(rendered), rendered);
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
      var rendered = render(List.of(), findings, sources("", ISSUE_9, findings, unmet(SIZE, note)));
      assertEquals(expected, counted(rendered), rendered);
    }
  }

  @Test
  void aVerdictCitingAFindingsLineKeepsItsEvidenceBesideTheFindingsBullet() {
    var note = "upload.py:120 reads the whole body before any size check";

    var rendered =
        render(
            List.of(),
            List.of(RETRIES),
            sources("", ISSUE_9, List.of(RETRIES), unmet(SIZE, note), unmet(TYPE, note)));

    // One finding is never the stand-in for two criteria either.
    assertEquals(
        sorted(line(9, SIZE, note), line(9, TYPE, note), PrSummaryGenerator.findingBullet(RETRIES)),
        counted(rendered),
        rendered);
  }

  @Test
  void theSummaryOf301KeepsTheVerdictsEvidenceBesideTheFindingItRestates() {
    // angular #301: accepted as two bullets. The carried line is this round's own record, so the
    // new verdict rewrites it; it is not folded onto the finding and then added again.
    var rendered =
        render(
            List.of(PAGES_CARRIED),
            List.of(Round20Findings.FETCH_ALL),
            sources(
                "",
                ISSUE_284,
                List.of(Round20Findings.FETCH_ALL),
                unmet(PAGES_CRITERION, PAGES_NOTE)));

    assertEquals(
        sorted(
            line(284, PAGES_CRITERION, PAGES_NOTE),
            PrSummaryGenerator.findingBullet(Round20Findings.FETCH_ALL)),
        counted(rendered),
        rendered);
  }

  @Test
  void criteriaThatDifferOnlyByANumberAreTwoGaps() {
    var small = "Batches larger than 500 rows are rejected with HTTP 413";
    var large = "Batches larger than 5000 rows are rejected with HTTP 400";
    var issue = issue(12, "Batch import", small, large);
    var expected = sorted(line(12, small, "no row count check"), line(12, large, "no cap at all"));

    // Judged this round, in either order.
    for (var verdicts :
        List.of(
            List.of(unmet(small, "no row count check"), unmet(large, "no cap at all")),
            List.of(unmet(large, "no cap at all"), unmet(small, "no row count check")))) {
      var sources =
          new PrSummaryGenerator.DescriptionSources(
              "", Set.of(), issue, BaseCodeCitations.NONE, verdicts);
      var rendered = render(List.of(), List.of(), sources);
      assertEquals(expected, counted(rendered), rendered);
    }

    // And read back from the round before, in either order.
    for (var carried : List.of(expected, expected.reversed())) {
      var rendered = render(carried, List.of(), sources("", issue, List.of()));
      assertEquals(expected, counted(rendered), rendered);
    }
  }

  @Test
  void aGapAboutSomethingElseInTheIssueDoesNotStandForACriterionItSharesWordsWith() {
    // The gap is about the issue's body; "larger" and "MB" are also the size criterion's words.
    var body =
        "Linked issue #9: files larger than a few MB from blocked accounts are refused before any"
            + " byte is stored — the handler never looks the account up.";
    var note = "upload.py reads the whole body with no size check";

    for (var gaps :
        List.of(List.of(body), List.of(body, RIDER_LIMIT_PARAPHRASE.replace("282", "9")))) {
      var rendered = render(gaps, List.of(), sources("", ISSUE_9, List.of(), unmet(SIZE, note)));
      var expected = new ArrayList<>(gaps);
      expected.add(line(9, SIZE, note));
      assertEquals(expected.stream().sorted().toList(), counted(rendered), rendered);
    }
  }

  @Test
  void theSummaryOf302KeepsTheParaphraseAndTheVerdictOfTheRiderLimit() {
    // c #302: accepted as two bullets. Whether the summary call's wording means this criterion
    // is a judgement on words.
    var rendered =
        render(
            List.of(RIDER_LIMIT_PARAPHRASE),
            List.of(),
            sources("", ISSUE_282, List.of(), unmet(RIDER_LIMIT, RIDER_LIMIT_NOTE)));

    assertEquals(
        sorted(RIDER_LIMIT_PARAPHRASE, line(282, RIDER_LIMIT, RIDER_LIMIT_NOTE)),
        counted(rendered),
        rendered);
  }

  @Test
  void theSummaryOf305KeepsTheVerdictsLineBesideTheFindingOnceTheLineIsCarried() {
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

    // python #305: accepted as two bullets, on the round the verdict is given and on the next,
    // when its line is read back. Whether the two say one thing is a judgement on words.
    var fresh = render(List.of(), findings, sources("", issue, List.of(), unmet(criterion, note)));
    assertEquals(expected, counted(fresh), fresh);

    var carried =
        render(
            List.of(
                line(289, criterion, "python/toollib/waitlist.py:34 returns the 0-based index")),
            findings,
            sources("", issue, List.of(Round20Findings.POSITION), unmet(criterion, note)));
    assertEquals(expected, counted(carried), carried);
  }

  /** A guard: it holds before and after, and keeps a later change from breaking it. */
  @Test
  void aGapCitingAListedFindingsLineIsNeverTakenOutWithNothingInItsPlace() {
    var citing =
        "Linked issue #9: uploads over the limit are turned away — upload.py:120 never compares"
            + " the length with a limit.";
    var other = "Linked issue #9: HTTP 413 — no handler answers 413.";
    var expected = sorted(citing, other, PrSummaryGenerator.findingBullet(RETRIES));

    for (var gaps : List.of(List.of(citing, other), List.of(other, citing))) {
      var rendered = render(gaps, List.of(RETRIES), sources("", ISSUE_9, List.of(RETRIES)));
      assertEquals(expected, counted(rendered), rendered);
    }
  }

  @Test
  void twoRecordsOfOneCriterionAreOneBulletWhicheverComesFirst() {
    var earlier =
        "Linked issue #9: " + SIZE + " — the review of the diff found it unmet: no check in v1";
    var later = line(9, SIZE, "upload.py:40 has no size check");

    // The line in the words the bot writes now stays; the other criterion's line is untouched.
    var other = line(9, TYPE, "upload.py:40 has no size check");
    for (var gaps : List.of(List.of(earlier, later, other), List.of(other, later, earlier))) {
      var rendered = render(gaps, List.of(), sources("", ISSUE_9, List.of()));
      assertEquals(sorted(later, other), counted(rendered), rendered);
    }
  }

  @Test
  void theBulletsDoNotDependOnTheOrderOfGapsFindingsOrVerdicts() {
    var gaps =
        List.of(
            "Linked issue #9: uploads from blocked accounts are rejected before any byte is"
                + " stored — the handler never looks the account up.",
            "Linked issue #9: uploads over the limit are turned away — upload.py:120 never"
                + " compares the length with a limit.",
            line(9, TYPE, "upload.py:60 trusts the header"),
            "Linked issue #9: " + SIZE + " — the review of the diff found it unmet: no check",
            "The description says uploads are resumable; nothing stores an offset.");
    var findings = List.of(RETRIES, TIMEOUT);
    var verdicts =
        List.of(unmet(SIZE, "upload.py:77 reads it all"), unmet(TYPE, "upload.py:60 trusts it"));
    List<String> expected = null;
    var random = new Random(20);

    for (var round = 0; round < 40; round++) {
      var someGaps = new ArrayList<>(gaps);
      var someFindings = new ArrayList<>(findings);
      var someVerdicts = new ArrayList<>(verdicts);
      Collections.shuffle(someGaps, random);
      Collections.shuffle(someFindings, random);
      Collections.shuffle(someVerdicts, random);
      var rendered =
          render(
              someGaps,
              someFindings,
              sources(
                  "",
                  ISSUE_9,
                  findings,
                  someVerdicts.toArray(ReviewResponse.CriterionVerdict[]::new)));
      var bullets = counted(rendered);
      expected = expected == null ? bullets : expected;
      assertEquals(expected, bullets, rendered);
    }
    assertEquals(7, expected.size(), expected.toString());
  }

  @Test
  void aFindingNamedInTheSectionStaysNamedRoundAfterRound() {
    // #1074: a finding the round before named is named again while it is open. A verdict citing
    // its line used to take its bullet, and the round after found nothing to name it by.
    var note = "upload.py:120 reads the whole body before any size check";
    var expected = sorted(line(9, SIZE, note), PrSummaryGenerator.findingBullet(RETRIES));
    var rendered =
        render(
            List.of(), List.of(RETRIES), sources("", ISSUE_9, List.of(RETRIES), unmet(SIZE, note)));
    assertEquals(expected, counted(rendered), rendered);

    for (var round = 0; round < 3; round++) {
      var comment =
          new IssueComment(
              rendered, new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"));
      var named = DescriptionGapCarryover.previousFindingReferences(List.of(comment), BOT);
      rendered =
          render(
              nextRound(rendered, ISSUE_9, ""),
              List.of(RETRIES),
              new PrSummaryGenerator.DescriptionSources("", named, ISSUE_9));
      assertEquals(expected, counted(rendered), rendered);
    }
  }

  @Test
  void aGapAndTheFindingItSharesWordsWithStayTwoBulletsAfterAnEarlierDescriptionMatch() {
    // go #304: accepted as two bullets, as before. The gap shares three words in a row with the
    // SQL injection finding's description, which comes first and which the section does not
    // name, so the gap is not given to the audit-log finding it also restates.
    var rendered =
        render(
            List.of(AUDIT_GAP),
            List.of(
                Round20Findings.SQL_INJECTION,
                Round20Findings.VEHICLE_LENGTH,
                Round20Findings.AUDIT_LOG),
            new PrSummaryGenerator.DescriptionSources(GO_304, Set.of()));

    assertEquals(
        sorted(AUDIT_GAP, PrSummaryGenerator.findingBullet(Round20Findings.AUDIT_LOG)),
        counted(rendered),
        rendered);
  }
}
