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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.review.ai.FixGeneratorPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.FixResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrReviewPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.ResponseRepairPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponseParser;
import dev.thiagogonzaga.thrillhousebot.review.ai.TicketContextPrompts;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;

/**
 * The values a prompt tells the model to write are the values the code reads. Each list here is
 * taken from the code — a constant, an enum, a record's JSON names, or what a parser keeps — and
 * the prompt has to list exactly that: a status the code drops, a verdict it never matches or a
 * label it does not issue would be asked for and then ignored.
 */
class PromptContractValuesTest {

  private static final Pattern BLANKS = Pattern.compile("\\s+");

  /** One quoted alternative of {@code "a" | "b" | "c"}. */
  private static final Pattern ALTERNATIVE = Pattern.compile("\"([a-z_]+)\"");

  /** A run of quoted alternatives joined by bars. */
  private static final String ALTERNATIVES = "(\"[a-z_]+\"(?: \\| \"[a-z_]+\")+)";

  /**
   * A name a prompt can give a field: any JSON name written as an identifier, in whatever case. A
   * field the prompt names in camel case is a field it asks for, and is read as one.
   */
  private static final String FIELD_NAME = "[A-Za-z_][A-Za-z0-9_]*";

  /** A field of a list of fields: "- risk: …". */
  private static final Pattern LISTED_FIELD = Pattern.compile("(?m)^- (" + FIELD_NAME + "):");

  /** A key of a JSON example: {@code "id":}. */
  private static final Pattern JSON_KEY = Pattern.compile("\"(" + FIELD_NAME + ")\":");

  private static String oneLine(String text) {
    return BLANKS.matcher(text).replaceAll(" ");
  }

  /** The alternatives {@code text} lists right after {@code lead}. */
  private static Set<String> alternativesAfter(String text, String lead) {
    var listed = Pattern.compile(Pattern.quote(lead) + " ?" + ALTERNATIVES).matcher(oneLine(text));
    assertTrue(listed.find(), "no list after \"" + lead + "\"");
    return matches(ALTERNATIVE, listed.group(1));
  }

  private static Set<String> matches(Pattern pattern, String text) {
    var found = new LinkedHashSet<String>();
    var matcher = pattern.matcher(text);
    while (matcher.find()) {
      found.add(matcher.group(1));
    }
    return found;
  }

  /** The part of {@code text} from {@code from} up to {@code to}. */
  private static String between(String text, String from, String to) {
    var start = text.indexOf(from);
    var end = text.indexOf(to, start + from.length());
    assertTrue(start >= 0 && end > start, "no \"" + from + "\" … \"" + to + "\"");
    return text.substring(start, end);
  }

