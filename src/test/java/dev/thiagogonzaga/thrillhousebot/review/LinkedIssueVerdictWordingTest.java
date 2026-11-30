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
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.render;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.ribbonCount;
import static dev.thiagogonzaga.thrillhousebot.review.DescriptionSectionFixture.summary;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The line of a criterion a review call judged unmet says so in the reader's terms. It used to read
 * "the review of the diff found it unmet", which tells how the bot works rather than what is wrong,
 * and which the next round read as a gap crediting the review ({@link
 * DescriptionGapScreen#creditsReview}): the bot dropped its own line unless a finding restated it.
 */
class LinkedIssueVerdictWordingTest {

  private static final String CRITERION =
      "Rejects manifest batches larger than 500 vehicles with HTTP 413";

  /** ThrillhouseBot-test#281, the issue #292 and #304 are linked to. */
  private static final String ISSUE_281 =
      issue(
          281,
          "Ferry terminal lane allocator",
          "Holds that pass their expiry are released by a periodic sweep and the lane capacity is"
              + " freed",
          CRITERION);

  private static final String PR_TEXT =
      "Title: feat(go): add ferry terminal lane allocator\nDescription:\nAdds a small Go service"
          + " that assigns queued vehicles to boarding lanes at a ferry terminal.\n\nCloses #281";

  /** The #304 verdict's evidence, as far as summary 6324356795 shows it. */
  private static final String NOTE_304 =
      "Nothing returns 413 anywhere in the diff: maxManifestRecords = 200000 (go/manifest.go:49)"
          + " is defined but never compared against anything";

  private static PrSummaryGenerator.DescriptionSources sources(
      List<ReviewResponse.CriterionVerdict> verdicts) {
    return new PrSummaryGenerator.DescriptionSources(
        PR_TEXT + "\n" + ISSUE_281, Set.of(), ISSUE_281, BaseCodeCitations.NONE, verdicts);
  }

  private static List<ReviewResponse.CriterionVerdict> unmet(String note) {
    return List.of(new ReviewResponse.CriterionVerdict(CRITERION, "unmet", note));
  }

  @Test
  void theLineSaysTheCriterionIsNotMetAndGivesTheEvidence() {
    assertEquals(
        List.of("Linked issue #281: " + CRITERION + " — unmet: " + NOTE_304),
        bullets(render(List.of(), List.of(), sources(unmet(NOTE_304)))));
    assertEquals(
        List.of("Linked issue #281: " + CRITERION + " — unmet: no change in the diff meets it"),
        bullets(render(List.of(), List.of(), sources(unmet(null)))));
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = NOTE_304)
  void theLineIsNotReadAsCreditingTheReview(String note) {
    var line = bullets(render(List.of(), List.of(), sources(unmet(note)))).getFirst();

    assertFalse(DescriptionGapScreen.creditsReview(line), line);
    assertEquals(List.of(line), PrSummaryGenerator.backedByFindings(List.of(line), List.of()));
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = NOTE_304)
  void theLineIsStillListedOnTheNextRoundWhenNoCallJudgesTheCriterionAgain(String note) {
    var first = render(List.of(), List.of(), sources(unmet(note)));
    var listed = bullets(first);
    assertEquals(1, listed.size(), first);

    // The next round reads the bullets back, screens them and renders them with no verdict.
    var carried =
        new DescriptionGapCarryover.Carry(
                DescriptionGapCarryover.listedGaps(first), ISSUE_281, PR_TEXT, true)
            .apply(summary(List.of(), List.of()));
    var second = render(carried, List.of(), sources(List.of()));

    assertEquals(listed, bullets(second), second);
    assertEquals(1, ribbonCount(second), second);
  }

  @Test
  void aLineWhoseEvidenceSaysNothingShowsCodeTheDiffAddsIsStillAGap() {
    // The review call read the diff, so its "no changed line shows" is a finding of fact, unlike
    // the summary call's; the line must not leave as a gap the diff answers (#1387).
    var note = "no changed line shows a size check in `handleManifest`";
    var first = render(List.of(), List.of(), sources(unmet(note)));
    var listed = bullets(first);
    assertEquals(1, listed.size(), first);

    var carried =
        new DescriptionGapCarryover.Carry(
                DescriptionGapCarryover.listedGaps(first), ISSUE_281, PR_TEXT, true)
            .apply(summary(List.of(), List.of()));
    var added = "func handleManifest(w http.ResponseWriter, r *http.Request) {";
    var second = render(carried, List.of(), sources(List.of()).withRound(List.of(), added));

    assertEquals(listed, bullets(second), second);
    assertFalse(
        DescriptionGapScreen.answeredByDiff(
            listed.getFirst(), DescriptionGapScreen.identifiers(added)),
        listed.getFirst());
  }

  @Test
  void aLineAnEarlierVersionWroteIsNotListedBesideThisRoundsLine() {
    var earlier =
        "Linked issue #281: "
            + CRITERION
            + " — the review of the diff found it unmet: No changed line enforces a 500-vehicle"
            + " batch limit; MaxQueue defaults to 400 and is never applied";

    var rendered = render(List.of(earlier), List.of(), sources(unmet(NOTE_304)));

    assertEquals(1, bullets(rendered).size(), rendered);
    assertEquals(1, ribbonCount(rendered), rendered);
  }
}
