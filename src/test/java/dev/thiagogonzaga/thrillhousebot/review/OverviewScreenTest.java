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

import static dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage.ENGLISH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.UnaryOperator;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Checking the summary call's overview against the change it describes (#964). */
class OverviewScreenTest {

  private static final List<FileDiff> FILES =
      List.of(
          FileDiff.builder("src/main/java/dev/acme/SecretScanner.java")
              .status("added")
              .additions(9)
              .changes(9)
              .patch("+class S {}")
              .build(),
          FileDiff.builder("react/src/Dashboard.tsx")
              .status("added")
              .additions(5)
              .changes(5)
              .patch("+export function D() {}")
              .build(),
          FileDiff.builder("docs/CONFIG-REACT.md")
              .status("added")
              .additions(4)
              .changes(4)
              .patch("+| VITE_API_URL | url |\n+| VITE_PAGE_SIZE | 50 |")
              .build(),
          FileDiff.builder("react/src/main.tsx")
              .status("added")
              .additions(3)
              .changes(3)
              .patch("+render()")
              .build(),
          FileDiff.builder("img/logo.png").status("added").build());

  private static ReviewResponse.Summary summary(
      String purpose, List<ReviewResponse.FileSummary> files) {
    return ReviewResponse.Summary.builder()
        .totalFindings(1)
        .high(1)
        .overallAssessment("ok")
        .prPurpose(purpose)
        .fileSummaries(files)
        .build();
  }

  private static ReviewResponse.FileSummary row(String path, String text) {
    return new ReviewResponse.FileSummary(path, text);
  }

  @Test
  void aNearMissPathIsMappedAndAPlaceholderIsDropped() {
    // devops-thiago/ThrillhouseBot#966: one junk entry with a misspelled path and the text
    // "placeholder" blanked every row.
    var screened =
        OverviewScreen.screen(
            summary(
                "p",
                List.of(
                    row("src/main/java/dev/thiagosonzaga-placeholder/SecretScanner.java", "scans"),
                    row("src/Dashboard.tsx", "renders the dashboard"),
                    row("react/src/main.tsx", "placeholder"))),
            FILES,
            "",
            PurposeCuts.logged(),
            ENGLISH);

    assertEquals(
        List.of(
            row("src/main/java/dev/acme/SecretScanner.java", "scans"),
            row("react/src/Dashboard.tsx", "renders the dashboard")),
        screened.fileSummaries());
  }

  @Test
  void aPaddedExactPathStillWinsOverANearMiss() {
    var screened =
        OverviewScreen.screen(
            summary(
                "p",
                List.of(
                    row("src/Dashboard.tsx", "a near miss"),
                    row("  react/src/Dashboard.tsx ", "the exact one"))),
            FILES,
            "",
            PurposeCuts.logged(),
            ENGLISH);

    assertEquals(
        List.of(row("react/src/Dashboard.tsx", "the exact one")), screened.fileSummaries());
  }

  @Test
  void anEntryNamingTheFileExactlyWinsOverANearMiss() {
    var screened =
        OverviewScreen.screen(
            summary(
                "p",
                List.of(
                    row("src/Dashboard.tsx", "a near miss"),
                    row("react/src/Dashboard.tsx", "the exact one"))),
            FILES,
            "",
            PurposeCuts.logged(),
            ENGLISH);

    assertEquals(
        List.of(row("react/src/Dashboard.tsx", "the exact one")), screened.fileSummaries());
  }

  @ParameterizedTest
  @ValueSource(strings = {"placeholder", "TODO", "n/a", "…", "-", "  ", "Summary.", "TBD"})
  void placeholderTextIsNotASummary(String text) {
    assertEquals("", OverviewScreen.screenedText(text, "+x", ""));
  }

  @Test
  void findingsTalkIsCutFromARow() {
    // react #177: the main.tsx row said it "hosts the two confirmed findings"; kotlin #192: "no
    // findings in this batch" with six open.
    assertEquals(
        "Entry point that renders the dashboard",
        OverviewScreen.screenedText(
            "Entry point that renders the dashboard; hosts the two confirmed findings", "+x", ""));
    assertEquals("", OverviewScreen.screenedText("No findings in this batch", "+x", ""));
    assertTrue(OverviewScreen.talksAboutFindings("Findings for this batch are posted inline"));
    // A batch-processing file's role names "this batch" without the review's findings.
    assertEquals(
        "Processes this batch of rows before the next one is read",
        OverviewScreen.screenedText(
            "Processes this batch of rows before the next one is read", "+x", ""));
    // A leading separator leaves an empty token before "findings": it is not a count.
    assertEquals(
        "(findings) parser for the dashboard",
        OverviewScreen.screenedText("(findings) parser for the dashboard", "+x", ""));
    assertEquals("", OverviewScreen.screenedText("Holds 3 findings", "+x", ""));
    // A file about findings is still described.
    assertEquals(
        "Refines findings before they are posted",
        OverviewScreen.screenedText("Refines findings before they are posted", "+x", ""));
  }

  @Test
  void onlyThePartNamingAnInventedSettingIsCut() {
    var patch = "+| VITE_API_URL | url |";

    assertEquals(
        "Documents the API URL",
        OverviewScreen.screenedText(
            "Documents the API URL, and caps pages at VITE_PAGE_LIMIT", patch, ""));
    assertEquals(
        "Documents VITE_API_URL",
        OverviewScreen.screenedText("Documents VITE_API_URL and MAX_PER_ZONE", patch, ""));
  }

