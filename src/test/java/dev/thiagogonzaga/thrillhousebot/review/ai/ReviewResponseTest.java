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

import static org.junit.jupiter.api.Assertions.*;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewResponseTest {

  @Test
  void compactConstructorShouldDefensivelyCopyFindings() {
    var findings = new ArrayList<ReviewResponse.Finding>();
    findings.add(
        ReviewResponse.Finding.builder()
            .risk("high")
            .file("f")
            .line(1)
            .title("t")
            .description("d")
            .build());

    var response = ReviewResponse.builder().findings(findings).build();

    // Modifying the original list should not affect the record's list
    findings.add(
        ReviewResponse.Finding.builder()
            .risk("low")
            .file("f2")
            .line(2)
            .title("t2")
            .description("d2")
            .build());

    assertEquals(1, response.findings().size());
  }

  @Test
  void compactConstructorShouldDefensivelyCopyPreviousFindingsStatus() {
    var statuses = new ArrayList<ReviewResponse.PreviousFindingStatus>();
    statuses.add(new ReviewResponse.PreviousFindingStatus(1, "resolved", "done"));

    var response = ReviewResponse.builder().previousFindingsStatus(statuses).build();

    // Modifying the original list should not affect the record's list
    statuses.add(new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still"));

    assertEquals(1, response.previousFindingsStatus().size());
  }

  @Test
  void compactConstructorShouldNotThrowNpeForNullFindings() {
    var response = new ReviewResponse(null, null, null, null, null, false, null);

    assertNotNull(response.findings());
    assertTrue(response.findings().isEmpty());
  }

  @Test
  void compactConstructorShouldNotThrowNpeForNullPreviousFindingsStatus() {
    var response = new ReviewResponse(List.of(), null, null, null, null, false, null);

    assertNotNull(response.previousFindingsStatus());
    assertTrue(response.previousFindingsStatus().isEmpty());
  }

  @Test
  void shouldStoreAllFields() {
    var findings =
        List.of(
            ReviewResponse.Finding.builder()
                .risk("critical")
                .file("Secret.java")
                .line(10)
                .title("Key leak")
                .description("Hardcoded")
                .suggestionOld("sk-123")
                .suggestionNew("env var")
                .build());
    var statuses = List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed"));
    var summary =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .critical(1)
            .overallAssessment("needs fix")
            .prPurpose("adds endpoint")
            .build();

    var response =
        ReviewResponse.builder()
            .findings(findings)
            .previousFindingsStatus(statuses)
            .summary(summary)
            .build();

    assertEquals(1, response.findings().size());
    assertEquals("critical", response.findings().get(0).risk());
    assertEquals(1, response.previousFindingsStatus().size());
    assertEquals("resolved", response.previousFindingsStatus().get(0).status());
    assertEquals("needs fix", response.summary().overallAssessment());
  }

  @Test
  void summaryConvenienceConstructorsDefaultNewFieldsToEmpty() {
    // Callers (and older AI responses) that predate file summaries and the walkthrough diagram
    // must still construct cleanly.
    var noLabels =
        ReviewResponse.Summary.builder().overallAssessment("ok").prPurpose("purpose").build();
    var withLabels =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("purpose")
            .suggestedLabels(List.of("bug"))
            .build();

    assertTrue(noLabels.fileSummaries().isEmpty());
    assertTrue(withLabels.fileSummaries().isEmpty());
    assertNull(noLabels.walkthroughDiagram());
    assertNull(withLabels.walkthroughDiagram());
  }

  @Test
  void summaryShouldDropNullFileSummaryElements() {
    // The AI may emit a null array element; the defensive copy must drop it, not throw.
    var summary =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .fileSummaries(Arrays.asList(new ReviewResponse.FileSummary("a.java", "changed"), null))
            .build();

    assertEquals(1, summary.fileSummaries().size());
    assertEquals("a.java", summary.fileSummaries().get(0).path());
  }

  @Test
  void shouldDeserializeFileSummariesFromJson() throws Exception {
    var json =
        """
        {"summary": {"total_findings": 0, "overall_assessment": "ok",
         "file_summaries": [{"path": "src/A.java", "summary": "adds guard"}]}}
        """;

    var response = TestMappers.strict().readValue(json, ReviewResponse.class);

    assertEquals(1, response.summary().fileSummaries().size());
    assertEquals("src/A.java", response.summary().fileSummaries().get(0).path());
    assertEquals("adds guard", response.summary().fileSummaries().get(0).summary());
  }

  @Test
  void shouldDeserializeWalkthroughDiagramFromJson() throws Exception {
    var json =
        """
        {"summary": {"total_findings": 0, "overall_assessment": "ok",
         "walkthrough_diagram": "flowchart TD\\n A-->B"}}
        """;

    var response = TestMappers.strict().readValue(json, ReviewResponse.class);

    assertEquals("flowchart TD\n A-->B", response.summary().walkthroughDiagram());
  }

  @Test
  void criterionVerdictsSurviveRecordingTheClosedEarlierRoundAndAreWrittenOnlyWhenPresent()
      throws Exception {
    var verdicts = List.of(new ReviewResponse.CriterionVerdict("c", "unmet", "e"));
    var response = ReviewResponse.builder().build().withLinkedIssueCriteria(verdicts);

    assertEquals(verdicts, response.withClosedEarlierRound(List.of()).linkedIssueCriteria());
    var mapper = TestMappers.strict();
    assertTrue(mapper.writeValueAsString(response).contains("\"linked_issue_criteria\""));
    assertFalse(
        mapper
            .writeValueAsString(ReviewResponse.builder().build())
            .contains("linked_issue_criteria"));
    // A rebuilt response carries none, and a null list or element reads as none.
    var withNull = new ArrayList<ReviewResponse.CriterionVerdict>();
    withNull.add(null);
    assertTrue(response.withLinkedIssueCriteria(withNull).linkedIssueCriteria().isEmpty());
    assertTrue(response.withLinkedIssueCriteria(null).linkedIssueCriteria().isEmpty());
  }

  @Test
  void aStoredVerdictKeepsItsIssueAndHeadUnderTheStoredNames() throws Exception {
    var mapper = TestMappers.strict();
    var stored = new ReviewResponse.CriterionVerdict("c", "unmet", "e", "o/r#9", "abc");

    var written = mapper.readTree(mapper.writeValueAsString(stored));
    assertEquals("o/r#9", written.path("issue").asString());
    assertEquals("abc", written.path("head").asString());
    assertEquals(5, written.size());

    var read = mapper.treeToValue(written, ReviewResponse.CriterionVerdict.class);
    assertEquals(stored, read);
  }

  private static final String STORED_SUMMARY =
      """
      {"total_findings": 3, "critical": 1, "high": 1, "medium": 1, "low": 0,
       "overall_assessment": "Needs work.", "pr_purpose": "Adds a guard.",
       "description_gaps": ["The description names no test."],
       "suggested_labels": ["bug"],
       "file_summaries": [{"path": "src/A.java", "summary": "adds guard"}],
       "walkthrough_diagram": "flowchart TD; A --> B",
       "addressed_gaps": ["G1"]}
      """;

  @Test
  void aBuiltSummaryStartsEmpty() {
    assertEquals(
        new ReviewResponse.Summary(
            0, 0, 0, 0, 0, null, null, List.of(), List.of(), List.of(), null, List.of()),
        ReviewResponse.Summary.builder().build());
  }

  @Test
  void aSummaryCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original =
        new ReviewResponse.Summary(
            15,
            1,
            2,
            4,
            8,
            "assessment",
            "purpose",
            List.of("gap"),
            List.of("bug"),
            List.of(new ReviewResponse.FileSummary("a.java", "adds guard")),
            "flowchart TD",
            List.of("G1"));

    assertEquals(original, original.toBuilder().build());
    // A component is proven copied only when it differs here from the builder's default, so a
    // component added to the record must be given such a value in this test.
    var defaults = ReviewResponse.Summary.builder().build();
    for (var component : ReviewResponse.Summary.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aSummaryCopyChangesOnlyWhatItSets() {
    var original =
        ReviewResponse.Summary.builder().high(2).prPurpose("purpose").addressedGaps(List.of("G1"));

    var copy = original.build().toBuilder().overallAssessment("assessment").build();

    assertEquals("assessment", copy.overallAssessment());
    assertEquals("purpose", copy.prPurpose());
    assertEquals(2, copy.high());
    assertEquals(List.of("G1"), copy.addressedGaps());
  }

  @Test
  void aSummaryBuilderDropsAMissingListAndAMissingElementAsTheRecordDoes() {
    var withNullElement = new java.util.ArrayList<String>();
    withNullElement.add("gap");
    withNullElement.add(null);

    var built =
        ReviewResponse.Summary.builder()
            .descriptionGaps(withNullElement)
            .suggestedLabels(null)
            .fileSummaries(null)
            .addressedGaps(null)
            .build();

    assertEquals(List.of("gap"), built.descriptionGaps());
    assertEquals(List.of(), built.suggestedLabels());
    assertEquals(List.of(), built.fileSummaries());
    assertEquals(List.of(), built.addressedGaps());
  }

  @Test
  void aStoredSummaryIsReadAndWrittenBackUnchanged() throws Exception {
    var mapper = TestMappers.strict();

    var read = mapper.readValue(STORED_SUMMARY, ReviewResponse.Summary.class);

    assertEquals(mapper.readTree(STORED_SUMMARY), mapper.readTree(mapper.writeValueAsString(read)));
    assertEquals(
        ReviewResponse.Summary.builder()
            .totalFindings(3)
            .critical(1)
            .high(1)
            .medium(1)
            .overallAssessment("Needs work.")
            .prPurpose("Adds a guard.")
            .descriptionGaps(List.of("The description names no test."))
            .suggestedLabels(List.of("bug"))
            .fileSummaries(List.of(new ReviewResponse.FileSummary("src/A.java", "adds guard")))
            .walkthroughDiagram("flowchart TD; A --> B")
            .addressedGaps(List.of("G1"))
            .build(),
        read);
  }

  @Test
  void aSummaryWithoutItsOptionalFieldsIsReadAsAnEmptyBuiltOne() throws Exception {
    var read =
        TestMappers.strict()
            .readValue(
                "{\"total_findings\": 2, \"overall_assessment\": \"ok\"}",
                ReviewResponse.Summary.class);

    assertEquals(
        ReviewResponse.Summary.builder().totalFindings(2).overallAssessment("ok").build(), read);
  }

  @Test
  void aBuiltSummaryIsWrittenWithTheStoredFieldNamesAndNoOther() throws Exception {
    var mapper = TestMappers.strict();
    var built = mapper.readValue(STORED_SUMMARY, ReviewResponse.Summary.class).toBuilder().build();

    var written = mapper.readTree(mapper.writeValueAsString(built));

    assertEquals(mapper.readTree(STORED_SUMMARY), written);
  }
}
