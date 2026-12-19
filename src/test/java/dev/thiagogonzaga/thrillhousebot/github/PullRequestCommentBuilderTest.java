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

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse;
import org.junit.jupiter.api.Test;

class PullRequestCommentBuilderTest {

  private static final String GITHUB_COMMENT =
      """
      {"id": 7, "in_reply_to_id": 3, "path": "src/A.java", "body": "A reply.",
       "user": {"login": "octocat"}, "author_association": "MEMBER", "line": 12,
       "original_line": 10, "original_commit_id": "abc123"}
      """;

  /** A comment with every component away from the value the builder starts it at. */
  private static PullRequestComment full() {
    return new PullRequestComment(
        7L,
        3L,
        "src/A.java",
        "A reply.",
        new ReviewResponse.User("octocat"),
        "MEMBER",
        12,
        10,
        "abc123");
  }

  @Test
  void aBuiltCommentStartsWithNothingKnownButItsId() {
    var built = PullRequestComment.builder(7L).build();

    assertEquals(new PullRequestComment(7L, null, null, null, null, null, null, null, null), built);
    assertNull(built.authorAssociation());
  }

  @Test
  void eachComponentIsSetByItsOwnName() {
    var built =
        PullRequestComment.builder(7L)
            .inReplyToId(3L)
            .path("src/A.java")
            .body("A reply.")
            .user(new ReviewResponse.User("octocat"))
            .authorAssociation("MEMBER")
            .line(12)
            .originalLine(10)
            .originalCommitId("abc123")
            .build();

    assertEquals(full(), built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    var defaults = PullRequestComment.builder(0L).build();
    for (var component : PullRequestComment.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aCopyChangesOnlyTheComponentItSets() {
    var original = full();

    var copy = original.toBuilder().line(null).build();

    assertNull(copy.line());
    assertEquals(original, copy.toBuilder().line(12).build());
  }

  @Test
  void gitHubsAnswerIsReadIntoTheValuesTheBuilderGives() throws Exception {
    var mapper =
        new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    var read = mapper.readValue(GITHUB_COMMENT, PullRequestComment.class);

    assertEquals(full(), read);
    assertEquals(mapper.readTree(GITHUB_COMMENT), mapper.readTree(mapper.writeValueAsString(read)));
  }
}