  @Test
  void aSettingTheFilesPatchDoesNotHoldIsCut() {
    var patch = "+| VITE_API_URL | url |\n+| VITE_PAGE_SIZE | 50 |";

    assertEquals(
        "Documents VITE_API_URL",
        OverviewScreen.screenedText("Documents VITE_API_URL; adds MAX_PER_ZONE", patch, ""));
    assertEquals("", OverviewScreen.screenedText("Documents MAX_PER_ZONE and currency", patch, ""));
    // No patch to read: nothing is judged.
    assertEquals(
        "Logo for MAX_PER_ZONE", OverviewScreen.screenedText("Logo for MAX_PER_ZONE", "", ""));
    assertEquals(
        "Logo for MAX_PER_ZONE", OverviewScreen.screenedText("Logo for MAX_PER_ZONE", null, ""));
  }

  @Test
  void aSettingAFindingOrThePrTextNamesIsNotInvented() {
    // A finding can quote a constant on a line the patch does not show.
    var patch = "+| VITE_API_URL | url |";

    assertEquals(
        "Documents MAX_PER_ZONE",
        OverviewScreen.screenedText(
            "Documents MAX_PER_ZONE", patch, "Finding: MAX_PER_ZONE is never enforced"));
  }

  @Test
  void aClauseSayingTheFileLacksASettingKeepsIt() {
    // java #293 (#1206): CONFIG-JAVA.md leaves BLOODBANK_PORT out, which is the point; in R2 no
    // finding of that round named it.
    var patch = "+| `BLOODBANK_SITES` | sites |\n+| `BLOODBANK_WARN_WINDOW` | window |";
    var r1 =
        "Configuration documentation; omits unit/type for BLOODBANK_WARN_WINDOW, comma-list"
            + " semantics for BLOODBANK_SITES, and the BLOODBANK_PORT row entirely.";
    var r2 =
        "Documents BLOODBANK_SITES and BLOODBANK_WARN_WINDOW; prior findings flag omitted units,"
            + " separators and the missing BLOODBANK_PORT row.";

    assertEquals(r1, OverviewScreen.screenedText(r1, patch, ""));
    assertEquals(r2, OverviewScreen.screenedText(r2, patch, ""));
    assertEquals(
        "Documents BLOODBANK_SITES; lacks a BLOODBANK_PORT row",
        OverviewScreen.screenedText(
            "Documents BLOODBANK_SITES; lacks a BLOODBANK_PORT row", patch, ""));
    // Without a word saying something is left out, the invented setting is still cut.
    assertEquals(
        "Documents BLOODBANK_SITES.",
        OverviewScreen.screenedText(
            "Documents BLOODBANK_SITES; adds the BLOODBANK_PORT row.", patch, ""));
  }

  @Test
  void emptyClausesAreDroppedAndAnExactPathKeepsItsScreenedText() {
    assertEquals("one; two", OverviewScreen.screenedText("one;; two;", "+x", ""));
    var screened =
        OverviewScreen.screen(
            summary(
                "p",
                List.of(row("react/src/main.tsx", "Renders it; hosts the two confirmed findings"))),
            FILES,
            null,
            PurposeCuts.logged(),
            ENGLISH);

    assertEquals(List.of(row("react/src/main.tsx", "Renders it")), screened.fileSummaries());
  }

  @Test
  void onlyThePurposeChangingStillYieldsANewSummary() {
    var clean =
        summary("Adds it (THRILLHOUSEBOT-9). Done.", List.of(row("react/src/main.tsx", "renders")));

    var screened = OverviewScreen.screen(clean, FILES, "", PurposeCuts.logged(), ENGLISH);

    assertEquals("Done.", screened.prPurpose());
    assertEquals(clean.fileSummaries(), screened.fileSummaries());
  }

  @Test
  void thePurposeLosesItsFindingCountSentenceFromPr1315() {
    var answer =
        summary(
            "Adds a retry to the uploader. One medium finding remains.",
            List.of(row("react/src/main.tsx", "renders")));

    var screened = OverviewScreen.screen(answer, FILES, "", PurposeCuts.logged(), ENGLISH);

    assertEquals("Adds a retry to the uploader.", screened.prPurpose());
    assertEquals("ok", screened.overallAssessment());
  }

  @Test
  void onlyTheAssessmentChangingStillYieldsANewSummary() {
    var answer =
        ReviewResponse.Summary.builder()
            .totalFindings(1)
            .high(1)
            .overallAssessment("Solid. It is +555 lines across 6 directories.")
            .prPurpose("Adds a retry.")
            .fileSummaries(List.of(row("react/src/main.tsx", "renders")))
            .build();

    var screened = OverviewScreen.screen(answer, FILES, "", PurposeCuts.logged(), ENGLISH);

    assertEquals("Solid.", screened.overallAssessment());
    assertEquals("Adds a retry.", screened.prPurpose());
  }

  @Test
  void findingsTalkAfterASentenceEndIsCutLikeAfterASemicolon() {
    assertEquals(
        "Renders the table.",
        OverviewScreen.screenedText("Renders the table. Hosts two findings.", "+x", ""));
    assertEquals(
        "Renders the table. Parses rows.",
        OverviewScreen.screenedText(
            "Renders the table; hosts two findings. Parses rows.", "+x", ""));
    // A first sentence of findings talk is the row's role: the summary goes.
    assertEquals(
        "", OverviewScreen.screenedText("Hosts two findings. Renders the table.", "+x", ""));
    // A later sentence the cut empties goes without a trace.
    assertEquals(
        "Renders it.",
        OverviewScreen.screenedText("Renders it. TBD, hosts two findings.", "+x", ""));
    // A placeholder sentence is skipped, not taken for the role.
    assertEquals(
        "Renders the table.", OverviewScreen.screenedText("TBD. Renders the table.", "+x", ""));
  }

