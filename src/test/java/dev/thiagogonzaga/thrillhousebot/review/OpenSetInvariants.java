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
import java.util.TreeSet;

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

  /**
   * The open set a round lists under {@code mode}, the blocking mode its verdict was built under,
   * each entry's key mapped to its severity and confidence. No entry is listed twice, except by the
   * known fault (#1900) that a finding of the round that replaces two items is listed once for each
   * of them, or for an item and for its own earlier copy, still open with no thread.
   */
  static Map<String, String> openSet(ReviewResult result, BlockingStrictness mode) {
    var open = new TreeMap<String, String>();
    var replacedNow =
        result.previousStatuses().stream()
            .filter(status -> FollowUpAnalyzer.REPLACED_NOTE.equals(status.note()))
            .count();
    var raised = result.findings().stream().map(f -> key(f.file(), f.line(), f.title())).toList();
    for (var finding : PrSummaryGenerator.currentState(result, mode).result().findings()) {
      var key = key(finding.file(), finding.line(), finding.title());
      var previous = open.put(key, finding.risk() + "/" + finding.confidence());
      assertTrue(
          previous == null || (replacedNow > 0 && raised.contains(key)),
          "listed twice: " + finding.title());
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
   *   <li>{@link ReviewResult#previousCount} is the number of statuses of the kind asked for
   *       (resolved, justified, superseded), whichever round raised the finding.
   *   <li>The displayed resolved, superseded, justified and still open counts cover the entries
   *       carried in, and the justified one holds only declines of those entries, not the ones an
   *       earlier round displayed (#1410).
   *   <li>With nothing closed, the verdict does not fall.
   * </ul>
   *
   * @param before the earlier round's result
   * @param now this round's result
   * @param previous the findings this round's status ids are positions in
   * @param mode the blocking mode both verdicts were built under
   * @return how many entries this round closed
   */
  static int assertRoundFollows(
      ReviewResult before,
      ReviewResult now,
      List<ReviewResponse.Finding> previous,
      BlockingStrictness mode,
      String at) {
    var carriedIn = openSet(before, mode);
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
    var open = openSet(now, mode).size();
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
          at + ": the " + status + " count is the number of " + status + " statuses");
    }
    assertTrue(
        now.resolvedPreviousCount()
                + now.supersededPreviousCount()
                + now.justifiedPreviousCount()
                + now.unresolvedPreviousCount()
            >= carriedIn.size(),
        at + ": the displayed counts cover what was carried in; " + now.previousStatuses());
    assertEquals(
        statusKeys(now, previous, Set.of("justified")).stream()
            .filter(carriedIn::containsKey)
            .count(),
        now.justifiedPreviousCount(),
        at + ": a decline is displayed when the finding was open; " + now.previousStatuses());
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

  /**
   * An entry closed by a status never returns at its old grade. Fed each round in turn, this keeps
   * the grade every closed entry had and the grades it was raised at from the closing round on: an
   * entry listed again under that key must carry one of the latter. A blocker the round resolved
   * and raised again lower came back a round later as the blocker it had been.
   */
  static final class ClosedEntries {

    private final Map<String, String> closedAt = new TreeMap<>();
    private final Map<String, Set<String>> raisedSince = new TreeMap<>();
    private final BlockingStrictness mode;

    /**
     * @param mode the blocking mode the rounds' verdicts are built under
     */
    ClosedEntries(BlockingStrictness mode) {
      this.mode = mode;
    }

    /**
     * @param before the earlier round's result, or {@code null} for the first round
     * @param raised the findings this round kept, as it stores them
     */
    void check(
        ReviewResult before,
        ReviewResult now,
        List<ReviewResponse.Finding> previous,
        List<ReviewResponse.Finding> raised,
        String at) {
      if (before != null) {
        var carriedIn = openSet(before, mode);
        for (var key : statusKeys(now, previous, CLOSING)) {
          if (carriedIn.containsKey(key)) {
            closedAt.put(key, carriedIn.get(key));
            raisedSince.put(key, new TreeSet<>());
          }
        }
      }
      for (var finding : raised) {
        var graded = Finding.fromAiResponse(finding);
        var grades = raisedSince.get(key(finding.file(), finding.line(), finding.title()));
        if (grades != null) {
          grades.add(graded.risk() + "/" + graded.confidence());
        }
      }
      var open = openSet(now, mode);
      for (var closed : closedAt.entrySet()) {
        var grade = open.get(closed.getKey());
        assertTrue(
            grade == null || raisedSince.get(closed.getKey()).contains(grade),
            at
                + ": the entry "
                + closed.getKey()
                + ", closed at "
                + closed.getValue()
                + ", is listed at "
                + grade
                + " though it was raised since only at "
                + raisedSince.get(closed.getKey()));
      }
    }
  }
}
