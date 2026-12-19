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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import java.util.List;
import org.junit.jupiter.api.Test;

class DirectiveFeedbackTest {

  private static final BotIdentity BOT = BotIdentity.from(null);

  private static FindingLedger.Row openRow(String file, int line, String title) {
    return new FindingLedger.Row(
        file + ":" + line + ":" + title,
        new FindingLedger.Subject(file, line, "medium", "high", title, null),
        null,
        null,
        new FindingLedger.Status(FindingLedger.OPEN, null, null),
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
}
