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
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.User;
import org.junit.jupiter.api.Test;

class PullRequestCommentBuilderTest {

  private static final String GITHUB_ANSWER =
      """
      {"id":12,"in_reply_to_id":10,"path":"src/A.java","body":"Why?","user":{"login":"octocat"},\
      "author_association":"MEMBER","line":7,"original_line":5,"original_commit_id":"abc123",\
      "created_at":"2026-12-22T10:00:00Z","pull_request_review_id":9}""";

  /** A comment with every component away from the value the builder starts it at. */
  private static PullRequestComment full() {
    return new PullRequestComment(
        12L,
        10L,
        "src/A.java",
        "Why?",
        new User("octocat"),
        "MEMBER",
        7,
        5,
        "abc123",
        "2026-12-22T10:00:00Z",
        9L);
  }

  @Test
  void aBuiltCommentStartsWithNothingKnownButItsId() {
    var built = PullRequestComment.builder(12L).build();

    assertEquals(
        new PullRequestComment(12L, null, null, null, null, null, null, null, null, null, null),
        built);
  }

  @Test
  void eachComponentIsSetByItsOwnName() {
    var built =
        PullRequestComment.builder(12L)
            .inReplyToId(10L)
            .path("src/A.java")
            .body("Why?")
            .user(new User("octocat"))
            .authorAssociation("MEMBER")
            .line(7)
            .originalLine(5)
            .originalCommitId("abc123")
            .createdAt("2026-12-22T10:00:00Z")
            .pullRequestReviewId(9L)
            .build();

    assertEquals(full(), built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    var defaults = PullRequestComment.builder(1L).build();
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
    assertEquals(original, copy.toBuilder().line(7).build());
  }

  @Test
  void gitHubsAnswerIsReadAndWrittenBackUnchanged() throws Exception {
    var mapper = TestMappers.strict();

    var read = mapper.readValue(GITHUB_ANSWER, PullRequestComment.class);
    var written = mapper.writeValueAsString(full());

    assertEquals(full(), read);
    assertEquals(mapper.readTree(GITHUB_ANSWER), mapper.readTree(written));
  }
}
