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
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * The findings open on a pull request after a round, each listed once, and which of them block the
 * merge. It is the one place where a round's findings and the earlier rounds' still-open ones are
 * folded and weighed: the review state, the check run's title, the review body, the summary and the
 * confidence notice all read it, so they cannot give different numbers.
 *
 * <p>The only fold is a finding this round raised again: the same file, line and title ({@link
 * PrSummaryGenerator#reRaises}), or an equal record. It is listed once, as this round's text, at
 * the grade of one of its two copies, never at a mix of the two. The copy is chosen by {@link
 * #GRADE}, which no blocking mode contradicts: when either copy blocks under a mode, the chosen one
 * does. Each round finding absorbs at most one earlier one, so nothing still open is dropped for
 * resembling another (#934).
 *
 * @param listed every open finding once: this round's first, then the earlier rounds'
 * @param carried the entries of {@code listed} open since an earlier review, by identity
 * @param strictness the mode the findings are weighed under
 */
record WeighedFindings(List<Finding> listed, Set<Finding> carried, BlockingStrictness strictness) {

  /**
   * Which of two grades of one finding it is shown at: a critical or high one at high confidence
   * first, then the more severe, then the more confident. Under every mode a grade that blocks
   * comes before one that does not.
   */
  private static final Comparator<Finding> GRADE =
      Comparator.comparing((Finding f) -> !(severe(f) && f.confidence() == Confidence.HIGH))
          .thenComparing(Finding::risk)
          .thenComparing(Finding::confidence);

  /** {@link #listed} and {@link #carried} before a mode weighs them. */
  record Folded(List<Finding> findings, Set<Finding> carried) {}

  /** The open findings of {@code round}, weighed under {@code strictness}. */
  static WeighedFindings of(ReviewResult round, BlockingStrictness strictness) {
    return of(round.findings(), round.openPreviousFindings(), strictness);
  }

  /** The open findings of a round that raised {@code raised} over {@code openPrevious}. */
  static WeighedFindings of(
      List<Finding> raised, List<Finding> openPrevious, BlockingStrictness strictness) {
    var folded = fold(raised, openPrevious);
    return new WeighedFindings(folded.findings(), folded.carried(), strictness);
  }

  /** {@code raised} followed by the entries of {@code openPrevious} it did not raise again. */
  static Folded fold(List<Finding> raised, List<Finding> openPrevious) {
    var findings = new ArrayList<>(raised);
    var absorbed = new boolean[raised.size()];
    Set<Finding> carried = Collections.newSetFromMap(new IdentityHashMap<>());
    for (var earlier : openPrevious) {
      var at = raisedAgainAt(raised, absorbed, earlier);
      if (at < 0) {
        findings.add(earlier);
        carried.add(earlier);
        continue;
      }
      absorbed[at] = true;
      var kept = atGradeOf(raised.get(at), earlier);
      findings.set(at, kept);
      carried.add(kept);
    }
    return new Folded(List.copyOf(findings), carried);
  }

  /** Position of the first round finding not yet absorbed that is {@code earlier} again, or -1. */
  private static int raisedAgainAt(List<Finding> raised, boolean[] absorbed, Finding earlier) {
    for (var i = 0; i < raised.size(); i++) {
      if (!absorbed[i] && sameFinding(raised.get(i), earlier)) {
        return i;
      }
    }
    return -1;
  }

  private static boolean sameFinding(Finding one, Finding other) {
    return one.equals(other) || PrSummaryGenerator.reRaises(one, other);
  }

  /** {@code raised}, at the grade of {@code earlier} when {@link #GRADE} puts that one first. */
  private static Finding atGradeOf(Finding raised, Finding earlier) {
    if (GRADE.compare(earlier, raised) >= 0) {
      return raised;
    }
    return new Finding(
        earlier.risk(),
        earlier.confidence(),
        raised.file(),
        raised.line(),
        raised.title(),
        raised.description(),
        raised.suggestionOld(),
        raised.suggestionNew());
  }

  private static boolean severe(Finding finding) {
    return finding.risk() == RiskLevel.CRITICAL || finding.risk() == RiskLevel.HIGH;
  }

  /** The findings that make the review a change request, most severe first. */
  List<Finding> blocking() {
    return listed.stream()
        .filter(strictness::isBlocking)
        .sorted(Comparator.comparing(Finding::risk))
        .toList();
  }

  /**
   * The critical and high findings that do not block: the ones a reader counting by severity would
   * take for blockers. With {@link #blocking()} they are every open critical and high finding.
   */
  List<Finding> notBlocking() {
    return listed.stream().filter(f -> severe(f) && !strictness.isBlocking(f)).toList();
  }

  /** The entries of {@link #notBlocking()} that only their confidence keeps from blocking. */
  List<Finding> withheldByConfidence() {
    return listed.stream().filter(strictness::withheldByConfidence).toList();
  }

  /**
   * Whether {@code finding}, an entry of {@link #listed} or the copy of one this round raised,
   * blocks. A copy raised at a grade that does not block still does when its entry is listed at the
   * earlier grade.
   */
  boolean blocks(Finding finding) {
    return listed.stream().anyMatch(e -> strictness.isBlocking(e) && sameFinding(e, finding));
  }
}
