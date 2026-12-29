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

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * #1631: the declaration rail a carried stand-in finding is held to reads a file within what the
 * screen judges of it ({@link StandInFile#JUDGED_CHARACTERS}), whichever check runs first.
 */
class StandInThreadsBudgetTest {

  private static final String DOCKERFILE = "Dockerfile";

  /**
   * The rail asked before the screen's own check, on a reading the budget cut short (a finding on
   * the {@code ARG} line reads every key the stage copies it into, more than the screen judges of
   * one file), holds the finding and parses no line: it reads only what the reading parsed.
   */
  @Test
  void theRailAskedFirstOnAnIncompleteReadingParsesNothingAndHolds() {
    var lines = new ArrayList<String>(List.of("FROM alpine:3.20", "ARG API_TOKEN"));
    for (int i = 0; i < 6000; i++) {
      lines.add("ENV K" + i + "_TOKEN=${API_TOKEN}");
    }
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(DOCKERFILE)
            .line(2)
            .title("API_TOKEN is baked into the image")
            .description("The secret token is persisted in the image config.")
            .build();
    var read = StandInLines.of(finding, StandInThreadsCostTest.resolver(DOCKERFILE, lines));
    long parses = SecretScanner.ASSIGNMENT_PARSES.get();

    assertFalse(read.copiedVariablesDeclaredInView());
    assertEquals(parses, SecretScanner.ASSIGNMENT_PARSES.get(), "no line parsed");
  }

  /**
   * A view within the budget whose file has spent it on other lines: the declarations stop at the
   * first line the budget cannot parse, as at a gap, so a copy below it is not read as declared.
   */
  @Test
  void theDeclarationsStopAtTheFirstLineTheBudgetCannotParse() {
    var numbered = new TreeMap<Integer, String>();
    numbered.put(1, "FROM alpine:3.20");
    numbered.put(2, "ARG API_TOKEN");
    int filler = 900;
    for (int i = 0; i < filler; i++) {
      numbered.put(i + 3, "RUN echo " + "f".repeat(90) + i);
    }
    int copy = filler + 3;
    numbered.put(copy, "ENV X_TOKEN=${API_TOKEN}");
    var file = new StandInFile(DOCKERFILE, numbered, true, Optional::empty);
    var view = file.diff();
    // Judging spends each line twice, parsed and weighed: the lines run the budget out.
    numbered.keySet().forEach(line -> view.standsIn(line, 3.5));
    assertTrue(file.budgetSpent(), "the budget is spent");

    var declarations = StandInDeclarations.of(view, true);

    assertFalse(declarations.holdsDownTo(copy), "the copy is past what was parsed");
    assertTrue(declarations.declaredAbove("api_token", copy), "line 2 was parsed in time");
  }
}
