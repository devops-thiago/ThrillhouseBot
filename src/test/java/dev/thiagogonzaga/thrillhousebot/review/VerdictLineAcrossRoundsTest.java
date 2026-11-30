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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The line of a criterion a review call judged unmet is the bot's own record: once written it is
 * listed on every later round, in the same words, until a call judges the criterion met or the
 * issue no longer lists it. It is known by its shape and is not screened by its wording as a gap of
 * the summary call is.
 */
class VerdictLineAcrossRoundsTest {

  private static final String SIZE = "Uploads larger than 10 MB are rejected with HTTP 413";

  private static final String TYPE =
      "Uploads with an unknown content type are rejected with HTTP 415";

  private static final String ISSUE_9 =
      issue(9, "Upload service", SIZE, TYPE, "Each upload is stored once under its checksum");

  private static final String PR_TEXT =
      "Title: feat: add the upload service\nDescription:\nAdds the upload endpoint.\n\nCloses #9";

  private static final Finding NO_LIMIT =
      new Finding(
          RiskLevel.HIGH,
          "upload.py",
          40,
          "Upload handler has no size check",
          "No limit check exists in the upload handler, so any size is stored.",
          null,
          null);

  private static ReviewResponse.CriterionVerdict verdict(
      String criterion, String status, String note) {
    return new ReviewResponse.CriterionVerdict(criterion, status, note);
  }

  private static PrSummaryGenerator.DescriptionSources sources(
      List<ReviewResponse.CriterionVerdict> verdicts) {
    return new PrSummaryGenerator.DescriptionSources(
        PR_TEXT + "\n" + ISSUE_9, Set.of(), ISSUE_9, BaseCodeCitations.NONE, verdicts);
  }

  private static String line(String criterion, String evidence) {
    return "Linked issue #9: " + criterion + " — unmet: " + evidence;
  }

