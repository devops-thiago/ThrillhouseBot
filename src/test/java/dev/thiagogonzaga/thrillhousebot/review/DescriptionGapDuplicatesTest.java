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
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.render;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.ribbonCount;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * One gap, one bullet, and the ribbon's "Description gaps N" counts the bullets shown. Two bullets
 * state the same gap when they name the same criterion of the linked issue, when one names a
 * criterion and its evidence reports the finding the other names, or when one restates the title of
 * the finding the other names. The cases are the summaries of corpus round 20 that listed a gap two
 * or three times.
 */
class DescriptionGapDuplicatesTest {

  private static final String POSITION_CRITERION =
      "A member can see their 1-based position in the queue for a tool.";

  private static final String ENTRY_CAP_CRITERION =
      "A member with 3 or more active waitlist entries is rejected with a 409 when joining"
          + " another.";

  /** ThrillhouseBot-test#289, the issue #305 is linked to. */
  private static final String ISSUE_289 =
      issue(
          289,
          "Tool library waitlist",
          "Members can join the waitlist for a tool listed in the catalog, and blocked members"
              + " are refused.",
          POSITION_CRITERION,
          "When a tool is returned, the first member in line is emailed and their entry is marked"
              + " as offered.",
          ENTRY_CAP_CRITERION);

  /** The two #305 verdicts' evidence, from summary 6324350796. */
  private static final String POSITION_NOTE =
      "position() returns the enumerate index starting at 0 (python/toollib/waitlist.py:34"
          + " return idx) while its docstring promises 1-based; CI already failed"
          + " test_position_is_one_based on this.";

  private static final String ENTRY_CAP_NOTE =
      "join() (python/toollib/waitlist.py:22-27) counts none of the member's active entries and"
          + " raises no 409; nothing in the diff enforces the three-entry limit.";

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

  private static final String DOCK_LOCK =
      "Locks a dock for 10 minutes after 3 consecutive failed code entries";

  /** ThrillhouseBot-test#282, the issue #302 is linked to. */
  private static final String ISSUE_282 =
      issue(
          282,
          "Bike-share dock unlock code dispenser",
          "Issues a numeric one-time unlock code for an occupied, unreserved dock at a configured"
              + " station and sends it to the rider by SMS",
          RIDER_LIMIT,
          DOCK_LOCK,
          "Refuses requests for stations that are not in the configured station list");

  /** The first two bullets of summary 6315288516 (#302). */
  private static final String DOCK_LOCK_GAP =
      "Linked issue #282: 'Locks a dock for 10 minutes after 3 consecutive failed code entries'"
          + " — no changed file declares failed-entry counting or a timed dock lock.";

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

  /** ThrillhouseBot-test#296's PR text (rust). */
  private static final String RUST_296 =
      """
      Title: feat(rust): add rail track temperature alert ingester
      Description:
      Adds a small Rust service that ingests CSV track temperature readings \
      (`sensor_id,zone,temp_c,epoch`), smooths each reading against the sensor's recent history, \
      and sends Warning and Critical alerts to the on-call webhook.

      - Malformed lines are skipped, stale readings are dropped, and repeats of the same sensor \
      and epoch are collapsed.
      - Alerts are retried up to 3 times with exponential backoff when the webhook is unavailable.
      - Repeat alerts for a sensor are suppressed during a cooldown window.
      - Settings are read from environment variables and documented in `docs/CONFIG-RUST.md`.
      - Includes a Dockerfile, a `rust-ci` workflow and unit tests.

      Closes #287
      """;

  /** The first bullet of summary 6315204085 (#296). */
  private static final String WEBHOOK_GAP =
      "The description says Warning and Critical alerts are sent \"to the on-call webhook\"; the"
          + " sink is hardwired to a placeholder example domain and no finding or declared code"
          + " shows alerts are actually delivered.";

  private static ReviewResponse.CriterionVerdict unmet(String criterion, String note) {
    return new ReviewResponse.CriterionVerdict(criterion, "unmet", note);
  }

