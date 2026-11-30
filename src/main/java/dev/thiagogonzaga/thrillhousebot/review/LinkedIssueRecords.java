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
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.CriterionVerdict;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The record of what the review calls judged of each acceptance criterion of a linked issue, kept
 * as data with the stored rounds of a pull request and never read back from a posted comment.
 *
 * <p>A round stores one verdict for each criterion its calls judged ({@link #ofRound}), under the
 * issue's key and the criterion's text exactly as the issue listed it that round. Both are filled
 * in from the linked-issue section, never taken from a model: a verdict whose criterion is not one
 * of the issue's, character for character once blanks are folded, is not stored. The record of a
 * criterion is the verdict of the newest round that judged it ({@link #latest}), and it holds now
 * only while the issue is still linked and still lists that text ({@link #current}).
 *
 * <p>Since the text is matched whole, a criterion that opens like another, one that differs from
 * another by case or by a number, and one holding a dash are each their own; and an edited
 * criterion has no record until a call judges the new text.
 */
final class LinkedIssueRecords {

  private LinkedIssueRecords() {}

  /**
   * A criterion of one issue.
   *
   * @param issue the issue's key
   * @param criterion the criterion as the issue lists it, on one line
   */
  private record Key(String issue, String criterion) {}

  /**
   * What a round stores of {@code verdicts}, its calls' verdicts as the model wrote them: for each
   * criterion {@code linkedIssues} lists, in the section's order, the verdict given on exactly that
   * text. A call sees only its own batch of files, so a criterion one call judged met is met; one
   * judged unmet and by no call met is unmet, with the evidence of the first call that gave some.
   * Any other status is no judgement and stores nothing.
   */
  static List<CriterionVerdict> ofRound(List<CriterionVerdict> verdicts, String linkedIssues) {
    var stored = new LinkedHashMap<Key, CriterionVerdict>();
    for (var issue : TicketContextResolver.linkedKeys(linkedIssues)) {
      for (var criterion : listed(issue, linkedIssues)) {
        var judged = judged(criterion, issue, verdicts);
        if (judged != null) {
          stored.putIfAbsent(new Key(issue, criterion), judged);
        }
      }
    }
    return List.copyOf(stored.values());
  }

  /** The stored verdict on {@code criterion} of {@code issue}, or {@code null} with none given. */
  private static CriterionVerdict judged(
      String criterion, String issue, List<CriterionVerdict> verdicts) {
    CriterionVerdict unmet = null;
    for (var verdict : verdicts) {
      if (!criterion.equals(MarkdownSafe.oneLine(verdict.criterion()))) {
        continue;
      }
      var status = status(verdict);
      var note = MarkdownSafe.oneLine(verdict.note());
      if (LinkedIssueCriteria.VERDICT_MET.equals(status)) {
        return new CriterionVerdict(criterion, status, note, issue);
      }
      if (LinkedIssueCriteria.VERDICT_UNMET.equals(status)
          && (unmet == null || unmet.note().isEmpty())) {
        unmet = new CriterionVerdict(criterion, status, note, issue);
      }
    }
    return unmet;
  }

  private static String status(CriterionVerdict verdict) {
    return verdict.status() == null ? "" : verdict.status().strip().toLowerCase(Locale.ROOT);
  }

  /**
   * The newest stored verdict on each criterion: those of {@code round}, this round's ({@link
   * #ofRound}), and for a criterion this round did not judge those of the newest earlier round that
   * did. A round that judged nothing changes nothing. A verdict stored without its issue's key, as
   * a build before this one could only have written, is not a record.
   *
   * @param earlier the stored rounds of the pull request, newest first
   */
  static List<CriterionVerdict> latest(List<CriterionVerdict> round, List<ReviewResponse> earlier) {
    var latest = new LinkedHashMap<Key, CriterionVerdict>();
    for (var at = earlier.size() - 1; at >= 0; at--) {
      keep(latest, earlier.get(at).linkedIssueCriteria());
    }
    keep(latest, round);
    return List.copyOf(latest.values());
  }

  private static void keep(Map<Key, CriterionVerdict> latest, List<CriterionVerdict> stored) {
    for (var verdict : stored) {
      if (verdict.issue() != null && verdict.criterion() != null) {
        latest.put(new Key(verdict.issue(), verdict.criterion()), verdict);
      }
    }
  }

  /**
   * The criteria of {@code latest} that stand unmet now: the newest verdict says so and the section
   * still lists that text under that issue, which it does for no issue that is not linked any more.
   * With no issue read ({@code linkedIssues} names none: the read failed, or nothing is linked any
   * more) the list cannot be checked, and the unmet records stay as they were, as carried gaps of a
   * linked issue do.
   */
  static List<CriterionVerdict> current(List<CriterionVerdict> latest, String linkedIssues) {
    var issues = TicketContextResolver.linkedKeys(linkedIssues);
    var current = new ArrayList<CriterionVerdict>();
    for (var verdict : latest) {
      if (LinkedIssueCriteria.VERDICT_UNMET.equals(verdict.status())
          && (issues.isEmpty()
              || listed(verdict.issue(), linkedIssues).contains(verdict.criterion()))) {
        current.add(verdict);
      }
    }
    return current;
  }

  /** The criteria {@code linkedIssues} lists for {@code issue}, each on one line, in order. */
  static List<String> listed(String issue, String linkedIssues) {
    return LinkedIssueCriteria.criteria(DescriptionGapCarryover.issueSection(issue, linkedIssues))
        .stream()
        .map(MarkdownSafe::oneLine)
        .distinct()
        .toList();
  }
}
