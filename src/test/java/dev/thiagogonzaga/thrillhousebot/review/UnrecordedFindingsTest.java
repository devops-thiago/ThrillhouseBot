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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.ReviewResponse.User;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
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

  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  /** The head under review. */
  private static final String HEAD = "now";

  /** When some of the review sessions started; the others are gone. */
  private static final Map<Long, Instant> STARTS =
      Map.of(1L, Instant.parse("2026-01-01T00:00:00Z"), 2L, Instant.parse("2026-01-02T00:00:00Z"));

  /** An open row of {@code finding}, last set by the round {@code setBy}. */
  private static FindingLedger.Row row(ReviewResponse.Finding finding, Long setBy) {
    var subject = FindingLedger.Subject.of(finding);
    return new FindingLedger.Row(
        subject.key(),
        subject,
        null,
        null,
        new FindingLedger.Status(FindingLedger.OPEN, "head", "head", setBy),
        FindingLedger.Thread.NONE);
  }

  private static PriorRounds rounds(List<ReviewResponse> newestFirst, Long... ids) {
    return new PriorRounds(newestFirst, List.of(), List.of(), List.of(), Arrays.asList(ids));
  }

  private static StoredRounds stored(List<ReviewResponse> newestFirst, Long... ids) {
    return new StoredRounds(rounds(newestFirst, ids), List.of(), BOT);
  }

  private static ReviewResponse raising(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder().findings(List.of(findings)).build();
  }

  private static ReviewResponse reporting(int id, String status, String note) {
    return ReviewResponse.builder()
        .previousFindingsStatus(List.of(new ReviewResponse.PreviousFindingStatus(id, status, note)))
        .build();
  }

  /** The findings handed on for {@code row}. */
  private static List<ReviewResponse.Finding> unrecorded(
      FindingLedger.Row row, List<ReviewResponse> newestFirst, Long... ids) {
    return UnrecordedFindings.of(List.of(row), stored(newestFirst, ids), HEAD, STARTS::get)
        .rounds()
        .stream()
        .flatMap(round -> round.response().unrecordedFindings().stream())
        .toList();
  }

  @Test
  void eachFindingComesBeforeTheStoredRoundsWhereNothingTheySayReachesIt() {
    var other = finding("src/C.java", "Other");
    var rows = List.of(row(RACE, 2L), row(LEAK, null), row(other, 9L));

    var unrecorded =
        UnrecordedFindings.of(
            rows, stored(List.of(raising(), raising()), 5L, 1L), HEAD, STARTS::get);

    var ids = unrecorded.before(List.of(5L, 1L), UnrecordedFindings.Round::id);
    assertEquals(List.of(5L, 1L), ids.subList(3, 5));
    assertEquals(new HashSet<>(Arrays.asList(2L, null, 9L)), new HashSet<>(ids.subList(0, 3)));
    assertEquals(3, unrecorded.keys().size());
    assertEquals(
        Set.of(rows.get(1).key(), rows.get(2).key()),
        Set.copyOf(unrecorded.news()),
        "no stored round has seen these yet");
    assertEquals(List.of(), unrecorded.unplaced());
    assertTrue(
        unrecorded.rounds().stream().allMatch(round -> round.response().findings().isEmpty()),
        "it takes no number of a round");
  }

  /**
   * When the round that raised the finding of {@code row} started, as a comment is read against.
   */
  private static Instant startOf(FindingLedger.Row row) {
    var rounds = UnrecordedFindings.of(List.of(row), stored(List.of()), HEAD, STARTS::get).rounds();
    assertEquals(1, rounds.size());
    return rounds.getFirst().start();
  }

  /**
   * A comment on the conversation has to be written after the round that raised the finding started
   * (#1897): with no known start it clears nothing. The round a closed row names closed the
   * finding, and may have started long after the one that raised it.
   */
  @Test
  void aFindingHandedOnCarriesTheStartOfTheRoundThatRaisedIt() {
    assertEquals(STARTS.get(2L), startOf(row(RACE, 2L)));
    assertNull(startOf(row(RACE, 9L)), "the session is gone");
    assertNull(startOf(row(RACE, null)), "written before the round was kept");
    assertNull(startOf(closedByReply(RACE, 2L)));
    assertNull(startOf(listedBy(2L, "before")), "raised on that head by a review before it");
    assertEquals(STARTS.get(2L), startOf(listedBy(2L, null)), "and here nothing says where");
    assertNull(startOf(row(RACE, 1L).withStatus(FindingLedger.JUSTIFIED, "head", 2L)));
  }

  /**
   * The stored rounds hold a finding a review that was not stored raised again: that review's start
   * is what a comment on the conversation is read against (#1897).
   */
  @Test
  void aFindingRaisedAgainByAReviewThatWasNotStoredHasItsStart() {
    var key = row(RACE, 2L).key();
    var raised = stored(List.of(raising(RACE)), 1L);
    var since = stored(List.of(raising(RACE), raising(RACE)), 3L, 1L);

    assertEquals(Map.of(key, STARTS.get(2L)), raisedAgain(raised, row(RACE, 2L)));
    assertEquals(
        Map.of(key, Instant.MAX), raisedAgain(raised, row(RACE, 9L)), "the session is gone");
    assertEquals(Map.of(), raisedAgain(raised, row(RACE, 1L)), "the round is stored");
    assertEquals(Map.of(), raisedAgain(raised, row(RACE, null)), "nothing says which review");
    assertEquals(Map.of(), raisedAgain(since, row(RACE, 2L)), "a later stored round raised it");
    assertEquals(Map.of(), raisedAgain(raised, row(LEAK, 2L)), "no stored round raised it");
    assertEquals(Map.of(), raisedAgain(raised, closedByReply(RACE, 2L)), "it is closed");
    assertEquals(Map.of(), raisedAgain(raised, listedBy(2L, null)), "no row before that review");
    assertEquals(Map.of(), raisedAgain(raised, listedBy(2L, "before")), "it opened a closed row");
  }

  /** The row of {@link #RACE}, last raised at {@code raisedHead}, that {@code round} listed. */
  private static FindingLedger.Row listedBy(Long round, String raisedHead) {
    var row = row(RACE, round);
    return new FindingLedger.Row(
        row.key(),
        row.subject(),
        row.anchor(),
        row.blobSha(),
        new FindingLedger.Status(FindingLedger.OPEN, raisedHead, null, round),
        row.thread());
  }

  /** A stored round whose response cannot be read says nothing, as one that was not stored. */
  @Test
  void aRoundThatCannotBeReadCountsAsNotStored() {
    var unreadable =
        new FollowUpAnalyzer(TestMappers.strict())
            .parsePreviousResponses(List.of(SummaryCall.RESULT_NOT_STORED))
            .getFirst();
    var again = row(RACE, 2L);

    assertEquals(
        Map.of(again.key(), STARTS.get(2L)),
        raisedAgain(stored(List.of(unreadable, raising(RACE)), 2L, 1L), again));
    assertEquals(
        Map.of(),
        raisedAgain(stored(List.of(raising(), raising(RACE)), 2L, 1L), again),
        "a round that was read, and did not raise it");
  }

  /**
   * The head tells of a copy the stored rounds may not have: one a review that was not stored
   * raised, or one whose row does not name the review that raised it. A review that only listed the
   * finding started after that copy was raised.
   */
  @Test
  void anOpenRowTellsOfANewerCopyByTheHeadItWasRaisedOn() {
    var key = row(RACE, 2L).key();
    var raised = stored(List.of(raising(RACE)), 1L);
    var since = stored(List.of(raising(RACE), raising()), 3L, 1L);
    var listed = listedBy(2L, "before");

    assertEquals(Map.of(key, "head"), raised.raisedHeads(List.of(row(RACE, 2L))));
    assertEquals(Map.of(key, "head"), raised.raisedHeads(List.of(row(RACE, null))));
    assertEquals(Map.of(key, "before"), raised.raisedHeads(List.of(listed)));
    assertEquals(Map.of(key, STARTS.get(2L)), raised.raisedBefore(List.of(listed), STARTS::get));

    for (var silent :
        List.of(row(RACE, 1L), listedBy(2L, null), closedByReply(RACE, 2L), row(LEAK, null))) {
      assertEquals(Map.of(), raised.raisedHeads(List.of(silent)));
    }
    assertEquals(Map.of(), since.raisedHeads(List.of(row(RACE, 2L))), "a later round raised it");
    var closed = stored(List.of(reporting(1, "resolved", "n"), raising(RACE)), 2L, 1L);
    assertEquals(
        Map.of(), closed.raisedHeads(List.of(row(RACE, null))), "a stored round closed it");
    for (var unknown : List.of(row(RACE, 2L), row(RACE, null), listedBy(9L, "before"))) {
      assertEquals(Map.of(), raised.raisedBefore(List.of(unknown), STARTS::get));
    }
    assertEquals(Map.of(), since.raisedBefore(List.of(listed), STARTS::get));
    var none = stored(List.of());
    for (var later :
        List.of(listed, row(RACE, 1L).withStatus(FindingLedger.RESOLVED, "head", 2L))) {
      assertEquals(Map.of(key, STARTS.get(2L)), none.raisedBefore(List.of(later), STARTS::get));
    }
    assertEquals(
        Map.of(),
        none.raisedBefore(List.of(closedByReply(RACE, 2L)), STARTS::get),
        "a reply closed it, and the row names the review that raised it");
  }

  /**
   * A row names the review that closed its finding first, and a stored one that ran later closed it
   * again (#1915). When the stored one is the first, or its row names none, its own head tells.
   */
  @Test
  void aRowClosedBeforeAStoredRoundClosedItAgainTellsWhereItWasClosedFirst() {
    var again =
        stored(List.of(ReviewResponse.builder().closedEarlierRound(List.of(RACE)).build()), 3L);
    var first = row(RACE, 1L).withStatus(FindingLedger.RESOLVED, "first", 2L);

    assertEquals(Map.of(first.key(), "first"), again.firstClosedOn(List.of(first)));
    for (var silent :
        List.of(
            row(RACE, 2L),
            closedByReply(RACE, 2L),
            row(RACE, 1L).withStatus(FindingLedger.RESOLVED, "own", 3L),
            row(RACE, 1L).withStatus(FindingLedger.RESOLVED, "old", null),
            row(LEAK, 1L).withStatus(FindingLedger.RESOLVED, "other", 2L))) {
      assertEquals(Map.of(), again.firstClosedOn(List.of(silent)));
    }
  }

  private static Map<String, Instant> raisedAgain(StoredRounds rounds, FindingLedger.Row row) {
    return rounds.raisedAgain(List.of(row), STARTS::get);
  }

  @Test
  void aFindingTheStoredRoundsHoldOpenIsTheirs() {
    assertEquals(List.of(), unrecorded(row(RACE, 1L), List.of(raising(RACE)), 1L));
    assertEquals(List.of(), unrecorded(row(RACE, null), List.of(raising(RACE)), 1L));
  }

  @Test
  void aCloseByALaterRoundIsALostWrite() {
    for (var closing :
        List.of(
            reporting(1, "resolved", "n"),
            reporting(1, "justified", "n"),
            reporting(1, "superseded", FollowUpAnalyzer.SUPERSEDED_NOTE),
            ReviewResponse.builder().closedEarlierRound(List.of(RACE)).build())) {
      assertEquals(List.of(), unrecorded(row(RACE, 1L), List.of(closing, raising(RACE)), 2L, 1L));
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
      var rounds = stored(List.of(status, raising(RACE)), 2L, 1L);

      assertTrue(rounds.count(row(RACE, 1L)));
      assertTrue(rounds.unwritten(row(RACE, 1L)).isEmpty());
    }
  }

  /** The row was set by the round that closed the finding, by a later one, or by one not stored. */
  @Test
  void aRowSetAtOrAfterTheCloseIsOpenAgain() {
    var rounds = List.of(raising(LEAK), reporting(1, "resolved", "n"), raising(RACE));

    for (var setBy : List.of(2L, 3L, 4L, 9L)) {
      assertEquals(List.of(RACE), unrecorded(row(RACE, setBy), rounds, 4L, 2L, 1L));
    }
  }

  /** With the order not known, nothing shows that the close came later. */
  @Test
  void aCloseNothingShowsToBeLaterClosesNothing() {
    var rounds = List.of(reporting(1, "resolved", "n"), raising(RACE));

    assertEquals(List.of(RACE), unrecorded(row(RACE, null), rounds, 2L, 1L));
    assertEquals(List.of(RACE), unrecorded(row(RACE, 1L), rounds, 1L));
    assertEquals(List.of(RACE), unrecorded(row(RACE, 1L), rounds, null, 1L));
  }

  /**
   * The newest stored copy has the text a row does not keep; the row has the grade it was given.
   */
  @Test
  void aFindingOpenedAgainIsHandedOnWithTheStoredCopysText() {
    var told = RACE.toBuilder().risk("low").description("Two threads can write it.").build();
    var rounds = List.of(reporting(1, "resolved", "n"), raising(told));

    var handedOn = unrecorded(row(RACE, 5L), rounds, 2L, 1L);

    assertEquals(List.of(told.toBuilder().risk("high").build()), handedOn);
  }

  /** An item a stored finding replaced is out of the rounds' count, unless it was opened since. */
  @Test
  void anItemIsReplacedOnlyByARoundAfterItsRow() {
    var item = RACE.toBuilder().risk("medium").confidence("low").build();
    var thread = RACE.toBuilder().risk("medium").line(4).build();
    var rounds = List.of(raising(thread), raising(item));

    assertEquals(
        Optional.of(FindingLedger.REPLACED), stored(rounds, 2L, 1L).unwritten(row(item, 1L)));
    assertEquals(
        List.of(item),
        unrecorded(row(item, 1L), List.of(raising(thread)), 2L),
        "nothing shows that the later round knew of it");
    assertEquals(List.of(item), unrecorded(row(item, 3L), rounds, 2L, 1L));
    assertEquals(List.of(item), unrecorded(row(item, null), rounds, 2L, 1L));
  }

  /** {@code finding}'s row as a maintainer's reply leaves it, raised by the round {@code setBy}. */
  private static FindingLedger.Row closedByReply(ReviewResponse.Finding finding, Long setBy) {
    return row(finding, setBy).unfinished(FindingLedger.RESOLVED);
  }

  /** Until a review reads the reply, the row is the only thing that knows the finding (#1437). */
  @Test
  void aRowAReplyClosedIsHandedOnWhileNoStoredRoundKnowsItsFinding() {
    assertEquals(List.of(RACE), unrecorded(closedByReply(RACE, 1L), List.of()));
    assertEquals(List.of(RACE), unrecorded(closedByReply(RACE, 1L), List.of(raising()), 2L));
    var closedBefore = List.of(reporting(1, "resolved", "n"), raising(RACE));
    assertEquals(List.of(RACE), unrecorded(closedByReply(RACE, 5L), closedBefore, 2L, 1L));
    assertEquals(
        List.of(RACE), unrecorded(closedByReply(RACE, null), closedBefore, 2L, 1L), "no order");
    assertEquals(
        List.of(RACE), unrecorded(closedByReply(RACE, 1L), closedBefore, null, 1L), "no order");
  }

  /** The round that closed it was not stored, so no stored round knows the finding or the close. */
  @Test
  void aRowClosedByARoundThatWasNotStoredIsHandedOn() {
    var closed = row(RACE, 1L).withStatus(FindingLedger.RESOLVED, "h3", 3L);

    assertEquals(List.of(RACE), unrecorded(closed, List.of(raising()), 2L));
    assertEquals(List.of(), unrecorded(closed, List.of(raising(RACE)), 1L), "counted");
    assertEquals(List.of(), unrecorded(closed, List.of(raising()), 4L), "a later round weighed it");
    var unordered = row(RACE, 1L).withStatus(FindingLedger.RESOLVED, "h3", null);
    assertEquals(List.of(), unrecorded(unordered, List.of(raising()), 2L), "from before V9");
  }

  /** The rounds count the finding, or one closed it at or after the round that set the row. */
  @Test
  void aRowAReplyOrARoundClosedIsTheStoredRoundsWhenTheyKnowIt() {
    var closedIn = List.of(reporting(1, "resolved", "n"), raising(RACE));

    assertEquals(List.of(), unrecorded(closedByReply(RACE, 1L), List.of(raising(RACE)), 1L));
    assertEquals(List.of(), unrecorded(closedByReply(RACE, 1L), closedIn, 2L, 1L));
    assertEquals(
        List.of(), unrecorded(closedByReply(RACE, 2L), closedIn, 2L, 1L), "its thread is left");
  }

  /** A decline is stored as no close, so while no round knows the finding its row is read again. */
  @Test
  void aRowAMaintainerDeclinedIsHandedOnWhileNoStoredRoundKnowsItsFinding() {
    var closedIn = List.of(reporting(1, "justified", "n"), raising(RACE));
    var declinedIn5 = row(RACE, 1L).withStatus(FindingLedger.JUSTIFIED, "h5", 5L);

    assertEquals(List.of(RACE), unrecorded(declinedIn5, List.of(raising()), 5L));
    assertEquals(
        List.of(RACE), unrecorded(declinedIn5, closedIn, 2L, 1L), "raised again since the close");
    assertEquals(List.of(), unrecorded(declinedIn5, List.of(raising(RACE)), 1L), "counted");
    assertEquals(
        List.of(),
        unrecorded(row(RACE, 1L).withStatus(FindingLedger.JUSTIFIED, "h2", 2L), closedIn, 2L, 1L));
    assertEquals(
        List.of(),
        unrecorded(row(RACE, 1L).withStatus(FindingLedger.JUSTIFIED, "h2", null), closedIn, 2L, 1L),
        "the row and the round agree");
  }

  /** Only a reply closes a row outside a round, only as resolved, and only on a thread. */
  @Test
  void aRowNoReplyClosedIsNotHandedOn() {
    assertEquals(
        List.of(), unrecorded(row(RACE, 1L).unfinished(FindingLedger.SUPERSEDED), List.of()));
    var declined = row(finding(null, "Nowhere"), 1L).unfinished(FindingLedger.JUSTIFIED);
    assertEquals(
        List.of(),
        UnrecordedFindings.of(List.of(declined), stored(List.of()), HEAD, STARTS::get).unplaced());
    var noFile =
        UnrecordedFindings.of(
            List.of(closedByReply(finding(null, "Nowhere"), 1L)),
            stored(List.of()),
            HEAD,
            STARTS::get);
    assertEquals(List.of(), noFile.unplaced());
  }

  /** A closed row is not counted again; one with no file is said to be missing. */
  @Test
  void aClosedRowIsLeftOutAndOneWithNoFileIsReportedAsUnplaced() {
    var closed = row(RACE, 1L).withStatus(FindingLedger.SUPERSEDED, "h2", 2L);
    var noFile = row(finding(null, "Nowhere"), 1L);

    assertEquals(List.of(), unrecorded(closed, List.of()));
    var unrecorded = UnrecordedFindings.of(List.of(noFile), stored(List.of()), HEAD, STARTS::get);
    assertEquals(List.of(), unrecorded.rounds());
    assertEquals(List.of(noFile.key()), unrecorded.unplaced());
    assertEquals(List.of(noFile.key()), unrecorded.news());
  }

  private static ReviewResponse held() {
    return ReviewResponse.builder().heldForUnreadableRound(true).build();
  }

  /** What holds the approval for a finding with no file, over {@code rounds} at {@code heads}. */
  private static List<String> unplaced(
      Long setBy, List<ReviewResponse> newestFirst, List<String> heads, Long... ids) {
    var prior = new PriorRounds(newestFirst, heads, List.of(), List.of(), Arrays.asList(ids));
    return UnrecordedFindings.of(
            List.of(row(finding(null, "Nowhere"), setBy)),
            new StoredRounds(prior, List.of(), BOT),
            HEAD,
            STARTS::get)
        .unplaced();
  }

  /** The hold ends with a push after a review gave it, and with nothing else. */
  @Test
  void aFindingWithNoFileIsHeldForUntilAPushAfterAReviewHeldForIt() {
    var key = List.of(row(finding(null, "Nowhere"), 1L).key());

    assertEquals(List.of(), unplaced(1L, List.of(held()), List.of("then"), 2L));
    assertEquals(List.of(), unplaced(1L, List.of(held(), held()), List.of(HEAD, "then"), 3L, 2L));
    assertEquals(List.of(), unplaced(null, List.of(held()), List.of("then"), 2L), "no order");
    assertEquals(key, unplaced(1L, List.of(held()), List.of(HEAD), 2L), "the same head");
    assertEquals(key, unplaced(1L, List.of(raising()), List.of("then"), 2L), "no hold");
    assertEquals(key, unplaced(3L, List.of(held()), List.of("then"), 2L), "held before it");
    assertEquals(key, unplaced(1L, List.of(held()), List.of(), 2L), "the head is not known");
  }

  /** Which findings with no file are news to an operator, over {@code newestFirst}. */
  private static List<String> news(Long setBy, List<ReviewResponse> newestFirst, Long... ids) {
    return UnrecordedFindings.of(
            List.of(row(finding(null, "Nowhere"), setBy)),
            stored(newestFirst, ids),
            HEAD,
            STARTS::get)
        .news();
  }

  /**
   * An operator is warned of a finding until a stored round has read it. A row from before V9 names
   * no round, so there a review that held for it is what shows that one has.
   */
  @Test
  void aFindingWithNoFileIsNewsUntilAStoredRoundHasReadIt() {
    var key = List.of(row(finding(null, "Nowhere"), 1L).key());

    assertEquals(key, news(null, List.of(raising()), 2L));
    assertEquals(List.of(), news(null, List.of(raising(), held()), 3L, 2L));
    assertEquals(key, news(3L, List.of(held()), 2L), "held before it");
    assertEquals(List.of(), news(1L, List.of(raising()), 2L));
  }

  /** A list that counts how often an entry is read, however it is walked. */
  private static final class CountedReads extends AbstractList<PullRequestComment> {
    private final List<PullRequestComment> comments;
    private int reads;

    CountedReads(List<PullRequestComment> comments) {
      this.comments = comments;
    }

    @Override
    public PullRequestComment get(int index) {
      reads++;
      return comments.get(index);
    }

    @Override
    public int size() {
      return comments.size();
    }
  }

  /** The comments are read once, not once for each open double-check item (#1437). */
  @Test
  void theCommentsAreReadOnceHoweverManyItemsAreOpen() {
    var items =
        IntStream.range(0, 50)
            .mapToObj(
                i ->
                    finding("src/A.java", "Item " + i).toBuilder()
                        .risk("medium")
                        .confidence("low")
                        .build())
            .toList();
    var threads = new ArrayList<PullRequestComment>();
    for (var i = 0; i < 40; i++) {
      threads.add(
          PullRequestComment.builder(i)
              .path("src/A.java")
              .body(SuggestionFormatter.findingMarker(1, "src/A.java", i, "Thread " + i))
              .user(new User("thrillhousebot[bot]"))
              .build());
    }
    var comments = new CountedReads(threads);
    var stored =
        new StoredRounds(
            rounds(
                List.of(raising(LEAK), raising(items.toArray(ReviewResponse.Finding[]::new))),
                2L,
                1L),
            comments,
            BOT);

    for (var item : items) {
      assertTrue(stored.count(row(item, 1L)));
      assertTrue(stored.unwritten(row(item, 1L)).isEmpty());
    }

    assertEquals(threads.size(), comments.reads);
  }

  /** A bot thread for {@link #RACE}, posted at {@code createdAt}. */
  private static PullRequestComment thread(long id, String createdAt) {
    return PullRequestComment.builder(id)
        .path("src/A.java")
        .body(SuggestionFormatter.findingMarker(1, "src/A.java", 3, "Race"))
        .user(new User("thrillhousebot[bot]"))
        .createdAt(createdAt)
        .build();
  }

  private static final Instant CLOSED_IN = Instant.parse("2026-01-02T00:00:00Z");

  /** The rounds that raised and closed {@link #RACE}, the closing one started at {@code start}. */
  private static StoredRounds closedIn(Instant start) {
    return new StoredRounds(
        new PriorRounds(
            List.of(reporting(1, "resolved", "n"), raising(RACE)),
            List.of(),
            Arrays.asList(start, Instant.EPOCH),
            List.of(),
            List.of(2L, 1L)),
        List.of(),
        BOT);
  }

  @Test
  void onlyAThreadPostedBeforeTheClosingRoundStartedWasOpenAtTheClose() {
    var row = row(RACE, 1L);

    assertTrue(closedIn(CLOSED_IN).openedBeforeClose(row, thread(1, "2026-01-01T23:59:59Z")));
    assertFalse(closedIn(CLOSED_IN).openedBeforeClose(row, thread(1, "2026-01-02T00:00:00Z")));
    assertFalse(closedIn(CLOSED_IN).openedBeforeClose(row, thread(1, "2026-01-03T00:00:00Z")));
  }

  @Test
  void aThreadWhoseOrderIsNotKnownIsNotSaidToBeTheClosedOne() {
    var before = thread(1, "2026-01-01T00:00:00Z");

    assertFalse(closedIn(CLOSED_IN).openedBeforeClose(row(RACE, 1L), thread(1, null)));
    assertFalse(closedIn(CLOSED_IN).openedBeforeClose(row(RACE, 1L), thread(1, "yesterday")));
    assertFalse(closedIn(null).openedBeforeClose(row(RACE, 1L), before));
    assertFalse(
        closedIn(CLOSED_IN).openedBeforeClose(row(LEAK, 1L), before), "no stored round closed it");
  }

  /** The thread the row recorded is tried when it was not read, and by its own time when it was. */
  @Test
  void aCloseHandsOnTheThreadsThatWereOpenAndTheRecordedOneItCouldNotRead() {
    var row = row(RACE, 1L).withThread(new FindingLedger.Thread(1L, "head"));
    var round = new FindingLedger.Round(3L, "h3", List.of(), Map.of(), Map.of(), null, Map.of());

    for (var read :
        Map.of(
                List.<PullRequestComment>of(), Set.of(1L),
                List.of(thread(1, "2026-01-01T00:00:00Z")), Set.of(1L),
                List.of(thread(1, "2026-01-05T00:00:00Z")), Set.<Long>of(),
                List.of(thread(7, "2026-01-01T00:00:00Z"), thread(9, "2026-01-05T00:00:00Z")),
                    Set.of(1L, 7L))
            .entrySet()) {
      var update =
          LeftOutRows.complete(
              new FindingLedger.Update(Map.of(), false),
              round,
              Map.of(row.key(), row),
              closedIn(CLOSED_IN),
              FindingLedger.markedRoots(read.getKey(), BOT),
              false);

      assertEquals(
          List.of(new AddressedThreads.Left(row.key(), read.getValue())), update.threads());
    }
  }

  /** A round handed on this way is no stored round. */
  @Test
  void aRoundOfUnrecordedFindingsSaysNothing() {
    var handedOn = ReviewResponse.builder().unrecordedFindings(List.of(LEAK)).build();
    var rounds = stored(List.of(handedOn, raising(RACE)), 2L, 1L);

    assertFalse(rounds.count(row(LEAK, 2L)));
    assertTrue(rounds.count(row(RACE, 1L)));
    assertFalse(rounds.reached(2L));
    assertTrue(rounds.reached(1L));
    assertFalse(rounds.reached(null));
  }
}
