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

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * What the stand-in screen tests share (#1631): the scans the screen runs under, the files and
 * findings they read, and the assertions on what the screen keeps or drops.
 */
final class StandInScreenFixtures {

  private StandInScreenFixtures() {}

  /**
   * The screen runs whether or not the scan is on, and a threshold raised to quiet the scan does
   * not raise the bar the screen reads a written-out value with.
   */
  static final List<SecurityScan> SCANS =
      List.of(
          SecurityScan.disabled(),
          new SecurityScan(true, true, 3.5, List.of()),
          new SecurityScan(true, false, 6.0, List.of()));

  /** A file the pull request adds, one patch line per argument. */
  static FileDiff added(String name, String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return FileDiff.builder(name)
        .status("added")
        .additions(lines.length)
        .changes(lines.length)
        .patch(sb.toString())
        .build();
  }

  /** A file the pull request adds, each line ending in {@code eol} before its line feed. */
  static FileDiff addedEnding(String eol, String name, String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append(eol).append('\n');
    }
    return FileDiff.builder(name)
        .status("added")
        .additions(lines.length)
        .changes(lines.length)
        .patch(sb.toString())
        .build();
  }

  /**
   * The line ends a pull request's files come with: a line feed, and a carriage return before one.
   */
  static final List<String> LINE_ENDS = List.of("", "\r");

  static ReviewResponse.Finding finding(
      String file, int line, String title, String description, String suggestionOld) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("medium")
        .file(file)
        .line(line)
        .title(title)
        .description(description)
        .suggestionOld(suggestionOld)
        .build();
  }

  static DiffLineResolver resolver(FileDiff... files) {
    var patches = new HashMap<String, String>();
    for (var file : files) {
      patches.put(file.filename(), file.patch());
    }
    return new DiffLineResolver(patches);
  }

  static void assertDropped(ReviewResponse.Finding finding, FileDiff... files) {
    for (var scan : SCANS) {
      var screened =
          scan.withoutStandInSecrets(
              ReviewResponse.builder().findings(List.of(finding)).build(), resolver(files));
      assertTrue(screened.findings().isEmpty(), finding.title() + " was kept");
    }
  }

  static void assertKept(ReviewResponse.Finding finding, FileDiff... files) {
    for (var scan : SCANS) {
      var screened =
          scan.withoutStandInSecrets(
              ReviewResponse.builder().findings(List.of(finding)).build(), resolver(files));
      assertEquals(List.of(finding), screened.findings(), finding.title() + " was dropped");
    }
  }

  /** Whether the screen drops {@code finding}, read through a resolver {@code resolvers} builds. */
  static boolean dropped(ReviewResponse.Finding finding, Supplier<DiffLineResolver> resolvers) {
    var verdicts = new HashSet<Boolean>();
    for (var scan : SCANS) {
      verdicts.add(
          scan.withoutStandInSecrets(
                  ReviewResponse.builder().findings(List.of(finding)).build(), resolvers.get())
              .findings()
              .isEmpty());
    }
    assertEquals(1, verdicts.size(), "the scans disagree on " + finding.title());
    return verdicts.iterator().next();
  }

  /**
   * A resolver over one file's patch that reads the file at the head commit from {@code head}, or
   * reads nothing when it is null, counting each read in {@code reads}.
   */
  static DiffLineResolver withHead(
      String file, String patch, List<String> head, AtomicInteger reads) {
    return new DiffLineResolver(
        Map.of(file, patch),
        List.of(file),
        path -> {
          reads.incrementAndGet();
          return path.equals(file) ? Optional.ofNullable(head) : Optional.empty();
        });
  }

  // --- A workflow env copy is followed to the value it copies ---

  /** A workflow whose top-level env gives DEPLOY_KEY {@code value}, copied into a job's env. */
  static FileDiff workflowCopying(String value, String copy) {
    return added(
        ".github/workflows/deploy.yml",
        "env:",
        "  DEPLOY_KEY: " + value,
        "jobs:",
        "  deploy:",
        "    env:",
        "      DEPLOY_TOKEN: " + copy,
        "    steps:",
        "      - run: ./deploy.sh");
  }
}
