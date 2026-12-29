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

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.User;
import org.junit.jupiter.api.Test;

/** The builder of GitHub's review, not of the model's answer ({@code review.ai.ReviewResponse}). */
class GitHubReviewResponseBuilderTest {

  private static final String GITHUB_ANSWER =
      """
      {"id":12,"body":"Looks good","state":"APPROVED","commit_id":"abc123",\
      "user":{"login":"octocat"},"node_id":"PRR_12",\
      "submitted_at":"2026-12-22T10:00:00Z"}""";

  /** A review with every component away from the value the builder starts it at. */
  private static ReviewResponse full() {
    return new ReviewResponse(
        12L,
        "Looks good",
        "APPROVED",
        "abc123",
        new User("octocat"),
        "PRR_12",
        "2026-12-22T10:00:00Z");
  }

  @Test
  void aBuiltReviewStartsWithNothingKnownButItsId() {
    var built = ReviewResponse.builder(12L).build();

    assertEquals(new ReviewResponse(12L, null, null, null, null, null, null), built);
  }

  @Test
  void eachComponentIsSetByItsOwnName() {
    var built =
        ReviewResponse.builder(12L)
            .body("Looks good")
            .state("APPROVED")
            .commitId("abc123")
            .user(new User("octocat"))
            .nodeId("PRR_12")
            .submittedAt("2026-12-22T10:00:00Z")
            .build();

    assertEquals(full(), built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    var defaults = ReviewResponse.builder(1L).build();
    for (var component : ReviewResponse.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aCopyChangesOnlyTheComponentItSets() {
    var original = full();

    var copy = original.toBuilder().nodeId(null).build();

    assertNull(copy.nodeId());
    assertEquals(original, copy.toBuilder().nodeId("PRR_12").build());
  }

  @Test
  void gitHubsAnswerIsReadAndWrittenBackUnchanged() throws Exception {
    var mapper = TestMappers.strict();

    var read = mapper.readValue(GITHUB_ANSWER, ReviewResponse.class);
    var written = mapper.writeValueAsString(full());

    assertEquals(full(), read);
    assertEquals(mapper.readTree(GITHUB_ANSWER), mapper.readTree(written));
  }
}
