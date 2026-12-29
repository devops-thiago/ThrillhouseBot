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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * #872: what the walkthrough recovery says when it recovers nothing. A production review dropped
 * all four {@code file_summaries} entries and logged only the counts, and the session row keeps the
 * response after normalization — so the shape that arrived was gone and the blank Changed Files
 * table could not be explained.
 *
 * <p>#1769: a recovery that keeps 2 of 13 entries leaves the table just as unexplained, so one that
 * drops more entries than it keeps describes the first dropped entry too.
 */
class FileSummariesDropDiagnosticsTest {

  private final ReviewResponseParser parser = new ReviewResponseParser(TestMappers.strict());

  private static String ch(int codePoint) {
    return String.valueOf((char) codePoint);
  }

  /** Every line the parser logged while it read {@code raw}, rendered as a handler would see it. */
  private List<String> linesFrom(String raw) {
    var records = new CopyOnWriteArrayList<LogRecord>();
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord logRecord) {
            records.add(logRecord);
          }

          @Override
          public void flush() {
            // Nothing buffered.
          }

          @Override
          public void close() {
            // Nothing to release.
          }
        };
    var logger =
        org.jboss.logmanager.LogContext.getLogContext()
            .getLogger(ReviewResponseParser.class.getName());
    var previousLevel = logger.getLevel();
    logger.addHandler(handler);
    logger.setLevel(Level.ALL);
    try {
      parser.parse(raw);
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previousLevel);
    }
    return records.stream()
        .map(
            r ->
                r.getParameters() != null && r.getParameters().length > 0
                    ? String.format(r.getMessage(), r.getParameters())
                    : r.getMessage())
        .toList();
  }

  /** The one line the recovery logged, or a failure naming what it logged instead. */
  private String onlyLineFrom(String raw) {
    var lines = linesFrom(raw);
    assertEquals(1, lines.size(), lines.toString());
    return lines.get(0);
  }

  private static String summaryOf(String fileSummaries) {
    return "{\"findings\": [], \"summary\": {\"total_findings\": 0, \"pr_purpose\": \"p\","
        + " \"file_summaries\": "
        + fileSummaries
        + "}}";
  }

  @Test
  void anAllDroppedRecoveryNamesTheNodeTypeAndTheFirstEntrysFieldNames() {
    // The production shape's stand-in: a key PATH_KEYS knows beside one SUMMARY_KEYS does not, so
    // every entry is dropped and the counts alone say nothing about why.
    var line =
        onlyLineFrom(
            summaryOf(
                """
                [{"file_path": "src/A.java", "change_summary": "adds a guard"},
                 {"file_path": "src/B.java", "change_summary": "new cache"}]"""));

    assertTrue(line.contains("2 entries"), line);
    assertTrue(line.contains("arrived as ARRAY"), line);
    assertTrue(line.contains("OBJECT with field(s) [file_path, change_summary]"), line);
  }

  @Test
  void aMapFormAScalarAndASingleEntryAreEachDescribed() {
    var mapForm = onlyLineFrom(summaryOf("{\"src/A.java\": 7}"));
    assertTrue(mapForm.contains("arrived as OBJECT"), mapForm);
    assertTrue(mapForm.contains("NUMBER with no fields"), mapForm);

    var scalar = onlyLineFrom(summaryOf("\"nothing worth calling out\""));
    assertTrue(scalar.contains("arrived as STRING"), scalar);
    assertTrue(scalar.contains("STRING with no fields"), scalar);

    var singleEntry = onlyLineFrom(summaryOf("{\"summary\": \"no path anywhere\"}"));
    assertTrue(singleEntry.contains("arrived as OBJECT"), singleEntry);
    assertTrue(singleEntry.contains("OBJECT with field(s) [summary]"), singleEntry);

    var emptyMap = onlyLineFrom(summaryOf("{}"));
    assertTrue(emptyMap.contains("recovered nothing from 0 entries"), emptyMap);
    assertTrue(emptyMap.endsWith("arrived as OBJECT, first entry OBJECT with no fields"), emptyMap);
  }

  @Test
  void theFieldNamesAreSanitizedAndBoundedInCountAndLength() {
    var longName = "x".repeat(60);
    // The U+000A stays raw rather than escaped: extractJson escapes control characters inside
    // string literals before the document is read, so this is the path a model's own stray
    // newline takes, and the name reaches the recovery as one<LF><RLO>two either way.
    var forged = "one" + ch(0x0A) + ch(0x202E) + "two";
    var entry = new StringBuilder("{\"" + longName + "\": 1, \"" + forged + "\": 1");
    for (var i = 0; i < 9; i++) {
      entry.append(", \"k").append(i).append("\": 1");
    }
    var line = onlyLineFrom(summaryOf("[" + entry.append("}]")));

    assertTrue(line.contains("x".repeat(40) + "…"), line);
    assertFalse(line.contains("x".repeat(41)), line);
    // Collapsed, not deleted: the line separator and the bidi override cannot forge a record.
    assertTrue(line.contains("one two"), line);
    assertFalse(line.contains(ch(0x0A)) || line.contains(ch(0x202E)), line);
    // Eight names at most, and the rest counted rather than listed.
    assertTrue(line.contains("k5"), line);
    assertFalse(line.contains("k6"), line);
    assertTrue(line.contains("and 3 more"), line);
  }

  @Test
  void aPartlyRecoveredResponseKeepsTheCountLineAndDescribesNoShape() {
    // One entry in, one out. Describing the miss here would log the shape on every review a single
    // stray entry appears in, so the line stays the count it always was.
    var line =
        onlyLineFrom(
            summaryOf(
                """
                [{"file": "src/A.java", "description": "adds a guard"},
                 {"file_path": "src/B.java", "change_summary": "new cache"}]"""));

    assertTrue(line.contains("recovered 1 entry and dropped 1"), line);
    assertFalse(line.contains("arrived as"), line);
  }

  /** {@code count} entries written with {@code template}, whose {@code #} is the entry's number. */
  private static String entries(int count, String template) {
    return IntStream.range(0, count)
        .mapToObj(i -> template.replace("#", String.valueOf(i)))
        .collect(Collectors.joining(", "));
  }

  @Test
  void aRecoveryThatDropsMostEntriesNamesTheFirstDroppedEntrysFieldNames() {
    // The readable entries come first, so describing element zero would describe a recovered one.
    var raw =
        summaryOf(
            "["
                + entries(2, "{\"file\": \"src/Kept#.java\", \"description\": \"adds a guard\"}")
                + ", "
                + entries(11, "{\"target\": \"src/Lost#.java\", \"what\": \"new cache\"}")
                + "]");

    var line = onlyLineFrom(raw);

    assertEquals(
        "Review response file_summaries did not match the schema — recovered 2 entries and dropped"
            + " 11; unrecovered entries render as blank walkthrough rows; it arrived as ARRAY,"
            + " first dropped entry OBJECT with field(s) [target, what]",
        line);
    assertEquals(
        List.of(
            new ReviewResponse.FileSummary("src/Kept0.java", "adds a guard"),
            new ReviewResponse.FileSummary("src/Kept1.java", "adds a guard")),
        parser.parse(raw).summary().fileSummaries());
  }

  @Test
  void aRecoveryThatKeepsAllButOneEntryLogsCountsOnly() {
    var line =
        onlyLineFrom(
            summaryOf(
                "[{\"target\": \"src/Lost.java\", \"what\": \"new cache\"}, "
                    + entries(12, "{\"file\": \"src/K#.java\", \"description\": \"adds a guard\"}")
                    + "]"));

    assertEquals(
        "Review response file_summaries did not match the schema — recovered 12 entries and"
            + " dropped 1; unrecovered entries render as blank walkthrough rows",
        line);
  }

  @Test
  void theShapeIsDescribedOnlyOnceMoreEntriesAreDroppedThanKept() {
    var kept = entries(2, "\"src/K#.java: adds a guard\"");

    var half = onlyLineFrom(summaryOf("[" + kept + ", " + entries(2, "{\"what\": #}") + "]"));
    assertTrue(
        half.endsWith("dropped 2; unrecovered entries render as blank walkthrough rows"), half);

    var most = onlyLineFrom(summaryOf("[" + kept + ", " + entries(3, "{\"what\": #}") + "]"));
    assertTrue(most.contains("recovered 2 entries and dropped 3"), most);
    assertTrue(most.endsWith("first dropped entry OBJECT with field(s) [what]"), most);
  }

  @Test
  void aMapFormThatDropsMostEntriesIsDescribedAsAnObject() {
    var line =
        onlyLineFrom(
            summaryOf(
                """
                {"src/A.java": "adds a guard",
                 "src/B.java": {"what": "new cache"},
                 "src/C.java": {"other": "new test"}}"""));

    assertTrue(line.contains("recovered 1 entry and dropped 2"), line);
    assertTrue(line.contains("it arrived as OBJECT"), line);
    assertTrue(line.endsWith("first dropped entry OBJECT with field(s) [what]"), line);
    // The map's own keys are paths, not field names of the entry.
    assertFalse(line.contains("src/"), line);
  }

  @Test
  void aDroppedEntryThatIsNoObjectIsDescribedByItsNodeType() {
    var kept = "{\"file\": \"src/A.java\", \"description\": \"adds a guard\"}";
    var rest = ", {\"what\": \"new cache\"}, 7]";

    for (var dropped :
        List.of(
            List.of("\"prose without a separator\"", "STRING"),
            List.of("4711", "NUMBER"),
            List.of("true", "BOOLEAN"),
            List.of("null", "NULL"),
            List.of("[{\"path\": \"src/B.java\", \"summary\": \"nested\"}]", "ARRAY"))) {
      var line = onlyLineFrom(summaryOf("[" + kept + ", " + dropped.get(0) + rest));

      assertTrue(line.contains("recovered 1 entry and dropped 3"), line);
      assertTrue(
          line.endsWith(
              "it arrived as ARRAY, first dropped entry " + dropped.get(1) + " with no fields"),
          line);
    }
  }

  @Test
  void aPartlyRecoveredResponseSanitizesAndBoundsHostileFieldNamesAndLogsNoValue() {
    var forged = "a" + ch(0x0A) + "ERROR [x] forged" + ch(0x1B) + "[2J" + ch(0x2028) + "%s %n";
    var line =
        onlyLineFrom(
            summaryOf(
                "[\"src/A.java: adds a guard\", {\""
                    + forged
                    + "\": \"SECRET-VALUE\", \""
                    + "x".repeat(10_000)
                    + "\": {\"inner\": \"SECRET-VALUE\"}, "
                    + entries(5_000, "\"k#\": \"SECRET-VALUE\"")
                    + "}, 7]"));

    assertTrue(
        line.endsWith(
            "first dropped entry OBJECT with field(s) [a ERROR [x] forged [2J %s %n, "
                + "x".repeat(40)
                + "…, k0, k1, k2, k3, k4, k5] and 4994 more"),
        line);
    assertTrue(line.chars().noneMatch(Character::isISOControl), line);
    assertFalse(line.contains("SECRET-VALUE") || line.contains("inner"), line);
  }

  @Test
  void aConformingResponseLogsNothing() {
    assertEquals(
        List.of(),
        linesFrom(summaryOf("[{\"path\": \"src/A.java\", \"summary\": \"adds a guard\"}]")));
  }
}
