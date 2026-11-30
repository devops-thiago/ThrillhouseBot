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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The summary alone says how many findings block the merge, and why a critical or high one does
 * not. The number is the one the check run's title and the review body give.
 */
class SummaryBlockingCountTest {

  private final PrSummaryGenerator balanced =
      new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryRibbon(true, false, true));

  // ThrillhouseBot-test#303 as its findings line gave it: 24 open, 3 of them blocking.
  private static final Finding INJECTION =
      finding(
          RiskLevel.CRITICAL,
          Confidence.LOW,
          "zig/src/reading.zig",
          24,
          "Hive ids with SQL and shell metacharacters reach an sqlite3 shell command");
  private static final Finding MEAN =
      finding(
          RiskLevel.HIGH,
          Confidence.HIGH,
          "zig/src/compactor.zig",
          114,
          "Mean divided by count minus one; single-reading buckets get inf/NaN");
  private static final Finding COPY =
      finding(
          RiskLevel.HIGH,
          Confidence.HIGH,
          "zig/Dockerfile",
          10,
          "COPY names beehive-compactor-server, which the build never produces");
  private static final Finding CREDENTIAL =
      finding(
          RiskLevel.HIGH,
          Confidence.HIGH,
          "zig/src/config.zig",
          4,
          "Hardcoded credential in api_token");
  private static final Finding DB_PATH =
      finding(
          RiskLevel.HIGH,
          Confidence.MEDIUM,
          "zig/Dockerfile",
          13,
          "BEEHIVE_DB_PATH points at /data, which no build or runtime step creates");

  private static List<Finding> pr303() {
    var open = new ArrayList<>(List.of(INJECTION, MEAN, COPY, CREDENTIAL, DB_PATH));
    open.addAll(filler(RiskLevel.MEDIUM, Confidence.HIGH, 9, 100));
    open.addAll(filler(RiskLevel.MEDIUM, Confidence.MEDIUM, 4, 200));
    open.addAll(filler(RiskLevel.LOW, Confidence.MEDIUM, 3, 300));
    open.addAll(filler(RiskLevel.MEDIUM, Confidence.LOW, 2, 400));
    open.addAll(filler(RiskLevel.LOW, Confidence.LOW, 1, 500));
    return open;
  }

  // ThrillhouseBot-test#305: 18 open, six of them high, one blocking.
  private static List<Finding> pr305() {
    var open = new ArrayList<Finding>();
    open.addAll(filler(RiskLevel.HIGH, Confidence.HIGH, 1, 10));
    open.addAll(filler(RiskLevel.HIGH, Confidence.MEDIUM, 4, 20));
    open.addAll(filler(RiskLevel.HIGH, Confidence.LOW, 1, 30));
    open.addAll(filler(RiskLevel.MEDIUM, Confidence.HIGH, 4, 100));
    open.addAll(filler(RiskLevel.MEDIUM, Confidence.MEDIUM, 4, 200));
    open.addAll(filler(RiskLevel.LOW, Confidence.MEDIUM, 1, 300));
    open.addAll(filler(RiskLevel.MEDIUM, Confidence.LOW, 2, 400));
    open.addAll(filler(RiskLevel.LOW, Confidence.LOW, 1, 500));
    return open;
  }

  @Test
  void theRibbonGivesTheBlockingCountOfTestPr303AndSaysWhyTheCriticalDoesNotBlock() {
    var round = round(ReviewState.REQUEST_CHANGES, pr303());

    var ribbon = ribbon(balanced.generate(13, 400, 0, List.of(), null, round));

    assertEquals("**Request changes** · 3 blocking · 1 critical · 4 high", line(ribbon, 0), ribbon);
    assertTrue(
        ribbon.contains(
            """

            Not blocking: 2 at lower confidence (1 critical, 1 high). A critical or high finding \
            blocks only at high confidence (`REVIEW_BLOCKING_STRICTNESS=balanced`).
            """),
        ribbon);
    assertTrue(
        ribbon.contains("Review confidence: **1/5** (a critical finding is open, not blocking) "),
        ribbon);
    assertEquals(3, titleCount(round, BlockingStrictness.BALANCED));
  }

  @Test
  void theRibbonGivesTheBlockingCountOfTestPr305WhereOneOfSixHighFindingsBlocks() {
    var round = round(ReviewState.REQUEST_CHANGES, pr305());

    var ribbon = ribbon(balanced.generate(9, 300, 0, List.of(), null, round));

    assertEquals("**Request changes** · 1 blocking · 6 high", line(ribbon, 0), ribbon);
    assertTrue(
        ribbon.contains(
            "\nNot blocking: 5 at lower confidence (5 high). A critical or high finding"),
        ribbon);
    // One high finding does block, so the reason stands as it is.
    assertTrue(ribbon.contains("Review confidence: **2/5** (a high finding is open) "), ribbon);
  }

  @Test
  void keyFindingsMarkTheCriticalAndHighRowsThatDoNotBlock() {
    var round = round(ReviewState.REQUEST_CHANGES, pr303());

    var summary = balanced.generate(13, 400, 0, List.of(), null, round);

    assertTrue(
        summary.contains(
            """
            (`zig/src/reading.zig:24`) _(low confidence, not blocking)_
            - **HIGH:** Mean divided by count minus one; single-reading buckets get inf/NaN \
            (`zig/src/compactor.zig:114`)
            """),
        summary);
    assertTrue(
        summary.contains("(`zig/Dockerfile:13`) _(medium confidence, not blocking)_\n"), summary);
  }

  @ParameterizedTest
  @EnumSource(BlockingStrictness.class)
  void theRibbonCountIsTheCheckTitlesInEveryMode(BlockingStrictness mode) {
    var open = new ArrayList<>(pr303());
    open.add(finding(RiskLevel.CRITICAL, Confidence.HIGH, "src/Auth.java", 7, "Token unchecked"));
    var round = round(ReviewState.REQUEST_CHANGES, open);

    var ribbon = ribbon(configured(mode).generate(13, 400, 0, List.of(), null, round));

    var count = titleCount(round, mode);
    assertTrue(
        line(ribbon, 0).startsWith("**Request changes** · " + count + " blocking · "), ribbon);
  }

  @Test
  void strictBlocksOnEveryCriticalAndHighSoNothingIsExplained() {
    var round = round(ReviewState.REQUEST_CHANGES, pr303());

    var summary =
        configured(BlockingStrictness.STRICT).generate(13, 400, 0, List.of(), null, round);

    assertEquals(
        "**Request changes** · 5 blocking · 1 critical · 4 high", line(ribbon(summary), 0));
    assertFalse(summary.contains("Not blocking:"), summary);
    assertFalse(summary.contains("not blocking)"), summary);
    assertTrue(summary.contains("(a critical finding is open) "), summary);
  }

  @Test
  void lenientNamesItsOwnRuleAndDoesNotBlameConfidenceForAHighFinding() {
    var confirmed =
        finding(RiskLevel.CRITICAL, Confidence.HIGH, "src/Auth.java", 7, "Token is never checked");
    var open = new ArrayList<>(pr303());
    open.add(confirmed);
    var round = round(ReviewState.REQUEST_CHANGES, open);

    var summary =
        configured(BlockingStrictness.LENIENT).generate(13, 400, 0, List.of(), null, round);

    var ribbon = ribbon(summary);
    assertEquals("**Request changes** · 1 blocking · 2 critical · 4 high", line(ribbon, 0), ribbon);
    assertTrue(
        ribbon.contains(
            """

            Not blocking: 1 at lower confidence (1 critical); 4 high below the severity this mode \
            blocks on. Only a critical finding at high confidence blocks \
            (`REVIEW_BLOCKING_STRICTNESS=lenient`).
            """),
        ribbon);
    assertTrue(
        summary.contains(
            "(`zig/src/compactor.zig:114`) _(not blocking: below the severity this mode blocks on)_\n"),
        summary);
    assertTrue(
        summary.contains("(`zig/src/reading.zig:24`) _(low confidence, not blocking)_\n"), summary);
    assertTrue(ribbon.contains("(a critical finding is open) "), ribbon);
  }

  @Test
  void aCommentReviewWithAnUnconfirmedCriticalSaysThatNoneBlocks() {
    var round = round(ReviewState.COMMENT, List.of(INJECTION));

    var ribbon = ribbon(balanced.generate(1, 5, 0, List.of(), null, round));

    assertEquals("**Comment** · none blocking · 1 critical", line(ribbon, 0), ribbon);
    assertTrue(
        ribbon.contains(
            "\nNot blocking: 1 at lower confidence (1 critical). A critical or high finding"),
        ribbon);
    assertTrue(ribbon.contains("(a critical finding is open, not blocking) "), ribbon);
  }

  @Test
  void findingsBelowHighAreCountedAsNotBlockingWithoutAnExplanation() {
    var round = round(ReviewState.COMMENT, filler(RiskLevel.MEDIUM, Confidence.HIGH, 2, 1));

    var summary = balanced.generate(1, 5, 0, List.of(), null, round);

    assertEquals("**Comment** · none blocking", line(ribbon(summary), 0), summary);
    assertFalse(summary.contains("Not blocking:"), summary);
    assertTrue(summary.contains("(a medium finding is open) "), summary);
  }

  @Test
  void everyCriticalAndHighBlockingLeavesNothingToExplain() {
    var round = round(ReviewState.REQUEST_CHANGES, List.of(MEAN, COPY));

    var summary = balanced.generate(1, 5, 0, List.of(), null, round);

    assertEquals("**Request changes** · 2 blocking · 2 high", line(ribbon(summary), 0), summary);
    assertFalse(summary.contains("Not blocking:"), summary);
    assertFalse(summary.contains("not blocking)"), summary);
  }

  // No review reaches this pair: a change request has a blocker by construction. A result put
  // together by hand, or weighed under another mode than the one it was built with, could, and the
  // ribbon then gives no count rather than "Request changes" beside "none blocking".
  @Test
  void aChangeRequestWithNothingBlockingNeverReadsNoneBlocking() {
    var round = round(ReviewState.REQUEST_CHANGES, List.of(DB_PATH));

    var ribbon = ribbon(balanced.generate(1, 5, 0, List.of(), null, round));

    assertEquals("**Request changes** · 1 high", line(ribbon, 0), ribbon);
    assertFalse(ribbon.contains("none blocking"), ribbon);
  }

  @Test
  void aCleanApprovalStatesNoCount() {
    var round = round(ReviewState.APPROVE, List.of());

    var summary = balanced.generate(1, 5, 0, List.of(), null, round);

    assertEquals("**Approve**", line(ribbon(summary), 0), summary);
    assertFalse(summary.toLowerCase().contains("blocking"), summary);
  }

  // A finding raised again at another confidence is listed once, at the grade that blocks.
  @Test
  void aFindingRaisedAgainIsCountedOnceAtTheGradeThatBlocks() {
    var earlier =
        new Finding(
            RiskLevel.HIGH,
            Confidence.HIGH,
            MEAN.file(),
            MEAN.line(),
            MEAN.title(),
            "old",
            null,
            null);
    var again =
        new Finding(
            RiskLevel.HIGH,
            Confidence.MEDIUM,
            MEAN.file(),
            MEAN.line(),
            MEAN.title(),
            "new",
            null,
            null);
    var round = withOpenPrevious(ReviewState.REQUEST_CHANGES, List.of(again), List.of(earlier));

    var ribbon = ribbon(balanced.generate(1, 5, 0, List.of(), null, round));

    assertEquals(1, titleCount(round, BlockingStrictness.BALANCED));
    assertEquals(
        "**Request changes** · 1 blocking · 1 high · 1 open from an earlier review",
        line(ribbon, 0),
        ribbon);
    assertFalse(ribbon.contains("Not blocking:"), ribbon);
  }

  @Test
  void findingsOpenSinceAnEarlierReviewCount() {
    var round =
        withOpenPrevious(ReviewState.REQUEST_CHANGES, List.of(), List.of(INJECTION, MEAN, DB_PATH));

    var ribbon = ribbon(balanced.generate(1, 5, 0, List.of(), null, round));

    assertEquals(
        "**Request changes** · 1 blocking · 1 critical · 2 high · 3 open from an earlier review",
        line(ribbon, 0),
        ribbon);
    assertTrue(
        ribbon.contains("\nNot blocking: 2 at lower confidence (1 critical, 1 high). "), ribbon);
  }

  private static long titleCount(ReviewResult round, BlockingStrictness mode) {
    var title = VerdictBuilder.checkTitleForResult(round, mode);
    var end = title.indexOf(" blocking finding");
    assertTrue(end > 0, "no count in the check title: " + title);
    var start = end;
    while (start > 0 && Character.isDigit(title.charAt(start - 1))) {
      start--;
    }
    return Long.parseLong(title.substring(start, end));
  }

  private static String ribbon(String summary) {
    var heading =
        PrSummaryGenerator.SUMMARY_HEADINGS.stream()
            .filter(summary::contains)
            .findFirst()
            .orElseThrow();
    var from = summary.indexOf(heading) + heading.length() + 2;
    return summary.substring(from, summary.indexOf(SummaryRibbon.END));
  }

  /** A line of the ribbon, the verdict card read as the text it quotes. */
  private static String line(String ribbon, int index) {
    return ribbon
        .lines()
        .filter(line -> !line.startsWith("> [!"))
        .map(line -> line.startsWith("> ") ? line.substring(2) : line)
        .toList()
        .get(index);
  }

  private static PrSummaryGenerator configured(BlockingStrictness mode) {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    var ribbon = mock(ThrillhouseConfig.SummaryRibbonConfig.class);
    var confidence = mock(ThrillhouseConfig.ReviewConfidenceConfig.class);
    when(config.review()).thenReturn(review);
    when(config.github()).thenReturn(github);
    when(github.botLogins()).thenReturn(List.of("thrillhousebot[bot]"));
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    var largePrNudge = mock(ThrillhouseConfig.LargePrNudgeConfig.class);
    var summaryCollapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    when(review.diagram()).thenReturn(diagram);
    when(review.largePrNudge()).thenReturn(largePrNudge);
    when(review.summaryCollapse()).thenReturn(summaryCollapse);
    when(review.summaryRibbon()).thenReturn(ribbon);
    when(ribbon.enabled()).thenReturn(true);
    when(review.reviewConfidence()).thenReturn(confidence);
    when(confidence.enabled()).thenReturn(true);
    when(review.blockingStrictness()).thenReturn(mode.name().toLowerCase());
    var mergeRisk = mock(ThrillhouseConfig.MergeRiskConfig.class);
    when(review.mergeRisk()).thenReturn(mergeRisk);
    when(mergeRisk.enabled()).thenReturn(true);
    when(mergeRisk.minFiles()).thenReturn(2);
    return new PrSummaryGenerator(config);
  }

  private static Finding finding(
      RiskLevel risk, Confidence confidence, String file, int line, String title) {
    return new Finding(risk, confidence, file, line, title, "desc", null, null);
  }

  private static List<Finding> filler(RiskLevel risk, Confidence confidence, int count, int from) {
    var findings = new ArrayList<Finding>();
    for (var i = 0; i < count; i++) {
      findings.add(
          finding(risk, confidence, "src/Filler.java", from + i, risk + " item " + (from + i)));
    }
    return findings;
  }

  private static ReviewResult round(ReviewState state, List<Finding> findings) {
    return withOpenPrevious(state, findings, List.of());
  }

  private static ReviewResult withOpenPrevious(
      ReviewState state, List<Finding> findings, List<Finding> openPrevious) {
    return new ReviewResult(
        findings,
        count(findings, RiskLevel.CRITICAL),
        count(findings, RiskLevel.HIGH),
        count(findings, RiskLevel.MEDIUM),
        count(findings, RiskLevel.LOW),
        null,
        new ReviewResult.Verdict(state, false, ReviewResult.CheckRunSettings.DEFAULT),
        false,
        "",
        List.of(),
        List.of(),
        0,
        false,
        true,
        ReviewResult.TruncationDetail.EMPTY,
        0,
        openPrevious);
  }

  private static int count(List<Finding> findings, RiskLevel risk) {
    return (int) findings.stream().filter(f -> f.risk() == risk).count();
  }
}
