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
 * one listing of the pull request's reviews per push ({@link ReviewListing}), and, when that
 * listing holds a standing approval of the bot's, one read of the pull request's head: a delivery
 * can arrive late, out of order or again after the head moved, and the worker keeps only the last
 * of the events that wait, so the approval to keep is the one for the head the pull request has
 * now, whatever commit the event names. A head that cannot be read keeps no approval: an event for
 * another commit dismisses as before, and an event for the approved commit dismisses too, because
 * an approval left on code nobody reviewed is the worse outcome.
 *
 * <p>Nothing is dismissed while the bot has a standing approval of the current head, so a
 * force-push back to the approved commit keeps it. Otherwise every standing approval goes, through
 * the walk a round that does not approve uses ({@link ReviewPublisher#withdrawApprovalsAfterPush}).
 * A review of the new head that approves posts a new approval as usual. A dismissal also makes the
 * rate limiter forget the head its last review covered ({@link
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

  /**
   * Dismisses the bot's standing approvals on the pushed pull request unless one of them is for its
   * head. The head is the one read from GitHub here, never the event's by itself: events arrive
   * late and out of order, the worker keeps one of those that wait, and the commit an event names
   * can be one the bot approved while the pull request has moved on. A listing that fails is logged
   * at warn and dismisses nothing; the caller catches whatever else goes wrong, so the review of
   * the new head runs either way.
   */
  @ActivateRequestContext
  public void withdraw(Push push) {
    var auth = authClient.getAuthHeader(push.installationId(), push.repo());
    var reviews = listedReviews(auth, push);
    var approvals = reviews.stream().filter(reviewPublisher::isStandingBotApproval).toList();
    forgetCoveredHeadDismissedElsewhere(push, reviews, approvals);
    if (approvals.isEmpty()) {
      return;
    }
    var head = currentHead(auth, push);
    var approvedHead = head.filter(sha -> approves(approvals, sha));
    if (approvedHead.isPresent()) {
      logKeptForAnotherHead(push, approvedHead.get());
      return;
    }
    if (dismiss(auth, push, head, approvals)) {
      // The commit the last automatic review covered has no approval any more: if the head comes
      // back to it inside the rate window, it is reviewed again when the window closes.
      autoReviewRateLimiter.forgetCoveredHead(push.owner(), push.repo(), push.prNumber());
    }
  }

  private static void logKeptForAnotherHead(Push push, String head) {
    if (!head.equalsIgnoreCase(push.headSha())) {
      Log.infof(
          "Keeping the approval of %s on %s/%s #%d — the head moved on from the pushed %s to it",
          head, push.owner(), push.repo(), push.prNumber(), push.headSha());
    }
  }

  /**
   * Dismisses {@code approvals}, none of which is known to be for the head. With the head read, or
   * with an event for a commit the bot did not approve, the reason names the commit that has no
   * review. With no head read and an event for a commit the bot did approve, nothing says that
   * commit is still the head, so the approval goes too, under a reason that names no commit.
   */
  private boolean dismiss(
      String auth,
      Push push,
      Optional<String> head,
      List<GitHubReviewClient.ReviewResponse> approvals) {
    if (head.isEmpty() && approves(approvals, push.headSha())) {
      return reviewPublisher.withdrawApprovalsWithHeadUnread(
          auth, push.owner(), push.repo(), push.prNumber(), approvals);
    }
    return reviewPublisher.withdrawApprovalsAfterPush(
        auth, push.owner(), push.repo(), push.prNumber(), head.orElse(push.headSha()), approvals);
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

  /**
   * The pull request's reviews, oldest first; empty when the listing failed. They come from {@link
   * ReviewListing}, which also reads the bot's approvals older than the listing's limit.
   */
  private List<GitHubReviewClient.ReviewResponse> listedReviews(String auth, Push push) {
    List<GitHubReviewClient.ReviewResponse> reviews;
    try {
      reviews = reviewListing.list(auth, push.owner(), push.repo(), push.prNumber());
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Could not list the reviews on %s/%s #%d after the push of %s: the bot's earlier"
              + " approvals could not be checked, so none is dismissed now and one it gave still"
              + " counts until a later push or review withdraws it or someone dismisses it",
          push.owner(),
          push.repo(),
          push.prNumber(),
          push.headSha());
      return List.of();
    }
    return reviews;
  }

  private static boolean approves(List<GitHubReviewClient.ReviewResponse> approvals, String head) {
    return approvals.stream().anyMatch(approval -> head.equalsIgnoreCase(approval.commitId()));
  }

  /** The pull request's head now; empty when it cannot be read, which is logged at warn. */
  private Optional<String> currentHead(String auth, Push push) {
    Optional<String> head;
    try {
      head =
          Optional.ofNullable(
                  prClient.getPullRequest(auth, ACCEPT, push.owner(), push.repo(), push.prNumber()))
              .map(GitHubPullRequestClient.PullRequestDetails::head)
              .map(GitHubPullRequestClient.Ref::sha)
              .filter(sha -> !sha.isBlank());
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Could not re-read the head of %s/%s #%d after the push of %s — no approval is kept on"
              + " the word of the event alone",
          push.owner(),
          push.repo(),
          push.prNumber(),
          push.headSha());
      return Optional.empty();
    }
    if (head.isEmpty()) {
      Log.warnf(
          "The head of %s/%s #%d came back without a commit after the push of %s — no approval is"
              + " kept on the word of the event alone",
          push.owner(), push.repo(), push.prNumber(), push.headSha());
    }
    return head;
  }
}
