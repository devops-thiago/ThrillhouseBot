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

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ContextSourcesFooter}. */
class ContextSourcesFooterTest {

  private static final FakeCredentials FAKE = new FakeCredentials(1451);

  /** A credential-shaped model name, built at run time so no literal of that shape is written. */
  private static String credentialShapedModel() {
    return "sk" + "-proj-" + FAKE.alnum(20);
  }

  private static ReviewResult round(
      ReviewState state,
      List<ReviewResult.CiCheck> offendingChecks,
      boolean ciUnreadable,
      int omittedFiles,
      ReviewResult.TruncationDetail truncation) {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(state))
        .firstReview(true)
        .offendingCiChecks(offendingChecks)
        .omittedFiles(omittedFiles)
        .ciUnreadable(ciUnreadable)
        .truncation(truncation)
        .build();
  }

  private static ReviewResult cleanRound() {
    return round(ReviewState.APPROVE, List.of(), false, 0, ReviewResult.TruncationDetail.EMPTY);
  }

  @Test
  void returnsEmptyForNullOrAllEmptySources() {
    assertTrue(ContextSourcesFooter.render(null, cleanRound()).isEmpty());
    var empty =
        new ContextSourcesFooter.ContextSources(
            null, null, 0, 0, "  ", -1, Arrays.asList(null, "  "), 0, null);
    assertTrue(ContextSourcesFooter.render(empty, cleanRound()).isEmpty());
    var withNullKeys =
        new ContextSourcesFooter.ContextSources(null, null, 0, 0, null, -1, null, 0, null);
    assertTrue(ContextSourcesFooter.render(withNullKeys, cleanRound()).isEmpty());
  }

  @Test
  void rendersAllPopulatedFieldsCleanly() {
    var sources =
        new ContextSourcesFooter.ContextSources(
            true, true, 6, 10, "gpt-4o", 2, List.of("#42", "#43"), 3, CiGatingMode.STRICT);
    var truncation =
        ReviewResult.TruncationDetail.builder()
            .omittedFileNames(List.of("a.java", "b.java"))
            .clippedFileNames(List.of("c.java"))
            .patchlessFileNames(List.of("d.bin"))
            .spendCeilingSkippedFileNames(List.of("e.java"))
            .responseCutFileNames(List.of("f.java"))
            .callFailedFileNames(List.of("g.java"))
            .summaryDegradation(SummaryDegradation.SKIPPED_AT_CEILING)
            .build();
    var round =
        round(
            ReviewState.COMMENT,
            List.of(new ReviewResult.CiCheck("ci/test", "check_run", "pending", null)),
            false,
            7,
            truncation);

    var rendered = ContextSourcesFooter.render(sources, round).orElseThrow();

    assertTrue(
        rendered.startsWith("<details>\n<summary><strong>Context sources</strong></summary>"));
    assertTrue(rendered.endsWith("\n</details>\n"));
    assertTrue(
        rendered.contains(
            "- **Review mode:** Manual `/review` · dimension routing on (6/10 active)"),
        rendered);
    assertTrue(rendered.contains("- **Model lane:** gpt-4o · 2 batches"), rendered);
    assertTrue(rendered.contains("- **Linked issues:** 2 (#42, #43)"), rendered);
    assertTrue(rendered.contains("- **Learnings replayed:** 3"), rendered);
    assertTrue(rendered.contains("- **CI gating:** strict\n"), rendered);
    assertTrue(
        rendered.contains(
            "- **Truncation / caps:** summary skipped at token spend ceiling, 2 omitted,"
                + " 1 clipped, 1 patchless, 1 skipped at spend ceiling, 1 response cut,"
                + " 1 call failed"),
        rendered);
  }

  @Test
  void namesTheLegacyOmittedCountWhenNamedGapsAndUnnamedOmissionsCoexist() {
    var sources =
        new ContextSourcesFooter.ContextSources(
            false, false, 10, 10, "gpt-4o", 1, List.of(), 0, CiGatingMode.OFF);
    var truncation =
        ReviewResult.TruncationDetail.builder()
            .omittedFileNames(List.of("a.java", "b.java"))
            .build();
    var round = round(ReviewState.COMMENT, List.of(), false, 8, truncation);

    var rendered = ContextSourcesFooter.render(sources, round).orElseThrow();

    assertTrue(
        rendered.contains("- **Truncation / caps:** 2 omitted, 6 omitted without names"), rendered);
  }

  @Test
  void omitsOptionalEmptyFieldsWhileKeepingPopulatedOnes() {
    var sources =
        new ContextSourcesFooter.ContextSources(
            false, false, 10, 10, "claude-sonnet-4", 1, List.of(), 0, CiGatingMode.OFF);

    var rendered = ContextSourcesFooter.render(sources, cleanRound()).orElseThrow();

    assertTrue(
        rendered.contains(
            "- **Review mode:** Automatic webhook · dimension routing off (10/10 active)"),
        rendered);
    assertTrue(rendered.contains("- **Model lane:** claude-sonnet-4 · 1 batch"), rendered);
    assertTrue(rendered.contains("- **CI gating:** off"), rendered);
    assertFalse(rendered.contains("Linked issues"), rendered);
    assertFalse(rendered.contains("Learnings replayed"), rendered);
    assertFalse(rendered.contains("Truncation"), rendered);
  }

  @Test
  void handlesPartialReviewModeAndPartialModelLaneWithoutCounts() {
    var modeOnly =
        new ContextSourcesFooter.ContextSources(null, true, 0, 0, null, 0, List.of(), 0, null);
    var modeRendered = ContextSourcesFooter.render(modeOnly, null).orElseThrow();
    assertTrue(modeRendered.contains("- **Review mode:** dimension routing on\n"), modeRendered);
    assertTrue(modeRendered.contains("- **Model lane:** 0 batches\n"), modeRendered);

    var modelOnly =
        new ContextSourcesFooter.ContextSources(
            true, null, 3, 0, "gemini-2.5-pro", -1, List.of(), 0, CiGatingMode.STRICT);
    var modelRendered = ContextSourcesFooter.render(modelOnly, null).orElseThrow();
    assertTrue(modelRendered.contains("- **Review mode:** Manual `/review`\n"), modelRendered);
    assertTrue(modelRendered.contains("- **Model lane:** gemini-2.5-pro\n"), modelRendered);
    assertTrue(modelRendered.contains("- **CI gating:** strict\n"), modelRendered);
  }

  @Test
  void namesTheCiGatingModeWhateverTheChecksSayOnThisRound() {
    var held =
        round(
            ReviewState.COMMENT,
            List.of(new ReviewResult.CiCheck("ci/build", "check_run", "completed", "failure")),
            true,
            0,
            ReviewResult.TruncationDetail.EMPTY);

    for (var mode : CiGatingMode.values()) {
      var sources =
          new ContextSourcesFooter.ContextSources(false, false, 10, 10, "m", 1, List.of(), 0, mode);
      var rendered = ContextSourcesFooter.render(sources, held);

      assertEquals(ContextSourcesFooter.render(sources, cleanRound()), rendered);
      var line = "- **CI gating:** " + mode.name().toLowerCase(Locale.ROOT) + "\n";
      assertTrue(rendered.orElseThrow().contains(line), rendered.orElseThrow());
    }
  }

  @Test
  void namesWhyTheSummaryIsIncomplete() {
    var sources =
        new ContextSourcesFooter.ContextSources(
            false, false, 10, 10, "m", 1, List.of(), 0, CiGatingMode.STRICT);
    for (var entry :
        List.of(
            new Object[] {SummaryDegradation.RESPONSE_CUT, "summary cut at length cap"},
            new Object[] {SummaryDegradation.SKIPPED_AT_CALL_CAP, "summary skipped at AI call cap"},
            new Object[] {SummaryDegradation.SUMMARY_FAILED, "summary call failed"})) {
      var deg = (SummaryDegradation) entry[0];
      var expected = (String) entry[1];
      var r =
          round(
              ReviewState.COMMENT,
              List.of(),
              false,
              2,
              ReviewResult.TruncationDetail.builder().summaryDegradation(deg).build());
      var out = ContextSourcesFooter.render(sources, r).orElseThrow();
      assertTrue(out.contains(expected + ", 2 omitted"), out);
    }
  }

  @Test
  void redactsSecretsAndEscapesMarkdownBreakouts() {
    var secretModel = credentialShapedModel();
    assertEquals("[redacted]", ContextSourcesFooter.safeModelIdentifier(secretModel));
    assertEquals(
        "[redacted]",
        ContextSourcesFooter.safeModelIdentifier("https://user:pass@proxy.example/v1/gpt-4o"));
    assertEquals("", ContextSourcesFooter.safeModelIdentifier("   "));

    var hostileSources =
        new ContextSourcesFooter.ContextSources(
            true,
            true,
            4,
            10,
            "gpt-4o\n</details><script>alert(1)</script> @team `code` | pipe",
            1,
            List.of("#42</details>@attacker"),
            1,
            CiGatingMode.STRICT);

    var rendered = ContextSourcesFooter.render(hostileSources, cleanRound()).orElseThrow();

    assertFalse(rendered.contains(secretModel), rendered);
    assertFalse(rendered.contains("<script>"), rendered);
    assertFalse(rendered.contains("@team"), rendered);
    assertFalse(rendered.contains("@attacker"), rendered);
    assertTrue(
        rendered.contains(
            MarkdownSafe.inline("gpt-4o\n</details><script>alert(1)</script> @team `code` | pipe")),
        rendered);
    assertTrue(rendered.contains(MarkdownSafe.inline("#42</details>@attacker")), rendered);
  }

  @Test
  void leavesTheDimensionCountOutWhenTheTotalIsNotKnown() {
    var partialDimensions =
        new ContextSourcesFooter.ContextSources(false, true, 3, 0, null, -1, List.of(), 0, null);
    var partialOut = ContextSourcesFooter.render(partialDimensions, cleanRound()).orElseThrow();
    assertTrue(
        partialOut.contains("- **Review mode:** Automatic webhook · dimension routing on\n"),
        partialOut);
  }
}
