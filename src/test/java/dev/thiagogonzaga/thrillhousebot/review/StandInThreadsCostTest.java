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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #1631: the declaration rail a carried stand-in finding is held to ({@link
 * StandInLines#copiedVariablesDeclaredInView}) costs about what the lines it reads cost, not their
 * square. Each test compares two runs on one machine, so the bound holds on a slow one too.
 */
class StandInThreadsCostTest {

  /** The copies the smaller shape holds. */
  private static final int SMALL = 100;

  /**
   * The copies the larger shape holds: sixteen times as many, a file the screen still reads within
   * what it judges of one ({@link StandInFile#JUDGED_CHARACTERS}).
   */
  private static final int LARGE = 16 * SMALL;

  /**
   * How many times the larger run may take the smaller: sixteen for lines read once, with room for
   * noise, and well short of the two hundred and fifty-six their square would cost.
   */
  private static final int RATIO = 32;

  /** Milliseconds of noise allowed on top of the ratio. */
  private static final long SLACK_MS = 150;

  private static final String DOCKERFILE = "Dockerfile";

  private static final String WORKFLOW = ".github/workflows/deploy.yml";

  @Test
  void theRailOnADockerfileCostsAboutItsLinesNotTheirSquare() {
    long small = fastestRailMs(DOCKERFILE, dockerfile(SMALL), SMALL + 2);
    long large = fastestRailMs(DOCKERFILE, dockerfile(LARGE), LARGE + 2);

    assertTrue(
        large <= RATIO * small + SLACK_MS,
        LARGE + " copies took " + large + " ms, " + SMALL + " " + small);
  }

  @Test
  void theRailOnAWorkflowCostsAboutItsLinesNotTheirSquare() {
    long small = fastestRailMs(WORKFLOW, workflow(SMALL), SMALL + 8);
    long large = fastestRailMs(WORKFLOW, workflow(LARGE), LARGE + 8);

    assertTrue(
        large <= RATIO * small + SLACK_MS,
        LARGE + " copies took " + large + " ms, " + SMALL + " " + small);
  }

  /**
   * The declarations are worked out in one pass down a file, whatever the number of carried
   * findings on it: five findings cost the pass one does.
   */
  @Test
  void theDeclarationsAreReadOnceAFileWhateverTheNumberOfFindings() {
    var lines = dockerfile(SMALL);
    var scan = new SecurityScan(true, true, 3.5, List.of());
    for (int findings : new int[] {1, 5}) {
      var resolver = resolver(DOCKERFILE, lines);
      long before = StandInDeclarations.LINES_VISITED.get();
      for (int k = 0; k < findings; k++) {
        var finding =
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("medium")
                .file(DOCKERFILE)
                .line(SMALL + 2)
                .title("API_TOKEN is baked into the image (" + k + ")")
                .description("The secret token is persisted in the image config.")
                .build();
        assertTrue(scan.reportsCarriedStandInSecret(finding, 0, resolver), "closed " + k);
      }

      assertEquals(
          lines.size(), StandInDeclarations.LINES_VISITED.get() - before, findings + " findings");
    }
  }

  /**
   * On a changed file, where a carried finding's line is read only where its quote stands once in
   * the file, the file is searched for a quote once, whatever the number of findings quoting it.
   */
  @Test
  void aQuoteIsSearchedForOnceAFileWhateverTheNumberOfFindings() {
    var lines = dockerfile(SMALL);
    var scan = new SecurityScan(true, true, 3.5, List.of());
    for (int findings : new int[] {1, 5}) {
      var resolver =
          new DiffLineResolver(
              Map.of(DOCKERFILE, addedPatch(lines)),
              List.of(DOCKERFILE),
              DiffLineResolver.HeadFiles.NONE,
              (round, file) -> FileChange.CHANGED);
      long before = DiffLineResolver.QUOTE_SEARCHES.get();
      for (int k = 0; k < findings; k++) {
        var finding =
            ReviewResponse.Finding.builder()
                .risk("high")
                .confidence("medium")
                .file(DOCKERFILE)
                .line(SMALL + 2)
                .title("API_TOKEN is baked into the image (" + k + ")")
                .description("The secret token is persisted in the image config.")
                .suggestionOld("ARG API_TOKEN")
                .build();
        assertTrue(scan.reportsCarriedStandInSecret(finding, 0, resolver), "closed " + k);
      }

      assertEquals(1, DiffLineResolver.QUOTE_SEARCHES.get() - before, findings + " findings");
    }
  }

