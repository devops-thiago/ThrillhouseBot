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

import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

/**
 * #1631: the stand-in screen reads a file once per review, whatever the number of findings on it or
 * the number of build arguments they declare. Each test compares two runs on one machine, so the
 * bound holds on a slow one too.
 */
class StandInCostTest {

  /** How many times the slower run may take the faster one, with room for noise. */
  private static final int RATIO = 4;

  /** Milliseconds of noise allowed on top of the ratio. */
  private static final long SLACK_MS = 150;

  private static String patch(List<String> lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.size() + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return sb.toString();
  }

  /**
   * The faster of two screenings of {@code findings}, each on a resolver built for it: the first
   * warms the code up.
   */
  private static long fastestMs(String file, String patch, List<ReviewResponse.Finding> findings) {
    var scan = new SecurityScan(true, true, 3.5, List.of());
    long fastest = Long.MAX_VALUE;
    for (int run = 0; run < 2; run++) {
      var resolver = new DiffLineResolver(Map.of(file, patch));
      long start = System.nanoTime();
      scan.withoutStandInSecrets(ReviewResponse.builder().findings(findings).build(), resolver);
      fastest = Math.min(fastest, (System.nanoTime() - start) / 1_000_000);
    }
    return fastest;
  }

  @Test
  void twentyFindingsOnAFileCostAboutWhatOneDoes() {
    var lines = new ArrayList<String>();
    lines.add("ENV API_TOKEN=${API_TOKEN}");
    // The longest line the assignment rule reads, in the shape that costs it the most.
    var filler = "a.".repeat(499) + "a";
    lines.addAll(Collections.nCopies(400, filler));
    var text = patch(lines);
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file("Dockerfile")
            .line(1)
            .title("Hardcoded API token is baked into the image")
            .description("d")
            .build();
    long one = fastestMs("Dockerfile", text, List.of(finding));
    long twenty = fastestMs("Dockerfile", text, Collections.nCopies(20, finding));

    assertTrue(twenty <= RATIO * one + SLACK_MS, "20 findings took " + twenty + " ms, 1 " + one);
  }

  @Test
  void aFindingOnABuildArgumentCostsAboutWhatOneOnTheLineThatCopiesItDoes() {
    // Each line names the argument, so the stage walk takes the whole file in, and holds words of
    // 39 letters: from each of their letters the secret scan's generic rule reads up to 40 on,
    // then steps back through them, trying every credential word at each. The file stays under
    // what the copied-variable check reads whole, so the finding on the copy reads all of it.
    var text = patch(namingTheArgument(550, i -> "ENV H" + i + "=${API_TOKEN} NOTE=" + WORDS));

    long argument = fastestMs("Dockerfile", text, List.of(onTheArgument()));
    long copy = fastestMs("Dockerfile", text, List.of(onTheCopy()));

    assertTrue(
        argument <= RATIO * copy + SLACK_MS,
        "the finding on the argument took " + argument + " ms, the one on its copy " + copy);
  }

  /** Words of 39 letters, the shape the secret scan's generic rule weighs the longest. */
  private static final String WORDS = ("a".repeat(39) + "/").repeat(22);

  /**
   * A Dockerfile whose build argument {@code API_TOKEN} line 3 copies, then {@code count} lines
   * {@code line} writes, each naming the argument, so the stage walk takes every one in.
   */
  private static List<String> namingTheArgument(int count, IntFunction<String> line) {
    var lines = new ArrayList<String>();
    lines.add("FROM alpine:3.20");
    lines.add("ARG API_TOKEN");
    lines.add("ENV API_TOKEN=${API_TOKEN}");
    for (int i = 0; i < count; i++) {
      lines.add(line.apply(i));
    }
    return lines;
  }

  private static ReviewResponse.Finding onTheArgument() {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("medium")
        .file("Dockerfile")
        .line(2)
        .title("API token build argument is baked into the image")
        .description("d")
        .build();
  }

  private static ReviewResponse.Finding onTheCopy() {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("medium")
        .file("Dockerfile")
        .line(3)
        .title("Hardcoded API token is baked into the image")
        .description("d")
        .build();
  }

  /** Screens {@code findings} on a Dockerfile of {@code lines}, all on one resolver. */
  private static void screen(List<String> lines, List<ReviewResponse.Finding> findings) {
    new SecurityScan(true, true, 3.5, List.of())
        .withoutStandInSecrets(
            ReviewResponse.builder().findings(findings).build(),
            new DiffLineResolver(Map.of("Dockerfile", patch(lines))));
  }

