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
import dev.thiagogonzaga.thrillhousebot.webhook.ReviewTriggerFilter;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;

/**
 * Applies the draft filter to a review a limit held back, when the review is handed back. The
 * request passed the filter when its event arrived, and it does not say whether the pull request is
 * a draft now. A {@code converted_to_draft} delivery drops the held review, but a delivery can be
 * missed, so the pull request is read again here.
 *
 * <p>{@link DeferredReviewRelease} asks until a read answers for a head, starting with the first
 * hand-back that gets as far as asking, and not again after that each time a full repository queue
 * turns the head away. Nothing is read when drafts are reviewed ({@code
 * webhook.triggers.skip-drafts} off, the default). A read that fails lets the review go ahead: the
 * webhook is what normally drops it, and a review is not lost to a read that could not be made. The
 * {@link Answer} says the read was not made, so a head that comes back is read again.
 */
@ApplicationScoped
public class HeldReviewDraftCheck {

  private static final String ACCEPT = "application/vnd.github+json";

  private final ReviewTriggerFilter triggerFilter;
  private final GitHubAuthClient authClient;
  private final GitHubPullRequestClient prClient;

  @Inject
  public HeldReviewDraftCheck(
      ReviewTriggerFilter triggerFilter,
      GitHubAuthClient authClient,
      GitHubPullRequestClient prClient) {
    this.triggerFilter = triggerFilter;
    this.authClient = authClient;
    this.prClient = prClient;
  }

  /**
   * What the check found. No skip has two meanings the caller must tell apart: the question was
   * answered and the review may run, or the pull request could not be read and the question is
   * still open.
   */
  public static final class Answer {

    private static final Answer NOT_SKIPPED = new Answer(true, null);
    private static final Answer UNREAD = new Answer(false, null);

    private final boolean answered;
    private final ReviewTriggerFilter.Skip draft;

    private Answer(boolean answered, ReviewTriggerFilter.Skip draft) {
      this.answered = answered;
      this.draft = draft;
    }

    /** The pull request is not a draft, or drafts are reviewed. */
    static Answer notSkipped() {
      return NOT_SKIPPED;
    }

    /** The pull request is a draft now and drafts are not reviewed. */
    static Answer skipped(ReviewTriggerFilter.Skip draft) {
      return new Answer(true, draft);
    }

    /** The pull request could not be read. */
    static Answer unread() {
      return UNREAD;
    }

    /**
     * @return the draft skip when drafts are not reviewed and the pull request is a draft now
     */
    public Optional<ReviewTriggerFilter.Skip> skip() {
      return Optional.ofNullable(draft);
    }

    /**
     * @return false when the pull request could not be read, so whether it is a draft is not known
     */
    public boolean wasAnswered() {
      return answered;
    }
  }

  /**
   * @return the draft skip when drafts are not reviewed and the pull request is a draft now; no
   *     skip when it is not and when drafts are reviewed; no skip and not answered when it could
   *     not be read, which includes a response without a pull request in it
   */
  public Answer skipFor(ReviewOrchestrator.ReviewRequest req) {
    if (!triggerFilter.skipsDrafts()) {
      return Answer.notSkipped();
    }
    try {
      var auth = authClient.getAuthHeader(req.installationId(), req.repo());
      var pr = prClient.getPullRequest(auth, ACCEPT, req.owner(), req.repo(), req.prNumber());
      if (pr == null) {
        Log.warnf(
            "GitHub returned nothing for %s/%s #%d, so whether it is a draft is not known; handing"
                + " its held review back",
            req.owner(), req.repo(), req.prNumber());
        return Answer.unread();
      }
      return triggerFilter
          .draftSkipReason(pr.draft())
          .map(Answer::skipped)
          .orElseGet(Answer::notSkipped);
    } catch (RuntimeException e) {
      Log.warnf(
          e,
          "Could not read whether %s/%s #%d is a draft; handing its held review back",
          req.owner(),
          req.repo(),
          req.prNumber());
      return Answer.unread();
    }
  }
}
