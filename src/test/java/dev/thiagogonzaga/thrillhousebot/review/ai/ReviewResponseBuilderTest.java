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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.CriterionVerdict;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.Finding;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.PreviousFindingStatus;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.Summary;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewResponseBuilderTest {

  private static final String STORED_ROUND =
      """
      {"findings": [{"risk": "high", "confidence": "medium", "file": "src/A.java", "line": 7,
         "title": "Open", "description": "d", "suggestion_old": null, "suggestion_new": null}],
       "previous_findings_status": [{"id": 1, "status": "resolved", "note": "fixed"}],
       "summary": {"total_findings": 1, "critical": 0, "high": 1, "medium": 0, "low": 0,
         "overall_assessment": "Needs work.", "pr_purpose": "Adds a guard.",
         "description_gaps": ["The description names no test."],
         "suggested_labels": ["bug"],
         "file_summaries": [{"path": "src/A.java", "summary": "adds guard"}],
         "walkthrough_diagram": "flowchart TD; A --> B",
         "addressed_gaps": ["G1"]},
       "closed_earlier_round": [{"risk": "low", "confidence": "high", "file": "src/B.java",
         "line": 3, "title": "Closed", "description": "e", "suggestion_old": null,
         "suggestion_new": null}],
       "linked_issue_criteria": [{"criterion": "c", "status": "unmet", "evidence": "e",
         "issue": "o/r#9", "head": "abc"}],
       "held_for_unreadable_round": true}
      """;

  private static final List<Finding> FINDINGS =
      List.of(
          Finding.builder()
              .risk("high")
              .confidence("medium")
              .file("src/A.java")
              .line(7)
              .title("Open")
              .description("d")
              .build());

  private static final List<PreviousFindingStatus> STATUSES =
      List.of(new PreviousFindingStatus(1, "resolved", "fixed", null));

  private static final Summary SUMMARY =
      Summary.builder()
          .totalFindings(1)
          .high(1)
          .overallAssessment("Needs work.")
          .prPurpose("Adds a guard.")
          .descriptionGaps(List.of("The description names no test."))
          .suggestedLabels(List.of("bug"))
          .fileSummaries(List.of(new ReviewResponse.FileSummary("src/A.java", "adds guard")))
          .walkthroughDiagram("flowchart TD; A --> B")
          .addressedGaps(List.of("G1"))
          .build();

  private static final List<Finding> CLOSED =
      List.of(
          Finding.builder()
              .risk("low")
              .confidence("high")
              .file("src/B.java")
              .line(3)
              .title("Closed")
              .description("e")
              .build());

  private static final List<CriterionVerdict> VERDICTS =
      List.of(new CriterionVerdict("c", "unmet", "e", "o/r#9", "abc"));

  private static final List<Finding> UNRECORDED =
      List.of(Finding.builder().risk("low").file("src/C.java").line(4).title("Unrecorded").build());

  /** A stored round with every component away from the value the builder starts it at. */
  private static ReviewResponse full() {
    return new ReviewResponse(FINDINGS, STATUSES, SUMMARY, CLOSED, VERDICTS, true, UNRECORDED);
  }

  @Test
  void aBuiltResponseStartsWithNothingInIt() {
    var built = ReviewResponse.builder().build();

    assertEquals(
        new ReviewResponse(List.of(), List.of(), null, List.of(), List.of(), false, List.of()),
        built);
    assertEquals(new ReviewResponse(null, null, null, null, null, false, null), built);
  }

  @Test
  void eachComponentIsSetByItsOwnName() {
    var built =
        ReviewResponse.builder()
            .findings(FINDINGS)
            .previousFindingsStatus(STATUSES)
            .summary(SUMMARY)
            .closedEarlierRound(CLOSED)
            .linkedIssueCriteria(VERDICTS)
            .heldForUnreadableRound(true)
            .unrecordedFindings(UNRECORDED)
            .build();

    assertEquals(full(), built);
    assertEquals(UNRECORDED, built.unrecordedFindings());
    assertEquals(FINDINGS, built.findings());
    assertEquals(CLOSED, built.closedEarlierRound());
  }

  /**
   * The lanes rebuild a response by naming its findings, statuses and summary, and rely on the
   * three records of a stored round being dropped: the model must never write them.
   */
  @Test
  void aRebuildThatNamesOnlyWhatItKeepsDropsTheRecordsOfAStoredRound() {
    var stored = full();

    var rebuilt =
        ReviewResponse.builder()
            .findings(stored.findings())
            .previousFindingsStatus(stored.previousFindingsStatus())
            .summary(stored.summary())
            .build();

    assertTrue(rebuilt.closedEarlierRound().isEmpty());
    assertTrue(rebuilt.linkedIssueCriteria().isEmpty());
    assertFalse(rebuilt.heldForUnreadableRound());
    assertTrue(rebuilt.unrecordedFindings().isEmpty());
    assertEquals(new ReviewResponse(FINDINGS, STATUSES, SUMMARY, null, null, false, null), rebuilt);
  }

  @Test
  void aRebuildKeepsOnlyTheRecordItNames() {
    var stored = full();

    var rebuilt =
        ReviewResponse.builder()
            .findings(stored.findings())
            .previousFindingsStatus(stored.previousFindingsStatus())
            .summary(stored.summary())
            .closedEarlierRound(stored.closedEarlierRound())
            .build();

    assertEquals(
        new ReviewResponse(FINDINGS, STATUSES, SUMMARY, CLOSED, null, false, null), rebuilt);
  }

  /**
   * {@code toBuilder()} is private, so the copy is checked through the four methods that use it:
   * each, given the value the response already has, returns an equal response.
   */
  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.withFindings(FINDINGS));
    assertEquals(original, original.withClosedEarlierRound(CLOSED));
    assertEquals(original, original.withLinkedIssueCriteria(VERDICTS));
    assertEquals(original, original.asRecorded(STATUSES, CLOSED, true));
    // The equalities above prove a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    var defaults = ReviewResponse.builder().build();
    for (var component : ReviewResponse.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void eachCopyChangesOnlyWhatItSets() {
    var original = full();

    assertEquals(
        new ReviewResponse(List.of(), STATUSES, SUMMARY, CLOSED, VERDICTS, true, UNRECORDED),
        original.withFindings(List.of()));
    assertEquals(
        new ReviewResponse(FINDINGS, STATUSES, SUMMARY, List.of(), VERDICTS, true, UNRECORDED),
        original.withClosedEarlierRound(List.of()));
    assertEquals(
        new ReviewResponse(FINDINGS, STATUSES, SUMMARY, CLOSED, List.of(), true, UNRECORDED),
        original.withLinkedIssueCriteria(List.of()));
    assertEquals(
        new ReviewResponse(FINDINGS, List.of(), SUMMARY, List.of(), VERDICTS, false, UNRECORDED),
        original.asRecorded(List.of(), List.of(), false));
  }

  @Test
  void aListChangedAfterItIsSetDoesNotReachTheBuilder() {
    var findings = new ArrayList<>(FINDINGS);
    var statuses = new ArrayList<>(STATUSES);
    var closed = new ArrayList<>(CLOSED);
    var verdicts = new ArrayList<>(VERDICTS);
    var unrecorded = new ArrayList<>(UNRECORDED);
    var builder =
        ReviewResponse.builder()
            .findings(findings)
            .previousFindingsStatus(statuses)
            .summary(SUMMARY)
            .closedEarlierRound(closed)
            .linkedIssueCriteria(verdicts)
            .heldForUnreadableRound(true)
            .unrecordedFindings(unrecorded);

    findings.clear();
    statuses.clear();
    closed.clear();
    verdicts.clear();
    unrecorded.clear();

    assertEquals(full(), builder.build());
  }

  @Test
  void aStoredRoundIsReadAndWrittenBackUnchanged() throws Exception {
    var mapper = new ObjectMapper();

    var read = mapper.readValue(STORED_ROUND, ReviewResponse.class);

    assertEquals(
        new ReviewResponse(FINDINGS, STATUSES, SUMMARY, CLOSED, VERDICTS, true, null), read);
    assertEquals(
        mapper.readTree(STORED_ROUND),
        mapper.readTree(mapper.writeValueAsString(full())),
        "the findings no round recorded are never written");
    assertEquals(mapper.readTree(STORED_ROUND), mapper.readTree(mapper.writeValueAsString(read)));
    assertNull(read.findings().getFirst().carriedId());
  }
}
