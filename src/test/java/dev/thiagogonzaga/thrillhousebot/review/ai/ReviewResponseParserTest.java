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
import dev.thiagogonzaga.thrillhousebot.config.JsonMappers;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.exc.StreamReadException;

class ReviewResponseParserTest {

  private ReviewResponseParser parser;

  @BeforeEach
  void setUp() {
    parser = new ReviewResponseParser(TestMappers.strict());
  }

  @Test
  void shouldRejectBlankModelResponse() {
    assertThrows(IllegalArgumentException.class, () -> parser.parse("   "));
  }

  @Test
  void shouldRejectNullModelResponse() {
    assertThrows(IllegalArgumentException.class, () -> parser.parse(null));
  }

  /**
   * A prose answer with no JSON fails unchecked, so the live eval's retry ({@code
   * PromptEvalTest.review}) asks again instead of losing the run.
   */
  @Test
  void shouldRejectAProseAnswerWithAnUncheckedException() {
    assertThrows(
        IllegalArgumentException.class,
        () -> parser.parse("I reviewed the change and it looks correct; nothing to report."));
  }

  @Test
  void shouldHandleUnterminatedOrInlineFences() {
    // Opening fence without a closing one: fence stripping is skipped, noise stripping applies
    assertEquals(
        "{\"findings\":[]}", ReviewResponseParser.extractJson("```json\n{\"findings\":[]}"));
    // Fence with no newline at all: nothing is stripped before the JSON start
    assertEquals(
        "{\"findings\":[]}```", ReviewResponseParser.extractJson("```{\"findings\":[]}```"));
  }

