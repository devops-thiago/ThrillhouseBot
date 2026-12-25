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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import java.util.function.LongFunction;

/**
 * The findings the stored rows hold and the stored rounds do not count (#1437): the round that
 * opened them posted its review and wrote its rows, and then ended without its response stored, or
 * its response can no longer be read. Nothing else a follow-up reads names such a finding, so it
 * left the count and the re-check with its thread and its row still open. One that a maintainer's
 * reply closed since is among them until a review has read that reply ({@link
 * StoredRounds#awaitsReview}): it is weighed like the others, so the reply closes it there too.
 *
 * <p>Each is handed on in a round of its own, put after the stored ones as the newest, so nothing
 * they say closes or replaces it: whatever they do say of it was weighed already ({@link
 * StoredRounds}). Its findings are not {@link ReviewResponse#findings}: no stored status was given
 * on them, so they never take a number a stored round's statuses use, and they are never the
 * effective previous round. The replay adds them to the open set ({@link
 * ReviewResponse#unrecordedFindings}), and the approve backstop gives each a status as it does any
 * older round's finding.
 *
 * @param rounds the rounds to put before the stored ones, which are listed newest first
 * @param unplaced the keys of the findings with no file, which no round can hand on: the review
 *     holds its approval for them instead. Empty once such a hold was given and the pull request
 *     has another head since ({@link StoredRounds#heldOnAnotherHead}): nothing can show that one of
 *     them was fixed, so without an end it would hold the pull request for good
 * @param news the keys of the findings no stored round has read from their rows yet, for the log
 */
record UnrecordedFindings(List<Round> rounds, List<String> unplaced, List<String> news) {

  /**
   * One round to put before the stored ones.
   *
   * @param head the head its findings were raised at; {@code null} when not known
   * @param id the round that last set their rows; {@code null} when not known
   * @param start when the round that raised them started, from which on it is looked for when that
   *     copy appeared on the pull request: a {@code resolved} directive on the conversation has to
   *     be written since then ({@link ConversationComments#since}). {@code null} when not known
   */
  record Round(String head, Long id, Instant start, ReviewResponse response) {

    /**
     * The same findings as ones the round raised, for what reads a round's answer rather than the
     * open set: whether a finding raised now was answered already, and the answered ones the model
     * is told about.
     */
    ReviewResponse asRaised() {
      return ReviewResponse.builder().findings(response.unrecordedFindings()).build();
    }
  }

  /**
   * The findings of {@code rows} that {@code stored} leaves to the row to tell.
   *
   * @param head the head under review
   * @param startOf when a review session started, by its id; {@code null} for one that is gone
   */
  static UnrecordedFindings of(
      Collection<FindingLedger.Row> rows,
      StoredRounds stored,
      String head,
      LongFunction<Instant> startOf) {
    var left =
        rows.stream()
            .filter(stored::leaveToRow)
            .sorted(Comparator.comparing(FindingLedger.Row::key))
            .toList();
    var placed = left.stream().filter(row -> row.subject().file() != null).toList();
    var rounds =
        placed.stream()
            .map(
                row ->
                    new Round(
                        row.status().raisedHead(),
                        row.status().round(),
                        raisedAt(row, startOf),
                        ReviewResponse.builder()
                            .unrecordedFindings(List.of(stored.finding(row)))
                            .build()))
            .toList();
    var noFile = left.stream().filter(row -> row.subject().file() == null).toList();
    var unplaced =
        noFile.stream().allMatch(row -> stored.heldOnAnotherHead(row, head))
            ? List.<String>of()
            : noFile.stream().map(FindingLedger.Row::key).toList();
    var news =
        left.stream().filter(row -> !stored.hasRead(row)).map(FindingLedger.Row::key).toList();
    return new UnrecordedFindings(rounds, unplaced, news);
  }

  /**
   * When the round that raised the finding of the open {@code row} started; {@code null} when not
   * known. A closed row names the round that closed the finding, and an open one may name the first
   * that listed it: what the bot posted on the head it was raised on then tells ({@link
   * ConversationComments#since}).
   */
  private static Instant raisedAt(FindingLedger.Row row, LongFunction<Instant> startOf) {
    var status = row.status();
    return status.round() != null
            && FindingLedger.OPEN.equals(status.value())
            && !status.onlyListed()
        ? startOf.apply(status.round())
        : null;
  }

  /** {@code entry} of each of these rounds, then {@code stored}, the stored rounds' own entries. */
  <T> List<T> before(List<T> stored, Function<Round, T> entry) {
    var all = new ArrayList<T>(rounds.size() + stored.size());
    rounds.forEach(round -> all.add(entry.apply(round)));
    all.addAll(stored);
    return all;
  }

  /** The keys of every finding handed on. */
  List<String> keys() {
    return rounds.stream()
        .flatMap(round -> round.response().unrecordedFindings().stream())
        .map(finding -> FindingLedger.Subject.of(finding).key())
        .toList();
  }
}
