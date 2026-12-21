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

import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class NamedFilesTest {

  private static final List<String> CHANGED =
      List.of(
          "docs/DATABASE.md",
          "src/app/CreditRepository.java",
          "a/README.md",
          "b/README.md",
          "Makefile");

  @Test
  void aFileIsNamedByItsPathOrByAFileNameOnlyItHas() {
    assertEquals(
        List.of("docs/DATABASE.md"), NamedFiles.named("DATABASE.md lists 4 values", CHANGED));
    assertEquals(List.of("docs/DATABASE.md"), NamedFiles.named("see docs/DATABASE.md.", CHANGED));
    assertEquals(List.of("a/README.md"), NamedFiles.named("as a/README.md says", CHANGED));
  }

  /** Prose does not keep a file's case; a name or path two files share ignoring case names none. */
  @Test
  void namesAreMatchedIgnoringCaseButStillOnlyWhenOneFileHasThem() {
    assertEquals(
        List.of("docs/DATABASE.md"), NamedFiles.named("Database.md omits a type", CHANGED));
    assertEquals(List.of("docs/DATABASE.md"), NamedFiles.named("see Docs/database.MD", CHANGED));

    var caseTwins = List.of("docs/Guide.md", "docs/guide.md", "src/App.java");
    assertEquals(List.of(), NamedFiles.named("docs/guide.md and GUIDE.md", caseTwins));
    assertEquals(List.of("src/App.java"), NamedFiles.named("app.java", caseTwins));
  }

  @Test
  void aSharedOrBareNameOrANameRunIntoAnotherNamesNothing() {
    assertEquals(List.of(), NamedFiles.named("README.md is stale", CHANGED));
    assertEquals(List.of(), NamedFiles.named("the Makefile target", CHANGED));
    assertEquals(List.of(), NamedFiles.named("OLD_DATABASE.md and DATABASE.md.bak", CHANGED));
    assertEquals(
        List.of(), NamedFiles.named("x-DATABASE.md, v.DATABASE.md, DATABASE.md_x", CHANGED));
    assertEquals(List.of(), NamedFiles.named("DATABASE.md-old and 2DATABASE.md", CHANGED));
    assertEquals(
        List.of("docs/DATABASE.md"), NamedFiles.named("ends in DATABASE.md. Then more", CHANGED));
    assertEquals(List.of("docs/DATABASE.md"), NamedFiles.named("DATABASE.md", CHANGED));
    assertEquals(List.of(), NamedFiles.named("  ", CHANGED));
  }

  /**
   * Underscore emphasis around a name still names the file; an underscore inside a name does not.
   */
  @Test
  void aNameInUnderscoreEmphasisIsStillNamed() {
    assertEquals(
        List.of("docs/DATABASE.md"), NamedFiles.named("the fix belongs in _DATABASE.md_", CHANGED));
    assertEquals(List.of("docs/DATABASE.md"), NamedFiles.named("__DATABASE.md__.", CHANGED));
    assertEquals(
        List.of("docs/DATABASE.md"), NamedFiles.named("see _docs/DATABASE.md_ now", CHANGED));
    assertEquals(List.of(), NamedFiles.named("_OLD_DATABASE.md_ and _DATABASE.md_x", CHANGED));
  }

  private static ReviewResponse.Finding finding(String file, String title, String description) {
    return ReviewResponse.Finding.builder()
        .risk("medium")
        .confidence("high")
        .file(file)
        .line(1)
        .title(title)
        .description(description)
        .suggestionOld("")
        .build();
  }

  /**
   * With the finding's own file's change unknown and its anchor still in the diff, a {@code
   * resolved} stands only when a file it names changed (#1316).
   */
  @Test
  void aResolvedOnAPresentAnchorStandsWhenANamedFileChanged() {
    var code = "src/app/CreditRepository.java";
    var patches = Map.of(code, "@@ -1,0 +1,1 @@\n+writeReversal();");
    var finding =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file(code)
            .line(1)
            .title("DATABASE.md omits the reversal type")
            .description("")
            .suggestionOld("writeReversal();")
            .build();
    var status =
        new ReviewResponse.PreviousFindingStatus(
            1, "resolved", "documented", SuggestionFormatter.findingKey(code, 1, finding.title()));

    var docChanged =
        new DiffLineResolver(
            patches,
            CHANGED,
            DiffLineResolver.HeadFiles.NONE,
            (round, path) -> path.equals(code) ? FileChange.UNKNOWN : FileChange.CHANGED);
    assertEquals(
        List.of(status),
        new ModelStatusScreen(List.of(finding), docChanged, Map.of()).screen(List.of(status)));

    var nothingKnown = new DiffLineResolver(patches, CHANGED);
    assertEquals(
        "unresolved",
        new ModelStatusScreen(List.of(finding), nothingKnown, Map.of())
            .screen(List.of(status))
            .get(0)
            .status());
  }

  @Test
  void onlyAnotherNamedFileThatChangedSinceTheRoundCounts() {
    var resolver =
        new DiffLineResolver(
            Map.of(),
            CHANGED,
            DiffLineResolver.HeadFiles.NONE,
            (round, path) ->
                path.equals("docs/DATABASE.md") ? FileChange.CHANGED : FileChange.UNCHANGED);

    assertTrue(
        NamedFiles.changedSince(
            0, finding("src/app/CreditRepository.java", "DATABASE.md disagrees", null), resolver));
    assertFalse(
        NamedFiles.changedSince(
            0, finding("src/app/CreditRepository.java", null, "CreditRepository.java"), resolver));
    assertFalse(
        NamedFiles.changedSince(
            0, finding("docs/DATABASE.md", "DATABASE.md is wrong", "about itself"), resolver));
  }
}