  private static PrSummaryGenerator.DescriptionSources sources(
      String prText, String issue, ReviewResponse.CriterionVerdict... verdicts) {
    return new PrSummaryGenerator.DescriptionSources(
        prText, Set.of(), issue, BaseCodeCitations.NONE, List.of(verdicts));
  }

  /** The bullets of {@code rendered}, which the ribbon must count one for one. */
  private static List<String> counted(String rendered) {
    var bullets = bullets(rendered);
    assertEquals(bullets.size(), ribbonCount(rendered), rendered);
    return bullets;
  }

  private static String pointingAt(String criterionLead, Finding finding) {
    return criterionLead
        + LinkedIssueCriteria.FINDING_SEPARATOR
        + PrSummaryGenerator.findingReference(finding);
  }

  @Test
  void aCriterionWhoseEvidenceNamesAFindingsFileAndRestatesItPointsAtTheFinding() {
    // angular #301: the line carried from the round before folds onto the finding, and this
    // round's verdict used to add the line again next to the finding's own bullet.
    var rendered =
        render(
            List.of(PAGES_CARRIED),
            List.of(Round20Findings.FETCH_ALL),
            sources("", ISSUE_284, unmet(PAGES_CRITERION, PAGES_NOTE)));

    var bullets = counted(rendered);
    assertEquals(1, bullets.size(), rendered);
    assertTrue(
        bullets
            .getFirst()
            .startsWith(
                pointingAt("Linked issue #284: " + PAGES_CRITERION, Round20Findings.FETCH_ALL)),
        rendered);
  }

  @Test
  void aCriterionWhoseEvidenceCitesAFindingsLinePointsAtTheFinding() {
    // python #305, with the finding as its title alone: the evidence cites waitlist.py:34.
    var position = queuePlace("Queue place is off by one");
    // The round before named the finding in the section, so this round lists it again.
    var rendered =
        render(
            List.of(),
            List.of(Round20Findings.EMAILS, position),
            new PrSummaryGenerator.DescriptionSources(
                "",
                Set.of(PrSummaryGenerator.findingReference(position)),
                ISSUE_289,
                BaseCodeCitations.NONE,
                List.of(
                    unmet(POSITION_CRITERION, POSITION_NOTE),
                    unmet(ENTRY_CAP_CRITERION, ENTRY_CAP_NOTE))));

    var bullets = counted(rendered);
    assertEquals(1, holding(bullets, "Queue place is off by one"), rendered);
    assertEquals(1, holding(bullets, POSITION_CRITERION), rendered);
    assertTrue(
        bullets.contains(
            pointingAt("Linked issue #289: " + POSITION_CRITERION, position)
                + ReadBackMarkers.GAP_CRITERION_FINDING),
        rendered);
  }

  @Test
  void theSummaryOf305ListsThePositionGapOnce() {
    var rendered =
        render(
            List.of(),
            List.of(Round20Findings.EMAILS, Round20Findings.POSITION),
            sources(
                "",
                ISSUE_289,
                unmet(POSITION_CRITERION, POSITION_NOTE),
                unmet(ENTRY_CAP_CRITERION, ENTRY_CAP_NOTE)));

    var bullets = counted(rendered);
    assertEquals(1, holding(bullets, "position() returns a 0-based index"), rendered);
    assertEquals(1, holding(bullets, POSITION_CRITERION), rendered);
  }

  @Test
  void aCriterionWhoseEvidenceNamesTheFileOfAnotherDefectKeepsItsOwnLine() {
    // python #305: the entry-cap verdict cites waitlist.py:22-27; the findings in that file are
    // on other lines and say other things.
    var rendered =
        render(
            List.of(),
            List.of(Round20Findings.EMAILS, Round20Findings.POSITION),
            sources("", ISSUE_289, unmet(ENTRY_CAP_CRITERION, ENTRY_CAP_NOTE)));

    var line =
        counted(rendered).stream()
            .filter(bullet -> bullet.contains(ENTRY_CAP_CRITERION))
            .findFirst()
            .orElseThrow();
    assertFalse(LinkedIssueCriteria.pointsAtFinding(line), rendered);
    assertTrue(line.endsWith("nothing in the diff enforces the three-entry limit."), rendered);
  }

