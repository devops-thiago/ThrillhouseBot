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

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DirectiveFeedbackTest {

  private static FindingLedger.Row row(String file, int line, String title, String status) {
    return new FindingLedger.Row(
        file + ":" + line + ":" + title + ":" + status,
        new FindingLedger.Subject(file, line, "medium", "high", title, null),
        null,
        null,
        new FindingLedger.Status(status, null, null),
        null);
  }

  @Test
  void matchedOpenAndLocatorOnlyFormatsStayUnchanged() {
    var rows =
        List.of(
            row("src/A.java", 10, "SQL injection", FindingLedger.OPEN),
            row("src/B.java", 20, "Null check", FindingLedger.OPEN));

    var resolvedAck =
        DirectiveFeedback.ack(
                """
                @thrillhousebot resolved `src/A.java:10` — SQL injection
                @thrillhousebot resolved `src/B.java:20` — wrong title
                """,
                true,
                rows)
            .orElseThrow();
    assertEquals(
        """
        The next review will close these, named by `path:line` and title:

        - `src/A.java:10` — SQL injection

        Named by `path:line` but not by title, so not matched. The title on record:

        - `src/B.java:20` — Null check

        Anything not matched stays open.""",
        resolvedAck);

    var declinedAck =
        DirectiveFeedback.ack(
                "@thrillhousebot declined `src/A.java:10` — SQL injection\nAllow-listed.",
                false,
                rows)
            .orElseThrow();
    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/A.java:10` — SQL injection

        Anything not matched stays open.""",
        declinedAck);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        FindingLedger.RESOLVED,
        FindingLedger.JUSTIFIED,
        FindingLedger.SUPERSEDED,
        FindingLedger.REPLACED
      })
  void listsNamedNonOpenFindingWithStoredStatusWhenNoOpenFindingsExist(String status) {
    var rows = List.of(row("src/A.java", 10, "SQL injection", status));

    var ack =
        DirectiveFeedback.ack(
                "@thrillhousebot declined `src/A.java:10` — SQL injection\nBy design.", false, rows)
            .orElseThrow();

    assertEquals(
        """
        Named by `path:line` and title, but no longer open on record:

        - `src/A.java:10` — SQL injection (`%s`)"""
            .formatted(status),
        ack);
  }

  @Test
  void listsNonOpenFindingsAlongsideMatchedOpenAndLocatorOnlyFindings() {
    var rows =
        List.of(
            row("src/RemoteImages.java", 22, "Fence pattern asymmetry", FindingLedger.OPEN),
            row("src/Other.java", 8, "Missing guard", FindingLedger.OPEN),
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
        @thrillhousebot declined `src/RemoteImages.java:42` - Single-line fenced code blocks
        Reason 1.
        @thrillhousebot declined `src/RemoteImages.java:22` - Fenced code blocks inside blockquotes
        Reason 2.
        @thrillhousebot declined `src/RemoteImages.java:22` - Fence pattern asymmetry
        Reason 3.
        @thrillhousebot declined `src/Other.java:8` - paraphrased title
        Reason 4.
        """;

    var ack = DirectiveFeedback.ack(body, false, rows).orElseThrow();

    assertEquals(
        """
        The next review will record these as declined, checking each reason against the reviewed code:

        - `src/RemoteImages.java:22` — Fence pattern asymmetry

        Named by `path:line` but not by title, so not matched. The title on record:

        - `src/Other.java:8` — Missing guard

        Named by `path:line` and title, but no longer open on record:

        - `src/RemoteImages.java:42` — Single-line fenced code blocks (`resolved`)
        - `src/RemoteImages.java:22` — Fenced code blocks inside blockquotes (`justified`)

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void omitsCopyBothHintWhenOpenFindingsExistButOnlyNonOpenFindingMatches() {
    var rows =
        List.of(
            row("src/Open.java", 5, "Still open", FindingLedger.OPEN),
            row("src/Closed.java", 12, "Already fixed", FindingLedger.RESOLVED));

    var ack =
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/Closed.java:12` — Already fixed", true, rows)
            .orElseThrow();

    assertEquals(
        """
        This comment names no open finding on record by both its `path:line` and title.

        Named by `path:line` and title, but no longer open on record:

        - `src/Closed.java:12` — Already fixed (`resolved`)

        Anything not matched stays open.""",
        ack);
  }

  @Test
  void matchingNonOpenFindingOnSameLocatorDoesNotReportSiblingOpenFindingAsLocatorOnly() {
    var rows =
        List.of(
            row("src/A.java", 22, "Open finding", FindingLedger.OPEN),
            row("src/A.java", 22, "Closed finding", FindingLedger.RESOLVED));

    var ack =
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/A.java:22` — Closed finding", true, rows)
            .orElseThrow();

    assertFalse(ack.contains("The title on record:"), ack);
    assertTrue(ack.contains("- `src/A.java:22` — Closed finding (`resolved`)"), ack);
  }

  @Test
  void returnsEmptyWhenOnlyNonOpenFindingsExistAndNoneAreNamedByPathLineAndTitle() {
    var rows =
        List.of(
            row("src/A.java", 10, "SQL injection", FindingLedger.RESOLVED),
            row("src/B.java", 20, "Null check", FindingLedger.SUPERSEDED));

    assertTrue(
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/Other.java:99` — Something else", true, rows)
            .isEmpty());
    assertTrue(
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/A.java:10` — paraphrased title", true, rows)
            .isEmpty());
    assertTrue(
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/A.java:10` — SQL injection", true, List.of())
            .isEmpty());
  }

  @Test
  void ignoresNonOpenFindingsWithMissingFileOrBlankTitle() {
    var rows =
        List.of(
            row(null, 10, "SQL injection", FindingLedger.RESOLVED),
            row("src/A.java", 10, null, FindingLedger.RESOLVED),
            row("src/A.java", 10, "   ", FindingLedger.JUSTIFIED));

    assertTrue(
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/A.java:10` — SQL injection", true, rows)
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
                "@thrillhousebot resolved `src/ab.java:10` — SQL injection", true, twoClosed)
            .isEmpty());

    var openAndClosedShared =
        List.of(
            row("src/a\u200Bb.java", 10, "SQL injection", FindingLedger.OPEN),
            row("src/ab.java", 10, "SQL injection", FindingLedger.RESOLVED));
    var ack =
        DirectiveFeedback.ack(
                "@thrillhousebot resolved `src/ab.java:10` — SQL injection",
                true,
                openAndClosedShared)
            .orElseThrow();
    assertTrue(ack.startsWith("This comment names no open finding on record"), ack);
    assertFalse(ack.contains("no longer open on record"), ack);
  }

  @Test
  void rollsUpNonOpenFindingsBeyondMaxListed() {
    var rows = new ArrayList<FindingLedger.Row>();
    var comment = new StringBuilder("@thrillhousebot resolved");
    for (var i = 0; i < DirectiveFeedback.MAX_LISTED + 2; i++) {
      rows.add(row("src/A.java", 100 + i, "Finding " + i + ".", FindingLedger.RESOLVED));
      comment.append("\nsrc/A.java:").append(100 + i).append(" — Finding ").append(i).append('.');
    }

    var ack = DirectiveFeedback.ack(comment.toString(), true, rows).orElseThrow();

    assertTrue(
        ack.startsWith("Named by `path:line` and title, but no longer open on record:"), ack);
    assertTrue(ack.contains("- `src/A.java:100` — Finding 0. (`resolved`)"), ack);
    assertTrue(ack.contains("- `src/A.java:119` — Finding 19. (`resolved`)"), ack);
    assertFalse(ack.contains("Finding 20."), ack);
    assertTrue(ack.endsWith("\n- and 2 more"), ack);
  }
}