  @Test
  void aPlaceholderClauseIsDroppedFromARow() {
    assertEquals(
        "renders the dashboard",
        OverviewScreen.screenedText("TBD; renders the dashboard", "+x", ""));
    assertEquals(
        "renders the dashboard",
        OverviewScreen.screenedText("renders the dashboard; n/a", "+x", ""));
    // Nothing but placeholder clauses is no summary.
    assertEquals("", OverviewScreen.screenedText("TBD; n/a", "+x", ""));
  }

  @Test
  void anAbbreviationDoesNotEndTheSentenceItsTicketKeyIsIn() {
    var purpose = "Adjusts limits, e.g. THRILLHOUSEBOT-100. Keeps the rest, i.e. the defaults.";

    assertEquals(
        "Keeps the rest, i.e. the defaults.",
        OverviewScreen.withoutInventedTickets(purpose, "Title: limits", PurposeCuts.Sink.NONE));
    assertEquals(
        "Adjusts limits, E.G. ABCD-1, vs. EFGH-2. Ships it.",
        OverviewScreen.withoutInventedTickets(
            "Adjusts limits, E.G. ABCD-1, vs. EFGH-2. Ships it.",
            "ABCD-1 EFGH-2",
            PurposeCuts.Sink.NONE));
  }

  @Test
  void sentencesSplitAtEveryEndButAMidSentenceAbbreviation() {
    assertEquals(
        List.of("One, e.g.\nthis.", "Two vs. three, etc. and so on.", "Four etc.", "Five!"),
        OverviewScreen.sentences(
            "  One, e.g.\nthis. Two vs. three, etc. and so on. Four etc. Five!  "));
  }

  @Test
  void anAbbreviationBeforeALowerCaseWordOrANameDoesNotEndTheSentence() {
    assertEquals(
        List.of(
            "Adds approx. ten retries, as Dr. Smith and Mr. Jones asked in No. 5 of Fig. 2.",
            "Ships Acme Inc. tooling.",
            "Fixes the API.",
            "Done."),
        OverviewScreen.sentences(
            "Adds approx. ten retries, as Dr. Smith and Mr. Jones asked in No. 5 of Fig. 2. Ships"
                + " Acme Inc. tooling. Fixes the API. Done."));
  }

  @Test
  void aCapitalisedWordEndingASentenceIsNotTakenForATitle() {
    assertEquals(
        List.of(
            "Runs the dev server via Vite.",
            "Tracks ABCD-1.",
            "Uses Java.",
            "No.",
            "Then it ships."),
        OverviewScreen.sentences(
            "Runs the dev server via Vite. Tracks ABCD-1. Uses Java. No. Then it ships."));
    assertEquals(
        "Runs the dev server via Vite.",
        OverviewScreen.withoutInventedTickets(
            "Runs the dev server via Vite. Tracks ABCD-1.",
            "Title: dev server",
            PurposeCuts.Sink.NONE));
  }

  @Test
  void anAbbreviationAfterPunctuationIsStillRecognised() {
    assertEquals(
        List.of("Adds retries (e.g. Backoff) as (Dr. Smith) asked, —approx. ten of them.", "Done."),
        OverviewScreen.sentences(
            "Adds retries (e.g. Backoff) as (Dr. Smith) asked, —approx. ten of them. Done."));
  }

  @Test
  void anInitialismDoesNotEndTheSentence() {
    assertEquals(
        List.of("Bills U.S. Customers at 9 A.M. Eastern time.", "Done."),
        OverviewScreen.sentences("Bills U.S. Customers at 9 A.M. Eastern time. Done."));
  }

  @Test
  void aSentenceEndingInEtcIsSplitBeforeACapital() {
    assertEquals(
        "Lists the parsers, codecs, etc.",
        OverviewScreen.withoutInventedTickets(
            "Lists the parsers, codecs, etc. Adds ABCD-2 for the rotator.",
            "Title: parsers",
            PurposeCuts.Sink.NONE));
    // Followed by lower case, "etc." stays inside its sentence.
    assertEquals(
        "",
        OverviewScreen.withoutInventedTickets(
            "Lists parsers, etc. and adds ABCD-2 for the rotator.",
            "Title: parsers",
            PurposeCuts.Sink.NONE));
  }

  @Test
  void aKeyTheMaterialWritesWithoutItsHyphenIsKnown() {
    assertEquals(
        "Hashes with BLAKE3-256 for the cache. Uses WHIRL-512.",
        OverviewScreen.withoutInventedTickets(
            "Hashes with BLAKE3-256 for the cache. Uses WHIRL-512. Fixes ABCD-9.",
            "Title: cache\nWHIRL512 digests",
            PurposeCuts.Sink.NONE));
    // Material that repeats its words, as every real PR text does, is read as well.
    assertEquals(
        "Uses WHIRL-512.",
        OverviewScreen.withoutInventedTickets(
            "Uses WHIRL-512.",
            "Title: the cache\nThe cache keeps the WHIRL512 digests of the cache",
            PurposeCuts.Sink.NONE));
    // Pieced together across two words of the material, it is not held.
    assertEquals(
        "",
        OverviewScreen.withoutInventedTickets(
            "Fixes ABCD-9.", "Title: steps\nRun ABCD 9 times", PurposeCuts.Sink.NONE));
  }