  @Test
  void aFileIsJudgedWithinItsBudgetWhateverItsLinesHold() {
    var copies = new StringBuilder("ENV");
    for (int k = 0; k < 40; k++) {
      copies.append(" C").append(k).append("=${API_TOKEN}");
    }
    List<IntFunction<String>> shapes =
        List.of(
            i -> "ENV H" + i + "=${API_TOKEN} NOTE=" + "a".repeat(900),
            i -> "ENV H" + i + "=${API_TOKEN} NOTE=" + WORDS,
            i -> "ENV H" + i + "=" + "$API_TOKEN".repeat(98),
            i -> copies.toString(),
            // Lines the walk takes in without parsing them: the reading parses them after it.
            i -> "RUN curl -H \"x: $API_TOKEN\" https://example.net/" + "a".repeat(900));
    var findings = new ArrayList<ReviewResponse.Finding>();
    for (int i = 0; i < 15; i++) {
      findings.add(onTheArgument());
      findings.add(onTheCopy());
    }
    for (var shape : shapes) {
      var lines = namingTheArgument(2000, shape);
      long before = StandInFile.CHARACTERS_JUDGED.get();

      screen(lines, findings);

      long judged = StandInFile.CHARACTERS_JUDGED.get() - before;
      assertTrue(
          judged <= (long) StandInFile.JUDGED_CHARACTERS + StandInFile.WHOLE_FILE_CHARACTERS,
          judged + " characters judged of " + lines.get(3));
    }
  }

  @Test
  void aWorkflowIsJudgedWithinItsBudgetWhateverItsRunValuesHold() {
    var lines = new ArrayList<>(List.of("jobs:", "  build:", "    env:"));
    lines.add("      API_TOKEN: ${{ secrets.API_TOKEN }}");
    lines.add("    steps:");
    lines.add("      - run: |");
    for (int i = 0; i < 2000; i++) {
      lines.add("          echo " + WORDS);
    }
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(".github/workflows/ci.yml")
            .line(3)
            .title("API token secret is exported to every step")
            .description("d")
            .build();
    long before = StandInFile.CHARACTERS_JUDGED.get();

    new SecurityScan(true, true, 3.5, List.of())
        .withoutStandInSecrets(
            ReviewResponse.builder().findings(Collections.nCopies(30, finding)).build(),
            new DiffLineResolver(Map.of(".github/workflows/ci.yml", patch(lines))));

    long judged = StandInFile.CHARACTERS_JUDGED.get() - before;
    assertTrue(
        judged <= (long) StandInFile.JUDGED_CHARACTERS + StandInFile.WHOLE_FILE_CHARACTERS,
        judged + " characters judged");
  }

  @Test
  void eachLineIsParsedOnceWhateverTheNumberOfFindings() {
    var lines = namingTheArgument(300, i -> "ENV KEY" + i + "_TOKEN=${API_TOKEN}");
    var findings = new ArrayList<ReviewResponse.Finding>();
    for (int i = 0; i < 15; i++) {
      findings.add(onTheArgument());
      findings.add(onTheCopy());
    }
    long before = SecretScanner.ASSIGNMENT_PARSES.get();

    screen(lines, findings);

    long parsed = SecretScanner.ASSIGNMENT_PARSES.get() - before;
    assertTrue(parsed <= lines.size(), parsed + " parses of " + lines.size() + " lines");
  }

  @Test
  void manyBuildArgumentsInAStageCostAboutWhatAFewDo() {
    long few = walkMs(10);
    long many = walkMs(400);

    assertTrue(many <= RATIO * few + SLACK_MS, "400 arguments took " + many + " ms, 10 " + few);
  }

  /** A finding whose quote holds {@code arguments} bare build arguments over a long stage. */
  private static long walkMs(int arguments) {
    var lines = new ArrayList<String>();
    lines.add("FROM alpine:3.20");
    var quote = new StringBuilder();
    for (int i = 0; i < arguments; i++) {
      lines.add("ARG A" + i);
      quote.append("ARG A").append(i).append('\n');
    }
    lines.add("ENV API_TOKEN=${A0}");
    lines.addAll(Collections.nCopies(1000, "RUN echo " + "x ".repeat(450)));
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file("Dockerfile")
            .line(2)
            .title("Hardcoded API token is baked into the image")
            .description("d")
            .suggestionOld(quote.toString())
            .build();
    return fastestMs("Dockerfile", patch(lines), List.of(finding));
  }

