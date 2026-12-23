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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ReviewOrchestrator.ReviewRequest;
import org.junit.jupiter.api.Test;

class ReviewRequestBuilderTest {

  private static ReviewRequest.Builder scoped(String owner, String repo, int prNumber) {
    return ReviewRequest.builder(owner, repo, prNumber)
        .installationId(1L)
        .repositoryId(2L)
        .defaultBranch("main");
  }

  @Test
  void aBuiltRequestStartsWithNothingKnownButThePullRequestItsScopeAndItsDefaultBranch() {
    var built = scoped("owner", "repo", 7).build();

    assertEquals(
        new ReviewRequest(
            "owner", "repo", 7, "", "", null, "", "main", 1L, 2L, false, "", false, null),
        built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original =
        new ReviewRequest(
            "owner",
            "repo",
            7,
            "head",
            "Title",
            "Body",
            "base",
            "main",
            1L,
            2L,
            true,
            "develop",
            true,
            "interrupted-session");

    var copy = original.toBuilder().build();

    assertEquals(original, copy);
    // A component is proven copied only when it differs here from the builder's default, so a
    // component added to the record must be given such a value in this test.
    var defaults =
        ReviewRequest.builder("o", "r", 1)
            .installationId(3L)
            .repositoryId(4L)
            .defaultBranch("")
            .build();
    for (var component : ReviewRequest.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aCopyChangesOnlyWhatItSets() {
    var original = scoped("owner", "repo", 7).commitSha("head").manualTrigger(true).build();

    var copy = original.toBuilder().baseRef("develop").build();

    assertEquals("develop", copy.baseRef());
    assertEquals("head", copy.commitSha());
    assertEquals("main", copy.defaultBranch());
    assertTrue(copy.isManualTrigger());
    assertEquals(original.scope(), copy.scope());
  }

  @Test
  void aBuilderTakesNoRequestWithoutItsIdsAndItsDefaultBranch() {
    var noInstallation =
        ReviewRequest.builder("owner", "repo", 7).repositoryId(2L).defaultBranch("main");
    var noRepository =
        ReviewRequest.builder("owner", "repo", 7).installationId(1L).defaultBranch("main");
    var noDefaultBranch =
        ReviewRequest.builder("owner", "repo", 7).installationId(1L).repositoryId(2L);

    assertThrows(IllegalStateException.class, noInstallation::build);
    assertThrows(IllegalStateException.class, noRepository::build);
    assertThrows(IllegalStateException.class, noDefaultBranch::build);
  }

  @Test
  void aDefaultBranchGivenAsUnknownIsKeptAsGiven() {
    var empty = scoped("owner", "repo", 7).defaultBranch("").build();
    var absent = empty.toBuilder().defaultBranch(null).build();

    assertEquals("", empty.defaultBranch());
    assertNull(absent.defaultBranch());
  }
}