  @Test
  void aCriterionIsNotPointedAtAFindingOnAnotherLineOfTheFileItsEvidenceNames() {
    // c #302: the verdict cites dock.c:63; the 24-byte finding sits on dock.c:72, the off-by-one
    // on dock.c:64, and neither title is what the evidence says.
    var rendered =
        render(
            List.of(),
            List.of(Round20Findings.RIDER_NAME, Round20Findings.OFF_BY_ONE),
            sources("", ISSUE_282, unmet(RIDER_LIMIT, RIDER_LIMIT_NOTE)));

    var line = counted(rendered).getFirst();
    assertFalse(LinkedIssueCriteria.pointsAtFinding(line), rendered);
    assertTrue(line.endsWith("so the third code is issued"), rendered);
  }

  @Test
  void aFileOfTheSameNameInAnotherFolderIsNotTheFindingsFile() {
    var elsewhere =
        new Finding(
            RiskLevel.HIGH,
            "python/vendor/waitlist.py",
            34,
            "Vendored copy is stale",
            "The vendored module predates the fix.",
            null,
            null);
    // The section lists the finding, so only its file keeps the line from pointing at it.
    var rendered =
        render(
            List.of(),
            List.of(elsewhere),
            new PrSummaryGenerator.DescriptionSources(
                "",
                Set.of(PrSummaryGenerator.findingReference(elsewhere)),
                ISSUE_289,
                BaseCodeCitations.NONE,
                List.of(unmet(POSITION_CRITERION, POSITION_NOTE))));

    assertFalse(LinkedIssueCriteria.pointsAtFinding(counted(rendered).getFirst()), rendered);
  }

  @Test
  void aParaphrasedGapAndTheVerdictOfTheSameCriterionMakeOneBullet() {
    // c #302: the summary call's own wording of the rider limit, then the verdict's line.
    var rendered =
        render(
            List.of(DOCK_LOCK_GAP, RIDER_LIMIT_PARAPHRASE),
            List.of(),
            sources("", ISSUE_282, unmet(RIDER_LIMIT, RIDER_LIMIT_NOTE)));

    assertEquals(List.of(DOCK_LOCK_GAP, RIDER_LIMIT_PARAPHRASE), counted(rendered), rendered);
  }

  @Test
  void twoCarriedGapsOfOneCriterionMakeOneBulletTheOneCloserToTheCriterion() {
    // c #302 one round later: both bullets of summary 6315288516 are read back, the verdict's in
    // the words it is written in now.
    var verdictLine =
        "Linked issue #282: " + RIDER_LIMIT + " — unmet: c/src/dock.c:63 gates the limit";

    var rendered =
        render(
            List.of(DOCK_LOCK_GAP, RIDER_LIMIT_PARAPHRASE, verdictLine),
            List.of(),
            sources("", ISSUE_282));

    assertEquals(List.of(DOCK_LOCK_GAP, verdictLine), counted(rendered), rendered);

    // In the other order the first is already the closer one, and of two equals the first stays.
    assertEquals(
        List.of(verdictLine),
        counted(
            render(
                List.of(verdictLine, RIDER_LIMIT_PARAPHRASE), List.of(), sources("", ISSUE_282))));
    var again = "Linked issue #282: " + RIDER_LIMIT + " — the third request gets a code too.";
    assertEquals(
        List.of(verdictLine),
        counted(render(List.of(verdictLine, again), List.of(), sources("", ISSUE_282))));
  }

