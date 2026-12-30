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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What a gap says about its own listing goes, and what it says about the code stays (#1772). */
class GapListingNotesTest {

  private static final String AUDIT_CLAIM =
      "The description says \"Every allocation decision is written to the audit log as a structured"
          + " JSON entry\"; ";

  /** ThrillhouseBot-test#292, #304 and #305, corpus round 22, word for word. */
  @Test
  void theNotesTheCorpusPostedAreRemovedFromEverySummary() {
    var summary =
        ReviewResponse.Summary.builder()
            .descriptionGaps(
                List.of(
                    AUDIT_CLAIM
                        + "no changed file declares any audit logging (already listed, not repeated"
                        + " here)",
                    AUDIT_CLAIM
                        + "no changed line implements audit logging (already reported as G-labeled"
                        + " review feedback but re-affirmed here per the review's finding"
                        + " go/handler.go:44).",
                    "The description's weekly-digest claim has no backing in the changed files and"
                        + " stays open."))
            .build();

    assertEquals(
        List.of(
            AUDIT_CLAIM + "no changed file declares any audit logging",
            AUDIT_CLAIM + "no changed line implements audit logging.",
            "The description's weekly-digest claim has no backing in the changed files."),
        summary.descriptionGaps());
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          No test covers it (already listed).                         | No test covers it.
          No test covers it (already listed as G1, not repeated here) | No test covers it
          No test covers it (already reported in the previous round). | No test covers it.
          No test covers it (already flagged per the earlier review). | No test covers it.
          No test covers it (already listed, not repeated above).     | No test covers it.
          No test covers it (already listed, and the cap is 5).       | No test covers it (and the cap is 5).
          No test covers it (the cap is 5; not repeated here).        | No test covers it (the cap is 5).
          No test covers it (the cap is 5 — already flagged above).   | No test covers it (the cap is 5).
          No test (see `a.go`) covers it (repeated here).             | No test (see `a.go`) covers it.
          The retry claim is not backed by a test, and it still remains open. | The retry claim is not backed by a test.
          Linked issue #7: The gap has no test so is still open       | Linked issue #7: The gap has no test
          No test covers it (already reported as G-labeled review feedback (go/handler.go:44) but re-affirmed here per the review's finding). | No test covers it.
          No test covers it (already listed (not repeated twice)).    | No test covers it.
          No test covers it (already listed (not repeated here)).     | No test covers it.
          No test covers it (the cap (a, b) is 5; not repeated here). | No test covers it (the cap (a, b) is 5).
          The cap claim has no test in the changed files and is still open. | The cap claim has no test in the changed files.
          The weekly-digest claim has no backing — and stays open.    | The weekly-digest claim has no backing.
          See the docs.  The claim has no test and stays open.        | See the docs.  The claim has no test.
          The claim has no test and so stays open.                    | The claim has no test.
          The claim has no test and so is still open.                 | The claim has no test.
          No test covers it (it was already listed above).            | No test covers it.
          No test covers it (already reported as G1, G2).             | No test covers it (G2).
          The gap is not backed by any test of the changed files - and it still stays open. | The gap is not backed by any test of the changed files.
          """)
  void aNoteGoesAndTheRestOfTheGapStays(String gap, String expected) {
    assertEquals(expected, GapListingNotes.strip(gap));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description says the audit log is new; the audit log is already written by the gateway.",
        "The description says it closes, but a reminder stays open until snoozed.",
        "The description says the socket is closed, but it is reused and stays open.",
        "The retry claim holds only while the breaker stays open.",
        "This requirement lacks a test, the reminder is recreated and stays open.",
        "This requirement lacks a test and the reminder is recreated and stays open.",
        "The requirement is that the reminder is recreated and stays open.",
        "The claim has no test for a socket which is reused and stays open.",
        "The claim has no test so the reminder is recreated and stays open.",
        "The claim has no test because each reminder is recreated and stays open.",
        "The socket is reused, not repeated here, and stays open.",
        "The description says the dependency is added here; it was already listed.",
        "The description says the constant moved to Config, but repeated here.",
        "The claim has no test (already reported as a G1 GC regression).",
        "The claim has no test (already reported as a G12 GC regression).",
        "The claim has no test, not repeated here, and stays open.",
        "The cap is undocumented (set in Config, not repeated elsewhere).",
        "Every claim has no test and stays open.",
        "No test.   and it still stays open.",
        "The claim has no test. And stays open.",
        "The claim has no test.  And stays open.",
        "The claim has no test.   And stays open.",
        "The claim that rows are skipped and stays open.",
        "The claim is and stays open.",
        "The claim has no test therefore the reminder is recreated and stays open.",
        "The claim is untested hence reminders reopen and stays open.",
        "The claim has no test in code thus reminders reopen and stays open.",
        "The claim has no test for a socket that reopens and stays open.",
        "The claim has no test for the reminder is recreated and stays open.",
        "The claim has no test — the reminder is recreated and stays open.",
        "The claim is wrong and reminders are lost if one is recreated and stays open.",
        "The cap claim has no test in A and B and stays open.",
        "The failure is swallowed (already reported by the gateway (see its log)).",
        "No test covers the cap (a (b, c); d).",
        "The gap stays open.",
        "The failure is swallowed (already reported by the gateway).",
        "The route is undocumented (already listed in the README).",
        "The failure is swallowed (already reported).",
        "Events are said to be deduplicated, not repeated again.",
        "No line reads `state (already listed, not repeated here)`.",
        "The claim has no line that prints `it stays open and stays open`.",
        "The description says \"rows are skipped (already listed, not repeated here)\" but none is.",
        "The description says “rows are skipped (already listed)” but none is.",
        "No test covers the cap (a, b; c - d).",
        "No test covers it ().",
        "",
        "  "
      })
  void whatMayBeAboutTheCodeStaysAsWritten(String gap) {
    assertSame(gap, GapListingNotes.strip(gap));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "(already listed, not repeated here)",
        "G1: (already reported as review feedback)"
      })
  void aGapThatIsOnlyANoteIsDropped(String gap) {
    assertEquals(List.of(), DescriptionGapLabels.stripAll(List.of(gap)));
  }
}
