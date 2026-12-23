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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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

        Named by `path:line` but not by title, so not matched. The title on record:

        - `src/D1.java:20` — Declined one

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

        Named by `path:line` but not by title, so not matched. The title on record:

        - `src/R1.java:10` — Resolved one
        - `src/D1.java:20` — Declined one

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
        This comment names no open finding on record by both its `path:line` and title. Copy both from the summary comment.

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
  @ValueSource(
      strings = {
        FindingLedger.RESOLVED,
        FindingLedger.JUSTIFIED,
        FindingLedger.SUPERSEDED,
        FindingLedger.REPLACED
      })
  void listsNamedNonOpenFindingWithStoredStatusPerVerbWhenNoOpenFindingsExist(String status) {
    var rows = List.of(row("src/A.java", 10, "SQL injection", status));

    var resolvedAck =
        DirectiveFeedback.ack("@thrillhousebot resolved `src/A.java:10` — SQL injection", BOT, rows)
            .orElseThrow();
    assertEquals(
        """
        Named by a `resolved` directive, but no longer open on record:

        - `src/A.java:10` — SQL injection (`%s`)"""
            .formatted(status),
        resolvedAck);

    var declinedAck =
        DirectiveFeedback.ack(
                "@thrillhousebot declined `src/A.java:10` — SQL injection\nBy design.", BOT, rows)
            .orElseThrow();
    assertEquals(
        """
        Named by a `declined` directive, but no longer open on record:

        - `src/A.java:10` — SQL injection (`%s`)"""
            .formatted(status),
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
        Named by a `resolved` directive, but no longer open on record:

        - `src/R1.java:10` — Already fixed (`resolved`)

        Named by a `declined` directive, but no longer open on record:

        - `src/D1.java:20` — Already justified (`justified`)
        - `src/C1.java:30` — Conflicted closed (`superseded`)""",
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

        Named by `path:line` but not by title, so not matched. The title on record:

        - `src/Other.java:8` — Missing guard

        Named by a `resolved` directive, but no longer open on record:

        - `src/CR.java:15` — Closed resolved (`resolved`)

        Named by a `declined` directive, but no longer open on record:

        - `src/RemoteImages.java:42` — Single-line fenced code blocks (`resolved`)
        - `src/RemoteImages.java:22` — Fenced code blocks inside blockquotes (`justified`)

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void omitsCopyBothHintWhenOpenFindingsExistButOnlyNonOpenFindingMatches() {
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

        - `src/Closed.java:12` — Already fixed (`resolved`)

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

        - `src/Closed.java:12` — Already fixed (`resolved`)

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

        Named by `path:line` but not by title, so not matched. The title on record:

        - `src/A.java:22` — New fence title

        Named by a `resolved` directive, but no longer open on record:

        - `src/A.java:22` — Old item (`replaced`)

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

        - `src/A.java:10` — Foo (`resolved`)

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

        - `src/B.java:10` — Foo (`resolved`)

        Anything not matched stays open.""",
        differentLocatorAck);
  }

  @Test
  void returnsEmptyWhenOnlyNonOpenFindingsExistAndNoneAreNamedByPathLineAndTitle() {
    var rows =
        List.of(
            row("src/A.java", 10, "SQL injection", FindingLedger.RESOLVED),
            row("src/B.java", 20, "Null check", FindingLedger.SUPERSEDED));

    assertTrue(
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/Other.java:99` — Something else", BOT, rows)
            .isEmpty());
    assertTrue(
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/A.java:10` — paraphrased title", BOT, rows)
            .isEmpty());
    assertTrue(
        DirectiveFeedback.ack(
                "@thrillhousebot declined `src/Other.java:99` — Something else\n"
                    + "Mentions `src/A.java:10` — SQL injection only in the reason.",
                BOT,
                rows)
            .isEmpty());
    assertTrue(
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/A.java:10` — SQL injection", BOT, List.of())
            .isEmpty());
  }

  @Test
  void ignoresNonOpenFindingsWithMissingFileBlankTitleOrBlankStatus() {
    var rows =
        List.of(
            row(null, 10, "SQL injection", FindingLedger.RESOLVED),
            row("src/A.java", 10, null, FindingLedger.RESOLVED),
            row("src/A.java", 10, "   ", FindingLedger.JUSTIFIED),
            row("src/A.java", 10, "SQL injection", null),
            row("src/A.java", 10, "SQL injection", "   "));

    assertTrue(
        DirectiveFeedback.ack("@thrillhousebot resolved `src/A.java:10` — SQL injection", BOT, rows)
            .isEmpty());
  }

  @Test
  void sharedPostedLocatorsAreExcludedFromNonOpenGroupToo() {
    var twoClosed =
        List.of(
            row("src/a\u200Bb.java", 10, "SQL injection", FindingLedger.RESOLVED),
            row("src/ab.java", 10, "SQL injection", FindingLedger.JUSTIFIED));
    assertTrue(
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/ab.java:10` — SQL injection", BOT, twoClosed)
            .isEmpty());

    var openAndClosedShared =
        List.of(
            openRow("src/a\u200Bb.java", 10, "SQL injection"),
            row("src/ab.java", 10, "SQL injection", FindingLedger.RESOLVED));
    var ack =
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/ab.java:10` — SQL injection",
                BOT,
                openAndClosedShared)
            .orElseThrow();
    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title. Copy both from the summary comment.

        Anything not matched stays open.""",
        ack);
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
        resolvedAck.startsWith("Named by a `resolved` directive, but no longer open on record:"),
        resolvedAck);
    assertTrue(resolvedAck.contains("- `src/A.java:100` — Finding 0. (`resolved`)"), resolvedAck);
    assertTrue(resolvedAck.contains("- `src/A.java:119` — Finding 19. (`resolved`)"), resolvedAck);
    assertFalse(resolvedAck.contains("Finding 20."), resolvedAck);
    assertTrue(resolvedAck.endsWith("\n- and 2 more"), resolvedAck);

    var declinedAck = DirectiveFeedback.ack(declinedComment.toString(), BOT, rows).orElseThrow();
    assertTrue(
        declinedAck.startsWith("Named by a `declined` directive, but no longer open on record:"),
        declinedAck);
    assertTrue(declinedAck.contains("- `src/A.java:100` — Finding 0. (`resolved`)"), declinedAck);
    assertTrue(declinedAck.contains("- `src/A.java:119` — Finding 19. (`resolved`)"), declinedAck);
    assertFalse(declinedAck.contains("Finding 20."), declinedAck);
    assertTrue(declinedAck.endsWith("\n- and 2 more"), declinedAck);
  }
}
