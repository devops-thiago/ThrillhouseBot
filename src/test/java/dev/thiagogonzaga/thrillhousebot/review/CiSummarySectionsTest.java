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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CiSummarySectionsTest {

  /** A thread for every finding rated for one: a round whose threads all landed. */
  private static final Function<Finding, ManifestThreads.Presence> THREADS_BY_GRADE =
      finding -> ManifestThreads.Presence.of(finding.postsInline());

  private static final ReviewResult.CiCheck PENDING =
      new ReviewResult.CiCheck("build", "check-run", "pending", null);
  private static final ReviewResult.CiCheck FAILED =
      new ReviewResult.CiCheck("build", "check-run", "failing", "failure");

  private final PrSummaryGenerator generator = new PrSummaryGenerator(true);

  private static ReviewResult ci(ReviewState state, List<ReviewResult.CiCheck> checks) {
    return new ReviewResult(
        List.of(), 0, 0, 0, 0, null, state, true, "", List.of(), checks, 0, false);
  }

  private String heldSummary() {
    return generator.generate(1, 5, 0, List.of(), null, ci(ReviewState.COMMENT, List.of(PENDING)));
  }

  private static String heldAgentSection() {
    var held = ci(ReviewState.COMMENT, List.of(PENDING));
    var state = PrSummaryGenerator.currentState(held, BlockingStrictness.BALANCED);
    return "intro\n"
        + AgentNextSteps.render(
            held,
            "abc1234",
            null,
            state,
            FindingsManifest.render(state),
            BotIdentity.of("thrillhousebot[bot]"),
            THREADS_BY_GRADE)
        + "\n\noutro";
  }

  @Test
  void aReleasedHoldAlsoUpdatesTheAgentNextStepsSection() {
    var held = heldAgentSection();
    assertTrue(held.contains("**CI:** `" + PENDING.name() + "` is pending."), held);
    assertTrue(held.contains("Fix failing CI"), held);

    var released =
        CiSummarySections.refresh(
            held, ci(ReviewState.APPROVE, List.of()), ReviewConfidenceTest.UNCAPPED);

    assertTrue(released.contains("**CI:** required checks green."), released);
    assertFalse(released.contains("is pending"), released);
    assertFalse(released.contains("Fix failing CI"), released);
    assertTrue(released.endsWith("outro"), released);
  }

  @Test
  void aKeptHoldShowsTheFailingCheckInTheAgentNextStepsSection() {
    var kept =
        CiSummarySections.refresh(
            heldAgentSection(),
            ci(ReviewState.COMMENT, List.of(FAILED)),
            ReviewConfidenceTest.UNCAPPED);

    assertTrue(kept.contains("**CI:** `" + FAILED.name() + "` failed."), kept);
    assertTrue(kept.contains("Fix failing CI"), kept);
  }

  @Test
  void aReleasedHoldNoLongerSaysItCannotBeApprovedOrShowsPendingChecks() {
    var held = heldSummary();
    assertTrue(held.contains("cannot be approved"), held);
    assertTrue(held.contains("Pending"), held);

    var released =
        CiSummarySections.refresh(
            held, ci(ReviewState.APPROVE, List.of()), ReviewConfidenceTest.UNCAPPED);

    assertFalse(released.contains("cannot be approved"), released);
    assertFalse(released.contains("Pending"), released);
    assertTrue(released.contains("the held approval was posted"), released);
    assertTrue(released.contains("All required checks are green."), released);
    assertTrue(released.contains("Reply with `/review` to re-run."), released);
    assertEquals(
        released,
        CiSummarySections.refresh(
            released, ci(ReviewState.APPROVE, List.of()), ReviewConfidenceTest.UNCAPPED));
  }

  @Test
  void aStillHeldSummaryShowsTheCheckThatHasSinceFailed() {
    var refreshed =
        CiSummarySections.refresh(
            heldSummary(), ci(ReviewState.COMMENT, List.of(FAILED)), ReviewConfidenceTest.UNCAPPED);

    assertTrue(refreshed.contains("cannot be approved"), refreshed);
    assertTrue(refreshed.contains("❌ Failed"), refreshed);
    assertFalse(refreshed.contains("Pending"), refreshed);
  }

  @Test
  void unknownRequiredChecksAreNotCalledRequired() {
    var released =
        CiSummarySections.refresh(
            "x\n" + CiSummarySections.wrap(CiSummarySections.CHECKS, "old"),
            new ReviewResult(
                List.of(),
                0,
                0,
                0,
                0,
                null,
                ReviewState.APPROVE,
                true,
                "",
                List.of(),
                List.of(),
                0,
                false,
                false,
                ReviewResult.TruncationDetail.EMPTY),
            ReviewConfidenceTest.UNCAPPED);

    assertTrue(released.contains("All checks are green."), released);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "a summary with no markers",
        "x\n<!-- thrillhousebot:ci-checks -->\nnever closed",
        "x\nquoted <!-- thrillhousebot:ci-checks --> inline\n<!-- /thrillhousebot:ci-checks -->"
      })
  void aBodyWithoutAMarkedSectionIsLeftAlone(String body) {
    assertEquals(
        body,
        CiSummarySections.refresh(
            body, ci(ReviewState.APPROVE, List.of()), ReviewConfidenceTest.UNCAPPED));
  }

  @Test
  void aVerdictThatCannotBeReleasedIsNotMarked() {
    var summary =
        generator.generate(
            1,
            5,
            0,
            List.of(),
            null,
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
                List.of(PENDING),
                2,
                false));

    assertFalse(summary.contains("thrillhousebot:ci-"), summary);
  }

  /** The lines of every CI section's marker pair around {@code quoted}, as a file could hold. */
  private static String everyPairAround(String quoted) {
    var text = new StringBuilder();
    for (var name :
        List.of(
            CiSummarySections.HOLD,
            CiSummarySections.CHECKS,
            CiSummarySections.AGENT_CI,
            CiSummarySections.VERDICT,
            CiSummarySections.CONFIDENCE,
            CiSummarySections.CONFIDENCE_MARKER)) {
      text.append("<!-- thrillhousebot:").append(name).append(" -->\n");
      text.append(quoted).append('\n');
      text.append("<!-- /thrillhousebot:").append(name).append(" -->\n");
    }
    return text.toString();
  }

  /** A summary whose diagram, which is posted in a fenced block as written, is {@code diagram}. */
  private String summaryWithDiagram(String diagram, ReviewResult round) {
    var aiSummary =
        new ReviewResponse.Summary(
            0, 0, 0, 0, 0, "ok", "Adds retries.", List.of(), List.of(), List.of(), diagram);
    return generator.generate(1, 5, 0, List.of(), aiSummary, round);
  }

  @Test
  void markerPairsQuotedInAFencedBlockAreNotTheSectionsRewritten() {
    var quoted = everyPairAround("QUOTED");
    var held =
        summaryWithDiagram(
            "sequenceDiagram\n  A->>B: call\n" + quoted, ci(ReviewState.COMMENT, List.of(PENDING)));
    assertTrue(held.contains("```mermaid\nsequenceDiagram\n  A->>B: call\n" + quoted), held);
    assertTrue(held.contains("CI hold"), held);

    var released =
        CiSummarySections.refresh(
            held, ci(ReviewState.APPROVE, List.of()), ReviewConfidenceTest.UNCAPPED);

    // The block is posted as it was, and every section the bot wrote shows the release: the
    // ribbon above the block, the hold and the checks below it.
    assertTrue(released.contains(quoted), released);
    assertFalse(released.contains("CI hold"), released);
    assertFalse(released.contains("cannot be approved"), released);
    assertTrue(released.contains("**Approve**"), released);
    assertTrue(released.contains("the held approval was posted"), released);
    assertTrue(released.contains("All required checks are green."), released);
  }

  @Test
  void aMarkerPairQuotedInAFencedBlockIsNotASectionWhenTheSummaryHasNone() {
    var approved =
        summaryWithDiagram(
            "sequenceDiagram\n  A->>B: call\n" + everyPairAround("QUOTED"),
            ci(ReviewState.APPROVE, List.of()));

    assertEquals(
        approved,
        CiSummarySections.refresh(
            approved, ci(ReviewState.COMMENT, List.of(FAILED)), ReviewConfidenceTest.UNCAPPED));
  }

  @Test
  void aSectionBetweenTwoFencedBlocksIsStillRewritten() {
    var body =
        "x\n```\nfirst\n```\n"
            + CiSummarySections.wrap(CiSummarySections.CHECKS, "old")
            + "````text\n```\n"
            + everyPairAround("QUOTED")
            + "````\ntail";

    var released =
        CiSummarySections.refresh(
            body, ci(ReviewState.APPROVE, List.of()), ReviewConfidenceTest.UNCAPPED);

    assertEquals(
        body.replace(
            "\nold\n", "\n### ✅ Required CI Checks Status\nAll required checks are green.\n"),
        released);
  }

  @Test
  void aSectionOnTheFirstLineIsRewrittenAndOneNeverClosedOutsideCodeIsLeft() {
    var first = CiSummarySections.wrap(CiSummarySections.CHECKS, "old") + "tail";
    assertFalse(
        CiSummarySections.refresh(
                first, ci(ReviewState.APPROVE, List.of()), ReviewConfidenceTest.UNCAPPED)
            .contains("old"));

    // The only closing marker is inside a block, so the section has no end.
    var open =
        "x\n<!-- thrillhousebot:ci-checks -->\nold\n```\n<!-- /thrillhousebot:ci-checks -->\n```";
    assertEquals(
        open,
        CiSummarySections.refresh(
            open, ci(ReviewState.APPROVE, List.of()), ReviewConfidenceTest.UNCAPPED));
  }

  @Test
  void theLastOfTwoSectionsOutsideCodeIsTheOneRewritten() {
    var body =
        "x\n"
            + CiSummarySections.wrap(CiSummarySections.CHECKS, "first")
            + CiSummarySections.wrap(CiSummarySections.CHECKS, "second")
            + "tail";

    var released =
        CiSummarySections.refresh(
            body, ci(ReviewState.APPROVE, List.of()), ReviewConfidenceTest.UNCAPPED);

    assertTrue(released.contains("\nfirst\n"), released);
    assertFalse(released.contains("second"), released);
  }

  @Test
  void aSectionIsRewrittenWithNoEmptyLineBeforeItsClosingMarker() {
    var held = ci(ReviewState.COMMENT, List.of(FAILED));
    assertTrue(PrSummaryGenerator.ciChecksText(held).endsWith("\n"));

    var kept =
        CiSummarySections.refresh(
            "x\n" + CiSummarySections.wrap(CiSummarySections.CHECKS, "old") + "tail",
            held,
            ReviewConfidenceTest.UNCAPPED);

    assertTrue(kept.contains("<!-- /thrillhousebot:ci-checks -->"), kept);
    assertFalse(kept.contains("\n\n<!-- /thrillhousebot:ci-checks -->"), kept);
  }
}
