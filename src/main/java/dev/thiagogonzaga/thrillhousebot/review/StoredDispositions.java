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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What the stored rounds say of each finding, by the key its row carries, to compare with a row
 * still open (#1437): whether a round raised it and none closed it since, or how it was closed.
 *
 * <p>An open row of a finding the rounds closed has two readings. Its status was set before the
 * round that closed the finding, so that round's write was lost: the close stands and is written
 * now. Or it was set by that round or after it, or by a round that is not stored: the finding was
 * opened again, and only the row knows. The row's head tells them apart, and what it cannot tell is
 * read as opened again: a finding counted once more is safe, one dropped while present is not.
 */
final class StoredDispositions {

  /** A finding's close: its status, and the position, oldest first, of the round that wrote it. */
  private record Close(String status, int round) {}

  private final Set<String> open = new HashSet<>();
  private final Map<String, Close> closes = new HashMap<>();
  private final Map<String, Integer> firstRoundAt = new HashMap<>();

  /**
   * @param rounds the prior rounds' responses, newest first
   * @param heads the head each of {@code rounds} reviewed, in the same order; read as not known
   *     when the two lists differ in length
   */
  StoredDispositions(List<ReviewResponse> rounds, List<String> heads) {
    var reported = List.<ReviewResponse.Finding>of();
    for (var position = 0; position < rounds.size(); position++) {
      var newestFirst = rounds.size() - 1 - position;
      var round = rounds.get(newestFirst);
      if (!round.unrecordedFindings().isEmpty()) {
        continue;
      }
      var head = heads.size() == rounds.size() ? heads.get(newestFirst) : null;
      if (head != null) {
        firstRoundAt.putIfAbsent(head, position);
      }
      closeReported(reported, round.previousFindingsStatus(), position);
      for (var finding : round.closedEarlierRound()) {
        // The round records that it closed the finding, not whether as resolved or superseded.
        close(finding, FindingLedger.RESOLVED, position);
      }
      if (!round.findings().isEmpty()) {
        reported = round.findings();
        reported.forEach(this::raise);
      }
    }
  }

  private void closeReported(
      List<ReviewResponse.Finding> reported,
      List<ReviewResponse.PreviousFindingStatus> statuses,
      int position) {
    for (var status : statuses) {
      if (status.id() >= 1
          && status.id() <= reported.size()
          && FollowUpAnalyzer.closesStoredFinding(status)) {
        FindingLedger.rowStatus(status.status())
            .ifPresent(value -> close(reported.get(status.id() - 1), value, position));
      }
    }
  }

  private void close(ReviewResponse.Finding finding, String status, int position) {
    var key = FindingLedger.Subject.of(finding).key();
    open.remove(key);
    closes.put(key, new Close(status, position));
  }

  private void raise(ReviewResponse.Finding finding) {
    var key = FindingLedger.Subject.of(finding).key();
    open.add(key);
    closes.remove(key);
  }

  /** Whether the stored rounds account for the open {@code row}: still open there, or closed. */
  boolean accountFor(FindingLedger.Row row) {
    return open.contains(row.key()) || unwrittenClose(row).isPresent();
  }

  /**
   * The status a stored round closed the open {@code row}'s finding with, when it was not written.
   */
  Optional<String> unwrittenClose(FindingLedger.Row row) {
    var close = closes.get(row.key());
    var openedAt = firstRoundAt.get(row.status().changedHead());
    return close != null && openedAt != null && openedAt < close.round()
        ? Optional.of(close.status())
        : Optional.empty();
  }
}
