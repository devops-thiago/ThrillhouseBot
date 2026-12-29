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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.PullRequestDetails;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.Ref;
import org.junit.jupiter.api.Test;

class PullRequestDetailsBuilderTest {

  /** Details with every component away from the value the builder starts it at. */
  private static PullRequestDetails full() {
    return new PullRequestDetails(
        "Title",
        "Body",
        new Ref("h1", "feature"),
        new Ref("b1", "main"),
        3,
        7,
        5,
        "open",
        true,
        "octocat",
        42L,
        "main");
  }

  @Test
  void builtDetailsStartWithNothingKnown() {
    var built = PullRequestDetails.builder().build();

    assertEquals(
        new PullRequestDetails(null, null, null, null, 0, 0, 0, null, false, null, 0L, null),
        built);
  }

  @Test
  void eachStringEachRefAndEachCountIsSetOnItsOwnComponent() {
    var built =
        PullRequestDetails.builder()
            .title("Title")
            .body("Body")
            .head(new Ref("h1", "feature"))
            .base(new Ref("b1", "main"))
            .changedFiles(3)
            .additions(7)
            .deletions(5)
            .state("open")
            .draft(true)
            .author("octocat")
            .repositoryId(42L)
            .defaultBranch("main")
            .build();

    assertEquals(full(), built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    var defaults = PullRequestDetails.builder().build();
    for (var component : PullRequestDetails.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aCopyChangesOnlyTheComponentItSets() {
    var original = full();

    var copy = original.toBuilder().draft(false).build();

    assertFalse(copy.draft());
    assertEquals(original, copy.toBuilder().draft(true).build());
  }
}
