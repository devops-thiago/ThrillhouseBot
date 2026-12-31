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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The identity a finding has when a superseded review handed it over ({@code carriedId}): it is no
 * part of the finding, and no step of the review may lose it.
 */
class CarriedFindingIdentityTest {

  private static final Path MAIN_SOURCES = Path.of("src", "main", "java");

  /**
   * A finding built from nothing: by {@code Finding.builder()} or by its constructor, under the
   * record's nested or fully qualified name, or by a reference to the constructor. A copy through
   * {@code toBuilder()} starts from a finding and is not one.
   */
  private static final Pattern BUILT_ANEW =
      Pattern.compile(
          "new\\s+(?:[\\w.]+\\.)?ReviewResponse\\.Finding\\("
              + "|\\bReviewResponse\\.Finding\\.builder\\("
              + "|\\bFinding::new\\b");

  private static final Pattern IMPORTED_BY_ITS_SHORT_NAME =
      Pattern.compile("import\\s+[\\w.]*ReviewResponse\\.(Finding|\\*);");

  /** The eight fields of a finding as a plain record, for what such a record's methods give. */
  private record EightFields(
      String risk,
      String confidence,
      String file,
      int line,
      String title,
      String description,
      String suggestionOld,
      String suggestionNew) {}

  private static final ReviewResponse.Finding OWN =
      ReviewResponse.Finding.builder()
          .risk("high")
          .confidence("medium")
          .file("src/A.java")
          .line(7)
          .title("Title")
          .description("d")
          .suggestionOld("old();")
          .build();

  /**
   * A step that changes a finding builds its result with {@code Finding.with} or a copy through
   * {@code toBuilder()}, which keep the identity. Building one anew drops it, and the summary would
   * then count a posted finding as left out. Only the places that make a finding from nothing may:
   * the deterministic scan's four (a secret, a secret on a file whose content is withheld from the
   * model, an infrastructure setting, and such a file itself, #1959), the decline guard's probe,
   * and a stored finding row, whose finding no stored round holds (#1437). A new such place is
   * added here with the reason it has no finding to start from.
   */
  @Test
  void noStepOfTheReviewBuildsAChangedFindingAnew() throws IOException {
    var builtAnew = new TreeMap<String, Long>();
    try (var sources = Files.walk(MAIN_SOURCES)) {
      for (var source : sources.filter(p -> p.toString().endsWith(".java")).toList()) {
        var text = Files.readString(source);
        var name = source.getFileName().toString();
        if (!"ReviewResponse.java".equals(name)) {
          assertFalse(
              IMPORTED_BY_ITS_SHORT_NAME.matcher(text).find(),
              name + " imports the finding record by its short name, which this test cannot see");
          var count = builtAnewIn(text);
          if (count > 0) {
            builtAnew.put(name, count);
          }
        }
      }
    }

    assertEquals(
        Map.of("DeclineLearningGuard.java", 1L, "FindingLedger.java", 1L, "SecurityScan.java", 4L),
        builtAnew);
  }

  /** What the scan counts, and what it leaves alone. */
  @Test
  void theScanSeesAConstructorCallUnderEitherNameAndAConstructorReference() {
    assertEquals(1, builtAnewIn("return new ReviewResponse.Finding(risk, file);"));
    assertEquals(
        1,
        builtAnewIn(
            "return new dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse.Finding(a);"));
    assertEquals(1, builtAnewIn("findings.stream().map(ReviewResponse.Finding::new).toList()"));
    assertEquals(1, builtAnewIn("rows.stream().map(Finding::new).toList()"));
    assertEquals(1, builtAnewIn("return ReviewResponse.Finding.builder().risk(risk).build();"));
    assertEquals(0, builtAnewIn("return finding.with(risk, confidence, file);"));
    assertEquals(0, builtAnewIn("return finding.toBuilder().title(title).build();"));
    assertEquals(0, builtAnewIn("List<ReviewResponse.Finding> kept = new ArrayList<>();"));
  }

  private static long builtAnewIn(String source) {
    return BUILT_ANEW.matcher(source).results().count();
  }

  @Test
  void theIdentityIsKeptByAChangeAndIsNoPartOfTheFinding() {
    var carried = OWN.carriedAs("record-1");
    var changed = carried.with("low", "low", "src/B.java", 9, "Other", "e", null, "new();");
    var mapper = TestMappers.strict();

    assertEquals("record-1", carried.carriedId());
    assertEquals("record-1", changed.carriedId());
    assertEquals(
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file("src/B.java")
            .line(9)
            .title("Other")
            .description("e")
            .suggestionNew("new();")
            .build(),
        changed);
    assertNull(OWN.with("low", "low", "src/B.java", 9, "Other", "e", null, null).carriedId());
    assertNull(carried.carriedAs(null).carriedId());
    assertEquals(OWN, carried);
    assertEquals(mapper.writeValueAsString(OWN), mapper.writeValueAsString(carried));
    assertFalse(mapper.writeValueAsString(carried).contains("record-1"));
    var read = mapper.readValue(mapper.writeValueAsString(carried), ReviewResponse.Finding.class);
    assertEquals(OWN, read);
    assertNull(read.carriedId());
  }

  /** A finding compares, hashes and prints as a record of its eight fields does. */
  @Test
  void aFindingComparesHashesAndPrintsByItsEightFieldsAlone() {
    var plain = new EightFields("high", "medium", "src/A.java", 7, "Title", "d", "old();", null);
    var carried = OWN.carriedAs("record-1");

    assertEquals(plain.hashCode(), OWN.hashCode());
    assertEquals(plain.hashCode(), carried.hashCode());
    assertEquals(plain.toString().replace("EightFields[", "Finding["), carried.toString());
    for (var other :
        new ReviewResponse.Finding[] {
          ReviewResponse.Finding.builder()
              .risk("low")
              .confidence("medium")
              .file("src/A.java")
              .line(7)
              .title("Title")
              .description("d")
              .suggestionOld("old();")
              .build(),
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("low")
              .file("src/A.java")
              .line(7)
              .title("Title")
              .description("d")
              .suggestionOld("old();")
              .build(),
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("medium")
              .file("src/B.java")
              .line(7)
              .title("Title")
              .description("d")
              .suggestionOld("old();")
              .build(),
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("medium")
              .file("src/A.java")
              .line(8)
              .title("Title")
              .description("d")
              .suggestionOld("old();")
              .build(),
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("medium")
              .file("src/A.java")
              .line(7)
              .title("Other")
              .description("d")
              .suggestionOld("old();")
              .build(),
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("medium")
              .file("src/A.java")
              .line(7)
              .title("Title")
              .description("e")
              .suggestionOld("old();")
              .build(),
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("medium")
              .file("src/A.java")
              .line(7)
              .title("Title")
              .description("d")
              .suggestionOld("new();")
              .build(),
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("medium")
              .file("src/A.java")
              .line(7)
              .title("Title")
              .description("d")
              .suggestionOld("old();")
              .suggestionNew("x")
              .build()
        }) {
      assertNotEquals(OWN, other, other.toString());
    }
    // The hand-written equals must still refuse another type that holds the same fields.
    Object sameFieldsOtherType = plain;
    assertNotEquals(OWN, sameFieldsOtherType);
  }
}
