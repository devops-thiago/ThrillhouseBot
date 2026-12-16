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
 * The record of what the review calls judged of each acceptance criterion of the one linked issue,
 * kept as data with the stored rounds of a pull request and never read back from a posted comment.
 *
 * <p>A round stores the verdicts its calls gave on a criterion of the issue ({@link #ofRound}),
 * under the issue's key, the criterion's text as the issue listed it that round and the head commit
 * the round reviewed, all filled in by the bot and never taken from a model. Which criterion a
 * verdict judges is {@link CriterionText#ofVerdict}'s to say; a verdict it ties to none is not
 * stored. A stored verdict speaks only for its commit: a round shows a criterion's line from the
 * newest verdict given on the head it reviews ({@link #standing}), its own or an earlier round's,
 * and from none given on another head. Re-reviews of one head therefore show the same lines, and
 * after a push a line is there only if this round judged the criterion.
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
   *
   * <p>A verdict that names no criterion but restates one without one of its numbers ({@link
   * CriterionText#inOtherWords}) is stored for it too, when it says unmet and no verdict named the
   * criterion this round. It is a record like any other; a restated "met" is not stored.
   */
  static List<CriterionVerdict> ofRound(
      List<CriterionVerdict> verdicts, String linkedIssues, String head) {
    var issues = TicketContextResolver.linkedKeys(linkedIssues);
    if (issues.size() != 1) {
      return List.of();
    }
    var criteria = LinkedIssueCriteria.criteria(linkedIssues);
    var judged = new CriterionVerdict[criteria.size()];
    judgeNamed(judged, verdicts, criteria, issues.getFirst(), head);
    judgeRestated(judged, verdicts, criteria, issues.getFirst(), head);
    var stored = new ArrayList<CriterionVerdict>();
    for (var verdict : judged) {
      if (verdict != null) {
        stored.add(verdict);
      }
    }
    return stored;
  }

  /**
   * Stores in {@code judged}, for each criterion a verdict names, the weightiest of those verdicts.
   */
  private static void judgeNamed(
      CriterionVerdict[] judged,
      List<CriterionVerdict> verdicts,
      List<String> criteria,
      String issue,
      String head) {
    for (var verdict : verdicts) {
      var at = CriterionText.ofVerdict(verdict.criterion(), criteria);
      var said = at < 0 ? null : stored(verdict, criteria.get(at), issue, head);
      if (said != null && (judged[at] == null || weight(said) > weight(judged[at]))) {
        judged[at] = said;
      }
    }
  }

  /**
   * Stores in {@code judged} the verdicts that only restate a criterion, for the criteria no
   * verdict named: such a one can say unmet, never met, so a loose reading adds a line and cannot
   * remove one.
   */
  private static void judgeRestated(
      CriterionVerdict[] judged,
      List<CriterionVerdict> verdicts,
      List<String> criteria,
      String issue,
      String head) {
    var restated = new boolean[criteria.size()];
    for (var verdict : verdicts) {
      var at = CriterionText.inOtherWords(verdict.criterion(), criteria);
      var said = at < 0 ? null : stored(verdict, criteria.get(at), issue, head);
      if (said != null
          && LinkedIssueCriteria.VERDICT_UNMET.equals(said.status())
          && (judged[at] == null || restated[at] && weight(said) > weight(judged[at]))) {
        judged[at] = said;
        restated[at] = true;
      }
    }
  }

  /** {@code verdict} as it is stored for {@code criterion}; {@code null} when it judges nothing. */
  private static CriterionVerdict stored(
      CriterionVerdict verdict, String criterion, String issue, String head) {
    var status = verdict.status() == null ? "" : verdict.status().strip().toLowerCase(Locale.ROOT);
    return LinkedIssueCriteria.VERDICT_MET.equals(status)
            || LinkedIssueCriteria.VERDICT_UNMET.equals(status)
        ? new CriterionVerdict(
            MarkdownSafe.oneLine(criterion),
            status,
            LinkedIssueCriteria.shown(MarkdownSafe.oneLine(verdict.note())),
            issue,
            head)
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
   * The criteria that stand unmet when a round on {@code head} is rendered: for each criterion the
   * one issue of {@code linkedIssues} lists now, the newest verdict stored on it for that head,
   * when that verdict is unmet. The newest is this round's ({@code round}, as {@link #ofRound}
   * gives it) or else that of the newest earlier round on the same head that judged the criterion.
   * Each is returned on the criterion's text as the section lists it now, in the section's order.
   *
   * <p>A stored verdict speaks only for the commit it was given on: on another head the code it
   * describes may be gone, so a round shows no line from it and needs a verdict of its own, as it
   * did before records were kept. A round on the same head again (another {@code /review}, a head a
   * force-push brought back) shows the line as it was. A verdict stored without its commit or its
   * issue's key, as a build before this one could only have written, is not a record. A round that
   * does not know its commit shows its own verdicts only.
   *
   * <p>A record is matched to a listed criterion by its canonical form ({@link
   * CriterionText#canonical}), and by its text as written when two listed criteria share one form,
   * so two criteria never share a record. Nothing is shown for an issue that was not read this
   * round, for a criterion that was edited, or for one the section's size cap left out.
   *
   * @param earlier the stored rounds of the pull request, newest first
   */
  static List<CriterionVerdict> standing(
      List<CriterionVerdict> round,
      List<ReviewResponse> earlier,
      String linkedIssues,
      String head) {
    var issues = TicketContextResolver.linkedKeys(linkedIssues);
    if (issues.size() != 1) {
      return List.of();
    }
    var criteria = LinkedIssueCriteria.criteria(linkedIssues);
    var forms = criteria.stream().map(CriterionText::canonical).toList();
    var judged = new ArrayList<CriterionVerdict>();
    for (var at = earlier.size() - 1; at >= 0; at--) {
      earlier.get(at).linkedIssueCriteria().stream()
          .filter(verdict -> onHead(verdict, head))
          .forEach(judged::add);
    }
    judged.addAll(round);
    var newest = new LinkedHashMap<String, CriterionVerdict>();
    for (var verdict : judged) {
      if (issues.getFirst().equals(verdict.issueKey()) && verdict.criterion() != null) {
        newest.put(key(verdict.criterion(), forms), verdict);
      }
    }
    var standing = new ArrayList<CriterionVerdict>();
    for (var criterion : criteria) {
      var verdict = newest.get(key(criterion, forms));
      if (verdict != null && LinkedIssueCriteria.VERDICT_UNMET.equals(verdict.status())) {
        standing.add(
            new CriterionVerdict(
                MarkdownSafe.oneLine(criterion),
                verdict.status(),
                verdict.note(),
                verdict.issueKey(),
                verdict.verdictHead()));
      }
    }
    return standing;
  }

  /**
   * The criteria the stored rounds recorded, by the key of the issue that listed them, each as the
   * issue worded it then. A round records the criteria its calls judged, so a criterion no call
   * judged is not here; the carry-over reads this to tell a criterion the issue dropped from one it
   * never held (#1781). A verdict stored without its issue's key records nothing.
   */
  static Map<String, List<String>> recordedCriteria(List<ReviewResponse> earlier) {
    var byIssue = new LinkedHashMap<String, List<String>>();
    for (var response : earlier) {
      for (var verdict : response.linkedIssueCriteria()) {
        if (verdict.issueKey() != null && verdict.criterion() != null) {
          byIssue
              .computeIfAbsent(verdict.issueKey(), key -> new ArrayList<>())
              .add(verdict.criterion());
        }
      }
    }
    return byIssue;
  }

  /** Whether a stored {@code verdict} was given on {@code head}; an unknown commit is no commit. */
  private static boolean onHead(CriterionVerdict verdict, String head) {
    return head != null && !head.isBlank() && head.equalsIgnoreCase(verdict.verdictHead());
  }

  /**
   * What a criterion's record is kept under: its canonical form, or its text as written when {@code
   * forms}, the listed criteria's, hold that form more than once.
   */
  private static String key(String criterion, List<String> forms) {
    var form = CriterionText.canonical(criterion);
    return forms.indexOf(form) == forms.lastIndexOf(form)
        ? form
        : "=" + MarkdownSafe.oneLine(criterion);
  }
}
