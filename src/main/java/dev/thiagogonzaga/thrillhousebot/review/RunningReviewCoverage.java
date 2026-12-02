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

import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCommentClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The GitHub reads and writes {@link ReviewDispatcher} needs to tell whether a manual {@code
 * /review} asks for a commit that a running review already covers (#1152): the pull request's head
 * right now, and the reply that answers the command instead of a second review.
 */
@ApplicationScoped
public class RunningReviewCoverage {

  private static final Logger log = LoggerFactory.getLogger(RunningReviewCoverage.class);

  private static final String ACCEPT = "application/vnd.github+json";

  /** How every reply this class posts opens, and what {@link #isReply} looks for first. */
  private static final String REPLY_OPENING = "A review of `";

  private final GitHubAuthClient authClient;
  private final GitHubPullRequestClient prClient;
  private final GitHubCommentClient commentClient;

  @Inject
  public RunningReviewCoverage(
      GitHubAuthClient authClient,
      GitHubPullRequestClient prClient,
      @RestClient GitHubCommentClient commentClient) {
    this.authClient = authClient;
    this.prClient = prClient;
    this.commentClient = commentClient;
  }

  /**
   * The pull request's head SHA as GitHub reports it now. Empty when the read fails or names no
   * head, in which case the caller queues the {@code /review} as it would without this check.
   */
  public Optional<String> currentHead(ReviewOrchestrator.ReviewRequest req) {
    try {
      var auth = authClient.getAuthHeader(req.installationId(), req.repo());
      var pr = prClient.getPullRequest(auth, ACCEPT, req.owner(), req.repo(), req.prNumber());
      var head =
          Optional.ofNullable(pr)
              .map(GitHubPullRequestClient.PullRequestDetails::head)
              .map(GitHubPullRequestClient.Ref::sha)
              .filter(sha -> !sha.isBlank());
      if (head.isEmpty()) {
        log.warn(
            "GitHub returned no head for {}/{} #{} — queueing the /review",
            req.owner(),
            req.repo(),
            req.prNumber());
      }
      return head;
    } catch (RuntimeException e) {
      log.warn(
          "Could not read the head of {}/{} #{} — queueing the /review",
          req.owner(),
          req.repo(),
          req.prNumber(),
          e);
      return Optional.empty();
    }
  }

  /**
   * Answers the {@code /review} with a note that the running review covers {@code headSha}.
   * Best-effort: a failed post is logged and the command is still not queued again.
   */
  public void notifyCovered(ReviewOrchestrator.ReviewRequest req, String headSha) {
    reply(req, coveredNotice(headSha));
  }

  /**
   * Answers a command that waited behind a review of {@code headSha} and is not run: a {@code
   * /review}, which the review just posted covers, or a {@code /summary}, which is to be asked for
   * again. Best-effort, like {@link #notifyCovered}.
   */
  public void notifyPosted(ReviewOrchestrator.ReviewRequest command, String headSha) {
    reply(command, command.forceSummary() ? summaryNotRunNotice(headSha) : postedNotice(headSha));
  }

  private void reply(ReviewOrchestrator.ReviewRequest req, String notice) {
    try {
      var auth = authClient.getAuthHeader(req.installationId(), req.repo());
      commentClient.createComment(
          auth,
          ACCEPT,
          req.owner(),
          req.repo(),
          req.prNumber(),
          new GitHubCommentClient.CreateCommentRequest(notice));
    } catch (RuntimeException e) {
      log.warn(
          "Failed to reply to /review on {}/{} #{}", req.owner(), req.repo(), req.prNumber(), e);
    }
  }

  static String postedNotice(String headSha) {
    return REPLY_OPENING
        + shortSha(headSha)
        + "` was just posted and covers this `/review`, so no second review was started."
        + " Push a new commit or comment `/review` again to review again.";
  }

  static String summaryNotRunNotice(String headSha) {
    return REPLY_OPENING
        + shortSha(headSha)
        + "` was just posted, so this `/summary` was not run."
        + " Comment `/summary` again to post the summary again.";
  }

  /** Whether {@code body} is one of the replies this class posts, by their fixed wording. */
  public static boolean isReply(String body) {
    return body.startsWith(REPLY_OPENING)
        && (body.contains("covers this `/review`")
            || body.contains("so this `/summary` was not run"));
  }

  private static String shortSha(String headSha) {
    return headSha.length() > 7 ? headSha.substring(0, 7) : headSha;
  }

  static String coveredNotice(String headSha) {
    return REPLY_OPENING
        + shortSha(headSha)
        + "` is already running and covers this `/review`, so no second review was started."
        + " Push a new commit or comment `/review` again after it finishes to review again.";
  }
}
