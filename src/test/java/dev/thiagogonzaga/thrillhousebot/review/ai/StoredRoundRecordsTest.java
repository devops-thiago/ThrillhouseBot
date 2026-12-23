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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.PromptLabelScrubber;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The three records of a stored round ({@code closedEarlierRound}, {@code linkedIssueCriteria},
 * {@code heldForUnreadableRound}): the model must never write them, so the steps that persist a
 * response rebuild it without them, and only the orchestrator sets them after the verdict.
 */
class StoredRoundRecordsTest {

  private static final Path MAIN_SOURCES = Path.of("src", "main", "java");

  /**
   * One of the three records given a value on a builder: the setter's name with an argument. The
   * accessor of the same name takes none and is not counted.
   */
  private static final Pattern NAMED_ON_A_BUILDER =
      Pattern.compile(
          "\\.(closedEarlierRound|linkedIssueCriteria|heldForUnreadableRound)\\(\\s*[^)\\s]");

  /**
   * A step that rebuilds a response names what it keeps on {@code ReviewResponse.builder()}, and
   * what it does not name is dropped. The steps listed here keep the records they name, each from
   * the response it was handed. The two that persist a response, {@code
   * SummaryCall.persistWithSummary} and {@code PromptLabelScrubber.scrub}, name none: a model
   * answer that wrote one would otherwise be stored. A step that starts naming one is added here
   * with the reason it may carry it.
   */
  @Test
  void noStepOfTheReviewCarriesARecordOfAStoredRoundButTheListedOnes() throws IOException {
    var named = new TreeMap<String, Set<String>>();
    try (var sources = Files.walk(MAIN_SOURCES)) {
      for (var source : sources.filter(p -> p.toString().endsWith(".java")).toList()) {
        var name = source.getFileName().toString();
        if (!"ReviewResponse.java".equals(name)) {
          var records = namedIn(Files.readString(source));
          if (!records.isEmpty()) {
            named.put(name, records);
          }
        }
      }
    }

    assertEquals(
        Map.of(
            "CopiedNumberStage.java", Set.of("closedEarlierRound", "linkedIssueCriteria"),
            "DeclineLearningGuard.java", Set.of("closedEarlierRound"),
            "LinkedIssueCitations.java", Set.of("closedEarlierRound"),
            "ModelStatusScreen.java", Set.of("closedEarlierRound", "linkedIssueCriteria"),
            "ResponseRepairService.java", Set.of("closedEarlierRound", "linkedIssueCriteria")),
        named);
    assertFalse(named.containsKey("SummaryCall.java"), "the step that persists a response");
    assertFalse(named.containsKey("PromptLabelScrubber.java"), "the step that persists a response");
  }

  /** What the scan counts, and what it leaves alone. */
  @Test
  void theScanSeesARecordSetOnABuilderAndNotOneThatIsRead() {
    assertEquals(
        Set.of("closedEarlierRound"),
        namedIn("builder().closedEarlierRound(response.closedEarlierRound()).build()"));
    assertEquals(
        Set.of("linkedIssueCriteria", "heldForUnreadableRound"),
        namedIn(".linkedIssueCriteria(\n    verdicts)\n.heldForUnreadableRound(true)"));
    assertEquals(Set.of(), namedIn("var closed = response.closedEarlierRound();"));
    assertEquals(Set.of(), namedIn("if (response.heldForUnreadableRound()) {"));
    assertEquals(Set.of(), namedIn("response.withClosedEarlierRound(closed)"));
  }

  /** The scrub rebuilds the response it changes, and the rebuilt one carries none of the three. */
  @Test
  void aScrubbedResponseCarriesNoRecordOfAStoredRound() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("low")
            .file("src/A.java")
            .line(1)
            .title("Dimension 2 supply-chain class. Lines 1, 7 and 10 read")
            .description("d")
            .build();
    var closed = ReviewResponse.Finding.builder().risk("low").file("src/B.java").title("c").build();
    var written =
        new ReviewResponse(
            List.of(finding),
            List.of(),
            null,
            List.of(closed),
            List.of(new ReviewResponse.CriterionVerdict("c", "unmet", "e")),
            true,
            List.of());

    var scrubbed = PromptLabelScrubber.scrub(written);

    assertNotEquals(written, scrubbed);
    assertEquals(
        "Supply-chain class. Lines 1, 7 and 10 read", scrubbed.findings().getFirst().title());
    assertTrue(scrubbed.closedEarlierRound().isEmpty());
    assertTrue(scrubbed.linkedIssueCriteria().isEmpty());
    assertFalse(scrubbed.heldForUnreadableRound());
  }

  private static Set<String> namedIn(String source) {
    var records = new TreeSet<String>();
    NAMED_ON_A_BUILDER.matcher(source).results().forEach(match -> records.add(match.group(1)));
    return records;
  }
}
