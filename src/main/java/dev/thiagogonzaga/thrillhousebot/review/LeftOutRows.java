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

import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The stored rows a round gave no status, completed from what the stored rounds say (#1437). A
 * finding an earlier round closed gets no status again, so a row that round could not write stayed
 * open for good, with its finding out of the count and its thread resolved.
 *
 * <ul>
 *   <li>An open row whose finding a stored round closed or replaced after the row was last set
 *       ({@link StoredRounds#unwritten}) gets that status. A close hands on its thread.
 *   <li>A close left unfinished because its thread could not be resolved ({@link
 *       FindingLedger.Status#unfinished}) has its thread tried again. One a maintainer's reply left
 *       stays as it is while no review has read the reply ({@link StoredRounds#awaitsReview}): a
 *       round that gave it no status could not read the rows, and settles nothing.
 *   <li>An open row of a finding with no file is {@link FindingLedger#SUPERSEDED}: no round holds
 *       such a finding but the one right after it, and only while the model reports it, so this
 *       round no longer counts it. While the round holds its approval for one no stored round
 *       accounts for ({@link UnrecordedFindings#unplaced}), its row stays open.
 * </ul>
 *
 * <p>Only the threads that were open at the close are handed on: one opened since is a finding
 * raised again ({@link StoredRounds#openedBeforeClose}).
 *
 * <p>Any other open row stays open. None of this moves a status the pull request has not seen, so a
 * round with nothing else to say still posts nothing.
 */
final class LeftOutRows {

  private LeftOutRows() {}

  /**
   * {@code update}, what {@code round} changed, with the rows it left out completed.
   *
   * @param stored the pull request's rows
   * @param rounds what the stored rounds say of them
   * @param roots the bot's finding threads, by key ({@link FindingLedger#markedRoots})
   * @param held whether the round holds its approval because an open finding may be missing from it
   *     ({@link ReviewContextLoader.ReviewContext#openFindingsUnread})
   */
  static FindingLedger.Update complete(
      FindingLedger.Update update,
      FindingLedger.Round round,
      Map<String, FindingLedger.Row> stored,
      StoredRounds rounds,
      Map<String, List<GitHubReviewClient.PullRequestComment>> roots,
      boolean held) {
    var rows = new LinkedHashMap<>(update.rows());
    var threads = new ArrayList<AddressedThreads.Left>();
    for (var left : leftOut(round, stored)) {
      var row = rows.getOrDefault(left.key(), left);
      var status = closingStatus(row, rounds, held);
      if (status.isPresent()) {
        var setBy = closingRound(row, rounds, round);
        rows.put(row.key(), row.withStatus(status.get(), round.head(), setBy));
        if (row.subject().file() != null && !FindingLedger.REPLACED.equals(status.get())) {
          threads.add(new AddressedThreads.Left(left.key(), threadsOf(left, rounds, roots)));
        }
      }
    }
    return new FindingLedger.Update(rows, update.statusMoved(), threads);
  }

  /** The status {@code row} is closed with, or empty when nothing closed its finding. */
  private static Optional<String> closingStatus(
      FindingLedger.Row row, StoredRounds rounds, boolean held) {
    if (row.status().unfinished()) {
      return rounds.awaitsReview(row) ? Optional.empty() : Optional.of(row.status().value());
    }
    if (row.subject().file() != null) {
      return rounds.unwritten(row);
    }
    return held && rounds.leaveToRow(row)
        ? Optional.empty()
        : Optional.of(FindingLedger.SUPERSEDED);
  }

  /**
   * The round {@code row}'s status is recorded as set by: the one that closed its finding, not the
   * one that writes it late, which by the order of the rounds would have closed it again. The round
   * itself where no stored round closed it, as for an item another finding replaced.
   */
  private static Long closingRound(
      FindingLedger.Row row, StoredRounds rounds, FindingLedger.Round round) {
    if (row.status().unfinished()) {
      return row.status().round();
    }
    var closedBy = rounds.closedBy(row);
    return closedBy == null ? round.id() : closedBy;
  }

  /** The rows open or unfinished that {@code round} neither gave a status nor raised again. */
  private static List<FindingLedger.Row> leftOut(
      FindingLedger.Round round, Map<String, FindingLedger.Row> stored) {
    var raised =
        round.raised().stream()
            .map(finding -> FindingLedger.Subject.of(finding).key())
            .collect(Collectors.toSet());
    return stored.values().stream()
        .filter(row -> FindingLedger.OPEN.equals(row.status().value()) || row.status().unfinished())
        .filter(row -> !round.statuses().containsKey(row.key()) && !raised.contains(row.key()))
        .toList();
  }

  /**
   * The root comments of the threads that were open when {@code row}'s finding was closed ({@link
   * StoredRounds#openedBeforeClose}), and the one the row recorded when it is not among the
   * comments that were read.
   */
  private static Set<Long> threadsOf(
      FindingLedger.Row row,
      StoredRounds rounds,
      Map<String, List<GitHubReviewClient.PullRequestComment>> roots) {
    var read = roots.getOrDefault(row.key(), List.of());
    var ids = new LinkedHashSet<Long>();
    var recorded = row.thread().id();
    if (recorded != null && read.stream().noneMatch(root -> root.id() == recorded)) {
      ids.add(recorded);
    }
    read.stream()
        .filter(root -> rounds.openedBeforeClose(row, root))
        .forEach(root -> ids.add(root.id()));
    return ids;
  }
}
