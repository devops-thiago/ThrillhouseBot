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
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Withdraws the bot's approval when commits are pushed after it, or when a pull request is reopened
 * on a head other than the one it approved. An approval is given for one head; once the head moves,
 * GitHub goes on counting it until someone dismisses it, and the review of the new head may run
 * late, fail or never run (a draft, a label or branch filter, a paused pull request, a restart
 * while the review waits for a limit). So a {@code synchronize} or {@code reopened} event dismisses
 * the bot's standing approvals at once, whether or not a review follows. The model is never called.
 *
 * <p>Runs on the dispatcher's per-pull-request worker, before the review the same push queued and
 * after any review in flight, so an approval that review is about to post is seen here. One attempt
 * costs one listing of the pull request's reviews ({@link ReviewListing}), and, when that listing
 * holds a standing approval of the bot's, one read of the pull request and one call per approval
 * dismissed. A listing with no approval that was not read in full also costs the read of the pull
 * request, which tells whether it is closed. The head is the one that read gives, never the
 * event's: a delivery can arrive late, out of order or again after the head moved, and the worker
 * keeps only the last of the events that wait, so the approval to keep is the one for the head the
 * pull request has now.
 *
 * <p>An attempt concludes the withdrawal when something was established: every standing approval
 * was dismissed; the bot has an approval of the head GitHub reports; a read known to be complete
 * shows the bot has no approval; the pull request is closed, where an approval gates nothing; or
 * GitHub refused the dismissal for want of permission (a 403 that is not a throttle), which is
 * final for this head and logged once at warn by the walk, which stops there. Anything else throws
 * {@link NotConcluded}: the credential, the listing, the read of the bot's own approvals past the
 * listing's limit, the pull request or a dismissal failed. A 404 or a 422 on a dismissal is such a
 * failure: it is about one review, and the next attempt's fresh listing shows whether that review
 * is gone or dismissed. A read that is not known to be complete concludes nothing, whatever else it
 * showed, a refusal included; the one exception is a closed pull request, where nothing is left to
 * withdraw for. A failed read is never taken for "nothing to dismiss", and nothing is ever
 * dismissed on the strength of one: a head that could not be read dismisses nothing. {@link
 * ReviewDispatcher} makes the attempts and the later retries.
 *
 * <p>Nothing is dismissed while the bot has a standing approval of the current head, so a
 * force-push back to the approved commit keeps it. Otherwise every standing approval goes, through
 * the walk a round that does not approve uses ({@link ReviewPublisher#withdrawApprovalsAfterPush}).
 * A review of the new head that approves posts a new approval as usual. A dismissal also makes the
 * rate limiter forget the head its last review covered and the head it last had a review posted for
 * ({@link AutoReviewRateLimiter#forgetCoveredHead}), so a head that returns to the commit whose
 * approval was just withdrawn is reviewed when the window closes, or when a draft is marked ready
 * on it, not skipped as already reviewed. The same is done when the listing shows that head's
 * approval already dismissed, which is what GitHub's own "Dismiss stale pull request approvals"
 * setting leaves for this to find.
 */
@ApplicationScoped
public class ApprovalOnPush {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String CLOSED = "closed";

  /** One push to act on: the pull request, the head the event reported, the installation. */
  public record Push(
      String owner, String repo, int prNumber, String headSha, long installationId) {}

  /**
   * An attempt that established none of the things that conclude a withdrawal, because a read or a
   * dismissal failed in a way a later attempt may not. The approval may still stand on a head
   * nobody reviewed.
   */
  public static final class NotConcluded extends RuntimeException {
    private static final long serialVersionUID = 1L;

    NotConcluded(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private final GitHubAuthClient authClient;
  private final ReviewListing reviewListing;
  private final GitHubPullRequestClient prClient;
  private final ReviewPublisher reviewPublisher;
  private final AutoReviewRateLimiter autoReviewRateLimiter;

  @Inject
  public ApprovalOnPush(
      GitHubAuthClient authClient,
      ReviewListing reviewListing,
      GitHubPullRequestClient prClient,
      ReviewPublisher reviewPublisher,
      AutoReviewRateLimiter autoReviewRateLimiter) {
    this.authClient = authClient;
    this.reviewListing = reviewListing;
    this.prClient = prClient;
    this.reviewPublisher = reviewPublisher;
    this.autoReviewRateLimiter = autoReviewRateLimiter;
  }

  /** What one attempt read: the credential and the bot's standing approvals. */
  private record Standing(
      String auth, List<GitHubReviewClient.ReviewResponse> approvals, boolean complete) {}

  /**
   * Dismisses the bot's standing approvals on the pushed pull request unless one of them is for its
   * head, or the pull request is closed.
   *
   * @throws NotConcluded when the attempt established none of the things that conclude a
   *     withdrawal; nothing is logged here, the caller says what becomes of it
   */
  @ActivateRequestContext
  public void withdraw(Push push) {
    var standing = standingApprovals(push);
    if (standing.approvals().isEmpty() && standing.complete()) {
      return;
    }
    // Read only when there is an approval to act on, or when the listing was not read in full:
    // a closed pull request ends the matter whatever was read.
    var pullRequest = pullRequest(standing.auth(), push);
    if (CLOSED.equalsIgnoreCase(pullRequest.state())) {
      Log.infof(
          "Leaving the bot's approval on %s/%s #%d — the pull request is closed",
          push.owner(), push.repo(), push.prNumber());
      return;
    }
    if (standing.approvals().isEmpty()) {
      // Open, with no approval listed and the listing not read in full: one may stand outside it.
      throw approvalsNotAllRead(push);
    }
    var head = headOf(pullRequest, push);
    if (approves(standing.approvals(), head)) {
      logKeptForAnotherHead(push, head);
      concludeWhenComplete(push, standing);
      return;
    }
    var walk =
        reviewPublisher.withdrawApprovalsAfterPush(
            standing.auth(),
            push.owner(),
            push.repo(),
            push.prNumber(),
            head,
            standing.approvals());
    if (walk.dismissed()) {
      // The commit the last automatic review covered has no approval any more: if the head comes
      // back to it inside the rate window, it is reviewed again when the window closes.
      autoReviewRateLimiter.forgetCoveredHead(push.owner(), push.repo(), push.prNumber());
    }
    if (walk.failed()) {
      throw notConcluded(push, "an approval of the bot's could not be dismissed", null);
    }
    // A refusal for want of permission is final for this head, and so is having dismissed them
    // all; neither concludes anything when approvals outside the listing were never read.
    concludeWhenComplete(push, standing);
  }

  /** The credential and the bot's standing approvals, or {@link NotConcluded} when one fails. */
  private Standing standingApprovals(Push push) {
    String auth;
    ReviewListing.Listed listed;
    try {
      auth = authClient.getAuthHeader(push.installationId(), push.repo());
      listed = reviewListing.read(auth, push.owner(), push.repo(), push.prNumber());
    } catch (RuntimeException e) {
      throw notConcluded(
          push,
          "the pull request's reviews could not be listed, so the bot's earlier approvals could"
              + " not be checked",
          e);
    }
    var approvals =
        listed.reviews().stream().filter(reviewPublisher::isStandingBotApproval).toList();
    forgetCoveredHeadDismissedElsewhere(push, listed.reviews(), approvals);
    return new Standing(auth, approvals, listed.approvalsComplete());
  }

  /** Ends an attempt that left no approval to act on: concluded only when every one was read. */
  private static void concludeWhenComplete(Push push, Standing standing) {
    if (!standing.complete()) {
      throw approvalsNotAllRead(push);
    }
  }

  private static NotConcluded approvalsNotAllRead(Push push) {
    return notConcluded(
        push, "the bot's own approvals outside the reviews listed could not all be read", null);
  }

  private static NotConcluded notConcluded(Push push, String what, Throwable cause) {
    return new NotConcluded(
        "The withdrawal of the bot's approval on %s/%s #%d after the event for %s is not concluded: %s"
            .formatted(push.owner(), push.repo(), push.prNumber(), push.headSha(), what),
        cause);
  }

  private static void logKeptForAnotherHead(Push push, String head) {
    if (!head.equalsIgnoreCase(push.headSha())) {
      Log.infof(
          "Keeping the approval of %s on %s/%s #%d — the head moved on from the pushed %s to it",
          head, push.owner(), push.repo(), push.prNumber(), push.headSha());
    }
  }

  /**
   * Makes the rate limiter forget the head its last review covered when the bot's approval of that
   * head was dismissed by someone else and none stands for it now. With "Dismiss stale pull request
   * approvals" on, GitHub dismisses the approval at the push, before this runs, so there is nothing
   * left here to dismiss; without this the head would stay covered, and a force-push back to it
   * inside the window would be skipped as reviewed with no approval left. A covered head whose
   * approval still stands, or that has no dismissed review of the bot's, stays covered. One the bot
   * reviewed again without approving after such a dismissal is forgotten as well: telling the two
   * apart would need the order of its reviews, and one more review is the cheaper mistake.
   */
  private void forgetCoveredHeadDismissedElsewhere(
      Push push,
      List<GitHubReviewClient.ReviewResponse> reviews,
      List<GitHubReviewClient.ReviewResponse> approvals) {
    var dismissed =
        reviews.stream()
            .filter(reviewPublisher::isDismissedBotReview)
            .map(GitHubReviewClient.ReviewResponse::commitId)
            .filter(sha -> sha != null && !approves(approvals, sha))
            .map(sha -> sha.toLowerCase(Locale.ROOT))
            .collect(Collectors.toSet());
    if (!dismissed.isEmpty()) {
      autoReviewRateLimiter.forgetCoveredHead(
          push.owner(),
          push.repo(),
          push.prNumber(),
          covered -> dismissed.contains(covered.toLowerCase(Locale.ROOT)));
    }
  }

  private static boolean approves(List<GitHubReviewClient.ReviewResponse> approvals, String head) {
    return approvals.stream().anyMatch(approval -> head.equalsIgnoreCase(approval.commitId()));
  }

  /** The pull request as GitHub has it now, or {@link NotConcluded} when it cannot be read. */
  private GitHubPullRequestClient.PullRequestDetails pullRequest(String auth, Push push) {
    GitHubPullRequestClient.PullRequestDetails details;
    try {
      details = prClient.getPullRequest(auth, ACCEPT, push.owner(), push.repo(), push.prNumber());
    } catch (RuntimeException e) {
      throw notConcluded(push, "the pull request's head could not be read", e);
    }
    if (details == null) {
      throw notConcluded(push, "the pull request came back empty", null);
    }
    return details;
  }

  /** The head the read gave, or {@link NotConcluded} when it names no commit. */
  private static String headOf(GitHubPullRequestClient.PullRequestDetails pullRequest, Push push) {
    return Optional.ofNullable(pullRequest.head())
        .map(GitHubPullRequestClient.Ref::sha)
        .filter(sha -> !sha.isBlank())
        .orElseThrow(
            () -> notConcluded(push, "the pull request's head came back without a commit", null));
  }
}
