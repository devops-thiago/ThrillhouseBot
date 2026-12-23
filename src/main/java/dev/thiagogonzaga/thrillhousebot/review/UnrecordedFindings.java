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
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

/**
 * The open findings the stored rows hold and the stored rounds do not count (#1437): the round that
 * opened them posted its review and wrote its rows, and then ended without its response stored, or
 * its response can no longer be read. Nothing else a follow-up reads names such a finding, so it
 * left the count and the re-check with its thread and its row still open.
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
 * @param unplaced whether a finding with no file is among them, which no round can hand on
 * @param news the keys of the findings no stored round has counted this way yet, for the log
 */
record UnrecordedFindings(List<Round> rounds, boolean unplaced, List<String> news) {

  /**
   * One round to put before the stored ones.
   *
   * @param head the head its findings were raised at; {@code null} when not known
   * @param id the round that last set their rows; {@code null} when not known
   */
  record Round(String head, Long id, ReviewResponse response) {}

  /** The rows' findings {@code stored} does not count and did not close without writing it. */
  static UnrecordedFindings of(Collection<FindingLedger.Row> rows, StoredRounds stored) {
    var left =
        rows.stream()
            .filter(row -> FindingLedger.OPEN.equals(row.status().value()))
            .filter(row -> !stored.count(row) && stored.unwritten(row).isEmpty())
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
                        ReviewResponse.builder()
                            .unrecordedFindings(List.of(stored.finding(row)))
                            .build()))
            .toList();
    var news =
        placed.stream()
            .filter(row -> !stored.reached(row.status().round()))
            .map(FindingLedger.Row::key)
            .toList();
    return new UnrecordedFindings(rounds, placed.size() < left.size(), news);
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