  @Test
  void aKeyWrittenInAnyCaseIsJudged() {
    // The material names JIRA-7 and nothing else, so the sentence holding another key goes.
    var material = "Title: ship\nCloses JIRA-7";
    var keptSentences =
        "Ships it. Fixes jira-7. Speaks Http-2 and soap-1.2. Runs on Java-17. Ships Phase-2.";

    // A key beside a tracker cue ("Fixes ticket", "Closes") is judged; it is not in the material.
    assertEquals(
        "Ships it.",
        OverviewScreen.withoutInventedTickets(
            "Ships it. Fixes ticket abcd-12. Closes Proj-7.", material, PurposeCuts.Sink.NONE));
    // A closing verb elsewhere in the sentence does not make a compound a key.
    var compounds = "Fixes the phase-2 layout bug. Closes the stage-1 gap.";
    assertEquals(
        compounds,
        OverviewScreen.withoutInventedTickets(compounds, material, PurposeCuts.Sink.NONE));
    // A key the material holds in another case is kept, as are words without a tracker cue.
    assertEquals(
        keptSentences,
        OverviewScreen.withoutInventedTickets(keptSentences, material, PurposeCuts.Sink.NONE));
  }

  @Test
  void aLowerCaseKeyNeedsATrackerCue() {
    // Ordinary hyphenated words stay.
    var plain =
        "Adds python-3 support. Runs phase-2 of the migration. Speeds the stage-1 build."
            + " level-3 headings render too.";
    assertEquals(
        plain, OverviewScreen.withoutInventedTickets(plain, "Title: build", PurposeCuts.Sink.NONE));
    assertEquals(
        "abcd-12 builds first.",
        OverviewScreen.withoutInventedTickets("abcd-12 builds first.", "", PurposeCuts.Sink.NONE));
    // A tracker word, a leading #, or the prefix in capitals elsewhere makes one a key.
    assertEquals(
        "Ships it.",
        OverviewScreen.withoutInventedTickets(
            "Ships it. Fixes ticket abcd-12. Lands #wxyz-3. Also proj-9, as in PROJ-1.",
            "Title: ship\nPROJ-1",
            PurposeCuts.Sink.NONE));
  }

  @Test
  void aStandardsBodyCodeIsNotTakenForAnInventedTicket() {
    var purpose =
        "Follows ISO-8601 dates. Implements RFC-7231. Fixes CVE-2024-1234. Verifies payloads with"
            + " HMAC-256. Packs with ZSTD-1. Meets NIST-800 and OWASP-10. Fixes ABCD-9.";

    assertEquals(
        "Follows ISO-8601 dates. Implements RFC-7231. Fixes CVE-2024-1234. Verifies payloads with"
            + " HMAC-256. Packs with ZSTD-1. Meets NIST-800 and OWASP-10.",
        OverviewScreen.withoutInventedTickets(purpose, "Title: dates", PurposeCuts.Sink.NONE));
  }

  @Test
  void aKeyOpeningItsSentenceIsJudgedWithOrWithoutPunctuationBeforeIt() {
    assertEquals(
        "Ships it. (abcd-12) lands too. — proj-7 lands too.",
        OverviewScreen.withoutInventedTickets(
            "Ships it. (abcd-12) lands too. — proj-7 lands too.",
            "Title: ship",
            PurposeCuts.Sink.NONE));
    assertEquals(
        "Ships it.",
        OverviewScreen.withoutInventedTickets(
            "Ships it. (ABCD-12) lands too.", "Title: ship", PurposeCuts.Sink.NONE));
    assertEquals(
        "",
        OverviewScreen.withoutInventedTickets(
            "ABCD-12 lands too.", "Title: ship", PurposeCuts.Sink.NONE));
  }

  @Test
  void aStandardsCodeIsNotTakenForAnInventedTicket() {
    var purpose =
        "Returns HTTP-404 for unknown routes. Adds FIPS-140 validation. Speaks HTTP-2 and"
            + " OAUTH-2. Adds SAML-2.0 and SAML-2 logins over SOAP-1.2. Hashes with SHAKE-256 and"
            + " BASE-32. Fixes ABCD-9.";

    assertEquals(
        "Returns HTTP-404 for unknown routes. Adds FIPS-140 validation. Speaks HTTP-2 and OAUTH-2."
            + " Adds SAML-2.0 and SAML-2 logins over SOAP-1.2. Hashes with SHAKE-256 and BASE-32.",
        OverviewScreen.withoutInventedTickets(
            purpose, "Title: routes\nReturns 404", PurposeCuts.Sink.NONE));
  }

  @Test
  void anInventedTicketKeyTakesItsSentenceOut() {
    // c #205 round 2: "THRILLHOUSEBOT-122" appears nowhere in the PR or its issues.
    var purpose =
        "Adds a C log rotator (THRILLHOUSEBOT-122). It ships a Makefile. Fixes JIRA-7 and uses"
            + " SHA-256.";

    assertEquals(
        "It ships a Makefile. Fixes JIRA-7 and uses SHA-256.",
        OverviewScreen.withoutInventedTickets(
            purpose, "Title: rotator\nCloses jira-7", PurposeCuts.Sink.NONE));
    assertEquals(
        "No key here.",
        OverviewScreen.withoutInventedTickets("No key here.", "", PurposeCuts.Sink.NONE));
    assertNull(OverviewScreen.withoutInventedTickets(null, "", PurposeCuts.Sink.NONE));
    // Every key of a sentence must be known; the first unknown one takes it out.
    assertEquals(
        "Known.",
        OverviewScreen.withoutInventedTickets(
            "Known. Fixes JIRA-7 and ABCD-9.", "JIRA-7", PurposeCuts.Sink.NONE));
  }

