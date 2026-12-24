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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

/**
 * The comments on the pull request conversation, read against the findings they name.
 *
 * <p>A {@code resolved} directive says that what was raised is dealt with, so it covers the copies
 * of a finding that were on the pull request when it was written and no later one (#1430, #1897).
 * Whoever reads one for a finding takes the comments {@link #since} that copy appeared. A {@code
 * declined} directive says that the finding is wrong, whatever is pushed or raised later, and is
 * read from {@link #all}.
 *
 * @param all every comment the review read
 * @param rounds the head and the start of each prior round, newest first
 * @param raisedAgain as {@link ReviewContextLoader.ReviewContext#raisedAgain}
 * @param raisedHeads as {@link ReviewContextLoader.ReviewContext#raisedHeads}
 * @param posted what the bot posted on the pull request
 */
record ConversationComments(
    List<GitHubCommentClient.IssueComment> all,
    List<Round> rounds,
    Map<String, Instant> raisedAgain,
    Map<String, String> raisedHeads,
    PostedOutput posted) {

  /** A pull request nobody commented on. */
  static final ConversationComments NONE =
      new ConversationComments(List.of(), List.of(), Map.of(), Map.of(), PostedOutput.none());

  /**
   * A prior round. Every stored review has its start, so none is a round only a stored row tells
   * of, whose review is not known.
   *
   * @param head {@code null} when not known
   * @param start {@code null} when not known
   */
  record Round(String head, Instant start) {}

  /** An absent list, or an absent entry of one, is nobody saying anything. */
  ConversationComments {
    all = all == null ? List.of() : all.stream().filter(Objects::nonNull).toList();
  }

  /** The conversation {@code ctx} read, against the rounds and the bot's output it read. */
  static ConversationComments of(ReviewContextLoader.ReviewContext ctx, BotIdentity bot) {
    var heads = ctx.priorRoundHeads();
    var starts = ctx.priorRoundStarts();
    return new ConversationComments(
        ctx.conversationComments(),
        IntStream.range(0, starts.size())
            .mapToObj(
                i -> new Round(heads.size() == starts.size() ? heads.get(i) : null, starts.get(i)))
            .toList(),
        ctx.raisedAgain(),
        ctx.raisedHeads(),
        PostedOutput.of(ctx, bot));
  }

  /**
   * The comments that may clear {@code finding}, as the prior round at {@code round} (newest first)
   * raised it: those written after it appeared on the pull request ({@link PostedOutput#appeared}).
   * A newer copy of the same finding counts in its place, since a comment cannot tell the two
   * apart. An edited comment keeps the time it was first written. Where a time is not known no
   * comment counts: a finding left open can be cleared again, and one closed by mistake is approved
   * over.
   */
  List<GitHubCommentClient.IssueComment> since(int round, ReviewResponse.Finding finding) {
    var key = FindingLedger.Subject.of(finding).key();
    var raised = round < rounds.size() ? rounds.get(round) : new Round(null, null);
    if (raisedAgain.containsKey(key)) {
      raised = new Round(raisedHeads.get(key), raisedAgain.get(key));
    }
    if (raised.start() == null) {
      return List.of();
    }
    return posted
        .appeared(key, raised.head(), raised.start())
        .map(later(raised, raisedHeads.get(key)))
        .map(this::writtenAfter)
        .orElse(List.of());
  }

  /**
   * The time of a copy {@code raised}, or that of the bot's first output after it on {@code head},
   * where the finding was last raised, if later. A row from before it kept the review that set it
   * tells of a copy no stored round has by its head alone.
   */
  private UnaryOperator<Instant> later(Round raised, String head) {
    return shown ->
        head == null || head.equals(raised.head())
            ? shown
            : posted.firstOn(head, raised.start()).filter(shown::isBefore).orElse(shown);
  }

  private List<GitHubCommentClient.IssueComment> writtenAfter(Instant shown) {
    return all.stream()
        .filter(
            comment ->
                writtenAt(comment.id(), comment.createdAt())
                    .filter(written -> written.isAfter(shown))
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
