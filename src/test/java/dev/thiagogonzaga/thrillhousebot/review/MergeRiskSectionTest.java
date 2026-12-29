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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.review.PrSummaryGenerator.ChangedFile;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MergeRiskSectionTest {

  private static ReviewResult cleanResult() {
    return resultWithCounts(0, 0, 0, 0);
  }

  private static ReviewResult resultWithCounts(int critical, int high, int medium, int low) {
    return ReviewResult.builder(List.of(), ReviewResult.Verdict.of(ReviewState.COMMENT))
        .criticalCount(critical)
        .highCount(high)
        .mediumCount(medium)
        .lowCount(low)
        .firstReview(true)
        .build();
  }

  private static String affectedAreasLine(String... paths) {
    var files = new ArrayList<ChangedFile>();
    for (var path : paths) {
      files.add(new ChangedFile(path, "modified"));
    }
    return new MergeRiskSection(true, 2)
        .render(10, 2, files, cleanResult())
        .orElseThrow()
        .lines()
        .filter(line -> line.startsWith("- **Affected areas:** "))
        .findFirst()
        .orElseThrow();
  }

  // An area is the start of a changed path: a name the bot did not write.
  @Test
  void anAreaHoldingAPipeIsPostedAsACodeElement() {
    var line = affectedAreasLine("a|b/X.java", "a|b/Y.java");

    assertEquals("- **Affected areas:** " + MarkdownSafe.codeSpan("a|b") + " (2 files)", line);
    assertFalse(line.contains("a|b"), line);
  }

  @Test
  void anAreaIsPostedWithoutItsInvisibleCharacters() {
    assertEquals(
        "- **Affected areas:** `lib` (2 files)",
        affectedAreasLine("l\u200Bib/X.java", "l\u200Bib/Y.java"));
  }

  @Test
  void fromReadsConfigAndDisabledIsOff() {
    assertFalse(MergeRiskSection.DISABLED.enabled());
    assertEquals(2, MergeRiskSection.DISABLED.minFiles());

    var config = mock(ThrillhouseConfig.MergeRiskConfig.class);
    when(config.enabled()).thenReturn(true);
    when(config.minFiles()).thenReturn(3);

    var section = MergeRiskSection.from(config);
    assertTrue(section.enabled());
    assertEquals(3, section.minFiles());
  }

  @Test
  void suppressesWhenDisabledOrEmptyOrBelowMinFiles() {
    var files =
        List.of(
            new ChangedFile("src/main/java/A.java", "modified"),
            new ChangedFile("src/main/java/B.java", "modified"));

    assertTrue(MergeRiskSection.DISABLED.render(10, 2, files, cleanResult()).isEmpty());

    var enabled = new MergeRiskSection(true, 2);
    assertTrue(enabled.render(10, 2, null, cleanResult()).isEmpty());
    assertTrue(enabled.render(10, 2, List.of(), cleanResult()).isEmpty());
    assertTrue(
        enabled
            .render(
                10,
                2,
                List.of(
                    new ChangedFile("src/main/java/Moved.java", "renamed", true),
                    new ChangedFile(null, "modified"),
                    new ChangedFile("   ", "modified")),
                cleanResult())
            .isEmpty());
    assertTrue(
        enabled
            .render(
                10,
                2,
                List.of(
                    new ChangedFile("src/main/java/A.java", "modified"),
                    new ChangedFile("src/main/java/Moved.java", "renamed", true)),
                cleanResult())
            .isEmpty());
  }

  @Test
  void minFilesZeroOrOneRendersOnSingleNonDocsFile() {
    var single = List.of(new ChangedFile("src/main/java/A.java", "modified"));

    var minZero = new MergeRiskSection(true, 0);
    var minOne = new MergeRiskSection(true, 1);

    var renderedZero = minZero.render(15, 5, single, cleanResult()).orElseThrow();
    var renderedOne = minOne.render(15, 5, single, cleanResult()).orElseThrow();

    assertTrue(renderedZero.contains("<strong>Merge Risk</strong> — 🟢 Low (1 area)"));
    assertTrue(renderedZero.contains("- **Affected areas:** `src/main` (1 file)"));
    assertTrue(renderedZero.contains("- **Scope:** 1 non-rename file (+15 / -5 lines)"));
    assertFalse(renderedZero.contains("**Open findings:**"));
    assertEquals(renderedZero, renderedOne);
  }

  @Test
  void suppressesWhenAllNonRenameFilesAreDocs() {
    var enabled = new MergeRiskSection(true, 1);
    var docs =
        List.of(
            new ChangedFile("README.md", "modified"),
            new ChangedFile("notes.txt", "added"),
            new ChangedFile("guide.adoc", "modified"),
            new ChangedFile("spec.rst", "modified"),
            new ChangedFile("docs/architecture.html", "modified"),
            new ChangedFile("\\docs\\win.html", "modified"),
            new ChangedFile("/CHANGELOG.MD", "modified"),
            new ChangedFile("src/main/java/Moved.java", "renamed", true));

    assertTrue(enabled.render(40, 10, docs, cleanResult()).isEmpty());

    var mixed =
        List.of(
            new ChangedFile("README.md", "modified"),
            new ChangedFile("src/main/java/App.java", "modified"));
    assertTrue(enabled.render(40, 10, mixed, cleanResult()).isPresent());
  }

  @Test
  void groupsAreasSortsCapsAndSanitizesPrefixes() {
    var enabled = new MergeRiskSection(true, 1);
    var files = new ArrayList<ChangedFile>();
    files.add(new ChangedFile("pom.xml", "modified"));
    files.add(new ChangedFile("/Dockerfile", "modified"));
    files.add(new ChangedFile("src/main/java/A.java", "modified"));
    files.add(new ChangedFile("src/main/java/B.java", "modified"));
    files.add(new ChangedFile("src/main/java/C.java", "modified"));
    files.add(new ChangedFile("src/test/java/ATest.java", "modified"));
    files.add(new ChangedFile("src/README.txt", "modified"));
    files.add(new ChangedFile("area`inject/Foo.java", "modified"));
    files.add(new ChangedFile("b-mod/File.java", "modified"));
    files.add(new ChangedFile("c-mod/File.java", "modified"));
    files.add(new ChangedFile("d-mod/File.java", "modified"));
    files.add(new ChangedFile("e-mod/File.java", "modified"));
    files.add(new ChangedFile("f-mod/File.java", "modified"));

    var rendered = enabled.render(-5, -3, files, cleanResult()).orElseThrow();

    assertTrue(rendered.contains("<strong>Merge Risk</strong> — 🟡 Medium (10 areas)"));
    assertTrue(
        rendered.contains(
            "- **Affected areas:** `src/main` (3 files), `(root)` (2 files), `area\\inject` (1 file)"
                    .replace("area\\inject", "areainject")
                + ", `b-mod` (1 file), `c-mod` (1 file), `d-mod` (1 file), `e-mod` (1 file), `f-mod` (1 file), and 2 more"),
        rendered);
    assertTrue(rendered.contains("- **Scope:** 13 non-rename files (+0 / -0 lines)"), rendered);
  }

  @Test
  void computesRiskLevelsAndOpenFindingsNote() {
    var enabled = new MergeRiskSection(true, 1);
    var twoFiles =
        List.of(
            new ChangedFile("src/main/java/A.java", "modified"),
            new ChangedFile("src/main/java/B.java", "modified"));

    var critical = enabled.render(10, 0, twoFiles, resultWithCounts(1, 2, 3, 4)).orElseThrow();
    assertTrue(critical.contains("🔴 Critical (1 area)"));
    assertTrue(critical.contains("- **Open findings:** 1 critical, 2 high, 3 medium, 4 low"));

    var highByFinding = enabled.render(10, 0, twoFiles, resultWithCounts(0, 1, 0, 0)).orElseThrow();
    assertTrue(highByFinding.contains("🟠 High (1 area)"));
    assertTrue(highByFinding.contains("- **Open findings:** 1 high"));

    var fiveAreas =
        List.of(
            new ChangedFile("a/1.java", "modified"),
            new ChangedFile("b/1.java", "modified"),
            new ChangedFile("c/1.java", "modified"),
            new ChangedFile("d/1.java", "modified"),
            new ChangedFile("e/1.java", "modified"));
    var highByBreadth = enabled.render(300, 200, fiveAreas, cleanResult()).orElseThrow();
    assertTrue(highByBreadth.contains("🟠 High (5 areas)"));

    var highByLines = enabled.render(700, 300, twoFiles, cleanResult()).orElseThrow();
    assertTrue(highByLines.contains("🟠 High (1 area)"));

    var mediumByFinding =
        enabled.render(10, 0, twoFiles, resultWithCounts(0, 0, 2, 1)).orElseThrow();
    assertTrue(mediumByFinding.contains("🟡 Medium (1 area)"));
    assertTrue(mediumByFinding.contains("- **Open findings:** 2 medium, 1 low"));

    var threeAreas =
        List.of(
            new ChangedFile("a/1.java", "modified"),
            new ChangedFile("b/1.java", "modified"),
            new ChangedFile("c/1.java", "modified"));
    var mediumByAreas = enabled.render(10, 0, threeAreas, cleanResult()).orElseThrow();
    assertTrue(mediumByAreas.contains("🟡 Medium (3 areas)"));

    var mediumByLines = enabled.render(200, 50, twoFiles, cleanResult()).orElseThrow();
    assertTrue(mediumByLines.contains("🟡 Medium (1 area)"));

    var tenFiles = new ArrayList<ChangedFile>();
    for (var i = 0; i < 10; i++) {
      tenFiles.add(new ChangedFile("src/main/java/F" + i + ".java", "modified"));
    }
    var mediumByFiles = enabled.render(20, 10, tenFiles, cleanResult()).orElseThrow();
    assertTrue(mediumByFiles.contains("🟡 Medium (1 area)"));

    var lowWithLowFinding =
        enabled.render(10, 5, twoFiles, resultWithCounts(0, 0, 0, 2)).orElseThrow();
    assertTrue(lowWithLowFinding.contains("🟢 Low (1 area)"));
    assertTrue(lowWithLowFinding.contains("- **Open findings:** 2 low"));
  }
}
