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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.thiagogonzaga.thrillhousebot.review.IssueTrackerProvider;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class PromptInputsBuilderTest {

  /** Inputs with every component away from the value the builder starts it at. */
  private static PromptInputs full() {
    return new PromptInputs(
        "diff",
        "context",
        "comparison",
        "stack",
        "tests",
        "previous",
        "instructions",
        "summary instructions",
        "system",
        "issues",
        new IssueTrackerProvider.LinkedSet(List.of("#7"), true));
  }

  @Test
  void builtInputsStartWithEverySectionEmptyAndTheMonolithicSystemPrompt() {
    var built = PromptInputs.builder().build();

    assertEquals(
        new PromptInputs(
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            PrReviewPrompts.SYSTEM,
            "",
            IssueTrackerProvider.LinkedSet.NOT_KNOWN),
        built);
  }

  @Test
  void eachSectionIsSetOnItsOwnComponent() {
    var built =
        PromptInputs.builder()
            .diff("diff")
            .prContext("context")
            .baseComparison("comparison")
            .projectStack("stack")
            .relatedTests("tests")
            .previousFindings("previous")
            .repoInstructions("instructions")
            .summaryInstructions("summary instructions")
            .reviewSystemPrompt("system")
            .linkedIssues("issues")
            .linkedIssueSet(new IssueTrackerProvider.LinkedSet(List.of("#7"), true))
            .build();

    assertEquals(full(), built);
  }

  @Test
  void aNullSystemPromptOrLinkedIssueSectionBuildsAsTheRecordReadsIt() {
    var built =
        PromptInputs.builder()
            .reviewSystemPrompt(null)
            .linkedIssues(null)
            .linkedIssueSet(null)
            .build();

    assertEquals(PromptInputs.builder().build(), built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    var defaults = PromptInputs.builder().build();
    for (var component : PromptInputs.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void replacingTheSummaryInstructionsKeepsEveryOtherSection() {
    var original = full();

    var copy = original.withSummaryInstructions("other");

    assertEquals("other", copy.summaryInstructions());
    assertEquals(original, copy.withSummaryInstructions("summary instructions"));
  }

  /**
   * The templates read the record as {@code {{inputs.diff}}} and so on, so the component names are
   * part of the prompt contract.
   */
  @Test
  void theComponentNamesTheTemplatesReadAreUnchanged() {
    assertEquals(
        List.of(
            "diff",
            "prContext",
            "baseComparison",
            "projectStack",
            "relatedTests",
            "previousFindings",
            "repoInstructions",
            "summaryInstructions",
            "reviewSystemPrompt",
            "linkedIssues",
            "linkedIssueSet"),
        Arrays.stream(PromptInputs.class.getRecordComponents()).map(c -> c.getName()).toList());
  }
}