  @Test
  void aCarriedGapWhoseEvidenceCitesAListedFindingsLinePointsAtTheFinding() {
    // python #305: the line of summary 6324350796 as the round before wrote it, read back. Its
    // evidence cites the line of a finding the section lists, in words the title does not use.
    var carried =
        "Linked issue #289: "
            + POSITION_CRITERION
            + " — unmet: python/toollib/waitlist.py:34 returns the 0-based enumerate index";
    var position = queuePlace("Queue place is off by one");
    var sameLine = queuePlace("Docstring and code disagree");

    var rendered =
        render(
            List.of(carried),
            List.of(position, sameLine),
            new PrSummaryGenerator.DescriptionSources(
                "",
                Set.of(
                    PrSummaryGenerator.findingReference(position),
                    PrSummaryGenerator.findingReference(sameLine)),
                ISSUE_289));

    // The first finding on the cited line takes the line; the other keeps its own bullet.
    assertEquals(
        List.of(
            pointingAt("Linked issue #289: " + POSITION_CRITERION, position)
                + ReadBackMarkers.GAP_CRITERION_FINDING,
            PrSummaryGenerator.findingBullet(sameLine)),
        counted(rendered),
        rendered);
  }

  /** A finding on waitlist.py:34 whose words are not the verdict's. */
  private static Finding queuePlace(String title) {
    return new Finding(
        RiskLevel.HIGH,
        "python/toollib/waitlist.py",
        34,
        title,
        "The first joiner gets 0.",
        null,
        null);
  }

  @Test
  void aLinePointingAtAFindingIsLeftAsItIsAndStandsForItsCriterion() {
    // A gap already in that shape names its criterion, so the verdict adds no second line; the
    // finding is not one the section lists here, since it quotes nothing of the PR text.
    var pointing = pointingAt("Linked issue #282: " + RIDER_LIMIT, Round20Findings.OFF_BY_ONE);

    var rendered =
        render(
            List.of(pointing),
            List.of(Round20Findings.OFF_BY_ONE),
            sources(
                "Title: feat(c): add dock unlock code dispenser\nDescription:\nCloses #282",
                ISSUE_282,
                unmet(RIDER_LIMIT, RIDER_LIMIT_NOTE)));

    assertEquals(
        List.of(pointing + ReadBackMarkers.GAP_CRITERION_FINDING), counted(rendered), rendered);
  }

  @Test
  void gapsOfDifferentCriteriaAreNeverOneBullet() {
    // The paraphrase names the rider limit, so the dock lock's verdict still gets its line.
    var rendered =
        render(
            List.of(RIDER_LIMIT_PARAPHRASE),
            List.of(),
            sources("", ISSUE_282, unmet(DOCK_LOCK, "no failed-entry counter in c/src/dock.c")));

    var bullets = counted(rendered);
    assertEquals(2, bullets.size(), rendered);
    assertEquals(1, holding(bullets, DOCK_LOCK), rendered);

    // Two criteria that share most of their words ("… rejects … with 4xx") stay two bullets.
    var issue =
        issue(
            267,
            "Pharmacy prescription refill queue service",
            "`GET /history` rejects stores this instance is not configured for with 400",
            "`GET /refills/next` rejects a `limit` above 100 with 413");
    var history =
        "Linked issue #267: `GET /history` rejects stores this instance is not configured for"
            + " with 400 — handleHistory answers 200 for any store.";
    var limit =
        "Linked issue #267: `GET /refills/next` rejects a `limit` above 100 with 413 — a limit of"
            + " 500 is passed to the queue.";
    assertEquals(
        List.of(history, limit),
        counted(render(List.of(history, limit), List.of(), sources("", issue))));
  }

  @Test
  void aGapWordedLikeTwoCriteriaStandsForBothAsBefore() {
    // No criterion is the closest, so the gap names each one it shares half its words with, and
    // neither verdict adds a line beside it.
    var issue =
        issue(
            267,
            "Pharmacy prescription refill queue service",
            "`GET /history` rejects stores this instance is not configured for with 400",
            "`GET /refills/next` rejects a `limit` above 100 with 413");
    var gap = "Linked issue #267: GET rejects — neither endpoint turns a request down.";

    var rendered =
        render(
            List.of(gap),
            List.of(),
            sources(
                "",
                issue,
                unmet("`GET /refills/next` rejects a `limit` above 100 with 413", "no clamp"),
                unmet(
                    "`GET /history` rejects stores this instance is not configured for with 400",
                    "no store check")));

    assertEquals(List.of(gap), counted(rendered), rendered);
  }