  @Test
  void shouldRejectInvalidJson() {
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> parser.parse("{not-json"));
    assertTrue(ex.getMessage().contains("not valid review JSON"));
  }

  @Test
  void shouldParseValidJsonPayload() {
    var response = parser.parse("{\"findings\":[],\"previous_findings_status\":[]}");

    assertNotNull(response);
    assertTrue(response.findings().isEmpty());
  }

  @Test
  void shouldParseSuggestedLabelsFromSummary() {
    var response =
        parser.parse(
            "{\"findings\":[],\"summary\":{\"total_findings\":0,"
                + "\"suggested_labels\":[\"bug\",\"area/api\"]}}");

    assertNotNull(response.summary());
    assertEquals(java.util.List.of("bug", "area/api"), response.summary().suggestedLabels());
  }

  @Test
  void shouldDefaultSuggestedLabelsToEmptyWhenAbsent() {
    var response = parser.parse("{\"findings\":[],\"summary\":{\"total_findings\":0}}");

    assertNotNull(response.summary());
    assertTrue(response.summary().suggestedLabels().isEmpty());
  }

  @Test
  void shouldFilterNullElementsFromSummaryLabelArrays() {
    // A null element inside a best-effort label/gap array must not crash the review.
    var response =
        parser.parse(
            "{\"findings\":[],\"summary\":{\"total_findings\":0,"
                + "\"suggested_labels\":[\"bug\",null,\"area/api\"],"
                + "\"description_gaps\":[null,\"missing tests\"]}}");

    assertNotNull(response.summary());
    assertEquals(java.util.List.of("bug", "area/api"), response.summary().suggestedLabels());
    assertEquals(java.util.List.of("missing tests"), response.summary().descriptionGaps());
  }

  @Test
  void shouldParseFindingConfidence() {
    var response =
        parser.parse(
            """
            {"findings": [{"risk": "critical", "confidence": "medium", "file": "f",
            "line": 1, "title": "t", "description": "d"}]}
            """);

    assertEquals("medium", response.findings().get(0).confidence());
  }

  @Test
  void shouldLeaveConfidenceNullWhenOmitted() {
    var response =
        parser.parse(
            """
            {"findings": [{"risk": "high", "file": "f", "line": 1, "title": "t",
            "description": "d"}]}
            """);

    assertNull(response.findings().get(0).confidence());
  }

  /** A key no finding number can be, such as one of eleven digits, is read and names no finding. */
  @Test
  void shouldReadAStatusMapKeyTooLongToBeAFindingNumber() {
    var response =
        parser.parse(
            """
            {"findings": [], "previous_findings_status": {
              "finding_99999999999": "resolved",
              "finding_123456789": "unresolved",
              "9-9-9-9-9-9-9-9-9-9": "resolved"
            }}
            """);

    assertEquals(3, response.previousFindingsStatus().size());
    assertEquals(0, response.previousFindingsStatus().get(0).id());
    assertEquals("resolved", response.previousFindingsStatus().get(0).status());
    assertEquals(123456789, response.previousFindingsStatus().get(1).id());
    assertEquals(0, response.previousFindingsStatus().get(2).id());
  }

  @Test
  void shouldNormalizeStatusMapKeyedByFindingId() {
    var response =
        parser.parse(
            """
            {"findings": [], "previous_findings_status": {
              "1": "resolved",
              "finding_2": {"status": "unresolved", "note": "still there"}
            }}
            """);

    assertEquals(2, response.previousFindingsStatus().size());
    assertEquals(1, response.previousFindingsStatus().get(0).id());
    assertEquals("resolved", response.previousFindingsStatus().get(0).status());
    assertEquals(2, response.previousFindingsStatus().get(1).id());
    assertEquals("unresolved", response.previousFindingsStatus().get(1).status());
    assertEquals("still there", response.previousFindingsStatus().get(1).note());
  }

  @Test
  void shouldNormalizeBareSingleStatusObject() {
    var response =
        parser.parse(
            """
            {"findings": [], "previous_findings_status":
              {"id": 3, "status": "justified", "note": "intentional"}}
            """);

    assertEquals(1, response.previousFindingsStatus().size());
    assertEquals(3, response.previousFindingsStatus().get(0).id());
    assertEquals("justified", response.previousFindingsStatus().get(0).status());
  }

  @Test
  void shouldNormalizeEmptyObjectAndNonObjectStatusesToEmptyList() {
    assertTrue(
        parser
            .parse("{\"findings\": [], \"previous_findings_status\": {}}")
            .previousFindingsStatus()
            .isEmpty());
    assertTrue(
        parser
            .parse("{\"findings\": [], \"previous_findings_status\": \"none\"}")
            .previousFindingsStatus()
            .isEmpty());
  }

  @Test
  void shouldHandleStatusEdgeShapes() {
    var response =
        parser.parse(
            """
            {"findings": [], "previous_findings_status": {
              "3": {"id": 9, "status": "resolved"},
              "no-digits": "unresolved"
            }}
            """);

    // An explicit id inside the value wins over the map key; keys without digits map to id 0
    assertEquals(9, response.previousFindingsStatus().get(0).id());
    assertEquals(0, response.previousFindingsStatus().get(1).id());
  }

  @Test
  void shouldTreatExplicitNullStatusesAsAbsent() {
    var response = parser.parse("{\"findings\": [], \"previous_findings_status\": null}");

    assertTrue(response.previousFindingsStatus().isEmpty());
  }

  @Test
  void shouldRejectNonObjectRootPayload() {
    assertThrows(IllegalArgumentException.class, () -> parser.parse("[1, 2, 3]"));
  }

  @Test
  void shouldKeepWellFormedStatusArrayUnchanged() {
    var response =
        parser.parse(
            """
            {"findings": [], "previous_findings_status":
              [{"id": 1, "status": "resolved", "note": "ok"}]}
            """);

    assertEquals(1, response.previousFindingsStatus().size());
    assertEquals(1, response.previousFindingsStatus().get(0).id());
  }

  @Test
  void shouldExtractJsonFromMarkdownFence() {
    String json = ReviewResponseParser.extractJson("```json\n{\"findings\":[]}\n```");
    assertEquals("{\"findings\":[]}", json);
  }

  @Test
  void shouldYieldEmptyExtractionForAnAbsentBody() {
    // #534: a model can return no content at all (a reasoning model that spent its whole output
    // budget on reasoning tokens). Every caller treats "no response" as its own soft failure, so
    // the extraction must not turn it into a NullPointerException inside the strip.
    assertEquals("", ReviewResponseParser.extractJson(null));
  }

  @Test
  void shouldStripLeadingNoiseBeforeJsonObject() {
    String json = ReviewResponseParser.extractJson("Here is the payload: {\"findings\":[]}");
    assertEquals("{\"findings\":[]}", json);
  }

  @Test
  void shouldStripLeadingNoiseBeforeJsonArrayWhenNoObjectPresent() {
    String json = ReviewResponseParser.extractJson("Here is the list: [1, 2, 3]");
    assertEquals("[1, 2, 3]", json);
  }

  @Test
  void shouldParsePayloadWithRawControlCharsInsideStringValue() {
    // Models sometimes emit a literal tab/newline inside a code-bearing field (escaping \n but not
    // the tab); strict JSON would reject the whole response and force a full-cost retry.
    var raw =
        "{\"findings\": [{\"risk\": \"low\", \"confidence\": \"low\", \"file\": \"f\","
            + " \"line\": 1, \"title\": \"t\", \"description\": \"line1\tline2\nline3\"}]}";

    var response = parser.parse(raw);

    assertEquals(1, response.findings().size());
    assertTrue(response.findings().get(0).description().contains("line2"));
  }

  @Test
  void shouldEscapeRawControlCharsInsideStringLiterals() {
    assertEquals("{\"d\":\"a\\tb\\nc\"}", ReviewResponseParser.extractJson("{\"d\":\"a\tb\nc\"}"));
  }

  @Test
  void shouldEscapeEveryControlCharForm() {
    // carriage-return, backspace, form-feed and an arbitrary control char cover every arm.
    var input = "{\"d\":\"" + (char) 0x0d + (char) 0x08 + (char) 0x0c + (char) 0x01 + "\"}";
    assertEquals("{\"d\":\"\\r\\b\\f\\u0001\"}", ReviewResponseParser.extractJson(input));
  }

  @Test
  void shouldLeaveControlCharsOutsideStringsUntouched() {
    // A newline between tokens is valid JSON whitespace, not inside a string — leave it alone.
    var in = "{\n\"findings\":[]\n}";
    assertEquals(in, ReviewResponseParser.extractJson(in));
  }

  @Test
  void shouldNotDoubleEscapeAlreadyEscapedSequences() {
    // \n, \" and \\ are already valid escapes and must pass through unchanged.
    var in = "{\"d\":\"a\\nb\\\"c\\\\d\"}";
    assertEquals(in, ReviewResponseParser.extractJson(in));
  }

  @Test
  void shouldPassThroughALiteralNullDescriptionGaps() {
    // A model may emit "description_gaps": null rather than omitting the field. The normalizer
    // must leave it alone (the Summary constructor already drops nulls), not wrap it in an array.
    var response =
        parser.parse(
            """
            {"findings": [],
             "summary": {"total_findings": 0, "critical": 0, "high": 0, "medium": 0, "low": 0,
               "overall_assessment": "fine", "pr_purpose": "p", "description_gaps": null}}
            """);

    assertNotNull(response.summary());
    assertEquals(java.util.List.of(), response.summary().descriptionGaps());
  }

  @Test
  void shouldSkipANonTextualClaimWhenFlatteningAGapObject() {
    // The "claim"-first ordering guard must not blow up (or emit "42") when a model puts a
    // non-string value under "claim" — the remaining string-valued fields still carry the gap.
    var response =
        parser.parse(
            """
            {"findings": [],
             "summary": {"total_findings": 0, "critical": 0, "high": 0, "medium": 0, "low": 0,
               "overall_assessment": "fine", "pr_purpose": "p",
               "description_gaps": [{"claim": 42, "code": "the stated cap is never sent"}]}}
            """);

    assertNotNull(response.summary());
    assertEquals(
        java.util.List.of("the stated cap is never sent"), response.summary().descriptionGaps());
  }

  @Test
  void shouldFlattenObjectDescriptionGapsToStrings() {
    // The exact production shape from issue #508: deepseek-v4-flash emitted description_gaps
    // elements as {"claim": …, "code": …} objects instead of the strings the schema asks for,
    // failing the whole (paid) review 5/5 times.
    var response =
        parser.parse(
            """
            {"findings": [{"risk": "low", "confidence": "low", "file": "f", "line": 1,
              "title": "t", "description": "d"}],
             "previous_findings_status": [{"id": 1, "status": "resolved", "note": "ok"}],
             "summary": {"total_findings": 1, "critical": 0, "high": 0, "medium": 0, "low": 1,
               "overall_assessment": "fine", "pr_purpose": "purpose",
               "description_gaps": [{"claim": "Additional Notes: 'no max_tokens is sent'",
                                     "code": "maxTokens is always set"}]}}
            """);

    assertEquals(1, response.findings().size());
    assertEquals(1, response.previousFindingsStatus().size());
    assertNotNull(response.summary());
    assertEquals(
        java.util.List.of("Additional Notes: 'no max_tokens is sent': maxTokens is always set"),
        response.summary().descriptionGaps());
    // Nothing else about the summary changed
    assertEquals(1, response.summary().totalFindings());
    assertEquals("fine", response.summary().overallAssessment());
    assertEquals("purpose", response.summary().prPurpose());
  }

  @Test
  void shouldFlattenGapObjectFieldsWithClaimFirstRegardlessOfEmissionOrder() {
    var response =
        parser.parse(
            """
            {"findings": [], "summary": {"total_findings": 0,
              "description_gaps": [{"code": "the code", "claim": "the claim"}]}}
            """);

    assertEquals(java.util.List.of("the claim: the code"), response.summary().descriptionGaps());
  }

  @Test
  void shouldFlattenMixedGapElementShapes() {
    // Non-string scalars flatten via asText(); arrays and objects without string-valued
    // fields degrade to their JSON text; plain strings pass through unchanged.
    var response =
        parser.parse(
            """
            {"findings": [], "summary": {"total_findings": 0,
              "description_gaps": ["already a string", 42, ["a", "b"], {"n": 7}]}}
            """);

    assertEquals(
        java.util.List.of("already a string", "42", "[\"a\",\"b\"]", "{\"n\":7}"),
        response.summary().descriptionGaps());
  }

  @Test
  void shouldWrapSingleObjectDescriptionGaps() {
    var response =
        parser.parse(
            """
            {"findings": [], "summary": {"total_findings": 0,
              "description_gaps": {"claim": "c1", "code": "c2"}}}
            """);

    assertEquals(java.util.List.of("c1: c2"), response.summary().descriptionGaps());
  }

  @Test
  void shouldWrapBareStringDescriptionGaps() {
    var response =
        parser.parse(
            """
            {"findings": [], "summary": {"total_findings": 0,
              "description_gaps": "just one gap"}}
            """);

    assertEquals(java.util.List.of("just one gap"), response.summary().descriptionGaps());
  }

  @Test
  void shouldReadAddressedGapsInEveryShapeWithoutLosingTheSummary() {
    // #923: a mis-shaped addressed_gaps would fail the summary's schema mapping and discard the
    // whole summary — the purpose and the gaps with it — so it is normalized like description_gaps.
    var response =
        parser.parseSummary(
            """
            {"summary": {"total_findings": 0, "pr_purpose": "p",
              "description_gaps": ["a new gap"],
              "addressed_gaps": ["G1: the doc now covers it", 2, {"id": "G3", "why": "fixed"}]}}
            """);

    assertEquals("p", response.summary().prPurpose());
    assertEquals(
        java.util.List.of("G1: the doc now covers it", "2", "G3: fixed"),
        response.summary().addressedGaps());
    var single =
        parser.parseSummary(
            """
            {"summary": {"total_findings": 0, "addressed_gaps": "G2"}}
            """);
    assertEquals(java.util.List.of("G2"), single.summary().addressedGaps());
    var absent = parser.parseSummary("{\"summary\": {\"total_findings\": 0}}");
    assertEquals(java.util.List.of(), absent.summary().addressedGaps());
  }

  @Test
  void aSummaryWithoutItsListFieldsReadsThemAsEmpty() {
    // The summary eval walks file_summaries and description_gaps without a null check; an answer
    // that omits them or writes null must still leave empty lists (the Summary constructor).
    var omitted =
        parser.parseSummary("{\"summary\": {\"total_findings\": 0, \"pr_purpose\": \"p\"}}");
    var nulls =
        parser.parseSummary(
            """
            {"summary": {"total_findings": 0, "file_summaries": null, "description_gaps": null}}
            """);

    for (var summary : java.util.List.of(omitted.summary(), nulls.summary())) {
      assertEquals(java.util.List.of(), summary.fileSummaries());
      assertEquals(java.util.List.of(), summary.descriptionGaps());
    }
  }

  @Test
  void shouldStripEchoedCarriedGapLabelsFromDescriptionGapsButNotFromAddressedGaps() {
    // #970: the carried gaps are shown to the call as "G1: …"; an echo of the label in
    // description_gaps reached the posted summary, while addressed_gaps is where it belongs.
    var response =
        parser.parseSummary(
            """
            {"summary": {"total_findings": 0, "pr_purpose": "p",
              "description_gaps": ["G1: Linked issue #119: beds — no check", "G1",
                "Gateway retries are unbounded"],
              "addressed_gaps": ["G2: the doc now covers it"]}}
            """);

    assertEquals(
        java.util.List.of("Linked issue #119: beds — no check", "Gateway retries are unbounded"),
        response.summary().descriptionGaps());
    assertEquals(
        java.util.List.of("G2: the doc now covers it"), response.summary().addressedGaps());
  }

  @Test
  void shouldSalvageFindingsWhenSummaryStillDoesNotMap() {
    // A mapping failure confined to the summary must not discard findings that mapped
    // cleanly — the summary degrades to null (every consumer null-guards it).
    var response =
        parser.parse(
            """
            {"findings": [{"risk": "high", "confidence": "high", "file": "f", "line": 2,
              "title": "t", "description": "d"}],
             "previous_findings_status": [{"id": 4, "status": "unresolved", "note": "n"}],
             "summary": {"overall_assessment": {"oops": "an object"}}}
            """);

    // A mis-shaped count no longer reaches this salvage (#944); a mis-shaped text field still does.
    assertEquals(1, response.findings().size());
    assertEquals("high", response.findings().get(0).risk());
    assertEquals(1, response.previousFindingsStatus().size());
    assertEquals(4, response.previousFindingsStatus().get(0).id());
    assertNull(response.summary());
  }

  @Test
  void shouldReportSchemaPathWhenMappingFailsOutsideSummary() {
    // Valid JSON whose failure is NOT confined to the summary is a schema mismatch, not a
    // parse failure — the message must say so and name the failing path.
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                parser.parse(
                    """
                    {"findings": [{"risk": "low", "file": "f", "line": {"bad": true},
                      "title": "t", "description": "d"}]}
                    """));

    assertTrue(ex.getMessage().contains("did not match the review schema"), ex.getMessage());
    assertTrue(ex.getMessage().contains("findings"), ex.getMessage());
    assertFalse(ex.getMessage().contains("not valid review JSON"));
  }

  @Test
  void shouldNameTheFieldWhoseNumberIsOutOfRange() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                parser.parse(
                    """
                    {"findings": [{"risk": "low", "file": "f", "line": 99999999999,
                      "title": "t", "description": "d"}]}
                    """));

    assertEquals(
        "Model response was valid JSON but did not match the review schema at "
            + ReviewResponse.class.getName()
            + "[\"findings\"]->java.util.ArrayList[0]->"
            + ReviewResponse.Finding.class.getName()
            + "[\"line\"]",
        ex.getMessage());
  }

  @Test
  void shouldReadAnAnswerNestedAThousandLevelsDeep() {
    // The root object is the first level. Prose ahead of the answer sends it through the probe.
    var deep = "[".repeat(999) + "]".repeat(999);

    var parsed =
        parser.parse(
            "The review:\n{\"findings\": [], \"linked_issue_criteria\": "
                + deep
                + ", \"summary\": null}\nDone.");

    assertEquals(List.of(), parsed.findings());
  }

  @Test
  void shouldWriteADeeplyNestedGapBackAsItsJsonText() {
    // The root, the summary and the gap list are the first three levels.
    var gap = "[".repeat(997) + "]".repeat(997);

    var parsed =
        parser.parse("{\"findings\": [], \"summary\": {\"description_gaps\": [" + gap + "]}}");

    assertEquals(List.of(gap), parsed.summary().descriptionGaps());
  }

  @Test
  void shouldNotSalvageWhenFailureIsOutsideSummaryEvenIfSummaryPresent() {
    // Findings themselves are broken: dropping the summary cannot save the mapping, so the
    // original schema-mismatch error must surface instead of a silently degraded response.
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                parser.parse(
                    """
                    {"findings": [{"risk": "low", "file": "f", "line": {"bad": true},
                      "title": "t", "description": "d"}],
                     "summary": {"total_findings": 0}}
                    """));

    assertTrue(ex.getMessage().contains("did not match the review schema"), ex.getMessage());
  }

  @Test
  void shouldKeepParseFailureMessageForNonDatabindProcessingErrors() {
    // Defensive fallback: a JacksonException that is not a databind failure keeps the
    // parse-failure message.
    var ex = ReviewResponseParser.schemaMismatch(new StreamReadException(null, "stream broke"));

    assertTrue(ex.getMessage().contains("not valid review JSON"), ex.getMessage());
  }

  @Test
  void shouldStillRejectInvalidJsonWithParseFailureMessage() {
    // Guard: a true parse failure keeps the existing message, distinct from schema mismatch.
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> parser.parse("{\"findings\": [truncat"));
    assertTrue(ex.getMessage().contains("not valid review JSON"), ex.getMessage());
    assertFalse(ex.getMessage().contains("did not match the review schema"));
  }

  /**
   * The injected production mapper is Quarkus's, which ignores unknown properties. That is what
   * makes a mis-keyed file_summaries entry silent: it maps to a FileSummary with a null path, which
   * the walkthrough renderer then skips without a word (#536).
   */
  private static ReviewResponseParser lenientParser() {
    return new ReviewResponseParser(JsonMappers.create());
  }

  @Test
  void shouldRecoverFileSummariesKeyedFileAndDescription() {
    var response =
        lenientParser()
            .parse(
                """
                {"findings": [],
                 "summary": {"total_findings": 0, "pr_purpose": "p",
                   "file_summaries": [{"file": "src/A.java", "description": "adds a guard"},
                                      {"filename": "src/B.java", "note": "new cache"}]}}
                """);

    var summaries = response.summary().fileSummaries();
    assertEquals(2, summaries.size(), summaries.toString());
    assertEquals("src/A.java", summaries.get(0).path());
    assertEquals("adds a guard", summaries.get(0).summary());
    assertEquals("src/B.java", summaries.get(1).path());
    assertEquals("new cache", summaries.get(1).summary());
  }

  @Test
  void shouldRecoverFileSummariesEmittedAsAMapKeyedByPath() {
    var response =
        parser.parse(
            """
            {"findings": [],
             "summary": {"total_findings": 0, "pr_purpose": "p",
               "file_summaries": {"src/A.java": "adds a guard",
                                  "src/B.java": {"summary": "new cache"}}}}
            """);

    var summaries = response.summary().fileSummaries();
    assertEquals(2, summaries.size(), summaries.toString());
    assertEquals("src/A.java", summaries.get(0).path());
    assertEquals("adds a guard", summaries.get(0).summary());
    assertEquals("src/B.java", summaries.get(1).path());
    assertEquals("new cache", summaries.get(1).summary());
    // The rest of the summary survives the rewrite
    assertEquals("p", response.summary().prPurpose());
  }

  @Test
  void shouldRecoverFileSummariesEmittedAsPathColonSummaryStrings() {
    var response =
        parser.parse(
            """
            {"findings": [],
             "summary": {"total_findings": 0,
               "file_summaries": ["src/A.java: adds a guard", "no separator here"]}}
            """);

    var summaries = response.summary().fileSummaries();
    assertEquals(1, summaries.size(), summaries.toString());
    assertEquals("src/A.java", summaries.get(0).path());
    assertEquals("adds a guard", summaries.get(0).summary());
  }

  @Test
  void shouldWrapASingleFileSummaryObjectEmittedWhereTheArrayBelongs() {
    var response =
        parser.parse(
            """
            {"findings": [],
             "summary": {"total_findings": 0,
               "file_summaries": {"path": "src/A.java", "summary": "adds a guard"}}}
            """);

    var summaries = response.summary().fileSummaries();
    assertEquals(1, summaries.size(), summaries.toString());
    assertEquals("src/A.java", summaries.get(0).path());
    assertEquals("adds a guard", summaries.get(0).summary());
  }

  @Test
  void shouldDropHalfEntriesButKeepTheUsableOnesAndTheSummary() {
    // Every way half an entry can arrive: no path, no summary, not an object at all, a blank path,
    // a non-textual path key ahead of a usable one, and a blank summary.
    var response =
        lenientParser()
            .parse(
                """
                {"findings": [],
                 "summary": {"total_findings": 0, "pr_purpose": "p",
                   "file_summaries": [{"summary": "no path"}, {"path": "src/A.java"}, 7,
                                      {"file": "   ", "description": "blank path"},
                                      {"file": 12, "filename": "src/B.java", "note": "kept"},
                                      {"path": "src/C.java", "summary": "  "}]}}
                """);

    var summaries = response.summary().fileSummaries();
    assertEquals(1, summaries.size(), summaries.toString());
    assertEquals("src/B.java", summaries.get(0).path());
    assertEquals("kept", summaries.get(0).summary());
    assertEquals("p", response.summary().prPurpose());
  }

  @Test
  void shouldRewriteAnArrayWhoseFirstEntryBreaksTheSchemaInAnyWay() {
    // The conformance check short-circuits on the first offender, so each way an entry can fail it
    // has to lead its own payload.
    for (String entries :
        new String[] {"7", "{\"summary\": \"x\"}", "{\"path\": \"src/A.java\", \"summary\": 7}"}) {
      var response =
          lenientParser()
              .parse(
                  "{\"findings\":[],\"summary\":{\"total_findings\":0,\"pr_purpose\":\"p\","
                      + "\"file_summaries\":["
                      + entries
                      + "]}}");

      assertNotNull(response.summary(), entries);
      assertTrue(response.summary().fileSummaries().isEmpty(), entries);
    }
  }

  @Test
  void shouldKeepTheSummaryWhenFileSummariesIsAScalar() {
    // Without normalization this fails schema mapping, and the salvage drops the WHOLE summary.
    var response =
        parser.parse(
            """
            {"findings": [],
             "summary": {"total_findings": 0, "pr_purpose": "p", "overall_assessment": "ok",
               "file_summaries": "nothing worth calling out"}}
            """);

    assertNotNull(response.summary(), "the summary object must survive a mis-shaped field");
    assertEquals("p", response.summary().prPurpose());
    assertTrue(response.summary().fileSummaries().isEmpty());
  }

  @Test
  void fileSummariesWrittenAsAJsonStringAreReadAsTheJsonTheyHold() {
    // #1079, react ThrillhouseBot-test#273: the field "arrived as STRING".
    var array =
        parser.parseSummary(
            """
            {"summary": {"pr_purpose": "p",
              "file_summaries": "[{\\"path\\": \\"a.py\\", \\"summary\\": \\"adds X\\"}]"}}
            """);
    assertEquals(
        List.of(new ReviewResponse.FileSummary("a.py", "adds X")), array.summary().fileSummaries());

    var map =
        parser.parseSummary(
            """
            {"summary": {"file_summaries": " {\\"a.py\\": \\"adds X\\", \\"b.py\\": \\"adds Y\\"}"}}
            """);
    assertEquals(
        List.of(
            new ReviewResponse.FileSummary("a.py", "adds X"),
            new ReviewResponse.FileSummary("b.py", "adds Y")),
        map.summary().fileSummaries());
  }

  @Test
  void aFileSummariesStringThatIsNotJsonRecoversNothing() {
    for (var text : List.of("[not json", "{\\\"a.py\\\": ", "\\\"just a string\\\"", "42")) {
      var response =
          parser.parseSummary(
              "{\"summary\": {\"pr_purpose\": \"p\", \"file_summaries\": \"" + text + "\"}}");
      assertTrue(response.summary().fileSummaries().isEmpty(), text);
      assertEquals("p", response.summary().prPurpose(), text);
    }
  }

  @Test
  void unreadFileSummariesIsTheStringTheParserReadNoEntryFrom() {
    assertEquals(
        Optional.of("a.py: adds X; b.py: adds Y"),
        parser.unreadFileSummaries(
            "{\"summary\": {\"file_summaries\": \"a.py: adds X; b.py: adds Y\"}}"));
    // The summary's fields written on the root (#850).
    assertEquals(
        Optional.of("a.py: adds X"),
        parser.unreadFileSummaries(
            "Here: {\"pr_purpose\": \"p\", \"file_summaries\": \"a.py: adds X\"}"));
  }

  @Test
  void unreadFileSummariesIsEmptyForEveryOtherAnswer() {
    for (var raw :
        Arrays.asList(
            null,
            " ",
            "not json at all",
            "[{\"risk\": \"low\", \"title\": \"t\"}]",
            "{\"summary\": {\"file_summaries\": [{\"path\": \"a.py\", \"summary\": \"x\"}]}}",
            "{\"summary\": {\"file_summaries\": \"  \"}}",
            "{\"summary\": {\"file_summaries\": \"[{\\\"path\\\": \\\"a.py\\\"}]\"}}",
            "{\"summary\": {\"pr_purpose\": \"p\"}}",
            "{\"findings\": [")) {
      assertEquals(Optional.empty(), parser.unreadFileSummaries(raw), String.valueOf(raw));
    }
  }

  @Test
  void shouldLeaveNullAndConformingFileSummariesUntouched() {
    var withNull =
        parser.parse(
            "{\"findings\":[],\"summary\":{\"total_findings\":0,\"file_summaries\":null}}");
    assertTrue(withNull.summary().fileSummaries().isEmpty());

    var conforming =
        parser.parse(
            "{\"findings\":[],\"summary\":{\"total_findings\":0,\"file_summaries\":"
                + "[{\"path\":\"src/A.java\",\"summary\":\"\"}]}}");
    assertEquals(1, conforming.summary().fileSummaries().size());
    // A conforming-but-blank summary is not rewritten away; the renderer decides how to show it.
    assertEquals("", conforming.summary().fileSummaries().get(0).summary());
  }

  @Test
  void shouldLeaveFullyValidResponseUnchanged() throws Exception {
    var raw =
        """
        {"findings": [{"risk": "medium", "confidence": "high", "file": "src/A.java",
          "line": 12, "title": "t", "description": "d",
          "suggestion_old": "a", "suggestion_new": "b"}],
         "previous_findings_status": [{"id": 2, "status": "justified", "note": "why"}],
         "summary": {"total_findings": 1, "critical": 0, "high": 0, "medium": 1, "low": 0,
           "overall_assessment": "ok", "pr_purpose": "p",
           "description_gaps": ["gap one", "gap two"],
           "suggested_labels": ["bug"],
           "file_summaries": [{"path": "src/A.java", "summary": "changed"}],
           "walkthrough_diagram": "graph TD; A-->B"}}
        """;

    var response = parser.parse(raw);
    var direct = TestMappers.strict().readValue(raw, ReviewResponse.class);

    // Normalization must be a no-op on a conforming response — identical to a plain mapping.
    assertEquals(direct, response);
    assertEquals(java.util.List.of("gap one", "gap two"), response.summary().descriptionGaps());
  }

  /**
   * The production shape from issue #805: prose, then an object carrying the summary and the
   * previous-findings status, then a fenced second object carrying the findings. {@code readTree}
   * reads the first document and ignores everything after it, so the root had no findings node,
   * that read as an empty list, and the pull request was approved with 0 findings.
   */
  @Test
  void shouldReadFindingsFromASecondFencedJsonDocument() {
    var raw =
        """
        When reviewing this kind of PR, I first try to find actual runtime or security bugs.

        {"summary": {"total_findings": 1, "critical": 0, "high": 0, "medium": 0, "low": 1,
          "overall_assessment": "one low", "pr_purpose": "registration",
          "file_summaries": [{"path": "users/views.py", "summary": "adds RegisterView"}]},
         "previous_findings_status": [{"id": 1, "status": "resolved", "note": "ok"}]}
        ```
        ```json
        {
          "findings": [
            {"risk": "low", "confidence": "medium", "file": "users/views.py", "line": 237,
             "title": "RegisterView 500s when two valid emails share a username prefix",
             "description": "the second registration crashes with an IntegrityError"}
          ]
        }
        ```
        """;

    var response = parser.parse(raw);

    assertEquals(1, response.findings().size());
    assertEquals("users/views.py", response.findings().get(0).file());
    assertEquals(237, response.findings().get(0).line());
    assertNotNull(response.summary());
    assertEquals("registration", response.summary().prPurpose());
    assertEquals(1, response.summary().fileSummaries().size());
    assertEquals(1, response.previousFindingsStatus().size());
  }

  @Test
  void shouldReadFindingsFromAnUnfencedSecondDocument() {
    var response =
        parser.parse(
            """
            {"summary": {"total_findings": 1, "pr_purpose": "p"}}

            {"findings": [{"risk": "high", "confidence": "high", "file": "f", "line": 3,
              "title": "t", "description": "d"}]}
            """);

    assertEquals(1, response.findings().size());
    assertEquals("t", response.findings().get(0).title());
    assertEquals("p", response.summary().prPurpose());
  }

  @Test
  void shouldConcatenateFindingsAcrossDocumentsAndKeepTheFirstValueOfAnyOtherField() {
    // Findings append in document order and an identical finding object is kept once; every
    // other top-level field keeps the first non-null value it was given.
    var response =
        parser.parse(
            """
            {"findings": [{"risk": "low", "file": "a", "line": 1, "title": "first",
                           "description": "d"}],
             "summary": {"total_findings": 2, "pr_purpose": "first"}}
            {"findings": [{"risk": "low", "file": "a", "line": 1, "title": "first",
                           "description": "d"},
                          {"risk": "high", "file": "b", "line": 2, "title": "second",
                           "description": "d"}],
             "summary": {"total_findings": 9, "pr_purpose": "later"},
             "previous_findings_status": [{"id": 4, "status": "resolved", "note": "n"}]}
            ```json
            {"findings": [{"risk": "medium", "file": "c", "line": 3, "title": "third",
                           "description": "d"}]}
            ```
            """);

    assertEquals(
        java.util.List.of("first", "second", "third"),
        response.findings().stream().map(ReviewResponse.Finding::title).toList());
    assertEquals("first", response.summary().prPurpose());
    assertEquals(1, response.previousFindingsStatus().size());
    assertEquals(4, response.previousFindingsStatus().get(0).id());
  }

  @Test
  void shouldKeepTheFirstFindingsNodeWhenALaterOneIsNotAnArray() {
    var response =
        parser.parse(
            """
            {"findings": [{"risk": "low", "file": "a", "line": 1, "title": "t",
                           "description": "d"}]}
            {"findings": "none"}
            """);

    assertEquals(1, response.findings().size());
  }

  @Test
  void shouldSkipFenceMarkersWhereverTheyFallBetweenDocuments() {
    // An outer fence, a closing fence on its own line, an opening fence sharing a line with the
    // document it opens, and a closing fence with no newline before it.
    var response =
        parser.parse(
            "```json\n{\"summary\": {\"total_findings\": 0}}\n```\n```json {\"findings\": []}```");

    assertTrue(response.findings().isEmpty());
    assertNotNull(response.summary());
  }

  @Test
  void shouldDiscardTrailingProseThatHoldsNoFurtherDocument() {
    // The document was read whole and a closing sentence carries no findings, so it is discarded
    // (with a warning) rather than failing the response: a format failure is a full-price retry,
    // and a model that habitually signs off would exhaust every retry and fail the review.
    var response = parser.parse("{\"findings\": []}\n\nLet me know if you want more detail.");

    assertTrue(response.findings().isEmpty());
  }

  @Test
  void shouldRejectATruncatedSecondDocument() {
    // A brace after the last document that never closes is a document the parser could not read,
    // which is the one case that must not pass as a clean review.
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> parser.parse("{\"findings\": []}\n{\"findings\": [{\"risk\": \"high\", \"fi"));

    assertTrue(ex.getMessage().contains("not valid review JSON"), ex.getMessage());
  }

  @Test
  void shouldRejectAFurtherDocumentThatDoesNotParse() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> parser.parse("{\"findings\": []}\nsee the {config} block"));

    assertTrue(ex.getMessage().contains("not valid review JSON"), ex.getMessage());
  }

  @Test
  void shouldRejectAResponseWithNoJsonObjectAtAll() {
    assertThrows(IllegalArgumentException.class, () -> parser.parse("```\n```"));
  }

  @Test
  void shouldRejectARootWithoutAFindingsNode() {
    // "no findings node" is a response that never delivered the review; only an explicit empty
    // array is a clean one.
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> parser.parse("{\"summary\": {\"total_findings\": 0}}"));

    assertTrue(ex.getMessage().contains("findings"), ex.getMessage());
  }

  @Test
  void shouldTreatANullFindingsNodeAsMissing() {
    assertThrows(IllegalArgumentException.class, () -> parser.parse("{\"findings\": null}"));
  }

  @Test
  void shouldAcceptAnExplicitlyEmptyFindingsArrayAsACleanReview() {
    var response = parser.parse("{\"findings\": []}");

    assertTrue(response.findings().isEmpty());
    assertNull(response.summary());
  }

  @Test
  void shouldSkipProseAheadOfAFurtherDocumentAsItSkipsProseAheadOfTheFirst() {
    var response =
        parser.parse(
            """
            {"summary": {"total_findings": 1}}
            And the findings, as requested:
            {"findings": [{"risk": "low", "file": "f", "line": 1, "title": "t",
                           "description": "d"}]}
            """);

    assertEquals(1, response.findings().size());
  }

  @Test
  void shouldTolerateAClosingFenceThatEndsTheResponse() {
    // The inline fence extractJson leaves in place (see shouldHandleUnterminatedOrInlineFences).
    assertTrue(parser.parse("{\"findings\": []}```").findings().isEmpty());
  }

  @Test
  void shouldKeepAMisShapedFirstFindingsNodeOverALaterArrayAndFailTheMapping() {
    // First non-null wins even when the later value is the well-formed one: the outcome is the
    // schema mismatch the first document earned, not a silently different merge order.
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                parser.parse(
                    """
                    {"findings": "none"}
                    {"findings": [{"risk": "low", "file": "f", "line": 1, "title": "t",
                                   "description": "d"}]}
                    """));

    assertTrue(ex.getMessage().contains("did not match the review schema"), ex.getMessage());
  }

  @Test
  void shouldFindTheSecondDocumentAfterMultibyteTextInTheFirst() {
    // The document-end index must be a character offset, not a byte one: an accented word, an em
    // dash, a supplementary-plane emoji and CJK text ahead of the second document would each push a
    // byte-based index past the second document's opening brace, and the findings would be skipped
    // silently — the #805 failure again, with no warning.
    var response =
        parser.parse(
            """
            {"summary": {"total_findings": 1, "pr_purpose": "café — réussi 🚀 日本語"}}
            {"findings": [{"risk": "low", "file": "f", "line": 1, "title": "t",
                           "description": "d"}]}
            """);

    assertEquals(1, response.findings().size());
    assertEquals("café — réussi 🚀 日本語", response.summary().prPurpose());
  }

  /**
   * #850, the first production shape: the summary call's object with its {@code summary} wrapper
   * and no {@code findings} key. The pipeline takes only the summary from this call, so the refusal
   * #805 put on the batch lane protects nothing here and cost a full-price retry each time.
   */
  @Test
  void shouldReadASummaryResponseWithNoFindingsNodeOnTheSummaryLane() {
    var response =
        parser.parseSummary(
            """
            {"summary": {"total_findings": 2, "critical": 0, "high": 1, "medium": 1, "low": 0,
              "overall_assessment": "Two issues in the retry path.",
              "pr_purpose": "Retry the upload on a throttled response",
              "description_gaps": [],
              "suggested_labels": ["bug"],
              "file_summaries": [{"path": "src/Upload.java", "summary": "adds the retry"}]},
             "previous_findings_status": [{"id": 1, "status": "resolved", "note": "fixed"}]}
            """);

    assertTrue(response.findings().isEmpty());
    assertNotNull(response.summary());
    assertEquals(2, response.summary().totalFindings());
    assertEquals("Retry the upload on a throttled response", response.summary().prPurpose());
    assertEquals(1, response.summary().fileSummaries().size());
    assertEquals(1, response.previousFindingsStatus().size());
  }

  /**
   * #850, the second production shape and the more common one (24 of 34): every field of the
   * summary written straight onto the root, with no {@code summary} object and no {@code findings}.
   * Every field the record declares is present so a name the fold does not know shows up here, and
   * the {@code file_summaries} entries use the {@code file}/{@code description} keys so the fold is
   * shown to run ahead of the file-summary normalizer.
   */
  @Test
  void shouldFoldSummaryFieldsWrittenOnTheRootIntoTheSummaryOnTheSummaryLane() {
    var response =
        parser.parseSummary(
            """
            {"total_findings": 3, "critical": 1, "high": 1, "medium": 0, "low": 1,
             "overall_assessment": "One critical issue in the token check.",
             "pr_purpose": "Validate webhook signatures before dispatch",
             "description_gaps": [{"claim": "adds tests", "code": "no test changed"}],
             "suggested_labels": ["security"],
             "file_summaries": [{"file": "src/Webhook.java", "description": "checks the HMAC"}],
             "walkthrough_diagram": "graph TD; A-->B"}
            """);

    assertTrue(response.findings().isEmpty());
    assertEquals(
        ReviewResponse.Summary.builder()
            .totalFindings(3)
            .critical(1)
            .high(1)
            .low(1)
            .overallAssessment("One critical issue in the token check.")
            .prPurpose("Validate webhook signatures before dispatch")
            .descriptionGaps(java.util.List.of("adds tests: no test changed"))
            .suggestedLabels(java.util.List.of("security"))
            .fileSummaries(
                java.util.List.of(
                    new ReviewResponse.FileSummary("src/Webhook.java", "checks the HMAC")))
            .walkthroughDiagram("graph TD; A-->B")
            .build(),
        response.summary());
  }

  @Test
  void shouldKeepTheSummaryObjectOverFieldsWrittenBesideItOnTheSummaryLane() {
    // The object is the schema's answer and wins whole; fields beside it are not merged in, so the
    // summary is never assembled from two answers that may disagree. The leftover root fields are
    // ignored the way the application's mapper ignores any unknown property.
    var lenient = new ReviewResponseParser(JsonMappers.create());

    var response =
        lenient.parseSummary(
            """
            {"summary": {"total_findings": 1, "pr_purpose": "from the object"},
             "total_findings": 7, "pr_purpose": "from the root",
             "walkthrough_diagram": "graph TD; X-->Y"}
            """);

    assertEquals(1, response.summary().totalFindings());
    assertEquals("from the object", response.summary().prPurpose());
    assertNull(response.summary().walkthroughDiagram());
  }

  @Test
  void shouldFoldSummaryFieldsOverASummaryThatIsNotAnObjectOnTheSummaryLane() {
    // A textual summary cannot map and would be dropped by the salvage, taking the fields beside
    // it along; the fold replaces it with the object those fields make.
    var response =
        parser.parseSummary(
            """
            {"summary": "Looks fine overall", "total_findings": 0, "pr_purpose": "Bump the parent"}
            """);

    assertEquals("Bump the parent", response.summary().prPurpose());
  }

  @Test
  void shouldKeepAFindingsNodeTheSummaryResponseDidSendOnTheSummaryLane() {
    var response =
        parser.parseSummary(
            """
            {"findings": [{"risk": "low", "file": "f", "line": 1, "title": "t", "description": "d"}],
             "summary": {"total_findings": 1, "pr_purpose": "p"}}
            """);

    assertEquals(1, response.findings().size());
    assertEquals("p", response.summary().prPurpose());
  }

  @Test
  void shouldLeaveASummaryLaneRootWithNoSummaryFieldsWithoutASummary() {
    var response = parser.parseSummary("{\"previous_findings_status\": []}");

    assertTrue(response.findings().isEmpty());
    assertNull(response.summary());
  }

  @Test
  void shouldStillRefuseSummaryFieldsOnTheRootWithNoFindingsOnTheBatchLane() {
    // Neither tolerance reaches a batch: there a root with no findings node may be findings lost.
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> parser.parse("{\"total_findings\": 0, \"overall_assessment\": \"clean\"}"));

    assertEquals(
        "Model response has no findings node; a clean review states \"findings\": []",
        ex.getMessage());
  }

  // --- #894: anchoring on the answer, not on the first bracket in the body ---

  private static final java.util.List<String> KEYS = ReviewResponseParser.REVIEW_ROOT_KEYS;

  /** The answer the production response carried after its deliberation, fenced as it was. */
  private static final String FENCED_ANSWER =
      """
      ```json
      {"findings": [
        {"risk": "low", "confidence": "high", "file": "CreateIntegrationTests.swift", "line": 175,
         "title": "Pull-progress doc comment names a placeholder that is never substituted",
         "description": "the {progress} placeholder is documented but not filled"},
        {"risk": "medium", "confidence": "high", "file": "Sources/Registry.swift", "line": 42,
         "title": "Cache key drops the tag", "description": "two tags of one image collide [sic]"}
       ],
       "previous_findings_status": [{"id": 2, "status": "unresolved", "note": "unchanged"}],
       "summary": {"total_findings": 2, "critical": 0, "high": 0, "medium": 1, "low": 1,
         "overall_assessment": "two issues", "pr_purpose": "report pull progress",
         "file_summaries": [{"path": "Sources/Registry.swift", "summary": "rekeys the cache"}]}}
      ```
      """;

  @Test
  void shouldParseTheAnswerAfterAProductionSizedDeliberationFullOfBracketsAndFences() {
    // #894: the first '[' of this body is a "[LOW]" tag in prose, its first '{' a placeholder in
    // prose, and fenced swift, diff and json excerpts sit between them and the answer. The
    // first-bracket anchor failed the whole parse on "[LOW]" and paid a full-price retry.
    var deliberation =
        DeliberationFixture.deliberation(DeliberationFixture.PRODUCTION_DELIBERATION_CHARS);
    var raw = deliberation + FENCED_ANSWER;
    assertTrue(raw.indexOf('[') < 300, "the first bracket is a severity tag near the start");
    assertTrue(raw.contains("```swift") && raw.contains("```diff"));

    var response = parser.parse(raw);

    assertEquals(
        java.util.List.of("CreateIntegrationTests.swift", "Sources/Registry.swift"),
        response.findings().stream().map(ReviewResponse.Finding::file).toList());
    assertEquals(1, response.previousFindingsStatus().size());
    assertEquals("report pull progress", response.summary().prPurpose());
    assertTrue(
        ReviewResponseParser.extractJson(raw, KEYS).startsWith("{\"findings\": ["),
        "the extraction starts at the answer, not in the deliberation");
  }

  @Test
  void shouldStillReadEveryDocumentOfASplitResponseAfterDeliberation() {
    // #805's split survives the new anchor: the first contract-keyed object is the first document,
    // and the fenced findings document after it is merged in as before.
    var raw =
        DeliberationFixture.deliberation(20_000)
            + """
            {"summary": {"total_findings": 1, "pr_purpose": "split"},
             "previous_findings_status": [{"id": 1, "status": "resolved", "note": "ok"}]}
            ```json
            {"findings": [{"risk": "low", "confidence": "high", "file": "f", "line": 1,
                           "title": "t", "description": "d"}]}
            ```
            """;

    var response = parser.parse(raw);

    assertEquals(1, response.findings().size());
    assertEquals("split", response.summary().prPurpose());
    assertEquals(1, response.previousFindingsStatus().size());
  }

  @Test
  void shouldKeepARootThatEnclosesAContractKeyedObject() {
    // A root whose first key is not a contract key but which holds an object opening on one: the
    // first-bracket rule read the whole root, and so must the anchor. The raw tab inside a string
    // must not make the enclosure probe fail.
    var raw =
        "Here it is: {\"analysis\": {\"summary\": {\"pr_purpose\": \"a\tb\"}},"
            + " \"findings\": []}";

    assertEquals(
        "{\"analysis\": {\"summary\": {\"pr_purpose\": \"a\\tb\"}}, \"findings\": []}",
        ReviewResponseParser.extractJson(raw, KEYS));
  }

  @Test
  void shouldAnchorPastAnEarlierCompleteObjectThatDoesNotEncloseTheAnswer() {
    var raw = "The config is {\"retries\": 3}; the review:\n{\"findings\": []}";

    assertEquals("{\"findings\": []}", ReviewResponseParser.extractJson(raw, KEYS));
    assertTrue(parser.parse(raw).findings().isEmpty());
  }

  @Test
  void shouldNotTakeAFileSummaryEntryWithAStringSummaryForTheRoot() {
    // An entry written {"summary": "...", ...} opens on a root key, but the unwrapped root (#850)
    // encloses it, so the root is what is read.
    var response =
        parser.parseSummary(
            """
            {"pr_purpose": "p",
             "file_summaries": [{"summary": "rekeys the cache", "path": "Registry.swift"}]}
            """);

    assertEquals("p", response.summary().prPurpose());
    assertEquals("Registry.swift", response.summary().fileSummaries().get(0).path());
  }

  @Test
  void shouldFallBackToTheFirstBracketWhenNoObjectOpensOnARootKey() {
    for (var raw :
        java.util.List.of(
            "Here is the list: [1, 2, 3]", "```json\n{\"verdicts\": []}\n```", "no json at all")) {
      assertEquals(
          ReviewResponseParser.extractJson(raw), ReviewResponseParser.extractJson(raw, KEYS));
    }
    assertEquals("", ReviewResponseParser.extractJson(null, KEYS));
  }

  @Test
  void shouldCutTheClosingFenceOfAResponseWrappedWholeInOne() {
    // Prose after the closing fence is not read as a further document, as before #894.
    var raw = "```json\n{\"findings\": []}\n```\nSee the {config} block.";

    assertEquals("{\"findings\": []}", ReviewResponseParser.extractJson(raw, KEYS));
    assertTrue(parser.parse(raw).findings().isEmpty());
  }

  @Test
  void shouldNotCutAtTheLastFenceWhenTheBodyOpensOnAnExcerpt() {
    // A cut response opening on a quoted excerpt: its last marker is the answer's opening fence,
    // and cutting there, as the whole-fence strip does, would drop the answer.
    var cut = "```swift\nfunc a() {}\n```\nNow the answer:\n```json\n{\"findings\": [";
    assertEquals("{\"findings\": [", ReviewResponseParser.extractJson(cut, KEYS));
    // Closed, the answer's fence stays for readDocuments to skip, rather than being cut.
    var closed = "```swift\nlet x = 1\n```\n{\"findings\": []}\n```";
    assertEquals("{\"findings\": []}\n```", ReviewResponseParser.extractJson(closed, KEYS));
    assertTrue(parser.parse(closed).findings().isEmpty());
  }

  @Test
  void shouldNotTakeAPreviousRoundsAnswerQuotedInTheDeliberationForTheAnswer() {
    // A recap of an earlier round, written as contract-shaped JSON, opens on "findings" too. The
    // deliberation after it holds braces that do not parse, so it is not the tail of the body, and
    // its findings must not be published again beside this round's.
    var previous =
        "{\"findings\": [{\"risk\": \"high\", \"confidence\": \"high\", \"file\": \"Old.swift\","
            + " \"line\": 9, \"title\": \"stale\", \"description\": \"from round 1\"}]}";
    var raw =
        DeliberationFixture.deliberationQuotingAPreviousAnswer(40_000, previous) + FENCED_ANSWER;

    var response = parser.parse(raw);

    assertEquals(
        java.util.List.of("CreateIntegrationTests.swift", "Sources/Registry.swift"),
        response.findings().stream().map(ReviewResponse.Finding::file).toList());
  }

  @Test
  void shouldFallBackToTheFirstRootKeyedObjectWhenNoObjectReadsToTheEnd() {
    // The answer is followed by a brace that does not parse, so nothing reads to the end: the
    // anchor is the first root-keyed object and readDocuments raises its usual error. The second
    // candidate joins the first one's broken run and is not walked again.
    var raw = "Notes [x]. {\"findings\": []} {\"a\": 1} {bad}";
    assertEquals(
        "{\"findings\": []} {\"a\": 1} {bad}", ReviewResponseParser.extractJson(raw, KEYS));
    assertThrows(IllegalArgumentException.class, () -> parser.parse(raw));
    // A cut object that holds no root key is not the answer either.
    var cutExcerpt = "[x] {\"findings\": []} {bad} {\"other\": [1,";
    assertEquals(
        "{\"findings\": []} {bad} {\"other\": [1,",
        ReviewResponseParser.extractJson(cutExcerpt, KEYS));
  }

  @Test
  void shouldAnchorOnTheFirstDocumentOfASplitAnswerCutInItsSecond() {
    var raw = "[LOW] {x}\n{\"summary\": {\"pr_purpose\": \"p\"}}\n```json\n{\"findings\": [1,";

    assertEquals(
        "{\"summary\": {\"pr_purpose\": \"p\"}}\n```json\n{\"findings\": [1,",
        ReviewResponseParser.extractJson(raw, KEYS));
  }

  @Test
  void shouldTreatACutInsideALiteralOrAfterACommaAsTheEndOfTheAnswer() {
    // Jackson reports these cuts as plain parse errors, not as an end of input: after a comma at
    // the error's own location, inside a literal at the literal's start. Both are the answer cut,
    // not a broken excerpt, so a recap earlier in the body must not be preferred to them.
    var recap = "[x] {\"findings\": []} then {bad}\n";
    for (var cut :
        java.util.List.of(
            "{\"findings\": [{\"risk\": nul",
            "{\"findings\": [{\"ok\": tr",
            "{\"findings\": [{\"ok\": fals",
            "{\"findings\": [1,")) {
      assertEquals(cut, ReviewResponseParser.extractJson(recap + cut, KEYS), cut);
    }
  }

  @Test
  void shouldNotTreatAFailureWithoutAParseLocationAsACut() {
    var chars = "{\"a\"".toCharArray();
    assertEquals(
        7, ReviewResponseParser.failureOffset(new StreamReadException(null, "no location"), 7));
    assertFalse(
        ReviewResponseParser.endsAtTheCut(new StreamReadException(null, "no location"), chars, 0));
  }

  /**
   * An excerpt quoted in the deliberation that opens {@code depth} nested objects — each a
   * candidate, each carrying a string with escaped quotes and a backslash and a closed array and
   * object of its own — and then a long array, and never closes any of them.
   */
  private static String unclosedExcerpt(int depth, int arrayLength) {
    return ("{\"name\": \"a \\\"quoted\\\" \\\\ name\", \"tags\": [\"x\"],"
                + " \"meta\": {\"k\": 1}, \"layer\": ")
            .repeat(depth)
        + "{\"blobs\": ["
        + "1, ".repeat(arrayLength);
  }

  @Test
  void shouldFindTheAnswerPastALargeUnclosedExcerptWithBoundedProbeWork() {
    // Every object of the excerpt is open where it breaks, at the fence that follows it. Each would
    // break at the same place, and parsing each of the 200 levels to the break, as the probe did,
    // is 200 times the excerpt's length; the probe must stay within a small multiple of the body.
    var raw =
        (DeliberationFixture.deliberation(20_000)
                + "The manifest as the PR leaves it:\n```json\n"
                + unclosedExcerpt(200, 5_000)
                + "\n```\nThe excerpt above is cut off {sic}.\n"
                + DeliberationFixture.deliberation(20_000)
                + FENCED_ANSWER)
            .strip();

    var search = ReviewResponseParser.findAnswer(raw, KEYS);

    assertEquals(raw.indexOf("{\"findings\": ["), search.start());
    assertTrue(
        search.charsParsed() <= 3L * raw.length(),
        "parsed " + search.charsParsed() + " characters of a " + raw.length() + "-character body");
    assertEquals(2, parser.parse(raw).findings().size());
  }

  @Test
  void shouldNotProbeCandidatesPastTheLastRootKeyedObject() {
    // A cut excerpt after the last root-keyed object runs to the end of the body; none of its
    // objects can hold a root key, so none is probed rather than each being parsed to the end.
    var raw = "[x] {\"findings\": []} {bad} " + unclosedExcerpt(200, 5_000);

    var search = ReviewResponseParser.findAnswer(raw, KEYS);

    assertEquals(-1, search.start());
    assertTrue(search.charsParsed() < 100, "parsed " + search.charsParsed() + " characters");
    assertTrue(ReviewResponseParser.extractJson(raw, KEYS).startsWith("{\"findings\": []} {bad}"));
  }

  @Test
  void anArrayValuedCountKeepsTheOverviewAndFileSummaries() {
    // #944: the model sent an array for "high"; the whole summary used to be dropped with it.
    var response =
        parser.parseSummary(
            "{\"summary\":{\"total_findings\":2,\"critical\":0,\"high\":[1,2],"
                + "\"medium\":1,\"low\":0,\"pr_purpose\":\"Adds a cache layer\","
                + "\"file_summaries\":[{\"path\":\"src/lib.rs\",\"summary\":\"adds cache\"}]}}");

    var summary = response.summary();
    assertNotNull(summary);
    assertEquals("Adds a cache layer", summary.prPurpose());
    assertEquals(
        java.util.List.of(new ReviewResponse.FileSummary("src/lib.rs", "adds cache")),
        summary.fileSummaries());
    assertEquals(0, summary.high());
    assertEquals(2, summary.totalFindings());
    assertEquals(1, summary.medium());
  }

  @Test
  void nonIntegralCountsAreDroppedAndNumericStringsCoerced() {
    var response =
        parser.parse(
            "{\"findings\":[],\"summary\":{\"total_findings\":\" 3 \",\"critical\":{\"n\":1},"
                + "\"high\":\"many\",\"medium\":1.5,\"low\":99999999999,"
                + "\"pr_purpose\":\"Refactors parsing\"}}");

    var summary = response.summary();
    assertNotNull(summary);
    assertEquals("Refactors parsing", summary.prPurpose());
    assertEquals(3, summary.totalFindings());
    assertEquals(0, summary.critical());
    assertEquals(0, summary.high());
    assertEquals(0, summary.medium());
    assertEquals(0, summary.low());
  }

  @Test
  void wellFormedAndNullCountsAreLeftAlone() {
    var response =
        parser.parse(
            "{\"findings\":[],\"summary\":{\"total_findings\":4,\"critical\":null,"
                + "\"high\":2,\"pr_purpose\":\"Fixes a bug\"}}");

    var summary = response.summary();
    assertEquals(4, summary.totalFindings());
    assertEquals(0, summary.critical());
    assertEquals(2, summary.high());
  }

  /** #1066: only the verdict records earlier-round closes; a model answer cannot. */
  @Test
  void aModelAnswerCannotRecordEarlierRoundCloses() {
    var parsed =
        parser.parse(
            """
            {"findings": [], "previous_findings_status": [],
             "closed_earlier_round": [{"risk": "high", "file": "src/A.java", "line": 10,
               "title": "SQL injection", "description": "d"}]}
            """);

    assertTrue(parsed.closedEarlierRound().isEmpty());
  }

  /** Only the verdict records that a round was held for an unreadable one; an answer cannot. */
  @Test
  void aModelAnswerCannotRecordAHoldForAnUnreadableRound() throws Exception {
    var parsed =
        parser.parse(
            """
            {"findings": [], "previous_findings_status": [],
             "held_for_unreadable_round": true}
            """);

    var stored = TestMappers.strict().writeValueAsString(parsed);
    assertFalse(stored.contains("held_for_unreadable_round"), stored);
  }

  @Test
  void criterionVerdictsAreReadBesideTheFindings() {
    // #1200: the review call's verdict on each linked-issue criterion.
    var parsed =
        parser.parse(
            """
            {"findings": [], "previous_findings_status": [],
             "linked_issue_criteria": [
               {"criterion": "Rejects batches larger than 500 readings with HTTP 413",
                "status": "unmet", "evidence": "ingest() takes any size"},
               {"criterion": "Stores each reading", "status": "met"}]}
            """);

    assertEquals(
        List.of(
            new ReviewResponse.CriterionVerdict(
                "Rejects batches larger than 500 readings with HTTP 413",
                "unmet",
                "ingest() takes any size"),
            new ReviewResponse.CriterionVerdict("Stores each reading", "met", null)),
        parsed.linkedIssueCriteria());
  }

  @Test
  void aMisShapedCriterionVerdictIsSkippedAndNeverCostsTheFindings() {
    var parsed =
        parser.parse(
            """
            {"findings": [{"risk": "low", "confidence": "high", "file": "a.rs", "line": 1,
               "title": "t", "description": "d"}],
             "previous_findings_status": [],
             "linked_issue_criteria": [
               "Stores each reading: met",
               {"criterion": "", "status": "met"},
               {"criterion": "Stores each reading"},
               {"criterion": 7, "status": "met"},
               {"criterion": "Stores each reading", "status": "met", "evidence": 3}]}
            """);

    assertEquals(1, parsed.findings().size());
    assertEquals(
        List.of(new ReviewResponse.CriterionVerdict("Stores each reading", "met", null)),
        parsed.linkedIssueCriteria());
    var notAnArray =
        parser.parse(
            """
            {"findings": [], "previous_findings_status": [],
             "linked_issue_criteria": {"criterion": "x", "status": "met"}}
            """);
    assertTrue(notAnArray.linkedIssueCriteria().isEmpty());
  }

  @Test
  void criterionVerdictsAreReadUpToTheCap() {
    var entries = new StringJoiner(",");
    for (var i = 0; i < ReviewResponseParser.MAX_CRITERION_VERDICTS + 5; i++) {
      entries.add("{\"criterion\": \"c" + i + "\", \"status\": \"met\"}");
    }
    var parsed =
        parser.parse(
            "{\"findings\": [], \"previous_findings_status\": [], \"linked_issue_criteria\": ["
                + entries
                + "]}");

    assertEquals(ReviewResponseParser.MAX_CRITERION_VERDICTS, parsed.linkedIssueCriteria().size());
  }

  @Test
  void theSummaryCallsCriterionVerdictsAreDropped() {
    // The summary call does not see the diff, so only the review call's verdicts count.
    var parsed =
        parser.parseSummary(
            """
            {"findings": [], "summary": {"total_findings": 0, "critical": 0, "high": 0,
               "medium": 0, "low": 0, "overall_assessment": "ok", "pr_purpose": "p",
               "description_gaps": []},
             "linked_issue_criteria": [{"criterion": "Stores each reading", "status": "unmet"}]}
            """);

    assertTrue(parsed.linkedIssueCriteria().isEmpty());
    assertEquals("p", parsed.summary().prPurpose());
  }

  @Test
  void aVerdictOfAnAnswerNeverNamesAnIssue() throws Exception {
    // The issue's key marks a stored record and is filled in by the bot alone.
    var answer =
        TestMappers.strict()
            .readTree(
                "[{\"criterion\":\"Rejects big uploads\",\"status\":\"unmet\","
                    + "\"evidence\":\"x\",\"issue\":\"#9\"}]");

    var verdicts = ReviewResponseParser.criterionVerdicts(answer);

    assertEquals(
        List.of(
            new ReviewResponse.CriterionVerdict("Rejects big uploads", "unmet", "x", null, null)),
        verdicts);
  }

  /** Text past a limit of the JSON reader, whose failure names no place in it. */
  static Stream<Arguments> answersPastALimitOfTheReader() {
    return Stream.of(
        Arguments.of("a name", "{\"" + "n".repeat(100_000) + "\": 1}"),
        Arguments.of("a number", "{\"findings\": " + "1".repeat(5_000) + "}"),
        Arguments.of("arrays", "{\"findings\": " + "[".repeat(5_000)),
        Arguments.of("objects", "{\"a\":".repeat(5_000)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("answersPastALimitOfTheReader")
  void anAnswerPastALimitOfTheReaderIsRefusedLikeAnyMalformedOne(String what, String answer) {
    assertThrows(IllegalArgumentException.class, () -> parser.parse(answer), what);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("answersPastALimitOfTheReader")
  void theAnswerAfterTextPastALimitOfTheReaderIsRead(String what, String excerpt) {
    var parsed = parser.parse(excerpt + "\n\nThe review:\n{\"findings\": [], \"summary\": null}");

    assertEquals(List.of(), parsed.findings(), what);
  }
}
