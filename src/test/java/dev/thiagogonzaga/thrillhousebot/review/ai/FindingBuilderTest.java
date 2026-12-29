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

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import org.junit.jupiter.api.Test;

class FindingBuilderTest {

  private static final String STORED_FINDING =
      """
      {"risk":"high","confidence":"medium","file":"src/A.java","line":7,"title":"Title",\
      "description":"Description","suggestion_old":"old();","suggestion_new":"new();"}""";

  /** A finding with every component away from the value the builder starts it at. */
  private static ReviewResponse.Finding full() {
    return new ReviewResponse.Finding(
        "high", "medium", "src/A.java", 7, "Title", "Description", "old();", "new();", "record-1");
  }

  @Test
  void aBuiltFindingStartsWithNothingSetAndAsNoCarriedRecord() {
    var built = ReviewResponse.Finding.builder().build();

    assertEquals(
        new ReviewResponse.Finding(null, null, null, 0, null, null, null, null, null), built);
    assertNull(built.carriedId());
  }

  @Test
  void eachComponentIsSetByItsOwnName() {
    var built =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file("src/A.java")
            .line(7)
            .title("Title")
            .description("Description")
            .suggestionOld("old();")
            .suggestionNew("new();")
            .carriedId("record-1")
            .build();

    assertEveryComponentEqual(full(), built);
  }

  /**
   * Two findings that differ only in the carried record are equal, so the copy is compared
   * component by component: equality alone would pass a copy that dropped the record.
   */
  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEveryComponentEqual(original, original.toBuilder().build());
    // A component is proven copied only when it differs here from the builder's default, so a
    // component added to the record must be given such a value in full().
    var defaults = ReviewResponse.Finding.builder().build();
    for (var component : ReviewResponse.Finding.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aChangedFindingStaysTheRecordItWasCarriedAs() {
    var original = full();

    var changed = original.with("low", "low", "src/B.java", 9, "Other", "Else", null, null);

    assertEquals("record-1", changed.carriedId());
    assertEquals(
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file("src/B.java")
            .line(9)
            .title("Other")
            .description("Else")
            .build(),
        changed);
    assertEquals("record-2", original.carriedAs("record-2").carriedId());
    assertNull(original.carriedAs(null).carriedId());
    assertEquals(original, original.carriedAs("record-2"));
  }

  @Test
  void aStoredFindingIsReadAndWrittenBackUnchanged() throws Exception {
    var mapper = TestMappers.strict();

    var read = mapper.readValue(STORED_FINDING, ReviewResponse.Finding.class);
    var written = mapper.writeValueAsString(full());

    assertEquals(mapper.readTree(STORED_FINDING), mapper.readTree(written));
    assertEquals(full(), read);
    assertNull(read.carriedId());
    assertFalse(written.contains("carried"), written);
  }

  private static void assertEveryComponentEqual(
      ReviewResponse.Finding expected, ReviewResponse.Finding actual) {
    try {
      for (var component : ReviewResponse.Finding.class.getRecordComponents()) {
        assertEquals(
            component.getAccessor().invoke(expected),
            component.getAccessor().invoke(actual),
            component.getName());
      }
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }
}
