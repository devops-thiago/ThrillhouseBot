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
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * A maintainer decline that may become a durable learning (#38): the finding it declined, the
 * maintainer's reason, and the comment that gave it.
 *
 * @param sourceCommentId the thread reply, or the PR-conversation comment, that declined it
 * @param onThread whether {@code sourceCommentId} is a review-thread reply (else a conversation
 *     comment), which decides the link a learning cites
 * @param author the GitHub login of the maintainer who declined first, recorded as the teacher
 * @param contributors every login whose words are in {@code reason}, {@code author} first; each
 *     must hold write access before the reason is stored
 */
public record SurvivingDecline(
    ReviewResponse.Finding finding,
    String reason,
    long sourceCommentId,
    boolean onThread,
    String author,
    List<String> contributors) {

  public SurvivingDecline {
    contributors = List.copyOf(contributors);
  }

  /** One maintainer comment that declined a finding, and the reason it gave. */
  private record DeclineSource(long commentId, boolean onThread, String author, String reason) {}

  /**
   * The declines among {@code justifiedIds} (1-based, over {@code previous}) that every maintainer
   * comment behind them lets be remembered; {@link FollowUpAnalyzer#survivingDeclines} states the
   * rules and decides whether any is looked for.
   */
  static List<SurvivingDecline> ofPreviousRound(
      List<ReviewResponse.Finding> previous,
      Collection<Integer> justifiedIds,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    var comments =
        inlineComments == null ? List.<GitHubReviewClient.PullRequestComment>of() : inlineComments;
    // Review threads are flat — every reply carries its root's id — so one pass groups them all.
    var repliesByRoot =
        comments.stream()
            .filter(c -> c.inReplyToId() != null)
            .collect(Collectors.groupingBy(GitHubReviewClient.PullRequestComment::inReplyToId));
    var surviving = new ArrayList<SurvivingDecline>();
    for (int id : new TreeSet<>(justifiedIds)) {
      if (id >= 1 && id <= previous.size()) {
        var finding = previous.get(id - 1);
        var sources =
            declineSources(
                finding, id, comments, repliesByRoot, conversationComments, botIdentity, writers);
        if (!sources.isEmpty()
            && sources.stream().allMatch(source -> isRememberable(source.reason()))) {
          surviving.add(of(finding, sources));
        }
      }
    }
    return surviving;
  }

  /**
   * The declines among {@code declined}, earlier rounds' statuses that each name their thread, that
   * every reply on the thread lets be remembered ({@link
   * FollowUpAnalyzer#survivingEarlierRoundDeclines}).
   */
  static List<SurvivingDecline> ofEarlierRounds(
      List<ReviewResult.PreviousFindingStatus> declined,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    var repliesByRoot =
        inlineComments.stream()
            .filter(c -> c.inReplyToId() != null)
            .collect(Collectors.groupingBy(GitHubReviewClient.PullRequestComment::inReplyToId));
    var surviving = new ArrayList<SurvivingDecline>();
    for (var status : declined) {
      var sources =
          threadDeclineSources(
              status.earlierRound().threadRootId(), repliesByRoot, botIdentity, writers);
      if (!sources.isEmpty()
          && sources.stream().allMatch(source -> isRememberable(source.reason()))) {
        surviving.add(of(status.earlierRound().finding(), sources));
      }
    }
    return surviving;
  }

  private static SurvivingDecline of(ReviewResponse.Finding finding, List<DeclineSource> sources) {
    var first = sources.get(0);
    return new SurvivingDecline(
        finding,
        sources.stream().map(DeclineSource::reason).collect(Collectors.joining("\n\n")),
        first.commentId(),
        first.onThread(),
        first.author(),
        sources.stream().map(DeclineSource::author).distinct().toList());
  }

  private static boolean isRememberable(String reason) {
    // Never null: a thread reply is kept only with a body, and a directive's reason is joined text.
    return !reason.isBlank() && !RebuttalContradiction.assertsRefutablePremise(reason);
  }

  /**
   * The maintainer comments that declined {@code finding}: its thread's confirmed-writer human
   * replies when it has any, else the conversation directives naming it. Empty when neither surface
   * holds a decline — a {@code justified} the model reported with no maintainer text behind it.
   */
  private static List<DeclineSource> declineSources(
      ReviewResponse.Finding finding,
      int id,
      List<GitHubReviewClient.PullRequestComment> inlineComments,
      Map<Long, List<GitHubReviewClient.PullRequestComment>> repliesByRoot,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    Long rootId = FollowUpAnalyzer.rootCommentId(finding, id, inlineComments, botIdentity);
    if (rootId != null) {
      var replies = threadDeclineSources(rootId, repliesByRoot, botIdentity, writers);
      if (!replies.isEmpty()) {
        return replies;
      }
    }
    return conversationDeclineSources(finding, conversationComments, botIdentity, writers);
  }

  /** The confirmed writers' replies with a body on the thread rooted at {@code rootId}. */
  private static List<DeclineSource> threadDeclineSources(
      Long rootId,
      Map<Long, List<GitHubReviewClient.PullRequestComment>> repliesByRoot,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    return repliesByRoot.getOrDefault(rootId, List.of()).stream()
        .filter(c -> c.user() != null && !botIdentity.matches(c.user().login()))
        .filter(c -> writers.isWriter(c.user().login(), c.authorAssociation()))
        .filter(c -> c.body() != null && !c.body().isBlank())
        .map(c -> new DeclineSource(c.id(), true, c.user().login(), c.body()))
        .toList();
  }

  private static List<DeclineSource> conversationDeclineSources(
      ReviewResponse.Finding finding,
      List<GitHubCommentClient.IssueComment> conversationComments,
      BotIdentity botIdentity,
      VerifiedWriters writers) {
    String anchor = FollowUpAnalyzer.ownContentAnchor(finding);
    if (conversationComments == null || finding.file() == null || anchor == null) {
      return List.of();
    }
    var locator = Locator.of(finding.file(), finding.line());
    var sources = new ArrayList<DeclineSource>();
    for (var comment : conversationComments) {
      if (!FollowUpAnalyzer.isMaintainerConversationComment(comment, botIdentity, writers)) {
        continue;
      }
      for (var decline : ConversationDirectives.conversationDeclines(comment.body(), botIdentity)) {
        if (locator.isNamedWithContentIn(decline.naming(), anchor)) {
          sources.add(
              new DeclineSource(comment.id(), false, comment.user().login(), decline.reason()));
        }
      }
    }
    return sources;
  }
}
