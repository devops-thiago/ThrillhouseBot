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
import java.lang.reflect.Method;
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
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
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
   * What makes a call's answer part of a protocol: a label it is handed, or a field in which it
   * echoes ids or labels back.
   */
  private static final Pattern PROTOCOL =
      Pattern.compile(LABEL.pattern() + "|\\b(?:previous_findings_status|addressed_gaps)\\b");

  /**
   * Every string a {@code *Prompts} class holds or builds, by {@code Class.FIELD} or {@link
   * #member}, less the classes of {@link #NOT_POSTED}: each static string field and each string
   * method that takes no argument, private ones included, and each builder that takes one for the
   * arguments given here. {@link #everyStringAPromptClassHoldsOrBuildsIsRead} fails for a string
   * member none of these reads.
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
        if (field.getType() == String.class && Modifier.isStatic(field.getModifiers())) {
          field.setAccessible(true);
          texts.put(name + "." + field.getName(), (String) field.get(null));
        }
      }
      for (var method : type.getDeclaredMethods()) {
        if (method.getReturnType() == String.class
            && method.getParameterCount() == 0
            && Modifier.isStatic(method.getModifiers())) {
          method.setAccessible(true);
          texts.put(member(method), (String) method.invoke(null));
        }
      }
    }
    var routedPrompt = member(PrReviewPrompts.class.getMethod("reviewSystemPrompt", Set.class));
    for (var routed : List.of(EnumSet.allOf(ReviewDimension.class), noDimensions())) {
      texts.put(
          routedPrompt + "[" + routed.size() + "]", PrReviewPrompts.reviewSystemPrompt(routed));
    }
    var languageSection =
        member(PrReviewPrompts.class.getMethod("reviewLanguageSection", String.class));
    texts.put(languageSection + "[pt-BR]", PrReviewPrompts.reviewLanguageSection("pt-BR"));
    var dimensionBlock =
        member(PrReviewPrompts.class.getMethod("dimensionBlock", ReviewDimension.class));
    for (var dimension : ReviewDimension.values()) {
      texts.put(dimensionBlock + "[" + dimension + "]", PrReviewPrompts.dimensionBlock(dimension));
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

  /**
   * Every string a scanned class holds, at any visibility, and every string it builds is read. A
   * builder that takes arguments is read for each argument {@link #promptTexts} gives it; one it
   * does not know fails here until it is added there, whatever else of its name is read.
   */
  @Test
  void everyStringAPromptClassHoldsOrBuildsIsRead() throws Exception {
    var texts = promptTexts();
    var unread = new ArrayList<String>();
    for (var name : promptClassNames()) {
      if (NOT_POSTED.containsKey(name)) {
        continue;
      }
      unread.addAll(unreadMembers(Class.forName(PACKAGE + name), texts.keySet()));
    }
    assertEquals(List.of(), unread);
  }

  /**
   * A builder is told apart from another of its name by what it takes: one that takes an argument
   * is unread beside a read one that takes none, and beside one read for another argument shape.
   */
  @Test
  void aBuilderIsUnreadBesideAReadOneOfItsName() {
    assertEquals(
        List.of("ShadowedPrompts.guidance(String)"),
        unreadMembers(ShadowedPrompts.class, Set.of("ShadowedPrompts.guidance()")));
    assertEquals(
        List.of("ShadowedPrompts.guidance()"),
        unreadMembers(ShadowedPrompts.class, Set.of("ShadowedPrompts.guidance(String)[a]")));
    assertEquals(
        List.of(),
        unreadMembers(
            ShadowedPrompts.class,
            Set.of("ShadowedPrompts.guidance()", "ShadowedPrompts.guidance(String)[a]")));
  }

  /** Two builders of one name, as a prompt class could hold them. */
  private static final class ShadowedPrompts {
    private ShadowedPrompts() {}

    static String guidance() {
      return "Review the change.";
    }

    static String guidance(String context) {
      return "Review the change in " + context + ".";
    }
  }

  /** The static string fields and string methods of {@code type} none of the {@code read} reach. */
  private static List<String> unreadMembers(Class<?> type, Set<String> read) {
    var name = type.getSimpleName();
    var unread = new ArrayList<String>();
    for (var field : type.getDeclaredFields()) {
      var source = name + "." + field.getName();
      if (field.getType() == String.class
          && Modifier.isStatic(field.getModifiers())
          && !read.contains(source)) {
        unread.add(source);
      }
    }
    for (var method : type.getDeclaredMethods()) {
      var source = member(method);
      if (method.getReturnType() == String.class
          && !method.isSynthetic()
          && !read.contains(source)
          && read.stream().noneMatch(member -> member.startsWith(source + "["))) {
        unread.add(source);
      }
    }
    return unread;
  }

  /**
   * A method by its class, name and parameter types, as {@link #promptTexts} keys what it reads: a
   * builder that takes arguments is keyed {@code member[argument]} for each argument it is read
   * for.
   */
  private static String member(Method method) {
    return method.getDeclaringClass().getSimpleName()
        + "."
        + method.getName()
        + Arrays.stream(method.getParameterTypes())
            .map(Class::getSimpleName)
            .collect(Collectors.joining(",", "(", ")"));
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

  /**
   * The system prompt of every call whose answer can be posted: each {@code *SYSTEM} constant of a
   * class that is not in {@link #NOT_POSTED}, and the routed review prompts.
   */
  private static Map<String, String> postedCalls()
      throws ReflectiveOperationException, IOException {
    var calls = new LinkedHashMap<String, String>();
    promptTexts()
        .forEach(
            (source, text) -> {
              if (source.endsWith("SYSTEM") || source.contains("reviewSystemPrompt(")) {
                calls.put(source, text);
              }
            });
    return calls;
  }

  /** The review call's two halves, or the summary call's form, read from the constants. */
  private static boolean carriesReaderRule(String prompt) {
    return (prompt.contains(PrReviewPrompts.NO_INSTRUCTION_NAMES_RULE)
            && prompt.contains(PrReviewPrompts.NO_INPUT_NARRATION_RULE))
        || prompt.contains(PrReviewPrompts.SUMMARY_READER_RULE);
  }

  /** {@code prompt} less the rule itself, whose examples name a label and a field. */
  private static String withoutReaderRule(String prompt) {
    return prompt
        .replace(PrReviewPrompts.NO_INSTRUCTION_NAMES_RULE, "")
        .replace(PrReviewPrompts.NO_INPUT_NARRATION_RULE, "")
        .replace(PrReviewPrompts.SUMMARY_READER_RULE, "");
  }

  /**
   * A call whose answer is posted and whose prompt hands it a label, or asks it to echo ids or
   * labels in a field, carries a reader rule. Today that is the review call and the summary call; a
   * call that gains a label has to gain the rule with it.
   */
  @Test
  void aPostedCallThatIsHandedLabelsCarriesAReaderRule() throws Exception {
    var calls = postedCalls();
    assertTrue(calls.containsKey("PrReviewPrompts.SYSTEM"), calls.keySet().toString());
    assertTrue(calls.containsKey("PrReviewPrompts.SUMMARY_SYSTEM"), calls.keySet().toString());
    assertTrue(calls.containsKey("ReplyAssistantPrompts.SYSTEM"), calls.keySet().toString());
    var lacking = new ArrayList<String>();
    var carrying = new ArrayList<String>();
    calls.forEach(
        (call, prompt) -> {
          if (carriesReaderRule(prompt)) {
            carrying.add(call);
          } else if (PROTOCOL.matcher(withoutReaderRule(prompt)).find()) {
            lacking.add(call);
          }
        });
    assertEquals(List.of(), lacking, "a prompt with labels and no reader rule");
    // Sorted on both sides: a class's fields come in no order the platform promises.
    assertEquals(
        Stream.of(
                "PrReviewPrompts.SYSTEM",
                "PrReviewPrompts.SUMMARY_SYSTEM",
                "PrReviewPrompts.reviewSystemPrompt(Set)[10]",
                "PrReviewPrompts.reviewSystemPrompt(Set)[0]")
            .sorted()
            .toList(),
        carrying.stream().sorted().toList());
    carrying.forEach(
        call ->
            assertTrue(
                PROTOCOL.matcher(withoutReaderRule(calls.get(call))).find(),
                call + " carries a rule and is handed nothing"));
  }

  @Test
  void theSummaryCallsOwnBlocksAreCoveredByTheRuleOfItsSystemPrompt() {
    // The carried-gaps list, the linked-issue request and the diagram request reach the summary
    // call only, in its user message; the rule sits in the system prompt every such call gets.
    assertTrue(PrReviewPrompts.SUMMARY_SYSTEM.contains(PrReviewPrompts.SUMMARY_READER_RULE));
    assertTrue(GAP_LABEL.matcher(PrReviewPrompts.CARRIED_GAPS_REQUEST).find());
    assertFalse(LABEL.matcher(TicketContextPrompts.SUMMARY_REQUEST).find());
    // The rule names no gap label itself: with no carried gap the call is shown none.
    assertFalse(GAP_LABEL.matcher(PrReviewPrompts.SUMMARY_READER_RULE).find());
  }
}
