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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Which open rows the stored rounds account for, and which only the row knows: the reading that
 * keeps a lost write from leaving a row open for good without closing a finding opened again.
 */
class UnrecordedFindingsTest {

  private static final ReviewResponse.Finding RACE = finding("src/A.java", "Race");
  private static final ReviewResponse.Finding LEAK = finding("src/B.java", "Leak");

  private static ReviewResponse.Finding finding(String file, String title) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file(file)
        .line(3)
        .title(title)
        .suggestionOld("x();")
        .build();
  }

  /** An open row of {@code finding}, raised at {@code raisedHead} and last set at {@code setAt}. */
  private static FindingLedger.Row row(
      ReviewResponse.Finding finding, String raisedHead, String setAt) {
    var subject = FindingLedger.Subject.of(finding);
    return new FindingLedger.Row(
        subject.key(),
        subject,
        null,
        null,
        new FindingLedger.Status(FindingLedger.OPEN, raisedHead, setAt),
        FindingLedger.Thread.NONE);
  }

  private static ReviewResponse raising(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder().findings(List.of(findings)).build();
  }

  private static ReviewResponse reporting(int id, String status, String note) {
    return ReviewResponse.builder()
        .previousFindingsStatus(List.of(new ReviewResponse.PreviousFindingStatus(id, status, note)))
        .build();
  }

  private static List<ReviewResponse.Finding> unrecorded(
      FindingLedger.Row row, List<ReviewResponse> newestFirst, String... heads) {
    return UnrecordedFindings.of(List.of(row), newestFirst, Arrays.asList(heads)).rounds().stream()
        .flatMap(round -> round.unrecordedFindings().stream())
        .toList();
  }

  @Test
  void aFindingNoStoredRoundRaisedIsHandedOnAsTheRowKeepsIt() {
    var rows = List.of(row(RACE, "lost", "lost"), row(LEAK, null, "lost"));

    var unrecorded =
        UnrecordedFindings.of(
            rows, List.of(raising(finding("src/C.java", "Other"))), List.of("h1"));

    assertEquals(2, unrecorded.rounds().size(), "one round for each head");
    assertEquals(List.of(LEAK), unrecorded.rounds().get(0).unrecordedFindings());
    assertNull(unrecorded.heads().get(0), "a row that does not know where it was raised");
    assertEquals(List.of(RACE), unrecorded.rounds().get(1).unrecordedFindings());
    assertEquals("lost", unrecorded.heads().get(1));
    assertTrue(unrecorded.rounds().get(1).findings().isEmpty(), "it takes no number of a round");
    assertEquals(List.of(rows.get(1).key(), rows.get(0).key()), unrecorded.keys());
  }

  @Test
  void aFindingTheStoredRoundsHoldOpenIsTheirs() {
    assertEquals(List.of(), unrecorded(row(RACE, "h1", "h1"), List.of(raising(RACE)), "h1"));
  }

  @Test
  void aCloseAfterTheRowWasSetIsALostWrite() {
    for (var closing :
        List.of(
            reporting(1, "resolved", "n"),
            reporting(1, "justified", "n"),
            reporting(1, "superseded", FollowUpAnalyzer.SUPERSEDED_NOTE),
            ReviewResponse.builder().closedEarlierRound(List.of(RACE)).build())) {
      assertEquals(
          List.of(),
          unrecorded(row(RACE, "h1", "h1"), List.of(closing, raising(RACE)), "h2", "h1"));
    }
  }

  /** What the bot never closed under its own note, or under an id the round has, closes nothing. */
  @Test
  void aStatusThatClosesNoFindingLeavesItOpenInTheRounds() {
    for (var status :
        List.of(
            reporting(1, "unresolved", "n"),
            reporting(1, "superseded", "the model's own"),
            reporting(0, "resolved", "n"),
            reporting(2, "resolved", "n"))) {
      var rounds = new StoredDispositions(List.of(status, raising(RACE)), List.of("h2", "h1"));

      assertTrue(rounds.accountFor(row(RACE, "h1", "h1")));
      assertTrue(rounds.unwrittenClose(row(RACE, "h1", "h1")).isEmpty());
    }
  }

  /** The row was set by the round that closed the finding, by a later one, or by one not stored. */
  @Test
  void aRowSetAtOrAfterTheCloseIsOpenAgain() {
    var rounds = List.of(raising(LEAK), reporting(1, "resolved", "n"), raising(RACE));

    assertEquals(List.of(RACE), unrecorded(row(RACE, "h1", "h2"), rounds, "h3", "h2", "h1"));
    assertEquals(List.of(RACE), unrecorded(row(RACE, "h1", "h3"), rounds, "h3", "h2", "h1"));
    assertEquals(List.of(RACE), unrecorded(row(RACE, "h1", "lost"), rounds, "h3", "h2", "h1"));
  }

  /** With the rounds' heads not known, nothing shows that the close came later. */
  @Test
  void roundsWithNoKnownHeadCloseNothing() {
    var rounds = List.of(reporting(1, "resolved", "n"), raising(RACE));

    assertEquals(List.of(RACE), unrecorded(row(RACE, "h1", "h1"), rounds, "h1"));
    assertEquals(List.of(RACE), unrecorded(row(RACE, "h1", "h1"), rounds, "h2", null));
  }

  @Test
  void aFindingRaisedAgainAfterItsCloseIsTheRounds() {
    var rounds = List.of(raising(RACE), reporting(1, "resolved", "n"), raising(RACE));

    assertEquals(List.of(), unrecorded(row(RACE, "h1", "h3"), rounds, "h3", "h2", "h1"));
  }

  /** A closed row and one nothing could place are not counted again. */
  @Test
  void aClosedRowAndOneWithNoFileAreLeftOut() {
    var closed = row(RACE, "h1", "h1").withStatus(FindingLedger.RESOLVED, "h2");

    assertEquals(List.of(), unrecorded(closed, List.of()));
    assertEquals(List.of(), unrecorded(row(finding(null, "Nowhere"), "h1", "h1"), List.of()));
    assertTrue(UnrecordedFindings.of(List.of(closed), List.of(), List.of()).isEmpty());
  }

  /** A round handed on this way says nothing about where the stored rounds closed a finding. */
  @Test
  void aRoundOfUnrecordedFindingsIsNoStoredRound() {
    var handedOn = ReviewResponse.builder().unrecordedFindings(List.of(LEAK)).build();

    var rounds =
        new StoredDispositions(
            List.of(reporting(1, "resolved", "n"), raising(RACE), handedOn),
            List.of("h2", "h1", "lost"));

    assertTrue(rounds.unwrittenClose(row(RACE, "lost", "lost")).isEmpty());
    assertTrue(rounds.unwrittenClose(row(RACE, "h1", "h1")).isPresent());
  }
}