  @Test
  void theUseCheckWeighsEachLineReadByItsOwnNames() {
    var lines = new ArrayList<String>();
    lines.add("FROM alpine:3.20");
    lines.add("ARG API_TOKEN");
    for (int i = 0; i < 2000; i++) {
      lines.add("ENV KEY" + i + "_TOKEN=${API_TOKEN}");
    }
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file("Dockerfile")
            .line(2)
            .title("API token passed as a build arg is baked into the image")
            .description("d")
            .build();
    long before = StandInLines.NAMES_WEIGHED.get();

    new SecurityScan(true, true, 3.5, List.of())
        .withoutStandInSecrets(
            ReviewResponse.builder().findings(List.of(finding)).build(),
            new DiffLineResolver(Map.of("Dockerfile", patch(lines))));

    long weighed = StandInLines.NAMES_WEIGHED.get() - before;
    // Each line read but the first weighs at least one name.
    assertTrue(weighed >= lines.size() - 1L, weighed + " names weighed for " + lines.size());
    assertTrue(weighed <= 4L * lines.size(), weighed + " names weighed for " + lines.size());
  }

  @Test
  void theStageWalkStepsOverEachLineOnceWhateverTheNumberOfArguments() {
    var lines = new ArrayList<String>();
    lines.add("FROM alpine:3.20");
    var quote = new StringBuilder();
    for (int i = 0; i < 400; i++) {
      lines.add("ARG A" + i);
      quote.append("ARG A").append(i).append('\n');
    }
    lines.add("ENV API_TOKEN=${A0}");
    lines.addAll(Collections.nCopies(1000, "RUN echo build"));
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file("Dockerfile")
            .line(2)
            .title("Hardcoded API token is baked into the image")
            .description("d")
            .suggestionOld(quote.toString())
            .build();
    long before = StandInLines.STAGE_LINES_VISITED.get();

    new SecurityScan(true, true, 3.5, List.of())
        .withoutStandInSecrets(
            ReviewResponse.builder().findings(List.of(finding)).build(),
            new DiffLineResolver(Map.of("Dockerfile", patch(lines))));

    long visited = StandInLines.STAGE_LINES_VISITED.get() - before;
    // One pass, from the first argument to the end of the stage.
    assertTrue(visited >= lines.size() - 1L, visited + " lines visited of " + lines.size());
    assertTrue(visited <= 2L * lines.size(), visited + " lines visited of " + lines.size());
  }

  /** Screens one finding on {@code line} of {@code file}, whose lines are {@code lines}. */
  private static void screen(String file, List<String> lines, int line, String title) {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(file)
            .line(line)
            .title(title)
            .description("d")
            .build();
    new SecurityScan(true, true, 3.5, List.of())
        .withoutStandInSecrets(
            ReviewResponse.builder().findings(List.of(finding)).build(),
            new DiffLineResolver(Map.of(file, patch(lines))));
  }

  @Test
  void aWalkedEnvKeyStepsOverEachLineAFewTimes() {
    var lines = new ArrayList<String>();
    lines.add("env:");
    lines.add("  API_TOKEN: ${{ secrets.API_TOKEN }}");
    lines.add("jobs:");
    lines.add("  build:");
    lines.add("    steps:");
    lines.add("      - run: |");
    // A run: value whose lines read as run: keys, each one indented deeper.
    for (int i = 0; i < 300; i++) {
      lines.add(" ".repeat(10 + i) + "run: |");
    }
    long before = StandInLines.YAML_LINES_VISITED.get();

    screen(".github/workflows/ci.yml", lines, 1, "API token secret is exported to every job");

    long visited = StandInLines.YAML_LINES_VISITED.get() - before;
    assertTrue(visited >= lines.size() - 1L, visited + " lines visited of " + lines.size());
    assertTrue(visited <= 4L * lines.size(), visited + " lines visited of " + lines.size());
  }

  @Test
  void aWalkedBuildArgumentWeighsEachCopyAboutOnce() {
    int copies = 0;
    var lines = new ArrayList<String>();
    lines.add("FROM alpine:3.20");
    lines.add("ARG A");
    for (int i = 0; i < 200; i++) {
      var line = new StringBuilder("ENV");
      for (int k = 0; k < 50; k++) {
        line.append(" B").append(i).append('_').append(k).append("=${A}");
        copies++;
      }
      lines.add(line.toString());
    }
    long before = StandInLines.COPIES_WEIGHED.get();

    screen("Dockerfile", lines, 2, "API token build argument is exposed in the image");

    long weighed = StandInLines.COPIES_WEIGHED.get() - before;
    assertTrue(weighed >= copies, weighed + " identifiers weighed for " + copies + " copies");
    assertTrue(weighed <= 4L * copies, weighed + " identifiers weighed for " + copies + " copies");
  }

