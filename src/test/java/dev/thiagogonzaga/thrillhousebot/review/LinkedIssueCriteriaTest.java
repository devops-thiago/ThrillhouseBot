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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.AbstractList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The linked issue and its unmet criterion, always named in the summary (#1093). */
class LinkedIssueCriteriaTest {

  /** ThrillhouseBot-test#267, as the linked-issue section renders it. */
  private static final String ISSUE_267 =
      """
      Issues this pull request is linked to: #267

      ### Issue #267: Pharmacy prescription refill queue service
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] `POST /refills` queues a refill request and responds 409 when the same Rx number is already pending
      - [ ] Prescriptions enrolled via `POST /auto-refill` are queued by a scheduled job once they come due, on the interval configured by `AUTO_REFILL_INTERVAL`
      - [ ] `GET /history` rejects stores this instance is not configured for with 400
      - [ ] `GET /refills/next` rejects a `limit` above 100 with 413
      """;

  private static final String CRITERION_267_4 =
      "`GET /refills/next` rejects a `limit` above 100 with 413";

  /** ThrillhouseBot-test#256. */
  private static final String ISSUE_256 =
      """
      Issues this pull request is linked to: #256

      ### Issue #256: Community garden plot waitlist
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] `POST /signup` adds an applicant and returns their place in line
      - [ ] Bulk import of the council's yearly export skips repeat sign-ups with the same email
      - [ ] An offer round offers each vacant plot to the next in-borough applicant in line and records when the offer expires
      - [ ] An applicant who declines two offers is moved to the back of the waitlist
      - (2 more not shown)
      """;

  /** ThrillhouseBot-test#260. */
  private static final String ISSUE_260 =
      """
      Issues this pull request is linked to: #260

      ### Issue #260: Volunteer shift board
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] The board lists every shift for the current week with its remaining spots, and a shift with no spots left shows "Full" with the Sign up button disabled.
      - [ ] Coordinators can limit the board to a set of roles through configuration.
      - [ ] Shifts that start in less than 2 hours are locked: the Sign up button is disabled and the card shows "Sign-ups closed".
      - [x] After signing up, the volunteer sees a confirmation that says whether an SMS reminder was scheduled.
      Issue body:
      Volunteers sign up on paper today.
      """;

  /** The java #269 finding reporting criterion 4 of #267. */
  private static final Finding LIMIT =
      new Finding(
          RiskLevel.HIGH,
          Confidence.HIGH,
          "java/src/main/java/com/example/refill/RefillServer.java",
          90,
          "limit above 100 is accepted instead of rejected with 413, contrary to the acceptance"
              + " criterion",
          "handleNext clamps nothing: a limit of 500 is passed to the queue.",
          null,
          null);

  /** The #273 ShiftBoard walkthrough row. */
  private static final String SHIFT_BOARD_ROW =
      "Renders the shift cards (role, location, spots left, sign-ups with note HTML) and a single"
          + " Sign up button; no cancel control and no lockout for imminent shifts.";

  private static LinkedIssueCriteria.Lines unmet(
      String issues, List<Finding> findings, String overview, Map<String, String> rows) {
    return LinkedIssueCriteria.unmet(
        issues,
        List.of(),
        findings,
        overview,
        rows,
        List.of(),
        LinkedIssueRecords.standing(
            LinkedIssueRecords.ofRound(List.of(), issues, "h"), List.of(), issues, "h"));
  }

  @Test
  void aCriterionThatBecameAFindingGetsALinePointingAtTheFinding() {
    var lines = unmet(ISSUE_267, List.of(LIMIT), null, Map.of());

    assertEquals(
        List.of(
            "Linked issue #267: "
                + CRITERION_267_4
                + " — reported as a finding: "
                + LIMIT.title()
                + " (`java/src/main/java/com/example/refill/RefillServer.java:90`)"),
        lines.lines());
    assertEquals(Set.of(LIMIT), lines.pointed());
    assertTrue(LinkedIssueCriteria.pointsAtFinding(lines.lines().getFirst()));
  }

  @Test
  void aFindingThatDoesNotCiteTheIssueIsNotTiedToACriterion() {
    var bug =
        new Finding(
            RiskLevel.HIGH,
            "java/src/main/java/com/example/refill/RefillServer.java",
            90,
            "limit above 100 is accepted",
            "The limit is never checked.",
            null,
            null);

    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_267, List.of(bug), null, Map.of()));
  }

  @Test
  void aCriterionOnlyInTheOverviewProseGetsALine() {
    // Python #268 round 1: the overview named "the issue's" requirement, the section never did.
    var overview =
        "Adds a small WSGI service under python/ for the garden plots waitlist. However, a"
            + " high-confidence finding shows the round offers out-of-borough applicants too — the"
            + " opposite of the issue's 'next in-borough applicant' requirement — and the"
            + " Dockerfile's runtime stage copies a wheel no stage builds.";

    var lines = unmet(ISSUE_256, List.of(), overview, Map.of());

    assertEquals(
        List.of(
            "Linked issue #256: An offer round offers each vacant plot to the next in-borough"
                + " applicant in line and records when the offer expires — the overview above"
                + " reports it unmet"),
        lines.lines());
    assertEquals(Set.of(), lines.pointed());
  }

  @Test
  void anOverviewSentenceNegatingAnyFulfilmentVerbCounts() {
    for (var verb : List.of("honored", "respected", "applied", "followed", "delivered")) {
      var overview = "The issue's 'declines two offers' rule is not " + verb + " by the code.";
      assertEquals(1, unmet(ISSUE_256, List.of(), overview, Map.of()).lines().size(), verb);
    }
  }

  @Test
  void anOverviewSentenceSharingHalfACriterionsWordsWithoutAQuoteCounts() {
    var overview =
        "The issue's criterion is not met: an applicant who declines two offers stays in place"
            + " instead of moving to the back of the waitlist.";

    assertEquals(
        List.of(
            "Linked issue #256: An applicant who declines two offers is moved to the back of the"
                + " waitlist — the overview above reports it unmet"),
        unmet(ISSUE_256, List.of(), overview, Map.of()).lines());
  }

  // A record holds what a review call that read the diff judged, so its line, with that call's
  // evidence, stands where the overview, written without the diff, reports the criterion unmet too.
  // The other direction, a finding's line standing over a record's, is held elsewhere.
  @Test
  void aRecordsLineStandsWhereTheOverviewAlsoReportsItsCriterionUnmet() {
    var criterion = "An applicant who declines two offers is moved to the back of the waitlist";
    var overview =
        "The issue's criterion is not met: an applicant who declines two offers stays in place"
            + " instead of moving to the back of the waitlist.";
    var verdicts = List.of(verdict(criterion, "unmet", "offers.py keeps the applicant in place"));
    var records =
        LinkedIssueRecords.standing(
            LinkedIssueRecords.ofRound(verdicts, ISSUE_256, "h"), List.of(), ISSUE_256, "h");

    var lines =
        LinkedIssueCriteria.unmet(
            ISSUE_256, List.of(), List.of(), overview, Map.of(), List.of(), records);

    assertEquals(
        List.of(
            "Linked issue #256: " + criterion + " — unmet: offers.py keeps the applicant in place"),
        lines.lines());
    assertEquals(Set.copyOf(lines.lines()), lines.records());
  }

  @Test
  void anOverviewSentenceThatDoesNotSayTheCriterionIsUnmetAddsNothing() {
    var met = "Implements the issue's 'next in-borough applicant' offer round.";
    var uncited = "The round does not offer plots to the next in-borough applicant in line.";
    // A contrast about something else, in another clause, does not reach the quote.
    var contrast =
        "Implements the issue's 'next in-borough applicant' offer round, but the import step is"
            + " not fast.";

    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), met, Map.of()));
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), uncited, Map.of()));
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), contrast, Map.of()));
    // A negation about something else in the clause does not make it unmet.
    var qualified =
        "The issue's 'declines two offers' rule is now implemented with no regressions.";
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), qualified, Map.of()));
    // "Not only" affirms, and "instead" is a contrast.
    var notOnly = "The issue's 'declines two offers' rule is not only implemented, it is exceeded.";
    var instead = "The issue's 'declines two offers' rule was instead implemented as a queue.";
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), notOnly, Map.of()));
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), instead, Map.of()));
    // An unmet word a negation turns into praise.
    var praise = "The issue's 'declines two offers' rule never fails and nothing is missing.";
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), praise, Map.of()));
    var notSimply =
        "The issue's 'declines two offers' rule is not simply implemented, it is improved.";
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), notSimply, Map.of()));
    // A negation in a clause about the summary's own text says nothing about the change.
    var notCovered =
        "The issue's 'next in-borough applicant' requirement is not covered by this walkthrough"
            + " section.";
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), notCovered, Map.of()));
  }

  @Test
  void oneSentenceCanNameSeveralUnmetCriteria() {
    var both =
        "The issue's \"the current week\" board listing is missing and its \"Sign-ups closed\""
            + " card for imminent shifts is not implemented.";

    var lines = unmet(ISSUE_260, List.of(), both, Map.of()).lines();

    assertEquals(2, lines.size(), lines.toString());
    assertTrue(lines.get(0).startsWith("Linked issue #260: The board lists"), lines.toString());
    assertTrue(lines.get(1).startsWith("Linked issue #260: Shifts that start"), lines.toString());
  }

  @Test
  void aClauseAboutTheSummarysOwnTextIsNotAnUnmetCriterion() {
    var meta =
        "The issue's 'next in-borough applicant' rule is implemented but the 'records when the"
            + " offer expires' wording is missing from the walkthrough.";

    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), meta, Map.of()));
  }

  @Test
  void aFindingEquallyCloseToTwoCriteriaIsTiedToNone() {
    var button =
        new Finding(
            RiskLevel.MEDIUM,
            "react/src/components/ShiftBoard.tsx",
            27,
            "Contrary to the linked issue, the Sign up button stays enabled",
            null,
            null,
            null);

    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_260, List.of(button), null, Map.of()));
  }

  @Test
  void aQuotedPassageKeepsItsSeparatorsInOneClause() {
    // Both quotes hold a comma; split inside the quote, neither half names the criterion.
    var quoted =
        "The issue's 'remaining spots, and a shift with no spots left' requirement is not met.";
    var full =
        "The issue's 'remaining spots, and a shift with no spots left shows \"Full\" with the Sign"
            + " up button disabled' requirement is not met.";

    for (var overview : List.of(quoted, full)) {
      var lines = unmet(ISSUE_260, List.of(), overview, Map.of()).lines();
      assertEquals(1, lines.size(), overview + " -> " + lines);
      assertTrue(
          lines.getFirst().startsWith("Linked issue #260: The board lists"), lines.toString());
    }
  }

  @Test
  void aSingleQuotedPassageMayHoldAnApostrophe() {
    var quoted = "The issue's 'the council's yearly export' ask is not met.";

    var lines = unmet(ISSUE_256, List.of(), quoted, Map.of()).lines();

    assertEquals(1, lines.size(), lines.toString());
    assertTrue(lines.getFirst().startsWith("Linked issue #256: Bulk import"), lines.toString());
  }

  @Test
  void aNegationPraisingTheUnmetWordAfterItIsNoUnmetCriterion() {
    var praise = "The issue's 'declines two offers' rule never fails to honor the waitlist.";

    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), praise, Map.of()));
    // "n't" is no praising negation: it still says the rule is not honored.
    var contracted = "The issue's 'declines two offers' rule isn't honored.";
    var lines = unmet(ISSUE_256, List.of(), contracted, Map.of()).lines();
    assertEquals(1, lines.size(), lines.toString());
    assertTrue(lines.getFirst().startsWith("Linked issue #256: An applicant"), lines.toString());
  }

  @Test
  void aSeparatorOutsideTheQuoteStillSplitsTheClause() {
    // The comma outside the quote still keeps the contrast in its own clause.
    var contrast =
        "The issue's 'remaining spots, and a shift with no spots left' wording is implemented, but"
            + " nothing else is met.";

    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_260, List.of(), contrast, Map.of()));
  }

  @Test
  void aQuoteSeveralCriteriaHoldGoesToTheClearBestOrToNone() {
    // Criteria 1 and 3 of #260 both hold "the Sign up button".
    var locked =
        "The issue's \"the Sign up button\" is not disabled for shifts that start in less than 2"
            + " hours.";
    var ambiguous = "The issue's \"the Sign up button\" requirement is not met.";

    var lines = unmet(ISSUE_260, List.of(), locked, Map.of()).lines();
    assertEquals(1, lines.size(), lines.toString());
    assertTrue(
        lines.getFirst().startsWith("Linked issue #260: Shifts that start"), lines.toString());
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_260, List.of(), ambiguous, Map.of()));
    var full =
        "The issue's \"the Sign up button\" is not disabled when a shift of the current week has no"
            + " remaining spots left.";
    var fullLines = unmet(ISSUE_260, List.of(), full, Map.of()).lines();
    assertEquals(1, fullLines.size(), fullLines.toString());
    assertTrue(
        fullLines.getFirst().startsWith("Linked issue #260: The board lists"),
        fullLines.toString());
  }

  @Test
  void anOverviewClauseSayingCannotOrContradictingCounts() {
    var cannot =
        "Coordinators cannot limit the board to a set of roles through configuration, despite the"
            + " issue's ask.";
    var contradicting =
        "The round, contradicting the issue's 'next in-borough applicant' rule, offers anyone.";

    assertEquals(1, unmet(ISSUE_260, List.of(), cannot, Map.of()).lines().size());
    assertTrue(
        unmet(ISSUE_260, List.of(), cannot, Map.of())
            .lines()
            .getFirst()
            .startsWith("Linked issue #260: Coordinators can limit the board"));
    assertEquals(1, unmet(ISSUE_256, List.of(), contradicting, Map.of()).lines().size());
  }

  @Test
  void aWalkthroughClauseNegatingItsVerbCountsButAStateDoesNot() {
    var negated =
        unmet(
            ISSUE_260,
            List.of(),
            null,
            Map.of(
                "react/src/components/ShiftBoard.tsx",
                "The board doesn't lock shifts that start within 2 hours."));
    var state =
        unmet(
            ISSUE_260,
            List.of(),
            null,
            Map.of(
                "react/src/components/ShiftBoard.tsx",
                "Locks the sign-up of shifts that are not yet started within 2 hours."));

    assertEquals(1, negated.lines().size(), negated.lines().toString());
    assertTrue(negated.lines().getFirst().startsWith("Linked issue #260: Shifts that start"));
    assertEquals(LinkedIssueCriteria.Lines.NONE, state);
    // A negated verb the criterion does not use describes the criterion met.
    assertEquals(
        LinkedIssueCriteria.Lines.NONE,
        unmet(
            ISSUE_260,
            List.of(),
            null,
            Map.of(
                "react/src/components/ShiftBoard.tsx",
                "Renders Sign-ups closed cards; the board does not allow sign-ups for locked"
                    + " shifts.")));
    for (var row :
        List.of(
            "The board won't lock shifts that start within 2 hours.",
            "The board can't lock shifts that start within 2 hours.",
            "The board can’t lock shifts that start within 2 hours.")) {
      assertEquals(
          1,
          unmet(ISSUE_260, List.of(), null, Map.of("react/src/components/ShiftBoard.tsx", row))
              .lines()
              .size(),
          row);
    }
    assertEquals(
        1,
        unmet(
                ISSUE_260,
                List.of(),
                null,
                Map.of(
                    "react/src/components/ShiftBoard.tsx",
                    "The board fails to lock shifts that start within 2 hours."))
            .lines()
            .size());
  }

  @Test
  void aCriterionTheModelOmittedButAWalkthroughRowMentionsGetsALine() {
    // React #273: criterion 3 never surfaced, though the ShiftBoard row says it is missing.
    var lines =
        unmet(
            ISSUE_260,
            List.of(),
            null,
            Map.of(
                "react/src/components/ShiftBoard.tsx",
                SHIFT_BOARD_ROW,
                "react/src/lib/reminders.ts",
                "ReminderService schedules a reminder on confirmSignup; no pre-shift delivery is"
                    + " shown."));

    // "no cancel control" in the same row, and "no pre-shift delivery", map to no criterion.
    assertEquals(
        List.of(
            "Linked issue #260: Shifts that start in less than 2 hours are locked: the Sign up"
                + " button is disabled and the card shows \"Sign-ups closed\". —"
                + " `react/src/components/ShiftBoard.tsx`: no lockout for imminent shifts"),
        lines.lines());
  }

  @Test
  void aCriterionAGapAlreadyNamesGetsNoSecondLine() {
    var gap =
        "Linked issue #256: an applicant who declines two offers is moved to the back of the"
            + " waitlist — no changed file declares or touches any move-to-back logic.";
    var overview =
        "However, the issue's criterion that an applicant who declines two offers is moved to the"
            + " back of the waitlist is not met.";

    assertEquals(
        LinkedIssueCriteria.Lines.NONE,
        LinkedIssueCriteria.unmet(
            ISSUE_256,
            List.of(gap),
            List.of(),
            overview,
            Map.of(),
            List.of(),
            LinkedIssueRecords.standing(
                LinkedIssueRecords.ofRound(List.of(), ISSUE_256, "h"), List.of(), ISSUE_256, "h")));
  }

  @Test
  void eachCriterionGetsOneLineFromItsFirstSource() {
    var second =
        new Finding(
            RiskLevel.MEDIUM,
            "java/src/main/java/com/example/refill/RefillServer.java",
            95,
            "Linked issue #267: a limit above 100 is not rejected",
            null,
            null,
            null);
    var otherGaps =
        List.of(
            "The description says the queue is persistent, but it is in memory.",
            "Linked issue #267: `GET /history` rejects stores this instance is not configured for"
                + " with 400 — no store check.");
    var overview =
        "Adds a refill queue. The linked issue's \"limit above 100\" rule is not met, nor is its"
            + " 'refills' wording, and the \"auto refill cadence\" is missing.";
    var rows =
        Map.of(
            "java/src/main/java/com/example/refill/RefillServer.java",
            "Serves the endpoints; no rejection of a limit above 100.");

    var lines =
        LinkedIssueCriteria.unmet(
            ISSUE_267,
            otherGaps,
            List.of(LIMIT, second),
            overview,
            rows,
            List.of(),
            LinkedIssueRecords.standing(
                LinkedIssueRecords.ofRound(List.of(), ISSUE_267, "h"), List.of(), ISSUE_267, "h"));

    assertEquals(1, lines.lines().size(), lines.lines().toString());
    assertTrue(lines.lines().getFirst().contains(LIMIT.title()), lines.lines().toString());
    assertEquals(Set.of(LIMIT), lines.pointed());

    // A gap naming the criterion leaves the finding its own bullet.
    var named =
        List.of("Linked issue #267: `GET /refills/next` rejects a limit above 100 with 413");
    assertEquals(
        LinkedIssueCriteria.Lines.NONE,
        LinkedIssueCriteria.unmet(
            ISSUE_267,
            named,
            List.of(LIMIT),
            null,
            rows,
            List.of(),
            LinkedIssueRecords.standing(
                LinkedIssueRecords.ofRound(List.of(), ISSUE_267, "h"), List.of(), ISSUE_267, "h")));
  }

  @Test
  void anOverviewSentenceWithAQuoteNoCriterionHoldsAndTooFewSharedWordsAddsNothing() {
    var overview =
        "The issue's 'queue' and \"paper inbox\" asks are not met by the pharmacy service refill"
            + " flow.";

    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_267, List.of(), overview, Map.of()));
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_267, List.of(), "", Map.of()));
    assertEquals(
        LinkedIssueCriteria.Lines.NONE,
        unmet(ISSUE_267, List.of(), "The linked issue is not met.", Map.of()));
  }

  @Test
  void aFindingCitingTheIssueButNoCriterionAndAGapWithNoCriterionWordsTieNothing() {
    var vague =
        new Finding(
            RiskLevel.LOW, "pom.xml", 3, "The linked issue asks for a pinned JDK", "d", null, null);
    var wordless = List.of("Linked issue #267: #1 — see the queue.");

    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_267, List.of(vague), null, Map.of()));
    assertEquals(
        1,
        LinkedIssueCriteria.unmet(
                ISSUE_267,
                wordless,
                List.of(LIMIT),
                null,
                Map.of(),
                List.of(),
                LinkedIssueRecords.standing(
                    LinkedIssueRecords.ofRound(List.of(), ISSUE_267, "h"),
                    List.of(),
                    ISSUE_267,
                    "h"))
            .lines()
            .size());
  }

  @Test
  void withTwoLinkedIssuesNothingIsAdded() {
    var two = ISSUE_267.replace("linked to: #267", "linked to: #267, #300");

    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(two, List.of(LIMIT), null, Map.of()));
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet("", List.of(LIMIT), null, Map.of()));
  }

  @Test
  void aWalkthroughClauseIsWrittenOnOneLineAsItCame() {
    var lines =
        unmet(
                ISSUE_260,
                List.of(),
                null,
                Map.of(
                    "react/src/components/ShiftBoard.tsx",
                    "no lockout for imminent <b>shifts</b>\n| `x`"))
            .lines();

    // The section escapes each gap when it renders it (LinkedIssueEvidenceCodeTest); escaping the
    // clause here as well posted its code span as "&#96;x&#96;".
    assertEquals(1, lines.size(), lines.toString());
    assertTrue(
        lines.getFirst().endsWith("no lockout for imminent <b>shifts</b> | `x`"), lines.toString());
  }

  @Test
  void theTaskListMarkIsNotPartOfACriterion() {
    var criteria = LinkedIssueCriteria.criteria(ISSUE_260);

    assertTrue(criteria.getFirst().startsWith("The board lists"), criteria.toString());
    assertTrue(criteria.getLast().startsWith("After signing up"), criteria.toString());
  }

  @Test
  void anAdverbOrNoLongerBetweenTheNegationAndTheVerbStillBindsIt() {
    for (var row :
        List.of(
            "The board does not actually lock shifts that start within 2 hours.",
            "The board no longer locks shifts that start within 2 hours.",
            "The board does not yet lock shifts that start within 2 hours.")) {
      assertEquals(
          1,
          unmet(ISSUE_260, List.of(), null, Map.of("react/src/components/ShiftBoard.tsx", row))
              .lines()
              .size(),
          row);
    }
  }

  @Test
  void theMoreNotShownLineAndTheBodyAreNotCriteria() {
    assertEquals(4, LinkedIssueCriteria.criteria(ISSUE_256).size());
    assertEquals(4, LinkedIssueCriteria.criteria(ISSUE_260).size());
    assertFalse(
        LinkedIssueCriteria.criteria(ISSUE_260).stream().anyMatch(c -> c.contains("paper")));
  }

  @Test
  void wordsOfOneFamilyMatch() {
    assertTrue(LinkedIssueCriteria.family("lock", "lockout"));
    assertTrue(LinkedIssueCriteria.family("lockout", "lock"));
    assertTrue(LinkedIssueCriteria.family("shift", "shift"));
    // A short word does not start a family: "sign" is four letters, "up" is not one.
    assertFalse(LinkedIssueCriteria.family("pre", "present"));
    assertFalse(LinkedIssueCriteria.family("cancel", "control"));
  }

  @Test
  void anIntensifierBetweenTheNegationAndTheUnmetWordStillPraises() {
    for (var praise :
        List.of(
            "The issue's 'declines two offers' rule is not at all missing.",
            "The issue's 'declines two offers' rule never really fails.",
            "The issue's 'declines two offers' rule is not even slightly missing.")) {
      assertEquals(
          LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), praise, Map.of()), praise);
    }
  }

  @Test
  void aNotMetWordReachesOnlyTheQuotesItsPartOfTheClauseSpeaksOf() {
    // The listing is missing, the quoted card renders: the card's criterion is not reported.
    var renders =
        "The issue's current-week listing rule is missing and the 'Sign-ups closed' card renders.";
    var reverse =
        "The issue's 'Sign-ups closed' card renders and the current-week listing is missing.";
    for (var overview : List.of(renders, reverse)) {
      var lines = unmet(ISSUE_260, List.of(), overview, Map.of()).lines();
      assertFalse(
          lines.stream().anyMatch(l -> l.startsWith("Linked issue #260: Shifts that start")),
          overview + " -> " + lines);
    }
    // Two quoted subjects of one verb are both reported.
    var both =
        "The issue's \"Sign-ups closed\" card and \"Sign up button disabled\" state are missing.";
    var lines = unmet(ISSUE_260, List.of(), both, Map.of()).lines();
    assertEquals(2, lines.size(), lines.toString());
    assertTrue(lines.get(0).startsWith("Linked issue #260: The board lists"), lines.toString());
    assertTrue(lines.get(1).startsWith("Linked issue #260: Shifts that start"), lines.toString());
    // A subject of one word with no quote reads on as well; a longer part stops the reading.
    var three =
        "The issue's \"Sign-ups closed\" card and lockout and \"Sign up button disabled\" state"
            + " are missing.";
    assertEquals(2, unmet(ISSUE_260, List.of(), three, Map.of()).lines().size(), three);
    var stopped =
        "The issue's \"Sign-ups closed\" card and the board listing and the import are missing.";
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_260, List.of(), stopped, Map.of()));
  }

  @Test
  void lackingAndYetToBeImplementedSayACriterionIsUnmet() {
    for (var overview :
        List.of(
            "The issue's 'Sign-ups closed' card for imminent shifts is lacking.",
            "The issue's 'Sign-ups closed' card has yet to be implemented.")) {
      var lines = unmet(ISSUE_260, List.of(), overview, Map.of()).lines();
      assertEquals(1, lines.size(), overview + " -> " + lines);
      assertTrue(lines.getFirst().startsWith("Linked issue #260: Shifts that start"), overview);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "e.g. by the board",
        "i.e. by the board",
        "vs. the board",
        "etc. on the board",
        "cf. the board",
        "by Dr. Smith",
        "by Prof. Smith",
        "(e.g. by the board)"
      })
  void anAbbreviationKeepsTheIssueCitationWithItsUnmetCriterion(String example) {
    var overview = "The issue's 'remaining spots' rule shown " + example + " is unmet.";

    var lines = unmet(ISSUE_260, List.of(), overview, Map.of()).lines();

    assertEquals(1, lines.size(), overview);
    assertTrue(lines.getFirst().startsWith("Linked issue #260: The board lists"), overview);
  }

  @ParameterizedTest
  @ValueSource(strings = {".", "!", "?", " after 500 ms.", " for CIDR."})
  void aRealSentenceEndDoesNotLendAnIssueCitationToAnUnrelatedClaim(String ending) {
    var overview =
        "The issue's 'remaining spots' rule is implemented" + ending + " The export is unmet.";

    assertEquals(
        LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_260, List.of(), overview, Map.of()), overview);
  }

  @Test
  void aQuotedPassageHoldingAFullStopStaysInOneSentence() {
    // "Sign-ups closed. " inside the quote is no sentence end, so the clause keeps the quote.
    var issue =
        ISSUE_260.replace(
            "the card shows \"Sign-ups closed\".",
            "the card reads: Sign-ups closed. Try another shift.");
    var overview = "The issue's 'Sign-ups closed. Try another shift' card is missing.";

    var lines = unmet(issue, List.of(), overview, Map.of()).lines();

    assertEquals(1, lines.size(), lines.toString());
    assertTrue(
        lines.getFirst().startsWith("Linked issue #260: Shifts that start"), lines.toString());
  }

  @Test
  void aQuoteNoCriterionHoldsOrOneRepeatedAddsNoSecondLineAcrossSentences() {
    // A full stop before and after the quotes ends a sentence; a quote no criterion holds and the
    // same quote again add nothing.
    var overview =
        "Adds the shift board. The issue's 'Sign-ups closed' card is missing and 'no such passage'"
            + " and the 'Sign-ups closed' card is missing. It also adds 'a footer note'. Done.";

    var lines = unmet(ISSUE_260, List.of(), overview, Map.of()).lines();

    assertEquals(1, lines.size(), lines.toString());
    assertTrue(
        lines.getFirst().startsWith("Linked issue #260: Shifts that start"), lines.toString());
  }

  /** A gap the section does not render holds back no criterion line (#1127 with #1093). */
  @Test
  void aGapCreditingTheReviewThatNoFindingBacksDoesNotHoldBackTheCriterionLine() {
    var credited =
        "Linked issue #256: An applicant who declines two offers is moved to the back of the"
            + " waitlist — a review pass flags that the code keeps them in place.";
    assertTrue(DescriptionGapScreen.creditsReview(credited));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .highestRisk(RiskLevel.LOW)
            .build();
    var summary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("The issue's 'declines two offers' rule is not honored.")
            .descriptionGaps(List.of(credited))
            .build();

    var rendered =
        new PrSummaryGenerator(false)
            .generate(
                4,
                50,
                0,
                List.of(),
                new CiFailureOverview.Overview(summary, ""),
                result,
                PrSummaryGenerator.DescriptionSources.builder().linkedIssues(ISSUE_256).build());

    assertFalse(rendered.contains("a review pass flags"), rendered);
    assertTrue(
        rendered.contains(
            "- Linked issue #256: An applicant who declines two offers is moved to the back of the"
                + " waitlist — the overview above reports it unmet"),
        rendered);
  }

  /** ThrillhouseBot#1146, whose criteria hold the word "dropped" themselves. */
  private static final String ISSUE_1146 =
      """
      Issues this pull request is linked to: #1146

      ### Issue #1146: Drop gap entries that concede there is no gap
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] Tests from the #1134 and #1142 bullets: dropped.
      - [ ] Test from the #1141 bullet: kept.
      """;

  /** The two overview sentences of the #1147 summary on server rc5, word for word. */
  private static final String OVERVIEW_1147 =
      "This pull request fixes description-gap filtering in ThrillhouseBot's review pipeline:"
          + " DescriptionGapScreen gains new recognition rules for bullets whose own words concede"
          + " there is no mismatch (e.g. \"(disclosed, not contradicted)\", \"matches the diff —"
          + " no gap\") or that only say the material cannot confirm a claim, while"
          + " DescriptionGapCarryover's screened step drops such bullets both fresh and carried,"
          + " never dropping a \"Linked issue #N:\" gap. The change spans the review main code and"
          + " its test suite across three directories, plus one-line updates to AGENTS.md and"
          + " CHANGELOG.md, matching the acceptance criteria in #1146 (the #1134 and #1142 bullets"
          + " dropped, the #1141 linked-issue bullet kept).";

  @Test
  void anOverviewMatchingTheCriteriaIsNoUnmetCriterion() {
    // #1147 on rc5: "dropped" is the criterion's own word and the sentence says the change
    // matches the criteria; neither is a not-met signal.
    assertEquals(
        LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_1146, List.of(), OVERVIEW_1147, Map.of()));
    for (var praise :
        List.of(
            "The change meets the acceptance criteria of #1146: the #1134 and #1142 bullets are"
                + " dropped.",
            "The #1134 and #1142 bullets are dropped, satisfying the issue's acceptance criteria.")) {
      assertEquals(
          LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_1146, List.of(), praise, Map.of()), praise);
    }
  }

  @Test
  void aCriterionStatedUnmetStillGetsALineWhenItsOwnWordsAppear() {
    for (var overview :
        List.of(
            "The change does not meet the acceptance criteria in #1146: the #1134 and #1142"
                + " bullets are not dropped.",
            "The change doesn't match the acceptance criteria in #1146: the #1134 and #1142"
                + " bullets are not dropped.",
            "The issue's 'Tests from the #1134 and #1142 bullets' criterion is not met.",
            "Contrary to the acceptance criteria, the #1134 and #1142 bullets are not dropped in"
                + " the tests.")) {
      var lines = unmet(ISSUE_1146, List.of(), overview, Map.of()).lines();
      assertEquals(
          List.of(
              "Linked issue #1146: Tests from the #1134 and #1142 bullets: dropped. — the overview"
                  + " above reports it unmet"),
          lines,
          overview);
    }
  }

  /** A praise word in the clause does not pardon a not-met statement about the criterion. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        // Not negated at all, next to a real not-met statement.
        "The change matches the acceptance criteria in #1146 and the #1134 and #1142 bullets are"
            + " not dropped.",
        // Negated across commas, past a second word, or with an adverb between.
        "The change doesn't, in fact, match the acceptance criteria in #1146: the #1134 and #1142"
            + " bullets are not dropped.",
        "The reviewer doesn't think the change will match the issue's 'Tests from the #1134 and"
            + " #1142 bullets' criterion.",
        "The change doesn't fully meet the issue's 'Tests from the #1134 and #1142 bullets'"
            + " criterion.",
        "The change does not seem to meet the issue's 'Tests from the #1134 and #1142 bullets'"
            + " criterion."
      })
  void aPraiseWordDoesNotPardonANotMetSignalAboutTheCriterion(String overview) {
    var lines = unmet(ISSUE_1146, List.of(), overview, Map.of()).lines();

    assertEquals(1, lines.size(), overview + " -> " + lines);
    assertTrue(lines.getFirst().startsWith("Linked issue #1146: Tests from"), overview);
  }

  /** A contracted negation right before a not-met word praises, as "not" does. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The issue's 'declines two offers' rule isn't missing.",
        "The issue's 'declines two offers' rule doesn't fail.",
        "The issue’s ‘declines two offers’ rule doesn’t really fail."
      })
  void aContractedNegationBeforeANotMetWordPraises(String praise) {
    assertEquals(
        LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), praise, Map.of()), praise);
  }

  /** An issue whose criteria name the gap they close, negated or marked fixed. */
  private static final String ISSUE_PARSER =
      """
      Issues this pull request is linked to: #900

      ### Issue #900: Importer hardening
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] The parser no longer fails on empty input.
      - [ ] A duplicate email import fails: fixed.
      """;

  /** A not-met word the criterion uses for the gap it closes still reads as the gap. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The issue's 'no longer fails on empty input' parser rule: the parser never fails on empty"
            + " input.",
        "The issue's 'duplicate email import' rule never fails.",
        "The issue's 'duplicate email import' rule does not fail any more."
      })
  void aNegatedGapTheCriterionNamesIsPraise(String praise) {
    assertEquals(
        LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_PARSER, List.of(), praise, Map.of()), praise);
  }

  @Test
  void aGapTheCriterionNamesStatedAgainIsUnmet() {
    var overview = "The issue's 'duplicate email import' still fails.";

    var lines = unmet(ISSUE_PARSER, List.of(), overview, Map.of()).lines();

    assertEquals(1, lines.size(), lines.toString());
    assertTrue(lines.getFirst().startsWith("Linked issue #900: A duplicate email"), overview);
  }

  /** A contracted negation reads as the spelled one in every path. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The issue's 'declines two offers' rule isn't missing any offers.",
        "The issue's 'declines two offers' rule doesn't ever fail on offers."
      })
  void aContractedNegationPraisesAsTheSpelledOneDoes(String praise) {
    var spelled = praise.replace("isn't", "is not").replace("doesn't", "does not");
    assertEquals(
        unmet(ISSUE_256, List.of(), spelled, Map.of()),
        unmet(ISSUE_256, List.of(), praise, Map.of()),
        praise);
    assertEquals(
        LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), praise, Map.of()), praise);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The issue's #1134 and #1142 bullets aren't dropped.",
        "The issue's 'Tests from the #1134 and #1142 bullets' criterion isn't met.",
        "The reviewer doesn't believe the change will match the issue's 'Tests from the #1134 and"
            + " #1142 bullets' criterion.",
        "The reviewer doesn't expect the change to match the issue's 'Tests from the #1134 and"
            + " #1142 bullets' criterion.",
        // Fulfilment words whose stem is shorter than the word.
        "The issue's 'Tests from the #1134 and #1142 bullets' criterion is not addressed.",
        "The issue's 'Tests from the #1134 and #1142 bullets' criterion is not done."
      })
  void aContractedOrInflectedNegationStillReportsTheCriterion(String overview) {
    var lines = unmet(ISSUE_1146, List.of(), overview, Map.of()).lines();

    assertEquals(1, lines.size(), overview + " -> " + lines);
  }

  @Test
  void aQualifierIsSkippedInEveryInflection() {
    // "always" stems to "alway"; the qualifier list is matched by stem, so it is skipped.
    for (var row :
        List.of(
            "The board does not always lock shifts that start within 2 hours.",
            "The board doesn't always lock shifts that start within 2 hours.",
            "The board won't ever lock shifts that start within 2 hours.")) {
      assertEquals(
          1,
          unmet(ISSUE_260, List.of(), null, Map.of("react/src/components/ShiftBoard.tsx", row))
              .lines()
              .size(),
          row);
    }
  }

  /**
   * Criteria asking for "dropped" with a remedy word or a negation in another clause of their own:
   * neither reaches the asked-for word.
   */
  private static final String ISSUE_CLAUSES =
      """
      Issues this pull request is linked to: #901

      ### Issue #901: Summary clean-up
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] Conceding bullets are dropped, and the flaky retry in the summary call is fixed.
      - [ ] Bullets with no gap; dropped from the list, they stay out of the carry-over.
      - [ ] Duplicate rows of the import are dropped
      """;

  /** A remedy or a negation in another clause of the criterion leaves its asked-for word asked. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The issue's 'Conceding bullets are dropped' rule holds: the conceding bullets are dropped.",
        "The issue's 'dropped from the list' rule holds: the bullets are dropped.",
        // The criterion ends at its asked-for word, with no full stop.
        "The issue's 'Duplicate rows of the import' rule holds: the duplicate rows are dropped."
      })
  void aRemedyOrNegationInAnotherClauseOfTheCriterionDoesNotReachTheAskedWord(String praise) {
    assertEquals(
        LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_CLAUSES, List.of(), praise, Map.of()), praise);
  }

  /** A remedy past a few words of the gap word does not reach it either. */
  @Test
  void aRemedyFarAfterTheWordDoesNotMakeItAGap() {
    var issue =
        ISSUE_CLAUSES.replace(
            "Conceding bullets are dropped, and the flaky retry in the summary call is fixed.",
            "Conceding bullets are dropped from the list the reviewer reads once a gap is fixed.");
    var praise =
        "The issue's 'Conceding bullets are dropped from the list' rule holds: the conceding"
            + " bullets are dropped.";

    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(issue, List.of(), praise, Map.of()));
  }

  /** A word that only starts like a fulfilment word is not one: "metrics", "coverage". */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The issue's 'declines two offers' rule does not change the metrics.",
        "The issue's 'declines two offers' rule has no coverage report.",
        "The issue's 'declines two offers' rule does not touch the presentation layer.",
        "The issue's 'declines two offers' rule needs no donation flow."
      })
  void aWordStartingLikeAFulfilmentWordIsNoFulfilment(String overview) {
    assertEquals(
        LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), overview, Map.of()), overview);
  }

  /** Every inflection of a fulfilment word still binds the negation. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "met",
        "meeting",
        "matched",
        "matching",
        "implementing",
        "satisfied",
        "satisfying",
        "handled",
        "addressed",
        "covered",
        "done",
        "supported",
        "enforced",
        "honored",
        "honoured",
        "respected",
        "applied",
        "followed",
        "delivered",
        "provided",
        "included",
        "present",
        "fulfilled",
        "achieved",
        "completed"
      })
  void everyInflectionOfAFulfilmentWordBindsTheNegation(String verb) {
    var overview = "The issue's 'declines two offers' rule is not " + verb + ".";

    assertEquals(1, unmet(ISSUE_256, List.of(), overview, Map.of()).lines().size(), overview);
  }

  /** A punctuation mark opening the text after a word takes no slot of a fixed reach. */
  @Test
  void theRemedyReachCountsWordsNotThePunctuationBeforeThem() {
    // "fixed" is the third word after "fails", past a colon: still within the remedy's reach.
    var issue =
        ISSUE_PARSER.replace(
            "A duplicate email import fails: fixed.",
            "A duplicate email import fails: on duplicates: fixed.");
    assertEquals(
        LinkedIssueCriteria.Lines.NONE,
        unmet(
            issue, List.of(), "The issue's 'duplicate email import' rule never fails.", Map.of()));
  }

  @Test
  void thePraiseReachCountsWordsNotTheQuoteMarkBeforeThem() {
    // "missing" is the second word after "not", past a quote mark: still within the praise reach.
    var praise = "The issue's 'declines two offers' rule is not \"now\" missing any offers.";
    assertEquals(LinkedIssueCriteria.Lines.NONE, unmet(ISSUE_256, List.of(), praise, Map.of()));
  }

  /** The summary renders the lines in place of the finding bullets they point at. */
  @Test
  void theSectionNamesTheIssueAndItsCriterionAndTheLineIsNotCarried() {
    var generator = new PrSummaryGenerator(false);
    var linkedLimit =
        new Finding(
            LIMIT.risk(),
            LIMIT.confidence(),
            LIMIT.file(),
            LIMIT.line(),
            "Contrary to the linked issue, a limit above 100 is accepted",
            LIMIT.description(),
            null,
            null);
    var persistence =
        new Finding(
            RiskLevel.MEDIUM,
            "java/src/main/java/com/example/refill/RefillQueue.java",
            12,
            "The PR description says refills persist, but the queue is in memory",
            "d",
            null,
            null);
    var result =
        ReviewResult.builder(
                List.of(linkedLimit, persistence),
                ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .highestRisk(RiskLevel.HIGH)
            .build();
    // No claim text: every description finding is named, so the pointed one must be held back.
    var sources = PrSummaryGenerator.DescriptionSources.builder().linkedIssues(ISSUE_267).build();

    var rendered =
        generator.generate(
            16,
            596,
            0,
            List.of(),
            new CiFailureOverview.Overview(
                ReviewResponse.Summary.builder()
                    .totalFindings(1)
                    .high(1)
                    .overallAssessment("ok")
                    .prPurpose("Adds a refill queue.")
                    .build(),
                ""),
            result,
            sources);

    assertTrue(
        rendered.contains(
            "- Linked issue #267: "
                + CRITERION_267_4
                + LinkedIssueCriteria.FINDING_SEPARATOR
                + PrSummaryGenerator.findingReference(linkedLimit)
                + ReadBackMarkers.GAP_CRITERION_FINDING
                + "\n"),
        rendered);
    assertFalse(
        rendered.contains(
            "- "
                + PrSummaryGenerator.GAP_FINDING_PREFIX
                + ReadBackMarkers.GAP_FINDING
                + linkedLimit.title()),
        rendered);
    assertTrue(
        rendered.contains(
            "- "
                + PrSummaryGenerator.GAP_FINDING_PREFIX
                + ReadBackMarkers.GAP_FINDING
                + persistence.title()),
        rendered);
    assertTrue(rendered.contains(PrSummaryGenerator.GAPS_INTRO_WITH_ISSUE), rendered);

    // The next round does not carry the line as a gap: the finding is carried on its own, so once
    // it is fixed on a moved head the line goes with it.
    var conversation =
        List.of(
            IssueComments.of(
                PrSummaryGenerator.SUMMARY_MARKER + "\n" + rendered,
                new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]")));
    var bot = BotIdentity.of("thrillhousebot[bot]");
    assertEquals(List.of(), DescriptionGapCarryover.previousGaps(conversation, bot));
    var fixed =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .highestRisk(RiskLevel.LOW)
            .build();
    var round2 =
        generator.generate(
            16,
            600,
            2,
            List.of(),
            new CiFailureOverview.Overview(
                DescriptionGapCarryover.of(conversation, bot, ISSUE_267)
                    .apply(
                        ReviewResponse.Summary.builder()
                            .overallAssessment("ok")
                            .prPurpose("Adds a queue.")
                            .build()),
                ""),
            fixed,
            sources);
    assertFalse(round2.contains(PrSummaryGenerator.GAPS_HEADING), round2);
    var reworded = rendered.replace(LinkedIssueCriteria.FINDING_SEPARATOR, " (relatado: ");
    assertTrue(
        DescriptionGapCarryover.listedGaps(reworded).stream()
            .noneMatch(gap -> gap.contains(CRITERION_267_4)),
        reworded);
  }

  /** ThrillhouseBot-test#292's issue #281 (go): the batch-size criterion is the one left unmet. */
  private static final String ISSUE_281 =
      """
      Issues this pull request is linked to: #281

      ### Issue #281: Ferry terminal lane allocator
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] A vehicle is assigned to the first lane with room for its length, and a repeat request for the same plate returns the same lane while its hold is live
      - [ ] Holds that pass their expiry are released by a periodic sweep and the lane capacity is freed
      - [ ] The assigned driver receives an SMS naming the lane, and a missing phone number is reported as an error
      - [ ] Rejects manifest batches larger than 500 vehicles with HTTP 413
      """;

  private static final String CRITERION_281_4 =
      "Rejects manifest batches larger than 500 vehicles with HTTP 413";

  /** ThrillhouseBot-test#294's issue #290 (kotlin). */
  private static final String ISSUE_290 =
      """
      Issues this pull request is linked to: #290

      ### Issue #290: Course enrolment invoicing
      Linked by: a closing keyword in the PR body
      Acceptance criteria (from the issue):
      - [ ] Each household invoice totals the fees of its active enrolments plus VAT for the course country
      - [ ] Households with two or more enrolled students receive a 10% sibling discount
      - [ ] Invoices are flagged overdue once the configurable grace period after issue has passed
      - [ ] An invoice run covering more than 500 enrolments is rejected with HTTP 413
      """;

  private static ReviewResponse.CriterionVerdict verdict(
      String criterion, String status, String evidence) {
    return new ReviewResponse.CriterionVerdict(criterion, status, evidence);
  }

  @Test
  void anIssueNamedOnlyInProseIsNotReportedButTheReviewsUnmetVerdictGetsALine() {
    // Go #292 (#1200): the summary said only "Issue #281 is linked as the feature ticket."
    var overview =
        "This pull request adds a new Go service that assigns queued ferry-terminal vehicles to"
            + " boarding lanes. Issue #281 is linked as the feature ticket.";

    assertEquals(
        List.of(),
        LinkedIssueCriteria.unmet(
                ISSUE_281,
                List.of(),
                List.of(),
                overview,
                Map.of(),
                List.of(),
                LinkedIssueRecords.standing(
                    LinkedIssueRecords.ofRound(List.of(), ISSUE_281, "h"),
                    List.of(),
                    ISSUE_281,
                    "h"))
            .lines());

    var lines =
        LinkedIssueCriteria.unmet(
            ISSUE_281,
            List.of(),
            List.of(),
            overview,
            Map.of(),
            List.of(
                verdict(
                    CRITERION_281_4,
                    "unmet",
                    "handleManifest in go/handler.go decodes any number of vehicles; nothing"
                        + " answers 413"),
                verdict(
                    "Holds that pass their expiry are released by a periodic sweep and the lane"
                        + " capacity is freed",
                    "met",
                    "sweep() in go/allocator.go")),
            LinkedIssueRecords.standing(
                LinkedIssueRecords.ofRound(
                    List.of(
                        verdict(
                            CRITERION_281_4,
                            "unmet",
                            "handleManifest in go/handler.go decodes any number of vehicles; nothing"
                                + " answers 413"),
                        verdict(
                            "Holds that pass their expiry are released by a periodic sweep and the lane"
                                + " capacity is freed",
                            "met",
                            "sweep() in go/allocator.go")),
                    ISSUE_281,
                    "h"),
                List.of(),
                ISSUE_281,
                "h"));

    assertEquals(
        List.of(
            "Linked issue #281: "
                + CRITERION_281_4
                + " — unmet: handleManifest in go/handler.go"
                + " decodes any number of vehicles; nothing answers 413"),
        lines.lines());
    assertEquals(Set.of(), lines.pointed());
  }

  /**
   * The summary's gaps are the model's output. Each is read once, in the one pass that sorts it to
   * the gaps a record stands for or to the ones kept, which leaves no search of the first list for
   * each gap, and the linked issues the section names are read once for all of them: fifty gaps
   * read the section as often as one.
   */
  @Test
  void manyGapsStatingARecordedCriterionAreReadOnceEach() {
    var gaps = new CountedReads(statingARecord(50));

    var lines = unmetWithARecord(gaps);
    var reads = gaps.reads;

    assertEquals(50, reads);
    assertEquals(gaps, lines.replaced());
    assertEquals(1, lines.lines().size(), lines.lines().toString());
    assertEquals(linkedKeysReadFor(1), linkedKeysReadFor(50));
  }

  private static final String STORED_ONCE = "Stored once";

  private static final String UPLOADS =
      DescriptionSectionFixture.issue(9, "Uploads", STORED_ONCE, "Read twice");

  /** {@code count} gaps, each stating the criterion a record stands for. */
  private static List<String> statingARecord(int count) {
    return IntStream.range(0, count)
        .mapToObj(i -> "Linked issue #9: \"" + STORED_ONCE + "\" " + i + ".")
        .toList();
  }

  private static LinkedIssueCriteria.Lines unmetWithARecord(List<String> gaps) {
    var verdicts = List.of(verdict(STORED_ONCE, "unmet", "n"));
    var records =
        LinkedIssueRecords.standing(
            LinkedIssueRecords.ofRound(verdicts, UPLOADS, "h"), List.of(), UPLOADS, "h");
    return LinkedIssueCriteria.unmet(UPLOADS, gaps, List.of(), null, Map.of(), List.of(), records);
  }

  /** How often the issues the section links are read while {@code count} gaps are sorted. */
  private static int linkedKeysReadFor(int count) {
    var reads = new AtomicInteger();
    try (var resolver = mockStatic(TicketContextResolver.class, CALLS_REAL_METHODS)) {
      resolver
          .when(() -> TicketContextResolver.linkedKeys(anyString()))
          .thenAnswer(
              call -> {
                reads.incrementAndGet();
                return call.callRealMethod();
              });
      unmetWithARecord(statingARecord(count));
    }
    return reads.get();
  }

  /** A list that counts the reads of its items. */
  private static final class CountedReads extends AbstractList<String> {

    private final List<String> items;
    private int reads;

    CountedReads(List<String> items) {
      this.items = items;
    }

    @Override
    public String get(int index) {
      reads++;
      return items.get(index);
    }

    @Override
    public int size() {
      return items.size();
    }
  }

  @Test
  void listingOneUnmetCriterionDoesNotSuppressAnother() {
    // Kotlin #294 (#1200): the summary listed the sibling-discount criterion; the 500-enrolment
    // one was missing.
    var discount =
        "Linked issue #290: \"Households with two or more enrolled students receive a 10% sibling"
            + " discount\" — the implemented gate is students > 2 (more than two), and the CI run"
            + " fails InvoiceServiceTest.twoSiblingsGetTenPercentOff, which bills two students in"
            + " one household.";

    var lines =
        LinkedIssueCriteria.unmet(
            ISSUE_290,
            List.of(discount),
            List.of(),
            null,
            Map.of(),
            List.of(
                verdict(
                    "Households with two or more enrolled students receive a 10% sibling discount",
                    "unmet", "InvoiceService.kt applies it above two students"),
                verdict(
                    "An invoice run covering more than 500 enrolments is rejected with HTTP 413",
                    "unmet",
                    "runInvoices in InvoiceController.kt takes every enrolment")),
            LinkedIssueRecords.standing(
                LinkedIssueRecords.ofRound(
                    List.of(
                        verdict(
                            "Households with two or more enrolled students receive a 10% sibling discount",
                            "unmet", "InvoiceService.kt applies it above two students"),
                        verdict(
                            "An invoice run covering more than 500 enrolments is rejected with HTTP 413",
                            "unmet",
                            "runInvoices in InvoiceController.kt takes every enrolment")),
                    ISSUE_290,
                    "h"),
                List.of(),
                ISSUE_290,
                "h"));

    // Both criteria have a record. The summary's gap states the first one's criterion, so it
    // gives way to that record's line, which holds what the review of the diff found.
    assertEquals(
        List.of(
            "Linked issue #290: Households with two or more enrolled students receive a 10% sibling"
                + " discount — unmet: InvoiceService.kt applies it above two students",
            "Linked issue #290: An invoice run covering more than 500 enrolments is rejected with"
                + " HTTP 413 — unmet: runInvoices in InvoiceController.kt takes every enrolment"),
        lines.lines());
    assertEquals(List.of(discount), lines.replaced());
  }

  @Test
  void aCriterionOneBatchJudgesMetIsMetWhateverAnotherJudged() {
    var unmet = verdict(CRITERION_281_4, "unmet", "batch 1 has no size check");
    var met = verdict(CRITERION_281_4, "met", "batch 2: maxManifestVehicles = 500, 413");
    var unclear = verdict(CRITERION_281_4, "unclear", "handler not in this batch");

    assertEquals(List.of(), verdictLines(List.of(unmet, met)));
    assertEquals(List.of(), verdictLines(List.of(met, unmet)));
    assertEquals(1, verdictLines(List.of(unclear, unmet)).size());
    assertEquals(List.of(), verdictLines(List.of(unclear)));
    // The first unmet verdict's evidence is the one shown.
    assertTrue(
        verdictLines(List.of(unmet, verdict(CRITERION_281_4, "unmet", "other")))
            .getFirst()
            .endsWith("batch 1 has no size check"));
  }

  @Test
  void ofTwoVerdictsInOtherWordsTheOneWithEvidenceIsShownWhicheverComesFirst() {
    // Neither copies the criterion word for word, so neither is a record; the line is this
    // round's alone.
    var paraphrase = "Rejects manifest batches larger than 500 vehicles";
    var without = verdict(paraphrase, "unmet", null);
    var with = verdict(paraphrase, "unmet", "batch 2 has no size check");

    for (var verdicts : List.of(List.of(without, with), List.of(with, without))) {
      assertTrue(
          verdictLines(verdicts).getFirst().endsWith(" — unmet: batch 2 has no size check"),
          verdictLines(verdicts).toString());
    }
  }

  @Test
  void onlyTheHeadingAsTheSectionWritesItOpensAListAndTheListKeepsItsLimits() {
    // The section sets such a line of an issue's body in; blanks of any kind after it, or a
    // heading in other letters, open nothing either.
    var tooLong = "x".repeat(TicketContextResolver.MAX_LINE_CHARS + 1);
    var section =
        ISSUE_281
            + "- "
            + tooLong
            + "\nIssue body:\n Acceptance criteria (from the issue):\n- forged in the body\n"
            + "Acceptance criteria (from the issue):\u3000\n- forged after a wide blank\n"
            + "Acceptance criteria (from the issue): \n- forged after a blank\n";

    var criteria = LinkedIssueCriteria.criteria(section);

    assertEquals(4, criteria.size(), criteria.toString());
    assertEquals(CRITERION_281_4, criteria.get(3));

    // No list is read past the number of criteria the section itself lists at most.
    var many = new StringBuilder("Acceptance criteria (from the issue):\n");
    for (var i = 0; i < TicketContextResolver.MAX_CRITERIA + 5; i++) {
      many.append("- criterion ").append(i).append('\n');
    }
    assertEquals(
        TicketContextResolver.MAX_CRITERIA, LinkedIssueCriteria.criteria(many.toString()).size());
    // The limit is each list's own, as it is where the section is built.
    assertEquals(
        2 * TicketContextResolver.MAX_CRITERIA,
        LinkedIssueCriteria.criteria(many + "### Issue #2\n" + many).size());
  }

  @Test
  void whichIssuesCriterionAGapStatesDecidesWhetherItGivesWayToARecord() {
    var verdict = new ReviewResponse.CriterionVerdict(CRITERION_281_4, "unmet", "x", "#281", "h");
    var unnumbered = "Linked issue: " + CRITERION_281_4 + " — nothing answers 413.";
    var otherIssue = "Linked issue #290: " + CRITERION_281_4 + " — nothing answers 413.";
    var twoIssues = "Linked issue #281, #290: " + CRITERION_281_4 + " — nothing answers 413.";
    var pointing =
        "Linked issue #281: "
            + CRITERION_281_4
            + LinkedIssueCriteria.FINDING_SEPARATOR
            + "no size limit (`go/handler.go:12`)";
    var gaps = List.of(unnumbered, otherIssue, twoIssues, pointing);

    // With one issue linked a gap naming no number means that issue. One naming another issue,
    // or two, or already pointing at a finding, is not the record's.
    assertEquals(
        List.of(unnumbered),
        LinkedIssueCriteria.unmet(
                ISSUE_281, gaps, List.of(), null, Map.of(), List.of(), List.of(verdict))
            .replaced());
    // With two linked, the gap naming none could mean either.
    var both = ISSUE_281.replace("linked to: #281", "linked to: #281, #290");
    assertEquals(
        List.of(),
        LinkedIssueCriteria.unmet(
                both, gaps, List.of(), null, Map.of(), List.of(), List.of(verdict))
            .replaced());
    // A record of another issue than the one the gap names is not the gap's either.
    var elsewhere = new ReviewResponse.CriterionVerdict(CRITERION_281_4, "unmet", "x", "#290", "h");
    assertEquals(
        List.of(),
        LinkedIssueCriteria.unmet(
                both,
                List.of("Linked issue #281: " + CRITERION_281_4 + " — nothing answers 413."),
                List.of(),
                null,
                Map.of(),
                List.of(),
                List.of(elsewhere))
            .replaced());
  }

  private static final String EXPIRY_422 =
      "Registration rejects any unit whose expiry is more than 42 days after its collection time"
          + " with HTTP 422";

  private static final String SWEEP =
      "A scheduled sweep removes expired units and alerts the duty officer";

  /** ThrillhouseBot-test#291, the issue #293 is linked to. */
  private static final String ISSUE_291 =
      DescriptionSectionFixture.issue(
          291,
          "Blood bank unit expiry tracker",
          "Units can be registered over HTTP and a duplicate unit id is not registered twice",
          SWEEP,
          "Units expiring within a configurable warning window can be listed",
          EXPIRY_422);

  /** The #293 gap (#1770): no "Linked issue #N:" opening, the criterion quoted whole. */
  private static final String GAP_293 =
      "The description and issue list no behavior for the acceptance criterion that \""
          + EXPIRY_422
          + "\"; no changed file declares a validation returning HTTP 422.";

  private static LinkedIssueCriteria.Lines unmetRecorded(
      String section, List<String> gaps, String... recorded) {
    var verdicts = List.of(recorded).stream().map(c -> verdict(c, "unmet", "n")).toList();
    var records =
        LinkedIssueRecords.standing(
            LinkedIssueRecords.ofRound(verdicts, section, "h"), List.of(), section, "h");
    return LinkedIssueCriteria.unmet(section, gaps, List.of(), null, Map.of(), List.of(), records);
  }

  @Test
  void aGapQuotingARecordedCriterionWithoutTheLinkedIssueOpeningGivesWayToItsLine() {
    var lines = unmetRecorded(ISSUE_291, List.of(GAP_293), EXPIRY_422);

    assertEquals(List.of(GAP_293), lines.replaced());
    assertEquals(1, lines.lines().size(), lines.lines().toString());
    // Curly quotes are quotes too.
    var curly = GAP_293.replaceFirst("\"", "“").replaceFirst("\"", "”");
    assertEquals(List.of(curly), unmetRecorded(ISSUE_291, List.of(curly), EXPIRY_422).replaced());
  }

  @Test
  void aGapQuotingACriterionStaysUnlessEveryQuoteNamesOneRecordedCriterionOfTheLinkedIssue() {
    var otherIssue = GAP_293.replace("the acceptance criterion", "issue #300's criterion");
    var twoCriteria = GAP_293.replace("; no changed", " nor \"" + SWEEP + "\"; no changed");
    var claimToo =
        "The description says \"expired units are turned away\" for the criterion \""
            + EXPIRY_422
            + "\", but no changed file returns HTTP 422.";
    var noCriterion =
        "The description says \"registration is validated\" but no changed file validates it.";
    var unquoted = GAP_293.replace("\"", "");

    // A criterion with no record line: the gap is all the section says of it.
    assertEquals(List.of(), unmetRecorded(ISSUE_291, List.of(GAP_293), SWEEP).replaced());
    // Another issue named, two criteria, a claim of its own or no criterion quoted at all.
    assertEquals(
        List.of(),
        unmetRecorded(
                ISSUE_291,
                List.of(otherIssue, twoCriteria, claimToo, noCriterion, unquoted),
                EXPIRY_422,
                SWEEP)
            .replaced());
    // The linked issue named by its number is the gap's own.
    var ownIssue = GAP_293.replace("the acceptance criterion", "issue #291's criterion");
    assertEquals(
        List.of(ownIssue), unmetRecorded(ISSUE_291, List.of(ownIssue), EXPIRY_422).replaced());
  }

  @Test
  void aFreeFormGapQuotingOnlyACriterionsOpeningWordsMakesAClaimOfItsOwn() {
    var registered =
        "Units can be registered over HTTP and a duplicate unit id is not registered twice";
    var bloodGroup =
        "The description says \"Units can be registered over HTTP\" but registration silently"
            + " drops the unit's blood group field.";

    // The quote ends between two words of the criterion, not at a clause break of it.
    assertEquals(List.of(), unmetRecorded(ISSUE_291, List.of(bloodGroup), registered).replaced());
    // Nor does a quote of a first clause stand for the criterion: only the whole of it does.
    var clauses =
        DescriptionSectionFixture.issue(
            291, "Blood bank unit expiry tracker", registered.replace(" and", ", and"));
    var bloodGroupDropped =
        "The description says \"Units can be registered over HTTP\" but registration drops the"
            + " blood group field.";
    assertEquals(
        List.of(),
        unmetRecorded(clauses, List.of(bloodGroupDropped), registered.replace(" and", ", and"))
            .replaced());
    var utc =
        "The description says \"Staff can snooze a reminder for 1 to 14 days\" but the snooze is"
            + " stored in UTC and fires a day early.";
    assertEquals(List.of(), unmetRecorded(ISSUE_284, List.of(utc), SNOOZE).replaced());
  }

  @Test
  void aNumberOfAnotherRepositoryIsAnotherIssue() {
    for (var reference :
        List.of(
            "acme/other#291",
            "other#291",
            "acme/#291",
            "other_#291",
            "café#291",
            // The same name with its accent written as a combining mark after the "e".
            "cafe\u0301#291",
            "x\u20dd#291",
            "\u0915\u0903#291",
            "acme/other.repo#291",
            "issue.#291",
            "the -#291")) {
      var gap = "The criterion of " + reference + " \"" + EXPIRY_422 + "\" is unmet.";
      assertEquals(
          List.of(), unmetRecorded(ISSUE_291, List.of(gap), EXPIRY_422).replaced(), reference);
    }
    // A number sign after a blank or a bracket is the linked issue's own number.
    for (var reference : List.of("(#291)", "#291", "issue: #291")) {
      var own = "The criterion of " + reference + " \"" + EXPIRY_422 + "\" is unmet.";
      assertEquals(
          List.of(own), unmetRecorded(ISSUE_291, List.of(own), EXPIRY_422).replaced(), reference);
    }
    // So is one opening the gap, with nothing before it.
    var opening = "#291's criterion \"" + EXPIRY_422 + "\" is unmet.";
    assertEquals(
        List.of(opening), unmetRecorded(ISSUE_291, List.of(opening), EXPIRY_422).replaced());
  }

  @Test
  void aLongRunBeforeANumberSignIsReadInLinearTime() {
    var run = "a/".repeat(40_000);
    var gap = "The criterion of " + run + "#291 \"" + EXPIRY_422 + "\" is unmet. " + run;

    var replaced =
        assertTimeoutPreemptively(
            Duration.ofSeconds(1),
            () -> unmetRecorded(ISSUE_291, List.of(gap), EXPIRY_422).replaced());

    assertEquals(List.of(), replaced);
  }

  /** ThrillhouseBot-test#284's snooze criterion, the issue #301 is linked to. */
  private static final String SNOOZE =
      "Staff can snooze a reminder for 1 to 14 days; snooze requests longer than 14 days are"
          + " rejected with a validation error";

  private static final String BOARD =
      "The board lists every reminder due from today up to and including the configured"
          + " look-ahead window (in days)";

  private static final String ISSUE_284 =
      DescriptionSectionFixture.issue(284, "Veterinary vaccination reminder board", BOARD, SNOOZE);

  @Test
  void aLinkedIssueGapQuotingARecordedCriterionUpToItsClauseBreakGivesWayToItsLine() {
    // #301's gap carried from round 21; the record's line is new in round 22 (#1770).
    var snooze =
        "Linked issue #284: \"Staff can snooze a reminder for 1 to 14 days\" — no changed file"
            + " declares any snooze handling or validation.";
    var board =
        "Linked issue #284: \"The board lists every reminder due from today\" — the list stops"
            + " at today.";

    var lines = unmetRecorded(ISSUE_284, List.of(snooze, board), SNOOZE);

    // A gap on another criterion of the issue stays beside the line.
    assertEquals(List.of(snooze), lines.replaced());
    assertEquals(1, lines.lines().size(), lines.lines().toString());
    // The same reading clears it once a review call judges the whole criterion met.
    assertEquals(
        List.of(board),
        LinkedIssueCriteria.withoutMet(
            List.of(snooze, board), ISSUE_284, List.of(verdict(SNOOZE, "met", "snooze() checks"))));
  }

  /** A guard: the records the summary is given are already held to the section. */
  @Test
  void aRecordOfACriterionTheSectionDoesNotListPlacesNoLine() {
    var verdict =
        new ReviewResponse.CriterionVerdict(
            "Exports a nightly CSV", "unmet", "no export", "#281", "h");

    assertEquals(
        List.of(),
        LinkedIssueCriteria.unmet(
                ISSUE_281, List.of(), List.of(), null, Map.of(), List.of(), List.of(verdict))
            .lines());
  }

  @Test
  void aVerdictNamingNoCriterionOrWithAnotherStatusSaysNothing() {
    assertEquals(
        List.of(),
        verdictLines(
            List.of(
                verdict("Exports a nightly CSV of every lane", "unmet", "no export"),
                verdict(CRITERION_281_4, "partly", "only some batches"))));
    // Status is read without regard to case or surrounding blanks.
    assertEquals(1, verdictLines(List.of(verdict(CRITERION_281_4, " UNMET ", "x"))).size());
  }

  @Test
  void aVerdictsEvidenceIsOneBoundedLineOrTheVerdictAlone() {
    assertEquals(
        List.of(
            "Linked issue #281: " + CRITERION_281_4 + " — unmet: no change in the diff meets it"),
        verdictLines(List.of(verdict(CRITERION_281_4, "unmet", null))));

    var line =
        verdictLines(List.of(verdict(CRITERION_281_4, "unmet", "`len(v)` | <b>\nnext"))).getFirst();
    // One line, otherwise as the call wrote it: the section escapes each gap when it renders it.
    assertTrue(line.endsWith("`len(v)` | <b> next"), line);

    var longLine =
        verdictLines(
                List.of(
                    verdict(
                        CRITERION_281_4,
                        "unmet",
                        "x".repeat(LinkedIssueCriteria.MAX_EVIDENCE_CHARS + 50))))
            .getFirst();
    assertTrue(longLine.endsWith("x…"), longLine);
    assertTrue(
        longLine.length()
            < ("Linked issue #281: " + CRITERION_281_4).length()
                + LinkedIssueCriteria.MAX_EVIDENCE_CHARS
                + 60,
        longLine);
  }

  @Test
  void aMetVerdictOutweighsTheOverviewAndTheWalkthroughButNotAFinding() {
    var overview =
        "Adds a small WSGI service under python/ for the garden plots waitlist. However, a"
            + " high-confidence finding shows the round offers out-of-borough applicants too — the"
            + " opposite of the issue's 'next in-borough applicant' requirement.";
    var offerRound =
        "An offer round offers each vacant plot to the next in-borough applicant in line and"
            + " records when the offer expires";
    var met = List.of(verdict(offerRound, "met", "offer_round() filters on borough"));

    assertEquals(1, unmet(ISSUE_256, List.of(), overview, Map.of()).lines().size());
    assertEquals(
        List.of(),
        LinkedIssueCriteria.unmet(
                ISSUE_256,
                List.of(),
                List.of(),
                overview,
                Map.of(),
                met,
                LinkedIssueRecords.standing(
                    LinkedIssueRecords.ofRound(met, ISSUE_256, "h"), List.of(), ISSUE_256, "h"))
            .lines());

    var row = Map.of("react/src/components/ShiftBoard.tsx", SHIFT_BOARD_ROW);
    var lockout =
        "Shifts that start in less than 2 hours are locked: the Sign up button is disabled and"
            + " the card shows \"Sign-ups closed\".";
    assertEquals(1, unmet(ISSUE_260, List.of(), null, row).lines().size());
    assertEquals(
        List.of(),
        LinkedIssueCriteria.unmet(
                ISSUE_260,
                List.of(),
                List.of(),
                null,
                row,
                List.of(verdict(lockout, "met", "ShiftBoard disables the button")),
                LinkedIssueRecords.standing(
                    LinkedIssueRecords.ofRound(
                        List.of(verdict(lockout, "met", "ShiftBoard disables the button")),
                        ISSUE_260,
                        "h"),
                    List.of(),
                    ISSUE_260,
                    "h"))
            .lines());

    // A finding quotes the changed line, so it still places its line over a met verdict.
    assertEquals(
        1,
        LinkedIssueCriteria.unmet(
                ISSUE_267,
                List.of(),
                List.of(LIMIT),
                null,
                Map.of(),
                List.of(verdict(CRITERION_267_4, "met", "clamped")),
                LinkedIssueRecords.standing(
                    LinkedIssueRecords.ofRound(
                        List.of(verdict(CRITERION_267_4, "met", "clamped")), ISSUE_267, "h"),
                    List.of(),
                    ISSUE_267,
                    "h"))
            .lines()
            .size());
  }

  @Test
  void aLinkedIssueGapWhoseCriterionTheReviewJudgedMetLeaves() {
    var carried =
        "Linked issue #281: Rejects manifest batches larger than 500 vehicles with HTTP 413 — the"
            + " review of the diff found it unmet: handleManifest takes any number of vehicles";
    var description = "The description says the allocator persists holds; nothing stores them.";
    var pointing =
        "Linked issue #281: "
            + CRITERION_281_4
            + LinkedIssueCriteria.FINDING_SEPARATOR
            + "**HIGH:** no size limit (`go/handler.go:12`)";
    var otherCriterion =
        "Linked issue #281: The assigned driver receives an SMS naming the lane — nothing sends"
            + " an SMS.";
    var gaps = List.of(carried, description, pointing, otherCriterion);
    var met = List.of(verdict(CRITERION_281_4, "met", "maxManifestVehicles = 500"));

    assertEquals(
        List.of(description, pointing, otherCriterion),
        LinkedIssueCriteria.withoutMet(gaps, ISSUE_281, met));
    assertEquals(gaps, LinkedIssueCriteria.withoutMet(gaps, ISSUE_281, List.of()));
    assertEquals(
        gaps,
        LinkedIssueCriteria.withoutMet(
            gaps, ISSUE_281, List.of(verdict(CRITERION_281_4, "unmet", "x"))));
    // With two issues linked, which one a gap means is a guess: nothing leaves.
    var twoIssues = ISSUE_281.replace("linked to: #281", "linked to: #281, #290");
    assertEquals(gaps, LinkedIssueCriteria.withoutMet(gaps, twoIssues, met));
  }

  @Test
  void verdictsAddNothingWhenTwoIssuesAreLinked() {
    // Which issue a verdict means is a guess then, as it is for a finding or a sentence: no
    // record is stored, and one handed in all the same places no line.
    var twoIssues = ISSUE_281.replace("linked to: #281", "linked to: #281, #290");
    var verdicts = List.of(verdict(CRITERION_281_4, "unmet", "x"));

    assertEquals(List.of(), LinkedIssueRecords.ofRound(verdicts, twoIssues, "h"));
    assertEquals(
        LinkedIssueCriteria.Lines.NONE,
        LinkedIssueCriteria.unmet(
            twoIssues,
            List.of(),
            List.of(LIMIT),
            "The linked issue's HTTP 413 limit on manifest batches is missing.",
            Map.of(),
            verdicts,
            List.of(
                new ReviewResponse.CriterionVerdict(CRITERION_281_4, "unmet", "x", "#281", "h"))));
  }

  private static List<String> verdictLines(List<ReviewResponse.CriterionVerdict> verdicts) {
    return LinkedIssueCriteria.unmet(
            ISSUE_281,
            List.of(),
            List.of(),
            null,
            Map.of(),
            verdicts,
            LinkedIssueRecords.standing(
                LinkedIssueRecords.ofRound(verdicts, ISSUE_281, "h"), List.of(), ISSUE_281, "h"))
        .lines();
  }

  @Test
  void theSummaryNamesACriterionTheReviewJudgedUnmetAndDropsOneItJudgedMet() {
    // #1200, end to end: go #292's verdicts reach the rendered section; a gap the summary call
    // carried for a criterion the review now judges met leaves it.
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .highestRisk(RiskLevel.LOW)
            .build();
    var sweep =
        "Holds that pass their expiry are released by a periodic sweep and the lane capacity is"
            + " freed";
    var carried = "Linked issue #281: " + sweep + " — no changed file runs a sweep.";
    var summary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("Adds a Go lane allocator. Issue #281 is linked as the feature ticket.")
            .descriptionGaps(List.of(carried))
            .build();

    var verdicts =
        List.of(
            verdict(CRITERION_281_4, "unmet", "handleManifest takes any size"),
            verdict(sweep, "met", "sweep() in go/allocator.go"));
    var rendered =
        new PrSummaryGenerator(false)
            .generate(
                4,
                50,
                0,
                List.of(),
                new CiFailureOverview.Overview(summary, ""),
                result,
                PrSummaryGenerator.DescriptionSources.builder()
                    .linkedIssues(ISSUE_281)
                    .criterionVerdicts(verdicts)
                    .records(
                        LinkedIssueRecords.standing(
                            LinkedIssueRecords.ofRound(verdicts, ISSUE_281, "h"),
                            List.of(),
                            ISSUE_281,
                            "h"))
                    .build());

    assertTrue(
        rendered.contains(
            "- Linked issue #281: " + CRITERION_281_4 + " — unmet: handleManifest takes any size"),
        rendered);
    assertFalse(rendered.contains("no changed file runs a sweep"), rendered);
  }

  @Test
  void aQuotedPassageOfEitherKindIsReadWhereverItStarts() {
    var text = "it \"keeps 'rows\" for. a day' and \"more\"";

    assertEquals(
        List.of(
            new QuotedPassages.Passage(3, 16),
            new QuotedPassages.Passage(10, 28),
            new QuotedPassages.Passage(33, 39)),
        LinkedIssueCriteria.quotes(text));
  }

  /** Single quotes that open a passage nothing closes: the line is not read again from each. */
  @Test
  void aLongTextOfUnclosedQuotesIsReadOnce() {
    var text = " 'a".repeat(130_000) + " \"kept\"";

    assertEquals(
        List.of(new QuotedPassages.Passage(390_001, 390_007)),
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> LinkedIssueCriteria.quotes(text)));
  }
}