  /** Renders three more rounds with no verdict, each of which must list {@code expected}. */
  private static void staysListed(String rendered, List<String> expected, List<Finding> findings) {
    var current = rendered;
    for (var round = 1; round <= 3; round++) {
      current = render(nextRound(current, ISSUE_9, PR_TEXT), findings, sources(List.of()));
      assertEquals(expected, bullets(current), "round +" + round + "\n" + current);
      assertEquals(expected.size(), ribbonCount(current), current);
    }
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "upload.py has no check for the body before it is stored",
        "the handler may accept any size",
        "it might, could, probably and likely does store files of any size",
        "the review found no limit check",
        "as the reviewer noted, no limit check exists",
        "the finding on upload.py reports no limit check",
        "flagged in the review: no limit check",
        "no changed line shows a limit check in `store_upload`"
      })
  void twoLinesAreListedOnEveryLaterRoundWhateverTheirEvidenceSays(String note) {
    var first =
        render(
            List.of(),
            List.of(),
            sources(List.of(verdict(SIZE, "unmet", note), verdict(TYPE, "unmet", note))));
    var evidence = note == null ? "no change in the diff meets it" : note;
    var expected = List.of(line(SIZE, evidence), line(TYPE, evidence));
    assertEquals(expected, bullets(first), first);

    staysListed(first, expected, List.of());
  }

  @Test
  void theLineStaysWhenTheSummaryCallReportsItsCriterionAgainOrCallsItResolved() {
    var record = line(SIZE, "upload.py:40 has no size check");
    var first = section(record);

    // The call repeats the criterion in a line of its own: the record is the one listed.
    var again = "Linked issue #9: " + SIZE + " — the handler accepts any size";
    var other = "The description says uploads are resumable; nothing stores an offset.";
    var repeated =
        new DescriptionGapCarryover.Carry(List.of(record), ISSUE_9, PR_TEXT, true)
            .apply(DescriptionSectionFixture.summary(List.of(again, other), List.of()));
    assertEquals(List.of(other, record), repeated.descriptionGaps());

    // On a head that moved, the call, which does not read the diff, lists the record as resolved.
    var resolved =
        new ReviewResponse.Summary(
            0, 0, 0, 0, 0, "ok", "Adds.", List.of(), List.of(), List.of(), null, List.of("G1"));
    var moved =
        new DescriptionGapCarryover.Carry(
                DescriptionGapCarryover.listedGaps(first), ISSUE_9, PR_TEXT, false)
            .apply(resolved);
    assertEquals(List.of(record), moved.descriptionGaps());
    assertEquals(
        List.of(record), bullets(render(moved, List.of(), sources(List.of()))), moved.toString());
  }

  @Test
  void aLineIsKnownAgainWhenItsCriterionHoldsCodeAMentionATagAndALoneBacktick() {
    var criterion = "Rejects <b>big</b> uploads, pages @ops through `alert()` and the ` sign";
    var issue = issue(9, "Upload service", criterion, SIZE);
    var note =
        "The limit is checked late. ".repeat(6)
            + "It runs `count_active(d, rider, now) > d->cfg->max` and stops, so @bob is paged.";
    var sources =
        new PrSummaryGenerator.DescriptionSources(
            PR_TEXT,
            Set.of(),
            issue,
            BaseCodeCitations.NONE,
            List.of(verdict(criterion, "unmet", note)));

    var first = render(List.of(), List.of(), sources);
    var listed = bullets(first);
    assertEquals(1, listed.size(), first);

    // Read back, the line is the same record, so the hedge-free screens never see it and the
    // next verdict rewrites it instead of standing beside it.
    var current = first;
    for (var round = 0; round < 3; round++) {
      current =
          render(
              nextRound(current, issue, PR_TEXT),
              List.of(),
              new PrSummaryGenerator.DescriptionSources(PR_TEXT, Set.of(), issue));
      assertEquals(listed, bullets(current), current);
    }
    var rewritten =
        render(
            nextRound(current, issue, PR_TEXT),
            List.of(),
            new PrSummaryGenerator.DescriptionSources(
                PR_TEXT,
                Set.of(),
                issue,
                BaseCodeCitations.NONE,
                List.of(verdict(criterion, "unmet", "still no limit"))));
    assertEquals(1, bullets(rewritten).size(), rewritten);
    assertEquals(true, bullets(rewritten).getFirst().endsWith(" — unmet: still no limit"));
  }

  @Test
  void aNewVerdictRewritesTheLineOfItsCriterion() {
    var carried = line(SIZE, "upload.py:40 has no size check");
    var other = line(TYPE, "upload.py:60 trusts the header");

    var rendered =
        render(
            List.of(carried, other),
            List.of(),
            sources(List.of(verdict(SIZE, "unmet", "upload.py:77 moved; still no size check"))));

    var expected = List.of(line(SIZE, "upload.py:77 moved; still no size check"), other);
    assertEquals(expected, bullets(rendered), rendered);
    assertEquals(2, ribbonCount(rendered), rendered);
    staysListed(rendered, expected, List.of());
  }

  @Test
  void aNewVerdictWithoutEvidenceReplacesTheOlderEvidence() {
    // The older evidence may cite a line that is gone; the newest judgement is the one shown.
    var carried = line(SIZE, "upload.py:40 has no size check");

    var rendered =
        render(List.of(carried), List.of(), sources(List.of(verdict(SIZE, "unmet", " "))));

    assertEquals(
        List.of(line(SIZE, "no change in the diff meets it")), bullets(rendered), rendered);
  }

  @Test
  void ofTwoVerdictsOfOneRoundTheOneWithEvidenceIsShownWhicheverComesFirst() {
    var with = verdict(SIZE, "unmet", "api.py:3 lacks it");
    var without = verdict(SIZE, "unmet", "");
    var later = verdict(SIZE, "unmet", "a second batch says the same");

    for (var verdicts : List.of(List.of(without, with, later), List.of(with, without, later))) {
      var rendered = render(List.of(), List.of(), sources(verdicts));
      assertEquals(List.of(line(SIZE, "api.py:3 lacks it")), bullets(rendered), rendered);
    }
  }

  @Test
  void aCriterionJudgedMetLeavesAndTheOtherLineStays() {
    var rendered =
        render(
            List.of(line(SIZE, "upload.py:40 has no size check"), line(TYPE, "no type check")),
            List.of(),
            sources(List.of(verdict(SIZE, "met", "MAX_BYTES in upload.py:12"))));

    assertEquals(List.of(line(TYPE, "no type check")), bullets(rendered), rendered);
  }

  @Test
  void aLineInTheEarlierWordsIsCarriedAndRewordedWithOrWithoutAFindingRestatingIt() {
    var earlier =
        List.of(
            "Linked issue #9: "
                + SIZE
                + " — the review of the diff found it unmet: no limit check"
                + " exists in the upload handler",
            "Linked issue #9: " + TYPE + " — the review of the diff found no change that meets it");
    var expected =
        List.of(
            line(SIZE, "no limit check exists in the upload handler"),
            line(TYPE, "no change in the diff meets it"));

    for (var findings : List.of(List.<Finding>of(), List.of(NO_LIMIT))) {
      var rendered = render(earlier, findings, sources(List.of()));
      assertEquals(expected, bullets(rendered), rendered);
      staysListed(rendered, expected, findings);
    }
  }

  @Test
  void aLineOfThatShapeForACriterionTheIssueDoesNotListIsAGapLikeAnyOther() {
    // The issue was edited, or the summary call wrote the line itself: it is held to the issue
    // like any gap, and a gap citing a criterion the issue does not hold leaves.
    var unlisted = "Linked issue #9: Uploads are scanned for viruses — unmet: no scanner is called";
    var listed = line(SIZE, "the handler may accept any size");

    var rendered =
        render(
            nextRound(section(unlisted, listed), ISSUE_9, PR_TEXT), List.of(), sources(List.of()));

    assertEquals(List.of(listed), bullets(rendered), rendered);
  }

  /** A summary comment whose section lists {@code gaps}, as a round before would have posted. */
  private static String section(String... gaps) {
    return PrSummaryGenerator.GAPS_HEADING
        + "\nThe PR description or its linked issue does not fully match the change:\n- "
        + String.join("\n- ", gaps)
        + "\n\n### Changes Overview\n";
  }
}