  @Test
  void manyEnvKeysReadTogetherStepOverEachLineAFewTimes() {
    var lines = new ArrayList<String>();
    // Each env: key holds the ones above it: its mapping is indented less.
    for (int i = 0; i < 300; i++) {
      lines.add(" ".repeat(2 * (299 - i)) + "env:");
    }
    lines.add("  API_TOKEN: ${{ secrets.API_TOKEN }}");
    var file = ".github/workflows/ci.yml";
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(file)
            .line(1)
            .title("API token secret is exported to every job")
            .description("d")
            .suggestionOld(String.join("\n", lines))
            .build();
    long before = StandInLines.YAML_LINES_VISITED.get();

    new SecurityScan(true, true, 3.5, List.of())
        .withoutStandInSecrets(
            ReviewResponse.builder().findings(List.of(finding)).build(),
            new DiffLineResolver(Map.of(file, patch(lines))));

    long visited = StandInLines.YAML_LINES_VISITED.get() - before;
    // A few steps for each key, wherever it sits: its entries and its mapping, a step each at
    // least, and no walk goes back over the keys walked before it.
    assertTrue(visited >= 2L * (lines.size() - 1), visited + " lines visited of " + lines.size());
    assertTrue(visited <= 8L * lines.size(), visited + " lines visited of " + lines.size());
  }

  @Test
  void envKeysInsideAMappingWalkedAlreadyAreNotWalkedAgain() {
    var lines = new ArrayList<String>();
    // Each env: key sits in a mapping inside the one of the key above it.
    for (int i = 0; i < 150; i++) {
      lines.add("  ".repeat(i) + "env:");
      lines.add("  ".repeat(i) + "job" + i + ":");
    }
    var file = ".github/workflows/ci.yml";
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(file)
            .line(1)
            .title("API token secret is exported to every job")
            .description("d")
            .suggestionOld(String.join("\n", lines))
            .build();
    long before = StandInLines.YAML_LINES_VISITED.get();

    new SecurityScan(true, true, 3.5, List.of())
        .withoutStandInSecrets(
            ReviewResponse.builder().findings(List.of(finding)).build(),
            new DiffLineResolver(Map.of(file, patch(lines))));

    long visited = StandInLines.YAML_LINES_VISITED.get() - before;
    assertTrue(visited >= lines.size() - 1L, visited + " lines visited of " + lines.size());
    assertTrue(visited <= 8L * lines.size(), visited + " lines visited of " + lines.size());
  }

  @Test
  void aChainOfStagesHoldsEachCarriedNameAboutOnce() {
    int copies = 0;
    var lines = new ArrayList<String>();
    lines.add("FROM alpine:3.20 AS s0");
    lines.add("ARG A");
    for (int i = 0; i < 40; i++) {
      var line = new StringBuilder("ENV");
      for (int k = 0; k < 25; k++) {
        line.append(" B").append(i).append('_').append(k).append("=${A}");
        copies++;
      }
      lines.add(line.toString());
    }
    // Each stage builds on the one before, inheriting every name the first one's ENV sets.
    for (int n = 1; n <= 400; n++) {
      lines.add("FROM s" + (n - 1) + " AS s" + n);
    }
    long before = StandInLines.STAGE_NAMES_HELD.get();

    screen("Dockerfile", lines, 2, "API token build argument is baked into the image");

    long held = StandInLines.STAGE_NAMES_HELD.get() - before;
    assertTrue(held >= copies, held + " names held for " + copies + " copies");
    assertTrue(
        held <= 4L * copies + 8L * lines.size(),
        held + " names held for " + copies + " copies over " + lines.size() + " lines");
  }

  @Test
  void aChainOfStagesThatEachSetNamesStopsPastTheCap() {
    var lines = new ArrayList<String>();
    lines.add("FROM alpine:3.20 AS s0");
    lines.add("ARG API_TOKEN");
    lines.add("ENV API_TOKEN=${API_TOKEN}");
    // Each stage sets a name of its own, so the chain it inherits grows by a stage.
    for (int n = 1; n <= 400; n++) {
      lines.add("FROM s" + (n - 1) + " AS s" + n);
      lines.add("ENV COPY_" + n + "=${API_TOKEN}");
    }
    long before = StandInLines.STAGE_NAMES_HELD.get();

    screen("Dockerfile", lines, 2, "API token build argument is baked into the image");

    long held = StandInLines.STAGE_NAMES_HELD.get() - before;
    assertTrue(held <= 32L * lines.size(), held + " names held over " + lines.size() + " lines");
  }
}
