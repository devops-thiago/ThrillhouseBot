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

import static org.junit.jupiter.api.Assertions.*;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient.PullRequestComment;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.RaisedAnchor;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.Side;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class FindingLedgerTest {

  private static final String FILE = "src/A.java";
  private static final String HEAD_1 = "1111111";
  private static final String HEAD_2 = "2222222";
  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  /** Line 11 adds {@code fresh();}; lines 11-12 of the base removed two {@code verify} calls. */
  private static final String PATCH =
      """
      @@ -10,6 +10,4 @@
       keep();
      -verify(client).call();
      -verify(client).close();
       next();
      -stale();
      +fresh();
       end();
      """;

  private static final DiffLineResolver RESOLVER = new DiffLineResolver(Map.of(FILE, PATCH));

  private static Finding finding(int line, String title, String quote) {
    return new Finding(RiskLevel.MEDIUM, FILE, line, title, "d", quote, null);
  }

  private static ReviewResponse.Finding stored(int line, String title) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .file(FILE)
        .line(line)
        .title(title)
        .description("d")
        .suggestionOld("x();")
        .build();
  }

  private static String keyOf(int line, String title) {
    return SuggestionFormatter.findingKey(FILE, line, title);
  }

  private static FindingLedger.Round round(
      String head, List<Finding> raised, Map<String, FindingLedger.Reported> statuses) {
    return new FindingLedger.Round(
        HEAD_1.equals(head) ? 1L : 2L,
        head,
        raised,
        statuses,
        Map.of(FILE, "blob-a"),
        RESOLVER,
        Map.of());
  }

  private static FindingLedger.Row openRow(int line, String title) {
    return new FindingLedger.Row(
        keyOf(line, title),
        FindingLedger.Subject.of(stored(line, title)),
        new RaisedAnchor(Side.RIGHT, true),
        "blob-a",
        new FindingLedger.Status(FindingLedger.OPEN, HEAD_1, HEAD_1, 1L),
        FindingLedger.Thread.NONE);
  }

  @Test
  void aRoundsOwnFindingsGetAnOpenRowWithTheirAnchorAndBlob() {
    var onHead = finding(13, "Fresh is wrong", "fresh();");
    var removed =
        finding(12, "Close was dropped", "verify(client).call();\nverify(client).close();");
    var nowhere = finding(13, "Quotes nothing", "absent();");

    var update =
        FindingLedger.afterRound(
            Map.of(), round(HEAD_1, List.of(onHead, removed, nowhere), Map.of()));

    assertFalse(update.statusMoved(), "new findings alone move no status");
    var head = update.rows().get(keyOf(13, "Fresh is wrong"));
    assertEquals(new RaisedAnchor(Side.RIGHT, true), head.anchor());
    assertEquals("blob-a", head.blobSha());
    assertEquals(new FindingLedger.Status(FindingLedger.OPEN, HEAD_1, HEAD_1, 1L), head.status());
    assertEquals(FindingLedger.Thread.NONE, head.thread());
    assertEquals("medium", head.subject().risk());
    assertEquals("high", head.subject().confidence());
    assertEquals(
        new RaisedAnchor(Side.LEFT, true),
        update.rows().get(keyOf(12, "Close was dropped")).anchor());
    assertEquals(
        new RaisedAnchor(Side.RIGHT, false),
        update.rows().get(keyOf(13, "Quotes nothing")).anchor());
  }

  @Test
  void aQuoteNobodyCouldLookForIsStoredWithNoAnchor() {
    var file = "src/Unread.java";
    var unread =
        new DiffLineResolver(
            Map.of(),
            List.of(file),
            List.of(file),
            DiffLineResolver.HeadFiles.NONE,
            DiffLineResolver.RoundChanges.NONE);
    var quoted = new FindingLedger.Subject(file, 3, "high", "high", "Races", "count++;");
    var unquoted = new FindingLedger.Subject(file, 3, "high", "high", "Races", null);

    assertEquals(Optional.empty(), FindingLedger.raisedAnchor(quoted, unread));
    assertEquals(
        Optional.of(new RaisedAnchor(Side.RIGHT, true)),
        FindingLedger.raisedAnchor(unquoted, unread));
  }

  @Test
  void aFindingRaisedAgainWhereNobodyCouldLookKeepsHowTheSameQuoteWasAnchored() {
    var left = new RaisedAnchor(Side.LEFT, true);
    var now = new RaisedAnchor(Side.RIGHT, false);
    var before = rowQuoting("close();", left);

    assertEquals(left, before.raisedAgain(rowQuoting("close();", null)).anchor());
    assertNull(before.raisedAgain(rowQuoting("other();", null)).anchor(), "another quote");
    assertEquals(now, before.raisedAgain(rowQuoting("close();", now)).anchor());
  }

  private static FindingLedger.Row rowQuoting(String quote, RaisedAnchor anchor) {
    return new FindingLedger.Row(
        "k",
        new FindingLedger.Subject("src/A.java", 3, "high", "high", "Races", quote),
        anchor,
        "blob",
        new FindingLedger.Status(FindingLedger.OPEN, HEAD_1, HEAD_1, 1L),
        FindingLedger.Thread.NONE);
  }

  @Test
  void aFindingWithNoFileOrQuoteIsStoredWithoutAnAnchorMatchOrBlob() {
    var noFile = new Finding(null, null, 0, "Somewhere", "d", null, null);

    var row =
        FindingLedger.afterRound(Map.of(), round(HEAD_1, List.of(noFile), Map.of()))
            .rows()
            .values()
            .iterator()
            .next();

    assertEquals(new RaisedAnchor(Side.RIGHT, false), row.anchor());
    assertNull(row.blobSha());
    assertNull(row.subject().risk());
  }

  /** A closed row with one half of its close still to do (#1437). */
  private static FindingLedger.Row unfinishedRow(int line, String title, String status) {
    return openRow(line, title).unfinished(status);
  }

  /** The round is the first to record what a reply closed, so the pull request hears of it. */
  @Test
  void theRoundThatConfirmsAReplysCloseFinishesItAndCountsAsMoved() {
    var replied = unfinishedRow(3, "Replied", FindingLedger.RESOLVED);
    var declined = unfinishedRow(4, "Declined", FindingLedger.JUSTIFIED);

    var confirms =
        FindingLedger.afterRound(
            Map.of(replied.key(), replied),
            round(
                HEAD_2,
                List.of(),
                Map.of(
                    replied.key(),
                    new FindingLedger.Reported(replied.subject(), FindingLedger.RESOLVED))));
    assertTrue(confirms.statusMoved());
    assertEquals(
        new FindingLedger.Status(FindingLedger.RESOLVED, HEAD_1, HEAD_2, 2L),
        confirms.rows().get(replied.key()).status());

    var standing =
        FindingLedger.afterRound(
            Map.of(declined.key(), declined),
            round(
                HEAD_2,
                List.of(),
                Map.of(
                    declined.key(),
                    new FindingLedger.Reported(declined.subject(), FindingLedger.JUSTIFIED))));
    assertFalse(standing.statusMoved(), "a decline every round reports is no news");
    assertFalse(standing.rows().get(declined.key()).status().unfinished());
  }

  /** The next round could not confirm the reply's author, so the finding is open again. */
  @Test
  void aReplysCloseTheRoundDoesNotConfirmIsOpenAgain() {
    var replied = unfinishedRow(3, "Replied", FindingLedger.RESOLVED);

    var update =
        FindingLedger.afterRound(
            Map.of(replied.key(), replied),
            round(
                HEAD_2,
                List.of(),
                Map.of(
                    replied.key(),
                    new FindingLedger.Reported(replied.subject(), FindingLedger.OPEN))));

    assertTrue(update.statusMoved());
    assertEquals(FindingLedger.OPEN, update.rows().get(replied.key()).status().value());
  }

  @Test
  void aCloseWhoseThreadCouldNotBeResolvedIsLeftUnfinishedAndAnOpenRowIsNot() {
    var closed = openRow(3, "Closed").withStatus(FindingLedger.SUPERSEDED, HEAD_2, 2L);
    var reopened = openRow(4, "Raised again");
    var update =
        new FindingLedger.Update(Map.of(closed.key(), closed, reopened.key(), reopened), true);

    var after = update.afterThreads(Set.of(closed.key(), reopened.key(), "deadbeef"));

    assertTrue(after.rows().get(closed.key()).status().unfinished());
    assertEquals(FindingLedger.SUPERSEDED, after.rows().get(closed.key()).status().value());
    assertEquals(reopened, after.rows().get(reopened.key()));
    assertEquals(2, after.rows().size());
    assertTrue(after.statusMoved());
  }

  @Test
  void anOpenRowIsNeverAnUnfinishedClose() {
    assertFalse(new FindingLedger.Status(FindingLedger.OPEN, HEAD_1, null, null).unfinished());
    assertFalse(new FindingLedger.Status(FindingLedger.RESOLVED, HEAD_1, HEAD_2, 2L).unfinished());
    assertTrue(new FindingLedger.Status(FindingLedger.RESOLVED, HEAD_1, null, null).unfinished());
  }

  /** A finding whose code left the diff or that another replaced is over; any other may be read. */
  @Test
  void onlyASupersededOrReplacedRowIsNeverReadForItsFinding() {
    var subject = new FindingLedger.Subject("src/A.java", 3, "high", "high", "t", "x();");
    var read = new HashMap<String, Boolean>();
    for (var status :
        List.of(
            FindingLedger.OPEN,
            FindingLedger.RESOLVED,
            FindingLedger.JUSTIFIED,
            FindingLedger.SUPERSEDED,
            FindingLedger.REPLACED)) {
      var row =
          new FindingLedger.Row(
              subject.key(),
              subject,
              null,
              null,
              new FindingLedger.Status(status, "h", "h", 1L),
              FindingLedger.Thread.NONE);
      read.put(status, row.mayBeUnread());
    }

    assertEquals(
        Map.of(
            FindingLedger.OPEN, true,
            FindingLedger.RESOLVED, true,
            FindingLedger.JUSTIFIED, true,
            FindingLedger.SUPERSEDED, false,
            FindingLedger.REPLACED, false),
        read);
  }

  /** A title cut to its column no longer gives the key its row is held by. */
  @Test
  void aStatusOnAFindingReadBackFromACutRowIsThatRows() {
    var whole = openRow(3, "A title longer than its column");
    var cut =
        new FindingLedger.Row(
            whole.key(),
            FindingLedger.Subject.of(stored(3, "A title")),
            null,
            null,
            whole.status(),
            FindingLedger.Thread.NONE);
    var reported = new FindingLedger.Reported(cut.subject(), FindingLedger.RESOLVED);

    assertEquals(
        Map.of(whole.key(), reported, "other", reported),
        FindingLedger.underStoredKeys(
            Map.of(cut.key(), cut), Map.of(cut.subject().key(), reported, "other", reported)));
  }

  @Test
  void aStatusIsWrittenOnlyWhenItDiffersFromTheStoredOne() {
    var held = openRow(3, "Held");
    var fixed = openRow(4, "Fixed");
    var stored = Map.of(held.key(), held, fixed.key(), fixed);
    var statuses =
        Map.of(
            held.key(), new FindingLedger.Reported(held.subject(), FindingLedger.OPEN),
            fixed.key(), new FindingLedger.Reported(fixed.subject(), FindingLedger.RESOLVED));

    var update = FindingLedger.afterRound(stored, round(HEAD_2, List.of(), statuses));

    assertTrue(update.statusMoved());
    assertEquals(List.of(fixed.key()), List.copyOf(update.rows().keySet()));
    assertEquals(
        new FindingLedger.Status(FindingLedger.RESOLVED, HEAD_1, HEAD_2, 2L),
        update.rows().get(fixed.key()).status());

    var again =
        FindingLedger.afterRound(
            Map.of(held.key(), held, fixed.key(), update.rows().get(fixed.key())),
            round(HEAD_2, List.of(), statuses));
    assertFalse(again.statusMoved(), "the same statuses again move nothing");
    assertTrue(again.rows().isEmpty());
  }

  @Test
  void aPreviousFindingWithNoRowIsBackfilledAndCountsAsMoved() {
    var subject = FindingLedger.Subject.of(stored(5, "From before the table"));
    var key = subject.key();

    var update =
        FindingLedger.afterRound(
            Map.of(),
            round(
                HEAD_2,
                List.of(),
                Map.of(key, new FindingLedger.Reported(subject, FindingLedger.OPEN))));

    assertTrue(update.statusMoved());
    var row = update.rows().get(key);
    assertNull(row.anchor(), "how it was anchored is not known");
    assertNull(row.blobSha());
    assertEquals(new FindingLedger.Status(FindingLedger.OPEN, null, HEAD_2, 2L), row.status());
  }

  @Test
  void aReRaisedClosedFindingIsOpenAgainAndAnOpenOneIsLeftAsItIs() {
    var raised = finding(13, "Fresh is wrong", "fresh();");
    var subject = FindingLedger.Subject.of(raised);
    var closed =
        new FindingLedger.Row(
            subject.key(),
            subject,
            new RaisedAnchor(Side.RIGHT, true),
            "blob-a",
            new FindingLedger.Status(FindingLedger.RESOLVED, HEAD_1, HEAD_1, 1L),
            FindingLedger.Thread.NONE);

    var reopened =
        FindingLedger.afterRound(
            Map.of(closed.key(), closed), round(HEAD_2, List.of(raised), Map.of()));
    assertEquals(
        new FindingLedger.Status(FindingLedger.OPEN, HEAD_2, HEAD_2, 2L),
        reopened.rows().get(closed.key()).status());
    assertFalse(reopened.statusMoved(), "a finding raised is news of its own");
  }

  /** #1437: the row says which round holds the finding open, so no older close reaches it. */
  @Test
  void aReRaisedOpenFindingIsRecordedOnItsRowAndKeepsItsThread() {
    var raised = finding(13, "Fresh is wrong", "fresh();");
    var open =
        FindingLedger.afterRound(Map.of(), round(HEAD_1, List.of(raised), Map.of()))
            .rows()
            .values()
            .iterator()
            .next()
            .withThread(new FindingLedger.Thread(7L, HEAD_1));

    var again =
        FindingLedger.afterRound(Map.of(open.key(), open), round(HEAD_2, List.of(raised), Map.of()))
            .rows()
            .get(open.key());

    assertEquals(new FindingLedger.Status(FindingLedger.OPEN, HEAD_2, HEAD_2, 2L), again.status());
    assertEquals(new FindingLedger.Thread(7L, HEAD_1), again.thread());
  }

  /** The rounds list a blocker at its grade when a later copy is lower; so does the row. */
  @Test
  void aReRaiseRatedLowerKeepsAnOpenRowsRatingAndNotAClosedOnes() {
    var high = openRow(3, "Held");
    var medium = finding(3, "Held", "x();");

    var open =
        FindingLedger.afterRound(
            Map.of(high.key(), high), round(HEAD_2, List.of(medium), Map.of()));
    assertEquals("high", open.rows().get(high.key()).subject().risk());

    var closed = high.withStatus(FindingLedger.RESOLVED, HEAD_1, 1L);
    var reopened =
        FindingLedger.afterRound(
            Map.of(high.key(), closed), round(HEAD_2, List.of(medium), Map.of()));
    assertEquals("medium", reopened.rows().get(high.key()).subject().risk());
  }

  /** A row written before the round was kept learns it from the first round that holds it open. */
  @Test
  void anOpenRowWithNoRoundGetsTheOneThatReportsItAndMovesNothing() {
    var row = openRow(3, "Held");
    var legacy = row.withStatus(FindingLedger.OPEN, HEAD_1, null);
    var statuses = Map.of(row.key(), new FindingLedger.Reported(row.subject(), FindingLedger.OPEN));

    var update =
        FindingLedger.afterRound(Map.of(row.key(), legacy), round(HEAD_2, List.of(), statuses));

    assertFalse(update.statusMoved());
    assertEquals(
        new FindingLedger.Status(FindingLedger.OPEN, HEAD_1, HEAD_1, 2L),
        update.rows().get(row.key()).status());
    assertTrue(
        FindingLedger.afterRound(
                Map.of(row.key(), legacy),
                new FindingLedger.Round(
                    null, HEAD_2, List.of(), statuses, Map.of(), RESOLVER, Map.of()))
            .rows()
            .isEmpty());
  }

  @Test
  void statusesNameTheEffectiveRoundsFindingsByIdAndAnEarlierRoundsByItsCopies() {
    var first = stored(1, "First");
    var second = stored(2, "Second");
    var olderCopy = stored(9, "Older copy");
    var newerCopy = stored(8, "Newer copy");
    var statuses =
        List.of(
            new ReviewResult.PreviousFindingStatus(1, "unresolved", "n"),
            new ReviewResult.PreviousFindingStatus(2, "resolved", "n"),
            new ReviewResult.PreviousFindingStatus(3, "resolved", "n"),
            new ReviewResult.PreviousFindingStatus(0, "resolved", "n"),
            new ReviewResult.PreviousFindingStatus(1, "mystery", "n"),
            new ReviewResult.PreviousFindingStatus(
                FollowUpAnalyzer.EARLIER_ROUND_ID,
                "superseded",
                "n",
                new ReviewResult.EarlierRound(olderCopy, null)),
            new ReviewResult.PreviousFindingStatus(
                FollowUpAnalyzer.EARLIER_ROUND_ID,
                "superseded",
                "n",
                new ReviewResult.EarlierRound(newerCopy, null)));

    var byKey = FindingLedger.statuses(statuses, List.of(first, second));

    assertEquals(FindingLedger.OPEN, byKey.get(keyOf(1, "First")).status());
    assertEquals(FindingLedger.RESOLVED, byKey.get(keyOf(2, "Second")).status());
    assertEquals(FindingLedger.SUPERSEDED, byKey.get(keyOf(9, "Older copy")).status());
    assertEquals(FindingLedger.SUPERSEDED, byKey.get(keyOf(8, "Newer copy")).status());
    assertEquals(4, byKey.size(), "an id outside the round and an unknown status name nothing");
  }

  @Test
  void aStatusThatClosesAFindingWinsOverOneThatHoldsItOpen() {
    var finding = stored(1, "Twice");
    var holds = new ReviewResult.PreviousFindingStatus(1, "unresolved", "n");
    var closes = new ReviewResult.PreviousFindingStatus(1, "justified", "n");

    assertEquals(
        FindingLedger.JUSTIFIED,
        FindingLedger.statuses(List.of(holds, closes), List.of(finding))
            .get(keyOf(1, "Twice"))
            .status());
    assertEquals(
        FindingLedger.JUSTIFIED,
        FindingLedger.statuses(List.of(closes, holds), List.of(finding))
            .get(keyOf(1, "Twice"))
            .status());
  }

  @Test
  void aDoubleCheckItemThisRoundsThreadReplacedIsClosedAsReplaced() {
    // #1312, ThrillhouseBot-test#293: the thread for an earlier double-check item came back under
    // another key, and the item's row stayed open beside the thread's, 21 rows to 20 counted.
    var item = openRow(10, "Offline-sensor stub returns a sentinel");
    var thread = finding(11, "Test stub returns a sentinel value, leaving offline untested", null);
    var statuses =
        FindingLedger.statuses(
            List.of(
                new ReviewResult.PreviousFindingStatus(
                    1, "unresolved", FollowUpAnalyzer.REPLACED_NOTE)),
            List.of(stored(10, "Offline-sensor stub returns a sentinel")));

    var update =
        FindingLedger.afterRound(
            Map.of(item.key(), item), round(HEAD_2, List.of(thread), statuses));

    assertTrue(update.statusMoved());
    assertEquals(
        new FindingLedger.Status(FindingLedger.REPLACED, HEAD_1, HEAD_2, 2L),
        update.rows().get(item.key()).status());
    var threadKey = FindingLedger.Subject.of(thread).key();
    assertEquals(FindingLedger.OPEN, update.rows().get(threadKey).status().value());
  }

  @Test
  void onlyAHoldUnderTheReplacedNoteMarksARowReplaced() {
    var note = FollowUpAnalyzer.REPLACED_NOTE;
    assertEquals(Optional.of(FindingLedger.REPLACED), FindingLedger.rowStatus("unresolved", note));
    assertEquals(Optional.of(FindingLedger.RESOLVED), FindingLedger.rowStatus("resolved", note));
    assertEquals(Optional.of(FindingLedger.OPEN), FindingLedger.rowStatus("unresolved", "n"));
    assertEquals(Optional.empty(), FindingLedger.rowStatus("mystery", note));
  }

  @Test
  void rowStatusesAreTheFourTheLedgerKnows() {
    assertEquals(Optional.of(FindingLedger.OPEN), FindingLedger.rowStatus("Unresolved"));
    assertEquals(Optional.of(FindingLedger.SUPERSEDED), FindingLedger.rowStatus("SUPERSEDED"));
    assertEquals(Optional.empty(), FindingLedger.rowStatus("open"));
    assertEquals(Optional.empty(), FindingLedger.rowStatus(null));
  }

  private static PullRequestComment comment(
      long id, Long replyTo, String login, String body, String commit) {
    return PullRequestComment.builder(id)
        .inReplyToId(replyTo)
        .path(FILE)
        .body(body)
        .user(login == null ? null : new GitHubReviewClient.ReviewResponse.User(login))
        .originalCommitId(commit)
        .build();
  }

  @Test
  void theBotsOwnThreadsAreFoundByTheirMarkerKeyAtTheCommitTheyWerePostedOn() {
    var marker = SuggestionFormatter.findingMarker(1, FILE, 3, "Held");
    var comments =
        List.of(
            comment(30, null, "thrillhousebot[bot]", "later " + marker, "c3"),
            comment(20, null, "thrillhousebot[bot]", "first " + marker, null),
            comment(40, null, "thrillhousebot[bot]", "last " + marker, "c8"),
            comment(21, 20L, "thrillhousebot[bot]", "reply " + marker, "c4"),
            comment(
                22,
                null,
                "someone",
                "forged " + SuggestionFormatter.findingMarker(1, FILE, 4, "x"),
                "c5"),
            comment(23, null, null, "no user", "c6"),
            comment(
                24,
                null,
                "thrillhousebot[bot]",
                "old marker " + SuggestionFormatter.findingMarker(2),
                "c7"));

    var threads = FindingLedger.threads(comments, BOT, HEAD_2);

    assertEquals(Map.of(keyOf(3, "Held"), new FindingLedger.Thread(20L, HEAD_2)), threads);
    assertEquals(
        Map.of(keyOf(3, "Held"), new FindingLedger.Thread(30L, "c3")),
        FindingLedger.threads(List.of(comments.get(0)), BOT, HEAD_2));
  }

  @Test
  void aThreadIsRecordedOnARowThatHasNoneAndNeverReplacesOne() {
    var noThread = openRow(3, "Held");
    var threaded = openRow(4, "Threaded").withThread(new FindingLedger.Thread(7L, HEAD_1));
    var threads =
        Map.of(
            noThread.key(),
            new FindingLedger.Thread(40L, HEAD_2),
            threaded.key(),
            new FindingLedger.Thread(41L, HEAD_2),
            "deadbeef",
            new FindingLedger.Thread(42L, HEAD_2));

    var update =
        FindingLedger.afterRound(
            Map.of(noThread.key(), noThread, threaded.key(), threaded),
            new FindingLedger.Round(2L, HEAD_2, List.of(), Map.of(), Map.of(), RESOLVER, threads));

    assertFalse(update.statusMoved(), "a thread is not a status");
    assertEquals(
        Map.of(noThread.key(), noThread.withThread(new FindingLedger.Thread(40L, HEAD_2))),
        update.rows());
  }
}
