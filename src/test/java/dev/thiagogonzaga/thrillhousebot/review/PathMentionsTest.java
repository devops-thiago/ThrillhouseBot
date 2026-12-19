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
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** {@link PathMentions}: paths the model names must name files that exist (#1076). */
class PathMentionsTest {

  /** The react pull request (ThrillhouseBot-test#249): a dashboard and the README moved. */
  private static final List<FileDiff> REACT =
      List.of(
          FileDiff.builder("react/src/loans/paging.ts")
              .status("added")
              .additions(20)
              .changes(20)
              .patch("+export function pageOf")
              .build(),
          FileDiff.builder("docs/REACT-V17.md")
              .status("renamed")
              .previousFilename("README.md")
              .build());

  private static final Set<String> REACT_TREE =
      Set.of("react/src/loans/paging.ts", "docs/REACT-V17.md", "react/package.json");

  /** The angular pull request (#251): the docs live under angular/docs. */
  private static final List<FileDiff> ANGULAR =
      List.of(
          FileDiff.builder("angular/docs/CONFIG-ANGULAR.md")
              .status("added")
              .additions(9)
              .changes(9)
              .patch("+# Configuration")
              .build(),
          FileDiff.builder("angular/src/app/app-config.ts")
              .status("added")
              .additions(30)
              .changes(30)
              .patch("+export const x")
              .build());

  /** The zig pull request (#250). */
  private static final List<FileDiff> ZIG =
      List.of(
          FileDiff.builder("docs/CONFIG-ZIG.md")
              .status("added")
              .additions(9)
              .changes(9)
              .patch("+# Configuration")
              .build(),
          FileDiff.builder("docs/ZIG-V17.md")
              .status("renamed")
              .previousFilename("README.md")
              .build(),
          FileDiff.builder("zig/src/barcode.zig")
              .status("added")
              .additions(30)
              .changes(30)
              .patch("+pub fn isValid")
              .build(),
          FileDiff.builder("zig/src/manifest.zig")
              .status("added")
              .additions(30)
              .changes(30)
              .patch("+pub fn write")
              .build(),
          FileDiff.builder("zig/src/lims.zig")
              .status("added")
              .additions(30)
              .changes(30)
              .patch("+pub fn pendingOrders")
              .build());

  private static PathMentions mentions(List<FileDiff> files, String known, Set<String> tree) {
    return PathMentions.of(
        files, known, () -> Optional.of(new CitedLocationResolver.RepositoryPaths(tree, false)));
  }

  private static ReviewResponse.Finding finding(String description) {
    return ReviewResponse.Finding.builder()
        .risk("low")
        .confidence("medium")
        .file("angular/src/app/app-config.ts")
        .line(28)
        .title("Setting is never read")
        .description(description)
        .build();
  }

  private static ReviewResponse.Summary summary(
      String purpose, List<String> gaps, List<ReviewResponse.FileSummary> files) {
    return ReviewResponse.Summary.builder()
        .overallAssessment("Comment.")
        .prPurpose(purpose)
        .descriptionGaps(gaps)
        .fileSummaries(files)
        .build();
  }

  /** react #249: the purpose sentence naming a README path that does not exist is cut. */
  @Test
  void aSentenceNamingAnInventedPathIsCut() {
    var purpose =
        "Adds a React dashboard under react/ showing open loans. It also moves the repository"
            + " README to docs/REACT-VIV.md as a pure rename withheld from review. The change spans"
            + " the dashboard front end.";

    var screened =
        mentions(REACT, "", REACT_TREE)
            .screen(summary(purpose, List.of(), List.of()), PurposeCuts.logged());

    assertEquals(
        "Adds a React dashboard under react/ showing open loans. The change spans the dashboard"
            + " front end.",
        screened.prPurpose());
  }

  /** A path in markdown emphasis is judged like a bare one. */
  @Test
  void anEmphasizedInventedPathIsCut() {
    var mentions = mentions(REACT, "", REACT_TREE);

    assertEquals(
        "Adds a dashboard.",
        mentions.withoutUnresolvedSentences(
            "Adds a dashboard. It moves the README to *docs/REACT-VIV.md*. It renames"
                + " **docs/REACT-VIV.md** for clarity."));
  }

  /** The real path, and the rename's source, are kept. */
  @Test
  void theRenamedPathAndItsSourceAreKept() {
    var purpose = "It moves README.md to docs/REACT-V17.md, withheld from review.";
    var mentions = mentions(REACT, "", REACT_TREE);

    assertSame(purpose, mentions.withoutUnresolvedSentences(purpose));
    var otherCase = "It moves readme.md to Docs/react-v17.md and edits REACT/SRC/LOANS/.";
    assertSame(otherCase, mentions.withoutUnresolvedSentences(otherCase));
  }

  /**
   * angular #251: a finding citing angular/src/docs/CONFIG-ANGULAR.md is mapped onto the changed
   * angular/docs/CONFIG-ANGULAR.md, with its line kept; the finding and its other fields stay.
   */
  @Test
  void aNearMissIsMappedOntoTheOneChangedFileItMeans() {
    var raised =
        finding(
            "The new config parses the key but nothing reads it."
                + " angular/src/docs/CONFIG-ANGULAR.md documents the setting, and"
                + " angular/src/docs/CONFIG-ANGULAR.md:9 names its default.");
    var response = ReviewResponse.builder().findings(List.of(raised)).build();

    var screened = mentions(ANGULAR, "", Set.of()).screen(response);

    var description = screened.findings().getFirst().description();
    assertEquals(
        "The new config parses the key but nothing reads it. angular/docs/CONFIG-ANGULAR.md"
            + " documents the setting, and angular/docs/CONFIG-ANGULAR.md:9 names its default.",
        description);
    assertEquals(raised.title(), screened.findings().getFirst().title());
    assertEquals(raised.file(), screened.findings().getFirst().file());
  }

  /**
   * zig #250: the bare file names and the docs path all resolve, so the purpose stays as written.
   * "a settings page" names no path; no path rule reaches it.
   */
  @Test
  void aSummaryNamingRealFilesStays() {
    var purpose =
        "Barcodes are validated in barcode.zig, and /export writes a CSV manifest via"
            + " manifest.zig. It also adds a LIMS fetcher (lims.zig) and two docs files"
            + " (CONFIG-ZIG.md and a settings page), with the README renamed to docs/ZIG-V17.md.";
    var tree = Set.of("docs/CONFIG-ZIG.md", "docs/ZIG-V17.md", "zig/src/barcode.zig");
    var input = summary(purpose, List.of(), List.of());

    assertSame(input, mentions(ZIG, "", tree).screen(input, PurposeCuts.logged()));
  }

  /**
   * The C pull request of round 20 (ThrillhouseBot-test#302): sources and headers under c/src,
   * where the summary named each pair through a glob over its stem.
   */
  private static final List<FileDiff> C_302 =
      Stream.of(
              ".github/workflows/c-ci.yml",
              "c/.gitignore",
              "c/Dockerfile",
              "c/Makefile",
              "c/src/audit.c",
              "c/src/audit.h",
              "c/src/config.c",
              "c/src/config.h",
              "c/src/dock.c",
              "c/src/dock.h",
              "c/src/fleet_client.c",
              "c/src/fleet_client.h",
              "c/src/main.c",
              "c/src/notify.c",
              "c/src/notify.h",
              "c/tests/test_dispenser.c")
          .map(
              path ->
                  FileDiff.builder(path)
                      .status("added")
                      .additions(10)
                      .changes(10)
                      .patch("+int x;")
                      .build())
          .toList();

  private static final Set<String> C_302_TREE =
      Set.copyOf(
          Stream.concat(
                  C_302.stream().map(FileDiff::filename),
                  Stream.of("docs/CONFIG-C.md", "docs/C-V19.md"))
              .toList());

  /**
   * #1626: a glob over one file stem ({@code c/src/dock.*}) names the changed files it covers. The
   * trailing dot was stripped before the star was looked for, so the sentence was read as naming
   * the invented path c/src/dock and cut (ThrillhouseBot-test#302).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Lives in c/src/dock.*, here.",
        "Lives in c/src/dock.*.",
        "Lives in c/src/dock.{c,h} here.",
        "Lives in c/src/dock.{rs,c} here.",
        "Lives in c/src/dock.{c, h} here.",
        "Lives in c/src/dock.{ c ,h } here.",
        "*Lives in c/src/dock.*",
        "Lives in C/src/Dock.* here.",
        "c/src/dock.* holds it.",
      })
  void aGlobOverTheStemOfAChangedFileIsKept(String sentence) {
    var mentions =
        mentions(
            List.of(
                FileDiff.builder("c/src/dock.c")
                    .status("added")
                    .additions(10)
                    .changes(10)
                    .patch("+int x;")
                    .build(),
                FileDiff.builder("c/src/dock.h")
                    .status("added")
                    .additions(10)
                    .changes(10)
                    .patch("+int x;")
                    .build()),
            "",
            Set.of("c/src/dock.c", "c/src/dock.h", "c/Makefile"));

    assertEquals(sentence, mentions.withoutUnresolvedSentences(sentence));
  }

  /**
   * #1626: a glob over a stem no changed file, repository file or PR text holds still names
   * nothing, and its sentence goes (#1076); in a finding the whole glob goes, star and all.
   */
  @Test
  void aGlobOverAStemNothingHoldsIsStillCut() {
    var mentions = mentions(C_302, "", C_302_TREE);

    assertEquals("Kept.", mentions.withoutUnresolvedSentences("Kept. Lives in c/src/nothing.*."));
    assertEquals(
        "Kept.", mentions.withoutUnresolvedSentences("Kept. Lives in c/src/nothing.{c,h} here."));
    // A brace list names its files: neither c/src/dock.rs nor c/src/dock.go exists.
    assertEquals(
        "Kept.", mentions.withoutUnresolvedSentences("Kept. Lives in c/src/dock.{rs,go} here."));
    assertEquals(
        "Kept.", mentions.withoutUnresolvedSentences("Kept. Lives in c/src/dock.{rs, go} here."));
    assertEquals(
        "It edits the file badly.",
        mentions.withoutUnresolvedMentions("It edits the file c/src/nothing.* badly."));
    // A stem with no list after its brace, or two dots before its star, is no glob.
    assertEquals(
        "Kept.", mentions.withoutUnresolvedSentences("Kept. Lives in c/src/nothing.{ here."));
    assertEquals(
        "Kept.", mentions.withoutUnresolvedSentences("Kept. Lives in c/src/nothing..* here."));
    // The tail of a longer glob, and a stem in emphasis, are left as written, as before.
    var tail = "It globs lib*c/src/nothing.* too.";
    assertEquals(tail, mentions.withoutUnresolvedSentences(tail));
    var emphasized = "It moves **c/src/nothing.**";
    assertEquals(emphasized, mentions.withoutUnresolvedSentences(emphasized));
    // The stem alone is a path of its own, judged apart from the glob over it.
    assertEquals(
        "It edits c/src/dock.* now.",
        mentions.withoutUnresolvedSentences(
            "It edits c/src/dock.* now. It reads c/src/dock first."));
  }

  /**
   * #1626: a glob nothing changed covers is not invented when the repository holds a file it
   * covers, or the PR text writes it, as for any path; with no listing it is left as written.
   */
  @Test
  void aGlobOverAStemTheRepositoryOrThePrTextHoldsIsKept() {
    var text = "It reads c/src/legacy.* first.";
    var tree = Set.of("c/src/legacy.c", "c/src/dock.c");

    assertEquals(text, mentions(C_302, "", tree).withoutUnresolvedSentences(text));
    assertEquals(
        text,
        mentions(C_302, "Moves c/src/legacy.* away", C_302_TREE).withoutUnresolvedSentences(text));
    assertEquals(
        text, PathMentions.of(C_302, "", Optional::empty).withoutUnresolvedSentences(text));
    var braces = "It reads c/src/legacy.{c,rs} first.";
    assertEquals(braces, mentions(C_302, "", tree).withoutUnresolvedSentences(braces));
    assertEquals(
        braces,
        mentions(C_302, "Moves c/src/legacy.rs away", C_302_TREE)
            .withoutUnresolvedSentences(braces));
    assertEquals("", mentions(C_302, "", C_302_TREE).withoutUnresolvedSentences(braces));
    assertEquals(
        braces, PathMentions.of(C_302, "", Optional::empty).withoutUnresolvedSentences(braces));
  }

  /**
   * #1626: stars closing emphasis after a file name's sentence period make no glob, so the name is
   * judged as written.
   */
  @Test
  void emphasisClosingAfterAPeriodMakesNoGlob() {
    var mentions = mentions(C_302, "", C_302_TREE);
    var kept = "**It moves c/src/dock.c.** Then it builds.";

    assertEquals(kept, mentions.withoutUnresolvedSentences(kept));
    assertEquals("Kept.", mentions.withoutUnresolvedSentences("Kept. **It moves c/src/gone.c.**"));
  }

  /**
   * #1626, the lead the summary call wrote on ThrillhouseBot-test#302 in round 20: every glob in it
   * names a changed pair of files, so the screens keep it whole.
   */
  @Test
  void theRound20CLeadKeepsItsFirstSentence() {
    var purpose =
        "The change introduces a small C service that issues one-time numeric unlock codes for"
            + " bike-share docks: dock state and code issuing plus expiry sweeping live in"
            + " c/src/dock.*, configuration parsing in c/src/config.*, inventory loading in"
            + " c/src/fleet_client.*, SMS notification in c/src/notify.c, audit history and"
            + " duplicate-log scanning in c/src/audit.*, and a command interface in c/src/main.c."
            + " Supporting work spans a Makefile and Dockerfile under c/, a new unit-test suite in"
            + " c/tests, a CI workflow under .github/workflows, and configuration documentation in"
            + " docs. A README move into docs is a pure rename carried alongside.";
    var files = new ArrayList<>(C_302);
    files.add(
        FileDiff.builder("docs/CONFIG-C.md")
            .status("added")
            .additions(9)
            .changes(9)
            .patch("+| `DOCK_PORT` | Port. |")
            .build());
    files.add(
        FileDiff.builder("docs/C-V19.md").status("renamed").previousFilename("README.md").build());
    var summary = ReviewResponse.Summary.builder().prPurpose(purpose).build();

    var screened =
        InventedArtifacts.screen(
            mentions(files, "Title: Bike dock unlock codes", C_302_TREE)
                .screen(
                    OverviewScreen.screen(
                        summary,
                        files,
                        "Title: Bike dock unlock codes",
                        PurposeCuts.logged(),
                        ENGLISH),
                    PurposeCuts.logged()),
            files,
            PurposeCuts.logged());

    assertEquals(purpose, screened.prPurpose());
  }

  /**
   * #1626: each purpose sentence the screen cuts is logged with the screen's name and its place,
   * never its text; a cut elsewhere in the summary is not a purpose cut.
   */
  @Test
  void eachPurposeCutIsLoggedWithoutItsText() {
    var mentions = mentions(REACT, "", REACT_TREE);
    var summary =
        ReviewResponse.Summary.builder()
            .overallAssessment("Fine. It edits docs/GONE.md.")
            .prPurpose("It pages loans. It edits docs/NOPE.md.")
            .build();

    try (var log = CapturedLog.of(PathMentions.class)) {
      mentions.screen(summary, PurposeCuts.logged());

      var lines = log.at(java.util.logging.Level.INFO);
      assertEquals(1, lines.size(), lines::toString);
      assertTrue(
          lines.getFirst().endsWith("cut purpose sentence 2 of 2: PathMentions"), lines::toString);
      assertFalse(lines.getFirst().contains("NOPE"), lines::toString);
    }
    // Screened only to be judged, a lead it cuts is recorded and not logged.
    var quiet = PurposeCuts.quiet();
    var lead = ReviewResponse.Summary.builder().prPurpose("It edits docs/NOPE.md.").build();
    try (var log = CapturedLog.of(PathMentions.class)) {
      assertEquals("", mentions.screen(lead, quiet).prPurpose());
      assertTrue(quiet.leadCut());
      assertTrue(log.at(java.util.logging.Level.INFO).isEmpty());
    }
  }

  /**
   * #1626: a suggestion naming a glob over a stem keeps its new code: only a path ending in a file
   * name is held to the files that exist there, and a stem is none.
   */
  @Test
  void aSuggestionNamingAStemGlobKeepsItsNewCode() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("c/Makefile")
            .line(3)
            .title("Sources are listed by hand")
            .description("List them by stem.")
            .suggestionOld("SRC = c/src/main.c")
            .suggestionNew("SRC = $(wildcard c/src/dock.* c/src/nothing.*)")
            .build();
    var response = ReviewResponse.builder().findings(List.of(finding)).build();

    assertSame(response, mentions(C_302, "", C_302_TREE).screen(response));
  }

  /** #1626: a glob in a code span that quotes a changed line is what that line writes. */
  @Test
  void aGlobQuotedFromAChangedLineIsKept() {
    var files =
        List.of(
            FileDiff.builder("c/Makefile")
                .status("added")
                .additions(1)
                .changes(1)
                .patch("+SRC = c/src/gone.* \\")
                .build());
    var text = "The rule `SRC = c/src/gone.*` lists no file.";

    assertEquals(text, mentions(files, "", Set.of("c/Makefile")).withoutUnresolvedSentences(text));
  }

  /** What is not a path is never judged, even against a repository that holds none of it. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "See https://github.com/org/repo/blob/main/docs/GUIDE.md for details.",
        "It visits www.example.com/docs/index.html first.",
        "The class com.example.billing.Invoice is renamed.",
        "The image node:24-alpine is used.",
        "It pulls ghcr.io/org/app:1.2 at build time.",
        "It clones github.com/org/tools/scripts on start.",
        "Every src/**/*.ts file is linted.",
        "It reads every *config.yml and src/*.ts and *.md file.",
        "It keeps the *docs/NOPE.md*s list and x*docs/NOPE.md* too.",
        "It globs src/*docs/NOPE.md* paths.",
        "It globs docs/{a,b}/index.md.",
        "It imports @angular/core/testing helpers.",
        "POST /triage/run starts a run, GET /applications/:id/attachments serves files.",
        "It handles read/write and and/or paths in CI/CD.",
        "It runs on Node.js and Vue.js.",
        "It renders with React.js.",
        "Version 1.2 ships in v3.4.",
      })
  void nonPathsAreLeftAlone(String text) {
    var mentions = mentions(REACT, "", Set.of());

    assertEquals(text, mentions.withoutUnresolvedSentences(text));
    assertEquals(text, mentions.withoutUnresolvedMentions(text));
  }

  /**
   * Corpus round 19 (#1204): a slash-joined list of identifiers names no file. With no file name at
   * its end and a first word that is no top-level directory of a changed or repository file, its
   * sentence is kept, though react/src/api/ holds a directory called api.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Classifies sensor readings into OK/OUT_OF_RANGE/OFFLINE by catching"
            + " SensorOfflineException.",
        "WaitlistService with join/position/promote_next/search_waitlist/distinct_waiting_members;"
            + " findings: none.",
        "Builds slot note HTML (escapeHtml/normalizeNote/formatNote/buildNoteHtml); injects the"
            + " note unescaped.",
        "Tests for isFull/buildBoard/boardMessage; asserts isFull true at capacity.",
        "It includes CSV parsing/dedupe/staleness helpers and a history store abstraction.",
        "Unit tests with an AlwaysDeliveredGateway fake and detector/tracker/reported-split checks.",
        "A new React pickup-slot board spanning 15 files (UI, API/config/slot/notes/notification"
            + " modules) is functionally incomplete."
      })
  void aSlashJoinedListOfIdentifiersIsKept(String sentence) {
    var mentions = mentions(REACT, "", Set.of("react/src/api/client.ts", "web/app/main.ts"));

    assertSame(sentence, mentions.withoutUnresolvedSentences(sentence));
    var screened =
        mentions.screen(
            summary(
                "Adds a board.",
                List.of(),
                List.of(new ReviewResponse.FileSummary("react/src/loans/paging.ts", sentence))),
            PurposeCuts.logged());
    assertEquals(sentence, screened.fileSummaries().getFirst().summary());
  }

  /**
   * A token that opens with a top-level directory of a changed or repository file, in any letter
   * case, or ends with a file name or a slash, is still a path: invented, its sentence goes.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "react/src/nope/paging",
        "DOCS/drafts/old",
        "web/app/missing",
        "api/config/slot.ts",
        "api/config/Dockerfile",
        "api/config/slot/"
      })
  void aPathOpeningWithAKnownDirectoryOrEndingWithAFileIsStillJudged(String token) {
    var mentions = mentions(REACT, "", Set.of("react/src/api/client.ts", "web/app/main.ts"));

    assertEquals(
        "Kept.", mentions.withoutUnresolvedSentences("Kept. It reads " + token + " first."));
  }

  /** A list of identifiers that is a repository directory is kept, as is any with no listing. */
  @Test
  void aListOfIdentifiersTheRepositoryHoldsIsKept() {
    var mentions = mentions(REACT, "", Set.of("web/app/main.ts"));

    var text = "It renders web/app/ and lists isFull/buildBoard/boardMessage.";
    assertSame(text, mentions.withoutUnresolvedSentences(text));
    var unknown = PathMentions.of(REACT, "", Optional::empty);
    var invented = "It reads web/app/missing first.";
    assertSame(invented, unknown.withoutUnresolvedSentences(invented));
  }

  /**
   * A list of words ending with the name of a dotless changed file is no near miss of it: "run" in
   * start/stop/run is a word, not scripts/bin/run. A path under a changed directory still maps.
   */
  @Test
  void aListOfIdentifiersIsNotMappedOntoAChangedFile() {
    var files =
        List.of(
            FileDiff.builder("scripts/bin/run")
                .status("added")
                .additions(3)
                .changes(3)
                .patch("+#!/bin/sh")
                .build());
    var listed = mentions(files, "", Set.of("scripts/bin/run"));
    var unknown = PathMentions.of(files, "", Optional::empty);

    var text = "Adds start/stop/run commands.";
    assertSame(text, listed.withoutUnresolvedSentences(text));
    assertSame(text, unknown.withoutUnresolvedSentences(text));
    assertEquals(
        "It runs scripts/bin/run.",
        listed.withoutUnresolvedSentences("It runs scripts/tools/run."));
  }

  @Test
  void theShapeOfAPath() {
    assertTrue(PathMentions.pathShaped("docs/REACT-VIV.md"));
    assertTrue(PathMentions.pathShaped("barcode.zig"));
    assertTrue(PathMentions.pathShaped("react/src/loans"));
    assertTrue(PathMentions.pathShaped("node/"));
    assertTrue(PathMentions.pathShaped(".github/workflows/ci.yml"));
    assertTrue(PathMentions.pathShaped("server.js"));
    assertFalse(PathMentions.pathShaped("Node.js"));
    assertFalse(PathMentions.pathShaped("and/or"));
    assertFalse(PathMentions.pathShaped("com.example.x"));
    assertFalse(PathMentions.pathShaped("github.com/org/repo"));
    assertFalse(PathMentions.pathShaped("1.md"));
    assertFalse(PathMentions.pathShaped(".md"));
  }

  /**
   * A path missing on purpose is quoted from the review's own material: a description promising a
   * file no change adds, and a build step naming a source the build cannot find.
   */
  @Test
  void aPathQuotedFromThePullRequestOrAPatchIsKept() {
    var files =
        List.of(
            FileDiff.builder("angular/Dockerfile")
                .status("added")
                .additions(3)
                .changes(3)
                .patch("+COPY nginx/nginx.conf /etc/nginx/nginx.conf")
                .build());
    var mentions = mentions(files, "The description: adds docs/FAQ.md.", Set.of());
    var gap = "The description promises docs/FAQ.md, which no changed file adds.";
    var copy = finding("COPY names nginx/nginx.conf, which is not in the build context.");

    var screened =
        mentions.screen(
            summary("Adds a container.", List.of(gap), List.of()), PurposeCuts.logged());
    var response = mentions.screen(ReviewResponse.builder().findings(List.of(copy)).build());

    assertEquals(List.of(gap), screened.descriptionGaps());
    assertSame(copy, response.findings().getFirst());
  }

  /** A path the repository holds, though the change does not touch it, is kept. */
  @Test
  void aRepositoryFileIsKept() {
    var mentions = mentions(REACT, "", Set.of("react/config/defaults.yml", "react/src/api/a.ts"));
    var text =
        "It reads react/config/defaults.yml and defaults.yml, and calls into react/src/api/.";

    assertSame(text, mentions.withoutUnresolvedSentences(text));
    assertEquals(
        "Kept.", mentions.withoutUnresolvedSentences("Kept. It reads settings-page.md first."));
    assertEquals("Kept.", mentions.withoutUnresolvedSentences("Kept. It reads react/src/nope/."));
  }

  /** A repository that could not be listed, or was listed in part, leaves every mention alone. */
  @Test
  void anUnknownOrTruncatedRepositoryLeavesTheTextAlone() {
    var text = "It moves the README to docs/REACT-VIV.md.";
    var truncated =
        PathMentions.of(
            REACT,
            "",
            () -> Optional.of(new CitedLocationResolver.RepositoryPaths(Set.of(), true)));

    assertSame(text, PathMentions.of(REACT, "", Optional::empty).withoutUnresolvedSentences(text));
    assertSame(text, truncated.withoutUnresolvedSentences(text));
    assertSame(text, PathMentions.NONE.withoutUnresolvedSentences(text));
  }

  /** The repository is listed only when a mention gets past the cheaper checks, and once. */
  @Test
  void theRepositoryIsListedOnlyWhenNeeded() {
    var listings = new AtomicInteger();
    var mentions =
        PathMentions.of(
            REACT,
            "",
            () -> {
              listings.incrementAndGet();
              return Optional.of(new CitedLocationResolver.RepositoryPaths(REACT_TREE, false));
            });

    mentions.withoutUnresolvedSentences("It edits react/src/loans/paging.ts.");
    assertEquals(0, listings.get());
    mentions.withoutUnresolvedSentences("It edits docs/A.md. It edits docs/B.md.");
    assertEquals(1, listings.get());
  }

  /**
   * In a finding, an invented path leaves its description, with the parenthetical holding only it.
   * One in a code span stays (#1095): the span quotes a name on purpose, and cutting it left a gap.
   * The finding itself stays, title and location unchanged.
   */
  @Test
  void anInventedPathLeavesAFindingsDescriptionButNotTheFinding() {
    var mentions = mentions(ANGULAR, "", Set.of("angular/docs/CONFIG-ANGULAR.md"));
    var findings =
        List.of(
            finding("The key is documented (`angular/docs/HOLD.md:4`) as a hold timer."),
            finding("The key is documented in `angular/docs/HOLD.md`, and nothing reads it."),
            finding("See angular/docs/HOLD.md for the claim."),
            finding("angular/docs/HOLD.md"));

    var screened = mentions.screen(ReviewResponse.builder().findings(findings).build());

    assertEquals(4, screened.findings().size());
    assertEquals(
        List.of(
            "The key is documented as a hold timer.",
            "The key is documented in `angular/docs/HOLD.md`, and nothing reads it.",
            "See for the claim.",
            "angular/docs/HOLD.md"),
        screened.findings().stream().map(ReviewResponse.Finding::description).toList());
    assertEquals(findings.getFirst().title(), screened.findings().getFirst().title());
    var untouched =
        ReviewResponse.builder().findings(List.of(finding("Nothing to check."))).build();
    assertSame(untouched, mentions.screen(untouched));
  }

  /** A fenced block is code: a path in it is left as written. */
  @Test
  void aFencedBlockIsLeftAlone() {
    var mentions = mentions(ANGULAR, "", Set.of());
    var text = "The build fails:\n```\nCOPY build/missing.conf /etc/\n```\nunfenced build/x.conf";

    assertEquals(
        "The build fails:\n```\nCOPY build/missing.conf /etc/\n```\nunfenced",
        mentions.withoutUnresolvedMentions(text));
    var unclosed = "Run:\n```\ncat build/missing.conf";
    assertEquals(unclosed, mentions.withoutUnresolvedMentions(unclosed));
    var summary = "It fails. See:\n```\nls. cat build/missing.conf\n```\nAlso build/x.conf. Done.";
    assertEquals(
        "It fails. See:\n```\nls. cat build/missing.conf\n```\nAlso. Done.",
        mentions.withoutUnresolvedSentences(summary),
        "a summary text holding a fence loses mentions, not sentences that split the fence");
  }

  /**
   * Every summary field is screened: a file summary loses the sentence, a description gap left
   * empty goes, and an untouched summary is returned as it was.
   */
  @Test
  void everySummaryFieldIsScreened() {
    var mentions = mentions(REACT, "", REACT_TREE);
    var input =
        ReviewResponse.Summary.builder()
            .overallAssessment("Comment. See docs/NOPE.md.")
            .descriptionGaps(
                List.of("The description names docs/NOPE.md.", "The issue asks for paging."))
            .fileSummaries(
                List.of(
                    new ReviewResponse.FileSummary(
                        "react/src/loans/paging.ts", "Pages rows. Mirrors src/old/pager.ts."),
                    new ReviewResponse.FileSummary("docs/REACT-V17.md", "The moved README.")))
            .build();

    var screened = mentions.screen(input, PurposeCuts.logged());

    assertEquals("Comment.", screened.overallAssessment());
    assertNull(screened.prPurpose());
    assertEquals(List.of("The issue asks for paging."), screened.descriptionGaps());
    assertEquals("Pages rows.", screened.fileSummaries().get(0).summary());
    assertSame(input.fileSummaries().get(1), screened.fileSummaries().get(1));
    assertNull(mentions.screen((ReviewResponse.Summary) null, PurposeCuts.logged()));
    var clean = summary("Adds paging.", List.of(), List.of());
    assertSame(clean, mentions.screen(clean, PurposeCuts.logged()));
  }

  /** A colon that ends a clause after a path does not hide it; a blank text is returned as is. */
  @Test
  void aClauseColonAfterAPathStillLeavesItJudged() {
    var mentions = mentions(REACT, "", REACT_TREE);
    var lines = new ArrayList<String>();
    lines.add(mentions.withoutUnresolvedSentences("Kept. It edits docs/NOPE.md: badly."));
    lines.add(mentions.withoutUnresolvedSentences("  "));
    lines.add(mentions.withoutUnresolvedMentions(null));

    assertEquals("Kept.", lines.get(0));
    assertEquals("  ", lines.get(1));
    assertNull(lines.get(2));
  }

  /**
   * A mention is stripped wherever it stands in a description: first, last, or inside a span or a
   * parenthetical that it does not close; a path and line keep their line.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          docs/NOPE.md is cited as the source. | is cited as the source.
          The source is cited: docs/NOPE.md | The source is cited:
          The source is `docs/NOPE.md and more` here. | The source is `docs/NOPE.md and more` here.
          The source (docs/NOPE.md and more) is cited. | The source (and more) is cited.
          The source is docs/NOPE.md:12. | The source is.
          The source is docs/NOPE.md: | The source is:
          The source (docs/NOPE.md | The source (
          The source (docs/NOPE.md; see the issue) is cited. | The source (; see the issue) is cited.
          See *docs/NOPE.md* now. | See now.
          See **docs/NOPE.md** now. | See now.
          *docs/NOPE.md* is cited. | is cited.
          It is cited: *docs/NOPE.md* | It is cited:
          `a` and `b` cite docs/NOPE.md. | `a` and `b` cite.
          docs/NOPE.md, then `a` and `b`. | Then `a` and `b`.
          It is new. docs/NOPE.md; then `a`. | It is new. Then `a`.
          docs/NOPE.md, `npm ci` and `npm install` are named. | `npm ci` and `npm install` are named.
          docs/NOPE.md, 2 call sites remain. | 2 call sites remain.
          It is cited: docs/NOPE.md, then x. | It is cited: then x.
          Add retries, e.g., a backoff, as docs/NOPE.md says. | Add retries, e.g., a backoff, as says.
          See docs/NOPE.md, then x. | See, then x.
          It is new. docs/NOPE.md; | It is new.
          docs/NOPE.md, Then x. | Then x.
          docs/NOPE.md,then x. | Then x.
          It is new. docs/NOPE.md,then x. | It is new. Then x.
          Back off, e.g. docs/NOPE.md, and retry. | Back off, e.g., and retry.
          It ships to the U.S. docs/NOPE.md, then x. | It ships to the U.S., then x.
          e.g. docs/NOPE.md, then x. | e.g., then x.
          It is cited: docs/NOPE.md;then x. | It is cited: then x.
          docs/NOPE.md; | docs/NOPE.md;
          `a` cites docs/NOPE.md and `b`. | `a` cites and `b`.
          """)
  void aMentionIsStrippedWhereverItStands(String text, String stripped) {
    assertEquals(stripped, mentions(REACT, null, REACT_TREE).withoutUnresolvedMentions(text));
  }

  /** An image tag after a path-shaped name is not a path, and a blank description stays blank. */
  @Test
  void anImageTagAndABlankDescriptionAreLeftAlone() {
    var mentions = mentions(REACT, "", Set.of());

    assertEquals(
        "It pulls org/tools/app:latest.",
        mentions.withoutUnresolvedMentions("It pulls org/tools/app:latest."));
    assertEquals("  ", mentions.withoutUnresolvedMentions("  "));
    assertFalse(PathMentions.pathShaped("a/b.xyz"));
    assertFalse(PathMentions.pathShaped("v1.2/docs/guide.md"));
  }

  /** Each summary field is judged on its own: one that changes alone is still written back. */
  @Test
  void aSummaryFieldThatChangesAloneIsWrittenBack() {
    var mentions = mentions(REACT, "", REACT_TREE);
    var gapOnly = summary("Adds paging.", List.of("It names docs/NOPE.md."), List.of());
    var fileOnly =
        summary(
            "Adds paging.",
            List.of(),
            List.of(
                new ReviewResponse.FileSummary("react/src/loans/paging.ts", "See docs/NOPE.md.")));

    assertEquals(List.of(), mentions.screen(gapOnly, PurposeCuts.logged()).descriptionGaps());
    assertEquals(
        "", mentions.screen(fileOnly, PurposeCuts.logged()).fileSummaries().getFirst().summary());
  }

  /**
   * A one-slash directory under a changed file's top-level directory is judged ("react/src" stays,
   * "react/nope" goes); one-slash prose is not ("and/or" stays).
   */
  @Test
  void aOneSlashDirectoryUnderAChangedDirectoryIsJudged() {
    var mentions = mentions(REACT, "", REACT_TREE);

    assertEquals(
        "It edits react/src. It handles and/or.",
        mentions.withoutUnresolvedSentences(
            "It edits react/src. It moves react/nope. It handles and/or."));
  }

  /**
   * The walkthrough diagram loses an invented path and gets a near miss mapped, with its syntax
   * otherwise as written; a blank or clean diagram is returned as it was.
   */
  @Test
  void theDiagramLosesAnInventedPathAndKeepsItsSyntax() {
    var mentions = mentions(REACT, "", REACT_TREE);
    var diagram =
        "flowchart TD\n  A[\"README to docs/REACT-VIV.md\"] --> B[\"react/paging.ts rows\"]";
    var input =
        ReviewResponse.Summary.builder()
            .overallAssessment("ok")
            .prPurpose("Adds paging.")
            .walkthroughDiagram(diagram)
            .build();

    assertEquals(
        "flowchart TD\n  A[\"README to \"] --> B[\"react/src/loans/paging.ts rows\"]",
        mentions.screen(input, PurposeCuts.logged()).walkthroughDiagram());
    assertEquals("  ", mentions.withoutUnresolvedPaths("  "));
    var clean = "flowchart TD\n  A --> B";
    assertSame(clean, mentions.withoutUnresolvedPaths(clean));
  }

  /** A dotless file name such as Dockerfile is judged, bare or under a directory. */
  @Test
  void aDotlessFileNameIsJudged() {
    var files =
        List.of(
            FileDiff.builder("zig/Dockerfile")
                .status("added")
                .additions(3)
                .changes(3)
                .patch("+FROM alpine")
                .build());
    var mentions = mentions(files, "", Set.of("zig/Dockerfile"));

    assertTrue(PathMentions.pathShaped("Dockerfile"));
    assertTrue(PathMentions.pathShaped("src/Makefile"));
    assertEquals(
        "It edits the Dockerfile and zig/Dockerfile.",
        mentions.withoutUnresolvedSentences(
            "It edits the Dockerfile and zig/Dockerfile. It adds a Makefile."));
  }

  /** The one-slash directory gate reads any letter case, as every other step does. */
  @Test
  void theOneSlashDirectoryGateReadsAnyCase() {
    var mentions = mentions(REACT, "", REACT_TREE);

    assertEquals(
        "It edits REACT/src.",
        mentions.withoutUnresolvedSentences("It edits REACT/src. It moves React/nope."));
  }

  /** Stripping a mention outside a fence leaves the fence's blanks and punctuation as written. */
  @Test
  void theTidyLeavesAFenceAsWritten() {
    var mentions = mentions(ANGULAR, "", Set.of());
    var text = "The build fails:\n```\ncat  build/x.conf .\n```\nSee  docs/NOPE.md .";

    assertEquals(
        "The build fails:\n```\ncat  build/x.conf .\n```\nSee.",
        mentions.withoutUnresolvedMentions(text));
  }

  @ParameterizedTest
  @ValueSource(strings = {"~~~", "```"})
  void eitherFenceStyleProtectsPathsAndWhitespace(String fence) {
    var mentions = mentions(ANGULAR, "", Set.of());
    var block = fence + "sh\ncat  build/x.conf .\n" + fence;
    assertEquals(block, mentions.withoutUnresolvedMentions(block));
    assertEquals(block, mentions.withoutUnresolvedSentences(block));
    assertEquals(
        block + "\noutside", mentions.withoutUnresolvedMentions(block + "\noutside build/x.conf"));
    assertEquals(
        block + "\noutside", mentions.withoutUnresolvedSentences(block + "\noutside build/x.conf"));
    var unclosed = fence + "sh\ncat  build/x.conf .";
    assertEquals(unclosed, mentions.withoutUnresolvedMentions(unclosed));
  }

  @Test
  void aDifferentFenceMarkerInsideCodeDoesNotEndTheBlock() {
    var mentions = mentions(ANGULAR, "", Set.of());
    var block = "~~~sh\n```\ncat  build/x.conf .\n~~~";
    assertEquals(
        block + "\noutside", mentions.withoutUnresolvedMentions(block + "\noutside build/x.conf"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"````", "~~~~"})
  void shorterMarkersInsideLongerFencesStayByteExact(String fence) {
    var mentions = mentions(REACT, "", REACT_TREE);
    var shorter = fence.substring(0, 3);
    var block = fence + "\n" + shorter + "\ncat  build/x.conf .\n" + fence;
    assertEquals(block, mentions.withoutUnresolvedSentences(block));
    assertEquals(
        block + "\nOutside.",
        mentions.withoutUnresolvedMentions(block + "\nOutside build/missing.conf."));
    var unclosed = fence + "\n" + shorter + "\ncat  build/x.conf .";
    assertEquals(unclosed, mentions.withoutUnresolvedSentences(unclosed));
  }

  @ParameterizedTest
  @ValueSource(strings = {"```", "~~~"})
  void markersInCodeLiteralsDoNotExposePaths(String fence) {
    var mentions = mentions(ANGULAR, "", Set.of());
    var block =
        fence
            + "sh\necho \""
            + fence
            + "\"\n"
            + fence
            + "still-code\ncat  build/x.conf .\n "
            + fence
            + "\t\r\n";
    assertEquals(
        block + "Outside.",
        mentions.withoutUnresolvedMentions(block + "Outside build/missing.conf."));
    assertEquals(block, mentions.withoutUnresolvedSentences(block));
  }

  @ParameterizedTest
  @ValueSource(strings = {"````", "~~~~"})
  void listFencesIgnoreInnerQuotedShorterAndMixedMarkers(String fence) {
    var mentions = mentions(ANGULAR, "", Set.of());
    for (var opener : List.of("- ", "* ", "+ ", "12. ", "1) ", "> - ")) {
      var quote = opener.startsWith(">") ? "> " : "";
      var block =
          opener
              + fence
              + "sh\n"
              + quote
              + "  "
              + fence.substring(0, 3)
              + "\n"
              + quote
              + "  "
              + (fence.startsWith("~") ? "````" : "~~~~")
              + "\n"
              + quote
              + "  > "
              + fence
              + "\n"
              + quote
              + "  cat  build/x.conf .\n"
              + quote
              + "  "
              + fence;
      assertEquals(
          block + "\nOutside.",
          mentions.withoutUnresolvedMentions(block + "\nOutside build/missing.conf."));
      assertEquals(block, mentions.withoutUnresolvedSentences(block));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"```a``` ", "```a``` prose ", "```a```\n"})
  void manyInlineTripleBacktickSpansKeepTheFenceScanBounded(String span) {
    var text = span.repeat(160_000);
    assertTimeout(
        Duration.ofSeconds(2), () -> assertEquals(160_000, MarkdownFences.spans(text).size()));
  }

  /**
   * #1095, react ThrillhouseBot-test findings 4253757630 and 4253703799, scala 4253758247: a name
   * the finding put in a code span is quoted on purpose, often because it is missing, so it stays
   * where cutting it left "no is added anywhere" or "lists `dist/`, not.".
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "No `package-lock.json` is added anywhere under react/. Commit a `package-lock.json` and"
            + " switch both installs to `npm ci`.",
        "The diff's own react/.gitignore confirms this: it lists `dist/`, not `build/`.",
        "Neither collection is synchronized anywhere in `HoldRegister.scala`."
      })
  void aNameInACodeSpanStaysInAFindingsDescription(String description) {
    var react =
        List.of(
            FileDiff.builder("react/Dockerfile")
                .status("added")
                .additions(1)
                .changes(1)
                .patch("+RUN npm install")
                .build(),
            FileDiff.builder("react/.gitignore")
                .status("added")
                .additions(1)
                .changes(1)
                .patch("+dist/")
                .build());
    var response = ReviewResponse.builder().findings(List.of(finding(description))).build();

    assertSame(response, mentions(react, "", Set.of("react/Dockerfile")).screen(response));
  }

  /** Backticks inside a fenced block open no code span: a mention after the block is judged. */
  @Test
  void backticksInAFenceDoNotShieldAMentionAfterIt() {
    assertEquals(
        "```\n`x`\n```\nSee.",
        mentions(REACT, null, REACT_TREE)
            .withoutUnresolvedMentions("```\n`x`\n```\nSee docs/NOPE.md."));
  }

  private static ReviewResponse.Finding findingOn(
      String file, String description, String suggestionOld, String suggestionNew) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("medium")
        .file(file)
        .line(14)
        .title("Image never builds")
        .description(description)
        .suggestionOld(suggestionOld)
        .suggestionNew(suggestionNew)
        .build();
  }

  /** The c pull request (ThrillhouseBot-test#277): its README links the docs relatively. */
  private static final List<FileDiff> C =
      List.of(
          FileDiff.builder("c/docs/CONFIG-C.md")
              .status("added")
              .additions(9)
              .changes(9)
              .patch("+# Configuration")
              .build(),
          FileDiff.builder("c/src/config.c")
              .status("added")
              .additions(40)
              .changes(40)
              .patch("+int parse_sites(void)")
              .build(),
          FileDiff.builder("c/README.md")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("+See docs/CONFIG-C.md for settings.")
              .build());

  /**
   * #1094, c #277 and node #278: a path missing its language folder is mapped onto the one changed
   * file that ends with it, even though a patch quotes the short form.
   */
  @Test
  void aSuffixOnlyPathIsMappedOntoTheOneChangedFileEndingWithIt() {
    var node =
        List.of(
            FileDiff.builder("node/src/config.ts")
                .status("added")
                .additions(30)
                .changes(30)
                .patch("+export function load()")
                .build(),
            FileDiff.builder("node/README.md")
                .status("modified")
                .additions(1)
                .changes(1)
                .patch("+Settings live in src/config.ts.")
                .build());
    var c =
        findingOn(
            "c/src/config.c",
            "docs/CONFIG-C.md documents the key only as a comma-separated list.",
            null,
            null);
    var n =
        findingOn(
            "node/src/config.ts", "The binding in src/config.ts splits on commas.", null, null);

    var screenedC =
        mentions(C, "", Set.of()).screen(ReviewResponse.builder().findings(List.of(c)).build());
    var screenedNode =
        mentions(node, "", Set.of()).screen(ReviewResponse.builder().findings(List.of(n)).build());

    assertEquals(
        "c/docs/CONFIG-C.md documents the key only as a comma-separated list.",
        screenedC.findings().getFirst().description());
    assertEquals(
        "The binding in node/src/config.ts splits on commas.",
        screenedNode.findings().getFirst().description());
  }

  /** A suffix two changed files end with names neither, so it is judged as before. */
  @Test
  void aSuffixOfSeveralChangedFilesIsNotMapped() {
    var both =
        List.of(
            FileDiff.builder("c/docs/CONFIG.md")
                .status("added")
                .additions(1)
                .changes(1)
                .patch("+# C")
                .build(),
            FileDiff.builder("go/docs/CONFIG.md")
                .status("added")
                .additions(1)
                .changes(1)
                .patch("+# Go")
                .build(),
            FileDiff.builder("README.md")
                .status("modified")
                .additions(1)
                .changes(1)
                .patch("+See docs/CONFIG.md.")
                .build());
    var text = "docs/CONFIG.md lists the key.";

    assertSame(text, mentions(both, "", Set.of()).withoutUnresolvedMentions(text));
  }

  /** #1180: a root Dockerfile copies a file only web/ holds; the build runs from the root. */
  private static final List<FileDiff> ROOT_CONTEXT =
      List.of(
          FileDiff.builder("Dockerfile")
              .status("added")
              .additions(1)
              .changes(1)
              .patch("+COPY conf/site.conf /etc/app/")
              .build(),
          FileDiff.builder("web/conf/site.conf")
              .status("added")
              .additions(1)
              .changes(1)
              .patch("+server {}")
              .build());

  private static ReviewResponse screenedRootContext(ReviewResponse response) {
    return mentions(
            ROOT_CONTEXT,
            "Build from the repository root with docker build .",
            Set.of("Dockerfile", "web/conf/site.conf"))
        .screen(response);
  }

  /**
   * #1180: a path the finding's file writes as it stands keeps its spelling, so a missing {@code
   * COPY} source is not completed into the one changed file that exists; the finding, its severity
   * and its suggestion stay as raised.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The COPY source conf/site.conf does not exist.",
        "The COPY source `conf/site.conf` does not exist."
      })
  void aPathTheFindingsFileWritesAsItStandsIsNotCompleted(String description) {
    var raised =
        findingOn(
            "Dockerfile",
            description,
            "COPY conf/site.conf /etc/app/",
            "COPY web/conf/site.conf /etc/app/");
    var response = ReviewResponse.builder().findings(List.of(raised)).build();

    assertSame(response, screenedRootContext(response));
  }

  /**
   * #1180: the same mention is still completed where the finding's file does not write it as it
   * stands: on another changed file, or on a line naming the longer path.
   */
  @Test
  void aShortenedPathTheFindingsFileDoesNotWriteIsStillCompleted() {
    var onTheConf =
        findingOn("web/conf/site.conf", "conf/site.conf sets no server name.", null, null);
    var longer =
        List.of(
            FileDiff.builder("Dockerfile")
                .status("added")
                .additions(1)
                .changes(1)
                .patch("+COPY web/conf/site.conf /etc/app/")
                .build(),
            FileDiff.builder("web/conf/site.conf")
                .status("added")
                .additions(1)
                .changes(1)
                .patch("+server {}")
                .build());
    var onTheDockerfile =
        findingOn("Dockerfile", "The COPY source conf/site.conf is never read.", null, null);

    assertEquals(
        "web/conf/site.conf sets no server name.",
        screenedRootContext(ReviewResponse.builder().findings(List.of(onTheConf)).build())
            .findings()
            .getFirst()
            .description());
    assertEquals(
        "The COPY source web/conf/site.conf is never read.",
        mentions(longer, "", Set.of())
            .screen(ReviewResponse.builder().findings(List.of(onTheDockerfile)).build())
            .findings()
            .getFirst()
            .description());
  }

  /** The angular pull request (#301): angular.json names its entry point from the project root. */
  private static final List<FileDiff> ANGULAR_BUILD =
      List.of(
          FileDiff.builder("angular/Dockerfile")
              .status("added")
              .additions(1)
              .changes(1)
              .patch("+RUN npm run build")
              .build(),
          FileDiff.builder("angular/angular.json")
              .status("added")
              .additions(1)
              .changes(1)
              .patch("+            \"browser\": \"src/main.ts\",")
              .build(),
          FileDiff.builder("angular/src/main.ts")
              .status("added")
              .additions(1)
              .changes(1)
              .patch("+bootstrapApplication(App);")
              .build(),
          FileDiff.builder("angular/README.md")
              .status("added")
              .additions(1)
              .changes(1)
              .patch("+The app starts at src/main.ts:3.")
              .build());

  /**
   * Angular ThrillhouseBot-test#301: a code span quoting angular.json's line keeps the path as the
   * line writes it, in a finding and in summary text; the same path outside such a quote, alone in
   * a code span, or in a span no patch holds is still completed.
   */
  @Test
  void aCodeSpanQuotingAChangedLineKeepsItsPath() {
    var mentions = mentions(ANGULAR_BUILD, "", Set.of());
    var quoting =
        findingOn(
            "angular/Dockerfile",
            "angular.json lists only `\"browser\": \"src/main.ts\"` and no assets.",
            null,
            null);
    var response = ReviewResponse.builder().findings(List.of(quoting)).build();

    assertSame(response, mentions.screen(response));
    assertEquals(
        "The build reads `\"browser\": \"src/main.ts\",` from angular.json.",
        mentions.withoutUnresolvedMentions(
            "The build reads `\"browser\": \"src/main.ts\",` from angular.json."));
    assertEquals(
        "angular/src/main.ts never imports the zone package, and `angular/src/main.ts` is the entry point.",
        mentions.withoutUnresolvedMentions(
            "src/main.ts never imports the zone package, and `src/main.ts` is the entry point."));
    assertEquals(
        "It needs `import 'zone.js'` in `angular/src/main.ts`, as `browser = angular/src/main.ts`"
            + " shows.",
        mentions.withoutUnresolvedMentions(
            "It needs `import 'zone.js'` in `src/main.ts`, as `browser = src/main.ts` shows."));
    assertEquals(
        "Neither `'angular/src/main.ts'` nor `entry=angular/src/main.ts` is in a patch.",
        mentions.withoutUnresolvedMentions(
            "Neither `'src/main.ts'` nor `entry=src/main.ts` is in a patch."));
    assertEquals(
        "The README says `src/main.ts:3`; the bootstrap is at `angular/src/main.ts:1`.",
        mentions.withoutUnresolvedMentions(
            "The README says `src/main.ts:3`; the bootstrap is at `src/main.ts:1`."));
  }

  /** The zig pull request (#274): the Dockerfile copies the artifact under its own name. */
  private static final List<FileDiff> ZIG_IMAGE =
      List.of(
          FileDiff.builder("zig/Dockerfile")
              .status("added")
              .additions(3)
              .changes(3)
              .patch(
                  """
              @@ -0,0 +1,3 @@
              +FROM alpine:3.20
              +COPY --from=build /src/zig-out/bin/gcompact-server /usr/local/bin/gcompact-server
              +ENTRYPOINT ["/usr/local/bin/gcompact-server"]
              \\ No newline at end of file""")
              .build());

  /**
   * #1094, zig #274: a quoted Dockerfile line with a destination the line does not hold gets the
   * one the line holds; the finding and its suggestion stay.
   */
  @Test
  void aQuotedLineWithAPathItDoesNotHoldGetsTheLinesPath() {
    var raised =
        findingOn(
            "zig/Dockerfile",
            "`COPY --from=build /src/zig-out/bin/gcompact-server"
                + " /usr/local/bin/gcompressed-server` therefore fails at build time.",
            "COPY --from=build /src/zig-out/bin/gcompact-server /usr/local/bin/gcompact-server",
            "COPY --from=build /src/zig-out/bin/gcompact /usr/local/bin/gcompact");

    var screened =
        mentions(ZIG_IMAGE, "", Set.of())
            .screen(ReviewResponse.builder().findings(List.of(raised)).build());

    var kept = screened.findings().getFirst();
    assertEquals(
        "`COPY --from=build /src/zig-out/bin/gcompact-server /usr/local/bin/gcompact-server`"
            + " therefore fails at build time.",
        kept.description());
    assertEquals(raised.suggestionNew(), kept.suggestionNew(), "a new destination is not checked");
  }

  /** Spans that are not quotes of the file, or quote it exactly, are left as written. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The binary lands in `/usr/local/bin/gcompressed-server` instead.",
        "`COPY --from=build /src/zig-out/bin/gcompact-server /usr/local/bin/gcompact-server` fails.",
        "`ADD /opt/app/server /srv/server` is not in the file.",
        "No span at all names /usr/local/bin/gcompressed-server.",
        "```\nCOPY --from=build /src/zig-out/bin/gcompact-server /usr/local/bin/x\n```"
      })
  void aSpanThatIsNotAMisquoteIsLeftAlone(String description) {
    var mentions = mentions(ZIG_IMAGE, "", Set.of());

    assertSame(description, mentions.withQuotedPathsCorrected(description, "zig/Dockerfile"));
    assertSame(description, mentions.withQuotedPathsCorrected(description, "zig/build.zig"));
    assertNull(mentions.withQuotedPathsCorrected(null, "zig/Dockerfile"));
    // A finding with no file, which a model can raise, is left as written.
    assertSame(description, mentions.withQuotedPathsCorrected(description, null));
  }

  /** A misquote that two paths of the file would fit is left as written: neither is known. */
  @Test
  void aMisquoteTwoPathsFitIsLeftAlone() {
    var twice =
        List.of(
            FileDiff.builder("Dockerfile")
                .status("added")
                .additions(2)
                .changes(2)
                .patch("+RUN install /opt/a/bin/tool\n+RUN install /opt/b/bin/tool")
                .build());
    var description = "`RUN install /opt/c/bin/tool` fails.";

    assertSame(
        description,
        mentions(twice, "", Set.of()).withQuotedPathsCorrected(description, "Dockerfile"));
  }

  /** The kotlin pull request (#276): the image holds one jar under /app. */
  private static final List<FileDiff> KOTLIN_IMAGE =
      List.of(
          FileDiff.builder("kotlin/Dockerfile")
              .status("added")
              .additions(2)
              .changes(2)
              .patch(
                  """
              +COPY --from=build /app/target/desk-invoicer-1.0.0.jar /app/invoicer.jar
              +ENTRYPOINT ["java", "-jar", "/app/invoicer.jar"]""")
              .build());

  /**
   * #1094, kotlin #276: a suggestion putting /app/lib/* on the classpath, which nothing creates,
   * loses its suggestion; the finding stays with its anchor quote.
   */
  @Test
  void aSuggestionGlobbingADirectoryNothingNamesIsDropped() {
    var raised =
        findingOn(
            "kotlin/Dockerfile",
            "The jar bundles no dependencies, so the container fails at start.",
            "ENTRYPOINT [\"java\", \"-jar\", \"/app/invoicer.jar\"]",
            "ENTRYPOINT [\"java\", \"-cp\", \"/app/invoicer.jar:/app/lib/*\","
                + " \"cowork.invoicing.MainKt\"]");

    var screened =
        mentions(KOTLIN_IMAGE, "", Set.of())
            .screen(ReviewResponse.builder().findings(List.of(raised)).build());

    assertEquals(1, screened.findings().size());
    var kept = screened.findings().getFirst();
    assertNull(kept.suggestionNew());
    assertEquals(raised.suggestionOld(), kept.suggestionOld());
    assertEquals(raised.description(), kept.description());
    assertEquals(raised.title(), kept.title());
  }

  /** A glob over a directory the patch or the replaced lines name keeps its suggestion. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "ENTRYPOINT [\"java\", \"-cp\", \"/app/*\", \"cowork.invoicing.MainKt\"]",
        "ENTRYPOINT [\"java\", \"-cp\", \"/app/target/*\", \"cowork.invoicing.MainKt\"]",
        "ENTRYPOINT [\"java\", \"-jar\", \"/app/invoicer.jar\", \"--trace\"]",
        "ENTRYPOINT [\"java\", \"-jar\", \"/app/invoicer.jar\"] # see https://x.example/a/b.md",
        "ENTRYPOINT [\"java\", \"-jar\", \"/app/invoicer.jar\"] # see https://registry.example/r/*",
        "ENTRYPOINT [\"java\", \"-jar\", \"/app/invoicer.jar\"] # see file:///srv/releases/*",
        ""
      })
  void aSuggestionNamingWhatExistsIsKept(String suggestion) {
    var raised =
        findingOn(
            "kotlin/Dockerfile",
            "The jar bundles no dependencies.",
            "ENTRYPOINT [\"java\", \"-jar\", \"/app/invoicer.jar\"]",
            suggestion);
    var response = ReviewResponse.builder().findings(List.of(raised)).build();

    assertSame(response, mentions(KOTLIN_IMAGE, "", Set.of()).screen(response));
  }

  /**
   * A suggestion naming a repository file nothing resolves loses its suggestion; one naming a file
   * of the repository, or the file it replaces, keeps it.
   */
  @Test
  void aSuggestionNamingAFileNothingResolvesIsDropped() {
    var mentions = mentions(ANGULAR, "", Set.of("angular/nginx.conf"));
    var invented =
        findingOn("angular/Dockerfile", "No config is copied.", null, "COPY ops/site.conf /etc/x/");
    var existing =
        findingOn("angular/Dockerfile", "No config is copied.", null, "COPY nginx.conf /etc/x/");
    var replaced =
        findingOn(
            "angular/Dockerfile",
            "Wrong destination.",
            "COPY ops/site.conf /etc/y/",
            "COPY ops/site.conf /etc/x/");

    var screened =
        mentions.screen(
            ReviewResponse.builder().findings(List.of(invented, existing, replaced)).build());

    assertEquals(3, screened.findings().size());
    assertNull(screened.findings().get(0).suggestionNew());
    assertEquals("COPY nginx.conf /etc/x/", screened.findings().get(1).suggestionNew());
    assertEquals("COPY ops/site.conf /etc/x/", screened.findings().get(2).suggestionNew());
  }

  /**
   * What a suggestion creates or does not name as a file is not judged: a COPY or ADD destination,
   * relative or absolute, a directory, a volume mapping. A dotless file name it relies on is.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          COPY nginx.conf conf/site.conf | true
          COPY ["nginx.conf", "conf/site.conf"] | true
          add nginx.conf conf/site.conf | true
          COPY --from=build /app/target/service.war /usr/local/tomcat/webapps/ROOT.war | true
          COPY src/ /app/src/ | true
          volumes: [conf/app.yml:/etc/app.yml] | true
          RUN cp nginx.conf conf/app.conf | true
          RUN cp nginx.conf conf/app.conf # place the config next to the jar | true
          RUN cat mkdir.txt conf/site.conf | false
          RUN mkdir -p conf && cp nginx.conf conf/app.conf && echo ok | true
          RUN sudo install -m 644 nginx.conf "conf/app.conf"; true | true
          echo listen > conf/app.conf | true
          RUN ln -s conf/site.conf | true
          RUN java -jar lib/a/b/run.war --serve bin/x/y/run | true
          RUN docker build -f ops/Dockerfile . | false
          COPY conf/site.conf nginx.conf | false
          RUN cp conf/site.conf /etc/x | false
          RUN cat conf/site.conf && cp nginx.conf conf/app.conf | false
          """)
  void aSuggestionIsJudgedOnlyByWhatItReliesOn(String suggestion, boolean kept) {
    var raised = findingOn("angular/Dockerfile", "No config is copied.", null, suggestion);

    var screened =
        mentions(ANGULAR, "", Set.of("angular/nginx.conf"))
            .screen(ReviewResponse.builder().findings(List.of(raised)).build());

    assertEquals(kept ? suggestion : null, screened.findings().getFirst().suggestionNew());
  }

  /** A misquote is corrected whichever side of the path the quoted code is on. */
  @Test
  void aMisquoteIsCorrectedWithTheCodeAfterThePath() {
    var image =
        List.of(
            FileDiff.builder("Dockerfile")
                .status("added")
                .additions(2)
                .changes(2)
                // A blank line, as a hand-edited patch can carry, is no code line.
                .patch("+FROM alpine:3.20\n\n+RUN /usr/local/bin/gcompact-server --check")
                .build());

    assertEquals(
        "`/usr/local/bin/gcompact-server --check` fails.",
        mentions(image, "", Set.of())
            .withQuotedPathsCorrected("`/usr/local/bin/gcompressed --check` fails.", "Dockerfile"));
  }

  /** A span inside a fenced block is the block's code, not a quote to correct. */
  @Test
  void aSpanInAFenceIsLeftAlone() {
    var description =
        "```\n`COPY --from=build /src/zig-out/bin/gcompact-server /usr/local/bin/x`\n```";

    assertSame(
        description,
        mentions(ZIG_IMAGE, "", Set.of()).withQuotedPathsCorrected(description, "zig/Dockerfile"));
  }

  /**
   * A suggestion over several lines is judged line by line, and a glob over a directory its own new
   * lines make keeps the suggestion.
   */
  @Test
  void aSuggestionOverSeveralLinesIsJudgedLineByLine() {
    var made =
        findingOn(
            "kotlin/Dockerfile",
            "The jar bundles no dependencies.",
            "ENTRYPOINT [\"java\", \"-jar\", \"/app/invoicer.jar\"]",
            "RUN mkdir -p /app/lib\nENTRYPOINT [\"java\", \"-cp\", \"/app/lib/*\", \"Main\"]");
    var copied =
        findingOn(
            "kotlin/Dockerfile",
            "No config is copied.",
            null,
            "COPY nginx.conf conf/site.conf\nRUN cat conf/missing.conf\nUSER app");
    var response = ReviewResponse.builder().findings(List.of(made, copied)).build();

    var screened = mentions(KOTLIN_IMAGE, "", Set.of("kotlin/nginx.conf")).screen(response);

    assertEquals(made.suggestionNew(), screened.findings().get(0).suggestionNew());
    assertNull(screened.findings().get(1).suggestionNew());
  }

  /** A destination on a continuation line belongs to the instruction the lines above open. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "RUN cp nginx.conf \\\n    conf/app.conf",
        "COPY nginx.conf \\\n  conf/site.conf",
        "RUN apt-get update && \\\n  mkdir -p conf && \\\n  cp nginx.conf conf/app.conf"
      })
  void aDestinationOnAContinuationLineKeepsTheSuggestion(String suggestion) {
    var raised = findingOn("angular/Dockerfile", "No config is copied.", null, suggestion);

    var screened =
        mentions(ANGULAR, "", Set.of("angular/nginx.conf"))
            .screen(ReviewResponse.builder().findings(List.of(raised)).build());

    assertEquals(suggestion, screened.findings().getFirst().suggestionNew());
  }

  /**
   * A glob over a directory only the suggestion names is kept when the suggestion writes the
   * directory, not when it only reads it or repeats the glob.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          RUN mkdir -p /app/lib && cp /app/*.jar /app/lib/ && java -cp '/app/lib/*' Main | true
          COPY lib/ /app/lib/ | true
          RUN bash -c 'mkdir -p /app/lib && java -cp /app/lib/* Main' | true
          ENTRYPOINT ["sh", "-c", "mkdir -p /app/lib && java -cp '/app/lib/*' Main"] | true
          RUN ls /* /opt* && ls /app/lib/* | false
          RUN ls /app/lib/* ; mkdir /app/lib | true
          RUN ls /app/lib && cp /app/lib/* /out/ | false
          RUN cp /app/lib/* /out/; cp /app/lib/* /out2/ | false
          RUN mkdir -p /srv/app/lib && cp /app/lib/* /out/ | false
          """)
  void aGlobKeepsItsSuggestionOnlyWhenTheSuggestionWritesItsDirectory(
      String suggestion, boolean kept) {
    var raised =
        findingOn("kotlin/Dockerfile", "The jar bundles no dependencies.", null, suggestion);

    var screened =
        mentions(KOTLIN_IMAGE, "", Set.of())
            .screen(ReviewResponse.builder().findings(List.of(raised)).build());

    assertEquals(kept ? suggestion : null, screened.findings().getFirst().suggestionNew());
  }

  /** A finding that names a renamed file by its earlier path is checked against its patch. */
  @Test
  void aQuoteOnARenamedFilesEarlierPathIsCorrected() {
    var renamed =
        List.of(
            FileDiff.builder("ops/server.Dockerfile")
                .status("renamed")
                .additions(1)
                .changes(1)
                .patch("+COPY --from=build /out/app /usr/local/bin/app-server")
                .previousFilename("Dockerfile")
                .build());

    assertEquals(
        "`COPY --from=build /out/app /usr/local/bin/app-server` fails.",
        mentions(renamed, "", Set.of())
            .withQuotedPathsCorrected(
                "`COPY --from=build /out/app /usr/local/bin/app-srv` fails.", "Dockerfile"));
  }

  /** A quote the description wrapped onto a second line is the same quote. */
  @Test
  void aWrappedMisquoteIsCorrected() {
    var mentions = mentions(ZIG_IMAGE, "", Set.of());

    assertEquals(
        "`COPY --from=build /src/zig-out/bin/gcompact-server /usr/local/bin/gcompact-server`"
            + " therefore fails.",
        mentions.withQuotedPathsCorrected(
            "`COPY --from=build /src/zig-out/bin/gcompact-server\n"
                + "  /usr/local/bin/gcompressed-server` therefore fails.",
            "zig/Dockerfile"));
    var wrappedExact =
        "`COPY --from=build /src/zig-out/bin/gcompact-server\n/usr/local/bin/gcompact-server` ok.";
    assertSame(wrappedExact, mentions.withQuotedPathsCorrected(wrappedExact, "zig/Dockerfile"));
    var paragraphs = "`COPY --from=build\n\n/usr/local/bin/gcompressed-server` fails.";
    assertSame(paragraphs, mentions.withQuotedPathsCorrected(paragraphs, "zig/Dockerfile"));
  }

  /** A glob with a name pattern after the directory reads the same directory. */
  @Test
  void aNamePatternGlobIsJudgedByItsDirectory() {
    var raised =
        findingOn(
            "kotlin/Dockerfile",
            "The jar bundles no dependencies.",
            null,
            "RUN cp /app/lib/serv*.jar /out/");

    var screened =
        mentions(KOTLIN_IMAGE, "", Set.of())
            .screen(ReviewResponse.builder().findings(List.of(raised)).build());

    assertNull(screened.findings().getFirst().suggestionNew());
  }

  /**
   * An absolute file the suggestion relies on, in a directory the change populates, must be named
   * somewhere; one in a directory nothing names (the base image's) cannot be judged and is kept.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          ENTRYPOINT ["java", "-jar", "/app/missing.jar"] | false
          ENTRYPOINT ["java", "-jar", "/app/target/desk-invoicer-1.0.0.jar"] | true
          CMD ["java", "-jar", "/opt/tool/run.jar"] | true
          COPY nginx.conf /app/nginx.conf | true
          RUN java -jar /app/invoicer.jar --check | true
          RUN /app/bin/start | true
          """)
  void anAbsoluteFileInADirectoryTheChangePopulatesMustBeNamed(String suggestion, boolean kept) {
    var raised =
        findingOn(
            "kotlin/Dockerfile",
            "The image starts the wrong jar.",
            "ENTRYPOINT [\"java\", \"-jar\", \"/app/invoicer.jar\"]",
            suggestion);

    var screened =
        mentions(KOTLIN_IMAGE, "", Set.of("kotlin/nginx.conf"))
            .screen(ReviewResponse.builder().findings(List.of(raised)).build());

    assertEquals(kept ? suggestion : null, screened.findings().getFirst().suggestionNew());
  }

  /**
   * A code span holding a run of 400,000 blanks and no line break. Looking for a wrapped line used
   * to start at every blank and read the rest of the run: 32,000 took 2 seconds.
   */
  @Test
  void aLongRunOfBlanksInACodeSpanIsReadOnce() {
    var mentions = mentions(ZIG_IMAGE, "", Set.of());
    var description = "`RUN" + " ".repeat(400_000) + "install` is not in the file.";

    assertSame(
        description,
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () -> mentions.withQuotedPathsCorrected(description, "zig/Dockerfile")));
  }

  /**
   * Two breaks with only blanks between them: the second break's blanks belong to the first match.
   * Each break still reads as one blank.
   */
  @Test
  void aBreakRightAfterAnotherIsReadAsABlankToo() {
    assertEquals("RUN  install", PathMentions.onOneLine("RUN \n \n install"));
    assertEquals("a   b", PathMentions.onOneLine("a\n\n\t\nb"));
  }

  /**
   * Every string of up to eight characters over a blank, a tab, a break and a letter comes out as a
   * plain left-to-right reading leaves it: each break, with the blanks around it, is one blank.
   */
  @Test
  void aSpanIsPutOnOneLineAsAPlainReadingPutsIt() {
    char[] alphabet = {' ', '\t', '\n', 'a'};
    for (int length = 0; length <= 8; length++) {
      var chars = new char[length];
      int combinations = 1 << (2 * length);
      for (int code = 0; code < combinations; code++) {
        for (int at = 0; at < length; at++) {
          chars[at] = alphabet[(code >> (2 * at)) & 3];
        }
        var span = new String(chars);
        assertEquals(readOnOneLine(span), PathMentions.onOneLine(span));
      }
    }
  }

  /** What {@link PathMentions#onOneLine} is held to, written without a pattern. */
  private static String readOnOneLine(String span) {
    var out = new StringBuilder();
    int at = 0;
    while (at < span.length()) {
      int blanksEnd = skipBlanks(span, at);
      if (blanksEnd < span.length() && span.charAt(blanksEnd) == '\n') {
        out.append(' ');
        at = skipBlanks(span, blanksEnd + 1);
      } else {
        int end = Math.max(blanksEnd, at + 1);
        out.append(span, at, end);
        at = end;
      }
    }
    return out.toString();
  }

  private static int skipBlanks(String span, int from) {
    int at = from;
    while (at < span.length() && (span.charAt(at) == ' ' || span.charAt(at) == '\t')) {
      at++;
    }
    return at;
  }

  /**
   * A description holding 400,000 characters of letters joined by full stops or hyphens, which a
   * URL scheme may hold, with no {@code ://} after them. Looking for a URL used to start at every
   * letter and read the rest of the run: 32,000 characters took 1.7 seconds.
   */
  @ParameterizedTest
  @ValueSource(strings = {"a.", "a-", "b+"})
  void aLongRunOfSchemeCharactersIsReadOnce(String unit) {
    var mentions = mentions(ZIG_IMAGE, "", Set.of());
    var description = "See " + unit.repeat(200_000) + " for the image.";

    assertSame(
        description,
        assertTimeoutPreemptively(
            Duration.ofSeconds(10), () -> mentions.withoutUnresolvedPaths(description)));
  }

  /** The pattern URLs were found with before, which {@link PathMentions#urlSpans} is held to. */
  private static final Pattern URL_BEFORE =
      Pattern.compile("(?i)\\b(?:[a-z][a-z0-9+.-]*+://|www\\.)[^\\s<>()\\[\\]`\"']++");

  /**
   * What the random texts are made of: the two openings of a URL, the characters a scheme may and
   * may not hold, what ends a URL, and a combining mark.
   */
  private static final String[] URL_PIECES = {
    "://", "://", "www.", "WwW.", "a", "Z", "h", "7", "_", ".", "-", "+", "/", ":", "é", "\u212A",
    " ", "\n", "(", "]", "'", "`", "<", "\u000B", "\u00A0", "\u0301"
  };

  private static List<String> spansBefore(String text) {
    var spans = new ArrayList<String>();
    var url = URL_BEFORE.matcher(text);
    while (url.find()) {
      spans.add(url.start() + "-" + url.end());
    }
    return spans;
  }

  private static List<String> spansNow(String text) {
    return PathMentions.urlSpans(text).stream().map(span -> span[0] + "-" + span[1]).toList();
  }

  @Test
  void aUrlStartsAtTheFirstLetterItsSchemeCanStartAt() {
    assertEquals(List.of("4-20"), spansNow("See https://x.io/a/b (the docs)."));
    // A scheme starts at a letter no word character precedes: after the plus sign, the digit's
    // word is over at the full stop, and an underscore is a word character.
    assertEquals(List.of("1-6"), spansNow("+a://x"));
    assertEquals(List.of("3-8"), spansNow("1a.b://x"));
    assertEquals(List.of(), spansNow("_a://x"));
    // Nothing after the slashes, so the address is read as one that opens with "www.".
    assertEquals(List.of("0-8"), spansNow("www.a://"));
    assertEquals(List.of("2-7"), spansNow("a.WWW.x a:// www."));
    // A combining mark on a letter is part of the letter's word; on anything else it is not.
    assertEquals(List.of(), spansNow("e\u0301\u0301www.x"));
    assertEquals(List.of("2-7"), spansNow("-\u0301www.x"));
    assertEquals(List.of("1-6"), spansNow("\u0301www.x"));
  }

  /**
   * The rule the file names of a description gap start by, read at a URL's start: a combining mark
   * is a word character on a letter or digit, and on nothing else.
   */
  @ParameterizedTest
  @MethodSource("urlsBesideACombiningMark")
  void aCombiningMarkIsPartOfAWordOnlyOnALetterOrDigit(String text, List<String> spans) {
    assertEquals(spans, spansBefore(text), () -> "the URLs the pattern found in: " + text);
    assertSpansAsBefore(text);
  }

  private static void assertSpansAsBefore(String text) {
    assertEquals(spansBefore(text), spansNow(text), () -> "the URLs of: " + text);
  }

  private static Stream<Arguments> urlsBesideACombiningMark() {
    return Stream.of(
        Arguments.of("e\u0301www.x", List.of()),
        Arguments.of("e\u0301\u0301www.x", List.of()),
        Arguments.of("7\u0301www.x", List.of()),
        Arguments.of("-\u0301www.x", List.of("2-7")),
        Arguments.of("\u0301www.x", List.of("1-6")),
        Arguments.of("e\u0301-www.x", List.of("3-8")),
        Arguments.of("e\u0301a-www.x", List.of("4-9")));
  }

  @Test
  void randomTextsHoldTheUrlsThePatternFoundInThem() {
    var random = new Random(1501);
    for (int round = 0; round < 150_000; round++) {
      var text = new StringBuilder();
      int pieces = random.nextInt(16);
      for (int piece = 0; piece < pieces; piece++) {
        text.append(URL_PIECES[random.nextInt(URL_PIECES.length)]);
      }
      var written = text.toString();
      assertSpansAsBefore(written);
    }
  }

  /** A combining mark. */
  private static final String ACUTE = "\u0301";

  /**
   * What the texts about combining marks are made of: the two openings of a URL, word characters,
   * letters and digits of other scripts, and marks of every kind, in and beyond the basic plane,
   * whole and as the halves of a pair.
   */
  private static final String[] MARK_PIECES = {
    "www.",
    "://",
    "a",
    "h",
    "_",
    "7",
    "-",
    " ",
    "é",
    "\u0663",
    ACUTE,
    "\u0300",
    "\u0903",
    "\u20DD",
    "\uD834\uDD67",
    "\uD835\uDC00",
    "\uD834",
    "\uDD67"
  };

  @Test
  void randomTextsOfCombiningMarksHoldTheUrlsThePatternFoundInThem() {
    var random = new Random(1523);
    for (int round = 0; round < 150_000; round++) {
      var text = new StringBuilder();
      int pieces = random.nextInt(12);
      for (int piece = 0; piece < pieces; piece++) {
        text.append(MARK_PIECES[random.nextInt(MARK_PIECES.length)]);
      }
      var written = text.toString();
      assertSpansAsBefore(written);
    }
  }

  /**
   * 400,000 characters of combining marks, as one run or as a mark on every letter. A letter looks
   * back over the marks right before it and no further, so each mark is read once.
   */
  @ParameterizedTest
  @ValueSource(ints = {1, 7, 400_000})
  void aLongRunOfCombiningMarksIsReadOnce(int run) {
    var marked = (ACUTE.repeat(run) + "h").repeat(400_000 / run);
    var onALetter = "e" + marked + "ttp://x.io";
    var onAHyphen = "-" + ACUTE.repeat(400_000) + "www.x";

    assertEquals(
        List.of(), assertTimeoutPreemptively(Duration.ofSeconds(10), () -> spansNow(onALetter)));
    assertEquals(
        List.of("400001-400006"),
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> spansNow(onAHyphen)));
  }

  private static int longestRunOfMarks(String text) {
    int longest = 0;
    int run = 0;
    for (int i = 0; i < text.length(); i++) {
      run = Character.getType(text.charAt(i)) == Character.NON_SPACING_MARK ? run + 1 : 0;
      longest = Math.max(longest, run);
    }
    return longest;
  }

  /**
   * Text comes in with its runs of combining marks cut, and taking a path out from between two runs
   * joins them: what is handed on is cut again, as every reader that takes text out does.
   */
  @ParameterizedTest
  @ValueSource(strings = {"src/gone/Missing.java", "`src/gone/Missing.java`", " lib/none.ts "})
  void takingAnUnresolvedPathOutFromBetweenTwoRunsOfMarksLeavesNoLongerRun(String path) {
    var mentions = mentions(REACT, "", REACT_TREE);
    var marks = "\u0301".repeat(CombiningMarks.MAX_RUN);
    var diagram = "flowchart TD\n  A[\"a" + (marks + path).repeat(40) + marks + "\"] --> B";
    assertEquals(CombiningMarks.MAX_RUN, longestRunOfMarks(diagram));

    var screened = mentions.withoutUnresolvedPaths(diagram);

    assertFalse(screened.contains("Missing.java") || screened.contains("none.ts"), screened);
    assertEquals(CombiningMarks.MAX_RUN, longestRunOfMarks(screened), screened);
  }
}
