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
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * When what the earlier rounds raised appeared on the pull request (#1897), by the times GitHub
 * gives: the bot's summary, its threads and its reviews. A round starts minutes before that, and
 * its start is a time of the bot's own clock, so a comment written while a round ran can be later
 * than the start and still know nothing of what the round raised.
 *
 * <p>A thread appears with its review. The bot attaches threads to a pending review and submits it
 * at the end, and the time GitHub gives a comment is when it was attached.
 *
 * <p>The first round's summary is posted before its review. A later round edits it in place, and
 * GitHub's {@code created_at} stays, so it tells for the first round alone.
 */
final class PostedOutput {

  private static final String PENDING = "PENDING";

  /**
   * What is known of when a finding appeared.
   *
   * @param from it was not on the pull request before this
   * @param by it was there by then; the same as {@code from} when that is its time, {@code null}
   *     when nothing tells
   */
  record Appeared(Instant from, Instant by) {

    static Appeared at(Instant time) {
      return new Appeared(time, time);
    }
  }

  /** Something of the bot's on the commit {@code head}, there since {@code at}. */
  private record Post(String head, Instant at) {}

  /** The root comment of a finding's thread, opened at {@code opened}. */
  private record Thread(GitHubReviewClient.PullRequestComment root, Instant opened) {}

  /**
   * A stored round that can be read, and the findings it raised, by key. A pull request's rounds
   * run one after the other, so what the bot posted between its start and its end is that round's.
   */
  private record StoredRound(Instant start, Instant end, Set<String> raised) {

    static StoredRound of(Instant start, Instant end, ReviewResponse response) {
      return new StoredRound(
          start,
          end,
          response.findings().stream()
              .map(finding -> FindingLedger.Subject.of(finding).key())
              .collect(Collectors.toSet()));
    }

    /**
     * Whether what was posted at {@code time} is of this round, which did not raise the finding.
     */
    boolean postedWithout(String key, Instant time) {
      return !time.isBefore(start) && !time.isAfter(end) && !raised.contains(key);
    }
  }

  private final Map<String, Thread> newestThreads = new HashMap<>();
  private final Map<Long, GitHubReviewClient.ReviewResponse> reviews = new HashMap<>();
  private final List<Post> posts = new ArrayList<>();
  private final List<StoredRound> storedRounds = new ArrayList<>();

  /** When each summary comment of the bot's was first posted. */
  private final List<Instant> summaries = new ArrayList<>();

  /** The heads of the output whose time could not be read; {@code null} for one with no head. */
  private final Set<String> untimed = new HashSet<>();

  private final List<Instant> starts;
  private final boolean readInFull;

  private PostedOutput(List<Instant> starts, boolean readInFull) {
    this.starts = starts.stream().filter(Objects::nonNull).sorted().toList();
    this.readInFull = readInFull;
  }

  /** A pull request nothing is known to be posted on, so a round's start is all there is. */
  static PostedOutput none() {
    return new PostedOutput(List.of(), true);
  }

  static PostedOutput of(ReviewContextLoader.ReviewContext ctx, BotIdentity bot) {
    var output = new PostedOutput(ctx.priorRoundStarts(), isReadInFull(ctx));
    for (var review : ctx.priorReviews()) {
      output.reviews.put(review.id(), review);
      if (raisesFindings(review, bot)) {
        output.add(review.commitId(), timeOf(review));
      }
    }
    FindingLedger.markedRoots(ctx.inlineComments(), bot)
        .forEach((key, roots) -> roots.forEach(root -> output.addThread(key, root)));
    ctx.conversationComments().stream()
        .filter(comment -> comment.user() != null && bot.matches(comment.user().login()))
        .filter(comment -> comment.body() != null)
        .forEach(output::addComment);
    output.addStoredRounds(ctx);
    output.posts.sort(Comparator.comparing(Post::at));
    output.summaries.sort(Comparator.naturalOrder());
    return output;
  }

  /**
   * Takes in the rounds of {@code ctx} that tell what they posted: stored, readable, and with a
   * known start and end. One that is missing or cannot be read may have raised any finding.
   */
  private void addStoredRounds(ReviewContextLoader.ReviewContext ctx) {
    var responses = ctx.priorAiResponses();
    var roundStarts = ctx.priorRoundStarts();
    var ends = ctx.priorRoundEnds();
    if (roundStarts.size() != responses.size() || ends.size() != responses.size()) {
      return;
    }
    IntStream.range(0, responses.size())
        .filter(i -> roundStarts.get(i) != null && ends.get(i) != null)
        .filter(i -> FollowUpAnalyzer.isPersistedResponse(responses.get(i)))
        .mapToObj(i -> StoredRound.of(roundStarts.get(i), ends.get(i), responses.get(i)))
        .forEach(storedRounds::add);
  }

  /** Takes in a comment of the bot's on the conversation, if it shows what a round raised. */
  private void addComment(GitHubCommentClient.IssueComment comment) {
    var written = ConversationComments.writtenAt(comment.id(), comment.createdAt());
    if (ReadBackMarkers.isRefusedReview(comment.body())) {
      // A review GitHub refused is on the pull request as a comment, which names no commit.
      add(null, written.orElse(null));
    } else if (ReviewContextLoader.isBotSummaryComment(comment.body())) {
      written.ifPresent(summaries::add);
    }
  }

  /** Whether every review and inline comment was read, none cut off at the limit of a read. */
  private static boolean isReadInFull(ReviewContextLoader.ReviewContext ctx) {
    return ctx.priorReviewsRead()
        && ctx.priorReviews().size() < ReviewListing.MAX_LISTED_REVIEWS
        && ctx.inlineCommentsRead().complete();
  }

  /**
   * Whether {@code review} may be one a round posted with findings: submitted, no approval, and
   * none of the empty ones GitHub wraps a single comment or a reply in.
   */
  private static boolean raisesFindings(GitHubReviewClient.ReviewResponse review, BotIdentity bot) {
    return review.user() != null
        && bot.matches(review.user().login())
        && !"APPROVED".equals(review.state())
        && !PENDING.equals(review.state())
        && !(review.body() == null || review.body().isBlank());
  }

  private static Instant timeOf(GitHubReviewClient.ReviewResponse review) {
    return review == null
        ? null
        : ConversationComments.writtenAt(review.id(), review.submittedAt()).orElse(null);
  }

  /** Takes in something posted on {@code head}, at {@code at} when that is known. */
  private void add(String head, Instant at) {
    if (at == null) {
      untimed.add(head);
    } else {
      posts.add(new Post(head, at));
    }
  }

  private void addThread(String key, GitHubReviewClient.PullRequestComment root) {
    ConversationComments.writtenAt(root.id(), root.createdAt())
        .map(opened -> new Thread(root, opened))
        .ifPresent(
            thread ->
                newestThreads.merge(
                    key,
                    thread,
                    (one, other) -> one.opened().isAfter(other.opened()) ? one : other));
    if (!isPending(root)) {
      add(root.originalCommitId(), timeOf(reviewOf(root)));
    }
  }

  private GitHubReviewClient.ReviewResponse reviewOf(GitHubReviewClient.PullRequestComment root) {
    return reviews.get(root.pullRequestReviewId());
  }

  /** Whether the review {@code root} belongs to was never submitted, so nobody can see it. */
  private boolean isPending(GitHubReviewClient.PullRequestComment root) {
    var review = reviewOf(root);
    return review != null && PENDING.equals(review.state());
  }

  /**
   * When the finding under {@code key}, raised by the round that reviewed {@code head} and started
   * at {@code start}, appeared on the pull request.
   *
   * <ul>
   *   <li>With the summary, when the round is the first and posted it before its review. A thread
   *       that is not of the round's first output is not known to be of the round, and tells for
   *       itself.
   *   <li>With its newest thread, when that was opened after the round started: an older thread is
   *       an earlier copy's. A thread is there once its review was submitted.
   *   <li>A finding with no thread of its own, with the first thing the round posted.
   *   <li>With none of these, the start is all there is, when every review and comment was read.
   * </ul>
   *
   * <p>Where what would tell was not read, was cut off or has no readable time, the finding was
   * there by the start of the next round at the latest, since a pull request's rounds run one after
   * the other, or by something the round is known to have posted. Before there is a next round
   * nothing may tell, and a later round knows more.
   *
   * @param head {@code null} when not known, which any commit answers to
   */
  Appeared appeared(String key, String head, Instant start) {
    var first = on(head, start).findFirst().orElse(null);
    var thread = newestThreads.get(key);
    if (thread != null && thread.opened().isAfter(start)) {
      var shown = shown(thread);
      // One posted later may be of a copy raised again by a review nothing else tells of.
      var isOfTheRound = isKnown(head) && first != null && first.equals(shown.by());
      return isOfTheRound ? summaryOf(start, first).map(Appeared::at).orElse(shown) : shown;
    }
    var by = earlier(first, nextStart(start));
    var summary = summaryOf(start, by);
    if (!isKnown(head) || (first != null && !first.equals(by))) {
      return new Appeared(start, summary.orElse(by));
    }
    return Appeared.at(summary.orElse(first == null ? start : first));
  }

  /**
   * When the round started at {@code start} posted the summary comment, if that was before {@code
   * limit}, {@code null} for none. Only the first round is asked: its summary names no older copy
   * of a finding, while a summary posted anew by a later round may leave a finding out of its list
   * that a comment then means the older copy of.
   */
  private Optional<Instant> summaryOf(Instant start, Instant limit) {
    if (starts.stream().anyMatch(other -> other.isBefore(start))) {
      return Optional.empty();
    }
    return summaries.stream()
        .filter(at -> at.isAfter(start) && (limit == null || at.isBefore(limit)))
        .findFirst();
  }

  /** When the newest thread for the finding under {@code key} appeared; empty when it has none. */
  Optional<Appeared> newestThread(String key) {
    return Optional.ofNullable(newestThreads.get(key)).map(this::shown);
  }

  private Appeared shown(Thread thread) {
    if (isPending(thread.root())) {
      return new Appeared(thread.opened(), null);
    }
    var submitted = timeOf(reviewOf(thread.root()));
    return submitted == null
        ? new Appeared(thread.opened(), nextStart(thread.opened()))
        : Appeared.at(submitted);
  }

  /**
   * When a copy of the finding under {@code key} appeared that a round after {@code start} raised
   * on {@code head}, and nothing tells which: the bot may have posted there more than once, so it
   * was there by the last of them. What a stored round posted that did not raise the finding is
   * left out (#1916).
   *
   * @param before a time the round started before; {@code null} when not known
   * @return empty when the bot posted nothing there, so there is no such copy
   */
  Optional<Appeared> appearedOn(String key, String head, Instant start, Instant before) {
    if (!isKnown(head)) {
      return Optional.of(new Appeared(start, before));
    }
    var there =
        on(head, start)
            .filter(at -> before == null || at.isBefore(before))
            .filter(at -> storedRounds.stream().noneMatch(round -> round.postedWithout(key, at)))
            .toList();
    return there.isEmpty()
        ? Optional.empty()
        : Optional.of(new Appeared(there.getFirst(), there.getLast()));
  }

  /** The times of the bot's output on {@code head} after {@code start}, oldest first. */
  private Stream<Instant> on(String head, Instant start) {
    return posts.stream()
        .filter(post -> post.at().isAfter(start) && isOn(head, post.head()))
        .map(Post::at);
  }

  /** Whether everything the bot posted on {@code head} was read, with its time. */
  private boolean isKnown(String head) {
    return readInFull && untimed.stream().noneMatch(other -> isOn(head, other));
  }

  private static boolean isOn(String head, String posted) {
    return head == null || posted == null || head.equalsIgnoreCase(posted);
  }

  /** When the first of the prior rounds to start after {@code time} did; {@code null} for none. */
  private Instant nextStart(Instant time) {
    return starts.stream().filter(start -> start.isAfter(time)).findFirst().orElse(null);
  }

  /** The earlier of two times, either of which may not be known. */
  private static Instant earlier(Instant one, Instant other) {
    if (one == null || other == null) {
      return one == null ? other : one;
    }
    return one.isBefore(other) ? one : other;
  }
}
