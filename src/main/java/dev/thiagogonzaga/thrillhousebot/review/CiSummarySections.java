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
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/**
 * The parts of a summary comment that describe a CI hold (#1462). A held verdict's summary wraps
 * them in hidden markers, so the CI completion that releases or keeps the hold can rewrite them
 * without the review result the summary was rendered from.
 */
final class CiSummarySections {

  static final String HOLD = "ci-hold";
  static final String CHECKS = "ci-checks";
  static final String AGENT_CI = "ci-agent";
  static final String VERDICT = "ci-verdict";
  static final String CONFIDENCE = "ci-confidence";
  static final String CONFIDENCE_MARKER = "ci-confidence-marker";

  private CiSummarySections() {}

  /** {@code content} between the markers of section {@code name}. */
  static String wrap(String name, String content) {
    return start(name) + "\n" + content.stripTrailing() + "\n" + end(name) + "\n\n";
  }

  /**
   * {@code body} with its marked sections showing {@code ci}: the approval when it approves, else
   * what still holds it. The score goes no higher than {@code apartFromCi}, what the held round
   * scored with CI left out. A body without markers comes back unchanged.
   */
  static String refresh(String body, ReviewResult ci, ReviewConfidence apartFromCi) {
    var approved = ci.reviewState() == ReviewState.APPROVE;
    var hold = approved ? approvedLine() : PrSummaryGenerator.ciHoldText(ci);
    var checks = approved ? greenChecks(ci) : PrSummaryGenerator.ciChecksText(ci);
    var summary =
        replace(
            replace(replace(body, HOLD, hold), CHECKS, checks),
            VERDICT,
            SummaryRibbon.verdictCard(ci, SummaryRibbon.verdict(ci, ci, 0)));
    var confidence = ReviewConfidence.of(ci, ci).lowest(apartFromCi);
    var scored =
        replace(
            replace(summary, CONFIDENCE, confidence.line()),
            CONFIDENCE_MARKER,
            confidence.marker());
    return replace(scored, AGENT_CI, AgentNextSteps.heldCiText(ci));
  }

  private static String approvedLine() {
    return "No new issues found in this PR. CI has since gone green, so the held approval was"
        + " posted without another code review.";
  }

  private static String greenChecks(ReviewResult ci) {
    return ci.requiredContextsKnown()
        ? "### ✅ Required CI Checks Status\nAll required checks are green."
        : "### ✅ CI Checks Status\nAll checks are green.";
  }

  /**
   * Replaces what the last marker pair of {@code name} encloses. The opening marker counts only as
   * a whole line and the closing one only at the start of a line, neither inside a fenced block
   * ({@link PostedFences}), so text quoted anywhere in the summary cannot stand in for the pair.
   */
  private static String replace(String body, String name, String content) {
    var lines = Arrays.asList(body.split("\n", -1));
    var code = PostedFences.inCode(lines);
    var opening = lastLine(lines, code, start(name));
    var closing = opening < 0 ? -1 : firstLine(lines, code, end(name), opening + 1);
    if (closing < 0) {
      return body;
    }
    var rewritten = new ArrayList<>(lines.subList(0, opening + 1));
    rewritten.add(content.stripTrailing());
    rewritten.addAll(lines.subList(closing, lines.size()));
    return String.join("\n", rewritten);
  }

  /** The last line outside code that is exactly {@code wanted}. */
  private static int lastLine(List<String> lines, BitSet code, String wanted) {
    for (int i = lines.size() - 1; i >= 0; i--) {
      if (!code.get(i) && lines.get(i).equals(wanted)) {
        return i;
      }
    }
    return -1;
  }

  /** The first line from {@code from} that is outside code and starts with {@code prefix}. */
  private static int firstLine(List<String> lines, BitSet code, String prefix, int from) {
    for (int i = from; i < lines.size(); i++) {
      if (!code.get(i) && lines.get(i).startsWith(prefix)) {
        return i;
      }
    }
    return -1;
  }

  private static String start(String name) {
    return "<!-- thrillhousebot:" + name + " -->";
  }

  private static String end(String name) {
    return "<!-- /thrillhousebot:" + name + " -->";
  }
}
