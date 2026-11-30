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
 * after any review in flight, so an approval that review is about to post is seen here. It costs
 * one listing of the pull request's reviews per attempt ({@link ReviewListing}), and, when that
 * listing holds a standing approval of the bot's, one read of the pull request's head: a delivery
 * can arrive late, out of order or again after the head moved, and the worker keeps only the last
 * of the events that wait, so the approval to keep is the one for the head the pull request has
 * now, whatever commit the event names.
 *
 * <p>A withdrawal is concluded only by something that was established: every standing approval was
 * dismissed, or the bot has an approval of the head GitHub reports, or a read that is known to be
 * complete shows the bot has no approval. Anything else throws {@link NotConcluded}: the
 * credential, the listing, the read of the bot's own approvals past the listing's limit, the head
 * or a dismissal failed. A failed read is never taken for "nothing to dismiss". The dispatcher
 * tries again and keeps the withdrawal owed until one attempt concludes ({@link ReviewDispatcher}).
 *
 * <p>Nothing is dismissed while the bot has a standing approval of the current head, so a
 * force-push back to the approved commit keeps it. Otherwise every standing approval goes, through
 * the walk a round that does not approve uses ({@link ReviewPublisher#withdrawApprovalsAfterPush}).
 * A head that cannot be read dismisses nothing here: {@link #withdraw} says so and the dispatcher
 * asks again. Only when its attempts are used up does it call {@link #withdrawWithHeadUnconfirmed},
 * which dismisses the approvals under a reason that says the head could not be confirmed, because
 * an approval left on code nobody reviewed is the worse outcome.
 *
 * <p>A review of the new head that approves posts a new approval as usual. A dismissal also makes
 * the rate limiter forget the head its last review covered ({@link
 * AutoReviewRateLimiter#forgetCoveredHead}), so a head that returns to the commit whose approval
 * was just withdrawn is reviewed when the window closes, not skipped as already reviewed. The same
 * is done when the listing shows that head's approval already dismissed, which is what GitHub's own
 * "Dismiss stale pull request approvals" setting leaves for this to find.
 */
@ApplicationScoped
public class ApprovalOnPush {

  private static final String ACCEPT = "application/vnd.github+json";

  /** One push to act on: the pull request, the head the event reported, the installation. */
  public record Push(
      String owner, String repo, int prNumber, String headSha, long installationId) {}

  /** Why an attempt did not conclude a withdrawal. */
  public enum Unconcluded {
    /** A read or a dismissal failed in a way another attempt may not. */
    FAILED,
    /** GitHub refused a dismissal for want of permission; another attempt now meets the same. */
    REFUSED,
    /** Every read worked but the head's, and nothing was dismissed. */
    HEAD_UNREAD
  }

  /**
   * An attempt that established none of the three things that conclude a withdrawal. The approval
   * may still stand on a head nobody reviewed, so the withdrawal stays owed.
   */
  public static final class NotConcluded extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final Unconcluded reason;

    NotConcluded(Unconcluded reason, String message, Throwable cause) {
      super(message, cause);
      this.reason = reason;
    }

    public Unconcluded reason() {
      return reason;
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
   * head. The head is the one read from GitHub here, never the event's: events arrive late and out
   * of order, the worker keeps one of those that wait, and the commit an event names can be one the
   * bot approved while the pull request has moved on.
   *
   * @throws NotConcluded when the attempt established neither that the approvals are dismissed, nor
   *     that one is of the head, nor that there is none; the failure is logged at warn here
   */
  @ActivateRequestContext
  public void withdraw(Push push) {
    var standing = standingApprovals(push);
    if (standing.approvals().isEmpty()) {
      concludeWhenComplete(push, standing);
      return;
    }
    var head = currentHead(standing.auth(), push);
    if (approves(standing.approvals(), head)) {
      logKeptForAnotherHead(push, head);
      concludeWhenComplete(push, standing);
      return;
    }
    conclude(
        push,
        standing,
        reviewPublisher.withdrawApprovalsAfterPush(
            standing.auth(),
            push.owner(),
            push.repo(),
            push.prNumber(),
            head,
            standing.approvals()));
  }

  /**
   * Dismisses the bot's standing approvals without reading the head, for a caller whose attempts at
   * {@link #withdraw} all ended {@link Unconcluded#HEAD_UNREAD}. The reviews are listed again, so
   * an approval dismissed meanwhile is not tried twice, and the reason beside each dismissal says
   * that the head could not be confirmed.
   *
   * @throws NotConcluded as {@link #withdraw} does, except for the head
   */
  @ActivateRequestContext
  public void withdrawWithHeadUnconfirmed(Push push) {
    var standing = standingApprovals(push);
    if (standing.approvals().isEmpty()) {
      concludeWhenComplete(push, standing);
      return;
    }
    conclude(
        push,
        standing,
        reviewPublisher.withdrawApprovalsWithHeadUnread(
            standing.auth(), push.owner(), push.repo(), push.prNumber(), standing.approvals()));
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
          Unconcluded.FAILED,
          "the pull request's reviews could not be listed, so the bot's earlier approvals could"
              + " not be checked",
          e);
    }
    var approvals =
        listed.reviews().stream().filter(reviewPublisher::isStandingBotApproval).toList();
    forgetCoveredHeadDismissedElsewhere(push, listed.reviews(), approvals);
    return new Standing(auth, approvals, listed.approvalsComplete());
  }

  /** Ends an attempt that dismissed nothing: concluded only when every approval was read. */
  private static void concludeWhenComplete(Push push, Standing standing) {
    if (!standing.complete()) {
      throw notConcluded(
          push,
          Unconcluded.FAILED,
          "the bot's own approvals outside the reviews listed could not all be read",
          null);
    }
  }

  /** Ends an attempt that walked the approvals: concluded only when none of them is left. */
  private void conclude(Push push, Standing standing, ApprovalWithdrawals.Walk walk) {
    if (walk.dismissed()) {
      // The commit the last automatic review covered has no approval any more: if the head comes
      // back to it inside the rate window, it is reviewed again when the window closes.
      autoReviewRateLimiter.forgetCoveredHead(push.owner(), push.repo(), push.prNumber());
    }
    if (walk.refused()) {
      throw notConcluded(
          push, Unconcluded.REFUSED, "GitHub does not let the bot dismiss its approval", null);
    }
    if (walk.failed()) {
      throw notConcluded(
          push, Unconcluded.FAILED, "an approval of the bot's could not be dismissed", null);
    }
    concludeWhenComplete(push, standing);
  }

  private static NotConcluded notConcluded(
      Push push, Unconcluded reason, String what, Throwable cause) {
    var message =
        "The withdrawal of the bot's approval on %s/%s #%d after the event for %s is not concluded: %s"
            .formatted(push.owner(), push.repo(), push.prNumber(), push.headSha(), what);
    Log.warnf(
        cause, "%s — an approval the bot gave may still count; the withdrawal stays owed", message);
    return new NotConcluded(reason, message, cause);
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

  /** The pull request's head now, or {@link NotConcluded} when it cannot be read. */
  private String currentHead(String auth, Push push) {
    Optional<String> head;
    try {
      head =
          Optional.ofNullable(
                  prClient.getPullRequest(auth, ACCEPT, push.owner(), push.repo(), push.prNumber()))
              .map(GitHubPullRequestClient.PullRequestDetails::head)
              .map(GitHubPullRequestClient.Ref::sha)
              .filter(sha -> !sha.isBlank());
    } catch (RuntimeException e) {
      throw notConcluded(
          push, Unconcluded.HEAD_UNREAD, "the pull request's head could not be read", e);
    }
    return head.orElseThrow(
        () ->
            notConcluded(
                push,
                Unconcluded.HEAD_UNREAD,
                "the pull request's head came back without a commit",
                null));
  }
}
