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

/**
 * Structured reason code for why an automatic review was skipped. Every automatic skip path emits
 * one of these through {@link ReviewSkipEmitter} so operators can tell "the bot chose not to run"
 * apart from "the bot missed findings".
 */
public enum ReviewSkipReason {
  /** GitHub redelivered a webhook with an already-seen delivery id. */
  DUPLICATE_DELIVERY,
  /** The PR was silenced with {@code /pause}. */
  PAUSED,
  /** The PR is a draft and {@code webhook.triggers.skip-drafts} is enabled. */
  DRAFT,
  /** The base branch matches {@code webhook.triggers.ignored-base-branches}. */
  IGNORED_BASE_BRANCH,
  /** The base branch is not in the {@code webhook.triggers.base-branches} allowlist. */
  BASE_BRANCH_NOT_ALLOWED,
  /** The PR carries a label from {@code webhook.triggers.excluded-labels}. */
  EXCLUDED_LABEL,
  /** The PR has none of the {@code webhook.triggers.required-labels}. */
  MISSING_REQUIRED_LABEL,
  /** The PR was opened by a login in {@code webhook.triggers.excluded-authors}. */
  EXCLUDED_AUTHOR,
  /**
   * An automatic review of the same head completed within {@code review.auto-review-min-interval}.
   * An event for another head is kept to be reviewed when the window closes ({@link
   * DeferredReviews}), and is counted here when it could not be kept.
   */
  RATE_LIMITED,
  /**
   * The review executor rejected the task (it is shutting down), or a review a limit held back kept
   * failing to be handed back until {@link DeferredReviews} gave it up.
   */
  DISPATCH_REJECTED,
  /**
   * The PR head moved while the review ran, so the finished run abandoned its post — the coalesced
   * run for the new head covers it (#704).
   */
  HEAD_MOVED,
  /**
   * As many automatic reviews of the repository were waiting for a slot as {@code
   * review.auto-review-max-queued-per-repo} allows, and the review could not be kept to ask again
   * later ({@link DeferredReviews}).
   */
  REPOSITORY_QUEUE_FULL,
  /**
   * The pull request was closed or merged before the review a limit held back for it ({@link
   * DeferredReviews}) had started.
   */
  PULL_REQUEST_CLOSED,
  /**
   * A manual {@code /review} of the same head was posted while this automatic review waited behind
   * it, so the head is not reviewed a second time.
   */
  ALREADY_REVIEWED,
  /**
   * A review a restart interrupted ({@link InterruptedReviewRerun}) was not run again, because its
   * pull request could not be read: GitHub kept failing, or refused.
   */
  INTERRUPTED_NOT_RERUN
}