  /**
   * #1626: each purpose sentence the screen cuts, for an invented ticket key or for a count, is
   * logged with the screen that cut it and its place, never its text; the assessment's are not.
   */
  @Test
  void eachPurposeCutIsLoggedWithoutItsText() {
    var answer =
        ReviewResponse.Summary.builder()
            .overallAssessment("Fine. One medium finding remains.")
            .prPurpose("Closes ABCD-77. Adds a dashboard. It touches 6 files.")
            .build();

    try (var log = CapturedLog.of(OverviewScreen.class)) {
      assertEquals(
          "Adds a dashboard.",
          OverviewScreen.screen(answer, FILES, "", PurposeCuts.logged(), ENGLISH).prPurpose());

      var lines = log.at(Level.INFO);
      assertEquals(2, lines.size(), lines::toString);
      assertTrue(
          lines.get(0).endsWith("cut purpose sentence 1 of 3: invented ticket key"),
          lines::toString);
      assertTrue(
          lines.get(1).endsWith("cut purpose sentence 2 of 2: CountStatements"), lines::toString);
      assertFalse(String.join(" ", lines).contains("ABCD"), lines::toString);
    }
    // The carried purpose is screened only to be judged: a lead cut there is recorded, not logged.
    var quiet = PurposeCuts.quiet();
    try (var log = CapturedLog.of(OverviewScreen.class)) {
      OverviewScreen.screen(answer, FILES, "", quiet, ENGLISH);

      assertTrue(quiet.leadCut());
      assertTrue(log.at(Level.INFO).isEmpty(), () -> log.at(Level.INFO).toString());
    }
  }

  @Test
  void aSummaryThatPassesIsReturnedAsItIs() {
    var clean = summary("Adds a dashboard.", List.of(row("react/src/main.tsx", "renders it")));

    assertSame(clean, OverviewScreen.screen(clean, FILES, "", PurposeCuts.logged(), ENGLISH));
    assertNull(OverviewScreen.screen(null, FILES, "", PurposeCuts.logged(), ENGLISH));
  }

  @Test
  void aSummaryWhoseRowsNameNoChangedFileIsKeptForTheRendererToReport() {
    var stray = summary("p", List.of(row("elsewhere/Unknown.kt", "something")));

    var screened = OverviewScreen.screen(stray, FILES, "", PurposeCuts.logged(), ENGLISH);

    assertEquals(stray.fileSummaries(), screened.fileSummaries());
  }

