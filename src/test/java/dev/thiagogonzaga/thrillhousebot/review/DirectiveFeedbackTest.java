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
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.CommentBodyLimit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DirectiveFeedbackTest {

  private static final BotIdentity BOT = BotIdentity.from(null);

  private static FindingLedger.Row openRow(String file, int line, String title) {
    return row(file, line, title, FindingLedger.OPEN);
  }

  private static FindingLedger.Row row(String file, int line, String title, String status) {
    return new FindingLedger.Row(
        file + ":" + line + ":" + title + ":" + status,
        new FindingLedger.Subject(file, line, "medium", "high", title, null),
        null,
        null,
        new FindingLedger.Status(status, null, null, null),
        null);
  }

  @Test
  void pureResolvedAndPureDeclinedKeepTheirExistingFormats() {
    var rows = List.of(openRow("src/A.java", 10, "SQL injection"));

    var resolvedAck =
        DirectiveFeedback.ack("@thrillhousebot resolved `src/A.java:10` — SQL injection", BOT, rows)
            .orElseThrow();
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — SQL injection

        Anything not matched stays open.""",
        resolvedAck);

    var declinedAck =
        DirectiveFeedback.ack(
                "@thrillhousebot declined `src/A.java:10` — SQL injection\nAllow-listed.",
                BOT,
                rows)
            .orElseThrow();
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/A.java:10` — SQL injection

        Anything not matched stays open.""",
        declinedAck);
  }

  @Test
  void mixedCommentGroupsResolvedAndDeclinedSeparately() {
    var rows =
        List.of(
            openRow("src/R1.java", 10, "Resolved one"),
            openRow("src/D1.java", 20, "Declined one"),
            openRow("src/R2.java", 30, "Resolved two"),
            openRow("src/D2.java", 40, "Declined two"));
    var body =
        """
        @thrillhousebot resolved `src/R1.java:10` — Resolved one
        @thrillhousebot declined `src/D1.java:20` — Declined one
        Checked by caller.
        @thrillhousebot resolved `src/R2.java:30` — Resolved two
        @thrillhousebot declined `src/D2.java:40` — Declined two
        Accepted risk.
        """;

    var ack = DirectiveFeedback.ack(body, BOT, rows).orElseThrow();

    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/R1.java:10` — Resolved one
        - `src/R2.java:30` — Resolved two

        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/D1.java:20` — Declined one
        - `src/D2.java:40` — Declined two

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void mixedCommentHandlesResolvedMatchedWithDeclinedLocatorOnlyAndNoMatch() {
    var rows =
        List.of(
            openRow("src/R1.java", 10, "Resolved one"), openRow("src/D1.java", 20, "Declined one"));
    var body =
        """
        @thrillhousebot resolved `src/R1.java:10` — Resolved one
        @thrillhousebot declined `src/D1.java:20` — paraphrased title
        Because.
        @thrillhousebot declined `src/Missing.java:99` — Unknown finding
        Not applicable.
        """;

    var ack = DirectiveFeedback.ack(body, BOT, rows).orElseThrow();

    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/R1.java:10` — Resolved one

        Named by `path:line` but not by title, so not matched. With the title on record, and the reason below a `declined` line:

        ```
        @thrillhousebot declined `src/D1.java:20` — Declined one
        <why this is not a problem>
        ```

        No finding is on record at:

        - `src/Missing.java:99`

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void mixedCommentHandlesDeclinedMatchedWithResolvedUnmatchedAndNoMatchAtAll() {
    var rows =
        List.of(
            openRow("src/R1.java", 10, "Resolved one"), openRow("src/D1.java", 20, "Declined one"));

    var declinedMatched =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/Other.java:99` — Something else
                @thrillhousebot declined `src/D1.java:20` — Declined one
                Safe.
                """,
                BOT,
                rows)
            .orElseThrow();
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/D1.java:20` — Declined one

        No finding is on record at:

        - `src/Other.java:99`

        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/R1.java:10` — Resolved one
        ```

        Anything not matched stays open.""",
        declinedMatched);

    var noneMatchedWithLocatorOnly =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/R1.java:10` — wrong
                @thrillhousebot declined `src/D1.java:20` — wrong
                """,
                BOT,
                rows)
            .orElseThrow();
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record, and the reason below a `declined` line:

        ```
        @thrillhousebot resolved `src/R1.java:10` — Resolved one
        ```

        ```
        @thrillhousebot declined `src/D1.java:20` — Declined one
        <why this is not a problem>
        ```

        Anything not matched stays open.""",
        noneMatchedWithLocatorOnly);

    var noneMatchedAtAll =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/X.java:1` — nope
                @thrillhousebot declined `src/Y.java:2` — nope
                """,
                BOT,
                rows)
            .orElseThrow();
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        No finding is on record at:

        - `src/X.java:1`
        - `src/Y.java:2`

        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/R1.java:10` — Resolved one
        ```

        ```
        @thrillhousebot resolved `src/D1.java:20` — Declined one
        ```

        Anything not matched stays open.""",
        noneMatchedAtAll);
  }

  @Test
  void mixedCommentConflictPlacesFindingOnlyInDeclinedAndRespectsBotIdentityAndReadBack() {
    var path = "src/Cafe" + "\u0301".repeat(CombiningMarks.MAX_RUN + 10) + ".java";
    var custom = BotIdentity.of("my-review-bot[bot]");
    var rows = List.of(openRow(path, 5, "Cache leak"), openRow("src/B.java", 12, "Missing check"));
    var body =
        """
        @my-review-bot resolved %s:5 — Cache leak
        @my-review-bot declined %s:5 — Cache leak
        By design.
        @my-review-bot resolved `src/B.java:12` — Missing check
        """
            .formatted(ReadBack.of(path), ReadBack.of(path));

    var ack = DirectiveFeedback.ack(body, custom, rows).orElseThrow();

    assertTrue(
        ack.contains(
            "close these, named by `path:line` and title:\n\n- `src/B.java:12` — Missing check"),
        ack);
    assertTrue(
        ack.contains(
            "record these as declined, checking each reason against the reviewed code:\n\n- `"
                + path
                + ":5` — Cache leak"),
        ack);
    assertEquals(
        1,
        ack.split("Cache leak", -1).length - 1,
        "conflicted finding must appear only once (under declined): " + ack);
  }

  @Test
  void listAboveResolvedAndZeroWidthSpaceAtMatchExpectedGroups() {
    var singleRows =
        List.of(openRow("src/A.java", 10, "SQL injection"), openRow("src/B.java", 5, "Race"));
    var singleAck =
        DirectiveFeedback.ack(
                """
                Fixed both:
                - `src/A.java:10` — SQL injection
                - `src/B.java:5` — Race

                @thrillhousebot resolved
                """,
                BOT,
                singleRows)
            .orElseThrow();
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — SQL injection
        - `src/B.java:5` — Race

        Anything not matched stays open.""",
        singleAck);

    var mixedRows =
        List.of(
            openRow("src/R1.java", 10, "Resolved one"),
            openRow("src/R2.java", 11, "Resolved two"),
            openRow("src/D1.java", 20, "Declined one"),
            openRow("src/D2.java", 30, "Declined two"));
    var mixedAck =
        DirectiveFeedback.ack(
                """
                Fixed both:
                - `src/R1.java:10` — Resolved one
                - `src/R2.java:11` — Resolved two

                @thrillhousebot resolved

                @thrillhousebot declined `src/D1.java:20` — Declined one
                Intentional design. Not touching `src/D2.java:30` — Declined two either.
                """,
                BOT,
                mixedRows)
            .orElseThrow();
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/R1.java:10` — Resolved one
        - `src/R2.java:11` — Resolved two

        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/D1.java:20` — Declined one

        Anything not matched stays open.""",
        mixedAck);

    var zeroWidthAck =
        DirectiveFeedback.ack(
                "@\u200Bthrillhousebot resolved `src/A.java:10` — SQL injection",
                BOT,
                List.of(openRow("src/A.java", 10, "SQL injection")))
            .orElseThrow();
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — SQL injection

        Anything not matched stays open.""",
        zeroWidthAck);
  }

  @ParameterizedTest
  @CsvSource({
    "resolved,fixed or cleared",
    "justified,declined",
    "superseded,its code left the diff",
    "replaced,raised again as another finding",
    "somethingelse,not open"
  })
  void listsANamedFindingThatIsNotOpenWithItsStatusInPlainWords(String status, String words) {
    var rows = List.of(row("src/A.java", 10, "SQL injection", status));

    var resolvedAck =
        DirectiveFeedback.ack("@thrillhousebot resolved `src/A.java:10` — SQL injection", BOT, rows)
            .orElseThrow();
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by a `resolved` directive, but no longer open on record:

        - `src/A.java:10` — SQL injection (%s)"""
            .formatted(words),
        resolvedAck);

    var declinedAck =
        DirectiveFeedback.ack(
                "@thrillhousebot declined `src/A.java:10` — SQL injection\nBy design.", BOT, rows)
            .orElseThrow();
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by a `declined` directive, but no longer open on record:

        - `src/A.java:10` — SQL injection (%s)"""
            .formatted(words),
        declinedAck);
  }

  @Test
  void mixedCommentWithOnlyNonOpenFindingsGroupsByVerbAndDeclinedWinsConflict() {
    var rows =
        List.of(
            row("src/R1.java", 10, "Already fixed", FindingLedger.RESOLVED),
            row("src/D1.java", 20, "Already justified", FindingLedger.JUSTIFIED),
            row("src/C1.java", 30, "Conflicted closed", FindingLedger.SUPERSEDED),
            row("src/U1.java", 40, "Reason-only mention", FindingLedger.RESOLVED));
    var body =
        """
        @thrillhousebot resolved `src/R1.java:10` — Already fixed
        @thrillhousebot resolved `src/C1.java:30` — Conflicted closed
        @thrillhousebot declined `src/D1.java:20` — Already justified
        See also `src/U1.java:40` — Reason-only mention.
        @thrillhousebot declined `src/C1.java:30` — Conflicted closed
        Not applicable.
        """;

    var ack = DirectiveFeedback.ack(body, BOT, rows).orElseThrow();

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by a `resolved` directive, but no longer open on record:

        - `src/R1.java:10` — Already fixed (fixed or cleared)

        Named by a `declined` directive, but no longer open on record:

        - `src/C1.java:30` — Conflicted closed (its code left the diff)
        - `src/D1.java:20` — Already justified (declined)""",
        ack);
  }

  @Test
  void listsNonOpenFindingsPerVerbAlongsideMatchedOpenAndLocatorOnlyFindings() {
    var rows =
        List.of(
            openRow("src/R1.java", 10, "Open resolved"),
            openRow("src/RemoteImages.java", 22, "Fence pattern asymmetry"),
            openRow("src/Other.java", 8, "Missing guard"),
            row("src/CR.java", 15, "Closed resolved", FindingLedger.RESOLVED),
            row(
                "src/RemoteImages.java",
                42,
                "Single-line fenced code blocks",
                FindingLedger.RESOLVED),
            row(
                "src/RemoteImages.java",
                22,
                "Fenced code blocks inside blockquotes",
                FindingLedger.JUSTIFIED));
    var body =
        """
        @thrillhousebot resolved `src/R1.java:10` — Open resolved
        @thrillhousebot resolved `src/CR.java:15` — Closed resolved
        @thrillhousebot declined `src/RemoteImages.java:42` - Single-line fenced code blocks
        Reason 1.
        @thrillhousebot declined `src/RemoteImages.java:22` - Fenced code blocks inside blockquotes
        Reason 2.
        @thrillhousebot declined `src/RemoteImages.java:22` - Fence pattern asymmetry
        Reason 3.
        @thrillhousebot declined `src/Other.java:8` - paraphrased title
        Reason 4.
        """;

    var ack = DirectiveFeedback.ack(body, BOT, rows).orElseThrow();

    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/R1.java:10` — Open resolved

        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/RemoteImages.java:22` — Fence pattern asymmetry

        Named by `path:line` but not by title, so not matched. With the title on record, and the reason below a `declined` line:

        ```
        @thrillhousebot declined `src/Other.java:8` — Missing guard
        <why this is not a problem>
        ```

        Named by a `resolved` directive, but no longer open on record:

        - `src/CR.java:15` — Closed resolved (fixed or cleared)

        Named by a `declined` directive, but no longer open on record:

        - `src/RemoteImages.java:42` — Single-line fenced code blocks (fixed or cleared)
        - `src/RemoteImages.java:22` — Fenced code blocks inside blockquotes (declined)

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void listsTheOpenFindingsWhenOnlyOneThatIsNotOpenIsNamed() {
    var rows =
        List.of(
            openRow("src/Open.java", 5, "Still open"),
            row("src/Closed.java", 12, "Already fixed", FindingLedger.RESOLVED));

    var resolvedAck =
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/Closed.java:12` — Already fixed", BOT, rows)
            .orElseThrow();
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by a `resolved` directive, but no longer open on record:

        - `src/Closed.java:12` — Already fixed (fixed or cleared)

        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/Open.java:5` — Still open
        ```

        Anything not matched stays open.""",
        resolvedAck);

    var declinedAck =
        DirectiveFeedback.ack(
                "@thrillhousebot declined `src/Closed.java:12` — Already fixed\nSafe.", BOT, rows)
            .orElseThrow();
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by a `declined` directive, but no longer open on record:

        - `src/Closed.java:12` — Already fixed (fixed or cleared)

        Open on record and not named here:

        ```
        @thrillhousebot declined `src/Open.java:5` — Still open
        <why this is not a problem>
        ```

        Anything not matched stays open.""",
        declinedAck);
  }

  @Test
  void matchingNonOpenFindingOnSameLocatorKeepsSiblingOpenFindingUnderTitleOnRecord() {
    var rows =
        List.of(
            openRow("src/A.java", 22, "New fence title"),
            row("src/A.java", 22, "Old item", FindingLedger.REPLACED));

    var ack =
        DirectiveFeedback.ack("@thrillhousebot resolved `src/A.java:22` — Old item", BOT, rows)
            .orElseThrow();

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/A.java:22` — New fence title
        ```

        Named by a `resolved` directive, but no longer open on record:

        - `src/A.java:22` — Old item (raised again as another finding)

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void skipsNonOpenFindingShadowedByMatchedOpenTitleAtSameLocatorAndVerb() {
    var sameLocatorRows =
        List.of(
            openRow("src/A.java", 10, "Foo bar"),
            row("src/A.java", 10, "Foo", FindingLedger.RESOLVED));

    var resolvedAck =
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/A.java:10` — Foo bar", BOT, sameLocatorRows)
            .orElseThrow();
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — Foo bar

        Anything not matched stays open.""",
        resolvedAck);

    var declinedAck =
        DirectiveFeedback.ack(
                "@thrillhousebot declined `src/A.java:10` — Foo bar\nBy design.",
                BOT,
                sameLocatorRows)
            .orElseThrow();
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/A.java:10` — Foo bar

        Anything not matched stays open.""",
        declinedAck);

    // Different verb on the same locator is not shadowed: the closed finding was explicitly
    // declined.
    var crossVerbAck =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/A.java:10` — Foo bar
                @thrillhousebot declined `src/A.java:10` — Foo
                Accepted risk.
                """,
                BOT,
                sameLocatorRows)
            .orElseThrow();
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — Foo bar

        Named by a `declined` directive, but no longer open on record:

        - `src/A.java:10` — Foo (fixed or cleared)

        Anything not matched stays open.""",
        crossVerbAck);

    // Printed-form normalization (e.g. collapsed spaces via MarkdownSafe.inline) also shadows.
    var normalizedTitleRows =
        List.of(
            openRow("src/A.java", 10, "Foo  bar"),
            row("src/A.java", 10, "Foo bar", FindingLedger.RESOLVED));
    var normalizedAck =
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/A.java:10` — Foo bar", BOT, normalizedTitleRows)
            .orElseThrow();
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — Foo bar

        Anything not matched stays open.""",
        normalizedAck);

    // Different locator is not shadowed even when the open title contains the closed title.
    var differentLocatorRows =
        List.of(
            openRow("src/A.java", 10, "Foo bar"),
            row("src/B.java", 10, "Foo", FindingLedger.RESOLVED));
    var differentLocatorAck =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/A.java:10` — Foo bar
                @thrillhousebot resolved `src/B.java:10` — Foo
                """,
                BOT,
                differentLocatorRows)
            .orElseThrow();
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — Foo bar

        Named by a `resolved` directive, but no longer open on record:

        - `src/B.java:10` — Foo (fixed or cleared)

        Anything not matched stays open.""",
        differentLocatorAck);
  }

  // No finding is open any more: what the comment names is still answered.
  @Test
  void saysWhatIsOnRecordWhenNoFindingIsOpen() {
    var rows =
        new FindingLedger.Row[] {
          row("src/A.java", 10, "SQL injection", FindingLedger.RESOLVED),
          row("src/B.java", 20, "Null check", FindingLedger.SUPERSEDED)
        };

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        No finding is on record at:

        - `src/Other.java:99`""",
        ack("@thrillhousebot resolved `src/Other.java:99` — Something else", rows));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        On record at that `path:line`, but no longer open:

        - `src/A.java:10` — SQL injection (fixed or cleared)""",
        ack("@thrillhousebot resolved `src/A.java:10` — paraphrased title", rows));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        No finding is on record at:

        - `src/Other.java:99`""",
        ack(
            """
            @thrillhousebot declined `src/Other.java:99` — Something else
            Mentions `src/A.java:10` — SQL injection only in the reason.""",
            rows));
    assertTrue(
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/A.java:10` — SQL injection", BOT, List.of())
            .isEmpty());
  }

  // Rows stand for something even when they lack what a directive names a finding by.
  @Test
  void aRowWithNoFileTitleOrStatusIsNotTakenForAnOpenFinding() {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by a `resolved` directive, but no longer open on record:

        - `src/B.java:3` — Race (not open)
        - `src/C.java:4` — Leak (not open)

        On record without a title, so this reply cannot tell whether the comment names it:

        - `src/A.java:10`""",
        ack(
            """
            @thrillhousebot resolved `src/A.java:10` — SQL injection
            @thrillhousebot resolved `src/B.java:3` — Race
            @thrillhousebot resolved `src/C.java:4` — Leak
            """,
            row(null, 10, "SQL injection", FindingLedger.RESOLVED),
            row("src/A.java", 10, null, FindingLedger.RESOLVED),
            row("src/B.java", 3, "Race", " "),
            row("src/C.java", 4, "Leak", null)));
  }

  @Test
  void sharedPostedLocatorsAreExcludedFromNonOpenGroupToo() {
    var reply =
        """
        This comment names no open finding on record by both its `path:line` and title.

        Two findings on record read as the same `path:line`, so a comment here matches neither. Reply on the finding's own thread:

        - `src/ab.java:10`""";
    assertEquals(
        reply,
        ack(
            "@thrillhousebot resolved `src/ab.java:10` — SQL injection",
            row("src/a\u200Bb.java", 10, "SQL injection", FindingLedger.RESOLVED),
            row("src/ab.java", 10, "SQL injection", FindingLedger.JUSTIFIED)));
    assertEquals(
        reply + "\n\nAnything not matched stays open.",
        ack(
            "@thrillhousebot resolved `src/ab.java:10` — SQL injection",
            openRow("src/a\u200Bb.java", 10, "SQL injection"),
            row("src/ab.java", 10, "SQL injection", FindingLedger.RESOLVED)));
  }

  @Test
  void rollsUpNonOpenFindingsBeyondMaxListed() {
    var rows = new ArrayList<FindingLedger.Row>();
    var resolvedComment = new StringBuilder("@thrillhousebot resolved");
    var declinedComment = new StringBuilder();
    for (var i = 0; i < DirectiveFeedback.MAX_LISTED + 2; i++) {
      rows.add(row("src/A.java", 100 + i, "Finding " + i + ".", FindingLedger.RESOLVED));
      resolvedComment
          .append("\nsrc/A.java:")
          .append(100 + i)
          .append(" — Finding ")
          .append(i)
          .append('.');
      declinedComment
          .append("@thrillhousebot declined src/A.java:")
          .append(100 + i)
          .append(" — Finding ")
          .append(i)
          .append(".\nReason.\n");
    }

    var resolvedAck = DirectiveFeedback.ack(resolvedComment.toString(), BOT, rows).orElseThrow();
    assertTrue(
        resolvedAck.contains("Named by a `resolved` directive, but no longer open on record:"),
        resolvedAck);
    assertTrue(
        resolvedAck.contains("- `src/A.java:100` — Finding 0. (fixed or cleared)"), resolvedAck);
    assertTrue(
        resolvedAck.contains("- `src/A.java:119` — Finding 19. (fixed or cleared)"), resolvedAck);
    assertFalse(resolvedAck.contains("Finding 20."), resolvedAck);
    assertTrue(resolvedAck.endsWith("\n- and 2 more"), resolvedAck);

    var declinedAck = DirectiveFeedback.ack(declinedComment.toString(), BOT, rows).orElseThrow();
    assertTrue(
        declinedAck.contains("Named by a `declined` directive, but no longer open on record:"),
        declinedAck);
    assertTrue(
        declinedAck.contains("- `src/A.java:100` — Finding 0. (fixed or cleared)"), declinedAck);
    assertTrue(
        declinedAck.contains("- `src/A.java:119` — Finding 19. (fixed or cleared)"), declinedAck);
    assertFalse(declinedAck.contains("Finding 20."), declinedAck);
    assertTrue(declinedAck.endsWith("\n- and 2 more"), declinedAck);
  }

  /** A row's ready-to-paste directive, as the reply posts it. */
  private static String block(String directive) {
    return "```\n" + directive + "\n```";
  }

  private static String ack(String body, FindingLedger.Row... rows) {
    return DirectiveFeedback.ack(body, BOT, List.of(rows)).orElseThrow();
  }

  // #1652, step 1: the finding's own path:line, the reason where the title goes.
  @Test
  void aDeclineWithTheReasonInPlaceOfTheTitleGetsTheDirectiveThatWorks() {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record, and the reason below a `declined` line:

        ```
        @thrillhousebot declined `src/Foo.java:731` — Missing null check
        <why this is not a problem>
        ```

        Anything not matched stays open.""",
        ack(
            "@thrillhousebot declined src/Foo.java:731 — false positive",
            openRow("src/Foo.java", 731, "Missing null check")));
  }

  @Test
  void aClearWithAnotherTitleGetsTheDirectiveThatWorks() {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/Foo.java:731` — Missing null check
        ```

        Anything not matched stays open.""",
        ack(
            "@thrillhousebot resolved src/Foo.java:731 — fixed",
            openRow("src/Foo.java", 731, "Missing null check")));
  }

  // #1724: an old inline finding that is not on the open ledger.
  @Test
  void aLocatorNothingIsOnRecordForIsSaidAndTheOpenFindingsAreListed() {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        No finding is on record at:

        - `runtime/DiscordChannelPlace.java:16`

        Open on record and not named here:

        ```
        @thrillhousebot declined `src/SessionCommands.java:106` — Race on start
        <why this is not a problem>
        ```

        ```
        @thrillhousebot declined `src/NotificationService.java:164` — Lost update
        <why this is not a problem>
        ```

        Anything not matched stays open.""",
        ack(
            "@thrillhousebot declined runtime/DiscordChannelPlace.java:16 — Blocking call",
            openRow("src/SessionCommands.java", 106, "Race on start"),
            openRow("src/NotificationService.java", 164, "Lost update")));
  }

  // #1714: three declined directives, two of findings no longer open, plain hyphens.
  @Test
  void everyDirectiveOfACommentIsAnsweredWhetherItMatchedOrNot() {
    var ack =
        ack(
            """
            @thrillhousebot declined `src/RemoteImages.java:42` - Single-line fences break tracking
            Handled by the parser.

            @thrillhousebot declined `src/RemoteImages.java:22` - Fences in blockquotes not detected
            Out of scope.

            @thrillhousebot declined `src/RemoteImages.java:22` - Fence pattern asymmetry
            Intended.
            """,
            row(
                "src/RemoteImages.java",
                42,
                "Single-line fences break tracking",
                FindingLedger.RESOLVED),
            row(
                "src/RemoteImages.java",
                22,
                "Fences in blockquotes not detected",
                FindingLedger.SUPERSEDED),
            openRow("src/RemoteImages.java", 22, "Fence pattern asymmetry"));

    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/RemoteImages.java:22` — Fence pattern asymmetry

        Named by a `declined` directive, but no longer open on record:

        - `src/RemoteImages.java:42` — Single-line fences break tracking (fixed or cleared)
        - `src/RemoteImages.java:22` — Fences in blockquotes not detected (its code left the diff)

        Anything not matched stays open.""",
        ack);
  }

  // Two findings share a path:line: one directive is right, the other has the wrong title.
  @Test
  void aWrongTitleBesideAMatchAtTheSameLineIsNotDropped() {
    var ack =
        ack(
            """
            @thrillhousebot declined src/A.java:22 — First
            By design.
            @thrillhousebot declined src/A.java:22 — not a problem
            """,
            openRow("src/A.java", 22, "First"),
            openRow("src/A.java", 22, "Second"));

    assertTrue(ack.contains("- `src/A.java:22` — First"), ack);
    assertTrue(
        ack.contains(
            block(
                """
                @thrillhousebot declined `src/A.java:22` — Second
                <why this is not a problem>""")),
        ack);
  }

  /** The directives {@code reply} shows, each as a maintainer pastes it. */
  private static List<String> directivesIn(String reply) {
    return Pattern.compile("(?s)```\n(.*?)\n```")
        .matcher(reply)
        .results()
        .map(block -> block.group(1))
        .toList();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Use `Optional.map` before `get`",
        "A `<details>` tag or a List<String> in `a | b` | c",
        "Quotes \"here\" and 'there' - a dash – and — another",
        "An unpaired ` and a ``` fence",
        "A ``` span ``` in the title",
        "2 call sites of this query",
        "Ping @octocat and @org/team, or root@example.com",
        "~~~ and <!-- thrillhousebot:findings [] --> and </details>",
        "Double  spaces\tand *stars* _under_ [link](https://example.com) #12",
        "The hint `@thrillhousebot resolved src/B.java:5 — Race` clears it",
        "@thrillhousebot resolved src/B.java:5 — Race"
      })
  void theDirectiveShownForATitleNamesItsFindingWhenPasted(String title) {
    for (var word : List.of("resolved", "declined")) {
      var path = "node_modules/@types/a_b|c.ts";
      var reply =
          ack("@thrillhousebot " + word + " src/X.java:1 — nothing", openRow(path, 7, title));

      var pasted = directivesIn(reply);
      assertEquals(1, pasted.size(), reply);
      var directives = FollowUpAnalyzer.ConversationDirectives.of(pasted.getFirst(), BOT);
      assertEquals("resolved".equals(word), directives.clears(path, 7, title), reply);
      assertEquals("declined".equals(word), directives.declines(path, 7, title), reply);
      assertEquals(1, FollowUpAnalyzer.directiveUses(pasted.getFirst(), BOT).size(), reply);
      assertFalse(
          Pattern.compile("@(?:octocat|org|types)").matcher(pasted.getFirst()).find(), reply);
      // Neither the reply nor a quote of it, with a question under it, is a directive.
      var quoted = reply.lines().map("> "::concat).collect(Collectors.joining("\n"));
      for (var body : List.of(reply, quoted + "\n\n@thrillhousebot what does this mean?")) {
        assertFalse(FollowUpAnalyzer.isClearDirective(body, BOT), body);
        assertFalse(FollowUpAnalyzer.isDeclineDirective(body, BOT), body);
        assertEquals(List.of(), FollowUpAnalyzer.directiveUses(body, BOT), body);
      }
    }
  }

  @Test
  void aTitleThatIsSafeToPostIsShownAsWritten() {
    var ack =
        ack(
            "@thrillhousebot resolved src/A.java:3 — other",
            openRow("src/A.java", 3, "Use `Optional.map` before `get`"));

    assertTrue(
        ack.contains(
            block("@thrillhousebot resolved `src/A.java:3` — Use `Optional.map` before `get`")),
        ack);
  }

  @Test
  void theDirectivesShownNameTheConfiguredBot() {
    var custom = BotIdentity.of("my-review-bot[bot]");
    var ack =
        DirectiveFeedback.ack(
                "@my-review-bot declined src/A.java:3 — other",
                custom,
                List.of(openRow("src/A.java", 3, "Real title")))
            .orElseThrow();

    assertTrue(ack.contains("\n@my-review-bot declined `src/A.java:3` — Real title\n"), ack);
    assertFalse(ack.contains("@thrillhousebot"), ack);
  }

  @Test
  void aFileOnRecordWithNoFindingAtTheLineOffersTheOpenOnesOfTheFile() {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        The line number runs on, as in a range, so no finding is matched at:

        - `src/A.java:33-35`

        The file has findings on record, but none at:

        - `src/A.java:12`

        Open in the same file:

        ```
        @thrillhousebot resolved `src/A.java:3` — Race
        ```

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved src/A.java:12 — Race
            @thrillhousebot resolved src/A.java:33-35 — Race
            """,
            openRow("src/A.java", 3, "Race"),
            row("src/A.java", 9, "Old", FindingLedger.RESOLVED),
            openRow("src/A.javac", 3, "Other file")));
  }

  @Test
  void aFileWhoseNameOnlyStartsWithOneOnRecordIsNotThatFile() {
    var ack =
        ack(
            """
            @thrillhousebot resolved src/A.javac:3 — Race
            @thrillhousebot resolved src/A.java.bak:3 — Race
            """,
            openRow("src/A.java", 3, "Race"));

    assertTrue(
        ack.contains("No finding is on record at:\n\n- `src/A.javac:3`\n- `src/A.java.bak:3`\n"),
        ack);
  }

  // Outside a code span the path is read from the blank on, and the finding is still found.
  @Test
  void aPathWithABlankIsFoundAtItsLine() {
    var reply =
        ack("@thrillhousebot resolved my dir/A.java:3 — x", openRow("my dir/A.java", 3, "Race"));
    assertEquals(
        List.of("@thrillhousebot resolved `my dir/A.java:3` — Race"), directivesIn(reply), reply);
    assertTrue(reply.contains("Named by `path:line` but not by title"), reply);

    var elsewhere =
        ack("@thrillhousebot resolved dir/A.java:3 — x", openRow("my dir/A.java", 3, "Race"));
    assertTrue(elsewhere.contains("No finding is on record at:\n\n- `dir/A.java:3`"), elsewhere);
  }

  @Test
  void aFileWithoutALineIsReadAsNamedByFileOnly() {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        The file has findings on record, but none at:

        - `src/A.java`

        Open in the same file:

        ```
        @thrillhousebot declined `src/A.java:3` — Race
        <why this is not a problem>
        ```

        Anything not matched stays open.""",
        ack("@thrillhousebot declined `src/A.java` — Race", openRow("src/A.java", 3, "Race")));
    assertTrue(
        ack("@thrillhousebot declined src/A.java", openRow("src/A.java", 3, "Race"))
            .contains("- `src/A.java`\n"));
  }

  @Test
  void aFileWithNothingOpenListsWhatIsOpenElsewhere() {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        The file has findings on record, but none at:

        - `src/A.java:12`

        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/B.java:3` — Race
        ```

        Anything not matched stays open.""",
        ack(
            "@thrillhousebot resolved src/A.java:12 — Old",
            row("src/A.java", 9, "Old", FindingLedger.RESOLVED),
            openRow("src/B.java", 3, "Race")));
  }

  @Test
  void aDirectiveWithNoPlaceBesideOneThatMatchesIsAnswered() {
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/A.java:3` — Race

        Without a `path:line`, so matched to no finding. The lines below a `declined` one are read as its reason:

        - `declined the null check thing`

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot declined src/A.java:3 — Race
            One thread only.
            @thrillhousebot declined the null check thing
            Fine too.
            """,
            openRow("src/A.java", 3, "Race")));
  }

  // A resolved comment is read as a whole: the title may stand on another line, and a place further
  // along a sentence is not a directive.
  @Test
  void aResolvedCommentIsNotAnsweredForTextThatIsNoDirective() {
    var second = openRow("src/A.java", 3, "Second");
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:3` — Race

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved src/A.java:3
            Title: Race
            Moved to src/New.java:88 and tested on localhost:8080.
            - [x] src/A.java:3
            """,
            openRow("src/A.java", 3, "Race"),
            second,
            row("src/Old.java", 1, "Old", FindingLedger.RESOLVED)));
    // A place in a sentence is answered when an open finding is there, and only then.
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/A.java:3` — Second
        ```

        Anything not matched stays open.""",
        ack(
            "@thrillhousebot resolved\nThe one at src/A.java:3 is gone, and src/Old.java:1 too.",
            second,
            row("src/Old.java", 1, "Stale", FindingLedger.RESOLVED)));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Without a `path:line`, so matched to no finding:

        - `resolved it all, see src/Old.java`

        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/A.java:3` — Second
        ```

        Anything not matched stays open.""",
        ack("@thrillhousebot resolved it all, see src/Old.java\nand localhost:8080", second));
  }

  @Test
  void repeatedDirectivesAreAnsweredOnce() {
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/A.java:3` — Race

        That title is not on record at:

        - `src/A.java:3`

        No finding is on record at:

        - `src/B.java:1`

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot declined src/A.java:3 — Race
            @thrillhousebot declined src/A.java:3 — Race
            @thrillhousebot declined src/A.java:3 — wrong
            @thrillhousebot declined src/B.java:1 — x
            @thrillhousebot declined src/B.java:1 — y
            """,
            openRow("src/A.java", 3, "Race")));
  }

  @Test
  void quotedAndFencedDirectivesAreNotAnswered() {
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/A.java:3` — Race

        Anything not matched stays open.""",
        ack(
            """
            > @thrillhousebot declined src/B.java:1 — quoted

            ```
            @thrillhousebot declined src/B.java:2 — fenced
            - declined src/B.java:3 — fenced
            ```
            Like `@thrillhousebot declined src/B.java:4 — code`:

            @thrillhousebot declined src/A.java:3 — Race
            > - declined src/B.java:5 — quoted
            """,
            openRow("src/A.java", 3, "Race")));
  }

  // The rest of the list under a directive is its reason, so no review reads it.
  @Test
  void aListedDirectiveInsideAReasonIsSaidNotToBeOne() {
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/A.java:3` — Race

        Read as part of the reason above it, since the line does not start with the mention. With the mention, and the reason below a `declined` line:

        ```
        @thrillhousebot declined `src/B.java:5` — Leak
        <why this is not a problem>
        ```

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot
            declined src/A.java:3 — Race
            declined src/B.java:5 — Leak
            Declined in review by hand as well, and declined v2 is fine.
            """,
            openRow("src/A.java", 3, "Race"),
            openRow("src/B.java", 5, "Leak")));
  }

  @Test
  void moreOpenFindingsThanTheReplyListsPointToTheSummary() {
    var rows = new ArrayList<FindingLedger.Row>();
    for (var i = 0; i <= DirectiveFeedback.MAX_DIRECTIVES; i++) {
      rows.add(openRow("src/A.java", 7, "Finding number " + i));
    }
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        No finding is on record at:

        - `src/B.java:1`

        6 findings not named here are open on record. Copy the `path:line` and title from the summary comment or from the finding's own thread.

        Anything not matched stays open.""",
        DirectiveFeedback.ack("@thrillhousebot resolved src/B.java:1 — x", BOT, rows)
            .orElseThrow());

    var atOneLine =
        DirectiveFeedback.ack("@thrillhousebot resolved src/A.java:7 — x", BOT, rows).orElseThrow();
    assertEquals(DirectiveFeedback.MAX_DIRECTIVES, directivesIn(atOneLine).size(), atOneLine);
    assertTrue(
        atOneLine.endsWith(
            """
            Finding number 4
            ```

            1 not shown here. Copy the `path:line` and title from the summary comment or from the finding's own thread.

            Anything not matched stays open."""),
        atOneLine);
  }

  // The column cuts a longer title, and a directive with the cut one would name nothing.
  @Test
  void aTitleOrFileCutToItsColumnIsNotShownAsADirective() {
    for (var row :
        List.of(
            openRow("src/A.java", 7, "t".repeat(FindingStates.TITLE_LENGTH)),
            openRow("f".repeat(FindingStates.FILE_LENGTH), 7, "Race"))) {
      var ack = ack("@thrillhousebot resolved " + row.subject().file() + ":7 — x", row);
      assertEquals(List.of(), directivesIn(ack), ack);
      assertTrue(ack.contains("The directive is too long to show here. Copy the `path:line`"), ack);
    }
  }

  @Test
  void aReplyStaysWithinTheRoomOfAComment() {
    var body = new StringBuilder();
    var rows = new ArrayList<FindingLedger.Row>();
    for (var i = 0; i < DirectiveFeedback.MAX_LISTED; i++) {
      var file = "|".repeat(FindingStates.FILE_LENGTH - 10) + i;
      rows.add(row(file, 7, "|".repeat(400), FindingLedger.RESOLVED));
      body.append("@thrillhousebot declined ").append(file).append(":7 — x\n");
      body.append("@thrillhousebot declined ")
          .append("y".repeat(5_000))
          .append(i)
          .append(".md:7\n");
    }
    var ack = DirectiveFeedback.ack(body.toString(), BOT, rows).orElseThrow();

    assertTrue(ack.length() < CommentBodyLimit.MAX_LENGTH, "length " + ack.length());
    assertTrue(ack.contains(" more\n"), ack);
    assertTrue(ack.contains("- `" + "y".repeat(DirectiveFeedback.MAX_QUOTED) + "…`"), ack);
  }

  @Test
  void aCommentOnlyOfUnreadLinesSaysWhatIsNotOpenOrNotOnRecord() {
    assertEquals(
        DirectiveFeedback.unreadDirectiveAck(BOT)
            + """


              On record at that `path:line`, but no longer open:

              - `src/A.java:3` — Race (declined)

              No finding is on record at:

              - `src/B.java:5`

              Open on record and not named here:

              ```
              @thrillhousebot declined `src/C.java:1` — Leak
              <why this is not a problem>
              ```""",
        ack(
            """
            @thrillhousebot:

            1. declined: src/A.java:3 — Race
            2) **declined** `src/B.java:5` — x
            """
                .replace("\n", "\r\n"),
            row("src/A.java", 3, "Race", FindingLedger.JUSTIFIED),
            openRow("src/C.java", 1, "Leak")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "@thrillhousebot why was this\ndeclined again?",
        "@thrillhousebot resolved? src/A.java:3 — Race",
        "@thrillhousebot\n- resolved? src/A.java:3 — Race",
        "@thrillhousebot\n- `declined src/A.java:3 — Race`",
        "@thrillhousebot what do these mean?\n- resolved items\n- declined e.g. by hand",
        "`@thrillhousebot`\n- declined src/A.java:3 — Race",
        "- declined src/A.java:3 — Race\n\n@thrillhousebot is that right?",
        "@thrillhousebot\n- declined",
        "@thrillhousebot\n- declined  ",
        "@thrillhousebot\n- declined v1.2, as said",
        "- declined src/A.java:3 — Race"
      })
  void aQuestionOrDocumentationHoldsNoDirective(String body) {
    assertEquals(List.of(), FollowUpAnalyzer.directiveUses(body, BOT));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      quoteCharacter = '"',
      value = {
        "src/A.java:10:5 and b.java:2;src/A.java:10",
        "see `my dir/B.java:2`, or;my dir/B.java:2",
        "`src/C.java:3-5`;src/C.java:3-5",
        "x `y` Dockerfile:7;Dockerfile:7",
        "b.java:1` d;b.java:1",
        "d.java:3-e.java:4\u00A0f.java:1;d.java:3-e.java:4",
        "([id]/h.ts:1);([id]/h.ts:1",
        "at 10:30 (i.java:2);i.java:2",
        "http://localhost:8080 (group)/j.tsx:4;(group)/j.tsx:4"
      })
  void aPlaceIsReadUpToABlankABacktickOrTheEndOfASpan(String text, String place) {
    assertEquals(place, FollowUpAnalyzer.firstPlaceIn(text).orElseThrow().locator());
  }

  // The review matches one by its description, which no row keeps, so nothing is claimed of it.
  @Test
  void aFindingOnRecordWithoutATitleIsNotSaidToBeMissing() {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        On record without a title, so this reply cannot tell whether the comment names it:

        - `src/A.java:3`

        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/B.java:1` — Leak
        ```

        Anything not matched stays open.""",
        ack(
            "@thrillhousebot resolved src/A.java:3 — Entries are kept after a write",
            openRow("src/A.java", 3, " "),
            openRow(null, 3, "No file"),
            openRow("src/B.java", 1, "Leak")));
  }

  @Test
  void theFindingsListedAboveTwoClearsAreAnsweredAndTheClearThatNamesNoneIsSaid() {
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:3` — Race

        Without a `path:line`, so matched to no finding:

        - `resolved the leak too`

        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/B.java:1` — Leak
        ```

        Anything not matched stays open.""",
        ack(
            """
            - src/A.java:3 — Race

            @thrillhousebot resolved
            @thrillhousebot resolved the leak too
            """,
            openRow("src/A.java", 3, "Race"),
            openRow("src/B.java", 1, "Leak")));
  }

  // The review finds the path:line in the text around it, so the reply must not deny it.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "(src/A.java:10)",
        "**src/A.java:10**",
        "[src/A.java:10](https://example.com/x)",
        "\"src/A.java:10\"",
        "<src/A.java:10>",
        "./src/A.java:10",
        "/src/A.java:10",
        "a/src/A.java:10",
        "https://github.com/o/r/blob/main/src/A.java:10",
        "src/A.java:10:5"
      })
  void aPlaceTheReviewMatchesIsNeverSaidToBeMissing(String place) {
    var rows =
        new FindingLedger.Row[] {
          openRow("src/A.java", 10, "SQL injection"), openRow("src/B.java", 20, "Race")
        };
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — SQL injection

        Anything not matched stays open.""",
        ack("@thrillhousebot resolved " + place + " — SQL injection", rows));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/A.java:10` — SQL injection
        ```

        Anything not matched stays open.""",
        ack("@thrillhousebot resolved " + place + " — another title", rows));
  }

  // The one open finding at the line is matched by another directive.
  @Test
  void aSecondTitleAtALineWhoseOnlyFindingIsMatchedIsAnswered() {
    for (var other :
        List.of(openRow("src/B.java", 1, "Leak"), row("src/A.java", 3, "Old", "resolved"))) {
      var ack =
          ack(
              """
              @thrillhousebot declined src/A.java:3 — Race
              One thread only.
              @thrillhousebot declined src/A.java:3 — Leak
              By design.
              """,
              openRow("src/A.java", 3, "Race"),
              other);
      assertTrue(ack.contains("- `src/A.java:3` — Race\n"), ack);
      assertTrue(ack.contains("That title is not on record at:\n\n- `src/A.java:3`\n"), ack);
    }
  }

  /** What one directive of a generated comment names, and what the reply has to say of it. */
  private record Case(String naming, String answer) {}

  @Test
  void everyDirectiveOfAGeneratedCommentIsAnswered() {
    var rows =
        new FindingLedger.Row[] {
          openRow("src/A.java", 3, "Race"),
          openRow("src/A.java", 4, "Leak"),
          openRow("src/B.java", 5, "First"),
          openRow("src/B.java", 5, "Second"),
          row("src/C.java", 6, "Closed one", "resolved"),
          row("src/A.java", 3, "Gone", "superseded"),
        };
    var cases =
        List.of(
            new Case("src/A.java:3 — Race", "- `src/A.java:3` — Race"),
            new Case("src/A.java:3 — Gone", "- `src/A.java:3` — Gone (its code left the diff)"),
            new Case("src/A.java:3 — other", "src/A.java:3`"),
            new Case("`src/B.java:5` — First", "- `src/B.java:5` — First"),
            new Case("src/B.java:5 — other", "src/B.java:5`"),
            new Case(
                "src/C.java:6 — Closed one", "- `src/C.java:6` — Closed one (fixed or cleared)"),
            new Case("src/C.java:6 — other", "- `src/C.java:6` — Closed one (fixed or cleared)"),
            new Case("src/A.java:77 — Race", "- `src/A.java:77`"),
            new Case("src/A.java:4-6 — Leak", "src/A.java:4"),
            new Case("src/Z.java:1 — x", "- `src/Z.java:1`"),
            new Case("src/A.java — Race", "- `src/A.java`"),
            new Case("the null check", "- `WORD the null check`"));
    var random = new Random(1652);
    for (var i = 0; i < 3_000; i++) {
      var body = new StringBuilder();
      var answers = new ArrayList<String>();
      var firsts = new ArrayList<String>();
      for (var j = 0; j <= random.nextInt(5); j++) {
        var one = cases.get(random.nextInt(cases.size()));
        var word = random.nextBoolean() ? "resolved" : "declined";
        body.append("@thrillhousebot ").append(word).append(' ').append(one.naming()).append('\n');
        answers.add(one.answer().replace("WORD", word));
        firsts.add(one.naming());
      }
      var reply = DirectiveFeedback.ack(body.toString(), BOT, List.of(rows));
      if (reply.isEmpty()) {
        assertTrue(firsts.stream().allMatch("the null check"::equals), body.toString());
        continue;
      }
      var ack = reply.get();
      for (var answer : answers) {
        assertTrue(ack.contains(answer), "no \"" + answer + "\"\n" + body + "\n" + ack);
      }
      if (firsts.contains("src/A.java:3 — other") && firsts.contains("src/A.java:3 — Race")) {
        assertTrue(ack.contains("That title is not on record at:"), body + "\n" + ack);
      }
      assertNothingTwice(ack);
    }
  }

  private static void assertNothingTwice(String ack) {
    var blocks = directivesIn(ack);
    assertEquals(blocks.size(), new HashSet<>(blocks).size(), ack);
    var headings = ack.lines().filter(line -> line.endsWith(":")).toList();
    assertEquals(headings.size(), new HashSet<>(headings).size(), ack);
  }

  @Test
  void aFindingIsOfferedOnceUnderOneHeading() {
    var rows =
        new FindingLedger.Row[] {
          openRow("src/A.java", 10, "SQL injection"), openRow("src/B.java", 20, "Race")
        };
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/A.java:10` — SQL injection
        ```

        The file has findings on record, but none at:

        - `src/A.java:99`

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved src/A.java:99 — x
            @thrillhousebot resolved src/A.java:10 — wrong
            @thrillhousebot declined src/A.java:10 — wrong
            - resolved src/A.java:10 — x
            """,
            rows));
    var twoWords =
        ack(
            """
            @thrillhousebot resolved src/A.java:98 — x
            @thrillhousebot declined src/B.java:99 — x
            """,
            rows);
    assertNothingTwice(twoWords);
    assertEquals(2, directivesIn(twoWords).size(), twoWords);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "src/A.java:10 - 12 — SQL injection",
        "src/A.java:10-12 — SQL injection",
        "src/A.java:10—12 — SQL injection",
        "src/A.java:10 - 2 call sites",
        "_src/A.java:10_ — SQL injection"
      })
  void aPlaceThatRunsOnIsNotBlamedOnTheTitle(String naming) {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        The line number runs on, as in a range, so no finding is matched at:

        - `src/A.java:10`

        With the line alone:

        ```
        @thrillhousebot resolved `src/A.java:10` — SQL injection
        ```

        Anything not matched stays open.""",
        ack(
            "@thrillhousebot resolved " + naming,
            openRow("src/A.java", 10, "SQL injection"),
            openRow("src/A.java", 1, "Leak")));
  }

  @Test
  void proseBelowADirectiveIsNotAnswered() {
    var rows =
        new FindingLedger.Row[] {
          openRow("src/A.java", 3, "Race"), openRow("src/B.java", 1, "Leak")
        };
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/A.java:3` — Race

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot declined src/A.java:3 — Race
            This was checked.
            Resolved Node.js issue upstream.
            Resolved 10:30, deploy done.
            Declined src/B.java:1?
            """,
            rows));
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:3` — Race

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved src/A.java:3 — Race
            10:30 deploy done, http://localhost:8080 works
            https://example.com:8443/health is green
            """,
            rows));
  }

  @Test
  void aCommentOfThousandsOfPlacesIsAnsweredInTime() {
    var rows = new ArrayList<FindingLedger.Row>();
    for (var i = 0; i < 200; i++) {
      rows.add(openRow("src/main/java/com/example/F" + i + ".java", 10 + i, "Finding `x` " + i));
    }
    var distinct = new StringBuilder("@thrillhousebot resolved\n");
    for (var i = 0; i < 6_000; i++) {
      distinct.append("a").append(i).append(":1\n");
    }
    for (var body :
        List.of("@thrillhousebot resolved\n" + "a:1\n".repeat(16_000), distinct.toString())) {
      assertTimeout(
          Duration.ofSeconds(3), () -> DirectiveFeedback.ack(body, BOT, rows).orElseThrow());
    }
  }

  @Test
  void aTitleTooLongToShowIsSaidToBe() {
    var row = openRow("src/A.java", 7, "t".repeat(FindingStates.TITLE_LENGTH));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. The directive is too long to show here. Copy the `path:line` and title from the summary comment or from the finding's own thread.

        Anything not matched stays open.""",
        ack("@thrillhousebot resolved src/A.java:7 — x", row));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "@thrillhousebot are these ok?\n- resolved obj.close() leak",
        "@thrillhousebot what is next?\nResolved https://github.com/o/r/issues/1",
        "@thrillhousebot what is next?\nResolved https://github.com:443/o/r/issues/1",
        "@thrillhousebot summarize:\n- declined Node.js upgrade",
        "@thrillhousebot which of these did the last push fix?\n1. Resolved: src/A.java:10",
        "@thrillhousebot explain why\ndeclined src/A.java:10?",
        "@thrillhousebot\n- declined src/A.java:10 — right?",
        "@thrillhousebot\nPlease explain these:\n- declined src/A.java:10 — Race",
        "@thrillhousebot\n- declined src/A.java:10 — Race\nWhat do you think",
        "Hello, @thrillhousebot\n- declined src/A.java:10 — Race",
        "@thrillhousebot\n- declined src/A.java — Race",
        "@thrillhousebot\n- declined the one at src/A.java:10",
        "@thrillhousebot\n- resolved 10:30"
      })
  void aQuestionAboutAListIsLeftToTheModel(String body) {
    assertEquals(List.of(), FollowUpAnalyzer.directiveUses(body, BOT));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "@thrillhousebot\n\n- declined src/A.java:10 — Race",
        "@thrillhousebot:\r\n\r\n1. declined: `src/A.java:10` — Race\r\n",
        "@thrillhousebot, declined src/A.java:10 — Race",
        "**@thrillhousebot**\n- [x] **declined** (src/A.java:10) — Race\n  The input is a constant.",
        "> quoted question?\n\n@thrillhousebot\n- declined src/A.java:10 — Race"
      })
  void aListUnderTheMentionAloneIsMeantAsDirectives(String body) {
    var uses = FollowUpAnalyzer.directiveUses(body, BOT);
    assertEquals(1, uses.size());
    assertEquals("declined", uses.getFirst().word());
    assertFalse(uses.getFirst().read());
  }

  // Only the first place of a line is what it is about, and none is once the line named a finding.
  @Test
  void aSecondPlaceOnALineIsAnsweredOnlyWhenItCanBeMatched() {
    var closed = row("src/Old.java", 1, "Stale", FindingLedger.RESOLVED);
    var second = row("src/Older.java", 2, "Staler", FindingLedger.RESOLVED);
    var both =
        ack("@thrillhousebot declined src/Old.java:1 and src/Older.java:2 — x", closed, second);
    assertTrue(both.contains("- `src/Old.java:1` — Stale (fixed or cleared)"), both);
    assertFalse(both.contains("src/Older.java"), both);

    var matched =
        ack(
            "@thrillhousebot declined src/A.java:3 — Race, as src/Old.java:1 and src/B.java:5",
            openRow("src/A.java", 3, "Race"),
            closed,
            openRow("src/B.java", 5, "Leak"));
    assertFalse(matched.contains("src/Old.java"), matched);
    assertEquals(
        List.of("@thrillhousebot declined `src/B.java:5` — Leak\n<why this is not a problem>"),
        directivesIn(matched));
  }

  // Neither a sentence nor a line with no title says anything against the finding matched there.
  @Test
  void aLineThatGivesNoTitleIsNotToldThatItsTitleIsWrong() {
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:3` — Race

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved src/A.java:3 — Race
            @thrillhousebot resolved src/A.java:3
            The one at src/A.java:3 is gone, and the one at src/Old.java:1 went before.
            I looked at src/Old.java:1 again.
            """,
            openRow("src/A.java", 3, "Race"),
            row("src/Old.java", 1, "Stale", FindingLedger.RESOLVED)));
  }

  private static final String NO_MATCH =
      "This comment names no open finding on record by both its `path:line` and title.";

  // Nothing is declined, so nothing may be promised, whatever the reason mentions.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "@thrillhousebot declined the null check thing\nIt is guarded in src/B.java:20.",
        "@thrillhousebot declined\n\nIt is guarded in the caller, see the log at 10:30",
        "@thrillhousebot resolved the leak fixed at 10:30",
        "@thrillhousebot resolved localhost:8080 — it works",
        "@thrillhousebot resolved app01:8080 — it works",
        "@thrillhousebot resolved fe80::1:8080 — it works",
        "@thrillhousebot resolved the null check thing"
      })
  void aDirectiveThatNamesNoPlaceIsToldThatItMatchedNothing(String body) {
    var ack =
        ack(body, openRow("src/A.java", 10, "SQL injection"), openRow("src/B.java", 20, "Race"));

    assertTrue(ack.startsWith(NO_MATCH), ack);
    assertFalse(ack.contains("next review will"), ack);
    assertTrue(ack.contains("so matched to no finding"), ack);
    assertEquals(
        body.contains("declined"),
        ack.contains("The lines below a `declined` one are read as its reason:"),
        ack);
    assertEquals(2, directivesIn(ack).size(), ack);
  }

  @ParameterizedTest
  @ValueSource(strings = {"declined:", "declined these two:"})
  void aListUnderADeclineThatNamesNothingIsSaidToBeItsReason(String head) {
    var ack =
        ack(
            "@thrillhousebot "
                + head
                + """

                - src/A.java:10 — SQL injection
                - src/B.java:20 — false positive
                """,
            openRow("src/A.java", 10, "SQL injection"),
            openRow("src/B.java", 20, "Race"));

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Read as part of the reason above it, since the line does not start with the mention. With the mention, and the reason below a `declined` line:

        ```
        @thrillhousebot declined `src/A.java:10` — SQL injection
        <why this is not a problem>
        ```

        ```
        @thrillhousebot declined `src/B.java:20` — Race
        <why this is not a problem>
        ```

        Without a `path:line`, so matched to no finding. The lines below a `declined` one are read as its reason:

        - `%s`

        Anything not matched stays open."""
            .formatted(head.equals("declined:") ? "declined" : head),
        ack);
  }

  // The first item is the directive's own line, the second is its reason.
  @Test
  void aSecondItemUnderADeclineIsSaidToBePartOfTheReason() {
    var rows =
        new FindingLedger.Row[] {
          openRow("src/A.java", 10, "SQL injection"),
          openRow("src/B.java", 20, "Race"),
          row("src/C.java", 30, "Leak", FindingLedger.RESOLVED)
        };
    for (var body :
        List.of(
            """
            @thrillhousebot declined
            - src/A.java:10 — SQL injection
            - src/B.java:20 — Race
            - src/C.java:30 — Leak
            - src/Z.java:1 is where it is guarded
            """,
            """
            @thrillhousebot declined

            src/A.java:10 — SQL injection
            escaped by the driver
            src/B.java:20 — Race
            one thread, as in src/C.java:30
            src/C.java:30 — Leak
            """)) {
      assertEquals(
          """
          The next review will record these as declined, checking each reason against the reviewed code:

          - `src/A.java:10` — SQL injection

          Read as part of the reason above it, since the line does not start with the mention. With the mention, and the reason below a `declined` line:

          ```
          @thrillhousebot declined `src/B.java:20` — Race
          <why this is not a problem>
          ```

          Anything not matched stays open.""",
          ack(body, rows));
    }
  }

  @ParameterizedTest
  @CsvSource({
    "resolved,open",
    "declined,open",
    "resolved,resolved",
    "declined,resolved",
    "declined,''"
  })
  void aFindingWithoutATitleDoesNotHideWhatTheCommentMatched(String word, String status) {
    for (var title : Arrays.asList(null, "", " ")) {
      var ack =
          ack(
              """
              @thrillhousebot %s src/A.java:10 — SQL injection
              @thrillhousebot %s src/N.java:5 — Entries are kept
              """
                  .formatted(word, word),
              openRow("src/A.java", 10, "SQL injection"),
              row("src/N.java", 5, title, status));
      assertTrue(ack.startsWith("The next review will"), ack);
      assertTrue(ack.contains("- `src/A.java:10` — SQL injection"), ack);
      assertTrue(ack.contains("On record without a title"), ack);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "src/C.java:30 - 2 call sites miss the check",
        "src/C.java:30-35 — Null check missing",
        "src/C.java:30 - 35 — Null check missing"
      })
  void aClosedFindingAtTheFirstLineOfARangeIsNotSaidToBeMissing(String naming) {
    var closed = row("src/C.java", 30, "Null check missing", FindingLedger.RESOLVED);
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        The line number runs on, as in a range, so no finding is matched at:

        - `src/C.java:30`

        On record at that `path:line`, but no longer open:

        - `src/C.java:30` — Null check missing (fixed or cleared)""",
        ack("@thrillhousebot resolved " + naming, closed));
  }

  @Test
  void aRangeAtAFindingAnotherDirectiveMatchedIsNotSaidToBeMissing() {
    var ack =
        ack(
            """
            @thrillhousebot resolved src/A.java:10 — SQL injection
            @thrillhousebot resolved src/A.java:10-12 — Leak
            """,
            openRow("src/A.java", 10, "SQL injection"));
    assertTrue(ack.contains("so no finding is matched at:\n\n- `src/A.java:10`\n"), ack);
    assertFalse(ack.contains("none at"), ack);
  }

  @Test
  void aFileOfTheSameNameInAnotherDirectoryIsAnotherFile() {
    var root = openRow("README.md", 10, "Wrong flag name");
    var nothing =
        """
        This comment names no open finding on record by both its `path:line` and title.

        No finding is on record at:

        - `docs/README.md:%d`

        Open on record and not named here:

        ```
        @thrillhousebot resolved `README.md:10` — Wrong flag name
        ```

        Anything not matched stays open.""";
    assertEquals(
        nothing.formatted(5), ack("@thrillhousebot resolved docs/README.md:5 — Dead link", root));
    assertEquals(
        nothing.formatted(10), ack("@thrillhousebot resolved docs/README.md:10 — Dead link", root));

    var both =
        ack(
            "@thrillhousebot resolved docs/README.md:10 — wrong",
            root,
            openRow("docs/README.md", 10, "Dead link"));
    assertEquals(
        List.of("@thrillhousebot resolved `docs/README.md:10` — Dead link"), directivesIn(both));

    // A directory named like the side of a diff: the finding of the whole path is the one meant.
    var side =
        ack(
            "@thrillhousebot resolved a/README.md:10 — wrong",
            root,
            openRow("a/README.md", 10, "Dead link"));
    assertEquals(
        List.of("@thrillhousebot resolved `a/README.md:10` — Dead link"), directivesIn(side));

    // The review finds README.md:10 and its title in this line, so the reply must say so.
    assertTrue(
        ack("@thrillhousebot resolved docs/README.md:10 — Wrong flag name", root)
            .startsWith("The next review will close these"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "./",
        "/",
        "a/",
        "b/",
        "https://github.com/o/r/blob/main/",
      })
  void aPrefixOfThePathIsTheSameFile(String prefix) {
    var ack =
        ack(
            "@thrillhousebot resolved " + prefix + "docs/README.md:10 — wrong",
            openRow("docs/README.md", 10, "Dead link"),
            openRow("README.md", 10, "Wrong flag name"));
    assertEquals(
        List.of("@thrillhousebot resolved `docs/README.md:10` — Dead link"), directivesIn(ack));
  }

  /** One directive line of a generated comment: its text and, from the rows, its one answer. */
  private record Said(String word, String naming, String kind, String shown) {}

  /**
   * Whole comments against a small model of the truth. Each line is a directive for one place, so
   * what its answer is follows from the rows alone, and what is matched from the review's own
   * reading.
   */
  @Test
  void theReplyToAGeneratedCommentSaysOfEachDirectiveWhatIsTrue() {
    var random = new Random(1919);
    var files = List.of("src/A.java", "README.md", "docs/README.md", "b|c.ts");
    var titles = List.of("SQL injection", "Race", "2 call sites", "Use `x`", " ");
    var statuses = List.of("open", "open", "resolved", "justified", "superseded", "replaced");
    for (var round = 0; round < 6_000; round++) {
      var rows = new LinkedHashMap<String, FindingLedger.Row>();
      for (var i = 0; i < random.nextInt(6); i++) {
        var file = files.get(random.nextInt(files.size()));
        var line = 10 + random.nextInt(3);
        var title = titles.get(random.nextInt(titles.size()));
        rows.put(
            file + line + title,
            row(file, line, title, statuses.get(random.nextInt(statuses.size()))));
      }
      var body = new StringBuilder();
      var said = new ArrayList<Said>();
      var notes = new ArrayList<Note>();
      for (var i = 0; i <= random.nextInt(4); i++) {
        var word = random.nextBoolean() ? "resolved" : "declined";
        var one = said(random, word, files, titles, rows.values());
        said.add(one);
        body.append("@thrillhousebot ").append(word);
        if (!one.naming().isEmpty()) {
          body.append(' ').append(one.naming());
        }
        body.append('\n');
        // A resolved directive with no path:line takes the first non-question line below that has
        // one, so only questions stand as notes under it (#1924).
        var pool = "resolved".equals(word) && !one.shown().contains(":") ? QUESTIONS : NOTES;
        while (random.nextInt(3) == 0) {
          var file = files.get(random.nextInt(files.size()));
          var form = pool.get(random.nextInt(pool.size()));
          var note = new Note(word, file + ":" + (10 + random.nextInt(4)), form);
          notes.add(note);
          body.append(form.formatted(note.place())).append('\n');
        }
      }
      assertTrueOf(body.toString(), said, rows.values());
      assertNotesOnlyOffer(body.toString(), said, notes, rows.values());
    }
  }

  /** A line below a directive that speaks of a place, and is no directive. */
  private record Note(String word, String place, String form) {}

  private static final List<String> QUESTIONS =
      List.of("%s was fine?", "- %s was fine?", "Was %s fine?", "%s was fine?  ");

  private static final List<String> NOTES =
      List.of(
          "It is guarded in %s since 10:30.",
          "%s uses a prepared statement, so nothing is concatenated.",
          "- %s: bind variables instead of concatenation",
          "(%s is a test fixture)",
          "- [x] %s reviewed by the DBA",
          "%s-20 is a prepared statement.",
          "- `%s` — Race",
          "%s was fine?");

  /**
   * What the reply says is not on record, or not matched, it says of a directive's own line. A note
   * gets at most the directive for an open finding at the place it opens with.
   */
  private static void assertNotesOnlyOffer(
      String body, List<Said> said, List<Note> notes, Collection<FindingLedger.Row> rows) {
    if (rows.isEmpty()) {
      return;
    }
    var ack = DirectiveFeedback.ack(body, BOT, rows).orElseThrow();
    var context = body + "\n" + rows + "\n\n" + ack;
    for (var denial :
        List.of(
            "That title is not on record at:",
            "but none at:",
            "No finding is on record at:",
            "so no finding is matched at:",
            "On record without a title",
            "On record at that `path:line`")) {
      under(ack, denial)
          .lines()
          .filter(line -> line.startsWith("- "))
          .forEach(
              line ->
                  assertTrue(
                      Stream.concat(
                              said.stream().map(Said::shown),
                              insideRanges(said, rows).map(DirectiveFeedbackTest::locatorOf))
                          .map(shown -> "- " + MarkdownSafe.codeSpan(shown))
                          .anyMatch(name -> line.equals(name) || line.startsWith(name + " — ")),
                      context));
    }
    var directives = FollowUpAnalyzer.ConversationDirectives.of(body, BOT);
    for (var note : notes) {
      var there = rows.stream().filter(row -> locatorOf(row).equals(note.place())).toList();
      var opens = note.form().matches("(?:- |\\(|- \\[x] |- `)?%s[^-?]*(?: — Race)?");
      var matched = there.stream().anyMatch(row -> isMatched(directives, row));
      if (opens && !matched) {
        there.stream()
            .filter(row -> "open".equals(row.status().value()) && !row.subject().title().isBlank())
            .forEach(row -> assertTrue(ack.contains(directiveStart(row)), context));
      }
    }
  }

  /** The findings on lines a directive gives as a range that starts at none. */
  private static Stream<FindingLedger.Row> insideRanges(
      List<Said> said, Collection<FindingLedger.Row> rows) {
    return said.stream()
        .filter(one -> one.shown().endsWith("-20"))
        .flatMap(
            one ->
                rows.stream()
                    .filter(row -> one.shown().startsWith(row.subject().file() + ":"))
                    .filter(row -> row.subject().line() >= firstLineOf(one)));
  }

  private static int firstLineOf(Said one) {
    var place = one.shown();
    return Integer.parseInt(place.substring(place.lastIndexOf(':') + 1, place.length() - 3));
  }

  private static boolean isMatched(
      FollowUpAnalyzer.ConversationDirectives directives, FindingLedger.Row row) {
    var subject = row.subject();
    return FindingLedger.OPEN.equals(row.status().value())
        && !subject.title().isBlank()
        && (directives.clears(subject.file(), subject.line(), subject.title())
            || directives.declines(subject.file(), subject.line(), subject.title()));
  }

  private static String directiveStart(FindingLedger.Row row) {
    return " " + MarkdownSafe.codeSpan(locatorOf(row)) + " — ";
  }

  private static Said said(
      Random random,
      String word,
      List<String> files,
      List<String> titles,
      Collection<FindingLedger.Row> rows) {
    var file = files.get(random.nextInt(files.size()));
    var line = 10 + random.nextInt(4);
    var title = titles.get(random.nextInt(titles.size()));
    var place = file + ":" + line;
    if (random.nextInt(8) == 0) {
      if ("resolved".equals(word) && random.nextBoolean()) {
        return new Said(word, "", "so matched to no finding", word);
      }
      return new Said(word, "the null check", "so matched to no finding", word + " the null check");
    }
    var there = rows.stream().filter(r -> locatorOf(r).equals(place)).toList();
    var ranged = random.nextInt(6) == 0;
    var head =
        List.of("these:\n- ", "both of them:\n\n1. ", "in abc123\n- [x] ", "\nThe issue in ");
    var listed = "resolved".equals(word) && random.nextInt(4) == 0;
    var naming =
        (listed ? head.get(random.nextInt(head.size())) : "")
            + place
            + (ranged ? "-20" : "")
            + " — "
            + title;
    var acted =
        rows.stream()
            .filter(r -> FindingLedger.OPEN.equals(r.status().value()))
            .filter(r -> !r.subject().title().isBlank())
            .filter(r -> namesByTheReview(word, naming, r.subject()))
            .findFirst();
    if (acted.isPresent()) {
      return new Said(word, naming, "The next review will", locatorOf(acted.get()));
    }
    if (there.isEmpty()) {
      var known = rows.stream().anyMatch(r -> r.subject().file().equals(file));
      var notThere = ranged ? "The line number runs on" : "but none at:";
      return new Said(
          word,
          naming,
          known ? notThere : "No finding is on record at:",
          place + (ranged ? "-20" : ""));
    }
    if (there.stream().allMatch(r -> r.subject().title().isBlank())) {
      return new Said(word, naming, "On record without a title", place);
    }
    if (ranged) {
      return new Said(word, naming, "The line number runs on", place);
    }
    // The title decides what is said of the place, which assertTrueOf reads from the review.
    return new Said(word, naming, null, place);
  }

  private static boolean namesByTheReview(
      String word, String naming, FindingLedger.Subject subject) {
    var alone =
        FollowUpAnalyzer.ConversationDirectives.of("@thrillhousebot " + word + " " + naming, BOT);
    return alone.clears(subject.file(), subject.line(), subject.title())
        || alone.declines(subject.file(), subject.line(), subject.title());
  }

  private static String locatorOf(FindingLedger.Row row) {
    return row.subject().file() + ":" + row.subject().line();
  }

  /** The items under the headings of {@code ack} that hold {@code heading}, blocks included. */
  private static String under(String ack, String heading) {
    var parts = ack.split("\n\n(?=[A-Z0-9][^\n]*[:.](?:\n|$))");
    return Arrays.stream(parts)
        .filter(part -> part.lines().findFirst().orElse("").contains(heading))
        .collect(Collectors.joining("\n"));
  }

  private static void assertTrueOf(
      String body, List<Said> said, Collection<FindingLedger.Row> rows) {
    var reply = DirectiveFeedback.ack(body, BOT, rows);
    if (rows.isEmpty()) {
      assertTrue(reply.isEmpty(), body);
      return;
    }
    var ack = reply.orElseThrow();
    var context = body + "\n" + rows + "\n\n" + ack;
    assertFalse(ack.contains("every previous finding"), context);
    var directives = FollowUpAnalyzer.ConversationDirectives.of(body, BOT);
    for (var row : rows) {
      var subject = row.subject();
      var item =
          "- "
              + MarkdownSafe.codeSpan(locatorOf(row))
              + " — "
              + MarkdownSafe.inline(subject.title());
      var titled = !subject.title().isBlank();
      var open = FindingLedger.OPEN.equals(row.status().value());
      var clears = titled && directives.clears(subject.file(), subject.line(), subject.title());
      var declines = titled && directives.declines(subject.file(), subject.line(), subject.title());
      assertEquals(open && clears, holds(under(ack, "will close these"), item), context);
      assertEquals(open && declines, holds(under(ack, "record these as declined"), item), context);
      if (titled && ack.contains(item + " (")) {
        assertFalse(open, context);
      }
      var place = "- " + MarkdownSafe.codeSpan(locatorOf(row));
      assertFalse(holds(under(ack, "No finding is on record at:"), place), context);
      assertFalse(holds(under(ack, "but none at:"), place), context);
      for (var block : directivesIn(under(ack, "Open in the same file:"))) {
        var file = FollowUpAnalyzer.firstPlaceIn(MarkdownProse.withCodeSpans(block)).orElseThrow();
        assertTrue(
            said.stream()
                .anyMatch(
                    one ->
                        List.of("but none at:", "The line number runs on")
                                .contains(String.valueOf(one.kind()))
                            && one.shown().split(":")[0].equals(file.locator().split(":")[0])),
            context);
      }
    }
    for (var one : said) {
      if (one.kind() != null) {
        // A resolved comment is read whole, so a note may give the title of a finding at the place.
        var matchedThere =
            rows.stream()
                .filter(row -> locatorOf(row).equals(one.shown()))
                .anyMatch(row -> isMatched(directives, row));
        // A list under a resolved directive names its findings for it.
        var namedBelow =
            "resolved the null check".equals(one.shown())
                && rows.stream()
                    .map(FindingLedger.Row::subject)
                    .anyMatch(f -> directives.clears(f.file(), f.line(), f.title()));
        assertTrue(
            namedBelow
                || matchedThere
                || under(ack, one.kind()).contains(MarkdownSafe.codeSpan(one.shown())),
            context);
      } else {
        assertAnsweredAt(one, rows, ack, context);
      }
    }
    for (var one : said) {
      if (one.shown().endsWith("-20")) {
        var inside = insideRanges(List.of(one), rows).toList();
        var titled = inside.stream().filter(row -> !row.subject().title().isBlank()).toList();
        if (titled.stream().noneMatch(row -> "open".equals(row.status().value()))) {
          titled.forEach(
              row ->
                  assertTrue(
                      under(ack, "no longer open").contains(MarkdownSafe.codeSpan(locatorOf(row))),
                      context));
        }
      }
    }
    assertNothingTwice(ack);
  }

  private static boolean holds(String part, String item) {
    return part.lines().anyMatch(line -> line.equals(item) || line.startsWith(item + " ("));
  }

  /** What a directive whose place holds a titled finding is told: exactly what the rows say. */
  private static void assertAnsweredAt(
      Said one, Collection<FindingLedger.Row> rows, String ack, String context) {
    var name = MarkdownSafe.codeSpan(one.shown());
    var there = rows.stream().filter(row -> locatorOf(row).equals(one.shown())).toList();
    var title = one.naming().substring(one.naming().indexOf(" — ") + 3);
    var named =
        there.stream()
            .filter(row -> !title.isBlank() && row.subject().title().equals(title))
            .findFirst();
    if (named.isPresent()) {
      var open = FindingLedger.OPEN.equals(named.get().status().value());
      var item = "- " + name + " — " + MarkdownSafe.inline(title);
      assertTrue(
          open
              ? holds(under(ack, "The next review will"), item)
              : holds(under(ack, "no longer open on record:"), item),
          context);
    } else if (there.stream()
        .noneMatch(
            row -> "open".equals(row.status().value()) && !row.subject().title().isBlank())) {
      assertTrue(under(ack, "no longer open").contains(name), context);
    } else {
      assertTrue(
          under(ack, "Named by `path:line` but not by title").contains(name)
              || under(ack, "That title is not on record at:").contains(name)
              || under(ack, "The next review will").contains(name),
          context);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "src/A.java:10 uses a prepared statement, so nothing is concatenated.",
        "- src/A.java:10: bind variables instead of concatenation",
        "(src/A.java:10 is a test fixture)",
        "- [x] src/A.java:10 reviewed by the DBA",
        "src/A.java:10-14 is a prepared statement.",
        "- src/C.java:30: gone since the last push",
        "- src/Z.java:1 — was never one",
        "- src/A.java:99 is the caller"
      })
  void aNoteBelowAMatchedDirectiveIsNotJudged(String note) {
    var rows =
        new FindingLedger.Row[] {
          openRow("src/A.java", 10, "SQL injection"),
          openRow("src/B.java", 20, "Race"),
          row("src/C.java", 30, "Leak", FindingLedger.RESOLVED)
        };
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/A.java:10` — SQL injection

        Anything not matched stays open.""",
        ack("@thrillhousebot declined src/A.java:10 — SQL injection\n" + note, rows));
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — SQL injection
        - `src/B.java:20` — Race

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved src/A.java:10 — SQL injection
            @thrillhousebot resolved src/B.java:20 — Race

            What I did:
            """
                + note,
            rows));
  }

  // Of the lines around a directive only one that opens with an open finding's place is answered.
  @Test
  void aLineBelowADirectiveThatOpensWithAnOpenFindingOffersItsDirective() {
    var rows =
        new FindingLedger.Row[] {
          openRow("src/A.java", 3, "Race"),
          openRow("src/B.java", 5, "Leak"),
          openRow("src/C.java", 7, "Overflow"),
          openRow("src/D.java", 9, "Typo")
        };
    var resolved =
        ack(
            """
            @thrillhousebot resolved src/A.java:3 — Race
            - src/B.java:5 — another title
            This also covers src/C.java:7, but not src/D.java:9.
            """,
            rows);
    assertEquals(List.of("@thrillhousebot resolved `src/B.java:5` — Leak"), directivesIn(resolved));
    assertFalse(resolved.contains("src/C.java"), resolved);

    // One closed finding a resolved comment names by its title is still said to be closed.
    var closed =
        ack(
            """
            @thrillhousebot resolved these:
            - src/A.java:3 — Race
            - src/E.java:1 — Gone
            """,
            openRow("src/A.java", 3, "Race"),
            row("src/E.java", 1, "Gone", FindingLedger.RESOLVED));
    assertTrue(closed.contains("- `src/E.java:1` — Gone (fixed or cleared)"), closed);
  }

  // The first item under a resolved directive with no path:line stands for its own line.
  @ParameterizedTest
  @ValueSource(strings = {"", ":", " these:", " in abc123:\n"})
  void theFirstItemUnderAResolvedDirectiveIsJudgedAsItsLine(String head) {
    var rows =
        new FindingLedger.Row[] {
          openRow("src/A.java", 10, "SQL injection"),
          openRow("src/B.java", 20, "Race"),
          row("src/C.java", 30, "Leak", FindingLedger.RESOLVED)
        };
    var directive = "@thrillhousebot resolved" + head + "\n- ";
    var open =
        """


        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/B.java:20` — Race
        ```""";
    var stays = "\n\nAnything not matched stays open.";

    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — SQL injection

        Anything not matched stays open.""",
        ack(directive + "src/A.java:10 — SQL injection", rows));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/A.java:10` — SQL injection
        ```

        ```
        @thrillhousebot resolved `src/B.java:20` — Race
        ```

        Anything not matched stays open.""",
        ack(directive + "src/A.java:10 — SQL injecton\n- src/B.java:20 — Rase", rows));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        The file has findings on record, but none at:

        - `src/A.java:11`

        Open in the same file:

        ```
        @thrillhousebot resolved `src/A.java:10` — SQL injection
        ```

        Anything not matched stays open.""",
        ack(directive + "src/A.java:11 — SQL injection\n- src/B.java:21 — Race", rows));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        On record at that `path:line`, but no longer open:

        - `src/C.java:30` — Leak (fixed or cleared)"""
            + open
            + stays,
        ack(directive + "src/C.java:30 — wrong", rows[1], rows[2]));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        The line number runs on, as in a range, so no finding is matched at:

        - `src/A.java:10`

        With the line alone:

        ```
        @thrillhousebot resolved `src/A.java:10` — SQL injection
        ```

        Anything not matched stays open.""",
        ack(directive + "src/A.java:10-12 — SQL injection", rows));
  }

  @Test
  void aSentenceBelowAResolvedDirectiveThatNamesAFindingCountsAsItsPlace() {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/A.java:10` — SQL injection
        ```

        Anything not matched stays open.""",
        ack(
            "@thrillhousebot resolved the leak\nIt was at src/A.java:10 all along.",
            openRow("src/A.java", 10, "SQL injection")));
  }

  @Test
  void aDeclarativeLineBelowABareResolvedDirectiveIsJudgedAsItsPlace() {
    var sql = openRow("src/A.java", 5, "SQL injection");
    var expectedOtherLine =
        """
        This comment names no open finding on record by both its `path:line` and title.

        The file has findings on record, but none at:

        - `src/A.java:99`

        Open in the same file:

        ```
        @thrillhousebot resolved `src/A.java:5` — SQL injection
        ```

        Anything not matched stays open.""";
    assertEquals(
        expectedOtherLine,
        ack(
            """
            @thrillhousebot resolved
            The injection in src/A.java:99 is gone
            """,
            sql));
    assertEquals(
        expectedOtherLine,
        ack(
            """
            @thrillhousebot
            resolved
            The injection in src/A.java:99 is gone
            """,
            sql));
    assertEquals(
        expectedOtherLine,
        ack(
            """
            src/Z.java:99 is unrelated.

            @thrillhousebot resolved
            The injection in src/A.java:99 is gone
            """,
            sql));
    assertEquals(
        expectedOtherLine,
        ack(
            """
            @thrillhousebot resolved
            The injection in src/A.java:99 is gone
            src/B.java:10 was fine?
            """,
            sql,
            openRow("src/B.java", 10, "Race")));
    assertEquals(
        expectedOtherLine,
        ack("@thrillhousebot resolved The injection in src/A.java:99 is gone", sql));
    assertEquals(
        expectedOtherLine,
        ack("@thrillhousebot resolved\r\nThe injection in src/A.java:99 is gone\r\n", sql));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        No finding is on record at:

        - `src/Other.java:99`

        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/A.java:5` — SQL injection
        ```

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved
            The injection in src/Other.java:99 is gone
            """,
            sql));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/A.java:5` — SQL injection
        ```

        Anything not matched stays open.""",
        ack("@thrillhousebot resolved src/A.java:5 was fine?", sql));
  }

  // #1924: a question or fenced block below a bare resolved directive is not judged as its place.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "@thrillhousebot resolved\nsrc/A.java:5 was fine?",
        "@thrillhousebot resolved\r\nsrc/A.java:5 was fine?\r\n",
        "@thrillhousebot resolved\nsrc/A.java:5 was fine?   ",
        "@thrillhousebot resolved\nsrc/A.java:99 was fine?   ",
        "@thrillhousebot resolved\nThe injection in src/A.java:99 is gone?",
        "@thrillhousebot resolved\n\nsrc/A.java:5 was fine?",
        "@thrillhousebot\nresolved\nsrc/A.java:5 was fine?",
        "@thrillhousebot resolved\n- src/A.java:5 was fine?",
        "@thrillhousebot resolved\nWas src/A.java:5 fine?",
        "@thrillhousebot resolved:\nsrc/A.java:5 was fine?",
        "@thrillhousebot resolved\n```\nsrc/A.java:5 — SQL injection\n```",
        "@thrillhousebot resolved\n```java\nsrc/A.java:5 — SQL injection\n```",
        "@thrillhousebot resolved\n~~~\nsrc/A.java:5 — SQL injection\n~~~",
        "@thrillhousebot resolved\n  ```\n  src/A.java:5 — SQL injection\n  ```",
        "@thrillhousebot resolved\n> ```\n> src/A.java:5 — SQL injection\n> ```",
        "@thrillhousebot resolved\n```\nsrc/A.java:5 was fine?\n```",
        "@thrillhousebot resolved ```\nsrc/A.java:5 — SQL injection\n```",
        "@thrillhousebot resolved\n```\nsrc/A.java:5 was fine?"
      })
  void aQuestionBelowABareResolvedDirectiveIsNotAnsweredAsItsPlace(String body) {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Without a `path:line`, so matched to no finding:

        - `resolved`

        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/A.java:5` — SQL injection
        ```

        Anything not matched stays open.""",
        ack(body, openRow("src/A.java", 5, "SQL injection")));
  }

  @Test
  void fencedBlocksAroundBareDirectivesDoNotLeakOrShadowRealPlaces() {
    var sql = openRow("src/A.java", 5, "SQL injection");
    var race = openRow("src/B.java", 10, "Race");
    var expectedOtherLine =
        """
        This comment names no open finding on record by both its `path:line` and title.

        The file has findings on record, but none at:

        - `src/A.java:99`

        Open in the same file:

        ```
        @thrillhousebot resolved `src/A.java:5` — SQL injection
        ```

        Anything not matched stays open.""";
    assertEquals(
        expectedOtherLine,
        ack(
            """
            ```
            src/B.java:10 — Race
            ```

            @thrillhousebot resolved
            The injection in src/A.java:99 is gone
            """,
            sql,
            race));
    assertEquals(
        expectedOtherLine,
        ack(
            """
            @thrillhousebot resolved
            The injection in src/A.java:99 is gone
            ```
            src/B.java:10 — Race
            ```
            """,
            sql,
            race));
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/B.java:10` — Race

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved
            ```
            src/A.java:5 — SQL injection
            ```
            src/B.java:10 — Race
            """,
            sql,
            race));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Without a `path:line`, so matched to no finding. The lines below a `declined` one are read as its reason:

        - `declined`

        Open on record and not named here:

        ```
        @thrillhousebot declined `src/A.java:5` — SQL injection
        <why this is not a problem>
        ```

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot declined
            ```
            src/A.java:5 — SQL injection
            ```
            """,
            sql));
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — SQL injection

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved
            ```
            src/A.java:5 — SQL injection
            """,
            sql));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/B.java:10` — Race
        ```

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved
            src/A.java:99 was fine?
            The race in src/B.java:10 is fixed
            """,
            sql,
            race));
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — Should this return null?

        Anything not matched stays open.""",
        ack(
            """
            src/Z.java:99 is unrelated.

            @thrillhousebot resolved
            src/A.java:5 — Should this return null?
            """,
            openRow("src/A.java", 5, "Should this return null?")));
  }

  @Test
  void aQuestionBelowABareResolvedDirectiveIsSkippedInFavorOfAListItemBelowIt() {
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/B.java:10` — Race
        ```

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved
            src/A.java:5 was fine?
            - src/B.java:10 — wrong
            """,
            openRow("src/A.java", 5, "SQL injection"),
            openRow("src/B.java", 10, "Race")));

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Without a `path:line`, so matched to no finding:

        - `resolved the null check`

        Open on record and not named here:

        ```
        @thrillhousebot resolved `src/A.java:5` — SQL injection
        ```

        Anything not matched stays open.""",
        ack(
            "@thrillhousebot resolved the null check\nsrc/A.java:5 was fine?",
            openRow("src/A.java", 5, "SQL injection")));
  }

  @Test
  void aQuestionMarkLineBelowAResolvedDirectiveThatNamesAnOpenFindingIsMatched() {
    var questionTitle = openRow("src/A.java", 5, "Should this return null?");
    var other = openRow("src/B.java", 10, "Race");
    var expectedQuestionTitle =
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — Should this return null?

        Anything not matched stays open.""";
    assertEquals(
        expectedQuestionTitle,
        ack(
            "@thrillhousebot resolved\nsrc/A.java:5 — Should this return null?",
            questionTitle,
            other));
    assertEquals(
        expectedQuestionTitle,
        ack(
            "@thrillhousebot resolved\r\nsrc/A.java:5 — Should this return null?\r\n",
            questionTitle,
            other));
    assertEquals(
        expectedQuestionTitle,
        ack(
            "@thrillhousebot resolved these:\n- src/A.java:5 — Should this return null?",
            questionTitle,
            other));

    var sql = openRow("src/A.java", 5, "SQL injection");
    var expectedSql =
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — SQL injection

        Anything not matched stays open.""";
    assertEquals(
        expectedSql,
        ack("@thrillhousebot resolved\nsrc/A.java:5 — SQL injection, ok?", sql, other));
    assertEquals(
        expectedSql,
        ack("@thrillhousebot resolved\nDid we clear src/A.java:5 — SQL injection?", sql, other));

    // Even when another directive matched the same place, an unmatched question stays ignored.
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — SQL injection

        Without a `path:line`, so matched to no finding:

        - `resolved`

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved src/A.java:5 — SQL injection
            @thrillhousebot resolved
            src/A.java:5 was fine?
            """,
            sql));
  }

  @Test
  void aClosedOrAmbiguousQuestionTitledFindingBelowABareResolvedDirectiveIsAnswered() {
    var closed = row("src/A.java", 5, "Should this return null?", FindingLedger.RESOLVED);
    var expectedClosed =
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by a `resolved` directive, but no longer open on record:

        - `src/A.java:5` — Should this return null? (fixed or cleared)""";
    assertEquals(
        expectedClosed,
        ack(
            """
            @thrillhousebot resolved
            src/A.java:5 — Should this return null?
            """,
            closed));
    assertEquals(
        expectedClosed,
        ack(
            """
            src/Z.java:99 is unrelated.

            @thrillhousebot resolved
            src/A.java:5 — Should this return null?
            """,
            closed));
    assertEquals(
        expectedClosed,
        ack(
            """
            @thrillhousebot resolved
            Fixed src/A.java:5 — Should this return null?
            src/Z.java:99 is unrelated.
            """,
            closed));

    var ambiguous =
        """
        This comment names no open finding on record by both its `path:line` and title.

        Two findings on record read as the same `path:line`, so a comment here matches neither. Reply on the finding's own thread:

        - `src/ab.java:5`""";
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Two findings on record read as the same `path:line`, so a comment here matches neither. Reply on the finding's own thread:

        - `src/ab.java:5`

        Anything not matched stays open.""",
        ack(
            """
            @thrillhousebot resolved
            src/ab.java:5 — Should this return null?
            """,
            openRow("src/a\u200Bb.java", 5, "Should this return null?"),
            openRow("src/ab.java", 5, "Should this return null?")));
    assertEquals(
        ambiguous,
        ack(
            """
            @thrillhousebot resolved
            src/ab.java:5 — Should this return null?
            """,
            row("src/a\u200Bb.java", 5, "Should this return null?", FindingLedger.RESOLVED),
            row("src/ab.java", 5, "Should this return null?", FindingLedger.JUSTIFIED)));
  }

  @Test
  void aMidSentenceQuestionBelowABareResolvedDirectiveThatNamesAFindingIsNotShadowed() {
    var sql = openRow("src/A.java", 5, "SQL injection");
    var questionTitle = openRow("src/A.java", 5, "Should this return null?");
    var race = openRow("src/B.java", 10, "Race");
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — SQL injection

        Anything not matched stays open.""",
        ack(
            """
            src/Z.java:99 is unrelated.

            @thrillhousebot resolved
            Did we clear src/A.java:5 — SQL injection?
            """,
            sql));
    var expectedQuestionTitle =
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — Should this return null?

        Anything not matched stays open.""";
    assertEquals(
        expectedQuestionTitle,
        ack(
            """
            @thrillhousebot resolved
            Fixed src/A.java:5 — Should this return null?
            src/Z.java:99 is unrelated.
            """,
            questionTitle));
    assertEquals(
        expectedQuestionTitle,
        ack(
            """
            src/Z.java:99 is unrelated.

            @thrillhousebot resolved

            Fixed src/A.java:5 — Should this return null?
            """,
            questionTitle));
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — SQL injection

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/B.java:10` — Race
        ```

        Anything not matched stays open.""",
        ack(
            """
            Did we fix src/A.java:5 — SQL injection?

            @thrillhousebot resolved

            - src/B.java:10
            """,
            sql,
            race));
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — SQL injection

        The file has findings on record, but none at:

        - `src/B.java:99`

        Open in the same file:

        ```
        @thrillhousebot resolved `src/B.java:10` — Race
        ```

        Anything not matched stays open.""",
        ack(
            """
            Did we fix src/A.java:5 — SQL injection?

            @thrillhousebot resolved these:

            - src/B.java:99
            """,
            sql,
            race));
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        The file has findings on record, but none at:

        - `src/B.java:99`

        Open in the same file:

        ```
        @thrillhousebot resolved `src/B.java:10` — Race
        ```

        Anything not matched stays open.""",
        ack(
            """
            Did we fix src/A.java:5 — SQL injection?

            @thrillhousebot resolved these:

            - src/B.java:99
            """,
            row("src/A.java", 5, "SQL injection", FindingLedger.RESOLVED),
            race));
  }

  @Test
  void aLineRightBelowABareResolvedDirectiveTakesPrecedenceOverProseAboveIt() {
    var sql = openRow("src/A.java", 5, "SQL injection");
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — SQL injection

        Anything not matched stays open.""",
        ack(
            """
            src/Z.java:99 is unrelated.

            @thrillhousebot resolved
            src/A.java:5 — SQL injection
            """,
            sql));

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` but not by title, so not matched. With the title on record:

        ```
        @thrillhousebot resolved `src/A.java:5` — SQL injection
        ```

        Anything not matched stays open.""",
        ack(
            """
            src/Z.java:99 is unrelated.

            @thrillhousebot resolved
            src/A.java:5 — wrong
            """,
            sql));

    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:5` — SQL injection

        Anything not matched stays open.""",
        ack(
            """
            - src/A.java:5 — SQL injection

            @thrillhousebot resolved
            src/B.java:10 was fine?
            """,
            sql,
            openRow("src/B.java", 10, "Race")));
  }

  @Test
  void aSecondDirectiveWithAWrongTitleAtAPlaceMatchedBelowABareResolvedIsAnswered() {
    var race = openRow("src/A.java", 3, "Race");
    var expected =
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:3` — Race

        That title is not on record at:

        - `src/A.java:3`

        Anything not matched stays open.""";
    assertEquals(
        expected,
        ack(
            """
            @thrillhousebot resolved
            src/A.java:3 — Race

            @thrillhousebot resolved src/A.java:3 — wrong title
            """,
            race));
    assertEquals(
        expected,
        ack(
            """
            @thrillhousebot resolved
            src/A.java:3 — Race

            @thrillhousebot declined src/A.java:3 — wrong title
            By design.
            """,
            race));
    assertEquals(
        expected,
        ack(
            """
            @thrillhousebot resolved these:
            - src/A.java:3 — Race

            @thrillhousebot resolved src/A.java:3 — wrong title
            """,
            race));
  }

  @ParameterizedTest
  @ValueSource(strings = {"8-12", "8 - 12", "8..12", "8–12", "8—12"})
  void aRangeThatHoldsAFindingIsSaidToBeARange(String lines) {
    var naming = "@thrillhousebot resolved src/A.java:" + lines + " — SQL injection";
    var shown = lines.contains("-") && !lines.contains(" ") ? "8-12" : null;
    for (var closed : List.of(false, true)) {
      var ack =
          ack(
              naming,
              row("src/A.java", 10, "SQL injection", closed ? "resolved" : "open"),
              row("src/A.java", 13, "Leak", "resolved"),
              openRow("src/B.java", 20, "Race"));
      assertTrue(
          ack.contains(
              "The line number runs on, as in a range, so no finding is matched at:\n\n- `src/A.java:8"),
          ack);
      if (shown != null) {
        assertTrue(ack.contains("- `src/A.java:8-12`\n"), ack);
      }
      assertFalse(ack.contains("none at"), ack);
      assertFalse(ack.contains("src/A.java:13"), ack);
      assertEquals(
          closed, ack.contains("- `src/A.java:10` — SQL injection (fixed or cleared)"), ack);
      assertEquals(
          List.of(
              closed
                  ? "@thrillhousebot resolved `src/B.java:20` — Race"
                  : "@thrillhousebot resolved `src/A.java:10` — SQL injection"),
          directivesIn(ack));
    }
  }

  @Test
  void aNumberInATitleOrAfterTheLineIsNoRangeOfLines() {
    var row = openRow("src/A.java", 10, "SQL injection");
    assertTrue(
        ack("@thrillhousebot resolved src/A.java:8 — 12 call sites", row)
            .contains("but none at:\n\n- `src/A.java:8`"));
    assertTrue(
        ack("@thrillhousebot resolved src/A.java:8x — SQL injection", row)
            .contains("so no finding is matched at:\n\n- `src/A.java:8x`"));
    assertTrue(
        ack("@thrillhousebot resolved src/Z.java:8-12 — SQL injection", row)
            .contains("No finding is on record at:\n\n- `src/Z.java:8-12`"));
  }
}
