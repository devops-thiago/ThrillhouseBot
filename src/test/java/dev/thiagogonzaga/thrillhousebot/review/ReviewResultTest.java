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

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewResultTest {

  @Test
  void hasIssuesShouldReturnTrueWhenFindingsNotEmpty() {
    var findings = List.of(new Finding(RiskLevel.LOW, "f", 1, "t", "d", null, null));

    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .highestRisk(RiskLevel.LOW)
            .firstReview(true)
            .build();

    assertTrue(result.hasIssues());
  }

  @Test
  void hasIssuesShouldReturnFalseWhenFindingsEmpty() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    assertFalse(result.hasIssues());
  }

  private static final List<ReviewResult.CiCheck> PENDING_BUILD =
      List.of(new ReviewResult.CiCheck("build", "check-run", "pending", null));

  private static ReviewResult cleanCommentHeldBy(
      List<ReviewResult.CiCheck> offending, boolean unreadable, int omittedFiles) {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
        .firstReview(true)
        .offendingCiChecks(offending)
        .omittedFiles(omittedFiles)
        .ciUnreadable(unreadable)
        .build();
  }

  @Test
  void heldOnCiOnlyWhenAPendingCheckIsAllThatHoldsACleanVerdict() {
    assertTrue(cleanCommentHeldBy(PENDING_BUILD, false, 0).heldOnCiOnly());
  }

  @Test
  void heldOnCiOnlyWhenUnreadableCiIsAllThatHoldsACleanVerdict() {
    assertTrue(cleanCommentHeldBy(List.of(), true, 0).heldOnCiOnly());
  }

  @Test
  void notHeldOnCiWhenTheVerdictIsApproved() {
    var approved =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    assertFalse(approved.heldOnCiOnly());
  }

  @Test
  void notHeldOnCiWhenNothingAboutCiHeldIt() {
    assertFalse(cleanCommentHeldBy(List.of(), false, 0).heldOnCiOnly());
  }

  @Test
  void notHeldOnCiWhenTheDiffWasTruncated() {
    assertFalse(cleanCommentHeldBy(PENDING_BUILD, false, 2).heldOnCiOnly());
  }

  @Test
  void notHeldOnCiWhenFindingsAlsoHoldIt() {
    var withFinding =
        ReviewResult.builder(
                List.of(new Finding(RiskLevel.LOW, "f", 1, "t", "d", null, null)),
                ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .highestRisk(RiskLevel.LOW)
            .firstReview(true)
            .offendingCiChecks(PENDING_BUILD)
            .build();

    assertFalse(withFinding.heldOnCiOnly());
  }

  @Test
  void notHeldOnCiWhenAPreviousFindingIsUnresolved() {
    var unresolved =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .previousStatuses(
                List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", null)))
            .offendingCiChecks(PENDING_BUILD)
            .build();

    assertFalse(unresolved.heldOnCiOnly());
  }

  @Test
  void atEqualSeverityTheMoreConfidentFindingRanksFirst() {
    // Confidence orders HIGH, MEDIUM, LOW, so the ascending tie-break puts HIGH first.
    var medium = new Finding(RiskLevel.MEDIUM, Confidence.MEDIUM, "a", 1, "Medium", "", null, null);
    var high = new Finding(RiskLevel.MEDIUM, Confidence.HIGH, "b", 2, "High", "", null, null);
    var result =
        ReviewResult.builder(List.of(medium, high), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .mediumCount(2)
            .highestRisk(RiskLevel.MEDIUM)
            .firstReview(true)
            .build();

    assertEquals(List.of(high, medium), result.keyFindings());
  }

  @Test
  void keyFindingsShouldExcludeLowConfidenceFindingsRoutedToDoubleCheck() {
    var inline = new Finding(RiskLevel.HIGH, Confidence.HIGH, "a", 1, "Inline", "", null, null);
    var summaryOnly =
        new Finding(RiskLevel.MEDIUM, Confidence.LOW, "b", 2, "Double-check", "", null, null);
    var result =
        ReviewResult.builder(
                List.of(inline, summaryOnly), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .highCount(1)
            .mediumCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    assertEquals(List.of(inline), result.keyFindings());
    assertEquals(List.of(summaryOnly), result.doubleCheckFindings());
  }

  @Test
  void totalFindingsShouldReturnListSize() {
    var findings =
        List.of(
            new Finding(RiskLevel.CRITICAL, "a", 1, "C", "", null, null),
            new Finding(RiskLevel.HIGH, "b", 2, "H", "", null, null),
            new Finding(RiskLevel.MEDIUM, "c", 3, "M", "", null, null));

    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .criticalCount(1)
            .highCount(1)
            .mediumCount(1)
            .highestRisk(RiskLevel.CRITICAL)
            .build();

    assertEquals(3, result.totalFindings());
  }

  @Test
  void totalFindingsShouldReturnZeroForEmptyList() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    assertEquals(0, result.totalFindings());
  }

  @Test
  void compactConstructorShouldDefensivelyCopyLists() {
    var mutableFindings = new ArrayList<Finding>();
    mutableFindings.add(new Finding(RiskLevel.LOW, "f", 1, "t", "d", null, null));
    var mutableStatuses = new ArrayList<ReviewResult.PreviousFindingStatus>();
    mutableStatuses.add(new ReviewResult.PreviousFindingStatus(1, "resolved", "done"));

    var result =
        ReviewResult.builder(mutableFindings, ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .highestRisk(RiskLevel.LOW)
            .firstReview(true)
            .previousStatuses(mutableStatuses)
            .build();

    // Mutate the original lists — the record's lists should be unaffected
    mutableFindings.add(new Finding(RiskLevel.HIGH, "g", 2, "x", "y", null, null));
    mutableStatuses.add(new ReviewResult.PreviousFindingStatus(2, "unresolved", "nope"));

    assertEquals(1, result.findings().size());
    assertEquals(1, result.previousStatuses().size());
    assertNotSame(mutableFindings, result.findings());
    assertNotSame(mutableStatuses, result.previousStatuses());
  }

  @Test
  void compactConstructorShouldDeriveNullReviewStateFromHighestRisk() {
    var findings = List.of(new Finding(RiskLevel.HIGH, "f", 1, "t", "d", null, null));

    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(null))
            .highCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    assertEquals(ReviewState.REQUEST_CHANGES, result.reviewState());
  }

  @Test
  void compactConstructorShouldDeriveApproveWhenStateAndRiskAreNull() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(null)).firstReview(true).build();

    assertEquals(ReviewState.APPROVE, result.reviewState());
  }

  @Test
  void truncationDisclosureIsEmptyWhenNothingWasOmitted() {
    assertEquals("", ReviewResult.truncationDisclosure(0));
  }

  @Test
  void truncationDisclosureDisclosesTheOmittedCountWithoutReviewFraming() {
    var disclosure = ReviewResult.truncationDisclosure(48);

    // Leads with a blank-line separator so it appends cleanly after a command's own footer, and
    // shares the omitted-file clause with the review banner...
    assertTrue(disclosure.startsWith("\n\n"), disclosure);
    assertTrue(
        disclosure.contains("48 file(s) were omitted because the diff exceeded the size budget"),
        disclosure);
    assertTrue(disclosure.contains("partial coverage"), disclosure);
    // ...but drops the review-only "findings and verdict" framing, which is wrong for a
    // description / changelog entry / doc suggestion.
    assertFalse(disclosure.contains("findings and verdict"), disclosure);
    assertFalse(disclosure.contains("partial review"), disclosure);
  }

  @Test
  void truncationDisclosureTreatsASummaryFlagOnlyDetailAsEmpty() {
    // #516 — the disclosure's framing ("Large PR — partial coverage … covers only part of the
    // diff") is about per-file gaps. A detail whose only content is a summary flag means the
    // findings cover the whole diff, so this surface must render nothing.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of(), List.of(), SummaryDegradation.RESPONSE_CUT);

    assertEquals("", ReviewResult.truncationDisclosure(0, detail));
    // The guard's null arm behaves like an empty detail, and a detail with file gaps still
    // discloses even when the caller's count is zero — the names are the coverage truth.
    assertEquals("", ReviewResult.truncationDisclosure(0, null));
    var clippedOnly =
        new ReviewResult.TruncationDetail(
            List.of(), List.of("clipped.java"), List.of(), List.of(), SummaryDegradation.NONE);
    assertTrue(
        ReviewResult.truncationDisclosure(0, clippedOnly).contains("partially analyzed"),
        ReviewResult.truncationDisclosure(0, clippedOnly));
  }

  @Test
  void truncationDisclosureStillRendersWhenFileGapsAccompanyTheSummaryCut() {
    // With a real file gap the partial-coverage framing is correct, and the summary cut folds in
    // as one more clause — the flag-only guard must not suppress this shape.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("omitted.java"),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.RESPONSE_CUT);

    var disclosure = ReviewResult.truncationDisclosure(1, detail);

    assertTrue(disclosure.contains("partial coverage"), disclosure);
    assertTrue(disclosure.contains("omitted.java"), disclosure);
    assertTrue(disclosure.contains("the summary was shortened"), disclosure);
  }

  /**
   * #455 — the recognizer decides whether a prior review body is the bot's own verdict prose (and
   * so must never be fed back to the model as a "previous finding") or someone else's text, which
   * must be kept. It has to match every count the generator can emit, in the shape a stored review
   * body arrives in.
   */
  @Test
  void isUnresolvedPreviousMessageShouldMatchTheGeneratedSentenceForAnyCount() {
    for (var count : List.of(1L, 2L, 47L)) {
      assertTrue(
          ReviewResult.isUnresolvedPreviousMessage(ReviewResult.unresolvedPreviousMessage(count)),
          "count " + count);
    }
    assertTrue(
        ReviewResult.isUnresolvedPreviousMessage(
            "  " + ReviewResult.unresolvedPreviousMessage(3) + "  "),
        "a stored review body keeps its surrounding whitespace");
  }

  /**
   * The bodies this recognizer reads were written by whichever release was deployed when the round
   * ran, so on a release that changes the sentence the stored bodies still carry the old wording.
   * Failing to recognize one hands the bot its own status prose back as a previous finding — #455's
   * failure mode — for every round until a fresh one overwrites the body.
   */
  @Test
  void isUnresolvedPreviousMessageShouldMatchThePreviousReleasesWording() {
    var legacy =
        "No new issues in this revision, but 3 previous finding(s) remain unresolved — fix them,"
            + " or reply on their review thread (where one exists) with why they are deferred.";

    assertTrue(
        ReviewResult.isUnresolvedPreviousMessage(legacy),
        "a body written by the previously deployed release is still the bot's own prose");
  }

  /**
   * #918 — the sentence released since #548 carried a Java-shaped example locator, which read as a
   * real file on C and Rust pull requests. Bodies it wrote are still on those pull requests, so the
   * recognizer keeps accepting that wording while the producer no longer emits it.
   */
  @Test
  void unresolvedPreviousMessageNamesNoLanguageShapedExamplePathButRecognizesTheOneItUsedTo() {
    var message = ReviewResult.unresolvedPreviousMessage(15);
    assertFalse(message.contains("path/to/File.java"), message);
    assertFalse(message.contains(".java"), message);
    // The clearing comment is no longer spelt out here, under a login the deployment may not have.
    assertFalse(message.contains("@thrillhousebot"), message);
    var defaultLogin =
        "No new issues in this revision, but 15 previous finding(s) remain unresolved — fix them,"
            + " or reply on their review thread with why they are deferred. A finding listed only"
            + " under \"Things to double-check\" has no thread: clear it by commenting"
            + " `@thrillhousebot resolved <path>:<line> — <the finding's title>` on this PR, with"
            + " the path and line the summary prints for it.";
    assertTrue(
        ReviewResult.isUnresolvedPreviousMessage(defaultLogin),
        "the wording of v0.9.3 is still the bot's own prose");

    var released =
        "No new issues in this revision, but 15 previous finding(s) remain unresolved — fix them,"
            + " or reply on their review thread with why they are deferred. A finding listed only"
            + " under \"Things to double-check\" has no thread: clear it by commenting"
            + " `@thrillhousebot resolved path/to/File.java:42 — <the finding's title>` on this PR.";
    assertTrue(
        ReviewResult.isUnresolvedPreviousMessage(released),
        "a body an earlier release wrote is still the bot's own prose");
  }

  @Test
  void truncationDetailToleratesANullPatchlessList() {
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(),
            List.of(),
            null,
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            VerificationCoverage.EMPTY);

    assertEquals(List.of(), detail.patchlessFileNames());
    assertFalse(detail.hasFileGaps());
  }

  @Test
  void coverageGapClauseNamesPatchlessFilesWithoutBlamingTheBudget() {
    // #628: a file GitHub returned no patch text for was never over any budget — there was
    // nothing to review. The clause must say so, not tell the reader the review ran out of room.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(),
            List.of(),
            List.of("assets/logo.png"),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            VerificationCoverage.EMPTY);

    var clause = ReviewResult.coverageGapClause(1, detail);

    assertFalse(clause.contains("review budget"), clause);
    assertFalse(clause.contains("size budget"), clause);
    assertTrue(
        clause.contains(
            "1 file(s) could not be reviewed because GitHub provided no diff content for them"
                + " — binary files, or text diffs too large to display (`assets/logo.png`)"),
        clause);
  }

  @Test
  void coverageGapClauseKeepsTheBudgetWordingForTrueOmissionsAlongsidePatchlessFiles() {
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("big.java"),
            List.of(),
            List.of("blob.bin"),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            VerificationCoverage.EMPTY);

    var clause = ReviewResult.coverageGapClause(2, detail);

    assertTrue(
        clause.contains(
            "1 file(s) were omitted entirely (`big.java`) because the diff exceeded the review"
                + " budget"),
        clause);
    assertTrue(clause.contains("no diff content for them"), clause);
    assertTrue(clause.contains("(`blob.bin`)"), clause);
  }

  @Test
  void coverageGapBriefCountsPatchlessFilesUnderTheirOwnLabel() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(2)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of(),
                    List.of(),
                    List.of("a.png", "b.bin"),
                    List.of(),
                    List.of(),
                    List.of(),
                    SummaryDegradation.NONE,
                    VerificationCoverage.EMPTY))
            .build();

    var brief = result.coverageGapBrief();

    assertEquals("2 file(s) without diff content from GitHub", brief);
  }

  @Test
  void truncationDisclosureRendersForAPatchlessOnlyDetail() {
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(),
            List.of(),
            List.of("a.png"),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            VerificationCoverage.EMPTY);

    var disclosure = ReviewResult.truncationDisclosure(1, detail);

    assertTrue(detail.hasFileGaps(), "a patchless file is a real per-file coverage gap");
    assertFalse(
        detail.isEmpty(),
        "isEmpty() delegates to hasFileGaps(), so a patchless-only detail must not read as empty");
    assertTrue(disclosure.contains("partial coverage"), disclosure);
    assertTrue(disclosure.contains("a.png"), disclosure);
    assertFalse(disclosure.contains("budget"), disclosure);
  }

  // A file's name is the pull request author's text: in a code span it mentions and renders
  // nothing, and one holding a pipe, which gets no span, is escaped text.
  @Test
  void coverageGapClausePutsEachFileNameInACodeSpan() {
    var names = new java.util.ArrayList<String>();
    names.add("x/@victim");
    names.add("<img src=x>`.txt");
    for (var i = 0; i < 9; i++) {
      names.add("f" + i);
    }
    var detail =
        new ReviewResult.TruncationDetail(
            names, List.of("a\n# b"), List.of(), List.of(), SummaryDegradation.NONE);

    var clause = ReviewResult.coverageGapClause(12, detail);

    assertTrue(
        clause.contains(
            "(`x/@victim`, `<img src=x>.txt`, `f0`, `f1`, `f2`, `f3`, `f4`, `f5`, `f6`, `f7`,"
                + " +1 more)"),
        clause);
    assertTrue(clause.contains("only partially analyzed (`a # b`)"), clause);
    assertTrue(
        ReviewResult.coverageGapClause(
                2,
                new ReviewResult.TruncationDetail(
                    List.of("x/@victim|y", "a|b.txt"),
                    List.of(),
                    List.of(),
                    List.of(),
                    SummaryDegradation.NONE))
            .contains(
                "(<code>x&#47;&#64;<span></span>victim&#124;y</code>, <code>a&#124;b&#46;txt</code>)"));
  }

  @Test
  void coverageGapClauseNamesTheSpendCeilingSeparatelyFromTheBudgetOmissions() {
    // #499: files skipped because the review's token spend ceiling was reached have a different
    // cause — and a different operator fix — than files the diff budget dropped, so the rendered
    // disclosure must name the ceiling (and its knob) rather than folding them into the budget
    // wording.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("a.java"),
            List.of("b.java"),
            List.of("c.java", "d.java"),
            List.of(),
            SummaryDegradation.NONE);

    var clause = ReviewResult.coverageGapClause(4, detail);

    assertTrue(clause.contains("1 file(s) were omitted entirely (`a.java`)"), clause);
    assertTrue(clause.contains("1 file(s) were only partially analyzed (`b.java`)"), clause);
    assertTrue(
        clause.contains(
            "2 file(s) were not reviewed because the review's token spend ceiling"
                + " (REVIEW_MAX_TOKENS_PER_REVIEW) was reached (`c.java`, `d.java`)"),
        clause);
  }

  @Test
  void coverageGapClauseWithOnlySpendCeilingSkipsDropsTheBudgetWording() {
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of("c.java"), List.of(), SummaryDegradation.NONE);

    var clause = ReviewResult.coverageGapClause(1, detail);

    assertFalse(clause.contains("review budget"), clause);
    assertTrue(clause.contains("token spend ceiling"), clause);
    assertTrue(clause.contains("REVIEW_MAX_TOKENS_PER_REVIEW"), clause);
  }

  @Test
  void coverageGapBriefCountsSpendCeilingSkipsAsTheirOwnClass() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(2)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of("a.java"),
                    List.of(),
                    List.of("c.java"),
                    List.of(),
                    SummaryDegradation.NONE))
            .build();

    var brief = result.coverageGapBrief();

    assertTrue(brief.contains("1 file(s) omitted"), brief);
    assertTrue(brief.contains("1 file(s) skipped at the token spend ceiling"), brief);
  }

  @Test
  void coverageGapClauseNamesTheCallFailureSeparatelyFromTheBudgetOmissions() {
    // #655: files whose review call failed all its retries fit the diff budget fine, so the
    // budget wording — and its implied remedy, raising the input budget — is wrong for them. The
    // clause must say the call did not complete, matching the summary overview's per-file note.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("a.java"),
            List.of(),
            List.of(),
            List.of(),
            List.of("failed.java"),
            SummaryDegradation.NONE);

    var clause = ReviewResult.coverageGapClause(2, detail);

    assertTrue(clause.contains("1 file(s) were omitted entirely (`a.java`)"), clause);
    assertTrue(
        clause.contains(
            "1 file(s) were not reviewed because the review call for them did not complete"
                + " (`failed.java`)"),
        clause);
  }

  @Test
  void coverageGapClauseWithOnlyCallFailuresDropsTheBudgetWording() {
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of("failed.java"),
            SummaryDegradation.NONE);

    var clause = ReviewResult.coverageGapClause(1, detail);

    assertFalse(clause.contains("review budget"), clause);
    assertTrue(clause.contains("the review call for them did not complete"), clause);
  }

  @Test
  void coverageGapBriefCountsCallFailuresAsTheirOwnClass() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(1)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of("failed.java"),
                    SummaryDegradation.NONE))
            .build();

    var brief = result.coverageGapBrief();

    assertTrue(brief.contains("1 file(s) not reviewed (review call did not complete)"), brief);
  }

  @Test
  void truncationDetailWithOnlyCallFailuresIsNotEmpty() {
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of("failed.java"),
            SummaryDegradation.NONE);
    assertFalse(detail.isEmpty());
    assertTrue(detail.hasFileGaps());
    // The pre-#655 convenience constructor carries no call failures.
    assertEquals(
        List.of(),
        new ReviewResult.TruncationDetail(
                List.of("a.java"), List.of(), List.of(), List.of(), SummaryDegradation.NONE)
            .callFailedFileNames());
  }

  @Test
  void coverageGapClauseDisclosesAnUnverifiedFindingSet() {
    // #623: a finding set the second-pass audit never screened must not read exactly like a
    // verified one, so the clause states the count and that the findings post as raised.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("a.java"),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            new VerificationCoverage(7, 0));

    var clause = ReviewResult.coverageGapClause(1, detail);

    assertTrue(clause.contains("1 file(s) were omitted entirely (`a.java`)"), clause);
    assertTrue(
        clause.contains(
            "the 7 finding(s) were NOT verified by the second-pass audit — no verdicts were"
                + " returned, so each posts marked as such with its confidence capped at medium"),
        clause);
  }

  @Test
  void coverageGapClauseDisclosesPartialVerificationWithItsCounts() {
    // #617's salvage means some findings were verified and others not; the clause carries the
    // honest X-of-Y instead of collapsing the state into verified-or-not.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("a.java"),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            new VerificationCoverage(10, 6));

    var clause = ReviewResult.coverageGapClause(1, detail);

    assertTrue(
        clause.contains("the second-pass finding verification only covered 6 of the 10 finding(s)"),
        clause);
    assertTrue(clause.contains("the remaining 4 post unverified"), clause);
    // #885: the banner states the same per-finding outcome each unverified finding carries.
    assertTrue(clause.contains("each marked as such with its confidence capped at medium"), clause);
  }

  @Test
  void coverageGapBriefCountsVerificationCoverageAsItsOwnEntry() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(1)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of("a.java"),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    SummaryDegradation.NONE,
                    new VerificationCoverage(5, 2)))
            .build();

    var brief = result.coverageGapBrief();

    assertTrue(brief.contains("1 file(s) omitted"), brief);
    assertTrue(brief.contains("verification covered 2 of 5 finding(s)"), brief);
  }

  @Test
  void coverageGapBriefStatesAWhollyUnverifiedFindingSet() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(1)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of("a.java"),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    SummaryDegradation.NONE,
                    new VerificationCoverage(4, 0)))
            .build();

    var brief = result.coverageGapBrief();

    assertTrue(brief.contains("4 finding(s) unverified (no verdicts returned)"), brief);
  }

  @Test
  void fullVerificationCoverageRendersNoClauseAnywhere() {
    // The common case must not change: a verification that ran to completion adds nothing to the
    // clause, the brief, or the detail's emptiness.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            new VerificationCoverage(5, 5));

    assertTrue(detail.isEmpty());
    assertFalse(detail.hasFileGaps());
    assertFalse(ReviewResult.coverageGapClause(0, detail).contains("verif"));
  }

  @Test
  void truncationDetailWithOnlyAVerificationGapIsNotEmptyButHasNoFileGap() {
    // Same shape as the summary degradation (#516): trust, not coverage — the per-file surfaces
    // treat the detail as empty while the banner, clause and brief still disclose it.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            new VerificationCoverage(3, 0));

    assertFalse(detail.isEmpty());
    assertFalse(detail.hasFileGaps());
    assertEquals("", ReviewResult.truncationDisclosure(0, detail));
    // The pre-#623 convenience constructor carries full coverage, so no clause renders.
    assertEquals(
        VerificationCoverage.EMPTY,
        new ReviewResult.TruncationDetail(
                List.of(), List.of(), List.of(), List.of(), List.of(), SummaryDegradation.NONE)
            .verification());
  }

  @Test
  void verificationNoticeAndBriefCarryTheCounts() {
    var none = new VerificationCoverage(9, 0);
    var partial = new VerificationCoverage(9, 4);

    var notice = ReviewResult.verificationNotice(none);
    assertTrue(notice.startsWith("> ⚠️ **Findings not fully verified.**"), notice);
    assertTrue(notice.contains("The 9 finding(s) were NOT verified"), notice);

    var partialNotice = ReviewResult.verificationNotice(partial);
    assertTrue(partialNotice.contains("only covered 4 of the 9 finding(s)"), partialNotice);

    assertEquals(
        "The 9 finding(s) were not verified (no verdicts were returned).",
        ReviewResult.verificationBrief(none));
    assertEquals(
        "Verification covered 4 of 9 finding(s); the rest posted unverified.",
        ReviewResult.verificationBrief(partial));
  }

  @Test
  void coverageGapClauseKeepsTheLegacyCountAlongsideASummaryCut() {
    // #659 probe B: on the legacy path (count known, no names) a detail carrying only a summary
    // degradation skipped the numeric fallback, and nothing below it read the int — the reader
    // was told the summary was shortened and never that files went unreviewed.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of(), List.of(), SummaryDegradation.RESPONSE_CUT);

    var clause = ReviewResult.coverageGapClause(3, detail);

    assertTrue(
        clause.contains("3 file(s) were omitted because the diff exceeded the size budget"),
        clause);
    assertTrue(clause.contains("the summary was shortened"), clause);
  }

  @Test
  void coverageGapClauseKeepsTheLegacyCountAlongsideACeilingSkippedSummary() {
    // #659 probe C: same drop with the ceiling flavor of the summary degradation.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of(), List.of(), SummaryDegradation.SKIPPED_AT_CEILING);

    var clause = ReviewResult.coverageGapClause(3, detail);

    assertTrue(
        clause.contains("3 file(s) were omitted because the diff exceeded the size budget"),
        clause);
    assertTrue(clause.contains("the summary was skipped"), clause);
  }

  @Test
  void coverageGapClauseWithAZeroCountAndOnlyASummaryCutSkipsTheLegacyClause() {
    // Summary-only degradation with nothing omitted: no count to disclose, so the clause is the
    // degradation alone.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of(), List.of(), SummaryDegradation.RESPONSE_CUT);

    var clause = ReviewResult.coverageGapClause(0, detail);

    assertFalse(clause.contains("size budget"), clause);
    assertTrue(clause.contains("the summary was shortened"), clause);
  }

  @Test
  void coverageGapClauseWithAnEmptyDetailStillRendersTheLegacyCount() {
    // #659 probe A: the empty-detail fallback is unchanged.
    var clause = ReviewResult.coverageGapClause(3, ReviewResult.TruncationDetail.EMPTY);

    assertEquals("3 file(s) were omitted because the diff exceeded the size budget", clause);
  }

  @Test
  void coverageGapClauseDoesNotAddTheLegacyCountWhenFileGapsAreNamed() {
    // With names known the count is already accounted for per class — adding the numeric clause
    // would double-report the same files.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("a.java"), List.of(), List.of(), List.of(), SummaryDegradation.RESPONSE_CUT);

    var clause = ReviewResult.coverageGapClause(1, detail);

    assertTrue(clause.contains("omitted entirely (`a.java`)"), clause);
    assertFalse(clause.contains("size budget"), clause);
  }

  @Test
  void coverageGapClauseKeepsTheLegacyCountForTheFilesTheDetailDoesNotName() {
    // #785: the legacy lane names its patchless files but knows its line-cap omissions only as a
    // count. A named class must not swallow the count of the files it does not name — the reader
    // would be told about the binary and never that two more files went unreviewed.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(),
            List.of(),
            List.of("assets/logo.png"),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            VerificationCoverage.EMPTY);

    var clause = ReviewResult.coverageGapClause(3, detail);

    assertTrue(
        clause.contains("2 file(s) were omitted because the diff exceeded the size budget"),
        clause);
    assertTrue(clause.contains("(`assets/logo.png`)"), clause);
  }

  @Test
  void coverageGapBriefKeepsTheLegacyCountForTheFilesTheDetailDoesNotName() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(3)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of(),
                    List.of(),
                    List.of("assets/logo.png"),
                    List.of(),
                    List.of(),
                    List.of(),
                    SummaryDegradation.NONE,
                    VerificationCoverage.EMPTY))
            .build();

    var brief = result.coverageGapBrief();

    assertEquals("2 file(s) omitted, 1 file(s) without diff content from GitHub", brief);
  }

  /**
   * #785 review: the unnamed remainder is clamped at zero, not subtracted into the named omissions.
   * With clipped files the six classes can name more files than the omitted count holds, and
   * computing the omitted figure as {@code omittedFiles - (namedFileGaps() - omitted names)} would
   * then report fewer omitted files than the detail itself names.
   */
  @Test
  void coverageGapBriefKeepsTheNamedOmissionsWhenClippedFilesOutnumberTheCount() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(2)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of("a.java", "b.java"),
                    List.of("x.java", "y.java"),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    SummaryDegradation.NONE,
                    VerificationCoverage.EMPTY))
            .build();

    assertEquals("2 file(s) omitted, 2 file(s) partially analyzed", result.coverageGapBrief());
  }

  @Test
  void truncationDetailNormalizesNullListsToEmpty() {
    var detail = new ReviewResult.TruncationDetail(null, null, null, null, null, null);
    assertTrue(detail.isEmpty());
    assertEquals(List.of(), detail.spendCeilingSkippedFileNames());
    assertEquals(List.of(), detail.responseCutFileNames());
    assertEquals(List.of(), detail.callFailedFileNames());
    assertEquals(
        SummaryDegradation.NONE,
        detail.summaryDegradation(),
        "a null degradation normalizes to NONE");
  }

  @Test
  void coverageGapClauseNamesTheResponseCutClassWithTheCapAndTheKeptFindings() {
    // #500: a salvaged batch's files were reviewed up to the cut — the clause must say the
    // response was cut (naming the cap) and that the findings up to the cut were kept, not fold
    // them into the budget or ceiling wording.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("a.java"), List.of(), List.of(), List.of("cut.java"), SummaryDegradation.NONE);

    var clause = ReviewResult.coverageGapClause(2, detail);

    assertTrue(clause.contains("1 file(s) were omitted entirely (`a.java`)"), clause);
    assertTrue(
        clause.contains(
            "1 file(s) were only partially reviewed because the model's response was cut at its"
                + " length cap (max-output-tokens) — findings up to the cut were kept (`cut.java`)"),
        clause);
  }

  @Test
  void coverageGapBriefCountsResponseCutFilesAsTheirOwnClass() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(1)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of(), List.of(), List.of(), List.of("cut.java"), SummaryDegradation.NONE))
            .build();

    var brief = result.coverageGapBrief();

    assertTrue(
        brief.contains("1 file(s) partially reviewed (response cut at the length cap)"), brief);
  }

  @Test
  void truncationDetailWithOnlyResponseCutFilesIsNotEmpty() {
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of(), List.of("cut.java"), SummaryDegradation.NONE);
    assertFalse(detail.isEmpty());
    // The canonical constructor with an empty response-cut list keeps the pre-#500 shape.
    assertTrue(
        new ReviewResult.TruncationDetail(
                List.of(), List.of(), List.of(), List.of(), SummaryDegradation.NONE)
            .isEmpty());
  }

  @Test
  void coverageGapClauseNamesTheSummaryCutAlongsideFileGaps() {
    // #500 scope A: when the summary call's response was cut too, the clause must say so in the
    // posted review — naming both knobs (the summary runs on the concise model) and making clear
    // the findings themselves are complete — instead of leaving the cut log-only while the
    // sibling ceiling degradation of the same lane discloses itself.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("a.java"), List.of(), List.of(), List.of(), SummaryDegradation.RESPONSE_CUT);

    var clause = ReviewResult.coverageGapClause(1, detail);

    assertTrue(clause.contains("1 file(s) were omitted entirely (`a.java`)"), clause);
    assertTrue(
        clause.contains(
            "the summary was shortened because the model's response was cut at its length cap"
                + " (max-output-tokens / REVIEW_CONCISE_MAX_OUTPUT_TOKENS) — the findings"
                + " themselves are complete"),
        clause);
  }

  @Test
  void coverageGapBriefMarksTheSummaryCut() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(1)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of("a.java"),
                    List.of(),
                    List.of(),
                    List.of(),
                    SummaryDegradation.RESPONSE_CUT))
            .build();

    var brief = result.coverageGapBrief();

    assertTrue(brief.contains("1 file(s) omitted"), brief);
    assertTrue(brief.contains("summary shortened (response cut at the length cap)"), brief);
  }

  @Test
  void truncationDetailWithOnlyTheSummaryCutIsNotEmpty() {
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of(), List.of(), SummaryDegradation.RESPONSE_CUT);
    assertFalse(detail.isEmpty());
    // The canonical constructor with no degradation keeps the pre-summary-cut shape.
    assertEquals(
        SummaryDegradation.NONE,
        new ReviewResult.TruncationDetail(
                List.of(), List.of(), List.of(), List.of(), SummaryDegradation.NONE)
            .summaryDegradation());
  }

  @Test
  void truncationDetailWithOnlyTheCeilingSkippedSummaryIsNotEmpty() {
    // #518: like the summary cut, the ceiling-skipped summary must defeat the EMPTY guards so
    // the summary-aware surfaces render it...
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of(), List.of(), SummaryDegradation.SKIPPED_AT_CEILING);
    assertFalse(detail.isEmpty());
    // ...while the per-file surfaces treat it as gap-free, exactly like the cut flavor (#516).
    assertFalse(detail.hasFileGaps());
    // The single slot keeps the two flavors mutually exclusive by construction.
    assertEquals(
        SummaryDegradation.RESPONSE_CUT,
        new ReviewResult.TruncationDetail(
                List.of(), List.of(), List.of(), List.of(), SummaryDegradation.RESPONSE_CUT)
            .summaryDegradation());
  }

  @Test
  void coverageGapClauseNamesTheCeilingSkippedSummaryAlongsideFileGaps() {
    // #518: when the summary call was skipped at the token spend ceiling, the clause must say so
    // in the posted review — naming the ceiling knob and making clear the findings themselves are
    // complete — instead of leaving the degradation log-only.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("a.java"),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.SKIPPED_AT_CEILING);

    var clause = ReviewResult.coverageGapClause(1, detail);

    assertTrue(clause.contains("1 file(s) were omitted entirely (`a.java`)"), clause);
    assertTrue(
        clause.contains(
            "the summary was skipped because the review's token spend ceiling"
                + " (REVIEW_MAX_TOKENS_PER_REVIEW) was reached — the findings themselves are"
                + " complete"),
        clause);
  }

  @Test
  void coverageGapBriefMarksTheCeilingSkippedSummary() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(1)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of("a.java"),
                    List.of(),
                    List.of(),
                    List.of(),
                    SummaryDegradation.SKIPPED_AT_CEILING))
            .build();

    var brief = result.coverageGapBrief();

    assertTrue(brief.contains("1 file(s) omitted"), brief);
    assertTrue(brief.contains("summary skipped (token spend ceiling reached)"), brief);
  }

  @Test
  void aFailedSummaryIsASummaryDegradationWithNoFileGap() {
    // #851: like the cut and ceiling flavors, it defeats the EMPTY guards without claiming a gap.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of(), List.of(), SummaryDegradation.SUMMARY_FAILED);
    assertFalse(detail.isEmpty());
    assertFalse(detail.hasFileGaps());
    assertEquals("", ReviewResult.truncationDisclosure(0, detail));
  }

  @Test
  void coverageGapClauseNamesTheFailedSummaryAlongsideFileGaps() {
    var detail =
        new ReviewResult.TruncationDetail(
            List.of("a.java"), List.of(), List.of(), List.of(), SummaryDegradation.SUMMARY_FAILED);

    var clause = ReviewResult.coverageGapClause(1, detail);

    assertTrue(clause.contains("1 file(s) were omitted entirely (`a.java`)"), clause);
    assertTrue(
        clause.contains(
            "the summary was not generated because the summary call failed after its retries —"
                + " the findings themselves are complete"),
        clause);
  }

  @Test
  void coverageGapBriefMarksTheFailedSummary() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(1)
            .truncation(
                new ReviewResult.TruncationDetail(
                    List.of("a.java"),
                    List.of(),
                    List.of(),
                    List.of(),
                    SummaryDegradation.SUMMARY_FAILED))
            .build();

    var brief = result.coverageGapBrief();

    assertTrue(brief.contains("1 file(s) omitted"), brief);
    assertTrue(
        brief.contains("summary not generated (summary call failed after its retries)"), brief);
  }

  @Test
  void truncationDisclosureTreatsACeilingSkipFlagOnlyDetailAsEmpty() {
    // #516's guard must hold for the ceiling flavor too: no file gap means no partial-coverage
    // framing, whichever summary flag is set.
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of(), List.of(), SummaryDegradation.SKIPPED_AT_CEILING);

    assertEquals("", ReviewResult.truncationDisclosure(0, detail));
  }

  @Test
  void truncationDetailWithOnlySpendCeilingSkipsIsNotEmpty() {
    var detail =
        new ReviewResult.TruncationDetail(
            List.of(), List.of(), List.of("c.java"), List.of(), SummaryDegradation.NONE);
    assertFalse(detail.isEmpty());
    // The canonical constructor with an empty ceiling-skip list keeps the pre-#499 shape.
    assertTrue(
        new ReviewResult.TruncationDetail(
                List.of(), List.of(), List.of(), List.of(), SummaryDegradation.NONE)
            .isEmpty());
  }

  /**
   * #455 — everything the recognizer accepts is dropped from the previous-findings context, so a
   * near miss costs a maintainer their review body. A human sentence that merely opens with the
   * same words, or that reproduces only the generated ending, is not the bot's own prose.
   */
  @Test
  void isUnresolvedPreviousMessageShouldRejectTextThatOnlyResemblesIt() {
    assertFalse(ReviewResult.isUnresolvedPreviousMessage(null));
    assertFalse(
        ReviewResult.isUnresolvedPreviousMessage(
            "No new issues in this revision, but the null check on line 12 is still wrong."),
        "a human review opening with the same words carries a real finding and must be kept");
    assertFalse(
        ReviewResult.isUnresolvedPreviousMessage(
            "Please clear it by commenting `@thrillhousebot resolved path/to/File.java:42 —"
                + " <the finding's title>` on this PR."),
        "the generated ending without the generated opening is not the sentence");
  }

  /**
   * #548 — a finding raised below the inline-posting bar has no review thread. The comment that
   * clears it is given once per body with the list of what is open, under the deployment's own
   * login ({@code OpenFindingNames.clearingInstruction}), so the status line names no login.
   */
  @Test
  void unresolvedPreviousMessageLeavesTheClearingCommentToTheListUnderIt() {
    var message = ReviewResult.unresolvedPreviousMessage(2);

    assertTrue(message.contains("2 previous finding(s) remain unresolved"), message);
    assertTrue(message.contains("reply on their review thread"), message);
    assertFalse(message.contains("@thrillhousebot"), message);
    assertFalse(
        message.contains("where one exists"),
        "the gap must be closed with a path, not admitted in a parenthetical");
  }

  /**
   * #645 — a result built without the confidence-hold count (every caller that predates it)
   * discloses nothing, so the banner appears only where {@code VerdictBuilder} measured a hold.
   */
  @Test
  void aResultBuiltWithoutTheConfidenceHoldCountDisclosesNothing() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    assertEquals(0, result.blockingWithheldByConfidence());
    assertFalse(result.confidenceHeldTheVerdict());
  }

  /**
   * #645 — the hold banner must name the count, say what a hedge does and does not mean, and point
   * at the mode that already exists for operators who want severity alone to decide. Its check-run
   * form carries the same clause so the two surfaces cannot drift.
   */
  @Test
  void theConfidenceHoldNoticeExplainsTheHedgeAndNamesTheKnob() {
    var notice = ReviewResult.confidenceHoldNotice(2);

    assertTrue(notice.startsWith(ReviewResult.CONFIDENCE_HOLD_LEAD_IN), notice);
    assertTrue(notice.contains("2 finding(s) were severe enough to block on their own"), notice);
    assertTrue(notice.contains("could not be confirmed from the diff alone"), notice);
    assertTrue(notice.contains("not that it was disproven"), notice);
    assertTrue(notice.contains("`REVIEW_BLOCKING_STRICTNESS=strict`"), notice);
    assertTrue(notice.endsWith(System.lineSeparator().repeat(2)), notice);

    var brief = ReviewResult.confidenceHoldBrief(2);
    assertTrue(brief.startsWith("Not blocking: "), brief);
    assertTrue(brief.contains("2 finding(s) were severe enough to block on their own"), brief);
    assertTrue(brief.endsWith("."), brief);
  }

  @Test
  void notHeldOnCiWhenNoStoredEarlierRoundCouldBeRead() {
    var held =
        ReviewResult.builder(
                List.of(),
                new ReviewResult.Verdict(
                    ReviewState.COMMENT, true, ReviewResult.CheckRunSettings.DEFAULT))
            .offendingCiChecks(PENDING_BUILD)
            .build();

    assertTrue(held.ciHoldsApproval());
    assertFalse(held.heldOnCiOnly());
  }

  @Test
  void aBuiltResultStartsAsACompleteFollowUpReviewOfACleanChange() {
    var built =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE)).build();

    assertEquals(
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            new ReviewResult.Verdict(
                ReviewState.APPROVE, false, ReviewResult.CheckRunSettings.DEFAULT),
            false,
            "",
            List.of(),
            List.of(),
            0,
            false,
            true,
            ReviewResult.TruncationDetail.EMPTY,
            0,
            List.of()),
        built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var finding = new Finding(RiskLevel.HIGH, "f", 1, "t", "d", null, null);
    var carried = new Finding(RiskLevel.LOW, "g", 2, "t", "d", null, null);
    var truncation =
        new ReviewResult.TruncationDetail(
            List.of("a.java"),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            SummaryDegradation.NONE,
            VerificationCoverage.EMPTY);
    var original =
        new ReviewResult(
            List.of(finding),
            1,
            2,
            3,
            4,
            RiskLevel.HIGH,
            new ReviewResult.Verdict(
                ReviewState.COMMENT,
                true,
                new ReviewResult.CheckRunSettings(CheckFailOn.ANY, BlockingStrictness.BALANCED)),
            true,
            "summary",
            List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "still there")),
            List.of(new ReviewResult.CiCheck("build", "check-run", "pending", null)),
            5,
            true,
            false,
            truncation,
            6,
            List.of(carried));

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in this test.
    var defaults = ReviewResult.builder(List.of(), ReviewResult.Verdict.of(null)).build();
    for (var component : ReviewResult.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aCopyKeepsTheStateDerivedWhenTheRoundWasBuilt() {
    var critical = new Finding(RiskLevel.CRITICAL, "f", 1, "t", "d", null, null);
    var round =
        ReviewResult.builder(List.of(critical), ReviewResult.Verdict.of(null))
            .criticalCount(1)
            .highestRisk(RiskLevel.CRITICAL)
            .build();

    var copy = round.toBuilder().findings(List.of()).criticalCount(0).highestRisk(null).build();

    assertEquals(ReviewState.fromHighestRisk(RiskLevel.CRITICAL), round.reviewState());
    assertEquals(round.reviewState(), copy.reviewState());
  }

  @Test
  void aCopyChangesOnlyWhatItSets() {
    var original =
        ReviewResult.builder(
                List.of(),
                new ReviewResult.Verdict(
                    ReviewState.COMMENT, true, ReviewResult.CheckRunSettings.DEFAULT))
            .summaryMarkdown("before")
            .omittedFiles(2)
            .build();

    var copy = original.toBuilder().summaryMarkdown("after").build();

    assertEquals("after", copy.summaryMarkdown());
    assertEquals(2, copy.omittedFiles());
    assertTrue(copy.priorRoundsUnreadable());
  }

  @Test
  void aBuilderTakesNoResultWithoutAVerdict() {
    List<Finding> none = List.of();
    var builder = ReviewResult.builder(none, ReviewResult.Verdict.of(ReviewState.APPROVE));

    assertThrows(NullPointerException.class, () -> ReviewResult.builder(none, null));
    assertThrows(NullPointerException.class, () -> builder.verdict(null));
  }

  @Test
  void aBuilderReadsAMissingCiListAndTruncationAsTheRecordDoes() {
    var built =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .offendingCiChecks(null)
            .truncation(null)
            .build();

    assertEquals(List.of(), built.offendingCiChecks());
    assertEquals(ReviewResult.TruncationDetail.EMPTY, built.truncation());
  }

  @Test
  void aVerdictGivenOnlyAStateHasReadableRoundsAndTheDefaultCheckRunSettings() {
    var verdict = ReviewResult.Verdict.of(ReviewState.COMMENT);

    assertEquals(ReviewState.COMMENT, verdict.reviewState());
    assertFalse(verdict.priorRoundsUnreadable());
    assertEquals(ReviewResult.CheckRunSettings.DEFAULT, verdict.checkRunSettings());
  }
}