  /**
   * A Dockerfile of {@code copies} filler lines, a bare {@code ARG API_TOKEN} on line {@code copies
   * + 2}, and {@code copies} keys that copy it: the stage walk reads every copy, and each needs the
   * argument declared above it.
   */
  static List<String> dockerfile(int copies) {
    var lines = new ArrayList<String>();
    lines.add("FROM alpine:3.20");
    for (int i = 0; i < copies; i++) {
      lines.add("RUN echo filler");
    }
    lines.add("ARG API_TOKEN");
    for (int i = 0; i < copies; i++) {
      lines.add("ENV K" + i + "_TOKEN=${API_TOKEN}");
    }
    return lines;
  }

  /**
   * A workflow whose {@code env:} holds {@code copies} other entries before it declares {@code
   * API_TOKEN} from a secret, and whose job's {@code env:} key, on line {@code copies + 8}, holds
   * {@code copies} entries that copy it.
   */
  static List<String> workflow(int copies) {
    var lines = new ArrayList<String>(List.of("name: deploy", "on: push", "env:"));
    for (int i = 0; i < copies; i++) {
      lines.add("  FILLER_" + i + ": plain");
    }
    lines.addAll(
        List.of(
            "  API_TOKEN: ${{ secrets.API_TOKEN }}",
            "jobs:",
            "  deploy:",
            "    runs-on: ubuntu-latest",
            "    env:"));
    for (int i = 0; i < copies; i++) {
      lines.add("      K" + i + "_TOKEN: ${{ env.API_TOKEN }}");
    }
    lines.addAll(List.of("    steps:", "      - run: ./deploy.sh"));
    return lines;
  }

  /**
   * The faster of two runs of the rail for a finding on {@code line} of {@code path}, each on a
   * resolver built for it, after the reading and the copy check it follows: the first warms the
   * code up.
   */
  private static long fastestRailMs(String path, List<String> lines, int line) {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(path)
            .line(line)
            .title("API_TOKEN is baked into the image")
            .description("The secret token is persisted in the image config.")
            .build();
    long fastest = Long.MAX_VALUE;
    for (int run = 0; run < 2; run++) {
      var read = StandInLines.of(finding, resolver(path, lines));
      assertTrue(read.assignOnlyStandIns(3.5), "the lines assign stand-ins only");
      long start = System.nanoTime();
      boolean declared = read.copiedVariablesDeclaredInView();
      fastest = Math.min(fastest, (System.nanoTime() - start) / 1_000_000);
      assertTrue(declared, "every copy is declared above it");
    }
    return fastest;
  }

  /** A patch that adds a file of {@code lines}. */
  private static String addedPatch(List<String> lines) {
    var patch = new StringBuilder("@@ -0,0 +1," + lines.size() + " @@\n");
    for (var text : lines) {
      patch.append('+').append(text).append('\n');
    }
    return patch.toString();
  }

  /**
   * A resolver for {@code path} added whole, unchanged since the round that raised its findings.
   */
  static DiffLineResolver resolver(String path, List<String> lines) {
    return new DiffLineResolver(
        Map.of(path, addedPatch(lines)),
        List.of(path),
        DiffLineResolver.HeadFiles.NONE,
        (round, file) -> FileChange.UNCHANGED);
  }
}
