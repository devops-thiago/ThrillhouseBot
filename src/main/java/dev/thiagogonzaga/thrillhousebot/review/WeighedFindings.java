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
import java.util.HashMap;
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
 * the grade of one of its two copies, never at a mix of the two. {@link #shownBefore} chooses the
 * copy: one that blocks under the mode first, so the entry blocks exactly when a copy does; then
 * one that gets an inline thread, so an entry with a thread is never listed as a double-check item
 * with none; then the more severe, so a critical finding that does not block is not hidden behind a
 * high one; then the more confident, and this round's when all else is equal. Each round finding
 * absorbs at most one earlier one, so nothing still open is dropped for resembling another (#934).
 *
 * @param listed every open finding once: this round's first, then the earlier rounds'
 * @param carried the entries of {@code listed} open since an earlier review, by identity
 * @param strictness the mode the findings are weighed under
 */
record WeighedFindings(List<Finding> listed, Set<Finding> carried, BlockingStrictness strictness) {

  /** {@link #listed} and {@link #carried} of a fold. */
  record Folded(List<Finding> findings, Set<Finding> carried) {}

  /** The open findings of {@code round}, weighed under {@code strictness}. */
  static WeighedFindings of(ReviewResult round, BlockingStrictness strictness) {
    return of(round.findings(), round.openPreviousFindings(), strictness);
  }

  /** The open findings of a round that raised {@code raised} over {@code openPrevious}. */
  static WeighedFindings of(
      List<Finding> raised, List<Finding> openPrevious, BlockingStrictness strictness) {
    var folded = fold(raised, openPrevious, strictness);
    return new WeighedFindings(folded.findings(), folded.carried(), strictness);
  }

  /**
   * {@code raised} followed by the entries of {@code openPrevious} it did not raise again, each
   * folded entry at the grade {@code strictness} shows it at. Which entries are folded, and which
   * are carried, does not depend on the mode, given that no instance is in both lists: the carried
   * set is kept by identity. {@code VerdictBuilder} builds the two from different sources ({@code
   * Finding.fromAiResponse} for this round's, {@code FollowUpAnalyzer.stillOpenFindings} for the
   * earlier ones, which maps each to a new instance), so an entry that is one of the round's
   * findings again (#969) is an equal record, never the same object.
   */
  static Folded fold(
      List<Finding> raised, List<Finding> openPrevious, BlockingStrictness strictness) {
    var findings = new ArrayList<>(raised);
    var absorbed = new boolean[raised.size()];
    var byKey = new HashMap<Key, List<Integer>>();
    for (var i = 0; i < raised.size(); i++) {
      byKey.computeIfAbsent(Key.of(raised.get(i)), ignored -> new ArrayList<>()).add(i);
    }
    Set<Finding> carried = Collections.newSetFromMap(new IdentityHashMap<>());
    for (var earlier : openPrevious) {
      var at =
          raisedAgainAt(raised, byKey.getOrDefault(Key.of(earlier), List.of()), absorbed, earlier);
      if (at < 0) {
        findings.add(earlier);
        carried.add(earlier);
        continue;
      }
      absorbed[at] = true;
      var kept = atGradeOf(raised.get(at), earlier, strictness);
      findings.set(at, kept);
      carried.add(kept);
    }
    return new Folded(List.copyOf(findings), carried);
  }

  /**
   * Position of the first round finding not yet absorbed that is {@code earlier} again, or -1,
   * looked for among {@code candidates}, the positions in order of the round findings that share
   * its {@link Key}.
   */
  private static int raisedAgainAt(
      List<Finding> raised, List<Integer> candidates, boolean[] absorbed, Finding earlier) {
    for (var i : candidates) {
      if (!absorbed[i] && sameFinding(raised.get(i), earlier)) {
        return i;
      }
    }
    return -1;
  }

  private static boolean sameFinding(Finding one, Finding other) {
    return one.equals(other) || PrSummaryGenerator.reRaises(one, other);
  }

  /**
   * What two findings share whenever they are the same finding ({@link #sameFinding}): the line,
   * and the title without the blanks around it and with each character folded as {@link
   * String#equalsIgnoreCase} compares it. Findings are looked up by it, so each is compared only
   * with those that can be it, and {@code sameFinding} still decides.
   */
  private record Key(int line, String title) {

    static Key of(Finding finding) {
      var title = finding.title();
      return new Key(finding.line(), title == null ? null : folded(title.strip()));
    }

    private static String folded(String text) {
      var sb = new StringBuilder(text.length());
      text.codePoints()
          .forEach(c -> sb.appendCodePoint(Character.toLowerCase(Character.toUpperCase(c))));
      return sb.toString();
    }
  }

  /** {@code raised}, at the grade of {@code earlier} when that one is {@link #shownBefore} it. */
  private static Finding atGradeOf(Finding raised, Finding earlier, BlockingStrictness strictness) {
    if (shownBefore(strictness).compare(earlier, raised) >= 0) {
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

  /** Which of two grades of one finding it is shown at under {@code strictness}; see the class. */
  private static Comparator<Finding> shownBefore(BlockingStrictness strictness) {
    return Comparator.comparing((Finding f) -> !strictness.isBlocking(f))
        .thenComparing(f -> !f.postsInline())
        .thenComparing(Finding::risk)
        .thenComparing(Finding::confidence);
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
    return blocksAny(List.of(finding));
  }

  /** Whether one of {@code findings} {@link #blocks}; each is compared only with its own key's. */
  boolean blocksAny(List<Finding> findings) {
    var blockingByKey = new HashMap<Key, List<Finding>>();
    for (var entry : listed) {
      if (strictness.isBlocking(entry)) {
        blockingByKey.computeIfAbsent(Key.of(entry), ignored -> new ArrayList<>()).add(entry);
      }
    }
    return findings.stream()
        .anyMatch(
            finding ->
                blockingByKey.getOrDefault(Key.of(finding), List.of()).stream()
                    .anyMatch(entry -> sameFinding(entry, finding)));
  }
}
