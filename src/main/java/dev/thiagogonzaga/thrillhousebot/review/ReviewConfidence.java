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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Map;

/**
 * How far a review round supports merging, from 1 to 5 (#1456). It is the lowest score any one
 * {@link Reason} allows, so there is always a single reason to name. Computed from what the review
 * already holds, with no model call of its own, and it changes neither the verdict nor the check
 * run.
 *
 * <p>CI counts only on a round {@linkplain ReviewResult#heldOnCiOnly() held on it alone}: that is
 * the one summary rewritten when CI completes, so on any other round the score would go stale.
 */
record ReviewConfidence(Reason reason) {

  static final int MAX = 5;

  /** The severity behind each reason that names an open finding the verdict may block on. */
  private static final Map<Reason, RiskLevel> SEVERITY =
      Map.of(
          Reason.CRITICAL_FINDING, RiskLevel.CRITICAL,
          Reason.HIGH_FINDING, RiskLevel.HIGH);

  /** What caps the score. Of two reasons with the same score, the one declared first is named. */
  enum Reason {
    CRITICAL_FINDING(1, "critical-finding", "a critical finding is open"),
    HIGH_FINDING(2, "high-finding", "a high finding is open"),
    MEDIUM_FINDING(3, "medium-finding", "a medium finding is open"),
    PARTIAL_COVERAGE(3, "partial-coverage", "part of the diff was not reviewed"),
    EARLIER_ROUNDS_UNREADABLE(
        3, "earlier-rounds-unreadable", "earlier review rounds could not be read"),
    EARLIER_FINDING_OPEN(3, "earlier-finding-open", "an earlier finding is still unresolved"),
    CI_FAILING(3, "ci-failing", "a CI check is failing"),
    LOW_FINDING(4, "low-finding", "a low finding is open"),
    UNVERIFIED(4, "unverified-findings", "not every finding was verified"),
    CI_PENDING(4, "ci-pending", "CI has not finished"),
    CI_UNREADABLE(4, "ci-unreadable", "CI could not be read"),
    NOTHING_OPEN(MAX, "no-open-findings", "no open findings");

    private final int score;
    private final String slug;
    private final String text;

    Reason(int score, String slug, String text) {
      this.score = score;
      this.slug = slug;
      this.text = text;
    }
  }

  /**
   * The score of {@code round}, whose open findings, this round's and the earlier rounds', are
   * those of {@code open}.
   */
  static ReviewConfidence of(ReviewResult round, ReviewResult open) {
    var confidence = apartFromCi(round, open);
    return round.heldOnCiOnly()
        ? confidence.lowest(new ReviewConfidence(ciReason(round)))
        : confidence;
  }

  /**
   * The score of {@code round} with CI left out. A CI-held round keeps it once CI has completed,
   * because the completion reads CI alone.
   */
  static ReviewConfidence apartFromCi(ReviewResult round, ReviewResult open) {
    var reasons = new ArrayList<Reason>();
    if (open.criticalCount() > 0) {
      reasons.add(Reason.CRITICAL_FINDING);
    }
    if (open.highCount() > 0) {
      reasons.add(Reason.HIGH_FINDING);
    }
    if (open.mediumCount() > 0) {
      reasons.add(Reason.MEDIUM_FINDING);
    }
    if (open.lowCount() > 0) {
      reasons.add(Reason.LOW_FINDING);
    }
    if (round.truncated() || round.truncation().hasFileGaps()) {
      reasons.add(Reason.PARTIAL_COVERAGE);
    }
    if (round.priorRoundsUnreadable()) {
      reasons.add(Reason.EARLIER_ROUNDS_UNREADABLE);
    }
    if (open.findings().isEmpty() && round.unresolvedPreviousCount() > 0) {
      reasons.add(Reason.EARLIER_FINDING_OPEN);
    }
    if (round.truncation().verification().disclosed()) {
      reasons.add(Reason.UNVERIFIED);
    }
    return reasons.stream()
        .map(ReviewConfidence::new)
        .reduce(new ReviewConfidence(Reason.NOTHING_OPEN), ReviewConfidence::lowest);
  }

  /** The lower of the two scores; of two equal ones, the reason declared first. */
  ReviewConfidence lowest(ReviewConfidence other) {
    var order =
        Comparator.<Reason>comparingInt(r -> r.score).thenComparing(Comparator.naturalOrder());
    return order.compare(other.reason, reason) < 0 ? other : this;
  }

  private static Reason ciReason(ReviewResult round) {
    if (round.offendingCiChecks().stream().anyMatch(check -> !check.isPending())) {
      return Reason.CI_FAILING;
    }
    return round.offendingCiChecks().isEmpty() ? Reason.CI_UNREADABLE : Reason.CI_PENDING;
  }

  int score() {
    return reason.score;
  }

  /** The hidden line a coding agent reads. */
  String marker() {
    return "<!-- thrillhousebot:review-confidence v=1 score=%d max=%d reason=%s -->"
        .formatted(reason.score, MAX, reason.slug);
  }

  /** The line a person reads, with the {@link #marker()} behind it. */
  String line() {
    return line(reason.text);
  }

  /**
   * {@link #line()} for a round whose open findings are those of {@code open}. When a critical or
   * high finding caps the score and none of that severity blocks, the reason says so: the score
   * counts severity alone, the verdict counts confidence too. A finding blocks on a change request
   * only, and there as {@code strictness} decides.
   */
  String line(ReviewResult open, BlockingStrictness strictness) {
    var severity = SEVERITY.get(reason);
    var blocks =
        severity == null
            || (open.reviewState() == ReviewState.REQUEST_CHANGES
                && open.findings().stream()
                    .anyMatch(f -> f.risk() == severity && strictness.isBlocking(f)));
    return line(blocks ? reason.text : reason.text + ", not blocking");
  }

  private String line(String text) {
    return "Review confidence: **%d/%d** (%s) %s".formatted(reason.score, MAX, text, marker());
  }
}