  @Test
  void aGapSharingWordsWithTwoDescriptionsAndNoTitleFollowsTheFirst() {
    // Neither finding quotes the PR text, so the section names neither and the gap stays.
    var first = described("Holds are never persisted", "The audit log entry writer is unused.");
    var second = described("Sweep interval is fixed", "No audit log entry writer runs on sweep.");

    var rendered =
        render(
            List.of(
                "The description says decisions are logged; the audit log entry writer is dead."),
            List.of(first, second),
            sources(GO_304, ""));

    assertEquals(1, holding(counted(rendered), "audit log entry writer"), rendered);
  }

  private static Finding described(String title, String description) {
    return new Finding(RiskLevel.MEDIUM, "go/store.go", 20, title, description, null, null);
  }

  @Test
  void aParaphraseIsNotTiedToACriterionWhenTheIssueListsOnlySomeOfItsCriteria() {
    // The gap may state one of the criteria the section leaves out, so both bullets stay.
    var partial = ISSUE_282 + "- (2 more not shown)\n";

    var rendered =
        render(
            List.of(DOCK_LOCK_GAP, RIDER_LIMIT_PARAPHRASE),
            List.of(),
            sources(
                "",
                partial,
                unmet(RIDER_LIMIT, RIDER_LIMIT_NOTE),
                unmet(DOCK_LOCK, "no failed-entry counter in c/src/dock.c")));

    // The dock lock's own words still name it; the paraphrase names nothing listed.
    var bullets = counted(rendered);
    assertEquals(3, bullets.size(), rendered);
    assertEquals(List.of(DOCK_LOCK_GAP, RIDER_LIMIT_PARAPHRASE), bullets.subList(0, 2), rendered);
    assertTrue(bullets.getLast().startsWith("Linked issue #282: " + RIDER_LIMIT), rendered);
  }

  @Test
  void aGapRestatingTheTitleOfAFindingTheSectionNamesGivesWayToIt() {
    // go #304: the gap also shares three words in a row with the SQL injection finding's
    // description, which comes first and which the section does not name.
    var rendered =
        render(
            List.of(AUDIT_GAP),
            List.of(
                Round20Findings.SQL_INJECTION,
                Round20Findings.VEHICLE_LENGTH,
                Round20Findings.AUDIT_LOG),
            sources(GO_304, ""));

    assertEquals(
        List.of(PrSummaryGenerator.findingBullet(Round20Findings.AUDIT_LOG)),
        counted(rendered),
        rendered);

    // rust #296: the unauthenticated-endpoint finding's description comes first the same way.
    var rust =
        render(
            List.of(WEBHOOK_GAP),
            List.of(
                Round20Findings.UNAUTHENTICATED,
                Round20Findings.NEVER_DELIVERS,
                Round20Findings.HARDWIRED),
            sources(RUST_296, ""));

    var bullets = counted(rust);
    assertEquals(0, holding(bullets, "placeholder example domain"), rust);
    assertEquals(1, holding(bullets, Round20Findings.HARDWIRED.title()), rust);
  }

  @Test
  void aGapRestatingTheTitleOfAFindingTheSectionDoesNotNameStays() {
    // The first title the gap restates is the finding's the section leaves out (#1205): the gap
    // is then the only place its claim is listed, whatever a later finding's title shares.
    var unnamedFirst =
        new Finding(
            RiskLevel.MEDIUM,
            "rust/src/sink.rs",
            12,
            "Sink URL is hardwired to a placeholder example domain in every build",
            "The URL is a literal.",
            null,
            null);

    var rendered =
        render(
            List.of(WEBHOOK_GAP),
            List.of(unnamedFirst, Round20Findings.HARDWIRED),
            sources(RUST_296, ""));

    assertEquals(1, holding(counted(rendered), "placeholder example domain"), rendered);
  }
}
