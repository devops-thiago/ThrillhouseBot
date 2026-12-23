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

import dev.thiagogonzaga.thrillhousebot.review.ai.Throwables;

/**
 * GitHub rejected a pull request review submission.
 *
 * <p>{@link #mayHaveLanded} is set when a review create ({@code
 * ReviewPublisher.createReviewRoutes}) failed without a definite refusal (a timeout, a reset, a
 * 5xx), so the review may exist after all. Other throws, such as a batched submit whose state could
 * not be read, leave it unset. {@link #threadsLeft} counts the inline comments the round posted on
 * their own that may still be on the pull request with no review behind them (#1767), for the
 * failure notice to mention.
 */
public class ReviewPostException extends RuntimeException {

  private final boolean mayHaveLanded;
  private final int threadsLeft;

  public ReviewPostException(String message, Throwable cause) {
    this(message, cause, false, 0);
  }

  private ReviewPostException(
      String message, Throwable cause, boolean mayHaveLanded, int threadsLeft) {
    super(message, cause);
    this.mayHaveLanded = mayHaveLanded;
    this.threadsLeft = threadsLeft;
  }

  /** A post that failed without a definite refusal, so its review may have landed. */
  static ReviewPostException ambiguous(String message, Throwable cause) {
    return new ReviewPostException(message, cause, true, 0);
  }

  /**
   * This failure, saying {@code count} inline comments the round posted on their own may remain.
   * The copy keeps the message, the cause, the stack trace and what was suppressed.
   */
  ReviewPostException leavingThreads(int count) {
    var copy = new ReviewPostException(getMessage(), getCause(), mayHaveLanded, count);
    copy.setStackTrace(getStackTrace());
    for (var suppressed : getSuppressed()) {
      copy.addSuppressed(suppressed);
    }
    return copy;
  }

  boolean mayHaveLanded() {
    return mayHaveLanded;
  }

  int threadsLeft() {
    return threadsLeft;
  }

  /** How many inline comments the failed round left behind, wherever the failure wrapped it. */
  static int threadsLeftIn(Throwable failure) {
    return Throwables.findCause(failure, ReviewPostException.class)
        .map(ReviewPostException::threadsLeft)
        .orElse(0);
  }
}
