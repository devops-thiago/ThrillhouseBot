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

import java.util.List;

/**
 * Summary requests for tests that publish a summary without a review round around it: no diff, no
 * reviewed commit, no previous round and no inline comment on the pull request. Each goes through
 * {@link ReviewPublisher#publishSummary(ReviewPublisher.SummaryRequest)}, the entry point a review
 * uses.
 */
final class SummaryRequests {

  private SummaryRequests() {}

  /** A summary of {@code result} that fingerprints no pull request text. */
  static ReviewPublisher.SummaryRequest of(
      String auth, String owner, String repo, int prNumber, ReviewResult result, boolean force) {
    return of(auth, owner, repo, prNumber, result, force, null);
  }

  /** A summary of {@code result} whose marker fingerprints {@code prText}. */
  static ReviewPublisher.SummaryRequest of(
      String auth,
      String owner,
      String repo,
      int prNumber,
      ReviewResult result,
      boolean force,
      String prText) {
    return new ReviewPublisher.SummaryRequest(
        auth,
        owner,
        repo,
        prNumber,
        result,
        force,
        prText,
        null,
        null,
        List.of(),
        InlineComments.NONE);
  }
}
