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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.thiagogonzaga.thrillhousebot.review.PrSummaryGenerator.CheckedScope;
import dev.thiagogonzaga.thrillhousebot.review.PrSummaryGenerator.DescriptionSources;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.CriterionVerdict;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.Finding;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DescriptionSourcesBuilderTest {

  private static final CheckedScope CHECKED =
      new CheckedScope(
          3, 0, 0, List.of(), false, false, 0, false, false, "", false, false, 0, false, 0, 0, "",
          false);

  private static final Finding PREVIOUS =
      Finding.builder().risk("high").file("f").line(1).title("t").description("d").build();

  private static final CriterionVerdict VERDICT = new CriterionVerdict("judged", "unmet", "note");

  private static final CriterionVerdict RECORD = new CriterionVerdict("stored", "unmet", "note");

  /** Sources with every component away from the value the builder starts it at. */
  private static DescriptionSources full() {
    return new DescriptionSources(
        "claim",
        Set.of("named"),
        "issue",
        BaseCodeCitations.of(
            "see `a.java:1`", List.of(), Optional::empty, path -> Optional.empty()),
        List.of(VERDICT),
        List.of(PREVIOUS),
        "added",
        List.of(RECORD),
        CHECKED);
  }

  @Test
  void aBuiltValueStartsWithNothingKnown() {
    var built = DescriptionSources.builder().build();

    assertEquals(
        new DescriptionSources(
            "",
            Set.of(),
            "",
            BaseCodeCitations.NONE,
            List.of(),
            List.of(),
            "",
            List.of(),
            CheckedScope.NONE),
        built);
    assertEquals(DescriptionSources.NONE, built);
  }

  @Test
  void aComponentSetToNullBuildsAsTheRecordReadsIt() {
    var built =
        DescriptionSources.builder()
            .claimText(null)
            .linkedIssues(null)
            .baseCode(null)
            .criterionVerdicts(null)
            .previousFindings(null)
            .addedCode(null)
            .records(null)
            .checked(null)
            .build();

    assertEquals(DescriptionSources.NONE, built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    for (var component : DescriptionSources.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(DescriptionSources.NONE),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void eachNamedCopyChangesOnlyWhatItNames() {
    var original = full();
    var other = new CriterionVerdict("other", "unmet", "note");
    var earlier =
        Finding.builder().risk("low").file("g").line(2).title("t").description("d").build();
    var scope =
        new CheckedScope(
            9, 0, 0, List.of(), false, false, 0, false, false, "", false, false, 0, false, 0, 0, "",
            false);

    assertEquals(
        original.toBuilder().records(List.of(other)).build(), original.withRecords(List.of(other)));
    assertEquals(
        original.toBuilder().previousFindings(List.of(earlier)).addedCode("more").build(),
        original.withRound(List.of(earlier), "more"));
    assertEquals(original.toBuilder().checked(scope).build(), original.withChecked(scope));
    assertEquals(List.of(other), original.withRecords(List.of(other)).records());
    assertEquals(List.of(earlier), original.withRound(List.of(earlier), "more").previousFindings());
    assertEquals("more", original.withRound(List.of(earlier), "more").addedCode());
    assertEquals(scope, original.withChecked(scope).checked());
  }
}
