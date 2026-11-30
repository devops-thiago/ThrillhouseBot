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

/**
 * The record of what the review calls judged of each acceptance criterion of the one linked issue,
 * kept as data with the stored rounds of a pull request and never read back from a posted comment.
 *
 * <p>A round stores the verdicts its calls gave on a criterion of the issue ({@link #ofRound}),
 * under the issue's key and the criterion's text as the issue listed it that round, both filled in
 * from the linked-issue section and never taken from a model. Which criterion a verdict judges is
 * {@link CriterionText#ofVerdict}'s to say; a verdict it ties to none is not stored. The record of
 * a criterion is the newest stored verdict on it. Nothing else is stored: a record whose criterion
 * a round's section does not list is simply not shown that round ({@link #standing}), and shows
 * again when the criterion is listed again.
 *
 * <p>With two issues linked or more, which issue a verdict means is a guess, as it always was:
 * nothing is stored and no record is shown.
 */
final class LinkedIssueRecords {

  private LinkedIssueRecords() {}

  /**
   * What a round stores of {@code verdicts}, its calls' verdicts as the model wrote them: for each
   * criterion the one issue of {@code linkedIssues} lists, in the section's order, what the calls
   * judged of it. A call sees only its own batch of files, so a criterion one call judged met is
   * met; one judged unmet and by no call met is unmet, with the evidence of the first call that
   * gave some. Any other status, "unclear" included, judges nothing and stores nothing.
   */
  static List<CriterionVerdict> ofRound(List<CriterionVerdict> verdicts, String linkedIssues) {
    var issues = TicketContextResolver.linkedKeys(linkedIssues);
    if (issues.size() != 1) {
      return List.of();
    }
    var criteria = LinkedIssueCriteria.criteria(linkedIssues);
    var judged = new CriterionVerdict[criteria.size()];
    for (var verdict : verdicts) {
      var at = CriterionText.ofVerdict(verdict.criterion(), criteria);
      var said = at < 0 ? null : stored(verdict, criteria.get(at), issues.getFirst());
      if (said != null && (judged[at] == null || weight(said) > weight(judged[at]))) {
        judged[at] = said;
      }
    }
    var stored = new ArrayList<CriterionVerdict>();
    for (var verdict : judged) {
      if (verdict != null) {
        stored.add(verdict);
      }
    }
    return stored;
  }

  /** {@code verdict} as it is stored for {@code criterion}; {@code null} when it judges nothing. */
  private static CriterionVerdict stored(CriterionVerdict verdict, String criterion, String issue) {
    var status = verdict.status() == null ? "" : verdict.status().strip().toLowerCase(Locale.ROOT);
    return LinkedIssueCriteria.VERDICT_MET.equals(status)
            || LinkedIssueCriteria.VERDICT_UNMET.equals(status)
        ? new CriterionVerdict(
            MarkdownSafe.oneLine(criterion), status, MarkdownSafe.oneLine(verdict.note()), issue)
        : null;
  }

  /** Met over unmet with evidence, over unmet without. */
  private static int weight(CriterionVerdict verdict) {
    if (LinkedIssueCriteria.VERDICT_MET.equals(verdict.status())) {
      return 2;
    }
    return verdict.note().isEmpty() ? 0 : 1;
  }

  /**
   * The criteria that stand unmet when a round is rendered: for each criterion the one issue of
   * {@code linkedIssues} lists now, the newest stored verdict on it, when that verdict is unmet.
   * The newest is this round's ({@code round}, as {@link #ofRound} gives it) or else that of the
   * newest earlier round that judged the criterion; a verdict stored without its issue's key, as a
   * build before this one could only have written, is not a record. Each is returned on the
   * criterion's text as the section lists it now, in the section's order.
   *
   * <p>A record is matched to a listed criterion by its canonical form ({@link
   * CriterionText#canonical}) under the same issue. So nothing is shown for an issue that was not
   * read this round (the read failed, the issue is no longer linked, the feature is off), for a
   * criterion that was edited, or for one the section's size cap left out; the stored verdict
   * waits, and shows again when the same criterion is listed again.
   *
   * @param earlier the stored rounds of the pull request, newest first
   */
  static List<CriterionVerdict> standing(
      List<CriterionVerdict> round, List<ReviewResponse> earlier, String linkedIssues) {
    var issues = TicketContextResolver.linkedKeys(linkedIssues);
    if (issues.size() != 1) {
      return List.of();
    }
    var newest = new LinkedHashMap<String, CriterionVerdict>();
    for (var at = earlier.size() - 1; at >= 0; at--) {
      keep(newest, earlier.get(at).linkedIssueCriteria(), issues.getFirst());
    }
    keep(newest, round, issues.getFirst());
    var standing = new ArrayList<CriterionVerdict>();
    for (var criterion : LinkedIssueCriteria.criteria(linkedIssues)) {
      var verdict = newest.remove(CriterionText.canonical(criterion));
      if (verdict != null && LinkedIssueCriteria.VERDICT_UNMET.equals(verdict.status())) {
        standing.add(
            new CriterionVerdict(
                MarkdownSafe.oneLine(criterion),
                verdict.status(),
                verdict.note(),
                verdict.issue()));
      }
    }
    return standing;
  }

  /** Takes the verdicts {@code stored} holds on {@code issue}'s criteria into {@code newest}. */
  private static void keep(
      LinkedHashMap<String, CriterionVerdict> newest, List<CriterionVerdict> stored, String issue) {
    for (var verdict : stored) {
      if (issue.equals(verdict.issue()) && verdict.criterion() != null) {
        newest.put(CriterionText.canonical(verdict.criterion()), verdict);
      }
    }
  }
}
