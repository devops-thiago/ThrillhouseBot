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
import java.util.Objects;
import java.util.TreeMap;

/**
 * The open findings the stored rows hold and no stored round accounts for (#1437): the round that
 * raised them posted its review and wrote its rows, and then ended without its response stored, or
 * its response can no longer be read. Nothing else a follow-up reads names such a finding, so it
 * left the count and the re-check with its thread and its row still open.
 *
 * <p>Each is handed on in a round of its own, placed after the stored ones as the oldest. Its
 * findings are not {@link ReviewResponse#findings}: no stored status was given on them, so they
 * never take a number a stored round's statuses use, and they are never the effective previous
 * round. The replay adds them to the open set ({@link ReviewResponse#unrecordedFindings}), and the
 * approve backstop gives each a status as it does any older round's finding.
 *
 * @param rounds one round for each head the findings were raised at
 * @param heads the head of each of {@code rounds}; {@code null} when a row does not know it
 */
record UnrecordedFindings(List<ReviewResponse> rounds, List<String> heads) {

  static final UnrecordedFindings NONE = new UnrecordedFindings(List.of(), List.of());

  /**
   * Those among {@code rows}. A row with no file is left out: nothing could place its finding in
   * the diff, and no comment can name it, so nothing could close it again.
   *
   * @param priorRounds the stored rounds' responses, newest first
   * @param priorHeads the head each of them reviewed, in the same order
   */
  static UnrecordedFindings of(
      Collection<FindingLedger.Row> rows,
      List<ReviewResponse> priorRounds,
      List<String> priorHeads) {
    var stored = new StoredDispositions(priorRounds, priorHeads);
    var byHead = new TreeMap<String, List<ReviewResponse.Finding>>();
    rows.stream()
        .filter(row -> FindingLedger.OPEN.equals(row.status().value()))
        .filter(row -> row.subject().file() != null)
        .filter(row -> !stored.accountFor(row))
        .sorted(Comparator.comparing(FindingLedger.Row::key))
        .forEach(
            row ->
                byHead
                    .computeIfAbsent(
                        Objects.toString(row.status().raisedHead(), ""), head -> new ArrayList<>())
                    .add(row.subject().asFinding()));
    var rounds = new ArrayList<ReviewResponse>();
    var heads = new ArrayList<String>();
    byHead.forEach(
        (head, findings) -> {
          rounds.add(ReviewResponse.builder().unrecordedFindings(findings).build());
          heads.add(head.isEmpty() ? null : head);
        });
    return new UnrecordedFindings(rounds, heads);
  }

  /** Whether there are none. */
  boolean isEmpty() {
    return rounds.isEmpty();
  }

  /** The keys of the findings, for the log. */
  List<String> keys() {
    return rounds.stream()
        .flatMap(round -> round.unrecordedFindings().stream())
        .map(finding -> FindingLedger.Subject.of(finding).key())
        .toList();
  }

  /** {@code stored} followed by {@code added}; {@code stored} may hold nulls. */
  static <T> List<T> joined(List<T> stored, List<T> added) {
    var all = new ArrayList<>(stored);
    all.addAll(added);
    return all;
  }
}
