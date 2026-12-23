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

import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions;
import dev.thiagogonzaga.thrillhousebot.dashboard.InterruptedSessions.Interrupted;
import dev.thiagogonzaga.thrillhousebot.github.AllowedAccounts;
import dev.thiagogonzaga.thrillhousebot.github.GitHubAuthClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.PullRequestDetails;
import dev.thiagogonzaga.thrillhousebot.webhook.PrPauseService;
import dev.thiagogonzaga.thrillhousebot.webhook.ReviewTriggerFilter;
import dev.thiagogonzaga.thrillhousebot.webhook.WebhookPayload;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Decides whether a review a restart interrupted is run again, from the pull request as it is now
 * (#1879), and tidies what the review left behind whether or not it is: the check run in progress
 * and the findings it had posted. A read that fails throws, and nothing was decided then.
 *
 * <p>An automatic review passes the filters its event would pass today. One a command asked for
 * bypasses them, as the command did: the bot checked that person's permission when it took the
 * command, and nothing stored could check it again. A pause and a closed pull request stop both.
 */
@ApplicationScoped
class InterruptedReviewCheck {

  private static final String ACCEPT = "application/vnd.github+json";
  private static final String CLOSED = "closed";

  private final InterruptedSessions sessions;
  private final InterruptedRounds rounds;
  private final LeftOverCheckRuns checkRuns;
  private final AllowedAccounts allowedAccounts;
  private final PrPauseService pauses;
  private final ReviewTriggerFilter triggerFilter;
  private final PullRequestLabelGate labelGate;
  private final GitHubAuthClient authClient;
  private final GitHubPullRequestClient prClient;
  private final ReviewSkipEmitter skipEmitter;

  @Inject
  InterruptedReviewCheck(
      InterruptedSessions sessions,
      InterruptedRounds rounds,
      LeftOverCheckRuns checkRuns,
      AllowedAccounts allowedAccounts,
      PrPauseService pauses,
      ReviewTriggerFilter triggerFilter,
      PullRequestLabelGate labelGate,
      GitHubAuthClient authClient,
      GitHubPullRequestClient prClient,
      ReviewSkipEmitter skipEmitter) {
    this.sessions = sessions;
    this.rounds = rounds;
    this.checkRuns = checkRuns;
    this.allowedAccounts = allowedAccounts;
    this.pauses = pauses;
    this.triggerFilter = triggerFilter;
    this.labelGate = labelGate;
    this.authClient = authClient;
    this.prClient = prClient;
    this.skipEmitter = skipEmitter;
  }

  /**
   * What becomes of an interrupted review.
   *
   * @param rerun the request that reviews its pull request again at its current head, or empty when
   *     it is not to be reviewed again, which is logged with its reason
   * @param toConclude what it had posted, when GitHub failed to take that as the end of its check
   *     run and {@link #conclude} is to be asked again
   */
  record Decision(
      Optional<ReviewOrchestrator.ReviewRequest> rerun,
      Optional<InterruptedRounds.Posted> toConclude) {}

  /** Decides about {@code session}, after tidying what it left behind. */
  Decision decide(Interrupted session, LeftOverCheckRuns.Restart restart) {
    if (!allowedAccounts.allows(session.owner())) {
      return new Decision(
          leave(session, "its account is not one the bot serves"), Optional.empty());
    }
    var auth = authClient.getAuthHeader(session.scope().installationId(), session.repo());
    if (read(auth, session).repositoryId() != session.scope().repositoryId()) {
      // The name is another repository's now, and nothing on it is this review's.
      return new Decision(leave(session, "its repository has another name"), Optional.empty());
    }
    var reviewedSince = sessions.nextStart(session).isPresent();
    var posted = reviewedSince ? rounds.postedBy(auth, session) : rounds.settle(auth, session);
    var concluded = checkRuns.conclude(auth, session, posted, restart);
    return new Decision(
        rerunOf(auth, session, reviewedSince, posted),
        concluded ? Optional.empty() : Optional.of(posted));
  }

  /** Asks again for the check run {@link #decide} could not conclude; {@code false} as there. */
  boolean conclude(
      Interrupted session, InterruptedRounds.Posted posted, LeftOverCheckRuns.Restart restart) {
    var auth = authClient.getAuthHeader(session.scope().installationId(), session.repo());
    return checkRuns.conclude(auth, session, posted, restart);
  }

  private Optional<ReviewOrchestrator.ReviewRequest> rerunOf(
      String auth, Interrupted session, boolean reviewedSince, InterruptedRounds.Posted posted) {
    if (session.isRerun()) {
      return leave(session, "it was a re-run already, and a review is run again once");
    }
    if (reviewedSince) {
      return leave(session, "the pull request was reviewed since");
    }
    // Read again, last: settling and concluding take calls of their own, and the pull request can
    // be closed, converted to draft or pushed to meanwhile.
    var pr = read(auth, session);
    if (posted.hasVerdict() && session.commitSha().equalsIgnoreCase(pr.head().sha())) {
      return leave(session, "its review had been posted");
    }
    return ruledOut(auth, session, pr) ? Optional.empty() : Optional.of(request(session, pr));
  }

  private PullRequestDetails read(String auth, Interrupted session) {
    return prClient.getPullRequest(
        auth, ACCEPT, session.owner(), session.repo(), session.prNumber());
  }

  private static Optional<ReviewOrchestrator.ReviewRequest> leave(
      Interrupted session, String reason) {
    Log.infof(
        "Not running the interrupted review of %s #%d again: %s",
        session.repository(), session.prNumber(), reason);
    return Optional.empty();
  }

  /** Whether the pull request's state stops the review, which is counted as a skip then. */
  private boolean ruledOut(String auth, Interrupted session, PullRequestDetails pr) {
    if (CLOSED.equals(pr.state())) {
      skip(session, ReviewSkipReason.PULL_REQUEST_CLOSED, "the pull request was closed or merged");
      return true;
    }
    if (pauses.isPaused(session.scope(), session.owner(), session.repo(), session.prNumber())) {
      skip(session, ReviewSkipReason.PAUSED, "PR is paused via /pause");
      return true;
    }
    if (session.byCommand()) {
      return false;
    }
    var filtered = triggerFilter.skipReason(asEvent(session, pr), () -> labels(auth, session));
    filtered.ifPresent(skip -> skip(session, skip.reason(), skip.detail()));
    return filtered.isPresent();
  }

  private void skip(Interrupted session, ReviewSkipReason reason, String detail) {
    skipEmitter.recordSkip(
        reason,
        session.scope().installationId(),
        session.owner(),
        session.repo(),
        session.prNumber(),
        detail + "; the review a restart interrupted is not run again");
  }

  /** The labels as they are now. Unread, they decide nothing, so the check is made again. */
  private List<String> labels(String auth, Interrupted session) {
    return labelGate
        .currentLabels(auth, session.owner(), session.repo(), session.prNumber())
        .orElseThrow(() -> new IllegalStateException("the pull request's labels were not read"));
  }

  /** The pull request as an event would describe it now, for the trigger filters. */
  private static WebhookPayload.PullRequest asEvent(Interrupted session, PullRequestDetails pr) {
    return new WebhookPayload.PullRequest(
        session.prNumber(),
        pr.title(),
        new WebhookPayload.Head(pr.head().sha(), pr.head().ref()),
        new WebhookPayload.Base(pr.base().sha(), pr.base().ref()),
        pr.author() == null ? null : new WebhookPayload.User(pr.author(), 0),
        pr.body(),
        pr.draft(),
        List.of());
  }

  /**
   * The review of the pull request's current head. A head pushed while the bot was down got no
   * review of its own, or {@link InterruptedSessions#nextStart} would have found it.
   */
  private static ReviewOrchestrator.ReviewRequest request(
      Interrupted session, PullRequestDetails pr) {
    return ReviewOrchestrator.ReviewRequest.builder(
            session.owner(), session.repo(), session.prNumber())
        .commitSha(pr.head().sha())
        .prTitle(pr.title())
        .prDescription(Objects.requireNonNullElse(pr.body(), ""))
        .baseSha(pr.base().sha())
        .baseRef(pr.base().ref())
        .defaultBranch(Objects.requireNonNullElse(pr.defaultBranch(), ""))
        .installationId(session.scope().installationId())
        .repositoryId(session.scope().repositoryId())
        .manualTrigger(session.byCommand())
        .rerunOf(session.publicId())
        .build();
  }
}
