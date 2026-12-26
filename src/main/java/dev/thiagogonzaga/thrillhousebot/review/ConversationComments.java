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
 * @param raisedBefore as {@link ReviewContextLoader.ReviewContext#raisedBefore}
 * @param firstClosedOn as {@link ReviewContextLoader.ReviewContext#firstClosedOn}
 * @param posted what the bot posted on the pull request
 */
record ConversationComments(
    List<GitHubCommentClient.IssueComment> all,
    List<Round> rounds,
    Map<String, Instant> raisedAgain,
    Map<String, String> raisedHeads,
    Map<String, Instant> raisedBefore,
    Map<String, String> firstClosedOn,
    PostedOutput posted) {

  /** A pull request nobody commented on. */
  static final ConversationComments NONE =
      new ConversationComments(
          List.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(), PostedOutput.none());

  /**
   * A prior round. Every stored review has its start, so one without is a round only a stored row
   * tells of, whose review is not known: the head is then the one the finding was raised on.
   *
   * @param head {@code null} when not known
   * @param start {@code null} when not known
   */
  record Round(String head, Instant start) {}

  /** An absent list, or an absent entry of one, is nobody saying anything. */
  ConversationComments {
    all = all == null ? List.of() : all.stream().filter(Objects::nonNull).toList();
  }

  /**
   * The conversation {@code ctx} read, against the rounds and the bot's output it read. When the
   * stored rows could not be read, nothing tells whether a review that was not stored raised a
   * finding again, so no round's time is taken for that of the copy on the pull request.
   */
  static ConversationComments of(ReviewContextLoader.ReviewContext ctx, BotIdentity bot) {
    return new ConversationComments(
        ctx.conversationComments(),
        ctx.openFindingsUnread() && !ctx.heldUntilPush() ? List.of() : roundsOf(ctx),
        ctx.raisedAgain(),
        ctx.raisedHeads(),
        ctx.raisedBefore(),
        ctx.firstClosedOn(),
        PostedOutput.of(ctx, bot));
  }

  /**
   * The head {@code finding}, which a stored round closed, was closed on by a review before that
   * round; empty when none is known to have closed it.
   */
  Optional<String> firstClosedOn(ReviewResponse.Finding finding) {
    return Optional.ofNullable(firstClosedOn.get(FindingLedger.Subject.of(finding).key()));
  }

  private static List<Round> roundsOf(ReviewContextLoader.ReviewContext ctx) {
    var heads = ctx.priorRoundHeads();
    var starts = ctx.priorRoundStarts();
    return IntStream.range(0, starts.size())
        .mapToObj(
            i -> new Round(heads.size() == starts.size() ? heads.get(i) : null, starts.get(i)))
        .toList();
  }

  /**
   * The comments read against one copy of a finding.
   *
   * @param after those written after the copy appeared: the ones that clear it. A finding left open
   *     by mistake can be cleared again, and one closed by mistake is approved over
   * @param maybeAfter those and the ones nothing shows to be from before it: what a reader has to
   *     reckon with that would do something the comment forbids if it did count
   */
  record Since(
      List<GitHubCommentClient.IssueComment> after,
      List<GitHubCommentClient.IssueComment> maybeAfter) {}

  /**
   * The comments since {@code finding}, as the prior round at {@code round} (newest first) raised
   * it, appeared on the pull request ({@link PostedOutput#appeared}). A newer copy of the same
   * finding counts in its place, since a comment cannot tell the two apart. An edited comment keeps
   * the time it was first written.
   */
  Since since(int round, ReviewResponse.Finding finding) {
    var key = FindingLedger.Subject.of(finding).key();
    var isRaisedAgain = raisedAgain.containsKey(key);
    var raised = round < rounds.size() ? rounds.get(round) : new Round(null, null);
    if (isRaisedAgain) {
      raised = new Round(raisedHeads.get(key), raisedAgain.get(key));
    }
    if (raised.start() == null || raised.start().equals(Instant.MAX)) {
      return sinceNoStart(raised.head(), key);
    }
    var own = posted.appeared(key, raised.head(), raised.start());
    var appeared = isRaisedAgain ? own : orLater(own, raised.start(), key);
    return new Since(
        all.stream().filter(comment -> isAfter(comment, appeared.by())).toList(),
        all.stream().filter(comment -> !isUntil(comment, appeared.from())).toList());
  }

  /**
   * The comments since a copy raised on {@code head} by a review that is not known: later than the
   * last thing the bot posted there, leaving out the stored rounds that did not raise it, and than
   * the finding's newest thread, which may be that of a copy nothing else tells of. Without output
   * there nothing tells.
   */
  private Since sinceNoStart(String head, String key) {
    var last =
        head == null
            ? null
            : posted
                .appearedOn(key, head, Instant.MIN, raisedBefore.get(key))
                .map(PostedOutput.Appeared::by)
                .map(by -> posted.newestThread(key).map(at -> later(by, at.by())).orElse(by))
                .orElse(null);
    return new Since(all.stream().filter(comment -> isAfter(comment, last)).toList(), all);
  }

  /**
   * When the newest copy of the finding under {@code key} appeared, where a row that does not name
   * the review that raised it may tell of one after the copy that round raised at {@code start}, by
   * its head alone. The head may be that round's own, reviewed again.
   */
  private PostedOutput.Appeared orLater(PostedOutput.Appeared appeared, Instant start, String key) {
    var head = raisedHeads.get(key);
    if (head == null) {
      return appeared;
    }
    return posted
        .appearedOn(key, head, start, raisedBefore.get(key))
        .map(newer -> new PostedOutput.Appeared(appeared.from(), later(appeared.by(), newer.by())))
        .orElse(appeared);
  }

  /** The later of two times; {@code null}, not known, when either is not. */
  private static Instant later(Instant one, Instant other) {
    if (one == null || other == null) {
      return null;
    }
    return one.isAfter(other) ? one : other;
  }

  private static boolean isAfter(GitHubCommentClient.IssueComment comment, Instant time) {
    return time != null
        && writtenAt(comment.id(), comment.createdAt()).filter(at -> at.isAfter(time)).isPresent();
  }

  /** Whether {@code comment} is known to be from {@code time} or before. */
  private static boolean isUntil(GitHubCommentClient.IssueComment comment, Instant time) {
    return writtenAt(comment.id(), comment.createdAt()).filter(at -> !at.isAfter(time)).isPresent();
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
