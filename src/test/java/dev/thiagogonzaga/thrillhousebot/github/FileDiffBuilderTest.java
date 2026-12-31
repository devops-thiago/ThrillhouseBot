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
package dev.thiagogonzaga.thrillhousebot.github;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import org.junit.jupiter.api.Test;

class FileDiffBuilderTest {

  /** A file with every component away from the value the builder starts it at. */
  private static FileDiff full() {
    return new FileDiff("New.java", "renamed", 3, 2, 5, "@@ -1 +1 @@", "Old.java", "abc123", true);
  }

  @Test
  void aBuiltFileStartsWithNothingKnownButItsName() {
    var built = FileDiff.builder("A.java").build();

    assertEquals(new FileDiff("A.java", null, 0, 0, 0, null, null, null, false), built);
  }

  @Test
  void eachCountAndEachStringIsSetOnItsOwnComponent() {
    var built =
        FileDiff.builder("New.java")
            .status("renamed")
            .additions(3)
            .deletions(2)
            .changes(5)
            .patch("@@ -1 +1 @@")
            .previousFilename("Old.java")
            .sha("abc123")
            .withheld(true)
            .build();

    assertEquals(full(), built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    var defaults = FileDiff.builder("A.java").build();
    for (var component : FileDiff.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aCopyChangesOnlyTheComponentItSets() {
    var original = full();

    var copy = original.toBuilder().patch(null).build();

    assertNull(copy.patch());
    assertEquals(original, copy.toBuilder().patch("@@ -1 +1 @@").build());
  }
}
