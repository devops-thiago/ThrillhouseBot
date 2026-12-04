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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SummaryRibbonTest {

  private final PrSummaryGenerator generator = new PrSummaryGenerator(false);

  @Test
  void leadsTheSummaryWithTheVerdictTheCountsAndTheFacts() {
    var files = List.of(new PrSummaryGenerator.ChangedFile("src/test/java/ATest.java", "added"));
    var round = round(ReviewState.REQUEST_CHANGES, false, RiskLevel.HIGH, RiskLevel.HIGH);

    var summary = generator.generate(1, 5, 0, files, null, round);

    assertTrue(
        summary.startsWith(
            PrSummaryGenerator.SUMMARY_HEADING
                + "\n\n> [!CAUTION]\n> **Request changes** · 2 blocking · 2 high\n\n"
                + "🔴 Critical 0 · 🟠 High 2 · 🟡 Medium 0 · 🔵 Low 0\n"
                + "`Tests touched` `Follow-up`\n\n"
                + SummaryRibbon.END),
        summary);
    assertFalse(summary.contains("Impact:"), summary);
  }

  @ParameterizedTest
  @CsvSource({
    "APPROVE, , **Approve**",
    "APPROVE, LOW, **Comment** · none blocking",
    "COMMENT, MEDIUM, **Comment** · none blocking",
    "REQUEST_CHANGES, CRITICAL, **Request changes** · 1 blocking · 1 critical"
  })
  void statesWhatTheReviewPosts(ReviewState state, RiskLevel risk, String expected) {
    var round = risk == null ? round(state, true) : round(state, true, risk);

    assertEquals(expected, SummaryRibbon.verdict(round, round, 0));
  }

  @Test
  void countsWhatIsStillOpenFromEarlierRounds() {
    var round = round(ReviewState.COMMENT, false);

    assertEquals(
        "**Comment** · 2 open from an earlier review", SummaryRibbon.verdict(round, round, 2));
  }

  @ParameterizedTest
  @CsvSource({
    "CRITICAL, Impact: **critical** (1 critical finding open)",
    "MEDIUM, Impact: **medium** (1 medium finding open)",
    "LOW, Impact: **low** (1 low finding open)"
  })
  void namesTheHighestSeverityOpenWhenAskedTo(RiskLevel risk, String expected) {
    var withImpact =
        new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryRibbon(true, true));

    var summary =
        withImpact.generate(1, 5, 0, List.of(), null, round(ReviewState.COMMENT, true, risk));

    assertTrue(summary.contains(expected), summary);
  }

  @Test
  void countsEveryFindingAtTheHighestSeverityOpen() {
    var withImpact =
        new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryRibbon(true, true));
    var round = round(ReviewState.COMMENT, true, RiskLevel.MEDIUM, RiskLevel.MEDIUM, RiskLevel.LOW);

    var summary = withImpact.generate(1, 5, 0, List.of(), null, round);

    assertTrue(summary.contains("Impact: **medium** (2 medium findings open)"), summary);
  }

  @Test
  void countsDoubleCheckDescriptionGapAndScanFindings() {
    var doubtful =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/A.java", 3, "Maybe", "desc", null, null);
    var scanned =
        new Finding(
            RiskLevel.HIGH,
            "src/B.java",
            7,
            SecurityRule.PRIVILEGED_CONTAINER.iacTitle(),
            "desc\n\n" + SecurityScan.PROVENANCE,
            null,
            null);
    var round =
        new ReviewResult(
            List.of(doubtful, scanned),
            0,
            1,
            0,
            1,
            null,
            ReviewState.REQUEST_CHANGES,
            true,
            "",
            List.of(),
            List.of(),
            0);
    var aiSummary =
        new ReviewResponse.Summary(
            0,
            0,
            0,
            0,
            0,
            null,
            null,
            List.of("The description promises a retry that the change does not add."),
            List.of(),
            List.of(),
            null);

    var summary = generator.generate(2, 5, 0, List.of(), aiSummary, round);

    assertTrue(
        summary.contains("🔵 Low 1 · Double-check 1 · Description gaps 1 · Scan findings 1\n"),
        summary);
  }

  @Test
  void namesACiHoldOnlyWhenCiIsWhatHolds() {
    var check = new ReviewResult.CiCheck("build", "check-run", "pending", null);
    var finding = new Finding(RiskLevel.LOW, "src/A.java", 1, "Nit", "desc", null, null);
    var round =
        new ReviewResult(
            List.of(finding),
            0,
            0,
            0,
            1,
            null,
            ReviewState.COMMENT,
            true,
            "",
            List.of(),
            List.of(check),
            0);

    assertEquals("**Comment** · none blocking", SummaryRibbon.verdict(round, round, 0));
  }

  @Test
  void endsTheFirstSentenceAtPunctuationFollowedByASpace() {
    var summary = withPurpose("Reads config.yaml v2.1 once! It also drops a retry.");

    assertTrue(summary.contains("> Reads config.yaml v2.1 once!\n"), summary);
  }

  @Test
  void doesNotEndTheFirstSentenceAtAnAbbreviation() {
    var first = "Adds a fallback, e.g. a retry, i.e. one more try vs. none, cf. the docs.";

    var summary = withPurpose(first + " Also drops a log.");

    assertTrue(summary.contains("> " + first + "\n"), summary);
  }

  // The excerpt reads sentence ends as the rest of the review does (SentenceBreaks).
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Dr.", "Mr.", "Mrs.", "Ms.", "Prof.", "St.", "Jr.", "Sr.", "E.g.", "I.E.", "vs.", "Vs.",
        "cf.", "Cf."
      })
  void doesNotEndTheFirstSentenceAtATitleOrACapitalisedAbbreviation(String abbreviation) {
    var first = "Fixes the " + abbreviation + " Smith fixture and the retry.";

    var summary = withPurpose(first + " Also drops a log.");

    assertTrue(summary.contains("> " + first + "\n"), summary);
  }

  // The other direction: what ended the excerpt before still ends it.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Adds retries, logging, etc.",
        "Adds retries, logging, Etc.",
        "Waits 500 ms.",
        "Narrows the range to a CIDR.",
        "Is the cache warm?",
        "Compares a != b and reads ?page=2 once."
      })
  void stillEndsTheFirstSentenceWhereItEnds(String first) {
    var summary = withPurpose(first + " It also drops a flag.");

    assertTrue(summary.contains("> " + first + "\n"), summary);
  }

  @Test
  void guardAPathEndingInEtcStillEndsTheSentence() {
    var summary = withPurpose("Moves the files to /etc. It also drops a flag.");

    assertTrue(summary.contains("> Moves the files to /etc.\n"), summary);
  }

  @Test
  void keepsACodeSpanInTheExcerpt() {
    var summary = withPurpose("Adds a `POST /readings` path. It also drops a flag.");

    assertTrue(summary.contains("> Adds a `POST /readings` path.\n"), summary);
    assertFalse(summary.contains("&#96;"), summary);
  }

  @Test
  void doesNotEndTheFirstSentenceInsideACodeSpan() {
    var summary = withPurpose("Adds `etc. more` handling. It also drops a flag.");

    assertTrue(summary.contains("> Adds `etc. more` handling.\n"), summary);
    assertFalse(summary.contains("&#96;"), summary);
  }

  @Test
  void doesNotEndTheFirstSentenceInsideALaterCodeSpan() {
    var summary = withPurpose("Adds `etc. one` and `etc. two` handling. It also drops a flag.");

    assertTrue(summary.contains("> Adds `etc. one` and `etc. two` handling.\n"), summary);
    assertFalse(summary.contains("&#96;"), summary);
  }

  @Test
  void cutsALongFirstSentenceWithoutLeavingASpanOpen() {
    var summary = withPurpose("Adds a `" + "x".repeat(200) + "` path.");

    var quote =
        summary
            .lines()
            .filter(l -> l.startsWith("> ") && !l.startsWith("> [!") && !l.startsWith("> **"))
            .findFirst()
            .orElseThrow();
    assertFalse(quote.contains("&#96;"), quote);
    assertTrue(quote.endsWith("…"), quote);
    assertTrue(quote.length() <= 163, quote);
    // The cut lands inside the span, so it closes it with the run that opened it: every backtick
    // of the quote has to sit inside a closed span, or the excerpt would show an open one.
    var backticks = quote.chars().filter(c -> c == '`').count();
    var inSpans =
        EvidenceText.spans(quote).stream()
            .mapToLong(span -> (span.content() - span.start()) + (span.end() - span.contentEnd()))
            .sum();
    assertEquals(backticks, inSpans, quote);
  }

  @Test
  void cutsALongFirstSentenceWithNoSpaceAtTheLimit() {
    var summary = withPurpose("a".repeat(200) + ".");

    assertTrue(summary.contains("> " + "a".repeat(160) + "…\n"), summary);
  }

  @Test
  void quotesOnlyTheFirstSentenceOfALongerPurpose() {
    var summary = withPurpose("Caches the token lookup. It also drops a retry.");
    var single = withPurpose("Caches the token lookup.");

    assertTrue(summary.contains("> Caches the token lookup.\n\n" + SummaryRibbon.END), summary);
    assertFalse(single.contains("\n> Caches"), single);
  }

  @Test
  void cutsAFirstSentenceThatRunsLong() {
    var summary = withPurpose("word ".repeat(60).strip() + ".");

    var quote =
        summary
            .lines()
            .filter(l -> l.startsWith("> ") && !l.startsWith("> [!") && !l.startsWith("> **"))
            .findFirst()
            .orElseThrow();
    assertTrue(quote.endsWith("word…"), quote);
    assertTrue(quote.length() <= 163, quote);
  }

  @Test
  void marksALargeChangeAndAFirstReview() {
    var large =
        new PrSummaryGenerator(
            false, new LargePrNudge(false, 20, 0), new SummaryRibbon(true, false));
    var files = List.of(new PrSummaryGenerator.ChangedFile("src/A.java", "added"));

    var summary = large.generate(20, 5, 0, files, null, round(ReviewState.APPROVE, true));

    assertTrue(summary.contains("`First review` `Large PR`"), summary);
    assertFalse(summary.contains("Tests touched"), summary);
  }

  @Test
  void rewritesTheVerdictWhenAHeldApprovalIsReleased() {
    var check = new ReviewResult.CiCheck("build", "check-run", "pending", null);
    var held =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.COMMENT,
            true,
            "",
            List.of(),
            List.of(check),
            0);

    var summary = generator.generate(1, 5, 0, List.of(), null, held);
    var released =
        CiSummarySections.refresh(
            summary, round(ReviewState.APPROVE, true), ReviewConfidenceTest.UNCAPPED);

    assertTrue(summary.contains("> [!IMPORTANT]\n> **Comment** · CI hold\n"), summary);
    assertTrue(released.contains("> [!TIP]\n> **Approve**\n"), released);
    assertFalse(released.contains("[!IMPORTANT]"), released);
    assertFalse(released.contains("CI hold\n"), released);
  }

  @Test
  void putsASectionAddedUnderTheTitleAfterTheRibbon() {
    var summary = generator.generate(1, 5, 0, List.of(), null, round(ReviewState.APPROVE, true));

    var embedded = AgentNextSteps.embedAfterHeading(summary, "### Added");

    assertTrue(embedded.contains(SummaryRibbon.END + "\n\n### Added\n\n"), embedded);
  }

  @Test
  void leavesTheSummaryAsItWasWhenOff() {
    var off = new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryRibbon(false, true));

    var summary = off.generate(1, 5, 0, List.of(), null, round(ReviewState.APPROVE, true));

    assertFalse(summary.contains(SummaryRibbon.END), summary);
    assertFalse(summary.contains("Impact:"), summary);
    assertFalse(summary.contains("🕐"), summary);
    assertTrue(summary.startsWith(PrSummaryGenerator.SUMMARY_HEADING + "\n\n###"), summary);
  }

  @ParameterizedTest
  @CsvSource({
    "REQUEST_CHANGES, HIGH, CAUTION",
    "COMMENT, MEDIUM, IMPORTANT",
    "APPROVE, LOW, IMPORTANT",
    "APPROVE, , TIP"
  })
  void coloursTheVerdictCardByWhatTheReviewPosts(
      ReviewState state, RiskLevel risk, BrandChrome.AlertKind expected) {
    var round = risk == null ? round(state, true) : round(state, true, risk);

    assertEquals(expected, SummaryRibbon.alertKind(round, 0));
  }

  // The card's colour follows the blocking count the verdict line gives: a comment that counts
  // blocking findings is not drawn in the colour of a review with nothing blocking.
  @Test
  void drawsACommentThatCountsBlockingFindingsInTheBlockingColour() {
    var round = round(ReviewState.COMMENT, false, RiskLevel.HIGH, RiskLevel.HIGH);

    var summary = generator.generate(1, 5, 0, List.of(), null, round);

    assertTrue(summary.contains("> [!CAUTION]\n> **Comment** · 2 blocking · 2 high\n"), summary);
    assertFalse(summary.contains("[!IMPORTANT]"), summary);
  }

  @Test
  void warnsInAmberWhenCiFailsOrPartOfTheDiffWasNotRead() {
    var failing = new ReviewResult.CiCheck("build", "check-run", "failing", "failure");
    var withFailingCi =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.COMMENT,
            true,
            "",
            List.of(),
            List.of(failing),
            0);
    var partial =
        new ReviewResult(
            List.of(), 0, 0, 0, 0, null, ReviewState.COMMENT, true, "", List.of(), List.of(), 5);

    assertEquals(BrandChrome.AlertKind.WARNING, SummaryRibbon.alertKind(withFailingCi, 0));
    assertEquals(BrandChrome.AlertKind.WARNING, SummaryRibbon.alertKind(partial, 0));
  }

  @Test
  void aReleasedHoldTurnsAnAmberCardGreenAndAFailingOneStaysAmber() {
    var pending = new ReviewResult.CiCheck("build", "check-run", "pending", null);
    var held =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.COMMENT,
            true,
            "",
            List.of(),
            List.of(pending),
            0);
    var summary = generator.generate(1, 5, 0, List.of(), null, held);
    var failing = new ReviewResult.CiCheck("build", "check-run", "failing", "failure");
    var stillHeld =
        new ReviewResult(
            List.of(),
            0,
            0,
            0,
            0,
            null,
            ReviewState.COMMENT,
            true,
            "",
            List.of(),
            List.of(failing),
            0);

    var refreshed = CiSummarySections.refresh(summary, stillHeld, ReviewConfidenceTest.UNCAPPED);

    assertTrue(refreshed.contains("> [!WARNING]\n> **Comment**"), refreshed);
    assertFalse(refreshed.contains("[!IMPORTANT]"), refreshed);
  }

  @Test
  void keepsTheScorecardOutOfTheCardsBlockquote() {
    var summary = generator.generate(1, 5, 0, List.of(), null, round(ReviewState.APPROVE, true));

    assertTrue(summary.contains("> [!TIP]\n> **Approve**\n\n🔴 Critical 0"), summary);
  }

  @Test
  void signsTheSummaryWithTheMascotAndTheSiteWhenBrandingIsOn() {
    var branded =
        new PrSummaryGenerator(
            false, LargePrNudge.DISABLED, new SummaryRibbon(true, false), BrandChrome.DEFAULT);

    var summary = branded.generate(1, 5, 0, List.of(), null, round(ReviewState.APPROVE, true));

    assertTrue(
        summary.startsWith(PrSummaryGenerator.ICON_SUMMARY_HEADING + "\n\n> [!TIP]"), summary);
    assertTrue(summary.contains("<a href=\"" + BrandChrome.SITE_URL + "\">"), summary);
    assertTrue(summary.contains("Reply with `/review` to re-run</sub>"), summary);
    assertFalse(summary.contains("Automated review by"), summary);
  }

  @Test
  void leavesNoImageOrLinkWhenBrandingIsOff() {
    var summary = generator.generate(1, 5, 0, List.of(), null, round(ReviewState.APPROVE, true));

    assertTrue(summary.startsWith(PrSummaryGenerator.SUMMARY_HEADING + "\n\n"), summary);
    assertFalse(summary.contains("<img"), summary);
    assertFalse(summary.contains("<a href"), summary);
    assertTrue(
        summary.endsWith("<sub><b>ThrillhouseBot</b> · Reply with `/review` to re-run</sub>\n"),
        summary);
  }

  // A heading quoted in a fenced block is code, not the summary's heading, in either form.
  @Test
  void placesASectionUnderTheHeadingOutsideCodeOnly() {
    var quotedIcon = "```\n" + PrSummaryGenerator.ICON_SUMMARY_HEADING + "\n\n```\n\n";
    var quotedPlain = "~~~\n" + PrSummaryGenerator.SUMMARY_HEADING + "\n\n~~~\n\n";
    var summary = quotedIcon + PrSummaryGenerator.SUMMARY_HEADING + "\n\nbody";
    var branded = quotedPlain + PrSummaryGenerator.ICON_SUMMARY_HEADING + "\n\nbody";
    var onlyQuoted = quotedIcon + "body";

    assertEquals(
        quotedIcon + PrSummaryGenerator.SUMMARY_HEADING + "\n\n### Added\n\nbody",
        AgentNextSteps.embedAfterHeading(summary, "### Added"));
    assertEquals(
        quotedPlain + PrSummaryGenerator.ICON_SUMMARY_HEADING + "\n\n### Added\n\nbody",
        AgentNextSteps.embedAfterHeading(branded, "### Added"));
    assertEquals(
        "### Added\n\n" + onlyQuoted,
        AgentNextSteps.embedAfterHeading(
            onlyQuoted,
            "### Added")); // The heading is a line of its own with a blank line under it, as the
    // generator writes it.
    assertEquals(
        -1, PrSummaryGenerator.headingEnd(PrSummaryGenerator.SUMMARY_HEADING + "\nbody\n"));
  }

  @Test
  void findsTheHeadingInBothFormsToPlaceASectionUnderIt() {
    var plain = PrSummaryGenerator.SUMMARY_HEADING + "\n\nbody";
    var icon = "> banner\n\n" + PrSummaryGenerator.ICON_SUMMARY_HEADING + "\n\nbody";

    assertEquals(
        PrSummaryGenerator.SUMMARY_HEADING + "\n\n### Added\n\nbody",
        AgentNextSteps.embedAfterHeading(plain, "### Added"));
    assertEquals(
        "> banner\n\n" + PrSummaryGenerator.ICON_SUMMARY_HEADING + "\n\n### Added\n\nbody",
        AgentNextSteps.embedAfterHeading(icon, "### Added"));
    assertEquals(-1, PrSummaryGenerator.headingEnd("no heading here"));
  }

  // The branded summary opens with the hidden marker like every summary since #868, so the mascot
  // heading is no anchor of its own: a comment that carries it further down is not the summary.
  @Test
  void recognizesTheBrandedSummaryByItsMarkerNotByTheMascotHeading() {
    var branded =
        new PrSummaryGenerator(
                false, LargePrNudge.DISABLED, new SummaryRibbon(true, false), BrandChrome.DEFAULT)
            .generate(1, 5, 0, List.of(), null, round(ReviewState.APPROVE, true));

    assertTrue(
        ReviewContextLoader.isBotSummaryComment(
            PrSummaryGenerator.SUMMARY_MARKER + "\n" + branded));
    assertFalse(
        ReviewContextLoader.isBotSummaryComment(
            "intro\n" + PrSummaryGenerator.ICON_SUMMARY_HEADING + "\n\nbody"));
    assertFalse(ReviewContextLoader.isBotSummaryComment(branded));
    assertFalse(
        ReviewContextLoader.isBotSummaryComment(
            "see " + PrSummaryGenerator.ICON_SUMMARY_HEADING + " for details"));
  }

  @Test
  void leavesOutReviewTimeChipByDefault() {
    var summary =
        generator.generate(15, 500, 300, List.of(), null, round(ReviewState.APPROVE, true));

    assertFalse(summary.contains("🕐"), summary);
  }

  @ParameterizedTest
  @CsvSource({
    "2, 40, 10, true, 0, <15 min",
    "8, 200, 150, true, 2, 15-30 min",
    "15, 500, 300, true, 3, 30+ min",
    "8, 200, 150, false, 2, <15 min"
  })
  void showsEstimatedReviewTimeChipWhenEnabled(
      int files,
      int additions,
      int deletions,
      boolean first,
      int findingCount,
      String expectedBucket) {
    var withTime =
        new PrSummaryGenerator(
            false, LargePrNudge.DISABLED, new SummaryRibbon(true, false, false, true));
    var risks = new RiskLevel[findingCount];
    Arrays.fill(risks, RiskLevel.MEDIUM);

    var summary =
        withTime.generate(
            files, additions, deletions, List.of(), null, round(ReviewState.COMMENT, first, risks));

    assertTrue(summary.contains("`🕐 " + expectedBucket + "`"), summary);
  }

  @Test
  void estimateReviewTimeClampsNegativeInputsAndHandlesMissingDiffSize() {
    assertEquals("<15 min", SummaryRibbon.estimateReviewTime(-3, -100, -1, true));

    var ribbon = new SummaryRibbon(true, false, false, true);
    var result = round(ReviewState.APPROVE, true);
    var state = new PrSummaryGenerator.CurrentState(result, java.util.Set.of());
    var renderedDefault =
        ribbon.render(new SummaryRibbon.Facts(result, state, 0, List.of(), false, null));
    var renderedNullDiffSize =
        ribbon.render(new SummaryRibbon.Facts(result, state, 0, List.of(), false, null, null));

    assertTrue(renderedDefault.contains("`🕐 <15 min`"), renderedDefault);
    assertTrue(renderedNullDiffSize.contains("`🕐 <15 min`"), renderedNullDiffSize);
  }

  @Test
  void leavesOutReviewTimeChipWhenRibbonIsDisabled() {
    var off =
        new PrSummaryGenerator(
            false, LargePrNudge.DISABLED, new SummaryRibbon(false, false, false, true));

    var summary = off.generate(10, 400, 200, List.of(), null, round(ReviewState.APPROVE, true));

    assertFalse(summary.contains("🕐"), summary);
  }

  private String withPurpose(String purpose) {
    var aiSummary =
        new ReviewResponse.Summary(
            0, 0, 0, 0, 0, null, purpose, List.of(), List.of(), List.of(), null);
    return generator.generate(1, 5, 0, List.of(), aiSummary, round(ReviewState.APPROVE, true));
  }

  private static ReviewResult round(ReviewState state, boolean first, RiskLevel... risks) {
    var findings =
        Arrays.stream(risks)
            .map(risk -> new Finding(risk, "src/A.java", 1, "Bug " + risk, "desc", null, null))
            .toList();
    var counts = Arrays.asList(risks);
    return new ReviewResult(
        findings,
        Collections.frequency(counts, RiskLevel.CRITICAL),
        Collections.frequency(counts, RiskLevel.HIGH),
        Collections.frequency(counts, RiskLevel.MEDIUM),
        Collections.frequency(counts, RiskLevel.LOW),
        null,
        state,
        first,
        "",
        List.of(),
        List.of(),
        0);
  }
}