  @Test
  void anEntryWithNoPathOrTextIsDropped() {
    var screened =
        OverviewScreen.screen(
            summary(
                "p (THRILLHOUSEBOT-1).", List.of(row(null, "x"), row("react/src/main.tsx", null))),
            FILES,
            "",
            PurposeCuts.logged(),
            ENGLISH);

    assertEquals(List.of(), screened.fileSummaries());
    assertEquals("", screened.prPurpose());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "hosts 2 findings",
        // A clause the finding word opens is judged by the words after it.
        "Findings are reported inline for the parser",
        "(Findings tracked elsewhere)",
        "Findings: two confirmed here",
        "This file has two confirmed findings",
        // An adverb before the count, a spelled count above five, or the PR as the subject.
        "hosts only two findings",
        "hosts six findings",
        "holds exactly twelve findings",
        "This PR hosts the two findings",
        "The review has no findings here",
        "Holds no security findings",
        "Hosts all the findings from the review",
        "Hosts all of the findings",
        "Contains open findings",
        // Any spelled count, and any -ly adverb before it.
        "hosts one finding",
        // Any quantifier or possessive between the holding verb and the findings.
        // The clause is the findings' phrase alone.
        "Two confirmed findings here",
        "Confirmed findings in this batch",
        "3 findings left",
        "No findings yet",
        // An existential "there is/are" holds the findings as a holding verb does.
        "There are no findings in this file",
        "There are two findings here",
        "There is one finding",
        "There were not any findings",
        // Contracted existentials, with either apostrophe.
        "There's no findings in this file",
        "There’s one finding here",
        "There're two findings",
        "Theres no findings",
        // "and" inside a spelled count.
        "hosts a hundred and one findings",
        // Any connector between two counts is part of the count or range.
        // A partitive subject stating the findings' state.
        "None of the findings are open",
        "All of the findings were confirmed",
        "Some of its findings remain",
        "Two of these findings are posted inline",
        "Each of the findings is tracked",
        // A subject ending in the findings, stating their state.
        "The findings are all confirmed",
        "These findings stay open",
        "Its findings remained posted",
        "Findings remain open",
        "hosts two or three findings",
        "holds five to ten findings",
        "lists two through four findings",
        "has 10–20 findings",
        "hosts 3-5 findings",
        "Lists numerous findings",
        "Has some findings",
        "Holds all findings",
        "Contains various findings",
        "Carries a handful of findings",
        "Has a couple of findings",
        "Hosts its findings",
        "Holds this PR's findings",
        "Contains the review's findings",
        "Reports open findings",
        "hosts thirteen findings",
        "holds twenty-three findings",
        "hosts roughly two hundred findings",
        "holds merely four findings",
        "Has reported findings",
        "and hosts the two findings",
        "hosts two high findings"
      })
  void aClauseAboutWhatTheFileHoldsIsFindingsTalk(String clause) {
    assertTrue(OverviewScreen.talksAboutFindings(clause));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // The leading empty word the split yields is no finding count.
        "(findings tracker)",
        "(the findings tracker)",
        "(the findings from the parser)",
        "Findings",
        "Findings model with a severity and a title",
        // What the file does, before the finding word, is its role.
        "Loads open findings from the store",
        "Posts reported findings as inline threads",
        "Resolves tracked findings",
        "Returns no findings for an empty diff",
        "Re-checks confirmed findings against the code",
        "Processes findings in this batch of files",
        // A finding word that names a part of the file.
        "Contains the findings table for the dashboard",
        "Holds the findings store",
        // Any noun after the finding word, not only a listed one.
        "Contains the findings handler for the dashboard",
        "Wires the findings exporter",
        // A name as written after the finding word continues the phrase.
        "Hosts the findings FindingStore",
        "Holds the findings HTTP2 client",
        "Contains FindingStore",
        "Contains the findings Open panel",
        // A holding verb that heads another phrase.
        "Holds the code that parses findings",
        "There are helpers that format findings",
        // A form of "be" without "there" before it is no existential.
        "Here are findings",
        "Are two findings",
        // "and" between words that are not both numbers still breaks the phrase.
        "Holds two tests and three findings",
        "Hosts the tests and one finding",
        "And the findings",
        "Holds tests and findings",
        "Holds two and the findings",
        "Holds two or the findings",
        // A partitive whose findings name a part, or that states nothing about them.
        "One of the findings handlers",
        "None of the findings",
        "Most of the findings render here",
        "Most of the findings from the parser",
        "None of the code formats findings",
        "The new findings here",
        "The findings are rendered here",
        "The findings are shown in a table that stays open",
        "The findings",
        "Keeps settings and refines findings",
        "Holds the findingsTable",
        // Plural artifact nouns.
        "Contains the findings tables for the dashboard",
        "Holds the findings queries and classes",
        "Defines the findings classes"
      })
  void aClauseAboutWhatTheFileDoesIsNotFindingsTalk(String clause) {
    assertFalse(OverviewScreen.talksAboutFindings(clause));
  }

  @Test
  void theFindingsCutKeepsTheRoleAndLeavesNoPlaceholder() {
    assertEquals(
        "(findings tracker) page for the dashboard",
        OverviewScreen.screenedText("(findings tracker) page for the dashboard", "+x", ""));
    assertEquals(
        "Returns no findings for an empty diff",
        OverviewScreen.screenedText("Returns no findings for an empty diff", "+x", ""));
    assertEquals("", OverviewScreen.screenedText("TBD, hosts the two findings", "+x", ""));
    // A placeholder part is cut like a findings part; the role around it stays.
    assertEquals(
        "renders the dashboard",
        OverviewScreen.screenedText("renders the dashboard, TBD", "+x", ""));
    assertEquals(
        "renders the dashboard",
        OverviewScreen.screenedText("TBD, renders the dashboard", "+x", ""));
    // A first part of findings talk takes its clause with it, and the summary with that.
    assertEquals(
        "", OverviewScreen.screenedText("hosts the two findings, renders the dashboard", "+x", ""));
    assertEquals(
        "renders the table",
        OverviewScreen.screenedText(
            "renders the table; hosts the two findings, renders the dashboard", "+x", ""));
    // A relative tail goes with the findings part it qualifies.
    assertEquals(
        "",
        OverviewScreen.screenedText(
            "hosts the two findings, which are security-related", "+x", ""));
    assertEquals(
        "renders the dashboard",
        OverviewScreen.screenedText(
            "renders the dashboard; hosts the two findings, which are security-related", "+x", ""));
    assertEquals(
        "renders the dashboard, which the parser feeds",
        OverviewScreen.screenedText(
            "renders the dashboard, which the parser feeds, and hosts two findings", "+x", ""));
    // A comma inside a number does not split the clause.
    assertEquals(
        "Pages through 1,000 findings per request",
        OverviewScreen.screenedText("Pages through 1,000 findings per request", "+x", ""));
    assertEquals(
        "renders it",
        OverviewScreen.screenedText("renders it; TBD, hosts the two findings", "+x", ""));
    assertEquals(
        "Renders it",
        OverviewScreen.screenedText("Renders it, and hosts the two findings", "+x", ""));
    // Any coordinating conjunction separates the findings part, with or without a comma.
    assertEquals(
        "renders it",
        OverviewScreen.screenedText("renders it, but hosts the two findings", "+x", ""));
    assertEquals(
        "renders it", OverviewScreen.screenedText("renders it yet hosts two findings", "+x", ""));
    assertEquals(
        "renders it", OverviewScreen.screenedText("renders it or holds no findings", "+x", ""));
    assertEquals(
        "renders it, so pages stay fast",
        OverviewScreen.screenedText(
            "renders it, so pages stay fast, for it hosts two findings", "+x", ""));
    assertEquals(
        "Loads findings for the dashboard",
        OverviewScreen.screenedText("Loads findings for the dashboard", "+x", ""));
    // Joined by "and" alone, the findings part is cut the same way, and kept parts keep their
    // separators.
    assertEquals(
        "Renders the dashboard",
        OverviewScreen.screenedText(
            "Renders the dashboard and hosts the two confirmed findings", "+x", ""));
    assertEquals(
        "Parses rows, caches pages and renders the table",
        OverviewScreen.screenedText(
            "Parses rows, hosts two findings, caches pages and renders the table", "+x", ""));
    assertEquals(
        "Contains the findings table for the dashboard",
        OverviewScreen.screenedText("Contains the findings table for the dashboard", "+x", ""));
    // A comma part of findings talk inside a role clause is cut and the role kept.
    assertEquals(
        "renders the dashboard",
        OverviewScreen.screenedText("renders the dashboard, hosts the two findings", "+x", ""));
    assertEquals(
        "Loads, parses and caches findings",
        OverviewScreen.screenedText("Loads, parses and caches findings", "+x", ""));
    assertEquals(
        "Loads open findings from the store",
        OverviewScreen.screenedText("Loads open findings from the store", "+x", ""));
    assertEquals(
        "Renders the parser",
        OverviewScreen.screenedText("Renders the parser; findings are reported inline", "+x", ""));
  }

  @Test
  void theWarningNamesTheScreenWhenEveryRowWasDroppedByIt() {
    var exactButPlaceholder = summary("p", List.of(row("react/src/main.tsx", "placeholder")));
    var unmapped = summary("p", List.of(row("elsewhere/Unknown.kt", "something")));

    var dropped = warningsWhileScreening(exactButPlaceholder);
    var stray = warningsWhileScreening(unmapped);
    var none = warningsWhileScreening(summary("p", List.of()));

    assertEquals(1, dropped.size(), dropped.toString());
    assertTrue(dropped.getFirst().contains("Dropped all 1 file summary"), dropped.toString());
    assertTrue(
        dropped.getFirst().endsWith("unless the previous overview of this head is carried"),
        dropped.toString());
    assertEquals(1, stray.size(), stray.toString());
    assertTrue(
        stray.getFirst().contains("none is left on a changed file (0 failed"), stray.toString());
    assertEquals(List.of(), none);
  }

  /** The warnings {@link OverviewScreen#screen} logs for {@code summary}, formatted. */
  private static List<String> warningsWhileScreening(ReviewResponse.Summary summary) {
    var warnings = new ArrayList<String>();
    var logger = Logger.getLogger(OverviewScreen.class.getName());
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord entry) {
            if (entry.getLevel().intValue() >= Level.WARNING.intValue()) {
              var parameters = entry.getParameters();
              warnings.add(
                  parameters == null
                      ? entry.getMessage()
                      : String.format(entry.getMessage(), parameters));
            }
          }

          @Override
          public void flush() {
            // Records land straight in the list; nothing is buffered.
          }

          @Override
          public void close() {
            // The list outlives the handler; nothing to release.
          }
        };
    logger.addHandler(handler);
    try {
      OverviewScreen.screen(summary, FILES, "", PurposeCuts.logged(), ENGLISH);
    } finally {
      logger.removeHandler(handler);
    }
    return warnings;
  }

  @Test
  void cfKeepsTheInventedKeyInItsWholeSentence() {
    assertEquals(
        "Ships.",
        OverviewScreen.withoutInventedTickets(
            "Adds the fix, cf. THRILLHOUSEBOT-122 for details. Ships.", "", PurposeCuts.Sink.NONE));
    assertEquals(
        "Adds the fix, cf. THRILLHOUSEBOT-122 for details. Ships.",
        OverviewScreen.withoutInventedTickets(
            "Adds the fix, cf. THRILLHOUSEBOT-122 for details. Ships.",
            "THRILLHOUSEBOT-122",
            PurposeCuts.Sink.NONE));
    assertEquals(
        List.of("Adds the fix, cf. THRILLHOUSEBOT-122 for details.", "Ships."),
        OverviewScreen.sentences("Adds the fix, cf. THRILLHOUSEBOT-122 for details. Ships."));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Holds a hundred and one findings",
        "Hosts two or three findings",
        "Hosts two or more findings",
        "Holds 10 or fewer findings",
        "Hosts five to ten findings"
      })
  void compoundAndApproximateCountsAreCutByTheFullScreen(String clause) {
    assertTrue(OverviewScreen.talksAboutFindings(clause));
    assertEquals("", OverviewScreen.screenedText(clause, "+x", ""));
    assertEquals(
        "Renders the dashboard",
        OverviewScreen.screenedText("Renders the dashboard; " + clause, "+x", ""));
    var screened =
        OverviewScreen.screen(
            summary("Purpose", List.of(row("react/src/main.tsx", clause))),
            FILES,
            "",
            PurposeCuts.logged(),
            ENGLISH);
    assertEquals(List.of(), screened.fileSummaries());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Retries two or more times before giving up", "Pages through a hundred and one findings",
        "Loads two or fewer findings per request", "Renders the dashboard and loads the findings",
        "Loads, parses and caches findings"
      })
  void countConjunctionsInFileRolesStayWhole(String clause) {
    assertEquals(clause, OverviewScreen.screenedText(clause, "+x", ""));
  }

  @Test
  void countSeparatorsAtClauseEdgesDoNotTurnRolesIntoBookkeeping() {
    for (var text :
        List.of(" and loads findings.", "Hosts two findings and ", "Hosts two or less findings.")) {
      var expected = text.startsWith(" and") ? "and loads findings." : "";
      assertEquals(expected, OverviewScreen.screenedText(text, "", ""));
    }
  }

  @Test
  void countBoundariesKeepMarkupAndNonCountAlternatives() {
    for (var text :
        List.of(
            "two or more retries",
            "Loads **two** or **more** rows",
            "Retries two or alternative strategies")) {
      assertEquals(text, OverviewScreen.screenedText(text, "+x", ""));
    }
    assertEquals("", OverviewScreen.screenedText("() or []", "+x", ""));
    assertEquals("", OverviewScreen.screenedText("Hosts **two** or **more** findings", "+x", ""));
  }

  /**
   * A file summary holding a run of 400,000 blanks with no conjunction after it. Looking for the
   * conjunction used to start at every blank and read the rest of the run: 32,000 took 2 seconds.
   */
  @Test
  void aLongRunOfBlanksInASummaryIsReadOnce() {
    var summary = "Adds a parser" + " ".repeat(400_000) + "for the report.";

    assertEquals(
        summary,
        assertTimeoutPreemptively(
            Duration.ofSeconds(10), () -> OverviewScreen.screenedText(summary, "+x", "")));
    assertEquals(
        "Adds a parser   and a test,  but   no docs.",
        OverviewScreen.screenedText("Adds a parser   and a test,  but   no docs.", "+x", ""));
  }

  /** #1667: a sentence end inside a code span does not end the sentence. */
  @Test
  void aSentenceEndInsideACodeSpanEndsNoSentence() {
    assertEquals(
        List.of("Adds `a. B` c.", "Then `d! E` f.", "Done."),
        OverviewScreen.sentences("Adds `a. B` c. Then `d! E` f. Done."));
    // A backtick no run closes opens no span, so its sentence ends as before.
    assertEquals(List.of("Adds `a.", "B c."), OverviewScreen.sentences("Adds `a. B c."));
  }

  /** #1667: a sentence cut for an invented ticket goes with the whole span it holds. */
  @Test
  void anInventedTicketCutKeepsTheSpansOfTheRestWhole() {
    var kept =
        OverviewScreen.withoutInventedTickets(
            "Adds `x. Tracks ABCD-12 in` y. Uses `Client` now.", "", PurposeCuts.Sink.NONE);

    assertEquals("Uses `Client` now.", kept);
    assertEquals("Uses `Client` now.", MarkdownSafe.proseLine(kept));
  }

  /**
   * #1667: a file summary's semicolon, comma or conjunction inside a code span separates nothing,
   * so a cut part never takes half a span with it.
   */
  @Test
  void aFileSummaryIsCutOnlyOutsideItsCodeSpans() {
    assertEquals("Renders `a; TBD`.", OverviewScreen.screenedText("Renders `a; TBD`.", "+x", ""));
    assertEquals(
        "Parses `x, TBD` and `y`.",
        OverviewScreen.screenedText("Parses `x, TBD` and `y`, TBD.", "+x", ""));
    assertEquals(
        "Renders `a; b` and `c, d. E` rows.",
        OverviewScreen.screenedText(
            "Renders `a; b` and `c, d. E` rows; hosts the two findings.", "+x", ""));
  }

  /**
   * #1667: whatever a sentence cutter takes out, the code spans of what it keeps are spans of the
   * text it was given, whole and in their order: no cut leaves a backtick to pair with a later one.
   */
  @Test
  void noCutterLeavesHalfACodeSpan() {
    var parts =
        List.of(
            "Adds `retry(3 files changed. Then` backoff. ",
            "Shows 3 findings. ",
            "Tracks ABCD-12. ",
            "Uses `Client`. ",
            "Reads `a; b, TBD` rows; TBD. ",
            "``x. ` Y`` z. ",
            "A ` tick. ",
            "It retries. ");
    List<UnaryOperator<String>> cutters =
        List.of(
            text -> CountStatements.withoutCounts(text, ENGLISH, PurposeCuts.Sink.NONE),
            text -> OverviewScreen.withoutInventedTickets(text, "", PurposeCuts.Sink.NONE),
            text -> OverviewScreen.screenedText(text, "+x", ""));
    var random = new Random(1667);
    for (var sample = 0; sample < 500; sample++) {
      var text = new StringBuilder();
      for (var n = 1 + random.nextInt(6); n > 0; n--) {
        text.append(parts.get(random.nextInt(parts.size())));
      }
      var given = text.toString().strip();
      for (var cutter : cutters) {
        var kept = cutter.apply(given);
        assertTrue(inOrder(spanTexts(kept), spanTexts(given)), given + "\n=> " + kept);
      }
    }
  }

  /** #1667: a long text of backtick runs is cut into sentences in time. */
  @Test
  void aLongTextOfBacktickRunsIsCutInTime() {
    var text = "`a. b` c. ``d. Shows 3 findings. ".repeat(20_000);

    var kept =
        assertTimeoutPreemptively(
            Duration.ofSeconds(5),
            () -> CountStatements.withoutCounts(text, ENGLISH, PurposeCuts.Sink.NONE));

    assertTrue(inOrder(spanTexts(kept), spanTexts(text)));
  }

  private static List<String> spanTexts(String text) {
    return CodeSpans.spans(text).stream().map(s -> text.substring(s.start(), s.end())).toList();
  }

  /** Whether {@code kept} is {@code given} with some of its entries left out, in order. */
  private static boolean inOrder(List<String> kept, List<String> given) {
    var at = 0;
    for (var span : kept) {
      while (at < given.size() && !given.get(at).equals(span)) {
        at++;
      }
      if (at++ >= given.size()) {
        return false;
      }
    }
    return true;
  }
}
