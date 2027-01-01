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
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.ArtifactZipFetcher;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubTokenReads;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Unit tests for {@link PatchCoverageResolver} — sourcing the repository's own coverage report for
 * the exact commit under review and reducing it to the added lines no test executed (#115).
 */
class PatchCoverageResolverTest {

  private static final String HEAD_SHA = "abc1234def5678";
  private static final String ARTIFACT = "coverage-report";
  private static final URI BLOB = URI.create("https://blob.example/artifact.zip");
  private static final String FILE =
      "src/main/java/dev/thiagogonzaga/thrillhousebot/review/CiStatusEvaluator.java";

  /**
   * Right-side numbering from the hunk header: 10 is context, 11 and 12 are added, the deletion is
   * left-side only, and 13 is context again.
   */
  private static final String PATCH =
      """
      @@ -10,3 +10,4 @@
       var offending = new ArrayList<CiCheck>();
      +if (!ciGating.evaluatesCi()) {
      +  return new CiEvaluation(List.of(), false, true);
      -var seen = new HashSet<String>();
       return new CiEvaluation(offending, unreadable);""";

  /** Lines 11, 12 and 13 are all executable and unhit; only 11 and 12 are added by the patch. */
  private static final String REPORT =
      """
      <report name="r">
        <package name="dev/thiagogonzaga/thrillhousebot/review">
          <sourcefile name="CiStatusEvaluator.java">
            <line nr="10" mi="0" ci="2"/>
            <line nr="11" mi="3" ci="0"/>
            <line nr="12" mi="3" ci="0"/>
            <line nr="13" mi="3" ci="0"/>
          </sourcefile>
        </package>
      </report>
      """;

  private final GitHubTokenReads tokenReads = mock(GitHubTokenReads.class);
  private final AtomicInteger artifactListings = new AtomicInteger();
  private Optional<URI> downloadLocation = Optional.empty();
  private final ArtifactZipFetcher zipFetcher = mock(ArtifactZipFetcher.class);

  private PatchCoverageResolver resolver(boolean enabled) {
    return new PatchCoverageResolver(tokenReads, zipFetcher, enabled);
  }

  private static ReviewOrchestrator.ReviewRequest request() {
    return ReviewOrchestrator.ReviewRequest.builder("o", "r", 7)
        .commitSha(HEAD_SHA)
        .prTitle("title")
        .prDescription("body")
        .baseSha("basesha")
        .defaultBranch("main")
        .installationId(1L)
        .repositoryId(TestScopes.REPOSITORY_ID)
        .baseRef("main")
        .build();
  }

  private static RepoSettings settingsNaming(String artifact) {
    return new RepoSettings(List.of(), List.of(), artifact, ".github/thrillhousebot.yml");
  }

  private static List<FileDiff> changedFile() {
    return List.of(
        FileDiff.builder(FILE)
            .status("modified")
            .additions(2)
            .deletions(1)
            .changes(3)
            .patch(PATCH)
            .build());
  }

  private static byte[] zippedReport(String xml) {
    var bytes = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(bytes)) {
      zip.putNextEntry(new ZipEntry("jacoco.xml"));
      zip.write(xml.getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bytes.toByteArray();
  }

  /** A completed run for the head SHA that uploaded {@code artifactName} with id 99. */
  private void givenRunWithArtifact(String artifactName) {
    givenRuns(run(42L, HEAD_SHA, "success", artifact(artifactName, false)));
  }

  /** A run whose artifact listings are counted. */
  private GitHubTokenReads.WorkflowRun run(
      long id, String headSha, String conclusion, GitHubTokenReads.Artifact... artifacts) {
    return new GitHubTokenReads.WorkflowRun(
        id,
        headSha,
        conclusion,
        () -> {
          artifactListings.incrementAndGet();
          return List.of(artifacts);
        });
  }

  private GitHubTokenReads.Artifact artifact(String name, boolean expired) {
    return new GitHubTokenReads.Artifact(99L, name, expired, () -> downloadLocation);
  }

  private void givenRuns(GitHubTokenReads.WorkflowRun... runs) {
    when(tokenReads.completedWorkflowRuns("token", "o", "r", HEAD_SHA)).thenReturn(List.of(runs));
  }

  private void givenDownloadRedirectsTo(URI location) {
    downloadLocation = Optional.ofNullable(location);
  }

  /** The prompt section alone; the tests that care about a refusal read the whole resolution. */
  private String resolve(boolean enabled, String artifact) {
    return resolver(enabled)
        .resolve("token", request(), settingsNaming(artifact), changedFile())
        .section();
  }

  @Nested
  class Gating {

    @Test
    void contributesNothingAndCallsNoApiWhenTheDeploymentSwitchIsOff() {
      assertEquals("", resolve(false, ARTIFACT));

      verifyNoInteractions(tokenReads, zipFetcher);
    }

    @Test
    void contributesNothingAndCallsNoApiWhenTheRepositoryNamesNoArtifact() {
      assertEquals(
          PatchCoverageResolver.Resolution.NONE,
          resolver(true).resolve("token", request(), RepoSettings.EMPTY, changedFile()),
          "the common case: a repository that declares nothing gets no coverage context");

      verifyNoInteractions(tokenReads, zipFetcher);
    }

    @Test
    void contributesNothingWhenThereAreNoReviewableFiles() {
      assertEquals(
          PatchCoverageResolver.Resolution.NONE,
          resolver(true).resolve("token", request(), settingsNaming(ARTIFACT), List.of()));

      verifyNoInteractions(tokenReads, zipFetcher);
    }

    @Test
    void contributesNothingForABlankArtifactNameOrAnUnknownHeadSha() {
      assertEquals("", resolve(true, "   "), "whitespace is not an artifact name anyone uploaded");

      var noSha =
          ReviewOrchestrator.ReviewRequest.builder("o", "r", 7)
              .commitSha(null)
              .prTitle("title")
              .prDescription("body")
              .baseSha("basesha")
              .defaultBranch("main")
              .installationId(1L)
              .repositoryId(TestScopes.REPOSITORY_ID)
              .baseRef("main")
              .build();
      var blankSha =
          ReviewOrchestrator.ReviewRequest.builder("o", "r", 7)
              .commitSha("  ")
              .prTitle("title")
              .prDescription("body")
              .baseSha("basesha")
              .defaultBranch("main")
              .installationId(1L)
              .repositoryId(TestScopes.REPOSITORY_ID)
              .baseRef("main")
              .build();
      assertEquals(
          PatchCoverageResolver.Resolution.NONE,
          resolver(true).resolve("token", noSha, settingsNaming(ARTIFACT), changedFile()),
          "without a head SHA there is no revision to attribute coverage to");
      assertEquals(
          PatchCoverageResolver.Resolution.NONE,
          resolver(true).resolve("token", blankSha, settingsNaming(ARTIFACT), changedFile()));

      verifyNoInteractions(tokenReads, zipFetcher);
    }

    @Test
    void theInjectionConstructorReadsTheDeploymentKillSwitch() {
      var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
      when(config.review().patchCoverage().enabled()).thenReturn(false);

      var injected = new PatchCoverageResolver(tokenReads, zipFetcher, config);

      assertEquals(
          PatchCoverageResolver.Resolution.NONE,
          injected.resolve("token", request(), settingsNaming(ARTIFACT), changedFile()),
          "the CDI constructor must wire thrillhousebot.review.patch-coverage.enabled");
      verifyNoInteractions(tokenReads, zipFetcher);
    }
  }

  @Nested
  class Sourcing {

    @Test
    void reportsTheAddedLinesTheReportRecordsAsNeverExecuted() {
      givenRunWithArtifact(ARTIFACT);
      givenDownloadRedirectsTo(BLOB);
      when(zipFetcher.fetch(BLOB)).thenReturn(zippedReport(REPORT));

      var section = resolve(true, ARTIFACT);

      assertTrue(section.startsWith(PatchCoverageResolver.SECTION_HEADING), section);
      assertTrue(section.contains("- " + FILE + ": 11-12"), section);
      assertFalse(
          section.contains("13"),
          "line 13 is uncovered but is context, not something this PR added: " + section);
    }

    @Test
    void ignoresRunsForAnotherCommit() {
      givenRuns(run(42L, "otherSha", "success"));

      assertEquals(
          "",
          resolve(true, ARTIFACT),
          "coverage from a different revision would point at meaningless line numbers");
      assertEquals(0, artifactListings.get());
    }

    @Test
    void ignoresAnArtifactWithAnotherName() {
      givenRunWithArtifact("build-logs");
      // The download is fully wired: were the name check to fall away, this test would report
      // uncovered lines instead of passing on an unstubbed collaborator's default.
      givenDownloadRedirectsTo(BLOB);
      when(zipFetcher.fetch(BLOB)).thenReturn(zippedReport(REPORT));

      assertEquals("", resolve(true, ARTIFACT), "only the artifact the repository named is read");
      verifyNoInteractions(zipFetcher);
    }

    @Test
    void ignoresAnExpiredArtifactEvenThoughItsBytesWouldStillParse() {
      givenRuns(run(42L, HEAD_SHA, "success", artifact(ARTIFACT, true)));
      // Same wiring: a readable report is waiting behind the download, so "" can only be the
      // expiry check doing its job — not an unmocked collaborator quietly skipping the path.
      givenDownloadRedirectsTo(BLOB);
      when(zipFetcher.fetch(BLOB)).thenReturn(zippedReport(REPORT));

      assertEquals("", resolve(true, ARTIFACT), "GitHub has already deleted an expired artifact");
      verifyNoInteractions(zipFetcher);
    }

    @Test
    void ignoresCoverageFromARunThatDidNotSucceed() {
      // With the common `if: always()` upload, a run that aborted still attaches the artifact — but
      // its ci=0 regions are the run stopping short, not measured fact. A failed conclusion must be
      // skipped before its artifacts are even listed, and so must an absent one: a run GitHub
      // reports as completed with no conclusion is not a run that said it succeeded.
      givenRuns(
          run(41L, HEAD_SHA, null, artifact(ARTIFACT, false)),
          run(42L, HEAD_SHA, "failure", artifact(ARTIFACT, false)));
      givenDownloadRedirectsTo(BLOB);
      when(zipFetcher.fetch(BLOB)).thenReturn(zippedReport(REPORT));

      assertEquals(
          "",
          resolve(true, ARTIFACT),
          "coverage from a failed or cancelled run is not something the model may treat as fact");
      assertEquals(0, artifactListings.get());
    }

    @Test
    void degradesToNoContextWhenTheDownloadCannotBeFollowed() {
      givenRunWithArtifact(ARTIFACT);
      givenDownloadRedirectsTo(null);

      assertEquals(
          PatchCoverageResolver.Resolution.NONE,
          resolver(true).resolve("token", request(), settingsNaming(ARTIFACT), changedFile()),
          "an artifact that was never downloaded was not refused, so there is nothing to"
              + " disclose");
      verifyNoInteractions(zipFetcher);
    }

    /**
     * #813 — an artifact that was found, downloaded and then refused by the reader is the one "no
     * section" the maintainer must hear about: they configured it, the run uploaded it, and the
     * review chose not to read it. The reason travels out beside the (empty) section.
     */
    @Test
    void disclosesAnArtifactTheReaderRefusedInsteadOfGoingQuiet() {
      givenRunWithArtifact(ARTIFACT);
      givenDownloadRedirectsTo(BLOB);
      var bytes = new ByteArrayOutputStream();
      try (var zip = new ZipOutputStream(bytes)) {
        for (var i = 0; i <= JacocoCoverageReport.MAX_ZIP_ENTRIES; i++) {
          zip.putNextEntry(new ZipEntry("module" + i + "/jacoco.xml"));
          zip.write(REPORT.getBytes(StandardCharsets.UTF_8));
          zip.closeEntry();
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      when(zipFetcher.fetch(BLOB)).thenReturn(bytes.toByteArray());

      var resolution =
          resolver(true).resolve("token", request(), settingsNaming(ARTIFACT), changedFile());

      assertEquals(
          new PatchCoverageResolver.Resolution(
              "", "it holds more than " + JacocoCoverageReport.MAX_ZIP_ENTRIES + " `.xml` entries"),
          resolution,
          "a refused artifact yields no section and says why");
    }

    @Test
    void degradesToNoContextWhenTheApiFails() {
      when(tokenReads.completedWorkflowRuns(any(), any(), any(), any()))
          .thenThrow(new IllegalStateException("502 from GitHub"));

      assertEquals(
          "", resolve(true, ARTIFACT), "a coverage fetch failure must never fail a review");
    }

    @Test
    void degradesToNoContextWhenTheArtifactsOfARunCannotBeListed() {
      givenRuns(
          new GitHubTokenReads.WorkflowRun(
              42L,
              HEAD_SHA,
              "success",
              () -> {
                throw new IllegalStateException("502 from GitHub");
              }));

      assertEquals("", resolve(true, ARTIFACT));
      verifyNoInteractions(zipFetcher);
    }

    @Test
    void probesOnlyABoundedNumberOfRunsForTheSameCommit() {
      var runs = new GitHubTokenReads.WorkflowRun[PatchCoverageResolver.MAX_RUNS_PROBED + 4];
      for (var i = 0; i < runs.length; i++) {
        runs[i] = run(i + 1L, HEAD_SHA, "success");
      }
      givenRuns(runs);

      assertEquals("", resolve(true, ARTIFACT));

      assertEquals(PatchCoverageResolver.MAX_RUNS_PROBED, artifactListings.get());
    }

    @Test
    void degradesToNoContextWhenTheDownloadEndpointAnswersWithNothing() {
      givenRunWithArtifact(ARTIFACT);

      assertEquals("", resolve(true, ARTIFACT));
      verifyNoInteractions(zipFetcher);
    }

    /**
     * The three ways a perfectly readable report can still leave nothing to say. They are one
     * behaviour over three fixtures — the download is wired identically for each, and only the
     * report differs — so they are parameterized rather than copied. The label is the case, and the
     * reason travels with it into the failure message.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("reportsThatYieldNoUncoveredAddedLines")
    void aReadableReportWithNoUncoveredAddedLinesProducesNoSection(
        String label, String report, String why) {
      givenRunWithArtifact(ARTIFACT);
      givenDownloadRedirectsTo(BLOB);
      when(zipFetcher.fetch(BLOB)).thenReturn(zippedReport(report));

      assertEquals("", resolve(true, ARTIFACT), why);
    }

    static Stream<Arguments> reportsThatYieldNoUncoveredAddedLines() {
      return Stream.of(
          arguments(
              "the report measures none of the changed files",
              """
              <report name="r">
                <package name="somewhere/else">
                  <sourcefile name="Other.java"><line nr="1" mi="1" ci="0"/></sourcefile>
                </package>
              </report>
              """,
              "a readable report that measures none of the changed files says nothing about them"),
          arguments(
              "every uncovered line falls outside the diff",
              """
              <report name="r">
                <package name="dev/thiagogonzaga/thrillhousebot/review">
                  <sourcefile name="CiStatusEvaluator.java">
                    <line nr="900" mi="3" ci="0"/>
                  </sourcefile>
                </package>
              </report>
              """,
              "pre-existing untested code is not this pull request's business"),
          arguments(
              "every added line is covered",
              """
              <report name="r">
                <package name="dev/thiagogonzaga/thrillhousebot/review">
                  <sourcefile name="CiStatusEvaluator.java">
                    <line nr="11" mi="0" ci="4"/>
                    <line nr="12" mi="0" ci="4"/>
                  </sourcefile>
                </package>
              </report>
              """,
              "nothing to say is said with nothing"));
    }
  }

  @Nested
  class AddedLineExtraction {

    @Test
    void aFileWithNoPatchContributesNothing() {
      assertTrue(PatchCoverageResolver.addedLines(null).isEmpty());
      assertTrue(PatchCoverageResolver.addedLines("   ").isEmpty());
      assertTrue(
          PatchCoverageResolver.addedLines("no hunk header here\njust prose").isEmpty(),
          "lines before the first hunk header have no right-side numbering to report");
    }

    @Test
    void ignoresAnAtAtLineThatIsNotAHunkHeaderAndEmptyLines() {
      var patch = "@@ malformed header @@\n@@ -1,2 +5,3 @@\n+added\n\n context\n+also";

      assertEquals(
          List.of(5, 7),
          List.copyOf(PatchCoverageResolver.addedLines(patch)),
          "an unparseable @@ line must not reset the counter, and a bare empty line is skipped");
    }
  }

  @Nested
  class Rendering {

    @Test
    void formatsARefusalAsAReviewScopeNoteAndNothingOtherwise() {
      assertEquals("", PatchCoverageResolver.formatScopeNote(""), "nothing refused, no note");
      assertEquals("", PatchCoverageResolver.formatScopeNote(null), "a null reason is no note");
      assertEquals(
          "the configured coverage artifact was not read: it holds more than 512 `.xml` entries",
          PatchCoverageResolver.formatScopeNote("it holds more than 512 `.xml` entries"),
          "the note names the artifact the repository configured and carries the reader's reason");
    }

    @Test
    void collapsesConsecutiveLinesAndCapsTheRanges() {
      var lines = new TreeSet<Integer>(List.of(1, 2, 3, 9, 20, 21));

      assertEquals("", PatchCoverageResolver.formatRanges(new TreeSet<>()), "no lines, no ranges");
      assertEquals("1-3, 9, 20-21", PatchCoverageResolver.formatRanges(lines));

      var many = new TreeSet<Integer>();
      for (var i = 0; i < (PatchCoverageResolver.MAX_RANGES_PER_FILE + 5) * 2; i += 2) {
        many.add(i + 1);
      }
      assertTrue(
          PatchCoverageResolver.formatRanges(many).endsWith("and 5 more range(s)"),
          PatchCoverageResolver.formatRanges(many));
    }

    @Test
    void capsHowManyFilesReachThePrompt() {
      var files = new ArrayList<PatchCoverageResolver.UncoveredFile>();
      for (var i = 0; i < PatchCoverageResolver.MAX_FILES_RENDERED + 3; i++) {
        files.add(
            new PatchCoverageResolver.UncoveredFile(
                "src/File" + i + ".java", new TreeSet<>(List.of(1))));
      }

      var rendered = PatchCoverageResolver.render(List.copyOf(files));

      assertTrue(
          rendered.contains("(3 more changed file(s) with uncovered added lines)"), rendered);
      assertTrue(rendered.length() <= PatchCoverageResolver.MAX_TOTAL_CHARS + 40, "bounded output");
    }

    @Test
    void truncatesASectionThatWouldRivalTheDiff() {
      var files = new ArrayList<PatchCoverageResolver.UncoveredFile>();
      for (var i = 0; i < PatchCoverageResolver.MAX_FILES_RENDERED; i++) {
        var lines = new TreeSet<Integer>();
        for (var line = 1; line <= 40; line += 2) {
          lines.add(line + i * 1_000);
        }
        files.add(
            new PatchCoverageResolver.UncoveredFile(
                "src/main/java/dev/thiagogonzaga/thrillhousebot/review/VeryLongName" + i + ".java",
                lines));
      }

      var rendered = PatchCoverageResolver.render(List.copyOf(files));

      assertTrue(rendered.endsWith("… (patch coverage truncated)"), rendered);
      assertTrue(
          rendered.length() <= PatchCoverageResolver.MAX_TOTAL_CHARS + 30,
          "the section is bounded even when every file has many scattered ranges");
    }

    /**
     * The cap cuts whole lines only. Half of "61" is "6", which is a line number too, so a cut
     * entry reads to anything parsing the section — the review pass, and the verifier through the
     * evidence a finding carries (#475) — as a measurement the report never made, and nothing
     * downstream can tell a cut token from a real one.
     */
    @Test
    void cutsTheSectionOnALineBoundary() {
      var files = new ArrayList<PatchCoverageResolver.UncoveredFile>();
      for (var i = 0; i < PatchCoverageResolver.MAX_FILES_RENDERED; i++) {
        var lines = new TreeSet<Integer>();
        for (var line = 1; line <= 40; line += 2) {
          lines.add(line + i * 1_000);
        }
        files.add(
            new PatchCoverageResolver.UncoveredFile(
                "src/main/java/dev/thiagogonzaga/thrillhousebot/review/VeryLongName" + i + ".java",
                lines));
      }
      var whole =
          files.stream()
              .flatMap(
                  file ->
                      PatchCoverageResolver.render(List.of(file))
                          .lines()
                          .filter(line -> line.startsWith("- ")))
              .toList();

      var rendered = PatchCoverageResolver.render(List.copyOf(files));

      var kept = rendered.lines().filter(line -> line.startsWith("- ")).toList();
      assertFalse(kept.isEmpty(), rendered);
      assertTrue(kept.size() < files.size(), "the cap has to have dropped something: " + rendered);
      for (var entry : kept) {
        assertTrue(
            whole.contains(entry), "a surviving entry must be a whole rendered line: " + entry);
      }
    }

    @Test
    void ordersTheWorstCoveredFilesFirstSoTheCapDropsTheLeastInformative() {
      var report =
          JacocoCoverageReport.parse(
              new ByteArrayInputStream(
                  """
                  <report name="r">
                    <package name="a">
                      <sourcefile name="Few.java"><line nr="1" mi="1" ci="0"/></sourcefile>
                      <sourcefile name="Many.java">
                        <line nr="1" mi="1" ci="0"/>
                        <line nr="2" mi="1" ci="0"/>
                      </sourcefile>
                    </package>
                  </report>
                  """
                      .getBytes(StandardCharsets.UTF_8)));
      var files =
          List.of(
              FileDiff.builder("a/Few.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1,0 +1,1 @@\n+x")
                  .build(),
              FileDiff.builder("a/Many.java")
                  .status("modified")
                  .additions(2)
                  .changes(2)
                  .patch("@@ -1,0 +1,2 @@\n+x\n+y")
                  .build());

      var uncovered = PatchCoverageResolver.intersectWithAddedLines(report, files);

      assertEquals(
          List.of("a/Many.java", "a/Few.java"),
          uncovered.stream().map(PatchCoverageResolver.UncoveredFile::path).toList());
    }

    @Test
    void dropsAReportEntryThatMatchesMoreThanOneRepositoryFile() {
      // One report entry in a shared package suffix-matches the same-named class in two modules of
      // a multi-module build. Attributing module-a's uncovered lines to module-b (or the other way)
      // is the symmetric twin of the existing N-entries->1-path guard and must be refused.
      var report =
          JacocoCoverageReport.parse(
              new ByteArrayInputStream(
                  """
                  <report name="multi">
                    <package name="com/example">
                      <sourcefile name="Foo.java"><line nr="1" mi="1" ci="0"/></sourcefile>
                    </package>
                  </report>
                  """
                      .getBytes(StandardCharsets.UTF_8)));
      var files =
          List.of(
              FileDiff.builder("module-a/src/main/java/com/example/Foo.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1,0 +1,1 @@\n+x")
                  .build(),
              FileDiff.builder("module-b/src/main/java/com/example/Foo.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1,0 +1,1 @@\n+x")
                  .build());

      var uncovered = PatchCoverageResolver.intersectWithAddedLines(report, files);

      assertTrue(
          uncovered.isEmpty(),
          () ->
              "one report entry matches both modules' same-named class; attributing it to either is"
                  + " a guess: "
                  + uncovered.stream().map(PatchCoverageResolver.UncoveredFile::path).toList());
    }

    @Test
    void breaksATieOnPathSoTheOrderIsStableAcrossReviews() {
      var report =
          JacocoCoverageReport.parse(
              new ByteArrayInputStream(
                  """
                  <report name="r">
                    <package name="a">
                      <sourcefile name="Zebra.java"><line nr="1" mi="1" ci="0"/></sourcefile>
                      <sourcefile name="Alpha.java"><line nr="1" mi="1" ci="0"/></sourcefile>
                    </package>
                  </report>
                  """
                      .getBytes(StandardCharsets.UTF_8)));
      var files =
          List.of(
              FileDiff.builder("a/Zebra.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1,0 +1,1 @@\n+x")
                  .build(),
              FileDiff.builder("a/Alpha.java")
                  .status("modified")
                  .additions(1)
                  .changes(1)
                  .patch("@@ -1,0 +1,1 @@\n+x")
                  .build());

      var uncovered = PatchCoverageResolver.intersectWithAddedLines(report, files);

      assertEquals(
          List.of("a/Alpha.java", "a/Zebra.java"),
          uncovered.stream().map(PatchCoverageResolver.UncoveredFile::path).toList(),
          "equal counts must not leave the section's order at the mercy of file-list order");
    }
  }
}
