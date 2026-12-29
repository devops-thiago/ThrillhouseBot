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

import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.DOCKERFILE_PATH;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.MODELS;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.OVER_BUDGET_FILLER;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.UNDER_BUDGET_FILLER;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertClosed;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertOpen;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.budgetDockerfile;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.ciWorkflow;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.on;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.withQuote;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.StandInThreads.PullRequest;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1631, a finding carried open from an earlier round and the stand-in rule ({@link
 * StandInThreads}): a carried finding is held on a value from a source the screen does not follow,
 * on a workflow an untrusted event starts, and on a file past what the screen judges of one.
 */
class StandInThreadsSourcesAndBudgetTest {

  /**
   * A line the carried finding reads, its own included, gives a credential-named key a value from a
   * source the screen does not follow ({@link SecretScanner.Assignment#unfollowed}): a workflow
   * input, whose default can write the credential out, or a command, there or in a variable the key
   * copies. The line does not show what the value is, so the finding is held, though a new finding
   * on its own line is dropped. With a secret or a placeholder in its place, the same finding is
   * closed.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        ".github/workflows/deploy.yml; 'name: deploy|on:|  workflow_dispatch:|    inputs:|"
            + "      api_token:|        default: changeme|jobs:|  deploy:|"
            + "    runs-on: ubuntu-latest|    env:|      API_TOKEN: {v}|    steps:|"
            + "      - run: ./deploy.sh'; 11; '${{ inputs.api_token }}'; '${{ secrets.API_TOKEN }}'",
        ".github/workflows/deploy.yml; 'name: deploy|on:|  workflow_dispatch:|    inputs:|"
            + "      api_token:|        default: changeme|jobs:|  deploy:|"
            + "    runs-on: ubuntu-latest|    env:|      API_TOKEN: {v}|    steps:|"
            + "      - run: ./deploy.sh'; 10; '${{ inputs.api_token }}'; '${{ secrets.API_TOKEN }}'",
        "scripts/deploy.sh; '#!/bin/sh|export API_TOKEN={v}|./deploy.sh'; 2;"
            + " '$(cat /run/secrets/api_token)'; changeme",
        "scripts/deploy.sh; '#!/bin/sh|export API_TOKEN={v}|./deploy.sh'; 2;"
            + " '`cat /run/secrets/api_token`'; changeme",
        "scripts/deploy.sh; '#!/bin/sh|SOURCE={v}|export API_TOKEN=${SOURCE}|./deploy.sh'; 3;"
            + " '$(cat /run/secrets/api_token)'; changeme"
      })
  void aCarriedFindingOnALineReadingAnUnfollowedSourceIsHeld(
      String path, String lines, int line, String unfollowed, String standIn) {
    var finding = on(path, line, "API_TOKEN secret is exposed in " + path);
    for (boolean earlierRound : new boolean[] {true, false}) {
      for (var model : MODELS) {
        var held =
            new PullRequest()
                .adds(path, lines.replace("{v}", unfollowed).split("\\|"))
                .carried(finding, earlierRound);
        assertOpen(held.next(model), finding);

        var closed =
            new PullRequest()
                .adds(path, lines.replace("{v}", standIn).split("\\|"))
                .carried(finding, earlierRound);
        assertClosed(closed, closed.next(model), finding, earlierRound);
      }
    }
  }

  /**
   * A key that is not credential-named takes its value from a source the screen does not follow,
   * beside or on the line that gives the credential a stand-in: a run number, or the date. It says
   * nothing about the credential's value, so the carried finding is closed.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        ".github/workflows/deploy.yml; 'name: deploy|on: push|jobs:|  deploy:|"
            + "    runs-on: ubuntu-latest|    env:|      RUN_ID: ${{ github.run_id }}|"
            + "      API_TOKEN: ${{ secrets.API_TOKEN }}|    steps:|      - run: ./deploy.sh'; 6",
        ".github/workflows/deploy.yml; 'name: deploy|on: push|jobs:|  deploy:|"
            + "    runs-on: ubuntu-latest|    env:|      RUN_ID: ${{ github.run_id }}|"
            + "      API_TOKEN: ${{ secrets.API_TOKEN }}|    steps:|      - run: ./deploy.sh'; 8",
        "scripts/deploy.sh; '#!/bin/sh|DEBUG=$(date) export API_TOKEN=changeme|./deploy.sh'; 2"
      })
  void aCarriedFindingBesideAnUnfollowedValueOfAnotherKeyIsClosed(
      String path, String lines, int line) {
    var finding = on(path, line, "API_TOKEN secret is exposed in " + path);
    for (boolean earlierRound : new boolean[] {true, false}) {
      for (var model : MODELS) {
        var pullRequest =
            new PullRequest().adds(path, lines.split("\\|")).carried(finding, earlierRound);
        assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
      }
    }
  }

  /**
   * A workflow that {@code pull_request_target} or {@code workflow_run} can start runs with the
   * repository's secrets on code a pull request brings: a carried finding on it is held, as a new
   * one is kept. The same workflow started on a push closes it.
   */
  @ParameterizedTest
  @CsvSource({"pull_request_target, true", "pull_request_target, false", "workflow_run, true"})
  void aCarriedFindingOnAWorkflowAnUntrustedEventStartsIsHeld(String event, boolean earlierRound) {
    var path = ".github/workflows/ci.yml";
    var finding = on(path, 8, "X_TOKEN secret is exposed to the test job");
    for (var model : MODELS) {
      var held = new PullRequest().adds(path, ciWorkflow(event)).carried(finding, earlierRound);
      assertOpen(held.next(model), finding);

      var closed = new PullRequest().adds(path, ciWorkflow("push")).carried(finding, earlierRound);
      assertClosed(closed, closed.next(model), finding, earlierRound);
    }
  }

