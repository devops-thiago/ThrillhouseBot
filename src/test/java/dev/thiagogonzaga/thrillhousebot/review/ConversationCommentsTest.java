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

import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient.IssueComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Which comments may clear a finding of which round (#1897). */
class ConversationCommentsTest {

  private static final Instant NEWEST = Instant.parse("2026-01-02T12:00:00Z");
  private static final Instant OLDER = Instant.parse("2026-01-01T12:00:00Z");

  private static final IssueComment BETWEEN = comment(1, "2026-01-02T00:00:00Z");
  private static final IssueComment AT_THE_START = comment(2, "2026-01-02T12:00:00Z");
  private static final IssueComment AFTER_THE_START = comment(3, "2026-01-02T12:00:01Z");

  private static IssueComment comment(long id, String createdAt) {
    return IssueComments.of(
        id, "text", new GitHubReviewClient.ReviewResponse.User("maintainer"), "OWNER", createdAt);
  }

  private static List<Long> ids(List<IssueComment> comments) {
    return comments.stream().map(IssueComment::id).toList();
  }

  private static final ReviewResponse.Finding RACE =
      FollowUpRounds.finding("high", "high", "src/A.java", 3, "Race", "Both write it.");

  private static ConversationComments conversation(
      List<IssueComment> comments, List<Instant> starts) {
    return Conversations.of(comments, starts);
  }

  /** Nothing the round posted can be found, so its start is all there is to go by. */
  @Test
  void aRoundThatLeftNothingIsAnsweredByWhatWasWrittenAfterItStarted() {
    var conversation =
        conversation(List.of(BETWEEN, AT_THE_START, AFTER_THE_START), List.of(NEWEST, OLDER));

    assertEquals(List.of(3L), ids(conversation.since(0, RACE).after()));
    assertEquals(List.of(1L, 2L, 3L), ids(conversation.since(1, RACE).after()));
  }

  @Test
  void aRoundWhoseStartIsNotKnownIsAnsweredByNoComment() {
    var conversation = conversation(List.of(AFTER_THE_START), Arrays.asList(null, OLDER));

    assertEquals(List.of(), conversation.since(0, RACE).after());
    assertEquals(List.of(3L), ids(conversation.since(1, RACE).after()));
    assertEquals(List.of(), conversation.since(2, RACE).after(), "no start for that round");
  }

  /** The stored rounds go on with their copy, and the one on the pull request is newer. */
  @Test
  void aFindingRaisedAgainSinceIsAnsweredByWhatWasWrittenAfterThat() {
    var other = RACE.toBuilder().title("Another race").build();
    var conversation =
        new ConversationComments(
            List.of(BETWEEN, AFTER_THE_START),
            List.of(new ConversationComments.Round(null, OLDER)),
            Map.of(FollowUpRounds.key(RACE), NEWEST),
            Map.of(),
            Map.of(),
            Map.of(),
            PostedOutput.none());

    assertEquals(List.of(3L), ids(conversation.since(0, RACE).after()));
    assertEquals(List.of(1L, 3L), ids(conversation.since(0, other).after()));
  }

  /** A review's own list holds none of these, but the analyzer is called with others. */
  @Test
  void anAbsentCommentOrListIsNobodySayingAnything() {
    var conversation = conversation(Arrays.asList(null, AFTER_THE_START), List.of(OLDER));

    assertEquals(List.of(AFTER_THE_START), conversation.all());
    assertEquals(List.of(AFTER_THE_START), conversation.since(0, RACE).after());
    assertEquals(List.of(), conversation(null, List.of(OLDER)).all());
  }

  @Test
  void aCommentWhoseTimeIsNotKnownAnswersNothing() {
    var conversation =
        conversation(List.of(comment(4, null), comment(5, "not-a-timestamp")), List.of(OLDER));

    assertEquals(List.of(), conversation.since(0, RACE).after());
  }
}
