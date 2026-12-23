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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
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
 *   <li>An open row whose finding a stored round closed after the row was opened ({@link
 *       StoredDispositions#unwrittenClose}) gets that status, and its thread is looked at again.
 *   <li>An open row of a double-check item a stored round's finding replaced is {@link
 *       FindingLedger#REPLACED}.
 *   <li>A close left unfinished because its thread could not be resolved ({@link
 *       FindingLedger.Status#unfinished}) has its thread tried again.
 * </ul>
 *
 * <p>Any other open row stays open. None of this moves a status the pull request has not seen, so a
 * round with nothing else to say still posts nothing.
 */
final class LeftOutRows {

  private LeftOutRows() {}

  /**
   * What the round was read from.
   *
   * @param stored the pull request's rows
   * @param rounds the prior rounds' responses, newest first
   * @param heads the head each of {@code rounds} reviewed, in the same order
   * @param inlineComments the pull request's review comments, read before the round posted its own
   */
  record Sources(
      Map<String, FindingLedger.Row> stored,
      List<ReviewResponse> rounds,
      List<String> heads,
      InlineComments inlineComments,
      BotIdentity bot) {}

  /** {@code update}, what {@code round} changed, with the rows it left out completed. */
  static FindingLedger.Update complete(
      FindingLedger.Update update, FindingLedger.Round round, Sources from) {
    var left = leftOut(round, from.stored());
    if (left.isEmpty()) {
      return update;
    }
    var dispositions = new StoredDispositions(from.rounds(), from.heads());
    var replaced = replacedKeys(from);
    var roots = FindingLedger.markedRoots(from.inlineComments().comments(), from.bot());
    var rows = new LinkedHashMap<>(update.rows());
    var threads = new ArrayList<AddressedThreads.Left>();
    for (var stored : left) {
      var row = rows.getOrDefault(stored.key(), stored);
      closingStatus(row, dispositions, replaced)
          .ifPresent(
              status -> {
                rows.put(row.key(), row.withStatus(status, round.head()));
                threads.add(new AddressedThreads.Left(row.key(), threadsOf(row, roots)));
              });
    }
    return new FindingLedger.Update(rows, update.statusMoved(), threads);
  }

  /** The status {@code row} is closed with, or empty when nothing closed its finding. */
  private static Optional<String> closingStatus(
      FindingLedger.Row row, StoredDispositions dispositions, Set<String> replaced) {
    if (row.status().unfinished()) {
      return Optional.of(row.status().value());
    }
    return dispositions
        .unwrittenClose(row)
        .or(
            () ->
                Optional.of(FindingLedger.REPLACED).filter(status -> replaced.contains(row.key())));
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

  /** The double-check items a later stored round's finding replaced. */
  private static Set<String> replacedKeys(Sources from) {
    var threads =
        new FollowUpAnalyzer.Threads(
            from.inlineComments().comments(),
            from.bot(),
            List.<ReviewResponse.Finding>of()::contains);
    return FollowUpAnalyzer.replacedPriors(from.rounds(), List.of(), threads).stream()
        .map(finding -> FindingLedger.Subject.of(finding).key())
        .collect(Collectors.toSet());
  }

  /** The root comments of every thread posted for {@code row}'s finding, the recorded one too. */
  private static Set<Long> threadsOf(
      FindingLedger.Row row, Map<String, List<GitHubReviewClient.PullRequestComment>> roots) {
    var ids = new LinkedHashSet<Long>();
    if (row.thread().id() != null) {
      ids.add(row.thread().id());
    }
    roots.getOrDefault(row.key(), List.of()).forEach(comment -> ids.add(comment.id()));
    return ids;
  }
}
