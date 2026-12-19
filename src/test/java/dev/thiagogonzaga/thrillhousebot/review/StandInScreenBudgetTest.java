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

import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.SCANS;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.added;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.assertDropped;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.assertKept;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.dropped;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.finding;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.resolver;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.withHead;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * #1631: the stand-in screen ({@link SecurityScan#withoutStandInSecrets}) on the budget: what the
 * screen judges of a file, and the files too large for its copy check.
 */
class StandInScreenBudgetTest {

  /** The characters of {@code lines}. */
  private static long characters(List<String> lines) {
    return lines.stream().mapToLong(String::length).sum();
  }

  /**
   * A Dockerfile whose build argument {@code API_TOKEN} each of the lines after it copies into a
   * credential-named key nothing uses, so read whole they stand in, with lines up to {@code
   * characters}.
   */
  private static List<String> copiedUntil(long characters) {
    var lines = new ArrayList<>(List.of("FROM alpine:3.20", "ARG API_TOKEN"));
    while (characters(lines) <= characters) {
      lines.add("ENV TOKEN_COPY=${API_TOKEN}");
    }
    return lines;
  }

  @Test
  void aFindingPastWhatTheScreenJudgesOfAFileIsKept() {
    var finding =
        finding("Dockerfile", 2, "API token build argument is baked into the image", "d", null);
    // Parsing the lines the stage walk takes in runs past the budget.
    var parsedPast = copiedUntil(StandInFile.JUDGED_CHARACTERS * 5L / 4);
    // Parsed within it, judging whether they stand in then runs past it.
    var judgedPast = copiedUntil(StandInFile.JUDGED_CHARACTERS * 3L / 4);

    assertKept(finding, added("Dockerfile", parsedPast.toArray(String[]::new)));
    assertKept(finding, added("Dockerfile", judgedPast.toArray(String[]::new)));
    assertDropped(finding, added("Dockerfile", copiedUntil(300).toArray(String[]::new)));
  }

  @Test
  void aLineTooLongToJudgeSpendsOnlyWhatTheScannerReadsOfIt() {
    // The stage walk takes in a line longer than the budget; it spends no more than the scanner
    // reads of it, so the finding read after it is still judged.
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ENV API_TOKEN=changeme",
            "ARG OTHER_TOKEN",
            "ENV X=${OTHER_TOKEN} PAD=" + "x".repeat(StandInFile.JUDGED_CHARACTERS));
    var onTheArgument =
        finding("Dockerfile", 3, "Other token build argument is baked into the image", "d", null);
    var onThePlaceholder =
        finding("Dockerfile", 2, "Hardcoded API token baked into the image", "d", null);

    for (var scan : SCANS) {
      var screened =
          scan.withoutStandInSecrets(
              ReviewResponse.builder().findings(List.of(onTheArgument, onThePlaceholder)).build(),
              resolver(dockerfile));
      assertEquals(List.of(onTheArgument), screened.findings());
    }
  }

  @Test
  void aReadingPastWhatTheScreenJudgesReadsNoHeadFile() {
    var head = new ArrayList<>(copiedUntil(StandInFile.JUDGED_CHARACTERS * 5L / 4));
    head.add("RUN echo done");
    // The diff shows every line but the last: the walk would read the head file for it.
    var patch =
        new StringBuilder("@@ -1," + (head.size() - 3) + " +1," + (head.size() - 1) + " @@\n");
    patch.append("+FROM alpine:3.20\n+ARG API_TOKEN\n");
    for (var line : head.subList(2, head.size() - 1)) {
      patch.append(' ').append(line).append('\n');
    }
    var finding =
        finding("Dockerfile", 2, "API token build argument is baked into the image", "d", null);
    var reads = new AtomicInteger();

    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch.toString(), head, reads)));
    assertEquals(0, reads.get());
  }

  @Test
  void aFindingWhoseCopyCheckWouldReadTooLargeAFileIsKept() {
    // The finding's line copies API_TOKEN, and no line assigns it: read whole, the file gives the
    // copy no written-out value; too large to read whole, the check cannot complete.
    var lines = new ArrayList<>(List.of("ENV API_TOKEN=${API_TOKEN}"));
    var step = "RUN echo " + "x".repeat(900);
    while (characters(lines) <= StandInFile.WHOLE_FILE_CHARACTERS) {
      lines.add(step);
    }
    var title = "Hardcoded API token baked into the image";

    assertKept(
        finding("Dockerfile", 1, title, "d", null),
        added("Dockerfile", lines.toArray(String[]::new)));
    assertDropped(
        finding("Dockerfile", 1, title, "d", null),
        added("Dockerfile", lines.subList(0, 3).toArray(String[]::new)));
    // A line that copies nothing needs no check, whatever the file's size.
    lines.set(0, "ENV API_TOKEN=changeme");
    assertDropped(
        finding("Dockerfile", 1, title, "d", null),
        added("Dockerfile", lines.toArray(String[]::new)));
  }
}