  /**
   * A Dockerfile whose lines run past what the screen judges of one file ({@link
   * StandInFile#JUDGED_CHARACTERS}): the rail needs every line above the copy and does not read
   * them past the budget, so the carried finding is held, though a new one, which the copy check
   * reads whole up to {@link StandInFile#WHOLE_FILE_CHARACTERS}, is dropped. Within the budget, the
   * same file closes it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAFileOverTheJudgingBudgetIsHeld(boolean earlierRound) {
    var over = budgetDockerfile(OVER_BUDGET_FILLER, "ENV X_TOKEN=${API_TOKEN}");
    var under = budgetDockerfile(UNDER_BUDGET_FILLER, "ENV X_TOKEN=${API_TOKEN}");
    var overFinding = on(DOCKERFILE_PATH, over.length, "API_TOKEN secret is baked into the image");
    var underFinding =
        on(DOCKERFILE_PATH, under.length, "API_TOKEN secret is baked into the image");
    var scan = new SecurityScan(true, true, 3.5, List.of());
    assertTrue(
        scan.reportsStandInSecret(
            overFinding, StandInThreadsCostTest.resolver(DOCKERFILE_PATH, List.of(over))),
        "a new finding is dropped");
    for (var model : MODELS) {
      var held = new PullRequest().adds(DOCKERFILE_PATH, over).carried(overFinding, earlierRound);
      assertOpen(held.next(model), overFinding);

      var closed =
          new PullRequest().adds(DOCKERFILE_PATH, under).carried(underFinding, earlierRound);
      assertClosed(closed, closed.next(model), underFinding, earlierRound);
    }
  }

  /**
   * On a changed file, the quote is counted over the whole file only within the budget: past it,
   * whether it stands once is not read, and the carried finding is held. Within it, the quote
   * stands once on its line and the finding is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingsQuoteIsCountedOnlyWithinTheJudgingBudget(boolean earlierRound) {
    var quote = "ENV API_TOKEN=changeme";
    var over = budgetDockerfile(OVER_BUDGET_FILLER, quote);
    var under = budgetDockerfile(UNDER_BUDGET_FILLER, quote);
    var overFinding =
        withQuote(
            on(DOCKERFILE_PATH, over.length, "API_TOKEN secret is baked into the image"), quote);
    var underFinding =
        withQuote(
            on(DOCKERFILE_PATH, under.length, "API_TOKEN secret is baked into the image"), quote);
    for (var model : MODELS) {
      var held = new PullRequest().adds(DOCKERFILE_PATH, over).carried(overFinding, earlierRound);
      held.changes = (round, path) -> FileChange.CHANGED;
      assertOpen(held.next(model), overFinding);

      var closed =
          new PullRequest().adds(DOCKERFILE_PATH, under).carried(underFinding, earlierRound);
      closed.changes = (round, path) -> FileChange.CHANGED;
      assertClosed(closed, closed.next(model), underFinding, earlierRound);
    }
  }
}