  /** The JSON names of a record's components, as the parser reads them. */
  private static Set<String> jsonNames(Class<? extends Record> type) {
    return Arrays.stream(type.getRecordComponents())
        .map(
            component -> {
              var named = component.getAccessor().getAnnotation(JsonProperty.class);
              return named == null ? component.getName() : named.value();
            })
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  /**
   * A review call's answer in which every JSON name of a finding and of a criterion verdict is
   * given a value, a component's own name included where it has no JSON name, as the parser reads
   * it. What the parsed records hold is what an answer can set.
   */
  private static ReviewResponse parsedAnswerSettingEveryField() {
    var finding = new LinkedHashMap<String, Object>();
    jsonNames(ReviewResponse.Finding.class).forEach(name -> finding.put(name, "high"));
    finding.put("line", 3);
    var verdict = new LinkedHashMap<String, Object>();
    jsonNames(ReviewResponse.CriterionVerdict.class).forEach(name -> verdict.put(name, "met"));
    try {
      var mapper = TestMappers.strict();
      return new ReviewResponseParser(mapper)
          .parse(
              mapper.writeValueAsString(
                  Map.of(
                      "findings",
                      List.of(finding),
                      "previous_findings_status",
                      List.of(),
                      "linked_issue_criteria",
                      List.of(verdict))));
    } catch (JacksonException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The JSON names of the components of {@code parsed} that an answer set: a component the bot
   * alone writes (a stored round's issue key and commit, a carried record's id) is left null by the
   * parser, and a prompt does not ask for it.
   */
  private static Set<String> namesAnAnswerSets(Record parsed) {
    return Arrays.stream(parsed.getClass().getRecordComponents())
        .filter(
            component -> {
              try {
                return component.getAccessor().invoke(parsed) != null;
              } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
              }
            })
        .map(
            component -> {
              var named = component.getAccessor().getAnnotation(JsonProperty.class);
              return named == null ? component.getName() : named.value();
            })
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  private static Set<String> lowerCaseNames(Enum<?>[] values) {
    return Arrays.stream(values)
        .map(value -> value.name().toLowerCase(Locale.ROOT))
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  /** The statuses of {@code candidates} the follow-up analysis keeps from a model's answer. */
  private static Set<String> keptStatuses(Set<String> candidates) {
    var analyzer = new FollowUpAnalyzer(TestMappers.strict());
    var asked = new ArrayList<ReviewResponse.PreviousFindingStatus>();
    candidates.forEach(
        status ->
            asked.add(new ReviewResponse.PreviousFindingStatus(asked.size() + 1, status, "")));
    return analyzer.toStatuses(asked).stream()
        .map(ReviewResult.PreviousFindingStatus::status)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  @Test
  void theReviewPromptListsTheStatusesTheAnalysisKeeps() {
    var listed = alternativesAfter(PrReviewPrompts.PREVIOUS_FINDINGS_RULES, "mark status:");
    assertEquals(3, listed.size(), listed.toString());
    assertEquals(listed, keptStatuses(listed), "a listed status the analysis drops");
    // The verdict reads a model's status as given only when it is one of these: the bot's own
    // "superseded", or any other word, counts as "unresolved" whoever wrote it in the answer.
    assertEquals(listed, modelGiven(listed), "a listed status the verdict does not take as given");
    assertEquals(
        Set.of("unresolved"),
        modelGiven(Set.of("superseded", "accepted", "declined", "fixed", "open", "wontfix")));
    // Statuses a model could plausibly write instead are not kept, so the list is the whole set.
    assertEquals(
        Set.of(),
        keptStatuses(Set.of("accepted", "declined", "fixed", "open", "wontfix", "acknowledged")));
    assertEquals(
        listed,
        alternativesAfter(ResponseRepairPrompts.REVIEW_CONTRACT, "\"status\":"),
        "the repair contract lists the same statuses");
    var example = between(PrReviewPrompts.PREVIOUS_FINDINGS_RULES, "[{\"id\": 1", "}, ...]");
    assertTrue(listed.contains(matchesOne(example, "\"status\": \"([a-z]+)\"")), example);
  }

  /** The statuses {@code candidates} are read as when a model gives them. */
  private static Set<String> modelGiven(Set<String> candidates) {
    var given = new ArrayList<ReviewResponse.PreviousFindingStatus>();
    candidates.forEach(
        status ->
            given.add(new ReviewResponse.PreviousFindingStatus(given.size() + 1, status, "")));
    return FollowUpAnalyzer.asTheModelMayGive(given, FollowUpRounds.BOT).stream()
        .map(ReviewResponse.PreviousFindingStatus::status)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  private static String matchesOne(String text, String regex) {
    var matcher = Pattern.compile(regex).matcher(oneLine(text));
    assertTrue(matcher.find(), regex);
    return matcher.group(1);
  }

  @Test
  void theLinkedIssueRequestListsTheVerdictsTheSummaryReads() {
    var listed = alternativesAfter(TicketContextPrompts.REVIEW_REQUEST, "\"status\":");
    assertEquals(
        Set.of(LinkedIssueCriteria.VERDICT_MET, LinkedIssueCriteria.VERDICT_UNMET, "unclear"),
        listed);
    // Each verdict is then explained under its own name.
    listed.forEach(
        verdict ->
            assertTrue(
                TicketContextPrompts.REVIEW_REQUEST.contains("- \"" + verdict + "\":"), verdict));
    var verdictFields =
        namesAnAnswerSets(parsedAnswerSettingEveryField().linkedIssueCriteria().get(0));
    assertEquals(Set.of("criterion", "status", "evidence"), verdictFields);
    assertEquals(
        verdictFields,
        matches(
            JSON_KEY,
            between(TicketContextPrompts.REVIEW_REQUEST, "{\"criterion\"", "<one short line>\"}")));
  }

  @Test
  void theCarriedGapsRequestUsesTheLabelTheCodeIssues() {
    var prefix = DescriptionGapCarryover.LABEL_PREFIX;
    var request = oneLine(PrReviewPrompts.CARRIED_GAPS_REQUEST);
    assertTrue(request.contains("Each is labelled " + prefix + "1, " + prefix + "2, …"), request);
    assertTrue(request.contains("\"" + prefix + "<n>: <what shows it>\""), request);
    assertEquals(
        Set.of(prefix),
        matches(Pattern.compile("(?<![\\w-])([A-Z])(?:\\d|<n>)(?![\\w-])"), request),
        "one label letter in the request");
  }

  @Test
  void thePromptsListTheRiskAndConfidenceLevelsTheCodeReads() {
    var risks = lowerCaseNames(RiskLevel.values());
    var confidences = lowerCaseNames(Confidence.values());
    for (var contract :
        List.of(
            PrReviewPrompts.CORE_FINDING_FIELDS_AND_SEVERITY,
            ResponseRepairPrompts.REVIEW_CONTRACT)) {
      assertEquals(risks, alternativesAfter(contract, "- risk:"));
      assertEquals(confidences, alternativesAfter(contract, "- confidence:"));
    }
    risks.forEach(
        risk ->
            assertEquals(risk, RiskLevel.fromString(risk).name().toLowerCase(Locale.ROOT), risk));
    confidences.forEach(
        level ->
            assertEquals(
                level, Confidence.fromString(level).name().toLowerCase(Locale.ROOT), level));
  }

  /**
   * The field readers see a field whatever case its name is in: a prompt that asked for one more
   * field, named in camel case, no longer lists what the records read, in a list of fields and in a
   * JSON example alike.
   */
  @Test
  void aFieldAPromptNamesInCamelCaseIsReadAsAField() {
    var findingFields = namesAnAnswerSets(parsedAnswerSettingEveryField().findings().get(0));
    var listed =
        between(
            PrReviewPrompts.CORE_FINDING_FIELDS_AND_SEVERITY,
            "For each finding, provide:",
            "Write the title and description");
    assertEquals(findingFields, matches(LISTED_FIELD, listed));
    var oneMore = matches(LISTED_FIELD, listed + "\n- lineEnd: the last line it covers\n");
    assertNotEquals(findingFields, oneMore);
    assertTrue(oneMore.contains("lineEnd"), oneMore.toString());

    var statusFields = jsonNames(ReviewResponse.PreviousFindingStatus.class);
    var example = between(PrReviewPrompts.PREVIOUS_FINDINGS_RULES, "[{\"id\": 1", "}, ...]");
    assertEquals(statusFields, matches(JSON_KEY, example));
    var oneMoreKey = matches(JSON_KEY, example + ", \"fixedIn2\": \"sha\"");
    assertNotEquals(statusFields, oneMoreKey);
    assertTrue(oneMoreKey.contains("fixedIn2"), oneMoreKey.toString());
  }

  @Test
  void thePromptsNameTheFieldsTheResponseRecordsRead() {
    var findingFields = namesAnAnswerSets(parsedAnswerSettingEveryField().findings().get(0));
    assertEquals(8, findingFields.size(), findingFields.toString());
    assertEquals(
        findingFields,
        matches(
            LISTED_FIELD,
            between(
                PrReviewPrompts.CORE_FINDING_FIELDS_AND_SEVERITY,
                "For each finding, provide:",
                "Write the title and description")));
    assertEquals(
        findingFields,
        matches(
            LISTED_FIELD,
            between(
                ResponseRepairPrompts.REVIEW_CONTRACT,
                "Each finding is an object",
                "Each previous_findings_status entry")));
    var statusFields = jsonNames(ReviewResponse.PreviousFindingStatus.class);
    assertEquals(
        statusFields,
        matches(
            JSON_KEY, between(PrReviewPrompts.PREVIOUS_FINDINGS_RULES, "[{\"id\": 1", "}, ...]")));
    assertEquals(
        statusFields,
        matches(
            JSON_KEY,
            between(ResponseRepairPrompts.REVIEW_CONTRACT, "entry is {\"id\"", "\"...\"}.")));
    var topLevel = jsonNames(ReviewResponse.class);
    var asked = matches(JSON_KEY, oneLine(PrReviewPrompts.FINDINGS_RESPONSE_CONTRACT));
    assertEquals(Set.of("findings", "previous_findings_status"), asked);
    assertTrue(topLevel.containsAll(asked), topLevel.toString());
    assertTrue(PrReviewPrompts.FINDINGS_RESPONSE_CONTRACT.contains("\"linked_issue_criteria\""));
    assertTrue(topLevel.contains("linked_issue_criteria"), topLevel.toString());
    var summaryFields = jsonNames(ReviewResponse.Summary.class);
    var summaryAsked =
        matches(
            LISTED_FIELD,
            between(
                PrReviewPrompts.SUMMARY_SYSTEM,
                "The \"summary\" object must include:",
                "previous_findings_status MUST be an empty array"));
    assertEquals(
        Set.of(
            "overall_assessment",
            "pr_purpose",
            "description_gaps",
            "file_summaries",
            "suggested_labels",
            "walkthrough_diagram"),
        summaryAsked);
    assertTrue(summaryFields.containsAll(summaryAsked), summaryFields.toString());
    assertTrue(summaryFields.contains("addressed_gaps"), summaryFields.toString());
    assertTrue(PrReviewPrompts.CARRIED_GAPS_REQUEST.contains("summary.addressed_gaps"));
    var repairable = matches(LISTED_FIELD, ResponseRepairPrompts.SUMMARY_CONTRACT);
    assertTrue(repairable.containsAll(summaryAsked), repairable.toString());
    assertTrue(repairable.contains("addressed_gaps"), repairable.toString());
    assertTrue(summaryFields.containsAll(repairable), repairable.toString());
    jsonNames(ReviewResponse.FileSummary.class)
        .forEach(
            field ->
                assertTrue(PrReviewPrompts.SUMMARY_SYSTEM.contains("\"" + field + "\""), field));
  }

  /**
   * The {@code /fix} call's answer: the shape its prompt shows names the fields the answer record
   * reads and no other, and the operations it describes are the two an edit is applied for.
   */
  @Test
  void theFixPromptShowsTheFieldsAndOperationsTheFixAnswerReads() {
    var shape = FixGeneratorPrompts.SYSTEM.substring(FixGeneratorPrompts.SYSTEM.indexOf("{\n"));
    var keys = matches(JSON_KEY, shape);
    var fields = new LinkedHashSet<>(jsonNames(FixResponse.class));
    fields.addAll(jsonNames(FixResponse.FileEdit.class));
    assertEquals(fields, keys);

    var operations =
        matches(Pattern.compile("- operation \"([a-z]+)\":"), FixGeneratorPrompts.SYSTEM);
    assertEquals(Set.of("replace", "create"), operations);
    for (var operation : operations) {
      assertTrue(new FixResponse.FileEdit("a.txt", operation, "x", "y").isApplicable(), operation);
    }
    assertFalse(new FixResponse.FileEdit("a.txt", "delete", "x", "y").isApplicable());
  }
}
