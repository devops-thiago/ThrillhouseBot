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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * What must hold between two consecutive review rounds of one pull request, whatever the findings
 * read like. Each check compares a round's statuses, which the verdict is counted from, with the
 * open set the round before it listed, which is read from that round's own result: neither side is
 * derived from the other.
 */
final class OpenSetInvariants {

  private static final Set<String> CLOSING = Set.of("resolved", "justified", "superseded");

  private OpenSetInvariants() {}

  /** The key the manifest and a thread's marker carry for a finding. */
  static String key(String file, int line, String title) {
    return SuggestionFormatter.findingKey(file, line, title);
  }

  /** The open set a round lists, each entry's key mapped to its severity and confidence. */
  static Map<String, String> openSet(ReviewResult result) {
    var open = new TreeMap<String, String>();
    for (var finding : PrSummaryGenerator.currentState(result).result().findings()) {
      var previous =
          open.put(
              key(finding.file(), finding.line(), finding.title()),
              finding.risk() + "/" + finding.confidence());
      assertEquals(null, previous, "listed twice: " + finding.title());
    }
    return open;
  }

  /**
   * The finding each status of {@code result} is about, by key; a status naming none is left out.
   */
  private static List<String> statusKeys(
      ReviewResult result, List<ReviewResponse.Finding> previous, Set<String> statuses) {
    var keys = new ArrayList<String>();
    for (var status : result.previousStatuses()) {
      if (!statuses.contains(status.status())) {
        continue;
      }
      ReviewResponse.Finding finding = null;
      if (status.fromEarlierRound()) {
        finding = status.earlierRound().finding();
      } else if (status.id() >= 1 && status.id() <= previous.size()) {
        finding = previous.get(status.id() - 1);
      }
      if (finding != null) {
        keys.add(key(finding.file(), finding.line(), finding.title()));
      }
    }
    return keys;
  }

  /**
   * Checks round {@code now} against the round before it.
   *
   * <ul>
   *   <li>Every entry the earlier round listed leaves this round with exactly one status.
   *   <li>The open total does not drop by more than the entries this round's statuses closed.
   *   <li>Each displayed count (resolved, justified, superseded) is the number of statuses of that
   *       kind.
   *   <li>With nothing closed, the verdict does not fall.
   * </ul>
   *
   * @param before the earlier round's result
   * @param now this round's result
   * @param previous the findings this round's status ids are positions in
   * @return how many entries this round closed
   */
  static int assertRoundFollows(
      ReviewResult before, ReviewResult now, List<ReviewResponse.Finding> previous, String at) {
    var carriedIn = openSet(before);
    var every =
        statusKeys(now, previous, Set.of("resolved", "justified", "superseded", "unresolved"));
    for (var key : carriedIn.keySet()) {
      assertEquals(
          1,
          every.stream().filter(key::equals).count(),
          at
              + ": one status for the entry "
              + key
              + " carried in; statuses "
              + now.previousStatuses());
    }
    var closed = statusKeys(now, previous, CLOSING).stream().filter(carriedIn::containsKey).count();
    var open = openSet(now).size();
    assertTrue(
        open >= carriedIn.size() - closed,
        at
            + ": open fell from "
            + carriedIn.size()
            + " to "
            + open
            + " with "
            + closed
            + " closed");
    assertTrue(
        now.unresolvedPreviousCount() >= carriedIn.size() - closed,
        at + ": still open covers what was carried in less what a status closed");
    for (var status : CLOSING) {
      assertEquals(
          now.previousStatuses().stream().filter(s -> status.equals(s.status())).count(),
          now.previousCount(status),
          at + ": the displayed " + status + " count is the number of " + status + " statuses");
    }
    if (closed == 0) {
      assertTrue(
          rank(now.reviewState()) >= rank(before.reviewState()),
          at + ": verdict fell from " + before.reviewState() + " to " + now.reviewState());
    }
    return (int) closed;
  }

  private static int rank(ReviewState state) {
    return switch (state) {
      case APPROVE -> 0;
      case COMMENT -> 1;
      case REQUEST_CHANGES -> 2;
    };
  }
}
