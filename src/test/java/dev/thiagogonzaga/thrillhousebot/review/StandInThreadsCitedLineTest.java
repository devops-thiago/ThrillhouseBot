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

import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.ANGULAR;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.ANGULAR_LINES;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.DEPLOY_WORKFLOW;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.MODELS;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.VET_BOARD_TOKEN;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.added;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertClosed;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertOpen;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.on;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.raisedOn;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.withQuote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.StandInThreads.PullRequest;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1631, a finding carried open from an earlier round and the stand-in rule ({@link
 * StandInThreads}): a carried finding's line is read only where it was raised: not on removed
 * lines, and on a changed file only where its quote stands once, on its line.
 */
class StandInThreadsCitedLineTest {

  private final FakeCredentials fake = new FakeCredentials(1631);

  // --- R4: a carried finding's line is trusted only where it was raised ---

  /**
   * The line a carried finding cites is read when its file is unchanged since the round that raised
   * it, or when its quote is located on a run of lines holding that line; a quote located above or
   * below it, or none, leaves a changed file's line unread.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          UNCHANGED |                                       | true
          CHANGED   |                                       | false
          UNKNOWN   | ENV VET_BOARD_API_TOKEN=${API_TOKEN}  | true
          CHANGED   | ARG API_TOKEN                         | false
          CHANGED   | COPY --from=nginx:1.27-alpine /etc/nginx/mime.types /etc/nginx/mime.types | false
          CHANGED   | USER root                             | false
          CHANGED   | ARG API_TOKEN\\nENV VET_BOARD_API_TOKEN=${API_TOKEN} | true
          """)
  void aCarriedFindingsLineIsReadOnlyWhereItWasRaised(
      FileChange change, String quote, boolean read) {
    var resolver =
        new DiffLineResolver(
            Map.of(ANGULAR, added(ANGULAR_LINES)),
            List.of(ANGULAR),
            DiffLineResolver.HeadFiles.NONE,
            (round, path) -> change);

    var finding = withQuote(VET_BOARD_TOKEN, quote == null ? null : quote.replace("\\n", "\n"));

    assertEquals(read, StandInLines.of(finding, resolver).citedAsRaised(finding, 0, resolver));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnAFileThatChangedSinceItWasRaisedIsHeldWithoutAQuoteThatPlacesIt(
      boolean earlierRound) {
    for (var change : List.of(FileChange.CHANGED, FileChange.UNKNOWN)) {
      for (var model : MODELS) {
        var pullRequest =
            new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, earlierRound);
        pullRequest.changes = (round, path) -> change;

        assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnAFileThatChangedIsClosedWhenItsQuoteIsStillOnItsLine(boolean earlierRound) {
    var quoted = withQuote(VET_BOARD_TOKEN, "ENV VET_BOARD_API_TOKEN=${API_TOKEN}");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(quoted, earlierRound);
      pullRequest.changes = (round, path) -> FileChange.CHANGED;

      assertClosed(pullRequest, pullRequest.next(model), quoted, earlierRound);
    }
  }

  /**
   * The finding was raised on line 10 when it wrote the token out. Since then the line became the
   * stand-in and the written-out value moved to line 12, where the finding's quote is: line 10 is
   * not the line the finding was raised on, so it is not read for it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFindingOnAFileThatChangedIsHeldWhenItsQuoteMovedOffItsLine(boolean earlierRound) {
    var written = "ENV VET_BOARD_API_TOKEN=" + fake.genericSecret(32);
    var lines = new String[ANGULAR_LINES.length + 1];
    System.arraycopy(ANGULAR_LINES, 0, lines, 0, 11);
    lines[11] = written;
    System.arraycopy(ANGULAR_LINES, 11, lines, 12, ANGULAR_LINES.length - 11);
    var raised =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file(ANGULAR)
            .line(10)
            .title("Hardcoded API token is baked into the image")
            .description("The ENV line writes the credential out.")
            .suggestionOld(written)
            .build();
    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(ANGULAR, lines).carried(raised, earlierRound);
      pullRequest.changes = (round, path) -> FileChange.CHANGED;

      assertOpen(pullRequest.next(model), raised);
    }
  }

  /**
   * The finding was raised on the deploy job's {@code env:} key on line 6, quoting that key alone,
   * when the next line wrote the token out. A push has since added a lint job above it: line 6 is
   * now the lint job's {@code env:} key, whose entry reads a secret, and the deploy job's block
   * with the written-out token moved down. The quote stands on both keys, so which of them the
   * finding was raised on is not known, and on a changed or unknown file the carried finding is
   * held.
   */
  @ParameterizedTest
  @CsvSource({"CHANGED, true", "CHANGED, false", "UNKNOWN, true", "UNKNOWN, false"})
  void aCarriedFindingWhoseQuoteStandsTwiceInTheFileIsHeld(
      FileChange change, boolean earlierRound) {
    var lines =
        new String[] {
          "name: deploy",
          "on: push",
          "jobs:",
          "  lint:",
          "    runs-on: ubuntu-latest",
          "    env:",
          "      LINT_TOKEN: ${{ secrets.LINT_TOKEN }}",
          "    steps:",
          "      - run: npm run lint",
          "  deploy:",
          "    runs-on: ubuntu-latest",
          "    env:",
          "      API_TOKEN: " + fake.genericSecret(32),
          "    steps:",
          "      - run: ./deploy.sh"
        };
    var finding =
        withQuote(on(DEPLOY_WORKFLOW, 6, "Hardcoded API token in the workflow env"), "    env:");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(DEPLOY_WORKFLOW, lines).carried(finding, earlierRound);
      pullRequest.changes = (round, path) -> change;

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The same two keys the other way round: the deploy job's {@code env:} key on line 6 writes the
   * token out, and the lint job's on line 12 reads a secret. The finding, quoting {@code env:}
   * alone, cites line 12: the later of the two runs holds its line, but the quote stands on the
   * earlier one as well, so which key it was raised on is not known, and on a changed or unknown
   * file the carried finding is held.
   */
  @ParameterizedTest
  @CsvSource({"CHANGED, true", "CHANGED, false", "UNKNOWN, true", "UNKNOWN, false"})
  void aCarriedFindingOnTheLaterOfTwoRunsOfItsQuoteIsHeld(FileChange change, boolean earlierRound) {
    var lines =
        new String[] {
          "name: deploy",
          "on: push",
          "jobs:",
          "  deploy:",
          "    runs-on: ubuntu-latest",
          "    env:",
          "      API_TOKEN: " + fake.genericSecret(32),
          "    steps:",
          "      - run: ./deploy.sh",
          "  lint:",
          "    runs-on: ubuntu-latest",
          "    env:",
          "      LINT_TOKEN: ${{ secrets.LINT_TOKEN }}",
          "    steps:",
          "      - run: npm run lint"
        };
    var finding =
        withQuote(on(DEPLOY_WORKFLOW, 12, "Hardcoded API token in the workflow env"), "    env:");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(DEPLOY_WORKFLOW, lines).carried(finding, earlierRound);
      pullRequest.changes = (round, path) -> change;

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * On a changed file whose head file cannot be read, a patch that shows lines 1 to 13 does not
   * tell how often the quote stands in the file: the carried finding is held even though its quote
   * stands on its line there.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAChangedFileNotReadWholeIsHeld(boolean earlierRound) {
    var quoted = withQuote(VET_BOARD_TOKEN, "ENV VET_BOARD_API_TOKEN=${API_TOKEN}");
    var patch = new StringBuilder("@@ -1,13 +1,13 @@\n");
    for (int number = 1; number <= 13; number++) {
      if (number == 10) {
        patch.append("-ENV VET_BOARD_TOKEN=${API_TOKEN}\n+");
      } else {
        patch.append(' ');
      }
      patch.append(ANGULAR_LINES[number - 1]).append('\n');
    }
    for (var model : MODELS) {
      var unread =
          new PullRequest().patched(ANGULAR, patch.toString()).carried(quoted, earlierRound);
      unread.changes = (round, path) -> FileChange.CHANGED;
      assertOpen(unread.next(model), quoted);

      var read = new PullRequest().patched(ANGULAR, patch.toString()).carried(quoted, earlierRound);
      read.changes = (round, path) -> FileChange.CHANGED;
      read.headFiles = path -> Optional.of(List.of(ANGULAR_LINES));
      assertClosed(read, read.next(model), quoted, earlierRound);
    }
  }

  /**
   * The pull request replaces a written-out token with a build argument, and the carried finding,
   * on line 2, quotes the removed line: it was raised on the lines the pull request removes, so the
   * stand-ins now on its line are not what it reports, even on a file unchanged since. Held whether
   * that side is stored with the finding or only its quote, on removed lines alone, tells it.
   */
  @ParameterizedTest
  @CsvSource({"true, true", "true, false", "false, true", "false, false"})
  void aCarriedFindingRaisedOnRemovedLinesIsHeld(boolean stored, boolean earlierRound) {
    var written = "ENV API_TOKEN=" + fake.genericSecret(32);
    var patch =
        "@@ -1,4 +1,5 @@\n"
            + " FROM nginx:latest\n"
            + "+ARG API_TOKEN\n"
            + "-"
            + written
            + "\n"
            + "+ENV API_TOKEN=${API_TOKEN}\n"
            + " WORKDIR /srv\n"
            + " EXPOSE 80\n";
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("Dockerfile")
            .line(2)
            .title("Hardcoded API token was committed and is still exposed in the branch history")
            .description(
                "The token was written out in the Dockerfile; the secret stays readable in history.")
            .suggestionOld(written)
            .build();
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched("Dockerfile", patch).carried(finding, earlierRound);
      pullRequest.changes = raisedOn(stored ? DiffLineResolver.Side.LEFT : null);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The side stored with a carried finding says it was raised on removed lines, and it quotes
   * nothing: held on a file unchanged since, as the stored side is what tells.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingStoredAsRaisedOnRemovedLinesIsHeldWithoutAQuote(boolean earlierRound) {
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, earlierRound);
      pullRequest.changes = raisedOn(DiffLineResolver.Side.LEFT);
      assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);

      var right =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, earlierRound);
      right.changes = raisedOn(DiffLineResolver.Side.RIGHT);
      assertClosed(right, right.next(model), VET_BOARD_TOKEN, earlierRound);
    }
  }

  /**
   * The cited-line rail on its own, asked whatever runs before it: a finding the stored side says
   * was raised on removed lines is not read on its line, and one raised on the right side of a file
   * unchanged since is.
   */
  @Test
  void theCitedLineRailAloneDoesNotReadAFindingRaisedOnRemovedLines() {
    for (var side : List.of(DiffLineResolver.Side.LEFT, DiffLineResolver.Side.RIGHT)) {
      var resolver =
          new DiffLineResolver(
              Map.of(ANGULAR, added(ANGULAR_LINES)),
              List.of(ANGULAR),
              DiffLineResolver.HeadFiles.NONE,
              raisedOn(side));

      assertEquals(
          side == DiffLineResolver.Side.RIGHT,
          StandInLines.of(VET_BOARD_TOKEN, resolver).citedAsRaised(VET_BOARD_TOKEN, 0, resolver),
          side.toString());
    }
  }

  /**
   * A carried finding on line 2 quoting a line the pull request removes far below it, which no line
   * of the new file holds: the quote stands on removed lines alone, so the finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingQuotingALineRemovedFarFromItIsHeld(boolean earlierRound) {
    var written = "ENV API_TOKEN=" + fake.genericSecret(32);
    var patch = new StringBuilder("@@ -1,26 +1,26 @@\n");
    patch.append(" FROM nginx:latest\n").append(" ARG API_TOKEN\n");
    patch.append(" ENV APP_API_TOKEN=${API_TOKEN}\n");
    for (int i = 4; i <= 22; i++) {
      patch.append(" RUN echo step").append(i).append('\n');
    }
    patch.append('-').append(written).append('\n').append("+ENV LOG_LEVEL=debug\n");
    patch.append(" WORKDIR /srv\n").append(" USER app\n").append(" EXPOSE 80\n");
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("Dockerfile")
            .line(3)
            .title("Hardcoded API token is baked into the image")
            .description("The ENV line writes the credential out.")
            .suggestionOld(written)
            .build();
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched("Dockerfile", patch.toString()).carried(finding, earlierRound);
      pullRequest.changes = raisedOn(null);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The pull request removes one of two lines that copy {@code API_TOKEN}, and the carried finding,
   * on line 3, quotes the one the new file keeps: its quote stands on the new side as well as on
   * the removed line, so it was not raised on removed lines alone, and on a file unchanged since it
   * is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingWhoseQuotedLineIsRemovedOnlyElsewhereIsClosed(boolean earlierRound) {
    var patch =
        """
        @@ -1,6 +1,5 @@
         FROM nginx:latest
         ARG API_TOKEN
         ENV APP_API_TOKEN=${API_TOKEN}
         WORKDIR /srv
        -ENV APP_API_TOKEN=${API_TOKEN}
         EXPOSE 80
        """;
    var finding =
        withQuote(
            on("Dockerfile", 3, "API_TOKEN is baked into the image"),
            "ENV APP_API_TOKEN=${API_TOKEN}");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched("Dockerfile", patch).carried(finding, earlierRound);
      pullRequest.changes = raisedOn(null);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * A quote stands on removed lines only when a patch removes it and keeps it nowhere: on the lines
   * of a file the pull request deletes, and not for a file not named or a blank quote.
   */
  @Test
  void aQuoteOnTheLinesOfADeletedFileStandsOnRemovedLinesOnly() {
    var resolver =
        new DiffLineResolver(
            Map.of("Dockerfile", "@@ -1,2 +0,0 @@\n-FROM nginx:latest\n-ENV API_TOKEN=secret\n"));

    assertTrue(resolver.quotedOnRemovedLinesOnly("Dockerfile", "ENV API_TOKEN=secret"));
    assertFalse(resolver.quotedOnRemovedLinesOnly(null, "ENV API_TOKEN=secret"));
    assertFalse(resolver.quotedOnRemovedLinesOnly("Dockerfile", " "));
    assertFalse(resolver.quotedOnRemovedLinesOnly("Dockerfile", "ENV OTHER=value"));
  }
}
