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

import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The comments on the pull request conversation, read against the rounds whose findings they name.
 *
 * <p>A {@code resolved} directive says that what was raised is dealt with, so it covers the
 * findings of the rounds that started before it was written and no later copy of them (#1430,
 * #1897). Whoever reads one for a finding takes the comments {@link #since} the round that raised
 * that copy. A {@code declined} directive says that the finding is wrong, whatever is pushed or
 * raised later, and is read from {@link #all}.
 *
 * @param all every comment the review read
 * @param roundStarts when each prior round started, newest first. Every stored review has its
 *     start, so {@code null} is a round only a stored row tells of, whose review is not known
 * @param raisedAgain as {@link ReviewContextLoader.ReviewContext#raisedAgain}
 */
record ConversationComments(
    List<GitHubCommentClient.IssueComment> all,
    List<Instant> roundStarts,
    Map<String, Instant> raisedAgain) {

  /** An absent list, or an absent entry of one, is nobody saying anything. */
  ConversationComments {
    all = all == null ? List.of() : all.stream().filter(Objects::nonNull).toList();
  }

  /**
   * The comments that may clear {@code finding}, as the prior round at {@code round} (newest first)
   * raised it: those written after that round started. A comment written while it ran is among
   * them. An edited comment keeps the time it was first written. A round or a comment whose time is
   * not known gives none: a finding left open can be cleared again, and one closed by mistake is
   * approved over.
   */
  List<GitHubCommentClient.IssueComment> since(int round, ReviewResponse.Finding finding) {
    var start =
        raisedAgain.getOrDefault(
            FindingLedger.Subject.of(finding).key(),
            round < roundStarts.size() ? roundStarts.get(round) : null);
    return start == null
        ? List.of()
        : all.stream()
            .filter(
                comment ->
                    writtenAt(comment.id(), comment.createdAt())
                        .filter(written -> written.isAfter(start))
                        .isPresent())
            .toList();
  }

  /** When the comment {@code id} was written; empty when GitHub gave no time that can be read. */
  static Optional<Instant> writtenAt(long id, String createdAt) {
    if (createdAt == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(Instant.parse(createdAt));
    } catch (DateTimeParseException _) {
      Log.debugf("Comment %d has an unreadable creation time", id);
      return Optional.empty();
    }
  }
}
