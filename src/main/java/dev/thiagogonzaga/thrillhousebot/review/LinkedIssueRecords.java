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
import java.util.Comparator;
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
 * in from the linked-issue section, never taken from a model; which criterion a call's verdict
 * judges is {@link CriterionText#ofVerdict}'s to say, here as everywhere, and a verdict it ties to
 * no criterion is not stored. The record of a criterion is the verdict of the newest round that
 * judged it ({@link #latest}), and it stands only for an issue the pull request links now and a
 * text that issue still lists ({@link #current}).
 *
 * <p>A verdict carries no issue. When two linked issues list the same criterion, a verdict on it
 * cannot tell them apart and is stored under both; each line names its own issue.
 */
final class LinkedIssueRecords {

  private LinkedIssueRecords() {}

  /** The status of a verdict that judges nothing; stored only to say the evidence is older. */
  static final String VERDICT_UNCLEAR = "unclear";

  /** The stored status of a criterion the issue was read without: its record is over. */
  static final String WITHDRAWN = "withdrawn";

  /**
   * A criterion of one issue.
   *
   * @param issue the issue's key
   * @param criterion the criterion as the issue lists it, on one line
   */
  private record Key(String issue, String criterion) {}

  /**
   * What a round stores of {@code verdicts}, its calls' verdicts as the model wrote them: for each
   * criterion {@code linkedIssues} lists, in the section's order, what the calls said of it. A call
   * sees only its own batch of files, so a criterion one call judged met is met; one judged unmet
   * and by no call met is unmet, with the evidence of the first call that gave some. A criterion
   * the calls only called unclear is stored as that, with no evidence. Any other status stores
   * nothing.
   */
  static List<CriterionVerdict> ofRound(List<CriterionVerdict> verdicts, String linkedIssues) {
    var stored = new ArrayList<CriterionVerdict>();
    for (var issue : TicketContextResolver.linkedKeys(linkedIssues)) {
      var criteria = listed(issue, linkedIssues);
      var judged = new CriterionVerdict[criteria.size()];
      for (var verdict : verdicts) {
        var at = CriterionText.ofVerdict(verdict.criterion(), criteria);
        var said = at < 0 ? null : stored(verdict, criteria.get(at), issue);
        if (said != null) {
          judged[at] = weightier(judged[at], said);
        }
      }
      for (var verdict : judged) {
        if (verdict != null) {
          stored.add(verdict);
        }
      }
    }
    return stored;
  }

  /**
   * What a round is stored with: for each issue {@code linkedIssues} holds, the state of every
   * criterion it lists that has been judged, in the issue's order, with this round's {@code
   * verdicts} taken in ({@link #ofRound}, {@link #latest}); and an entry withdrawing each record of
   * a criterion the issue was read without. A round that read an issue therefore stores all there
   * is to know of it: the order of its criteria as last read, and which records ended with an edit,
   * so a later round that cannot read the issue shows exactly what this one showed.
   *
   * @param earlier the stored rounds of the pull request, newest first
   */
  static List<CriterionVerdict> toStore(
      List<CriterionVerdict> verdicts, String linkedIssues, List<ReviewResponse> earlier) {
    var known = latest(ofRound(verdicts, linkedIssues), earlier);
    var stored = new ArrayList<CriterionVerdict>();
    for (var issue : TicketContextResolver.linkedKeys(linkedIssues)) {
      var criteria = listed(issue, linkedIssues);
      for (var criterion : criteria) {
        known.stream()
            .filter(verdict -> issue.equals(verdict.issue()))
            .filter(verdict -> criterion.equals(verdict.criterion()))
            .forEach(stored::add);
      }
      known.stream()
          .filter(verdict -> issue.equals(verdict.issue()))
          .filter(verdict -> LinkedIssueCriteria.VERDICT_UNMET.equals(verdict.status()))
          .filter(verdict -> !criteria.contains(verdict.criterion()))
          .map(verdict -> new CriterionVerdict(verdict.criterion(), WITHDRAWN, "", issue))
          .forEach(stored::add);
    }
    return stored;
  }

  /** {@code verdict} as it is stored for {@code criterion}; {@code null} for no known status. */
  private static CriterionVerdict stored(CriterionVerdict verdict, String criterion, String issue) {
    var status = verdict.status() == null ? "" : verdict.status().strip().toLowerCase(Locale.ROOT);
    return switch (status) {
      case LinkedIssueCriteria.VERDICT_MET, LinkedIssueCriteria.VERDICT_UNMET ->
          new CriterionVerdict(criterion, status, MarkdownSafe.oneLine(verdict.note()), issue);
      case VERDICT_UNCLEAR -> new CriterionVerdict(criterion, status, "", issue);
      default -> null;
    };
  }

  /** The one of two verdicts of a round on one criterion that decides; {@code first} when equal. */
  private static CriterionVerdict weightier(CriterionVerdict first, CriterionVerdict later) {
    return first == null || weight(later) > weight(first) ? later : first;
  }

  /** Met over unmet with evidence, over unmet without, over unclear. */
  private static int weight(CriterionVerdict verdict) {
    if (LinkedIssueCriteria.VERDICT_MET.equals(verdict.status())) {
      return 3;
    }
    if (VERDICT_UNCLEAR.equals(verdict.status())) {
      return 0;
    }
    return verdict.note().isEmpty() ? 1 : 2;
  }

  /**
   * The newest stored verdict on each criterion: those of {@code round}, this round's ({@link
   * #ofRound}), and for a criterion this round did not judge those of the newest earlier round that
   * did. A round that said nothing of a criterion changes nothing. A round that only called it
   * unclear does not judge it either, but the evidence of an unmet verdict older than that round is
   * no longer shown as current: the call looked again and could not confirm it, so the line says
   * unmet with no evidence until a call judges the criterion again. A verdict stored without its
   * issue's key, as a build before this one could only have written, is not a record.
   *
   * @param earlier the stored rounds of the pull request, newest first
   */
  static List<CriterionVerdict> latest(List<CriterionVerdict> round, List<ReviewResponse> earlier) {
    var latest = new LinkedHashMap<Key, CriterionVerdict>();
    for (var at = earlier.size() - 1; at >= 0; at--) {
      keep(latest, earlier.get(at).linkedIssueCriteria(), true);
    }
    keep(latest, round, true);
    return List.copyOf(latest.values());
  }

  /**
   * Takes {@code stored} into {@code latest}; with {@code inItsOrder} a criterion it holds moves
   * behind those before it, so the newest round that stored an issue also gives its order.
   */
  private static void keep(
      Map<Key, CriterionVerdict> latest, List<CriterionVerdict> stored, boolean inItsOrder) {
    for (var verdict : stored) {
      if (verdict.issue() == null || verdict.criterion() == null) {
        continue;
      }
      var key = new Key(verdict.issue(), verdict.criterion());
      var before = inItsOrder ? latest.remove(key) : latest.get(key);
      if (!VERDICT_UNCLEAR.equals(verdict.status())) {
        latest.put(key, verdict);
      } else if (before != null) {
        latest.put(
            key,
            LinkedIssueCriteria.VERDICT_UNMET.equals(before.status())
                ? new CriterionVerdict(
                    verdict.criterion(), LinkedIssueCriteria.VERDICT_UNMET, "", verdict.issue())
                : before);
      }
    }
  }

  /**
   * The criteria of {@code latest} that stand unmet now. A record is shown only for an issue the
   * pull request links now ({@code linked}): for one that was read, when the section still lists
   * the record's text; for one that is linked but could not be read this time, as it is, since the
   * list cannot be checked; for one that is not linked, or when nothing is, not at all. The order
   * is the issues' as linked, then the criteria's as the section lists them; the records of an
   * issue that was not read keep the order they were stored in, which is the order of its criteria
   * when it was last read ({@link #toStore}).
   */
  static List<CriterionVerdict> current(
      List<CriterionVerdict> latest, TicketContextResolver.Linked linked) {
    var read = TicketContextResolver.linkedKeys(linked.section());
    var standing = new ArrayList<CriterionVerdict>();
    for (var verdict : latest) {
      if (LinkedIssueCriteria.VERDICT_UNMET.equals(verdict.status())
          && (read.contains(verdict.issue())
              ? listed(verdict.issue(), linked.section()).contains(verdict.criterion())
              : linked.mayLink(verdict.issue()))) {
        standing.add(verdict);
      }
    }
    // The sort is stable, so what compares equal keeps the stored order.
    standing.sort(
        Comparator.comparingInt(
                (CriterionVerdict verdict) -> position(linked.keys(), verdict.issue()))
            .thenComparing(CriterionVerdict::issue)
            .thenComparingInt(
                verdict ->
                    position(listed(verdict.issue(), linked.section()), verdict.criterion())));
    return standing;
  }

  /** Where {@code item} stands in {@code list}; after everything listed when it is not there. */
  private static int position(List<String> list, String item) {
    var at = list.indexOf(item);
    return at < 0 ? Integer.MAX_VALUE : at;
  }

  /**
   * {@code records}, the criteria standing unmet, with this round's {@code verdicts} taken in: what
   * {@link #latest} and {@link #current} give when {@code records} do not hold the round yet, and
   * {@code records} themselves when they do.
   */
  static List<CriterionVerdict> withRound(
      List<CriterionVerdict> records, List<CriterionVerdict> verdicts, String linkedIssues) {
    var latest = new LinkedHashMap<Key, CriterionVerdict>();
    keep(latest, records, false);
    keep(latest, ofRound(verdicts, linkedIssues), false);
    return latest.values().stream()
        .filter(verdict -> LinkedIssueCriteria.VERDICT_UNMET.equals(verdict.status()))
        .toList();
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
