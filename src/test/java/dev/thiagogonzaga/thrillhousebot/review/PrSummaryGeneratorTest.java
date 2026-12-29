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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.CommentBodyLimit;
import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class PrSummaryGeneratorTest {

  private static final PrSummaryGenerator.DescriptionSources NO_SOURCES =
      PrSummaryGenerator.DescriptionSources.NONE;

  private final PrSummaryGenerator generator = new PrSummaryGenerator(true);

  @Test
  void injectConstructorReadsDiagramEnabledAndLargePrNudgeFromConfig() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    var nudge = mock(ThrillhouseConfig.LargePrNudgeConfig.class);
    when(config.review()).thenReturn(review);
    when(review.diagram()).thenReturn(diagram);
    when(diagram.enabled()).thenReturn(true);
    when(review.largePrNudge()).thenReturn(nudge);
    when(nudge.enabled()).thenReturn(true);
    when(nudge.minFiles()).thenReturn(20);
    when(nudge.minChangedLines()).thenReturn(1000);
    var collapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    when(review.summaryCollapse()).thenReturn(collapse);
    when(collapse.enabled()).thenReturn(false);

    var ribbon = mock(ThrillhouseConfig.SummaryRibbonConfig.class);
    when(review.summaryRibbon()).thenReturn(ribbon);
    var reviewConfidence = mock(ThrillhouseConfig.ReviewConfidenceConfig.class);
    when(review.reviewConfidence()).thenReturn(reviewConfidence);
    when(ribbon.enabled()).thenReturn(true);
    when(ribbon.impactLine()).thenReturn(true);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(github);
    when(github.botLogins()).thenReturn(List.of("acme-reviewer[bot]"));

    var mergeRisk = mock(ThrillhouseConfig.MergeRiskConfig.class);
    when(review.mergeRisk()).thenReturn(mergeRisk);
    when(mergeRisk.enabled()).thenReturn(true);
    when(mergeRisk.minFiles()).thenReturn(2);

    var fromConfig = new PrSummaryGenerator(config);
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary =
        fromConfig.generate(
            1, 5, 0, List.of(), summaryWithDiagram("flowchart TD\n  A --> B"), result);

    assertTrue(summary.contains("### Control-Flow Diagram"));
    assertTrue(summary.contains("### Risk Assessment\n| Risk | Count |"), summary);

    assertTrue(summary.contains("Impact: **none** (no open findings)"), summary);
    // The footer names the bot this install answers to (#1663); the heading keeps its fixed form,
    // which the summary is found and read back by, and the footer stays below its marker.
    var footer = summary.substring(summary.indexOf(ReadBackMarkers.FOOTER));
    assertTrue(footer.contains("<b>Acme-reviewer</b>"), footer);
    assertFalse(footer.contains("<b>ThrillhouseBot</b>"), footer);
    assertTrue(PrSummaryGenerator.headingEnd(summary) > 0, summary);
    assertTrue(summary.contains(PrSummaryGenerator.ICON_SUMMARY_HEADING + "\n\n"), summary);
    // The same config wiring carries the nudge policy; this 1-file PR is under both bounds.
    assertFalse(summary.contains(LargePrNudge.NUDGE_HEADING), summary);
    assertTrue(
        fromConfig
            .generate(42, 3102, 876, List.of(), null, result)
            .contains(LargePrNudge.NUDGE_HEADING));
    // The double-check list names the bot this install answers to.
    var doubtful =
        new Finding(RiskLevel.LOW, Confidence.LOW, "src/A.java", 3, "Maybe", "desc", null, null);
    var withDoubt =
        ReviewResult.builder(List.of(doubtful), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .firstReview(true)
            .build();
    assertTrue(
        fromConfig
            .generate(1, 5, 0, List.of(), null, withDoubt)
            .contains("comment `@acme-reviewer resolved <path>:<line> — <title>` on this"));
    assertTrue(
        fromConfig
            .generate(
                2,
                30,
                10,
                List.of(
                    new PrSummaryGenerator.ChangedFile("src/main/java/A.java", "modified"),
                    new PrSummaryGenerator.ChangedFile("src/test/java/ATest.java", "modified")),
                null,
                result)
            .contains("<summary><strong>Merge Risk</strong> — 🟢 Low (2 areas)</summary>"));
  }

  @Test
  void mergeRiskSectionIsOffByDefaultAndRendersAfterRiskAssessmentWhenEnabled() {
    var files =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/main/java/A.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/test/java/ATest.java", "modified"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var defaultSummary = generator.generate(2, 20, 5, files, null, result);
    assertFalse(defaultSummary.contains("<strong>Merge Risk</strong>"));

    var enabledGenerator = new PrSummaryGenerator(false, new MergeRiskSection(true, 2));
    var enabledSummary = enabledGenerator.generate(2, 20, 5, files, null, result);
    assertTrue(
        enabledSummary.contains(
            "<summary><strong>Merge Risk</strong> — 🟢 Low (2 areas)</summary>"));
    assertTrue(
        enabledSummary.indexOf("### Risk Assessment")
            < enabledSummary.indexOf("<strong>Merge Risk</strong>"));
  }

  @Test
  void injectConstructorWiresReviewTimeEnabledFromConfig() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    var nudge = mock(ThrillhouseConfig.LargePrNudgeConfig.class);
    var collapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    var ribbon = mock(ThrillhouseConfig.SummaryRibbonConfig.class);
    var confidence = mock(ThrillhouseConfig.ReviewConfidenceConfig.class);
    when(config.review()).thenReturn(review);
    when(review.diagram()).thenReturn(diagram);
    when(review.largePrNudge()).thenReturn(nudge);
    when(review.summaryCollapse()).thenReturn(collapse);
    when(review.summaryRibbon()).thenReturn(ribbon);
    when(review.reviewConfidence()).thenReturn(confidence);
    when(ribbon.enabled()).thenReturn(true);
    when(ribbon.impactLine()).thenReturn(false);
    when(ribbon.reviewTimeEnabled()).thenReturn(true);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(github);
    when(github.botLogins()).thenReturn(List.of("thrillhousebot[bot]"));
    when(review.blockingStrictness()).thenReturn("balanced");
    var mergeRisk = mock(ThrillhouseConfig.MergeRiskConfig.class);
    when(review.mergeRisk()).thenReturn(mergeRisk);
    when(mergeRisk.enabled()).thenReturn(true);
    when(mergeRisk.minFiles()).thenReturn(2);

    var fromConfig = new PrSummaryGenerator(config);
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = fromConfig.generate(1, 5, 0, List.of(), null, result);

    assertTrue(summary.contains("`🕐 <15 min`"), summary);
  }

  @Test
  void shouldGenerateSummaryWithFindings() {
    var findings =
        List.of(
            new Finding(RiskLevel.HIGH, "src/A.java", 1, "Bug", "desc", null, null),
            new Finding(RiskLevel.MEDIUM, "src/B.java", 2, "Smell", "desc", null, null));

    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .mediumCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    var summary = generator.generate(3, 120, 45, List.of(), null, result);

    assertTrue(summary.contains("🤖 ThrillhouseBot PR Summary"));
    assertFalse(summary.contains("Repository:"));
    assertTrue(summary.contains("+120"));
    assertTrue(summary.contains("-45"));
    assertTrue(summary.contains("🔴 Critical | 0"));
    assertTrue(summary.contains("🟠 High | 1"));
    assertTrue(summary.contains("/review"));
  }

  @Test
  void shouldRouteLowConfidenceFindingsToDoubleCheckSectionNotKeyFindings() {
    var inline =
        new Finding(
            RiskLevel.HIGH, Confidence.HIGH, "src/A.java", 1, "Real bug", "desc", null, null);
    var lowConfidence =
        new Finding(
            RiskLevel.MEDIUM, Confidence.LOW, "src/B.java", 22, "Possible NPE", "desc", null, null);
    var result =
        ReviewResult.builder(
                List.of(inline, lowConfidence), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .highCount(1)
            .mediumCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    var summary = generator.generate(2, 10, 2, List.of(), null, result);

    assertTrue(summary.contains("### Key Findings"));
    assertTrue(summary.contains("Real bug"));
    assertTrue(summary.contains("### Things to double-check"));
    assertTrue(summary.contains("1 lower-confidence finding"));
    assertTrue(summary.contains("Possible NPE"));
    assertTrue(summary.contains("`src/B.java:22`"));
    assertTrue(summary.contains("_(low confidence — verify before acting)_"));
    // Low-confidence item must not also appear under Key Findings.
    int keyIdx = summary.indexOf("### Key Findings");
    int doubleCheckIdx = summary.indexOf("### Things to double-check");
    assertTrue(keyIdx >= 0 && doubleCheckIdx > keyIdx);
    assertFalse(summary.substring(keyIdx, doubleCheckIdx).contains("Possible NPE"));
  }

  @Test
  void doubleCheckBulletThatRestatesAnInlineFindingIsCrossReferenced() {
    // ThrillhouseBot-test #39: the pagination defect was filed twice — once inline, once as a
    // lower-confidence item — and the summary presented the pair as two independent defects.
    var inline =
        new Finding(
            RiskLevel.HIGH,
            Confidence.HIGH,
            "collector/usage.py",
            88,
            "list_usage stops after the first page of usage records",
            "The loop sends one request and returns its items; next_page_token is never followed.",
            null,
            null);
    var lowConfidence =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            "collector/usage.py",
            91,
            "Only the first page of usage records reaches the aggregator",
            "desc",
            null,
            null);
    var result =
        ReviewResult.builder(
                List.of(inline, lowConfidence), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .highCount(1)
            .mediumCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 30, 4, List.of(), null, result);

    // The bullet keeps its claim and its own locator — nothing is deleted...
    assertTrue(
        summary.contains("Only the first page of usage records reaches the aggregator"), summary);
    assertTrue(summary.contains("`collector/usage.py:91`"), summary);
    // ...but it now names the inline finding it repeats, so it no longer reads as a second defect.
    assertTrue(
        summary.contains("_Same issue as the inline finding on `collector/usage.py:88`._"),
        summary);
  }

  @Test
  void doubleCheckBulletStatingSomethingElseIsNotCrossReferenced() {
    var inline =
        new Finding(
            RiskLevel.HIGH,
            Confidence.HIGH,
            "collector/usage.py",
            88,
            "list_usage stops after the first page of usage records",
            "The loop sends one request and returns its items; next_page_token is never followed.",
            null,
            null);
    var unrelated =
        new Finding(
            RiskLevel.LOW,
            Confidence.LOW,
            "collector/config.py",
            12,
            "Timeout is hardcoded to 30 seconds",
            "desc",
            null,
            null);
    var result =
        ReviewResult.builder(
                List.of(inline, unrelated), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .highCount(1)
            .lowCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    var summary = generator.generate(2, 30, 4, List.of(), null, result);

    assertTrue(summary.contains("Timeout is hardcoded to 30 seconds"), summary);
    assertFalse(summary.contains("Same issue as the inline finding"), summary);
  }

  @Test
  void doubleCheckBulletAboutATestDoubleIsNotCrossReferencedToTheRealType() {
    // #1198, ThrillhouseBot-test#296: the titles share WebhookSink and "alerts", but the item is
    // the test fake's fidelity and the thread the real sink's delivery.
    var inline =
        new Finding(
            RiskLevel.HIGH,
            Confidence.HIGH,
            "rust/src/sink.rs",
            27,
            "WebhookSink never delivers alerts; sent counter counts undelivered alerts",
            "WebhookSink::send (lines 27-36) only builds a payload string and returns it.",
            null,
            null);
    var fake =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            "rust/tests/ingester_tests.rs",
            34,
            "FakeSink accepts empty-zone alerts the real WebhookSink rejects",
            "The real collaborator contradicts this: rust/src/sink.rs lines 28-30 return"
                + " Err(SinkError::EmptyZone).",
            null,
            null);
    var result =
        ReviewResult.builder(List.of(inline, fake), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .highCount(1)
            .mediumCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 30, 4, List.of(), null, result);

    assertTrue(summary.contains("FakeSink accepts empty-zone alerts"), summary);
    assertFalse(summary.contains("Same issue as the inline finding"), summary);
  }

  @Test
  void twoInlineFindingsOnOneDefectAreBothKept() {
    // The same root cause filed from two angles stays as two findings: the list drives the risk
    // counts, the verdict, the inline threads and the backstop, so nothing here may edit it.
    var producer =
        new Finding(
            RiskLevel.HIGH,
            "src/cache.js",
            40,
            "staleEntries is cleared before the consumer reads it",
            "desc",
            null,
            null);
    var consumer =
        new Finding(
            RiskLevel.HIGH,
            "src/cache.js",
            62,
            "The consumer reads staleEntries after it is cleared",
            "desc",
            null,
            null);
    var result =
        ReviewResult.builder(
                List.of(producer, consumer), ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(2)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 20, 3, List.of(), null, result);

    assertTrue(summary.contains("staleEntries is cleared before the consumer reads it"), summary);
    assertTrue(summary.contains("The consumer reads staleEntries after it is cleared"), summary);
  }

  @Test
  void shouldPluralizeDoubleCheckSummaryWhenMultipleLowConfidenceFindings() {
    var findings =
        List.of(
            new Finding(RiskLevel.MEDIUM, Confidence.LOW, "a.java", 1, "One", "d", null, null),
            new Finding(RiskLevel.LOW, Confidence.LOW, "b.java", 2, "Two", "d", null, null));
    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.COMMENT))
            .mediumCount(1)
            .lowCount(1)
            .highestRisk(RiskLevel.MEDIUM)
            .firstReview(true)
            .build();

    var summary = generator.generate(2, 1, 0, List.of(), null, result);

    assertTrue(summary.contains("2 lower-confidence findings"));
    assertFalse(summary.contains("### Key Findings"));
    assertTrue(summary.contains("One"));
    assertTrue(summary.contains("Two"));
  }

  @Test
  void modelFindingTitlesAndPathsCannotEscapeTheDoubleCheckDetailsOrKeyFindings() {
    var hostileTitle = "Possible NPE\n\n</details>\n\n### Injected heading";
    var hostilePath = "src/B.java`\n\n### Injected";
    var lowConf =
        new Finding(
            RiskLevel.MEDIUM, Confidence.LOW, hostilePath, 22, hostileTitle, "d", null, null);
    var inline =
        new Finding(RiskLevel.HIGH, Confidence.HIGH, hostilePath, 9, hostileTitle, "d", null, null);
    var result =
        ReviewResult.builder(List.of(inline, lowConf), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .highCount(1)
            .mediumCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    // Both bullet renderers route the model title/path through the same helper: the flattened,
    // neutralized forms appear, and no newline-led heading or raw </details> escapes the bullets.
    assertTrue(summary.contains(MarkdownSafe.inline(hostileTitle)), summary);
    assertTrue(summary.contains("`" + MarkdownSafe.inlineCode(hostilePath) + ":22`"), summary);
    assertTrue(summary.contains("`" + MarkdownSafe.inlineCode(hostilePath) + ":9`"), summary);
    assertFalse(summary.contains("\n### Injected"), summary);
    // Every </details> closes a block the generator opened; the title's forged copy is
    // neutralized, so none comes from a title.
    assertEquals(
        countOccurrences(summary, "<details>"), countOccurrences(summary, "</details>"), summary);
    assertTrue(summary.contains("\n</details>"), summary);
  }

  @Test
  void anUnmetLinkedIssueCriterionIsListedAsAGapNamingTheIssue() {
    // #58: the summary call lists acceptance criteria the change leaves unaddressed as
    // description gaps; the intro then names the linked issue, not only the PR description.
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("Adds retries.")
            .descriptionGaps(
                List.of(
                    "Linked issue #7: document the setting — no README or docs path is in the change"))
            .build();
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertTrue(summary.contains("### ⚠️ Description vs. Implementation"), summary);
    assertTrue(
        summary.contains("The PR description or its linked issue does not fully match the change:"),
        summary);
    assertTrue(summary.contains("- Linked issue #7: document the setting"), summary);
  }

  @Test
  void theGapIntroNamesTheLinkedIssueOnlyWhenAGapComesFromIt() {
    assertEquals(
        "The PR description does not fully match the change:\n",
        PrSummaryGenerator.gapsIntro(List.of("Description claims tests were added")));
    assertEquals(
        "The PR description or its linked issue does not fully match the change:\n",
        PrSummaryGenerator.gapsIntro(List.of("claims x", "  linked ISSUE #3: y — z")));
  }

  @Test
  void shouldRenderPrPurposeAndDescriptionGaps() {
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("Adds a user update endpoint with validation.")
            .descriptionGaps(
                List.of("Description claims tests were added, but no test files changed", "  "))
            .build();
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertTrue(summary.contains("### What this PR does"));
    assertTrue(summary.contains("Adds a user update endpoint with validation."));
    assertTrue(summary.contains("### ⚠️ Description vs. Implementation"));
    assertTrue(summary.contains("- Description claims tests were added"));
    assertEquals(
        1, summary.lines().filter(l -> l.startsWith("- ") && !l.startsWith("- **")).count());
  }

  @Test
  void aMentionAnywhereInTheModelsSummaryIsPostedSoItNotifiesNobody() {
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("Lets @octocat rotate keys.")
            .descriptionGaps(
                List.of(
                    "The description credits @acme/security, but `@PreAuthorize` is not added <!-- x"
                        + " -->"))
            .build();
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertTrue(summary.contains("Lets @&#8203;octocat rotate keys."), summary);
    assertTrue(
        summary.contains(
            "- The description credits @&#8203;acme/security, but `@PreAuthorize` is not added"
                + " &lt;!-- x -->\n"),
        summary);
    assertFalse(summary.contains("@octocat"), summary);
    assertFalse(summary.contains("@acme"), summary);
    // The bot's own hint is not model text and still reads as the command it names.
    assertTrue(summary.contains("Reply with `/review` to re-run"), summary);
  }

  @Test
  void aFileSummaryCannotNotifyAndAScopedPathKeepsItsName() {
    var changedFiles = List.of(new PrSummaryGenerator.ChangedFile("src/@types/a.ts", "modified"));
    var aiSummary =
        summaryWithFiles(
            new ReviewResponse.FileSummary(
                "src/@types/a.ts", "Typed by @octocat with `@internal` <b>tags</b>"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 10, 1, changedFiles, aiSummary, result);

    assertTrue(
        summary.contains(
            "| `src/@types/a.ts` | Modified | Typed by @&#8203;octocat with `@internal`"
                + " &lt;b>tags&lt;/b> |"),
        summary);
  }

  @Test
  void shouldNeutralizeHostilePrPurpose() {
    var hostilePurpose = "Legit purpose.\n### Injected heading\n</details>\n```\n| pipe";
    var aiSummary =
        ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose(hostilePurpose).build();
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    // The purpose paragraph routes through the same helper as every other model field: it is
    // flattened and neutralized, so no heading, </details> or fence escapes the section.
    assertTrue(summary.contains(MarkdownSafe.proseLine(hostilePurpose)), summary);
    assertFalse(summary.contains("\n### Injected"), summary);
    assertEquals(
        countOccurrences(summary, "<details>"), countOccurrences(summary, "</details>"), summary);
    assertFalse(summary.contains("```"), summary);
  }

  @Test
  void keepsACodeSpanInThePurposeParagraph() {
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("Adds a `POST /readings` path.")
            .build();
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    var paragraph =
        summary
            .lines()
            .dropWhile(line -> !line.equals("### What this PR does"))
            .skip(1)
            .findFirst()
            .orElseThrow();
    assertEquals("Adds a `POST /readings` path.", paragraph);
  }

  @Test
  void shouldOmitPurposeAndGapSectionsWhenTheSummaryReportsNeither() {
    var blankSummary =
        ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose(" ").build();
    var nullPurposeSummary =
        ReviewResponse.Summary.builder().overallAssessment("ok").descriptionGaps(null).build();
    var blankGapsSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .descriptionGaps(List.of(" ", ""))
            .build();
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    // A summary came back and reported nothing to flag: the check ran and matched, so the section
    // is omitted rather than restating a clean result on every review (#867).
    for (var summary :
        List.of(
            generator.generate(1, 0, 0, List.of(), blankSummary, result),
            generator.generate(1, 0, 0, List.of(), nullPurposeSummary, result),
            generator.generate(1, 0, 0, List.of(), blankGapsSummary, result))) {
      assertFalse(summary.contains("What this PR does"), summary);
      assertFalse(summary.contains("Description vs. Implementation"), summary);
      assertFalse(summary.contains("No mismatch found"), summary);
    }
  }

  @Test
  void shouldOmitTheGapSectionEntirelyWhenNoSummaryCameBack() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    // No summary at all is the one absence that is honest: nothing compared the description to the
    // diff, and the summary-degradation banners already say why.
    var summary = generator.generate(1, 0, 0, List.of(), null, result);

    assertFalse(summary.contains("What this PR does"), summary);
    assertFalse(summary.contains("Description vs. Implementation"), summary);
  }

  @Test
  void shouldNotRenderSignedZeroLineCounts() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(3, 169, 0, List.of(), null, result);

    assertTrue(summary.contains("**Lines added:** +169"));
    assertTrue(summary.contains("**Lines removed:** 0"));
    assertFalse(summary.contains("-0"));
    assertTrue(generator.generate(3, 0, 7, List.of(), null, result).contains("**Lines added:** 0"));
  }

  @Test
  void shouldNotIncludeDashboardLink() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    assertFalse(generator.generate(1, 0, 0, List.of(), null, result).contains("View in dashboard"));
  }

  @Test
  void shouldGenerateSummaryWithZeroFindings() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertTrue(summary.contains("Critical | 0"));
    assertTrue(summary.contains("High | 0"));
  }

  @Test
  void cleanReviewCelebratesInsideTheSummary() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertTrue(summary.contains("Everything's coming up Thrillhouse"));
    assertTrue(summary.contains("No issues found in this PR."));
  }

  @Test
  void truncatedCleanReviewReportsPartialReviewInsteadOfCelebrating() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(2)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertFalse(summary.contains("Everything's coming up Thrillhouse"));
    assertTrue(summary.contains("partial review"));
  }

  @Test
  void unresolvedStatusCasingDoesNotEnableCelebration() {
    var statuses = List.of(new ReviewResult.PreviousFindingStatus(1, "UNRESOLVED", "still"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .previousStatuses(statuses)
            .build();

    assertFalse(
        generator.generate(1, 10, 2, List.of(), null, result).contains("coming up Thrillhouse"));
  }

  @Test
  void cleanReviewWithUnresolvedPreviousFindingsDoesNotCelebrate() {
    var statuses = List.of(new ReviewResult.PreviousFindingStatus(1, "unresolved", "Still there"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .previousStatuses(statuses)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertFalse(summary.contains("Everything's coming up Thrillhouse"));
  }

  @Test
  void reviewWithFindingsDoesNotCelebrate() {
    var findings = List.of(new Finding(RiskLevel.LOW, "src/A.java", 1, "Nit", "d", null, null));
    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .highestRisk(RiskLevel.LOW)
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertFalse(summary.contains("Everything's coming up Thrillhouse"));
    assertTrue(summary.contains("Key Findings"));
  }

  @Test
  void shouldShowPreviousFindingsStatus() {
    var statuses =
        List.of(
            new ReviewResult.PreviousFindingStatus(1, "resolved", "Fixed"),
            new ReviewResult.PreviousFindingStatus(2, "unresolved", "Still broken"));

    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .previousStatuses(statuses)
            .build();

    var summary = generator.generate(1, 0, 0, List.of(), null, result);

    assertTrue(summary.contains("Previous Findings Status"));
    assertTrue(summary.contains("✅ Resolved"));
    assertTrue(summary.contains("⚠️ Still present"));
  }

  @Test
  void shouldShowSupersededRowOnlyWhenAFindingWasSuperseded() {
    var statuses =
        List.of(
            new ReviewResult.PreviousFindingStatus(1, "resolved", "Fixed"),
            new ReviewResult.PreviousFindingStatus(2, "Superseded", "Code left the diff"));

    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .previousStatuses(statuses)
            .build();

    var summary = generator.generate(1, 0, 0, List.of(), null, result);

    assertTrue(summary.contains("🗂️ Superseded (targeted code left the diff) | 1"), summary);

    var withoutSuperseded =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .previousStatuses(
                List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "Fixed")))
            .build();

    assertFalse(
        generator.generate(1, 0, 0, List.of(), null, withoutSuperseded).contains("Superseded"));
  }

  @Test
  void shouldCountPreviousFindingsStatusCaseInsensitively() {
    var statuses =
        List.of(
            new ReviewResult.PreviousFindingStatus(1, "Resolved", "Fixed"),
            new ReviewResult.PreviousFindingStatus(2, "UNRESOLVED", "Still broken"),
            new ReviewResult.PreviousFindingStatus(3, "Justified", "Intentional"));

    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .previousStatuses(statuses)
            .build();

    var summary = generator.generate(1, 0, 0, List.of(), null, result);

    assertTrue(summary.contains("✅ Resolved | 1"), summary);
    assertTrue(summary.contains("⚠️ Still present | 1"), summary);
    assertTrue(summary.contains("💬 Justified | 1"), summary);
  }

  @Test
  void shouldLimitKeyFindingsToFive() {
    var findings =
        List.of(
            new Finding(RiskLevel.CRITICAL, "a", 1, "C1", "", null, null),
            new Finding(RiskLevel.CRITICAL, "b", 1, "C2", "", null, null),
            new Finding(RiskLevel.HIGH, "c", 1, "H1", "", null, null),
            new Finding(RiskLevel.HIGH, "d", 1, "H2", "", null, null),
            new Finding(RiskLevel.MEDIUM, "e", 1, "M1", "", null, null),
            new Finding(RiskLevel.LOW, "f", 1, "L1", "", null, null));

    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .criticalCount(2)
            .highCount(2)
            .mediumCount(1)
            .lowCount(1)
            .highestRisk(RiskLevel.CRITICAL)
            .firstReview(true)
            .build();

    var summary = generator.generate(6, 0, 0, List.of(), null, result);

    assertTrue(summary.contains("C1"));
    assertTrue(summary.contains("C2"));
    assertTrue(summary.contains("H1"));
    assertTrue(summary.contains("H2"));
    assertTrue(summary.contains("M1"));
    assertFalse(summary.contains("L1")); // 6th should be excluded
  }

  @Test
  void shouldShowRequiredCiChecksStatusWhenNotEmpty() {
    var checks =
        List.of(
            new ReviewResult.CiCheck("build", "check-run", "failing", null),
            new ReviewResult.CiCheck("test", "status", "pending", "pending"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .offendingCiChecks(checks)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertFalse(summary.contains("Everything's coming up Thrillhouse"));
    assertTrue(
        summary.contains("No new issues found in this PR, but the review cannot be approved"));
    assertTrue(summary.contains("Required CI Checks Status"));
    assertTrue(summary.contains("❌ Failed"));
    assertTrue(summary.contains("⏳ Pending"));
    assertTrue(summary.contains("| `build` |"));
    assertTrue(summary.contains("| `test` |"));
  }

  @Test
  void showsNeutralCiChecksStatusWhenRequiredSetUnknown() {
    var checks =
        List.of(
            new ReviewResult.CiCheck("build", "check-run", "failing", null),
            new ReviewResult.CiCheck("test", "status", "pending", "pending"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .offendingCiChecks(checks)
            .requiredContextsKnown(false)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertFalse(summary.contains("Everything's coming up Thrillhouse"));
    assertTrue(summary.contains("until CI is confirmed green"), summary);
    assertFalse(summary.contains("required CI is confirmed green"), summary);
    assertTrue(summary.contains("### ⚠️ CI Checks Status"), summary);
    assertFalse(summary.contains("Required CI Checks Status"), summary);
    assertTrue(summary.contains("Some checks are still pending or have failed"), summary);
    assertFalse(summary.contains("Some required checks are still pending or have failed"), summary);
  }

  @Test
  void cleanReviewHeldByBothCiAndTruncationReportsBoth() {
    var checks = List.of(new ReviewResult.CiCheck("build", "check-run", "failing", null));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .offendingCiChecks(checks)
            .omittedFiles(2)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertFalse(summary.contains("Everything's coming up Thrillhouse"));
    assertTrue(summary.contains("required CI is not confirmed green"), summary);
    assertTrue(summary.contains("too large to review in full"), summary);
    assertTrue(summary.contains("partial review"), summary);
  }

  @Test
  void shouldShowRequiredCiChecksStatusWhenFindingsExist() {
    var findings = List.of(new Finding(RiskLevel.LOW, "src/A.java", 1, "Nit", "d", null, null));
    var checks = List.of(new ReviewResult.CiCheck("lint", "status", "failing", "failure"));
    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .highestRisk(RiskLevel.LOW)
            .firstReview(true)
            .offendingCiChecks(checks)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertFalse(summary.contains("Everything's coming up Thrillhouse"));
    assertTrue(summary.contains("Key Findings"));
    assertTrue(summary.contains("Required CI Checks Status"));
    assertTrue(summary.contains("❌ Failed"));
    assertTrue(summary.contains("| `lint` |"));
  }

  @Test
  void shouldEscapePipesInCiCheckTableCells() {
    var checks =
        List.of(new ReviewResult.CiCheck("build | strict", "check-run", "failing", "failure"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .offendingCiChecks(checks)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertTrue(summary.contains("| <code>build &#124; strict</code> | check-run |"), summary);
    assertFalse(summary.contains("build | strict"));
  }

  // A reader of the summary knows no "model": a row without a summary says only that.
  @Test
  void aRowWithoutASummarySaysSoInTheReadersWords() {
    assertEquals("Not summarized", PrSummaryGenerator.NO_MODEL_SUMMARY);
  }

  // A check is named by the workflow, which a fork's pull request writes.
  @Test
  void aCheckNameInTheCiTableLinksAndReferencesNothing() {
    for (var name : PostedNames.HOSTILE) {
      var checks = List.of(new ReviewResult.CiCheck(name, "check-run", "failing", "failure"));
      var result =
          ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
              .firstReview(true)
              .offendingCiChecks(checks)
              .build();

      var summary = generator.generate(1, 10, 2, List.of(), null, result);

      var row =
          summary
              .lines()
              .filter(line -> line.endsWith("| check-run | ❌ Failed | failure |"))
              .toList();
      assertEquals(1, row.size(), summary);
      var cells = row.get(0).split("(?<!\\\\)\\|", -1);
      // The name fills the one cell before the type: the row has its four cells and no more.
      assertEquals(6, cells.length, row.get(0));
      PostedNames.assertInert(cells[1]);
    }
  }

  @Test
  void shouldRenderDashForNullCheckNameInCiTable() {
    var checks = List.of(new ReviewResult.CiCheck(null, "missing", "pending", null));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .offendingCiChecks(checks)
            .build();

    var summary = generator.generate(1, 10, 2, List.of(), null, result);

    assertTrue(summary.contains("Required CI Checks Status"));
    assertTrue(summary.contains("| (unnamed) | missing | ⏳ Pending | - |"), summary);
  }

  @Test
  void shouldRenderChangedFilesTableWithPerFileSummaries() {
    var changedFiles =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/A.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/B.java", "added"));
    var aiSummary =
        summaryWithFiles(
            new ReviewResponse.FileSummary("src/A.java", "Adds null guard to parse()"),
            new ReviewResponse.FileSummary("src/B.java", "New cache wrapper"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(2, 10, 1, changedFiles, aiSummary, result);

    assertTrue(summary.contains("### Changed Files"));
    assertTrue(summary.contains("| File | Change | Summary |"));
    assertTrue(summary.contains("| `src/A.java` | Modified | Adds null guard to parse() |"));
    assertTrue(summary.contains("| `src/B.java` | Added | New cache wrapper |"));
  }

  @Test
  void changedPathsAreEmptyWhenChangedFilesWereNotProvided() {
    assertEquals(List.of(), PrSummaryGenerator.changedPaths(null));
  }

  @Test
  void changedPathsPreserveTheChangedFilesAndTheirOrder() {
    var changedFiles =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/A.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/B.java", "added"));

    assertEquals(
        List.of("src/A.java", "src/B.java"), PrSummaryGenerator.changedPaths(changedFiles));
  }

  /**
   * #547 — a row the model returned no note for used to render a bare "-", which reads as a
   * rendering bug rather than the honest "nothing came back for this file". It states the reason
   * now, exactly as the pure-rename row does.
   */
  @Test
  void shouldExplainTheMissingSummaryWhenFileHasNoMatchingSummary() {
    var changedFiles = List.of(new PrSummaryGenerator.ChangedFile("src/A.java", "modified"));
    var aiSummary = summaryWithFiles(new ReviewResponse.FileSummary("src/Other.java", "unrelated"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 1, 0, changedFiles, aiSummary, result);

    assertTrue(
        summary.contains(
            "| `src/A.java` | Modified | " + PrSummaryGenerator.NO_MODEL_SUMMARY + " |"),
        summary);
    assertFalse(summary.contains("| `src/A.java` | Modified | - |"), summary);
  }

  /**
   * #547 — the walkthrough is rendered from the diff, not from the model's reply, so a summary call
   * that returned no summary object at all still produces rows. Every one of them must say why it
   * is empty rather than rendering a wall of dashes.
   */
  @Test
  void shouldExplainEveryRowWhenNoSummaryObjectCameBackAtAll() {
    var changedFiles =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/A.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/B.java", "added"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(2, 1, 0, changedFiles, null, result);

    assertTrue(
        summary.contains(
            "| `src/A.java` | Modified | " + PrSummaryGenerator.NO_MODEL_SUMMARY + " |"),
        summary);
    assertTrue(
        summary.contains("| `src/B.java` | Added | " + PrSummaryGenerator.NO_MODEL_SUMMARY + " |"),
        summary);
    assertFalse(summary.contains(" | - |"), summary);
  }

  @Test
  void shouldExplainPureRenameRowInsteadOfRenderingBareDash() {
    var changedFiles =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/Moved.java", "renamed", true),
            new PrSummaryGenerator.ChangedFile("src/Edited.java", "renamed", false));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(2, 0, 0, changedFiles, summaryWithFiles(), result);

    // A pure rename is excluded from AI review by design, so it never carries a model summary:
    // say so rather than rendering the "-" that reads as a missing summary (#536).
    assertTrue(
        summary.contains(
            "| `src/Moved.java` | Renamed | " + PrSummaryGenerator.PURE_RENAME_SUMMARY + " |"),
        summary);
    // A rename that also changed content WAS reviewed, so its absent summary carries the other
    // reason — the model simply returned no note — not the pure-rename one (#547).
    assertTrue(
        summary.contains(
            "| `src/Edited.java` | Renamed | " + PrSummaryGenerator.NO_MODEL_SUMMARY + " |"),
        summary);
  }

  @Test
  void shouldPreferModelSummaryOverThePureRenameExplanation() {
    var changedFiles =
        List.of(new PrSummaryGenerator.ChangedFile("src/Moved.java", "renamed", true));
    var aiSummary =
        summaryWithFiles(new ReviewResponse.FileSummary("src/Moved.java", "Moved to the new pkg"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 0, 0, changedFiles, aiSummary, result);

    assertTrue(summary.contains("| `src/Moved.java` | Renamed | Moved to the new pkg |"), summary);
    assertFalse(summary.contains(PrSummaryGenerator.PURE_RENAME_SUMMARY), summary);
  }

  @Test
  void shouldOmitChangedFilesSectionWhenNoFiles() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(0, 0, 0, List.of(), summaryWithFiles(), result);

    assertFalse(summary.contains("Changed Files"));
  }

  @Test
  void shouldBoundChangedFilesTableAndReportOverflow() {
    var changedFiles = new java.util.ArrayList<PrSummaryGenerator.ChangedFile>();
    int total = PrSummaryGenerator.MAX_FILE_ROWS + 3;
    for (int i = 0; i < total; i++) {
      changedFiles.add(new PrSummaryGenerator.ChangedFile("src/F" + i + ".java", "modified"));
    }
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(total, 0, 0, changedFiles, null, result);

    assertTrue(summary.contains("`src/F0.java`"));
    assertTrue(summary.contains("`src/F" + (PrSummaryGenerator.MAX_FILE_ROWS - 1) + ".java`"));
    assertFalse(summary.contains("`src/F" + PrSummaryGenerator.MAX_FILE_ROWS + ".java`"));
    assertTrue(summary.contains("…and 3 more file(s)."));
  }

  @Test
  void changesOverviewUsesAuthoritativeTotalsWhenReviewableCountsDiverge() {
    var reviewable = new java.util.ArrayList<PrSummaryGenerator.ChangedFile>();
    for (int i = 0; i < 26; i++) {
      reviewable.add(new PrSummaryGenerator.ChangedFile("src/F" + i + ".java", "modified"));
    }
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(27, 975, 196, reviewable, null, result);

    assertTrue(summary.contains("**Files changed:** 27"), summary);
    assertTrue(summary.contains("**Lines added:** +975"), summary);
    assertTrue(summary.contains("**Lines removed:** -196"), summary);
    assertTrue(summary.contains("`src/F19.java`"));
    assertFalse(summary.contains("`src/F20.java`"));
    assertTrue(summary.contains("…and 7 more file(s)."), summary);
  }

  /**
   * #804 — the rows used to be the first {@code MAX_FILE_ROWS} files in the order GitHub lists
   * them, which is alphabetical, while the model summarizes the files it judges matter. On a large
   * PR the two sets barely overlapped: nearly every row said "Not summarized" and the files that
   * did have a summary were hidden behind the "…and N more" note. The summarized files are the rows
   * now, ahead of the alphabet.
   */
  @Test
  void summarizedFilesAreTheRowsEvenWhenTheAlphabetPutsThemLast() {
    var changedFiles = new java.util.ArrayList<PrSummaryGenerator.ChangedFile>();
    for (int i = 0; i < PrSummaryGenerator.MAX_FILE_ROWS; i++) {
      changedFiles.add(new PrSummaryGenerator.ChangedFile("docs/page" + i + ".md", "modified"));
    }
    changedFiles.add(new PrSummaryGenerator.ChangedFile("src/auth.py", "modified"));
    changedFiles.add(new PrSummaryGenerator.ChangedFile("src/services.py", "added"));
    changedFiles.add(new PrSummaryGenerator.ChangedFile("src/views.py", "modified"));
    // The model lists its entries most impactful first; the table keeps the diff's order instead.
    var aiSummary =
        summaryWithFiles(
            new ReviewResponse.FileSummary("src/views.py", "Adds the billing endpoints"),
            new ReviewResponse.FileSummary("src/auth.py", "Token refresh on expiry"),
            new ReviewResponse.FileSummary("src/services.py", "New billing service"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();
    int total = changedFiles.size();

    var summary = generator.generate(total, 0, 0, changedFiles, aiSummary, result);

    String auth = "| `src/auth.py` | Modified | Token refresh on expiry |";
    String services = "| `src/services.py` | Added | New billing service |";
    String views = "| `src/views.py` | Modified | Adds the billing endpoints |";
    assertTrue(summary.contains(auth), summary);
    assertTrue(summary.contains(services), summary);
    assertTrue(summary.contains(views), summary);
    // Summarized rows first, in the order the diff lists them; the alphabet fills in after.
    assertTrue(summary.indexOf(auth) < summary.indexOf(services), summary);
    assertTrue(summary.indexOf(services) < summary.indexOf(views), summary);
    assertTrue(summary.indexOf(views) < summary.indexOf("| `docs/page0.md` |"), summary);
    // The three rows the summaries took come out of the tail, and the footer counts them.
    int lastFilled = PrSummaryGenerator.MAX_FILE_ROWS - 3 - 1;
    assertTrue(summary.contains("`docs/page" + lastFilled + ".md`"), summary);
    assertFalse(summary.contains("`docs/page" + (lastFilled + 1) + ".md`"), summary);
    assertTrue(summary.contains("…and 3 more file(s)."), summary);
  }

  /**
   * #804 — with fewer summaries than rows, the summarized files lead and the remaining rows are
   * filled from the rest of the change set in the order the diff lists it, so a small PR's table
   * still reads like the diff and a row is never left blank while an unsummarized file waits.
   */
  @Test
  void rowsLeftBySummariesAreFilledFromTheRestInDiffOrder() {
    var changedFiles = new java.util.ArrayList<PrSummaryGenerator.ChangedFile>();
    int total = 25;
    for (int i = 0; i < total; i++) {
      changedFiles.add(new PrSummaryGenerator.ChangedFile("src/F" + i + ".java", "modified"));
    }
    var aiSummary =
        summaryWithFiles(
            new ReviewResponse.FileSummary("src/F21.java", "Late in the alphabet"),
            new ReviewResponse.FileSummary("src/F3.java", "Early in the alphabet"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(total, 0, 0, changedFiles, aiSummary, result);

    String f3 = "| `src/F3.java` | Modified | Early in the alphabet |";
    String f21 = "| `src/F21.java` | Modified | Late in the alphabet |";
    String f0 = "| `src/F0.java` | Modified | " + PrSummaryGenerator.NO_MODEL_SUMMARY + " |";
    String f4 = "| `src/F4.java` | Modified | " + PrSummaryGenerator.NO_MODEL_SUMMARY + " |";
    assertTrue(summary.indexOf(f3) < summary.indexOf(f21), summary);
    assertTrue(summary.indexOf(f21) < summary.indexOf(f0), summary);
    assertTrue(summary.indexOf(f0) < summary.indexOf(f4), summary);
    // 2 summarized + 18 filled: F0-F2 and F4-F18 are shown, F19, F20 and F22-F24 roll up.
    assertTrue(summary.contains("`src/F18.java`"), summary);
    assertFalse(summary.contains("`src/F19.java`"), summary);
    assertFalse(summary.contains("`src/F20.java`"), summary);
    assertFalse(summary.contains("`src/F22.java`"), summary);
    assertTrue(summary.contains("…and 5 more file(s)."), summary);
  }

  /**
   * #804 with the #547 grounding rule kept: a summary naming a path that is not a changed file
   * creates no row and takes no row from the changed files — only the diff decides what is a row.
   * The rollup note is still measured against GitHub's authoritative total, not the rows.
   */
  @Test
  void summaryForAPathThatIsNotAChangedFileCreatesNoRowAndTakesNone() {
    var changedFiles = new java.util.ArrayList<PrSummaryGenerator.ChangedFile>();
    int reviewable = PrSummaryGenerator.MAX_FILE_ROWS + 1;
    for (int i = 0; i < reviewable; i++) {
      changedFiles.add(new PrSummaryGenerator.ChangedFile("src/F" + i + ".java", "modified"));
    }
    var aiSummary =
        summaryWithFiles(
            new ReviewResponse.FileSummary("src/Ghost.java", "Not in this PR at all"),
            new ReviewResponse.FileSummary(
                "src/F" + PrSummaryGenerator.MAX_FILE_ROWS + ".java", "The last file"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(reviewable + 9, 0, 0, changedFiles, aiSummary, result);

    assertFalse(summary.contains("Ghost"), summary);
    assertTrue(
        summary.contains(
            "| `src/F" + PrSummaryGenerator.MAX_FILE_ROWS + ".java` | Modified | The last file |"),
        summary);
    // One summarized row leads, so exactly one unsummarized file drops off the alphabet's tail.
    assertTrue(summary.contains("`src/F" + (PrSummaryGenerator.MAX_FILE_ROWS - 2) + ".java`"));
    assertFalse(summary.contains("`src/F" + (PrSummaryGenerator.MAX_FILE_ROWS - 1) + ".java`"));
    assertTrue(summary.contains("…and 10 more file(s)."), summary);
  }

  /**
   * #804 — the model summarized a whole package as {@code billing/} on the reported PR. A directory
   * is not a changed file: the entry creates no row, and it does not count as a summary for the
   * files under it, which keep saying that no note came back for them.
   */
  @Test
  void directoryEntryCreatesNoRowAndSummarizesNoneOfTheFilesUnderIt() {
    var changedFiles =
        List.of(
            new PrSummaryGenerator.ChangedFile("billing/__init__.py", "added"),
            new PrSummaryGenerator.ChangedFile("billing/models.py", "added"),
            new PrSummaryGenerator.ChangedFile("src/views.py", "modified"));
    var aiSummary =
        summaryWithFiles(
            new ReviewResponse.FileSummary("billing/", "New billing package"),
            new ReviewResponse.FileSummary("src/views.py", "Wires the billing endpoints"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(3, 0, 0, changedFiles, aiSummary, result);

    assertFalse(summary.contains("`billing/`"), summary);
    assertFalse(summary.contains("New billing package"), summary);
    String views = "| `src/views.py` | Modified | Wires the billing endpoints |";
    String init = "| `billing/__init__.py` | Added | " + PrSummaryGenerator.NO_MODEL_SUMMARY + " |";
    String models = "| `billing/models.py` | Added | " + PrSummaryGenerator.NO_MODEL_SUMMARY + " |";
    assertTrue(summary.contains(init), summary);
    assertTrue(summary.contains(models), summary);
    assertTrue(summary.indexOf(views) < summary.indexOf(init), summary);
    assertFalse(summary.contains("more file(s)"), summary);
  }

  @Test
  void shouldEscapePipesInChangedFilesTable() {
    var changedFiles = List.of(new PrSummaryGenerator.ChangedFile("src/a|b.java", "modified"));
    var aiSummary =
        summaryWithFiles(new ReviewResponse.FileSummary("src/a|b.java", "handles a | b case"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 1, 0, changedFiles, aiSummary, result);

    // A path holding a pipe is posted as a name: a code element no cell is cut at.
    assertTrue(summary.contains("| <code>src&#47;a&#124;b&#46;java</code> | Modified |"), summary);
    assertTrue(summary.contains("handles a \\| b case"));
  }

  @Test
  void shouldFoldNewlinesInChangedFilesTableCells() {
    var changedFiles = List.of(new PrSummaryGenerator.ChangedFile("src/A.java", "modified"));
    var aiSummary =
        summaryWithFiles(new ReviewResponse.FileSummary("src/A.java", "first line\nsecond line"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 1, 0, changedFiles, aiSummary, result);

    assertTrue(summary.contains("first line second line"));
    assertFalse(summary.contains("first line\nsecond line"));
  }

  @Test
  void shouldLabelKnownChangeTypesAndFallBackForUnknown() {
    var changedFiles =
        List.of(
            new PrSummaryGenerator.ChangedFile("a", "added"),
            new PrSummaryGenerator.ChangedFile("b", "removed"),
            new PrSummaryGenerator.ChangedFile("c", "renamed"),
            new PrSummaryGenerator.ChangedFile("d", "modified"),
            new PrSummaryGenerator.ChangedFile("e", null),
            new PrSummaryGenerator.ChangedFile("f", "unmerged"),
            new PrSummaryGenerator.ChangedFile("g", ""),
            new PrSummaryGenerator.ChangedFile("h", "deleted"),
            new PrSummaryGenerator.ChangedFile("i", "copied"),
            new PrSummaryGenerator.ChangedFile("j", "CHANGED"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(10, 0, 0, changedFiles, null, result);

    assertTrue(summary.contains("| `a` | Added |"));
    assertTrue(summary.contains("| `b` | Removed |"));
    assertTrue(summary.contains("| `c` | Renamed |"));
    assertTrue(summary.contains("| `d` | Modified |"));
    assertTrue(summary.contains("| `e` | Changed |")); // null status falls back to "Changed"
    assertTrue(summary.contains("| `f` | unmerged |")); // unknown status passes through verbatim
    assertTrue(summary.contains("| `g` | Changed |")); // blank status falls back to "Changed"
    assertTrue(summary.contains("| `h` | Removed |")); // "deleted" aliases to "Removed"
    assertTrue(summary.contains("| `i` | Copied |"));
    assertTrue(summary.contains("| `j` | Modified |")); // matching is case-insensitive
  }

  @Test
  void shouldOmitChangedFilesSectionWhenChangedFilesNull() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(0, 0, 0, null, null, result);

    assertFalse(summary.contains("Changed Files"));
  }

  @Test
  void shouldDropMalformedFileSummariesAndKeepFirstOnDuplicatePath() {
    var changedFiles =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/A.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/B.java", "added"));
    var aiSummary =
        summaryWithFiles(
            new ReviewResponse.FileSummary(null, "no path"),
            new ReviewResponse.FileSummary("  ", "blank path"),
            new ReviewResponse.FileSummary("src/A.java", null),
            new ReviewResponse.FileSummary("src/A.java", "first wins"),
            new ReviewResponse.FileSummary("src/A.java", "second ignored"),
            new ReviewResponse.FileSummary("src/B.java", "b note"));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(2, 1, 0, changedFiles, aiSummary, result);

    assertTrue(summary.contains("| `src/A.java` | Modified | first wins |"));
    assertFalse(summary.contains("second ignored"));
    assertTrue(summary.contains("| `src/B.java` | Added | b note |"));
  }

  private static ReviewResponse.Summary summaryWithFiles(ReviewResponse.FileSummary... files) {
    return ReviewResponse.Summary.builder()
        .overallAssessment("ok")
        .fileSummaries(List.of(files))
        .build();
  }

  @Test
  void shouldRenderWalkthroughDiagramAsCollapsibleMermaidBlock() {
    var aiSummary = summaryWithDiagram("flowchart TD\n  A[Start] --> B[End]");
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertTrue(summary.contains("### Control-Flow Diagram"));
    assertTrue(summary.contains("<details>"));
    assertTrue(summary.contains("```mermaid\nflowchart TD"));
    assertTrue(summary.contains("A[Start] --> B[End]"));
    assertTrue(summary.contains("</details>"));
  }

  @Test
  void shouldRenderCiUnavailableNoteWhenCiUnreadableInsteadOfCelebrating() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .ciUnreadable(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), null, result);

    assertTrue(summary.contains("CI Status Unavailable"));
    assertTrue(summary.contains("could not be read"));
    assertFalse(summary.contains(PrSummaryGenerator.ZERO_ISSUES_MESSAGE));
    assertTrue(
        summary.contains(
            "the CI status could not be read, so the review cannot be approved until it can be"
                + " confirmed"),
        summary);
    assertFalse(summary.contains("confirmed green"), summary);
  }

  @Test
  void approvedDespiteUnreadableCiNotesSoftGatingInSummary() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .ciUnreadable(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), null, result);

    assertTrue(summary.contains(PrSummaryGenerator.ZERO_ISSUES_MESSAGE), summary);
    assertTrue(summary.contains("CI Status Unavailable"), summary);
    assertTrue(summary.contains("gating is not strict"), summary);
    assertFalse(summary.contains("approval is held"), summary);
  }

  @Test
  void unreadableCiWithTruncationReportsBothWithoutClaimingNotGreen() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(2)
            .ciUnreadable(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), null, result);

    assertTrue(
        summary.contains(
            "the CI status could not be read, and the diff was too large to review in full"),
        summary);
    assertFalse(summary.contains("confirmed green"), summary);
    assertTrue(summary.contains("partial review"), summary);
    assertTrue(summary.contains("CI Status Unavailable"), summary);
  }

  @Test
  void shouldNotRenderDiagramWhenFeatureDisabledEvenIfModelVolunteersOne() {
    var disabled = new PrSummaryGenerator(false);
    var aiSummary = summaryWithDiagram("flowchart TD\n  A[Start] --> B[End]");
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = disabled.generate(1, 5, 0, List.of(), aiSummary, result);

    assertFalse(summary.contains("Control-Flow Diagram"));
    assertFalse(summary.contains("```mermaid"));
  }

  @Test
  void shouldOmitDiagramSectionWhenBlankOrNull() {
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    for (var aiSummary : List.of(summaryWithDiagram(null), summaryWithDiagram("   "))) {
      var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);
      assertFalse(summary.contains("Control-Flow Diagram"));
      assertFalse(summary.contains("```mermaid"));
    }
  }

  @Test
  void shouldStripBacktickFencesSoTheDiagramCannotBreakOut() {
    var aiSummary = summaryWithDiagram("```mermaid\nflowchart TD\n  A --> B\n```");
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertEquals(1, countOccurrences(summary, "```mermaid"));
    assertEquals(2, countOccurrences(summary, "```"));
    assertTrue(summary.contains("flowchart TD"));
  }

  @Test
  void shouldDropUnrecognizedDiagramSource() {
    var aiSummary = summaryWithDiagram("This change refactors the parser and adds a cache.");
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertFalse(summary.contains("Control-Flow Diagram"));
  }

  @Test
  void shouldDropOversizedDiagram() {
    var huge = "flowchart TD\n" + "  A --> B\n".repeat(PrSummaryGenerator.MAX_DIAGRAM_CHARS);
    var aiSummary = summaryWithDiagram(huge);
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertFalse(summary.contains("Control-Flow Diagram"));
  }

  @Test
  void shouldDropDiagramThatIsOnlyAFenceTag() {
    var aiSummary = summaryWithDiagram("```mermaid```");
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertFalse(summary.contains("Control-Flow Diagram"));
  }

  @Test
  void shouldRenderSequenceDiagramWithAsParticipantSyntax() {
    var aiSummary =
        summaryWithDiagram(
            """
            sequenceDiagram
              participant O as ReviewOrchestrator
              participant L as ReviewContextLoader
              O->>L: load()
              L-->>O: ReviewContext
            """);
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertTrue(summary.contains("### Control-Flow Diagram"));
    assertTrue(summary.contains("```mermaid\nsequenceDiagram"));
    assertTrue(summary.contains("participant O as ReviewOrchestrator"));
  }

  @Test
  void shouldRenderSequenceDiagramWhenBracketsAppearOnlyInTheAsDisplayName() {
    var aiSummary =
        summaryWithDiagram(
            """
            sequenceDiagram
              participant A as [User]
              participant S as Server
              A->>S: request()
            """);
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertTrue(summary.contains("### Control-Flow Diagram"));
    assertTrue(summary.contains("participant A as [User]"));
  }

  @Test
  void shouldDropSequenceDiagramWithBracketLabeledParticipants() {
    var aiSummary =
        summaryWithDiagram(
            """
            sequenceDiagram
              participant O["ReviewOrchestrator"]
              participant L["ReviewContextLoader"]
              O->>L: "load()"
            """);
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertFalse(summary.contains("Control-Flow Diagram"));
    assertFalse(summary.contains("```mermaid"));
  }

  @Test
  void shouldDropSequenceDiagramWithBraceLabeledActor() {
    var aiSummary =
        summaryWithDiagram(
            "sequenceDiagram\n  actor U as User\n  actor B{\"Bot\"}\n  U->>B: ask()");
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertFalse(summary.contains("Control-Flow Diagram"));
    assertFalse(summary.contains("```mermaid"));
  }

  @Test
  void shouldKeepFlowchartWithBracketLabelsWhenRejectingSequenceParticipants() {
    var aiSummary = summaryWithDiagram("flowchart TD\n  A[\"call foo()\"] --> B{\"ready?\"}");
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 5, 0, List.of(), aiSummary, result);

    assertTrue(summary.contains("### Control-Flow Diagram"));
    assertTrue(summary.contains("A[\"call foo()\"] --> B{\"ready?\"}"));
  }

  @Test
  void shouldRenderLargePrNudgeAfterTheCelebrationWhenEnabledAndNothingPostedInline() {
    // The #343 fixture: a PR well over the file threshold whose review produced no findings at
    // all. The celebration still renders — the review really did find nothing — but the summary
    // now also says that on a change this size, that is worth checking by hand.
    var nudging = new PrSummaryGenerator(false, new LargePrNudge(true, 20, 1000));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = nudging.generate(42, 3102, 876, List.of(), null, result);

    assertTrue(summary.contains(PrSummaryGenerator.ZERO_ISSUES_MESSAGE), summary);
    assertTrue(summary.contains(LargePrNudge.NUDGE_HEADING), summary);
    assertTrue(
        summary.contains("no inline findings across 42 changed files (+3102 -876)"), summary);
    // Ordering: the caveat reads after the celebration it qualifies.
    assertTrue(
        summary.indexOf(LargePrNudge.NUDGE_HEADING)
            > summary.indexOf(PrSummaryGenerator.ZERO_ISSUES_MESSAGE),
        summary);
  }

  @Test
  void shouldNotRenderLargePrNudgeOnASmallCleanPr() {
    var nudging = new PrSummaryGenerator(false, new LargePrNudge(true, 20, 1000));
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = nudging.generate(3, 120, 45, List.of(), null, result);

    assertTrue(summary.contains(PrSummaryGenerator.ZERO_ISSUES_MESSAGE), summary);
    assertFalse(summary.contains(LargePrNudge.NUDGE_HEADING), summary);
  }

  @Test
  void shouldNotRenderLargePrNudgeWhenTheFeatureIsOff() {
    // The shipped default: the test-visible single-arg constructor leaves the nudge disabled, so
    // even a huge finding-free PR renders exactly the summary it renders today.
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(120, 20000, 9000, List.of(), null, result);

    assertFalse(summary.contains(LargePrNudge.NUDGE_HEADING), summary);
  }

  private static ReviewResponse.Summary summaryWithDiagram(String diagram) {
    return ReviewResponse.Summary.builder()
        .overallAssessment("ok")
        .walkthroughDiagram(diagram)
        .build();
  }

  private static int countOccurrences(String haystack, String needle) {
    int count = 0;
    for (int i = haystack.indexOf(needle);
        i >= 0;
        i = haystack.indexOf(needle, i + needle.length())) {
      count++;
    }
    return count;
  }

  // ---------------------------------------------------------------------------------------------
  // #588 — one observation, one surface. The corpus below is the verbatim text ThrillhouseBot
  // published on devops-thiago/ThrillhouseBot-test #23 (Java) and #22 (C), where the same claim was
  // asserted as an inline finding, again as a description-gap bullet, and again as its own clause
  // in a Changed Files walkthrough row.
  // ---------------------------------------------------------------------------------------------

  @Test
  void restatedDescriptionGapAndWalkthroughClauseCollapseToTheInlineFinding() {
    var findings =
        List.of(
            new Finding(
                RiskLevel.HIGH,
                "src/main/java/com/thrillhouse/scheduler/Main.java",
                22,
                "Main passes a hardcoded empty task list, so nothing is ever dispatched",
                "desc",
                null,
                null));
    var aiSummary =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .high(1)
            .overallAssessment("ok")
            .descriptionGaps(
                List.of(
                    "The runnable entry point passes a hardcoded empty task list to `dispatchDueTasks`,"
                        + " so the shipped service cannot actually dispatch any task.",
                    "PR says TaskRunRepository persists run history, but the added class only contains"
                        + " searchRunsByTaskName; no insert/update/upsert write path is present in the"
                        + " diff."))
            .fileSummaries(
                List.of(
                    new ReviewResponse.FileSummary(
                        "src/main/java/com/thrillhouse/scheduler/Main.java",
                        "Added one-shot entry point; hardcodes an empty task list and reads only"
                            + " registry URL env var")))
            .build();
    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    var summary =
        generator.generate(
            1,
            30,
            0,
            List.of(
                new PrSummaryGenerator.ChangedFile(
                    "src/main/java/com/thrillhouse/scheduler/Main.java", "added")),
            aiSummary,
            result);

    // The claim keeps its most specific surface: the inline finding.
    assertTrue(
        summary.contains(
            "**HIGH:** Main passes a hardcoded empty task list, so nothing is ever dispatched"),
        summary);
    // ...and is gone from the other two.
    assertFalse(summary.contains("the shipped service cannot actually dispatch any task"), summary);
    assertFalse(summary.contains("hardcodes an empty task list"), summary);
    // The walkthrough row survives, still summarising the file (the deliberate nuance in #588).
    assertTrue(
        summary.contains(
            "| `src/main/java/com/thrillhouse/scheduler/Main.java` | Added | Added one-shot entry"
                + " point |"),
        summary);
    // A gap that states something no finding states is untouched.
    assertTrue(summary.contains("no insert/update/upsert write path"), summary);
    assertTrue(summary.contains("### ⚠️ Description vs. Implementation"), summary);
  }

  @Test
  void restatedGapCollapsesEvenWhenTheFindingIsNotAKeyFinding() {
    // ThrillhouseBot-test #22: the dead-config claim was 8th by severity, so it never reached the
    // Key Findings list — the dedupe still has to see it as published.
    var findings = new java.util.ArrayList<Finding>();
    for (int i = 0; i < 5; i++) {
      findings.add(
          new Finding(
              RiskLevel.CRITICAL, "src/other" + i + ".c", i, "Unrelated " + i, "d", null, null));
    }
    findings.add(
        new Finding(
            RiskLevel.MEDIUM,
            "src/main.c",
            45,
            "LOGD_BAN_REFRESH_INTERVAL is dead config; banlist is never refreshed",
            "desc",
            null,
            null));
    var aiSummary =
        ReviewResponse.Summary.builder()
            .totalFindings(6)
            .critical(5)
            .medium(1)
            .overallAssessment("ok")
            .descriptionGaps(
                List.of(
                    "Periodic banned-IP refresh claimed in the PR is not implemented: banlist_fetch is"
                        + " called only once at startup (src/main.c:45) and LOGD_BAN_REFRESH_INTERVAL"
                        + " is read into cfg.ban_refresh_interval (src/config.c:46) but never used.",
                    "Duplicate skipping is claimed to last 'within a connection's lifetime', but dedup"
                        + " state is process-global in rotator.c (already_seen/remember), so identical"
                        + " messages from different clients/connections are also dropped."))
            .build();
    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .criticalCount(5)
            .mediumCount(1)
            .highestRisk(RiskLevel.CRITICAL)
            .firstReview(true)
            .build();

    var summary = generator.generate(2, 60, 0, List.of(), aiSummary, result);

    assertFalse(summary.contains("Periodic banned-IP refresh claimed in the PR"), summary);
    assertTrue(summary.contains("dedup state is process-global in rotator.c"), summary);
  }

  @Test
  void descriptionGapsSectionNamesTheFindingEveryBulletRestates() {
    var findings =
        List.of(
            new Finding(
                RiskLevel.HIGH,
                "src/rotator.c",
                45,
                "LOGD_MAX_FILE_SIZE never enforced; no rotation despite docs",
                "desc",
                null,
                null));
    var aiSummary =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .high(1)
            .overallAssessment("ok")
            .descriptionGaps(
                List.of(
                    "Per-source 'rotated' log files and LOGD_MAX_FILE_SIZE rollover claimed in the PR"
                        + " and docs: rotator_write always appends to <source>.log and never reads"
                        + " r->max_file_size (src/rotator.c:13,45); no rotation logic exists."))
            .build();
    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .highCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 10, 0, List.of(), aiSummary, result);

    // #588 still collapses the bullet onto the finding — the claim is not stated twice...
    assertFalse(summary.contains("no rotation logic exists"), summary);
    // ...but the section itself survives and names the finding it collapsed onto (#637, #964),
    // instead of saying that some finding below covers it.
    assertTrue(summary.contains("### ⚠️ Description vs. Implementation"), summary);
    assertTrue(
        summary.contains(
            "- "
                + PrSummaryGenerator.GAP_FINDING_PREFIX
                + ReadBackMarkers.GAP_FINDING
                + "LOGD_MAX_FILE_SIZE never enforced; no rotation despite docs (`src/rotator.c:45`)"),
        summary);
    assertFalse(summary.contains("is reported as a finding below"), summary);
  }

  @Test
  void descriptionGapsSectionListsTheGapWhenEveryFindingItRestatesWasDemoted() {
    // #717: the model reported one description gap, #588 collapsed it onto the one finding that
    // states the same claim, and the verifier then demoted that finding into the collapsed
    // double-check block. The ⚠️ heading was left promising a mismatch "reported as a finding
    // below" while the only thing below was a hedged maybe behind a toggle (#718).
    var gap =
        "The PR description says the docs deploy now fails loudly instead of a silent miss, but"
            + " the publish-docs job exits 0 as soon as `gh workflow run` accepts the dispatch, so"
            + " a deploy-stage failure in the dispatched docs.yml run leaves release.yml green"
            + " with no signal.";
    var findings =
        List.of(
            new Finding(
                RiskLevel.MEDIUM,
                Confidence.LOW,
                ".github/workflows/release.yml",
                88,
                "publish-docs exits 0 once the dispatch is accepted, so a failure in the dispatched"
                    + " docs.yml run leaves release.yml green",
                "desc",
                null,
                null));
    var aiSummary =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .medium(1)
            .overallAssessment("ok")
            .descriptionGaps(List.of(gap))
            .build();
    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.COMMENT))
            .mediumCount(1)
            .highestRisk(RiskLevel.MEDIUM)
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 10, 0, List.of(), aiSummary, result);

    assertTrue(summary.contains("### ⚠️ Description vs. Implementation"), summary);
    // The unhedged statement of the mismatch reaches the reader instead of being deleted in
    // favour of the hedged double-check bullet, which is the weaker surface of the two.
    assertTrue(summary.contains(gap), summary);
    assertFalse(summary.contains(PrSummaryGenerator.GAP_FINDING_PREFIX), summary);
  }

  @Test
  void descriptionGapsSectionIsOmittedWhenTheModelReportedNoGap() {
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("Adds a cache wrapper.")
            .build();
    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 10, 0, List.of(), aiSummary, result);

    // The summary came back, so the check ran; with no mismatch there is nothing to say, and the
    // purpose paragraph moves straight on to the next section (#867).
    assertTrue(summary.contains("Adds a cache wrapper."), summary);
    assertFalse(summary.contains("Description vs. Implementation"), summary);
    assertFalse(summary.contains("No mismatch found"), summary);
    assertTrue(summary.contains("Adds a cache wrapper.\n\n### Changes Overview"), summary);
  }

  @Test
  void walkthroughRowThatOnlySummarisesItsFileIsNeverTrimmed() {
    var findings =
        List.of(
            new Finding(
                RiskLevel.CRITICAL,
                "src/rotator.c",
                43,
                "Path traversal: unvalidated client source reaches fopen path",
                "desc",
                null,
                null));
    var aiSummary =
        summaryWithFiles(
            new ReviewResponse.FileSummary(
                "src/rotator.c",
                "Dedup + append to <source>.log using an unvalidated client source path"),
            new ReviewResponse.FileSummary("src/banlist.h", "Declares banlist API"));
    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.REQUEST_CHANGES))
            .criticalCount(1)
            .highestRisk(RiskLevel.CRITICAL)
            .firstReview(true)
            .build();

    var summary =
        generator.generate(
            2,
            20,
            0,
            List.of(
                new PrSummaryGenerator.ChangedFile("src/rotator.c", "added"),
                new PrSummaryGenerator.ChangedFile("src/banlist.h", "added")),
            aiSummary,
            result);

    // A single-clause row is the file's summary, not a re-assertion — it stays even though it
    // overlaps the inline finding heavily. Its "<source>" is escaped, so it shows as text instead
    // of reading as a tag.
    assertTrue(
        summary.contains(
            "| `src/rotator.c` | Added | Dedup + append to &lt;source>.log using an unvalidated"
                + " client source path |"),
        summary);
    assertTrue(summary.contains("| `src/banlist.h` | Added | Declares banlist API |"), summary);
  }

  @Test
  void aCarriedFindingIsCountedListedAndMarkedWhileTheRoundsOwnIsNot() {
    var carriedLow =
        new Finding(RiskLevel.LOW, "src/Old.java", 7, "Stale comment", "d", null, null);
    var carriedDoubleCheck =
        new Finding(
            RiskLevel.MEDIUM, Confidence.LOW, "src/Old.java", 9, "Maybe racy", "d", null, null);
    var fresh = new Finding(RiskLevel.HIGH, "src/New.java", 3, "Unchecked cast", "d", null, null);
    var round =
        ReviewResult.builder(
                List.of(fresh),
                // The state a high finding at high confidence gives; a comment review would mark
                // its row.
                new ReviewResult.Verdict(
                    ReviewState.REQUEST_CHANGES, false, ReviewResult.CheckRunSettings.DEFAULT))
            .highCount(1)
            .highestRisk(RiskLevel.HIGH)
            .previousStatuses(
                List.of(
                    new ReviewResult.PreviousFindingStatus(1, "unresolved", "still there"),
                    new ReviewResult.PreviousFindingStatus(2, "unresolved", "still there")))
            .openPreviousFindings(List.of(carriedLow, carriedDoubleCheck))
            .build();

    var summary = new PrSummaryGenerator(false).generate(2, 3, 1, List.of(), null, round);

    assertTrue(summary.contains("| 🟠 High | 1 |"), summary);
    assertTrue(summary.contains("| 🟡 Medium | 1 |"), summary);
    assertTrue(summary.contains("| 🔵 Low | 1 |"), summary);
    assertTrue(summary.contains(PrSummaryGenerator.carriedCountNote(2)), summary);
    assertTrue(
        summary.contains("- **HIGH:** Unchecked cast (`src/New.java:3`)\n"),
        "the round's own finding carries no marker: " + summary);
    assertTrue(
        summary.contains(
            "- **LOW:** Stale comment (`src/Old.java:7`) " + PrSummaryGenerator.CARRIED_NOTE),
        summary);
    assertTrue(
        summary.contains("Maybe racy (`src/Old.java:9`) ")
            && summary.contains(PrSummaryGenerator.CARRIED_NOTE + "\n\nTo clear an item that"),
        summary);
  }

  @Test
  void theCarriedCountNoteIsSingularForOneFinding() {
    assertEquals(
        """
        _Counts every finding still open on this pull request, including 1 finding raised by an \
        earlier review._

        """,
        PrSummaryGenerator.carriedCountNote(1));
  }

  @Test
  void currentStateIsTheRoundItselfWhenNothingEarlierIsOpen() {
    var round =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE)).build();
    var state = PrSummaryGenerator.currentState(round, BlockingStrictness.BALANCED);
    assertSame(round, state.result());
    assertTrue(state.carried().isEmpty());
  }

  private static Finding finding(RiskLevel risk, String file, int line, String title) {
    return new Finding(risk, Confidence.HIGH, file, line, title, "d", null, null);
  }

  private static ReviewResult roundWith(List<Finding> own, List<Finding> open) {
    return ReviewResult.builder(
            own,
            new ReviewResult.Verdict(
                ReviewState.COMMENT, false, ReviewResult.CheckRunSettings.DEFAULT))
        .requiredContextsKnown(false)
        .openPreviousFindings(open)
        .build();
  }

  @Test
  void anExactReRaiseIsFoldedIntoTheRoundsEntryAtTheHigherSeverityAndMarkedCarried() {
    var earlier = finding(RiskLevel.CRITICAL, "src/A.java", 12, "Null body crashes the handler");
    var raised = finding(RiskLevel.LOW, "src/A.java", 12, "  null body crashes the handler ");
    var other = finding(RiskLevel.MEDIUM, "src/A.java", 12, "Unbounded body size");

    var state =
        PrSummaryGenerator.currentState(
            roundWith(List.of(raised), List.of(earlier, other)), BlockingStrictness.BALANCED);

    assertEquals(2, state.result().findings().size());
    var folded = state.result().findings().get(0);
    assertEquals(RiskLevel.CRITICAL, folded.risk());
    assertEquals(raised.title(), folded.title());
    assertEquals(1, state.result().criticalCount());
    assertEquals(1, state.result().mediumCount());
    assertEquals(0, state.result().lowCount());
    assertEquals(2, state.carried().size());
    assertTrue(state.carried().contains(folded));
  }

  @Test
  void aRoundFindingAbsorbsAtMostOneEarlierFindingAndKeepsItsOwnHigherSeverity() {
    var first = finding(RiskLevel.LOW, "src/A.java", 3, "Same title");
    var second = finding(RiskLevel.LOW, "src/A.java", 3, "Same title");
    var raised = finding(RiskLevel.HIGH, "src/A.java", 3, "Same title");

    var state =
        PrSummaryGenerator.currentState(
            roundWith(List.of(raised), List.of(first, second)), BlockingStrictness.BALANCED);

    assertSame(raised, state.result().findings().get(0));
    assertSame(second, state.result().findings().get(1));
    assertEquals(2, state.carried().size());
    assertEquals(1, state.result().highCount());
    assertEquals(1, state.result().lowCount());
  }

  @Test
  void reRaisesRequiresTheSameFileLineAndTitle() {
    var earlier = finding(RiskLevel.HIGH, "src/A.java", 5, "Title");
    assertTrue(
        PrSummaryGenerator.reRaises(finding(RiskLevel.LOW, "src/A.java", 5, "title"), earlier));
    assertFalse(
        PrSummaryGenerator.reRaises(finding(RiskLevel.HIGH, "src/A.java", 6, "Title"), earlier));
    assertFalse(
        PrSummaryGenerator.reRaises(finding(RiskLevel.HIGH, "src/B.java", 5, "Title"), earlier));
    assertFalse(
        PrSummaryGenerator.reRaises(finding(RiskLevel.HIGH, "src/A.java", 5, "Other"), earlier));
    assertFalse(
        PrSummaryGenerator.reRaises(finding(RiskLevel.HIGH, "src/A.java", 5, null), earlier));
    assertFalse(
        PrSummaryGenerator.reRaises(finding(RiskLevel.HIGH, "src/A.java", 5, " "), earlier));
    assertFalse(
        PrSummaryGenerator.reRaises(
            finding(RiskLevel.HIGH, "src/A.java", 5, "Title"),
            finding(RiskLevel.HIGH, "src/A.java", 5, null)));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // react #154 round 1: one-dash arrows.
        "flowchart TD\n  A[\"Poller\"] -> B[\"Tracker\"]",
        // #152 round 2: a sequence-diagram arrow in a flowchart.
        "flowchart TD\n  A[\"Client\"] ->> B[\"Server\"]",
        // #154 round 2: a stray comma after a node.
        "flowchart TD\n  PE[\"pending\"],\n  PE --> DONE[\"done\"]",
        "flowchart TD\n  A[\"x\"] --> B[\"y\"],",
        "graph LR\n  A[\"open --> B",
        "flowchart TD\n  A[\"x\"] --> B[\"y\"",
        "flowchart TD\n  A(\"x\"] --> B",
        // Unquoted labels GitHub rejects though their brackets balance.
        "flowchart TD\n  A(f(x)) --> B",
        "flowchart TD\n  A(t: 3) --> B",
        "flowchart TD\n  A[x & y] --> B",
        // An edge label left open.
        "flowchart TD\n  A -->|x B",
        // Two edge labels left open on one line do not pair across the arrow between them.
        "flowchart TD\n  A -->|x B -->|y C",
        "flowchart TD\n  A -->|x B ==> |y C",
        // A doubled arrowhead, a sequence diagram's arrow under a flowchart header.
        "flowchart TD\n  A-->>B",
        "flowchart TD\n  A -->> B",
        // A single-dash two-way edge is not a Mermaid link; the two-dash one is kept below.
        "flowchart TD\n  A <-> B",
        // A stray dot before an arrowhead, and a direction Mermaid does not have.
        "flowchart TD\n  A .-> B",
        "flowchart XY\n  A --> B",
        "flowchart TD XY\n  A --> B",
        "graph LR LR\n  A --> B",
        // Statements on the header line, separated by semicolons, are checked too.
        "flowchart TD; A -> B; B --> C",
        // A comma between two bare node ids.
        "flowchart TD\n  A --> B, C --> D",
        "graph LR;A(f(x))-->B",
        "flowchart TD\n  A] --> B",
        // A flag shape that never closes, or one whose label breaks it.
        "flowchart TD\n  A>flag --> B",
        "flowchart TD\n  A>t: 3] --> B",
        // A slash inside an unquoted label, which the diagram prompt says GitHub rejects.
        "flowchart TD\n  A[src/main.java] --> B",
        "flowchart TD\n  A --> B,"
      })
  void aFlowchartThatWouldNotParseIsOmitted(String diagram) {
    assertFalse(PrSummaryGenerator.flowchartParses(diagram), diagram);
    var summary =
        generator.generate(
            1,
            10,
            0,
            List.of(),
            ReviewResponse.Summary.builder()
                .overallAssessment("ok")
                .prPurpose("p")
                .walkthroughDiagram(diagram)
                .build(),
            roundWith(List.of(), List.of()));
    assertFalse(summary.contains("Control-Flow Diagram"), summary);
  }

  @Test
  void aDiagramWhoseFirstLineIsADirectiveIsOmittedUnrecognised() {
    // The type keyword must open the first line; a directive or comment there leaves the diagram
    // unrecognised, so it is omitted even though its body would parse.
    var directive = "%%{init: {'theme': 'dark'}}%%\nflowchart TD\n  A --> B";
    var summary =
        generator.generate(
            1,
            10,
            0,
            List.of(),
            ReviewResponse.Summary.builder()
                .overallAssessment("ok")
                .prPurpose("p")
                .walkthroughDiagram(directive)
                .build(),
            roundWith(List.of(), List.of()));

    assertFalse(summary.contains("Control-Flow Diagram"), summary);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "flowchart TD\n  A[\"call foo() -> bar\"] --> B{\"ready?\"}\n  B -->|yes -> go| C",
        "flowchart LR\n  A -.-> B\n  B ==> C\n  C --- D\n  D -- text --> E\n  E <--> F",
        "flowchart LR\n  A -->|x-y| B -->|re-try| C ==>|go| D",
        // Interior link characters in a label, and comma statements after a semicolon.
        "flowchart LR\n  A -->|retry--fallback| B ==>|a==b| C",
        "flowchart LR\n  A -->|calls a --> b| B -->|then c ==> d| C",
        // A closed label whose text ends in a link, before one node.
        "flowchart LR\n  A -->|goes -->| B",
        "flowchart LR\n  A -->|goes -->| B[\"end\"] --> C",
        "flowchart TD; A --> B; class A,B hot",
        "flowchart TD\n  A --> B; style A fill:#f9f,stroke:#333",
        "graph TD\n  subgraph S [\"Store\"]\n    A([\"Fetch, merge\"]) --> B[(\"db\")]\n  end",
        "flowchart TD\n  %% a comment, with commas,\n  A --> B\n  class A,B hot\n  linkStyle 0,1 x",
        "flowchart TD\n  A --> B & C\n  C{{\"hex\"}} --> D",
        "flowchart TD\n\n  A --> B",
        "flowchart TD; A --> B; B --> C",
        "flowchart BT\n  A -.-> B",
        "graph RL\n  A --> B",
        "flowchart TD\n  A[a, b] --> B(c, d)",
        "graph",
        // The asymmetric (flag) shape, quoted and bare, beside arrows whose '>' follows a dash.
        "flowchart TD\n  Deploy>\"release\"] --> Prod",
        "flowchart TD\n  Deploy>release] -->Prod\n  Prod ==>Done",
        "flowchart TD\n  deploy_>release] --> B[a>b]",
        // Slanted shapes, and a slash inside a quoted label.
        "flowchart TD\n  A[/input/] --> B[\\base/] --> C[/top\\]",
        "flowchart TD\n  A[\"src/main.java\"] --> B"
      })
  void aFlowchartThatParsesIsKept(String diagram) {
    assertTrue(PrSummaryGenerator.flowchartParses(diagram), diagram);
  }

  @Test
  void theScanSecretKeepsItsKeyFindingsPlaceAgainstFiveModelHighs() {
    // zig #190, rust #195: five model HIGHs filled the list and the deterministic HIGH secret,
    // listed last, was cut.
    var own = new ArrayList<Finding>();
    for (var i = 0; i < 5; i++) {
      own.add(finding(RiskLevel.HIGH, "src/A.java", 10 + i, "Model high " + i));
    }
    var secret =
        new Finding(
            RiskLevel.HIGH,
            Confidence.HIGH,
            "src/Config.java",
            3,
            SecurityRule.GITHUB_TOKEN.secretTitleHead() + " (ghp_…, 40 chars)",
            "d\n\n" + SecurityScan.PROVENANCE,
            null,
            null);
    own.add(secret);
    // A model finding whose title only starts like a scan title gets no such place.
    var lookalike =
        finding(
            RiskLevel.HIGH,
            "src/B.java",
            7,
            SecurityRule.GITHUB_TOKEN.secretTitleHead() + " (from the model)");
    own.add(lookalike);
    own.add(finding(RiskLevel.MEDIUM, "src/A.java", 40, "Model medium"));

    var summary = generator.generate(1, 10, 0, List.of(), null, roundWith(own, List.of()));

    var keyFindings = summary.substring(summary.indexOf("### Key Findings"));
    assertTrue(keyFindings.indexOf(secret.title()) > 0, summary);
    assertTrue(keyFindings.indexOf(secret.title()) < keyFindings.indexOf("Model high 0"), summary);
    assertFalse(keyFindings.contains("Model high 4"), summary);
    assertFalse(keyFindings.contains(lookalike.title()), summary);
    assertTrue(keyFindings.contains(PrSummaryGenerator.keyFindingsMoreLine(3)), summary);
  }

  @Test
  void keyFindingsWithinTheCapCarryNoMoreLine() {
    var summary =
        generator.generate(
            1,
            10,
            0,
            List.of(),
            null,
            roundWith(List.of(finding(RiskLevel.HIGH, "src/A.java", 1, "Only one")), List.of()));

    assertFalse(summary.contains("more finding"), summary);
    assertEquals(
        "- _…and 1 more finding, each on its own review thread._\n",
        PrSummaryGenerator.keyFindingsMoreLine(1));
  }

  /** A finding reporting that the change contradicts the PR description (#964). */
  private static Finding descriptionFinding(String file, int line, String title, String desc) {
    return new Finding(RiskLevel.MEDIUM, Confidence.HIGH, file, line, title, desc, null, null);
  }

  private static ReviewResponse.Summary summaryWithGaps(List<String> gaps) {
    return ReviewResponse.Summary.builder()
        .totalFindings(1)
        .medium(1)
        .overallAssessment("ok")
        .prPurpose("Adds a service.")
        .descriptionGaps(gaps)
        .build();
  }

  @Test
  void aDescriptionFindingTheCallGaveNoGapForIsNamedInTheSection() {
    // csharp #174: the section listed only the linked-issue gap while the finding said "No retry
    // or backoff … contrary to the PR's stated behavior".
    var retry =
        descriptionFinding(
            "csharp/IssuanceService.cs",
            41,
            "Registry calls are not retried",
            "No retry or backoff wraps the registry call, contrary to the PR's stated behavior.");
    var unrelated = finding(RiskLevel.HIGH, "csharp/Program.cs", 3, "Port is hardcoded");
    var gap = "Linked issue #116: renewal reminders — no changed file sends them.";

    var summary =
        generator.generate(
            2,
            10,
            0,
            List.of(),
            summaryWithGaps(List.of(gap)),
            roundWith(List.of(unrelated, retry), List.of()));

    assertTrue(
        summary.contains(
            PrSummaryGenerator.GAPS_HEADING
                + "\n"
                + PrSummaryGenerator.GAPS_INTRO_WITH_ISSUE
                + "- "
                + gap
                + "\n- "
                + PrSummaryGenerator.GAP_FINDING_PREFIX
                + ReadBackMarkers.GAP_FINDING
                + "Registry calls are not retried (`csharp/IssuanceService.cs:41`)"
                + ReadBackMarkers.GAP_FINDING
                + "\n\n"),
        summary);
    assertFalse(
        summary.contains(
            PrSummaryGenerator.GAP_FINDING_PREFIX + ReadBackMarkers.GAP_FINDING + "Port"),
        summary);
  }

  @Test
  void theSectionStaysWhileADescriptionFindingFromAnEarlierRoundIsOpen() {
    // go #187 round 3: the call returned no gap and the section vanished while the caching gap
    // finding raised in round 1 was still open.
    var cache =
        descriptionFinding(
            "go/handler.go",
            35,
            "Description claims five-minute result caching; no cache exists in the code",
            "The PR description states results are cached for five minutes.");

    var summary =
        generator.generate(
            2, 10, 0, List.of(), summaryWithGaps(List.of()), roundWith(List.of(), List.of(cache)));

    assertTrue(
        summary.contains(
            PrSummaryGenerator.GAPS_HEADING
                + "\nThe PR description does not fully match the change:\n- "
                + PrSummaryGenerator.GAP_FINDING_PREFIX
                + ReadBackMarkers.GAP_FINDING
                + "Description claims five-minute result caching; no cache exists in the code"
                + " (`go/handler.go:35`)"
                + ReadBackMarkers.GAP_FINDING
                + "\n"),
        summary);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description omits the retry path, which the code never takes.",
        "The description does not cover the new module.",
        "The description promised retries; none exist.",
        "The description leaves error handling unstated.",
        "The description clearly asserts idempotency; the handler is not idempotent.",
        "The description lists a retry path that no changed file has.",
        "The PR body says results are cached.",
        "The pull request's description mentions a five-minute cache.",
        "The cache here is inconsistent with the stated five-minute limit.",
        "Unlike the PR, the code retries once.",
        "This contradicts the stated intent of the change.",
        "The PR title says the cache is bounded; it is not.",
        "The author claims five-minute caching; no cache exists.",
        "The pull request states that retries back off; they do not."
      })
  void aDescriptionFindingWithAnyClaimVerbIsNamed(String description) {
    var finding = descriptionFinding("src/A.java", 3, "Retry path missing", description);

    assertEquals(
        List.of(finding),
        PrSummaryGenerator.descriptionFindings(List.of(), List.of(finding), NO_SOURCES));
  }

  @Test
  void aFindingWithNoDescriptionIsJudgedOnItsTitle() {
    var finding = descriptionFinding("src/A.java", 3, "Description claims a bounded cache", null);

    assertEquals(
        List.of(finding),
        PrSummaryGenerator.descriptionFindings(List.of(), List.of(finding), NO_SOURCES));
  }

  @Test
  void aShapePiecedTogetherAcrossTitleAndDescriptionIsNotAClaim() {
    // The title ends in "description" and the description opens with a claim verb: read as one
    // text they would spell "description does not", which neither says on its own.
    var split =
        descriptionFinding(
            "src/A.java", 3, "Queries run against the description", "does not escape HTML");
    var linked = descriptionFinding("src/B.java", 7, "Sync of the linked", "issue list is stale");

    assertEquals(
        List.of(), PrSummaryGenerator.descriptionFindings(List.of(), List.of(split), NO_SOURCES));
    var summary =
        generator.generate(
            1,
            10,
            0,
            List.of(),
            summaryWithGaps(List.of("The description promises retries; none exist.")),
            roundWith(List.of(linked), List.of()));
    assertFalse(summary.contains(PrSummaryGenerator.GAPS_INTRO_WITH_ISSUE), summary);
    assertTrue(summary.contains("The PR description does not fully match the change:"), summary);
  }

  @Test
  void aFindingAboutADescriptionFieldIsNotNamed() {
    var finding =
        descriptionFinding(
            "src/A.java", 3, "Unescaped column", "The description column is rendered unescaped.");

    assertEquals(
        List.of(), PrSummaryGenerator.descriptionFindings(List.of(), List.of(finding), NO_SOURCES));
  }

  @Test
  void aLinkedIssueFindingSetsTheIntroThatNamesTheIssue() {
    var criterion =
        descriptionFinding(
            "kotlin/Scheduler.kt", 20, "Past publish times are accepted", "The linked issue asks…");

    var summary =
        generator.generate(
            1,
            10,
            0,
            List.of(),
            summaryWithGaps(List.of()),
            roundWith(List.of(criterion), List.of()));

    assertTrue(summary.contains(PrSummaryGenerator.GAPS_INTRO_WITH_ISSUE), summary);
  }

  @Test
  void aFindingAGapCollapsedOntoIsNamedOnceThoughItAlsoReadsAsADescriptionFinding() {
    var cache =
        descriptionFinding(
            "go/handler.go",
            35,
            "Description claims five-minute result caching; no cache exists",
            "The PR description states results are cached for five minutes.");

    var named = PrSummaryGenerator.descriptionFindings(List.of(cache), List.of(cache), NO_SOURCES);

    assertEquals(List.of(cache), named);
  }

  @Test
  void aGapCreditingANamedFindingStandsOnlyWhileAnOpenFindingStatesIt() {
    // #1150's final approving review still listed this entry; the finding it credits was fixed on
    // an earlier head and no finding of that round stated it.
    var credited = DescriptionGapScreenTest.CREDITED_1150;
    var carried =
        new Finding(
            RiskLevel.LOW,
            Confidence.MEDIUM,
            "src/main/java/dev/thiagogonzaga/thrillhousebot/review/FindingPipeline.java",
            120,
            "Carried PriorOverviewCarryover text is verified, contradicting the description",
            "The description says carried summaries are not checked, but FindingPipeline verifies"
                + " the carried PriorOverviewCarryover text.",
            null,
            null);
    var unrelated =
        new Finding(RiskLevel.LOW, "pom.xml", 3, "Timestamp is fixed", "desc", null, null);

    assertEquals(List.of(), PrSummaryGenerator.backedByFindings(List.of(credited), List.of()));
    assertEquals(
        List.of(), PrSummaryGenerator.backedByFindings(List.of(credited), List.of(unrelated)));
    assertEquals(
        List.of(credited),
        PrSummaryGenerator.backedByFindings(List.of(credited), List.of(carried, unrelated)));
  }

  @Test
  void aGapCreditingTheReviewStandsOnlyWhileAnOpenFindingStatesIt() {
    // #1127: on #1124 "a review pass flags …" named a claim no posted finding made.
    var credited =
        "The description says the DCO check covers every commit; a review pass flags that the"
            + " dco workflow skips merge commits without a sign-off.";
    var plain = "The description says the DCO check is required, but no ruleset requires it.";
    var listed =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            ".github/workflows/dco.yml",
            12,
            "The dco workflow skips merge commits without a sign-off",
            "Merge commits are filtered out before the sign-off check.",
            null,
            null);
    var unrelated =
        new Finding(RiskLevel.LOW, "pom.xml", 3, "Timestamp is fixed", "desc", null, null);

    assertEquals(
        List.of(plain),
        PrSummaryGenerator.backedByFindings(List.of(credited, plain), List.of(unrelated)));
    // A finding listed only under "Things to double-check" still backs it.
    assertEquals(
        List.of(credited, plain),
        PrSummaryGenerator.backedByFindings(List.of(credited, plain), List.of(listed)));
    // Of two credited gaps, only the one a finding states stays; without any, the list is kept.
    var unbacked = "A review pass flags that the pom timestamp is not reproducible.";
    assertEquals(
        List.of(credited),
        PrSummaryGenerator.backedByFindings(List.of(credited, unbacked), List.of(listed)));
    var none = List.of(plain);
    assertSame(none, PrSummaryGenerator.backedByFindings(none, List.of()));
    // #1203: a gap saying no finding shows its criterion credits nothing and stays unbacked.
    var negated =
        List.of(
            DescriptionGapScreenTest.NEGATED_293,
            DescriptionGapScreenTest.NEGATED_297,
            DescriptionGapScreenTest.NEGATED_302);
    assertSame(negated, PrSummaryGenerator.backedByFindings(negated, List.of()));

    var result =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE)).build();
    var rendered =
        new PrSummaryGenerator(false)
            .generate(1, 5, 0, List.of(), summaryWithGaps(List.of(credited)), result);
    assertFalse(rendered.contains(PrSummaryGenerator.GAPS_HEADING), rendered);
  }

  @Test
  void foldsTheChangedFilesTableBehindItsFileCount() {
    var files =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/A.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/B.java", "added"));

    var two = generator.generate(2, 10, 1, files, null, withFindings());
    var one = generator.generate(1, 10, 1, files.subList(0, 1), null, withFindings());

    assertTrue(
        two.contains(
            """
            ### Changed Files
            Includes `src/A.java`, `src/B.java`.

            <details>
            <summary>2 files: show walkthrough</summary>

            | File | Change | Summary |"""),
        two);
    assertTrue(two.contains("|\n\n</details>\n\n### Risk Assessment"), two);
    assertTrue(one.contains("<summary>1 file: show walkthrough</summary>"), one);
  }

  @Test
  void namesOnlyTheFirstThreeRowsAboveTheFoldedTable() {
    var files =
        Stream.of("a", "b", "c", "d`e")
            .map(name -> new PrSummaryGenerator.ChangedFile(name, "modified"))
            .toList();

    var summary = generator.generate(4, 10, 1, files, null, withFindings());

    assertTrue(summary.contains("Includes `a`, `b`, `c`.\n\n<details>"), summary);
  }

  @Test
  void foldsTheChangeTotalsBehindThemselves() {
    var summary = generator.generate(3, 120, 0, List.of(), null, withFindings());

    assertTrue(
        summary.contains(
            """
            ### Changes Overview
            <details>
            <summary>3 files, +120 / 0 lines</summary>

            - **Files changed:** 3
            """),
        summary);
    assertTrue(summary.contains("- **Lines removed:** 0\n\n</details>\n\n"), summary);
  }

  @Test
  void leavesFailingChecksInViewAndAddsNoSectionForAGreenCi() {
    var check = new ReviewResult.CiCheck("build", "check-run", "failing", null);
    var failing =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .offendingCiChecks(List.of(check))
            .build();

    var red = generator.generate(1, 5, 0, List.of(), null, failing);
    var green = generator.generate(1, 5, 0, List.of(), null, withFindings());

    var checks = red.substring(red.indexOf("CI Checks Status"));
    assertFalse(checks.contains("<details>"), red);
    assertTrue(checks.contains("| `build` |"), red);
    assertFalse(green.contains("CI Checks Status"), green);
  }

  @Test
  void foldsTheRiskTableWhenNothingIsCriticalOrHigh() {
    var summary =
        generator.generate(
            1,
            5,
            0,
            List.of(),
            null,
            withFindings(RiskLevel.MEDIUM, RiskLevel.MEDIUM, RiskLevel.LOW));

    assertTrue(
        summary.contains(
            """
            ### Risk Assessment
            <details>
            <summary>0 critical, 0 high, 2 medium, 1 low</summary>

            | Risk | Count |"""),
        summary);
    assertTrue(summary.contains("| 🔵 Low | 1 |\n\n</details>\n\n"), summary);
  }

  @ParameterizedTest
  @EnumSource(
      value = RiskLevel.class,
      names = {"CRITICAL", "HIGH"})
  void keepsTheRiskTableOpenForACriticalOrHighFinding(RiskLevel risk) {
    var summary = generator.generate(1, 5, 0, List.of(), null, withFindings(risk));

    assertTrue(summary.contains("### Risk Assessment\n| Risk | Count |"), summary);
  }

  @Test
  void foldsThePreviousFindingsCountsBehindTheirTotals() {
    var statuses =
        List.of(
            new ReviewResult.PreviousFindingStatus(1, "resolved", "Fixed"),
            new ReviewResult.PreviousFindingStatus(2, "unresolved", "Still broken"),
            new ReviewResult.PreviousFindingStatus(3, "justified", "Intentional"),
            new ReviewResult.PreviousFindingStatus(4, "superseded", "Code left the diff"));

    var all = generator.generate(1, 0, 0, List.of(), null, withStatuses(statuses));
    var two = generator.generate(1, 0, 0, List.of(), null, withStatuses(statuses.subList(0, 2)));

    assertTrue(
        all.contains(
            """
            ### Previous Findings Status
            <details>
            <summary>Earlier rounds: 1 resolved · 1 open · 1 justified · 1 superseded\
            </summary>

            | Status | Count |"""),
        all);
    assertTrue(two.contains("<summary>Earlier rounds: 1 resolved · 1 open</summary>"), two);
  }

  /** #1410: an earlier round recorded the decline, so this one closed nothing. */
  @Test
  void leavesThePreviousFindingsOutWhenOnlyAnOlderDeclineStands() {
    var declined =
        ReviewResponse.Finding.builder().file("src/A.java").line(6).title("Declined").build();
    var standing =
        new ReviewResult.PreviousFindingStatus(
            0, "justified", "settled", new ReviewResult.EarlierRound(declined, null));

    var summary = generator.generate(1, 0, 0, List.of(), null, withStatuses(List.of(standing)));

    assertFalse(summary.contains("Previous Findings Status"), summary);
  }

  @Test
  void leavesEverySectionOpenWhenFoldingIsOff() {
    var open = new PrSummaryGenerator(false, LargePrNudge.DISABLED, false);
    var files = List.of(new PrSummaryGenerator.ChangedFile("src/A.java", "modified"));
    var statuses = List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "Fixed"));

    var summary = open.generate(1, 5, 0, files, null, withStatuses(statuses));

    assertFalse(summary.contains("<details>"), summary);
    assertTrue(summary.contains("### Changes Overview\n- **Files changed:** 1"), summary);
    assertTrue(summary.contains("### Changed Files\n| File | Change | Summary |"), summary);
    assertTrue(summary.contains("### Risk Assessment\n| Risk | Count |"), summary);
    assertTrue(summary.contains("### Previous Findings Status\n| Status | Count |"), summary);
  }

  @Test
  void nestedFindingDetailsRendersPerFindingDetailsInDoubleCheckWhileKeepingKeyFindingsOneLine() {
    var inline =
        new Finding(
            RiskLevel.HIGH,
            Confidence.HIGH,
            "src/A.java",
            1,
            "Real bug",
            "Inline description should not appear in Key Findings",
            null,
            null);
    var lowConfidence =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            "src/B.java",
            22,
            "Possible NPE",
            "Guard `input` before calling `trim()`.\n</details> @bob",
            null,
            null);
    var result =
        ReviewResult.builder(
                List.of(inline, lowConfidence), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .highCount(1)
            .mediumCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();
    var nested =
        new PrSummaryGenerator(
            false, LargePrNudge.DISABLED, new SummaryLayout(true, Set.of(), 0, true));

    var summary = nested.generate(2, 10, 2, List.of(), null, result);

    int keyIdx = summary.indexOf("### Key Findings");
    int doubleCheckIdx = summary.indexOf("### Things to double-check");
    assertTrue(keyIdx >= 0 && doubleCheckIdx > keyIdx);
    String keySection = summary.substring(keyIdx, doubleCheckIdx);
    assertTrue(keySection.contains("- **HIGH:** Real bug (`src/A.java:1`)"), keySection);
    assertFalse(
        keySection.contains("Inline description should not appear in Key Findings"), keySection);

    String doubleCheck = summary.substring(doubleCheckIdx);
    assertTrue(
        doubleCheck.contains(
            "<summary><strong>MEDIUM:</strong> Possible NPE</summary>\n\n`src/B.java:22`\n\n"),
        doubleCheck);
    assertTrue(
        doubleCheck.contains("Guard `input` before calling `trim()`.\n&lt;/details> @&#8203;bob"),
        doubleCheck);
    assertTrue(doubleCheck.contains("_(low confidence — verify before acting)_"), doubleCheck);
    // The nested disclosure changes the markup only: the item still has no thread, so the reader
    // is still told how to clear it.
    assertTrue(doubleCheck.contains("To clear an item that has no review thread"), doubleCheck);
    assertEquals(
        countOccurrences(doubleCheck, "<details>"),
        countOccurrences(doubleCheck, "</details>"),
        doubleCheck);
  }

  /** The list's room is what the summary assembled before it leaves, not a whole comment. */
  @Test
  void theNestedDoubleCheckListIsSizedAgainstTheSummaryAboveIt() {
    var files =
        IntStream.range(0, 400)
            .mapToObj(i -> new PrSummaryGenerator.ChangedFile("src/File" + i + ".java", "modified"))
            .toList();
    var findings =
        IntStream.range(0, 60)
            .mapToObj(
                i ->
                    new Finding(
                        RiskLevel.MEDIUM,
                        Confidence.LOW,
                        "src/B.java",
                        i + 1,
                        "Possible NPE " + i,
                        "why ".repeat(300),
                        null,
                        null))
            .toList();
    var result =
        ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.COMMENT))
            .mediumCount(60)
            .highestRisk(RiskLevel.MEDIUM)
            .build();
    var nested =
        new PrSummaryGenerator(
            false, LargePrNudge.DISABLED, new SummaryLayout(true, Set.of(), 0, true));

    var summary = nested.generate(400, 10, 2, files, null, result);

    var note = " (omitted to fit GitHub's comment size limit)._\n";
    var end = summary.indexOf(note) + note.length();
    var limit = CommentBodyLimit.MAX_LENGTH - NestedFindingDetails.TRAILING_RESERVE;
    assertTrue(summary.indexOf("### Things to double-check") > 1_500, summary);
    assertTrue(end > note.length() && end <= limit, "the list ends at " + end + " of " + limit);
    assertTrue(end > limit - 1_500, "the list uses the room it has, up to " + end);
    assertTrue(summary.length() <= CommentBodyLimit.MAX_LENGTH, "length: " + summary.length());
    assertEquals(
        countOccurrences(summary, "<details>"), countOccurrences(summary, "</details>"), summary);
  }

  @Test
  void injectConstructorWiresNestedFindingDetailsEnabledFromConfig() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    var nudge = mock(ThrillhouseConfig.LargePrNudgeConfig.class);
    var collapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    var ribbon = mock(ThrillhouseConfig.SummaryRibbonConfig.class);
    when(config.review()).thenReturn(review);
    when(review.diagram()).thenReturn(diagram);
    when(review.largePrNudge()).thenReturn(nudge);
    when(review.summaryCollapse()).thenReturn(collapse);
    when(collapse.enabled()).thenReturn(true);
    when(collapse.nestedFindingDetailsEnabled()).thenReturn(true);
    var confidence = mock(ThrillhouseConfig.ReviewConfidenceConfig.class);
    when(review.summaryRibbon()).thenReturn(ribbon);
    var mergeRisk = mock(ThrillhouseConfig.MergeRiskConfig.class);
    when(review.mergeRisk()).thenReturn(mergeRisk);
    when(review.reviewConfidence()).thenReturn(confidence);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(github);
    when(github.botLogins()).thenReturn(List.of("thrillhousebot[bot]"));

    var fromConfig = new PrSummaryGenerator(config);
    var lowConfidence =
        new Finding(
            RiskLevel.MEDIUM,
            Confidence.LOW,
            "src/B.java",
            22,
            "Possible NPE",
            "Details",
            null,
            null);
    var result =
        ReviewResult.builder(List.of(lowConfidence), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .mediumCount(1)
            .highestRisk(RiskLevel.MEDIUM)
            .firstReview(true)
            .build();

    var summary = fromConfig.generate(1, 5, 0, List.of(), null, result);

    assertTrue(
        summary.contains(
            "<summary><strong>MEDIUM:</strong> Possible NPE</summary>\n\n`src/B.java:22`\n\n"),
        summary);
    assertTrue(summary.contains("Details"), summary);
  }

  @Test
  void deepLinksFooterUnchangedWhenDisabledEvenWithInputs() {
    var disabled =
        new PrSummaryGenerator(
            false, LargePrNudge.DISABLED, true, new SummaryRibbon(true, false), false);
    var inputs =
        new PrSummaryGenerator.SummaryInputs("https://bot.example/session/abc", "1234567890abcdef");

    var summary =
        disabled.generate(
            new PrSummaryGenerator.SummaryRequest(1, 5, 0, List.of(), null, withFindings()),
            inputs);

    assertTrue(
        summary.endsWith(
            "---\n<sub><b>ThrillhouseBot</b> · Reply with `/review` to re-run</sub>\n"),
        summary);
    assertFalse(summary.contains("View session"), summary);
    assertFalse(summary.contains("Last reviewed commit"), summary);
  }

  @Test
  void deepLinksFooterIncludesSessionAndShortCommitWhenEnabled() {
    var enabled =
        new PrSummaryGenerator(
            false, LargePrNudge.DISABLED, true, new SummaryRibbon(true, false), true);
    var inputs =
        new PrSummaryGenerator.SummaryInputs(
            "  https://bot.example/session/abc  ", "1234567890abcdef");

    var summary =
        enabled.generate(
            new PrSummaryGenerator.SummaryRequest(1, 5, 0, List.of(), null, withFindings()),
            inputs);

    assertTrue(
        summary.endsWith(
            """
            ---
            <sub><b>ThrillhouseBot</b> · Reply with `/review` to re-run \
            · [View session](https://bot.example/session/abc) \
            · Last reviewed commit: `1234567`</sub>
            """),
        summary);
  }

  @Test
  void deepLinksFooterHandlesMissingOrShortInputsGracefully() {
    var enabled =
        new PrSummaryGenerator(
            false, LargePrNudge.DISABLED, true, new SummaryRibbon(true, false), true);
    var request = new PrSummaryGenerator.SummaryRequest(1, 5, 0, List.of(), null, withFindings());

    var onlyCommit =
        enabled.generate(request, new PrSummaryGenerator.SummaryInputs("  ", "abcdef1234"));
    assertFalse(onlyCommit.contains("View session"), onlyCommit);
    assertTrue(onlyCommit.contains("Last reviewed commit: `abcdef1`"), onlyCommit);

    var onlySession =
        enabled.generate(
            request, new PrSummaryGenerator.SummaryInputs("https://bot.example/session/xyz", "  "));
    assertTrue(
        onlySession.contains("[View session](https://bot.example/session/xyz)"), onlySession);
    assertFalse(onlySession.contains("Last reviewed commit"), onlySession);

    var shortSha =
        enabled.generate(request, new PrSummaryGenerator.SummaryInputs((String) null, "abc12"));
    assertTrue(shortSha.contains("Last reviewed commit: `abc12`"), shortSha);
    assertFalse(shortSha.contains("View session"), shortSha);

    var nullInputs = enabled.generate(request, null);
    assertTrue(
        nullInputs.endsWith(
            "---\n<sub><b>ThrillhouseBot</b> · Reply with `/review` to re-run</sub>\n"),
        nullInputs);

    var nullFilesRequest =
        new PrSummaryGenerator.SummaryRequest(0, 0, 0, null, null, withFindings());
    assertTrue(
        enabled
            .generate(
                nullFilesRequest,
                new PrSummaryGenerator.SummaryInputs(
                    "https://bot.example/session/xyz", "1234567890"))
            .contains("[View session](https://bot.example/session/xyz)"),
        "SummaryRequest should normalize null changedFiles");
  }

  @Test
  void configConstructorReadsSummaryDeepLinksFlag() {
    var config = mockConfigWithDeepLinks(true);
    var enabled = new PrSummaryGenerator(config);
    assertTrue(enabled.deepLinksEnabled());

    var falseConfig = mockConfigWithDeepLinks(false);
    var disabledByFlag = new PrSummaryGenerator(falseConfig);
    assertFalse(disabledByFlag.deepLinksEnabled());

    var nullDeepLinksConfig = mockConfigWithDeepLinks(null);
    var disabled = new PrSummaryGenerator(nullDeepLinksConfig);
    assertFalse(disabled.deepLinksEnabled());
  }

  private static ThrillhouseConfig mockConfigWithDeepLinks(Boolean deepLinksEnabled) {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    var nudge = mock(ThrillhouseConfig.LargePrNudgeConfig.class);
    var collapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    var ribbon = mock(ThrillhouseConfig.SummaryRibbonConfig.class);
    var confidence = mock(ThrillhouseConfig.ReviewConfidenceConfig.class);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.review()).thenReturn(review);
    when(config.github()).thenReturn(github);
    when(github.botLogins()).thenReturn(List.of("thrillhousebot[bot]"));
    when(review.diagram()).thenReturn(diagram);
    when(review.largePrNudge()).thenReturn(nudge);
    when(review.summaryCollapse()).thenReturn(collapse);
    when(review.summaryRibbon()).thenReturn(ribbon);
    when(review.reviewConfidence()).thenReturn(confidence);
    var mergeRisk = mock(ThrillhouseConfig.MergeRiskConfig.class);
    when(review.mergeRisk()).thenReturn(mergeRisk);
    when(mergeRisk.enabled()).thenReturn(true);
    when(mergeRisk.minFiles()).thenReturn(2);
    if (deepLinksEnabled != null) {
      var deepLinks = mock(ThrillhouseConfig.SummaryDeepLinksConfig.class);
      when(deepLinks.enabled()).thenReturn(deepLinksEnabled);
      when(review.summaryDeepLinks()).thenReturn(deepLinks);
    }
    return config;
  }

  private static ReviewResult withFindings(RiskLevel... risks) {
    var findings =
        Arrays.stream(risks)
            .map(risk -> new Finding(risk, "src/A.java", 1, "Bug " + risk, "desc", null, null))
            .toList();
    var counts = Arrays.stream(risks).toList();
    return ReviewResult.builder(findings, ReviewResult.Verdict.of(ReviewState.COMMENT))
        .criticalCount(Collections.frequency(counts, RiskLevel.CRITICAL))
        .highCount(Collections.frequency(counts, RiskLevel.HIGH))
        .mediumCount(Collections.frequency(counts, RiskLevel.MEDIUM))
        .lowCount(Collections.frequency(counts, RiskLevel.LOW))
        .build();
  }

  private static ReviewResult withStatuses(List<ReviewResult.PreviousFindingStatus> statuses) {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
        .previousStatuses(statuses)
        .build();
  }

  @Test
  void aPurposeThatStartsWithTildesDoesNotHideTheSummarysSections() {
    var gap = "The description says retries are capped, but the loop has no limit.";
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("~~~ adds retries")
            .descriptionGaps(List.of(gap))
            .build();
    var held =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .offendingCiChecks(
                List.of(new ReviewResult.CiCheck("build", "check-run", "pending", null)))
            .build();
    var summary = new PrSummaryGenerator(true).generate(1, 5, 0, List.of(), aiSummary, held);

    assertEquals(List.of(gap), DescriptionGapCarryover.listedGaps(summary), summary);
    var released =
        CiSummarySections.refresh(
            summary,
            ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
                .firstReview(true)
                .build(),
            ReviewConfidenceTest.UNCAPPED);
    assertFalse(released.contains("cannot be approved"), released);
    assertFalse(released.contains("CI hold"), released);
  }

  @Test
  void cleanPassRendersCollapsedWhatWasCheckedFromDeterministicFacts() {
    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();
    var checked =
        new PrSummaryGenerator.CheckedScope(
            3,
            1,
            2,
            List.of("functional-correctness", "security", "regressions"),
            true,
            true,
            2,
            true,
            true,
            "strict",
            true,
            true,
            1,
            true,
            4,
            1,
            ".github/thrillhousebot.md",
            true);
    var sources = NO_SOURCES.withChecked(checked);

    var summary =
        generator.generate(
            6, 40, 10, List.of(), new CiFailureOverview.Overview(null, ""), clean, sources);

    assertTrue(summary.contains("<details>\n<summary>What was checked</summary>"), summary);
    assertTrue(
        summary.contains("- **Files reviewed:** 3 files (1 pure rename, 2 ignored files)"),
        summary);
    assertTrue(
        summary.contains(
            "- **Review dimensions:** 3 of 10 routed (`functional-correctness`, `security`,"
                + " `regressions`)"),
        summary);
    assertTrue(
        summary.contains(
            "- **Checks:** second-pass finding verifier (2 candidates screened), secret scan, IaC"
                + " scan, CI status gate (strict)"),
        summary);
    assertTrue(
        summary.contains(
            "- **Context sources:** 1 linked issue, patch coverage, static-analysis annotations,"
                + " CI failure context, repository learnings (4 recalled), path-scoped rules (1"
                + " scope), repository instructions (`.github/thrillhousebot.md`), config-key"
                + " documentation cross-check"),
        summary);
    assertTrue(summary.contains("\n</details>\n"), summary);
  }

  // The instructions file is a path the bot did not write: it is posted as a name, so a pipe in
  // it cannot end a table cell and a character a reader cannot see does not go into the comment.
  @Test
  void whatWasCheckedWritesTheInstructionsPathAsAName() {
    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();
    var source = "docs/re\u200Bview|rules.md";
    var checked =
        new PrSummaryGenerator.CheckedScope(
            1,
            0,
            0,
            List.of("security"),
            true,
            false,
            0,
            false,
            false,
            "",
            false,
            false,
            0,
            false,
            0,
            0,
            source,
            false);

    var summary =
        generator.generate(
            1,
            5,
            0,
            List.of(),
            new CiFailureOverview.Overview(null, ""),
            clean,
            NO_SOURCES.withChecked(checked));

    assertTrue(
        summary.contains("repository instructions (" + MarkdownSafe.codeSpan(source) + ")"),
        summary);
    assertTrue(summary.contains("routed (" + MarkdownSafe.codeSpan("security") + ")"), summary);
    assertFalse(summary.contains("\u200B"), summary);
  }

  @Test
  void cleanPassRendersFullSuiteSingularCountsAndOpenHeadingWhenFoldingIsOff() {
    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();
    var checked =
        new PrSummaryGenerator.CheckedScope(
            1,
            2,
            1,
            List.of("functional-correctness", "security"),
            false,
            true,
            1,
            false,
            false,
            "",
            false,
            false,
            2,
            false,
            0,
            2,
            "",
            false);
    var open = new PrSummaryGenerator(false, LargePrNudge.DISABLED, false);

    var summary =
        open.generate(
            4,
            10,
            0,
            List.of(),
            new CiFailureOverview.Overview(null, ""),
            clean,
            NO_SOURCES.withChecked(checked));

    assertFalse(summary.contains("<details>"), summary);
    assertTrue(summary.contains("### What was checked\n"), summary);
    assertTrue(
        summary.contains("- **Files reviewed:** 1 file (2 pure renames, 1 ignored file)"), summary);
    assertTrue(
        summary.contains("- **Review dimensions:** standard full suite (2 dimensions)"), summary);
    assertTrue(
        summary.contains("- **Checks:** second-pass finding verifier (1 candidate screened)"),
        summary);
    assertTrue(
        summary.contains("- **Context sources:** 2 linked issues, path-scoped rules (2 scopes)"),
        summary);
  }

  @Test
  void cleanPassWithoutExplicitScopeDerivesChangedFilesAndOmitsWhenEmpty() {
    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();
    var files =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/A.java", "modified", false),
            new PrSummaryGenerator.ChangedFile("src/Moved.java", "renamed", true));

    var withFiles = generator.generate(2, 5, 0, files, null, clean);
    var withoutFiles = generator.generate(0, 0, 0, List.of(), null, clean);

    assertTrue(withFiles.contains("<summary>What was checked</summary>"), withFiles);
    assertTrue(withFiles.contains("- **Files reviewed:** 1 file (1 pure rename)"), withFiles);
    assertFalse(withFiles.contains("- **Checks:**"), withFiles);
    assertFalse(withoutFiles.contains("What was checked"), withoutFiles);
  }

  @Test
  void whatWasCheckedIsOmittedOnTruncatedDegradedFailOpenHeldAndFailingCiRuns() {
    var checked =
        new PrSummaryGenerator.CheckedScope(
            2,
            0,
            0,
            List.of("security"),
            true,
            true,
            1,
            true,
            false,
            "strict",
            false,
            false,
            0,
            false,
            0,
            0,
            "",
            false);
    var sources = NO_SOURCES.withChecked(checked);

    var truncated =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .omittedFiles(1)
            .build();
    var fileGapOnly =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .firstReview(true)
            .truncation(
                ReviewResult.TruncationDetail.builder().omittedFileNames(List.of("a.java")).build())
            .build();
    var degradedSummary =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .truncation(
                ReviewResult.TruncationDetail.builder()
                    .summaryDegradation(SummaryDegradation.SKIPPED_AT_CEILING)
                    .build())
            .build();
    var failOpenVerifier =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .truncation(
                ReviewResult.TruncationDetail.builder()
                    .verification(new VerificationCoverage(1, 0))
                    .build())
            .build();
    var failingCiUnderWarn =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .offendingCiChecks(
                List.of(new ReviewResult.CiCheck("test", "check_run", "failing", "failure")))
            .build();
    var unreadablePrior =
        ReviewResult.builder(
                List.of(),
                new ReviewResult.Verdict(
                    ReviewState.COMMENT, true, ReviewResult.CheckRunSettings.DEFAULT))
            .build();

    for (var result :
        List.of(
            truncated,
            fileGapOnly,
            degradedSummary,
            failOpenVerifier,
            failingCiUnderWarn,
            unreadablePrior,
            withFindings(RiskLevel.LOW))) {
      var summary =
          generator.generate(
              2, 10, 0, List.of(), new CiFailureOverview.Overview(null, ""), result, sources);
      assertFalse(summary.contains("What was checked"), summary);
    }
  }

  // A changed file's path is the pull request's: its row, the line above the folded table, and the
  // locator of a finding on it post it as a name.
  @Test
  void aChangedFilesPathIsPostedAsANameInEveryPlaceTheSummaryShowsIt() {
    for (var name : PostedNames.HOSTILE_OR_INVISIBLE) {
      var high = new Finding(RiskLevel.HIGH, name, 4, "Null user logged", "d", null, null);
      var unsure =
          new Finding(
              RiskLevel.MEDIUM, Confidence.LOW, name, 9, "Cache may be stale", "d", null, null);
      var result =
          ReviewResult.builder(List.of(high, unsure), ReviewResult.Verdict.of(ReviewState.COMMENT))
              .highCount(1)
              .mediumCount(1)
              .highestRisk(RiskLevel.HIGH)
              .firstReview(true)
              .build();

      var summary =
          generator.generate(
              1,
              10,
              1,
              List.of(new PrSummaryGenerator.ChangedFile(name, "modified")),
              null,
              result);

      var named =
          summary
              .lines()
              .filter(
                  line ->
                      line.startsWith("Includes ")
                          || line.contains("| Modified |")
                          || line.contains("Null user logged")
                          || line.contains("Cache may be stale"))
              .toList();
      assertEquals(4, named.size(), summary);
      named.forEach(PostedNames::assertInert);
    }
  }

  // A finding with no file has only the colon and its line, as v0.9.3 posted it and as the review
  // body's list writes it, never the word null.
  @Test
  void aFindingWithNoFileIsLocatedByItsLineAlone() {
    var high = new Finding(RiskLevel.HIGH, null, 4, "Null user logged", "d", null, null);
    var unsure =
        new Finding(
            RiskLevel.MEDIUM, Confidence.LOW, null, 9, "Cache may be stale", "d", null, null);
    var result =
        ReviewResult.builder(List.of(high, unsure), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .highCount(1)
            .mediumCount(1)
            .highestRisk(RiskLevel.HIGH)
            .firstReview(true)
            .build();

    var summary = generator.generate(1, 10, 1, List.of(), null, result);

    assertTrue(summary.contains("Null user logged (`:4`)"), summary);
    assertTrue(summary.contains("Cache may be stale (`:9`)"), summary);
    assertFalse(summary.contains("null:"), summary);
  }

  @Test
  void openSectionsRendersDetailsOpenForConfiguredSections() {
    var openAll =
        new SummaryLayout(
            true,
            Set.of(
                SummaryLayout.Section.CHANGES_OVERVIEW,
                SummaryLayout.Section.CHANGED_FILES,
                SummaryLayout.Section.RISK_ASSESSMENT,
                SummaryLayout.Section.PREVIOUS_FINDINGS,
                SummaryLayout.Section.DOUBLE_CHECK,
                SummaryLayout.Section.WHAT_CHECKED),
            0);
    var gen = new PrSummaryGenerator(false, LargePrNudge.DISABLED, openAll);
    var files = List.of(new PrSummaryGenerator.ChangedFile("src/A.java", "modified"));
    var doubleCheck =
        new Finding(
            RiskLevel.LOW, Confidence.LOW, "src/A.java", 5, "Double check me", "desc", null, null);
    var withPreviousAndDoubleCheck =
        ReviewResult.builder(List.of(doubleCheck), ReviewResult.Verdict.of(ReviewState.COMMENT))
            .lowCount(1)
            .highestRisk(RiskLevel.LOW)
            .previousStatuses(
                List.of(new ReviewResult.PreviousFindingStatus(1, "resolved", "Fixed")))
            .build();

    var summary = gen.generate(1, 5, 2, files, null, withPreviousAndDoubleCheck);

    assertTrue(
        summary.contains(
            "### Changes Overview\n<details open>\n<summary>1 file, +5 / -2 lines</summary>"),
        summary);
    assertTrue(
        summary.contains("<details open>\n<summary>1 file: show walkthrough</summary>"), summary);
    assertTrue(
        summary.contains(
            "### Risk Assessment\n<details open>\n<summary>0 critical, 0 high, 0 medium, 1 low</summary>"),
        summary);
    assertTrue(
        summary.contains(
            "### Previous Findings Status\n<details open>\n<summary>Earlier rounds: 1 resolved · 0 open</summary>"),
        summary);
    assertTrue(
        summary.contains(
            "### Things to double-check\n<details open>\n<summary>1 lower-confidence finding</summary>"),
        summary);

    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();
    var cleanSummary = gen.generate(1, 5, 2, files, null, clean);
    assertTrue(
        cleanSummary.contains("<details open>\n<summary>What was checked</summary>"), cleanSummary);
  }

  @Test
  void walkthroughMaxFilesOmitsTableOnlyWhenExceeded() {
    var files =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/A.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/B.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/C.java", "modified"));
    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var atLimit =
        new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryLayout(true, Set.of(), 3));
    var atLimitSummary = atLimit.generate(3, 10, 0, files, null, clean);
    assertTrue(atLimitSummary.contains("| File | Change | Summary |"), atLimitSummary);

    var overLimit =
        new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryLayout(true, Set.of(), 2));
    var overLimitSummary = overLimit.generate(3, 10, 0, files, null, clean);
    assertFalse(overLimitSummary.contains("| File | Change | Summary |"), overLimitSummary);
    assertTrue(
        overLimitSummary.contains(
            "### Changed Files\nChanged Files table omitted (3 files exceeds limit of 2).\n"),
        overLimitSummary);
  }

  @Test
  void walkthroughMaxFilesComparesAndPrintsThePrChangedFileCount() {
    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();
    var capTwo =
        new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryLayout(true, Set.of(), 2));
    var threeReviewed =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/A.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/B.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/C.java", "modified"));

    var threeOfThreeHundred = capTwo.generate(300, 10, 0, threeReviewed, null, clean);
    assertFalse(threeOfThreeHundred.contains("| File | Change | Summary |"), threeOfThreeHundred);
    assertTrue(
        threeOfThreeHundred.contains(
            "### Changed Files\nChanged Files table omitted (300 files exceeds limit of 2).\n"),
        threeOfThreeHundred);

    var oneReviewed = List.of(new PrSummaryGenerator.ChangedFile("src/A.java", "modified"));
    var oneOfThreeHundred = capTwo.generate(300, 10, 0, oneReviewed, null, clean);
    assertFalse(oneOfThreeHundred.contains("| File | Change | Summary |"), oneOfThreeHundred);
    assertTrue(
        oneOfThreeHundred.contains(
            "### Changed Files\nChanged Files table omitted (300 files exceeds limit of 2).\n"),
        oneOfThreeHundred);

    var capFive =
        new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryLayout(true, Set.of(), 5));
    var underCap = capFive.generate(3, 10, 0, threeReviewed, null, clean);
    assertTrue(underCap.contains("| File | Change | Summary |"), underCap);
    assertFalse(underCap.contains("Changed Files table omitted"), underCap);
  }

  @Test
  void defaultSummaryLayoutMatchesLegacyBooleanConstructor() {
    var legacy = new PrSummaryGenerator(false, LargePrNudge.DISABLED, true);
    var withDefaultLayout =
        new PrSummaryGenerator(false, LargePrNudge.DISABLED, SummaryLayout.DEFAULT);
    var withRibbon =
        new PrSummaryGenerator(false, LargePrNudge.DISABLED, new SummaryRibbon(true, false));
    var withBrand =
        new PrSummaryGenerator(
            false, LargePrNudge.DISABLED, new SummaryRibbon(true, false), BrandChrome.PLAIN);
    var files = List.of(new PrSummaryGenerator.ChangedFile("src/A.java", "modified"));
    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var expected = legacy.generate(1, 5, 2, files, null, clean);
    assertEquals(expected, withDefaultLayout.generate(1, 5, 2, files, null, clean));
    assertEquals(expected, withRibbon.generate(1, 5, 2, files, null, clean));
    assertEquals(expected, withBrand.generate(1, 5, 2, files, null, clean));
  }

  @Test
  void injectConstructorWiresOpenSectionsAndWalkthroughMaxFiles() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var diagram = mock(ThrillhouseConfig.DiagramConfig.class);
    var nudge = mock(ThrillhouseConfig.LargePrNudgeConfig.class);
    var collapse = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    var ribbon = mock(ThrillhouseConfig.SummaryRibbonConfig.class);
    var confidence = mock(ThrillhouseConfig.ReviewConfidenceConfig.class);
    when(config.review()).thenReturn(review);
    when(review.diagram()).thenReturn(diagram);
    when(review.largePrNudge()).thenReturn(nudge);
    when(review.summaryCollapse()).thenReturn(collapse);
    when(collapse.enabled()).thenReturn(true);
    when(collapse.openSections()).thenReturn(Optional.of(List.of("risk-assessment")));
    when(collapse.walkthroughMaxFiles()).thenReturn(1);
    when(review.summaryRibbon()).thenReturn(ribbon);
    when(review.reviewConfidence()).thenReturn(confidence);
    when(review.blockingStrictness()).thenReturn("balanced");
    var mergeRisk = mock(ThrillhouseConfig.MergeRiskConfig.class);
    when(review.mergeRisk()).thenReturn(mergeRisk);
    when(mergeRisk.enabled()).thenReturn(true);
    when(mergeRisk.minFiles()).thenReturn(2);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(github);
    when(github.botLogins()).thenReturn(List.of("thrillhousebot[bot]"));

    var fromConfig = new PrSummaryGenerator(config);
    var files =
        List.of(
            new PrSummaryGenerator.ChangedFile("src/A.java", "modified"),
            new PrSummaryGenerator.ChangedFile("src/B.java", "modified"));
    var clean =
        ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.APPROVE))
            .firstReview(true)
            .build();

    var summary = fromConfig.generate(2, 5, 0, files, null, clean);
    assertTrue(summary.contains("### Risk Assessment\n<details open>"), summary);
    assertTrue(
        summary.contains("Changed Files table omitted (2 files exceeds limit of 1)."), summary);
  }

  /** What the summary call wrote on ThrillhouseBot-test#307 in round 20 (#1629). */
  private static final String PURPOSE_307 =
      "It implements the billed duration, the payable fee with grace period and rate handling, any"
          + " refund due to the driver, and a formatted receipt line — the features the PR"
          + " description states.";

  /** What that paragraph says once the claim is cut at clause level. */
  private static final String FACTS_307 =
      "It implements the billed duration, the payable fee with grace period and rate handling, any"
          + " refund due to the driver, and a formatted receipt line.";

  /** The gap that refutes the claim, as the round's summary listed it. */
  private static final String GAP_307 =
      "Description states the daily cap is a ceiling; the code applies it as a floor";

  private static final List<PrSummaryGenerator.ChangedFile> FILES_307 =
      List.of(
          new PrSummaryGenerator.ChangedFile("src/main/Fee.java", "modified"),
          new PrSummaryGenerator.ChangedFile("src/test/FeeTest.java", "added"));

  private static ReviewResult firstReview() {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
        .firstReview(true)
        .build();
  }

  /**
   * #307: the paragraph claimed the change delivers what the description states, right above the
   * section saying it does not. The claim is cut, the facts before the dash stay, and the section
   * still lists every gap and finding it listed.
   */
  @Test
  void aPurposeClaimingTheDescriptionIsMetIsCutWhileTheSectionListsTheMismatch() {
    var wrongSign =
        descriptionFinding(
            "src/main/Fee.java",
            42,
            "Refund is computed with the wrong sign",
            "The refund is added instead of subtracted, contrary to the PR's stated behavior.");
    var aiSummary =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .high(1)
            .overallAssessment("ok")
            .prPurpose(PURPOSE_307)
            .descriptionGaps(List.of(GAP_307))
            .build();

    var summary =
        generator.generate(
            2, 40, 10, FILES_307, aiSummary, roundWith(List.of(wrongSign), List.of()));

    assertTrue(summary.contains("### What this PR does\n" + FACTS_307 + "\n\n"), summary);
    assertFalse(summary.contains("the features the PR description states"), summary);
    // The section, its gaps and the finding it names are the same as before the cut.
    assertTrue(summary.contains(PrSummaryGenerator.GAPS_HEADING), summary);
    assertTrue(summary.contains("- " + GAP_307 + "\n"), summary);
    assertTrue(summary.contains("Refund is computed with the wrong sign"), summary);
    // The ribbon reads the same screened paragraph: with one sentence left it quotes none, and the
    // claim is nowhere in the comment.
  }

  /** With no gap, no unmet criterion and no description finding, the paragraph is untouched. */
  @Test
  void theSamePurposeIsRenderedUnchangedWhenTheSectionListsNothing() {
    var aiSummary =
        ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose(PURPOSE_307).build();

    var summary = generator.generate(2, 40, 10, FILES_307, aiSummary, firstReview());

    assertTrue(summary.contains("### What this PR does\n" + PURPOSE_307 + "\n\n"), summary);
    assertFalse(summary.contains(PrSummaryGenerator.GAPS_HEADING), summary);
  }

  @Test
  void aPortuguesePurposeClaimIsScreenedByTheConfiguredSummaryLanguage() {
    var purpose = "Implementa a taxa cobrada — os recursos que a descrição do PR afirma.";
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose(purpose)
            .descriptionGaps(List.of(GAP_307))
            .build();
    var request =
        new PrSummaryGenerator.SummaryRequest(2, 40, 10, FILES_307, aiSummary, firstReview());
    var inputs =
        new PrSummaryGenerator.SummaryInputs(NO_SOURCES, null, null, "", ReviewLanguage.PT_BR);

    var summary = generator.generate(request, inputs);

    assertTrue(summary.contains("### What this PR does\nImplementa a taxa cobrada.\n\n"), summary);
    assertTrue(summary.contains(PrSummaryGenerator.GAPS_HEADING), summary);
  }

  /** Naming the issue as the source of the work is not claiming the change meets it. */
  @Test
  void aPurposeNamingTheIssueAsItsSourceIsKeptWhileTheSectionListsAGap() {
    var purpose =
        "Adds the tool library waitlist from issue ThrillhouseBot-test#289 across the lending and"
            + " return flows.";
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose(purpose)
            .descriptionGaps(List.of(GAP_307))
            .build();

    var summary = generator.generate(2, 40, 10, FILES_307, aiSummary, firstReview());

    assertTrue(summary.contains("### What this PR does\n" + purpose + "\n\n"), summary);
    assertTrue(summary.contains(PrSummaryGenerator.GAPS_HEADING), summary);
  }

  /**
   * rc8 (session 7451): one low-confidence finding about one case, and a gap, never cut the
   * sentence saying what the change does. Only a conformity claim is read, so it stays.
   */
  @Test
  void aFindingAboutOneCaseNeverCutsTheSentenceSayingWhatTheChangeDoes() {
    var purpose = "It implements the billed duration and the payable fee with a grace period.";
    var unsure =
        new Finding(
            RiskLevel.LOW,
            Confidence.LOW,
            "src/main/Fee.java",
            7,
            "Maybe off by one",
            "d",
            null,
            null);
    var aiSummary =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .low(1)
            .overallAssessment("ok")
            .prPurpose(purpose)
            .descriptionGaps(List.of(GAP_307))
            .build();

    var summary =
        generator.generate(2, 40, 10, FILES_307, aiSummary, roundWith(List.of(unsure), List.of()));

    assertTrue(summary.contains("### What this PR does\n" + purpose + "\n\n"), summary);
    assertTrue(summary.contains(PrSummaryGenerator.GAPS_HEADING), summary);
  }

  /** An unmet linked-issue line refutes the claim as a description gap does. */
  @Test
  void aPurposeClaimingTheIssueIsMetIsCutWhileTheSectionListsAnUnmetCriterion() {
    var purpose = "It adds the waitlist and the lending flow, as issue #289 asks.";
    var criterion = "Linked issue #289: the waitlist must be capped — no changed file caps it";
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose(purpose)
            .descriptionGaps(List.of(criterion))
            .build();

    var summary = generator.generate(2, 40, 10, FILES_307, aiSummary, firstReview());

    assertTrue(
        summary.contains("### What this PR does\nIt adds the waitlist and the lending flow.\n\n"),
        summary);
    assertTrue(summary.contains("- " + criterion + "\n"), summary);
  }

  /** A record-backed criterion line refutes the claim as a gap does (#1629). */
  @Test
  void aPurposeClaimingTheIssueIsMetIsCutWhileARecordListsItUnmet() {
    var purpose = "It adds the waitlist and the lending flow, as issue #281 asks.";
    var criterion = "Rejects manifest batches larger than 500 vehicles with HTTP 413";
    var issue =
        """
        Issues this pull request is linked to: #281

        ### Issue #281: Ferry terminal lane allocator
        Linked by: a closing keyword in the PR body
        Acceptance criteria (from the issue):
        - [ ] Rejects manifest batches larger than 500 vehicles with HTTP 413
        """;
    var verdicts =
        List.of(new ReviewResponse.CriterionVerdict(criterion, "unmet", "no size check"));
    var sources =
        PrSummaryGenerator.DescriptionSources.builder()
            .linkedIssues(issue)
            .criterionVerdicts(verdicts)
            .records(
                LinkedIssueRecords.standing(
                    LinkedIssueRecords.ofRound(verdicts, issue, "h"), List.of(), issue, "h"))
            .build();
    var aiSummary =
        ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose(purpose).build();

    var summary =
        generator.generate(
            2,
            40,
            10,
            FILES_307,
            new CiFailureOverview.Overview(aiSummary, ""),
            firstReview(),
            sources);

    assertTrue(
        summary.contains("### What this PR does\nIt adds the waitlist and the lending flow.\n\n"),
        summary);
    assertTrue(summary.contains("Linked issue #281: " + criterion), summary);
  }

  @Test
  void aPointedCriterionLineActivatesPurposeConformityScreen() {
    var purpose = "It rejects manifest batches larger than 500 vehicles, as issue #281 asks.";
    var criterion = "Rejects manifest batches larger than 500 vehicles with HTTP 413";
    var issue =
        """
        Issues this pull request is linked to: #281

        ### Issue #281: Ferry terminal lane allocator
        Linked by: a closing keyword in the PR body
        Acceptance criteria (from the issue):
        - [ ] Rejects manifest batches larger than 500 vehicles with HTTP 413
        """;
    var finding =
        descriptionFinding(
            "src/main/Ferry.java",
            20,
            "Issue #281 accepts large manifest batches",
            "The linked issue requires rejecting manifest batches larger than 500 vehicles.");
    var sources = PrSummaryGenerator.DescriptionSources.builder().linkedIssues(issue).build();
    var aiSummary =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .high(1)
            .overallAssessment("ok")
            .prPurpose(purpose)
            .build();

    var summary =
        generator.generate(
            2,
            40,
            10,
            FILES_307,
            new CiFailureOverview.Overview(aiSummary, ""),
            roundWith(List.of(finding), List.of()),
            sources);

    assertTrue(
        summary.contains(
            "### What this PR does\nIt rejects manifest batches larger than 500 vehicles.\n\n"),
        summary);
    assertTrue(
        summary.contains("Linked issue #281: " + criterion + LinkedIssueCriteria.FINDING_SEPARATOR),
        summary);
  }

  @Test
  void aPurposeClaimIsCutByAnUnmetCriterionRecordedOnTheSameHeadInAnEarlierRound() {
    var purpose = "It adds the waitlist and the lending flow, as issue #281 asks.";
    var criterion = "Rejects manifest batches larger than 500 vehicles with HTTP 413";
    var issue =
        """
        Issues this pull request is linked to: #281

        ### Issue #281: Ferry terminal lane allocator
        Linked by: a closing keyword in the PR body
        Acceptance criteria (from the issue):
        - [ ] Rejects manifest batches larger than 500 vehicles with HTTP 413
        """;
    var prior =
        ReviewResponse.builder()
            .linkedIssueCriteria(
                LinkedIssueRecords.ofRound(
                    List.of(
                        new ReviewResponse.CriterionVerdict(criterion, "unmet", "no size check")),
                    issue,
                    "h"))
            .build();
    var records = LinkedIssueRecords.standing(List.of(), List.of(prior), issue, "h");
    var sources =
        PrSummaryGenerator.DescriptionSources.builder()
            .linkedIssues(issue)
            .records(records)
            .build();
    var aiSummary =
        ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose(purpose).build();

    var summary =
        generator.generate(
            2,
            40,
            10,
            FILES_307,
            new CiFailureOverview.Overview(aiSummary, ""),
            firstReview(),
            sources);

    assertTrue(
        summary.contains("### What this PR does\nIt adds the waitlist and the lending flow.\n\n"),
        summary);
    assertTrue(
        summary.contains("Linked issue #281: " + criterion + " — unmet: no size check"), summary);
  }

  /** A first sentence that goes is replaced by a lead computed from the changed files (#1626). */
  @Test
  void aFirstSentenceThatGoesGetsALeadComputedFromTheChangedFiles() {
    var purpose =
        "It implements what the PR description states. The change set also includes tests.";
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose(purpose)
            .descriptionGaps(List.of(GAP_307))
            .build();

    var summary = generator.generate(2, 40, 10, FILES_307, aiSummary, firstReview());

    var lead = "This pull request changes files under src/main/ and src/test/.";
    assertTrue(
        summary.contains(
            "### What this PR does\n" + lead + " The change set also includes tests.\n\n"),
        summary);
    assertTrue(summary.contains("> " + lead + "\n"), summary);
  }

  @Test
  void aPurposeLeadUsesEveryChangedPathWhenSomeRowsAreOmitted() {
    var purpose =
        "It implements what the PR description states. The change set also includes tests.";
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose(purpose)
            .descriptionGaps(List.of(GAP_307))
            .build();
    var request =
        new PrSummaryGenerator.SummaryRequest(
            2,
            40,
            10,
            List.of(new PrSummaryGenerator.ChangedFile("src/main/Fee.java", "modified")),
            aiSummary,
            firstReview());
    var inputs =
        new PrSummaryGenerator.SummaryInputs(
            NO_SOURCES,
            null,
            null,
            "",
            ReviewLanguage.ENGLISH,
            List.of("src/main/Fee.java", "src/test/FeeTest.java"));

    var summary = generator.generate(request, inputs);

    var lead = "This pull request changes files under src/main/ and src/test/.";
    assertTrue(
        summary.contains(
            "### What this PR does\n" + lead + " The change set also includes tests.\n\n"),
        summary);
  }

  @Test
  void summaryInputsTreatNullPurposePathsAsEmpty() {
    var inputs =
        new PrSummaryGenerator.SummaryInputs(
            NO_SOURCES, null, null, "", ReviewLanguage.ENGLISH, null);

    assertEquals(List.of(), inputs.purposePaths());
  }

  /** Nothing to screen when the caller has no changed files to compute a lead from. */
  @Test
  void aCutLeadWithNoChangedFilesIsTheGenericOne() {
    var purpose =
        "It implements what the PR description states. The change set also includes tests.";
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose(purpose)
            .descriptionGaps(List.of(GAP_307))
            .build();

    var summary = generator.generate(0, 0, 0, null, aiSummary, firstReview());

    assertTrue(
        summary.contains(
            "### What this PR does\n"
                + PurposeLead.GENERIC
                + " The change set also includes tests.\n\n"),
        summary);
  }

  private static final String PURPOSE_SECTION = "### What this PR does\n";

  private static final String LEAD_307 =
      "This pull request changes files under src/main/ and src/test/.";

  private static final String CI_SENTENCE = "The failing check `build` is not explained.";

  /** The summary of {@link #FILES_307} with a listed gap, so the purpose screen runs. */
  private String withGap(String purpose, String ciSentences, String language, List<String> paths) {
    return withGap(purpose, ciSentences, language, paths, paths);
  }

  /** The same with only {@code rows} of the changed {@code paths} left for the files table. */
  private String withGap(
      String purpose, String ciSentences, String language, List<String> rows, List<String> paths) {
    var aiSummary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose(purpose)
            .descriptionGaps(List.of(GAP_307))
            .build();
    var files = rows.stream().map(p -> new PrSummaryGenerator.ChangedFile(p, "modified")).toList();
    return generator.generate(
        new PrSummaryGenerator.SummaryRequest(2, 40, 10, files, aiSummary, firstReview()),
        new PrSummaryGenerator.SummaryInputs(NO_SOURCES, null, null, ciSentences, language, paths));
  }

  private static List<String> paths307() {
    return PrSummaryGenerator.changedPaths(FILES_307);
  }

  /**
   * A purpose the screen cuts whole leaves the computed lead as the paragraph (#1844). It is the
   * bot's fixed text, so it is English in a pt-BR review too.
   */
  @ParameterizedTest
  @CsvSource({
    "en, It implements what the PR description states.",
    "en, It implements what the PR description states. It adds everything the issue requires.",
    "pt-BR, Implementa o que a descrição do PR afirma."
  })
  void aPurposeTheScreenCutsWholeIsReplacedByTheComputedLead(String language, String purpose) {
    var summary = withGap(purpose, "", language, paths307());

    assertTrue(summary.contains(PURPOSE_SECTION + LEAD_307 + "\n\n"), summary);
    assertFalse(summary.contains("> " + LEAD_307), summary);
  }

  @Test
  void theLeadOfAPurposeCutWholeComesBeforeTheCiSentences() {
    var summary =
        withGap(
            "It implements what the PR description states.",
            CI_SENTENCE,
            ReviewLanguage.ENGLISH,
            paths307());

    assertTrue(summary.contains(PURPOSE_SECTION + LEAD_307 + " " + CI_SENTENCE + "\n\n"), summary);
  }

  /** The ribbon shows a sentence over its limit cut, which must not post a computed one. */
  @Test
  void aLongLeadThatStandsAloneIsNotTheRibbonsExcerpt() {
    var area = "module-" + "long-name-".repeat(6);

    var summary =
        withGap(
            "It implements what the PR description states.",
            "",
            ReviewLanguage.ENGLISH,
            List.of(area + "a/A.java", area + "b/B.java", area + "c/C.java"));

    var opening = "This pull request changes files under " + area;
    assertTrue(summary.contains(PURPOSE_SECTION + opening), summary);
    assertFalse(summary.contains("> " + opening), summary);
  }

  /** A file left out of the table is still part of the change the lead describes. */
  @Test
  void theLeadOfAPurposeCutWholeNamesFilesLeftOutOfTheTable() {
    var summary =
        withGap(
            "It implements what the PR description states.",
            "",
            ReviewLanguage.ENGLISH,
            List.of("src/main/A.java"),
            List.of("src/main/A.java", "src/test/ATest.java"));

    assertTrue(summary.contains(PURPOSE_SECTION + LEAD_307 + "\n\n"), summary);
  }

  /** The files table can be left out, so a lead that names no directory must not point at it. */
  @Test
  void aLeadThatNamesNoDirectoryDoesNotPointAtAFileList() {
    var summary =
        withGap(
            "It implements what the PR description states.",
            "",
            ReviewLanguage.ENGLISH,
            List.of(),
            List.of("web/__tests__/a.js"));

    assertTrue(
        summary.contains(
            PURPOSE_SECTION + "This pull request changes files in the repository.\n\n"),
        summary);
  }

  /** The call wrote no purpose: the screen cut nothing, so no lead stands in for it. */
  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "  "})
  void aPurposeTheCallLeftBlankGetsNoLead(String purpose) {
    var alone = withGap(purpose, "", ReviewLanguage.ENGLISH, paths307());
    var withCi = withGap(purpose, CI_SENTENCE, ReviewLanguage.ENGLISH, paths307());

    assertFalse(alone.contains(PURPOSE_SECTION), alone);
    assertTrue(withCi.contains(PURPOSE_SECTION + CI_SENTENCE + "\n\n"), withCi);
  }

  /** With no changed path there is no change to describe: no lead. */
  @Test
  void aPurposeCutWholeWithNoChangedPathGetsNoLead() {
    var purpose = "It implements what the PR description states.";

    var alone = withGap(purpose, "", ReviewLanguage.ENGLISH, List.of());
    var blankPath = withGap(purpose, "", ReviewLanguage.ENGLISH, List.of(" "));
    var withCi = withGap(purpose, CI_SENTENCE, ReviewLanguage.ENGLISH, List.of());

    assertFalse(alone.contains(PURPOSE_SECTION), alone);
    assertFalse(blankPath.contains(PURPOSE_SECTION), blankPath);
    assertTrue(withCi.contains(PURPOSE_SECTION + CI_SENTENCE + "\n\n"), withCi);
  }
}
