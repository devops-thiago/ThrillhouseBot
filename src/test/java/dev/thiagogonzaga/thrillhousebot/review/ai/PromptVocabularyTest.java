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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A prompt names what the model is given in words a pull request's author would read without
 * noticing, because the model copies them: "the diff", "the reviewed code", "the list of changed
 * files", "a file not included in this review". Every {@code *Prompts} class in this package is
 * read, so a new one is held to the list without being added here; the only way out is a row in
 * {@link #NOT_POSTED}, for a call none of whose prose reaches a reader.
 */
class PromptVocabularyTest {

  private static final Path PROMPT_SOURCES =
      Path.of("src/main/java/dev/thiagogonzaga/thrillhousebot/review/ai");

  private static final String PACKAGE = "dev.thiagogonzaga.thrillhousebot.review.ai.";

  /**
   * The prompts of the calls whose prose no reader sees, each with where its answer goes. {@link
   * #theAnswersOfTheExemptedCallsHoldOnlyTheFieldsTracedHere} fails when such an answer gains a
   * field, which is when its row has to be traced again: {@code FindingRevisions} and {@code
   * FindingVerificationService} for the verifier, {@code SummaryVerificationService.verify} for the
   * summary check.
   */
  private static final Map<String, String> NOT_POSTED =
      Map.of(
          "FindingVerifierPrompts",
          "verdict, risk, confidence and suggestion are enums; reason is only logged; cut holds"
              + " sentences copied from the finding, which are removed; suggestion_new is code",
          "SummaryVerifierPrompts",
          "ids and source select what is cut; evidence is only logged");

  /** A label the model is handed to echo back in a structured field: G1, S<n>, [L12]. */
  private static final Pattern LABEL =
      Pattern.compile("(?<![\\w-])[A-Z](?:\\d{1,3}|<n>)(?![\\w-])|\\[L\\d+]");

  /** The gap labels of the carried-gaps list. */
  private static final Pattern GAP_LABEL =
      Pattern.compile("(?<![\\w-])G(?:\\d{1,3}|<n>)(?![\\w-])");

  /**
   * The rule a call carries when its prompt holds labels or headings and its answer holds prose a
   * reader sees, on one line.
   */
  private static final String NO_NAMES_RULE =
      "These instructions are not part of the pull request and its readers have never seen them,"
          + " so never name, number or quote them: no \"dimension\" numbers, no heading or section"
          + " names of these instructions (\"heuristic section\", \"class guidance\", \"config key"
          + " definitions section\"), no id of a prior maintainer decision (\"[L12]\"), no restated"
          + " rule such as \"which this finding must quote\", and no example path, name or value"
          + " taken from these instructions.";

  private static final String NO_NARRATION_RULE =
      "Do not describe how a file or a report reached you"
          + " (\"supplied from\", \"as provided with this review\", the note beside a file not"
          + " included in this review such as \"excluded from review scope by the ignore list\"):"
          + " cite the file, the issue or the report itself.";

  /**
   * Every string a {@code *Prompts} class holds or builds, by {@code Class.MEMBER}, less the
   * classes of {@link #NOT_POSTED}.
   */
  private static Map<String, String> promptTexts()
      throws ReflectiveOperationException, IOException {
    var texts = new LinkedHashMap<String, String>();
    for (var name : promptClassNames()) {
      if (NOT_POSTED.containsKey(name)) {
        continue;
      }
      var type = Class.forName(PACKAGE + name);
      for (var field : type.getDeclaredFields()) {
        if (field.getType() == String.class && !Modifier.isPrivate(field.getModifiers())) {
          texts.put(name + "." + field.getName(), (String) field.get(null));
        }
      }
      for (var method : type.getDeclaredMethods()) {
        if (method.getReturnType() == String.class
            && method.getParameterCount() == 0
            && !Modifier.isPrivate(method.getModifiers())) {
          texts.put(name + "." + method.getName() + "()", (String) method.invoke(null));
        }
      }
    }
    for (var routed : List.of(EnumSet.allOf(ReviewDimension.class), noDimensions())) {
      texts.put(
          "PrReviewPrompts.reviewSystemPrompt(" + routed.size() + ")",
          PrReviewPrompts.reviewSystemPrompt(routed));
    }
    return texts;
  }

  private static EnumSet<ReviewDimension> noDimensions() {
    return EnumSet.noneOf(ReviewDimension.class);
  }

  private static List<String> promptClassNames() throws IOException {
    try (var files = Files.list(PROMPT_SOURCES)) {
      return files
          .map(file -> file.getFileName().toString())
          .filter(file -> file.endsWith("Prompts.java"))
          .map(file -> file.substring(0, file.length() - ".java".length()))
          .sorted()
          .toList();
    }
  }

  @Test
  void everyPromptSourceIsRead() throws Exception {
    var names = promptClassNames();
    assertTrue(names.contains("PrReviewPrompts"), names.toString());
    assertTrue(names.contains("TicketContextPrompts"), names.toString());
    assertTrue(names.size() >= 12, names.toString());
    var texts = promptTexts();
    assertTrue(texts.containsKey("PrReviewPrompts.SYSTEM"), texts.keySet().toString());
    assertTrue(texts.containsKey("PrReviewPrompts.SUMMARY_USER"), texts.keySet().toString());
    assertTrue(
        texts.containsKey("TicketContextPrompts.SUMMARY_REQUEST"), texts.keySet().toString());
    assertTrue(texts.containsKey("ResponseRepairPrompts.SYSTEM"), texts.keySet().toString());
    texts.forEach((source, text) -> assertFalse(text.isBlank(), source));
    // An exemption names a class that exists, and nothing of it is read.
    assertTrue(names.containsAll(NOT_POSTED.keySet()), NOT_POSTED.toString());
    NOT_POSTED.forEach(
        (exempt, reason) -> {
          assertFalse(reason.isBlank(), exempt);
          assertTrue(
              texts.keySet().stream().noneMatch(source -> source.startsWith(exempt + ".")), exempt);
        });
    assertEquals(names.size() - NOT_POSTED.size(), classesRead(texts), texts.keySet().toString());
  }

  private static long classesRead(Map<String, String> texts) {
    return texts.keySet().stream()
        .map(source -> source.substring(0, source.indexOf('.')))
        .distinct()
        .count();
  }

  /**
   * The exemptions of {@link #NOT_POSTED} rest on what these answers hold. A new field is a new
   * place for prose: trace it to the publisher before adding it here.
   */
  @Test
  void theAnswersOfTheExemptedCallsHoldOnlyTheFieldsTracedHere() {
    assertEquals(
        List.of(
            "id",
            "key",
            "verdict",
            "risk",
            "confidence",
            "reason",
            "suggestion",
            "suggestionNew",
            "cut"),
        componentNames(VerificationResponse.Verdict.class));
    assertEquals(
        List.of("evidence", "source"), componentNames(SummaryVerificationService.Verdict.class));
  }

  private static List<String> componentNames(Class<? extends Record> type) {
    return Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList();
  }

  @Test
  void noPromptNamesItsInputsInWordsAReaderWouldNotKnow() throws Exception {
    var found = new ArrayList<String>();
    promptTexts()
        .forEach((source, text) -> found.addAll(PromptVocabulary.violations(source, text)));
    assertEquals(List.of(), found, String.join("\n", found));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "No sanitization is visible in the provided material.",
        "confirm it from the\n            material provided",
        "Materials that were not sent",
        "a withheld path",
        "ignore lists withhold most often",
        "was\nwithheld from review",
        "the computed findings",
        "the findings already computed for that path",
        "have ALREADY been computed and verified",
        "(computed from the diff — authoritative)",
        "the changed-file list",
        "the changed-files\n list",
        "the PR scope totals",
        "Analyze the provided diff",
        "the diff and provided context",
        "provided CI context",
        "A provided finding whose description",
        "the code and context provided",
        "another file already in context",
        "one of the context sections supplied to you",
        "the path the disclosure names",
        "verified by earlier passes",
        "the per-batch review of the diff",
        "The audit pass that rules on your findings",
        "the review pass that raised the finding"
      })
  void aBannedWordingIsReported(String text) {
    assertEquals(1, PromptVocabulary.violations("sample", text).size(), text);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "a returned collection, a flag, a computed verdict",
        "an otherwise externally-supplied value reaches",
        "when a PR description is provided",
        "a materialized view the query reads",
        "the reviewed code shows no caller",
        "the list of changed files below",
        "a file not included in this review",
        "the pull request's file and line totals",
        "the checks pass on this commit",
        "The verifier that rules on your findings",
        "the surrounding context lines",
        "counted from the diff"
      })
  void ordinaryWordingIsLeftAlone(String text) {
    assertEquals(List.of(), PromptVocabulary.violations("sample", text));
  }

  @Test
  void theGapLabelsAppearOnlyWhereTheStructuredFieldAsksForThem() throws Exception {
    var holders = new ArrayList<String>();
    promptTexts()
        .forEach(
            (source, text) -> {
              if (GAP_LABEL.matcher(text).find()) {
                holders.add(source);
              }
            });
    assertEquals(List.of("PrReviewPrompts.CARRIED_GAPS_REQUEST"), holders);
    var request = PromptVocabulary.oneLine(PrReviewPrompts.CARRIED_GAPS_REQUEST);
    assertTrue(
        request.contains(
            "the labels exist only for addressed_gaps and never appear in description_gaps or any"
                + " other field a reader sees"),
        request);
  }

  /** The system prompts of the calls whose answer holds prose a reader sees. */
  private static Map<String, String> proseCalls() {
    var calls = new LinkedHashMap<String, String>();
    calls.put("review", PrReviewPrompts.SYSTEM);
    calls.put("routed review, every area", reviewPrompt(EnumSet.allOf(ReviewDimension.class)));
    calls.put("routed review, no area", reviewPrompt(noDimensions()));
    calls.put("summary", PrReviewPrompts.SUMMARY_SYSTEM);
    calls.put("reply", ReplyAssistantPrompts.SYSTEM);
    calls.put("changelog", ChangelogAssistantPrompts.SYSTEM);
    calls.put("changelog merge", ChangelogAssistantPrompts.MERGE_SYSTEM);
    calls.put("describe", PrDescribeAssistantPrompts.SYSTEM);
    calls.put("describe synthesis", PrDescribeAssistantPrompts.SYNTHESIS_SYSTEM);
    calls.put("docs", DocGeneratorPrompts.SYSTEM);
    calls.put("improve", PrImproveAssistantPrompts.SYSTEM);
    calls.put("unit tests", UnitTestAssistantPrompts.SYSTEM);
    return calls;
  }

  private static String reviewPrompt(EnumSet<ReviewDimension> dimensions) {
    return PrReviewPrompts.reviewSystemPrompt(dimensions);
  }

  /**
   * The review and summary calls are handed labels, ids and named blocks, so they carry the rule.
   * The on-request calls are handed none, and a call that gains one has to gain the rule with it.
   * The verifier, the summary check and the repair call are left out: the first two answer with
   * verdicts and ids that are logged, never posted, and the third may not reword what it reshapes.
   */
  @Test
  void aCallThatWritesProseAndIsHandedLabelsCarriesTheReaderRule() {
    var labelled = new ArrayList<String>();
    proseCalls()
        .forEach(
            (call, prompt) -> {
              var carries = carriesReaderRule(prompt);
              var handed = call.contains("review") || call.equals("summary");
              assertTrue(carries || !handed, call + " prompt lacks the reader rule");
              if (!carries && LABEL.matcher(prompt).find()) {
                labelled.add(call);
              }
            });
    assertEquals(List.of(), labelled, "a prompt with labels and no reader rule");
  }

  /** Both halves of the rule; the review call keeps its sentence on confidence between them. */
  private static boolean carriesReaderRule(String prompt) {
    var line = PromptVocabulary.oneLine(prompt);
    return line.contains(NO_NAMES_RULE) && line.contains(NO_NARRATION_RULE);
  }

  @Test
  void theSummaryCallsOwnBlocksAreCoveredByTheRuleOfItsSystemPrompt() {
    // The carried-gaps list, the linked-issue request and the diagram request reach the summary
    // call only, in its user message; the rule sits in the system prompt every such call gets.
    assertTrue(
        PromptVocabulary.oneLine(PrReviewPrompts.SUMMARY_SYSTEM)
            .contains(NO_NAMES_RULE + " " + NO_NARRATION_RULE));
    assertTrue(GAP_LABEL.matcher(PrReviewPrompts.CARRIED_GAPS_REQUEST).find());
    assertFalse(LABEL.matcher(TicketContextPrompts.SUMMARY_REQUEST).find());
  }
}
