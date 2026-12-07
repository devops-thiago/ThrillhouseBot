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

import java.util.EnumSet;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Every system prompt says which language to write in (#1467). The one exception is {@code
 * review.language} (#1624): the review and summary calls' user message then carries {@link
 * PrReviewPrompts#reviewLanguageSection}, which overrides the rule for their prose; every system
 * prompt, theirs included, still carries the rule (#1654).
 */
class PromptLanguageRuleTest {

  private static final Map<String, String> SYSTEM_PROMPTS =
      Map.ofEntries(
          Map.entry("review", PrReviewPrompts.SYSTEM),
          Map.entry(
              "routed review",
              PrReviewPrompts.reviewSystemPrompt(EnumSet.noneOf(ReviewDimension.class))),
          Map.entry("summary", PrReviewPrompts.SUMMARY_SYSTEM),
          Map.entry("verifier", FindingVerifierPrompts.SYSTEM),
          Map.entry(
              "routed verifier",
              FindingVerifierPrompts.verifierSystemPrompt(EnumSet.noneOf(ReviewDimension.class))),
          Map.entry("summary verifier", SummaryVerifierPrompts.SYSTEM),
          Map.entry("repair", ResponseRepairPrompts.SYSTEM),
          Map.entry("reply", ReplyAssistantPrompts.SYSTEM),
          Map.entry("changelog", ChangelogAssistantPrompts.SYSTEM),
          Map.entry("changelog merge", ChangelogAssistantPrompts.MERGE_SYSTEM),
          Map.entry("describe", PrDescribeAssistantPrompts.SYSTEM),
          Map.entry("describe synthesis", PrDescribeAssistantPrompts.SYNTHESIS_SYSTEM),
          Map.entry("docs", DocGeneratorPrompts.SYSTEM),
          Map.entry("improve", PrImproveAssistantPrompts.SYSTEM),
          Map.entry("unit tests", UnitTestAssistantPrompts.SYSTEM));

  @Test
  void everySystemPromptAsksForEnglishProseAndVerbatimCodeAndLeadIns() {
    SYSTEM_PROMPTS.forEach(
        (name, prompt) ->
            assertTrue(prompt.contains(PrReviewPrompts.ENGLISH_PROSE_RULE), name + " prompt"));
    assertTrue(PrReviewPrompts.ENGLISH_PROSE_RULE.contains("Write all prose in English"));
    assertTrue(PrReviewPrompts.ENGLISH_PROSE_RULE.contains("every heading or lead-in"));
  }

  @Test
  void theReviewLanguageSectionOverridesTheRuleAndKeepsTheLeadInsInEnglish() {
    var section = PrReviewPrompts.reviewLanguageSection("pt-BR");

    assertTrue(section.startsWith("## Review Language\n"), section);
    assertTrue(section.contains("Override the default English prose rule"), section);
    assertTrue(section.contains(" in pt-BR.\n"), section);
    assertTrue(section.contains("(\"The description \",\n\"Linked issue #<N>: \") in English"));
    assertFalse(section.contains(PrReviewPrompts.ENGLISH_PROSE_RULE.strip()), section);
  }

  @Test
  void withNoReviewLanguageThereIsNoOverride() {
    assertEquals("", PrReviewPrompts.reviewLanguageSection(null));
    assertEquals("", PrReviewPrompts.reviewLanguageSection(""));
    assertEquals("", PrReviewPrompts.reviewLanguageSection("  "));
  }

  @Test
  void noSystemPromptCarriesTheOverride() {
    var override = PrReviewPrompts.reviewLanguageSection("pt-BR");
    SYSTEM_PROMPTS.forEach(
        (name, prompt) -> {
          assertFalse(prompt.contains("## Review Language"), name + " prompt");
          assertFalse(prompt.contains(override), name + " prompt");
        });
  }

  @Test
  void theRepairPromptAllowsTranslatingProseAndNoOtherRewording() {
    assertTrue(
        ResponseRepairPrompts.SYSTEM.endsWith(
            "Translating such prose is the only rewording allowed.\n"));
  }
}
