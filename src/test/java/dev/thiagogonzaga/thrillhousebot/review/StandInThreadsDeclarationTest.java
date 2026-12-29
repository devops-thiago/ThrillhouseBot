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
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.ANGULAR_GAP_PATCH;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.ANGULAR_LINES;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.DEPLOY_SCRIPT;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.DEPLOY_TITLE;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.DEPLOY_WORKFLOW;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.DOCKERFILE_PATH;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.EXPORTED_TITLE;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.MODELS;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.NPM_IMAGE;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.SPLIT_TITLE;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.SPLIT_WORKFLOW;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.VET_BOARD_TOKEN;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertClosed;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertOpen;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.deployWorkflow;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.on;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.orderFreeLines;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.orderFreePatch;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.splitWorkflowFile;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.splitWorkflowPatch;

import dev.thiagogonzaga.thrillhousebot.review.StandInThreads.PullRequest;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1631, a finding carried open from an earlier round and the stand-in rule ({@link
 * StandInThreads}): the declaration rail in any file: a copied variable is declared above the copy,
 * and outside a Dockerfile the file is read whole once the lines copy any variable.
 */
class StandInThreadsDeclarationTest {

  private final FakeCredentials fake = new FakeCredentials(1631);

  // --- The declaration rail in any file ---

  /**
   * A Dockerfile named with a qualifier is held to the rail as any file is: here lines 1 to 8 are
   * out of view.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnADockerfileProdIsHeldWhenTheLinesAboveTheCopyAreOutOfView(
      boolean earlierRound) {
    var path = "angular/Dockerfile-prod";
    var finding = on(path, 10, VET_BOARD_TOKEN.title());
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched(path, ANGULAR_GAP_PATCH).carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * A script that exports a copy of {@code API_TOKEN} on line 20, with lines 1 to 18 out of view: a
   * value written out for {@code API_TOKEN} could stand there, so the carried finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingInAScriptIsHeldWhenTheCopiedVariablesDeclarationIsOutOfView(
      boolean earlierRound) {
    var patch =
        """
        @@ -19,3 +19,3 @@
         set -eu
        -export DEPLOY_TOKEN=${API_TOKEN}
        +export DEPLOY_API_TOKEN=${API_TOKEN}
         ./deploy --target prod
        """;
    var finding = on(DEPLOY_SCRIPT, 20, EXPORTED_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched(DEPLOY_SCRIPT, patch).carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The whole script in view, with {@code API_TOKEN} declared from a stand-in above the copy:
   * closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingInAScriptWhoseCopiedVariableIsDeclaredAboveIsClosed(boolean earlierRound) {
    var finding = on(DEPLOY_SCRIPT, 4, EXPORTED_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  DEPLOY_SCRIPT,
                  "#!/bin/sh",
                  "set -eu",
                  "API_TOKEN=\"${VAULT_API_TOKEN}\"",
                  "export DEPLOY_API_TOKEN=${API_TOKEN}",
                  "./deploy --target prod")
              .carried(finding, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * A workflow entry copying a plain {@code ${API_TOKEN}} no line of the file declares is held; a
   * {@code ${{ secrets.X }}} entry, which no file declares, is not (the job- and step-level tests
   * above).
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAWorkflowEntryCopyingAPlainVariableNothingDeclaresIsHeld(
      boolean earlierRound) {
    var finding = on(DEPLOY_WORKFLOW, 6, DEPLOY_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(DEPLOY_WORKFLOW, deployWorkflow("${API_TOKEN}"))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * A {@code ${{ secrets.X }}} or {@code ${{ vars.X }}} reference exempts only the entry that reads
   * it: one in a comment beside a plain {@code ${API_TOKEN}} copy no line declares leaves that copy
   * to be declared, so the carried finding is held.
   */
  @ParameterizedTest
  @CsvSource({"secrets, true", "secrets, false", "vars, true", "vars, false"})
  void aReferenceTheEntryDoesNotReadExemptsNoCopy(String context, boolean earlierRound) {
    var finding = on(DEPLOY_WORKFLOW, 6, DEPLOY_TITLE);
    var value = "${API_TOKEN} # set from ${{ " + context + ".API_TOKEN }}";
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(DEPLOY_WORKFLOW, deployWorkflow(value))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * A {@code ${{ env.API_TOKEN }}} entry copies {@code API_TOKEN} as a shell reference does, and no
   * line above declares it: the carried finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAnEnvReferenceNothingDeclaresIsHeld(boolean earlierRound) {
    var finding = on(DEPLOY_WORKFLOW, 6, DEPLOY_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(DEPLOY_WORKFLOW, deployWorkflow("${{ env.API_TOKEN }}"))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The same entry under a workflow {@code env:} that declares {@code API_TOKEN} from a secret:
   * closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAnEnvReferenceTheWorkflowDeclaresIsClosed(boolean earlierRound) {
    var finding = on(DEPLOY_WORKFLOW, 8, DEPLOY_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  DEPLOY_WORKFLOW,
                  "name: deploy",
                  "on: push",
                  "env:",
                  "  API_TOKEN: ${{ secrets.API_TOKEN }}",
                  "jobs:",
                  "  deploy:",
                  "    runs-on: ubuntu-latest",
                  "    env:",
                  "      DEPLOY_API_TOKEN: ${{ env.API_TOKEN }}",
                  "    steps:",
                  "      - run: ./deploy.sh")
              .carried(finding, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * A workflow whose deploy job copies {@code X} into {@code X_TOKEN} on line 13, below a step of
   * another job that sets {@code X} from a secret, changed by a patch that shows lines 1 to 19 of a
   * longer file, with the file at the head commit unreadable. YAML keys come in any order, so the
   * workflow's {@code env:} can follow its {@code jobs:} and write {@code X} out below the copy,
   * past the lines read, and the copy check follows a {@code ${{ secrets.X }}} entry to such a
   * value as it follows {@code ${X}}: the carried finding is held.
   */
  @ParameterizedTest
  @CsvSource({
    "'${{ env.X }}', true",
    "'${{ env.X }}', false",
    "'${X}', true",
    "'${X}', false",
    "'${{ secrets.X }}', true",
    "'${{ secrets.X }}', false"
  })
  void aCarriedFindingInAWorkflowIsHeldWhenTheFileIsNotReadWhole(
      String copy, boolean earlierRound) {
    var finding = on(SPLIT_WORKFLOW, 12, SPLIT_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(SPLIT_WORKFLOW, splitWorkflowPatch(copy))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /** The same patch, with the head file readable and writing {@code X} out below the copy: held. */
  @ParameterizedTest
  @CsvSource({
    "'${{ env.X }}', true",
    "'${{ env.X }}', false",
    "'${X}', true",
    "'${X}', false",
    "'${{ secrets.X }}', true",
    "'${{ secrets.X }}', false"
  })
  void aCarriedFindingInAWorkflowIsHeldWhenTheHeadFileWritesTheValueOutBelowTheCopy(
      String copy, boolean earlierRound) {
    var finding = on(SPLIT_WORKFLOW, 12, SPLIT_TITLE);
    var head = splitWorkflowFile(copy, "env:", "  X: " + fake.genericSecret(32));
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(SPLIT_WORKFLOW, splitWorkflowPatch(copy))
              .carried(finding, earlierRound);
      pullRequest.headFiles = path -> Optional.of(head);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The same patch, with the head file readable and writing no value out: the file is read whole,
   * {@code X} is declared above the copy where it must be, and the carried finding is closed.
   */
  @ParameterizedTest
  @CsvSource({
    "'${{ env.X }}', true",
    "'${{ env.X }}', false",
    "'${X}', true",
    "'${X}', false",
    "'${{ secrets.X }}', true",
    "'${{ secrets.X }}', false"
  })
  void aCarriedFindingInAWorkflowReadWholeAtTheHeadCommitIsClosed(
      String copy, boolean earlierRound) {
    var finding = on(SPLIT_WORKFLOW, 12, SPLIT_TITLE);
    var head = splitWorkflowFile(copy, "env:", "  LOG_LEVEL: debug");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(SPLIT_WORKFLOW, splitWorkflowPatch(copy))
              .carried(finding, earlierRound);
      pullRequest.headFiles = path -> Optional.of(head);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * The same patch with the head file unreadable, where the deploy job's entry copies no variable:
   * a configuration variable, whose value no file holds, or a placeholder. The copy check follows
   * nothing past the lines read, but a workflow neither the diff nor the head commit shows whole
   * may be one that {@code pull_request_target} or {@code workflow_run} starts ({@link
   * UntrustedTriggers}), so the screen keeps a finding on it, and the carried finding is held.
   */
  @ParameterizedTest
  @CsvSource({
    "'${{ vars.X }}', true",
    "'${{ vars.X }}', false",
    "changeme, true",
    "changeme, false"
  })
  void aCarriedFindingInAWorkflowNotReadWholeIsHeldThoughItsEntryCopiesNothing(
      String entry, boolean earlierRound) {
    var finding = on(SPLIT_WORKFLOW, 12, SPLIT_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(SPLIT_WORKFLOW, splitWorkflowPatch(entry))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * Outside a workflow and a Dockerfile, a patch that shows only the top of a script, with the head
   * file unreadable: an entry that copies no variable, a placeholder, leaves nothing the copy check
   * follows past the lines read, so the file need not be read whole and the carried finding is
   * closed; one that copies a variable needs the whole file, and the finding is held.
   */
  @ParameterizedTest
  @CsvSource({"changeme, true, true", "changeme, false, true", "'${SOURCE}', true, false"})
  void aCarriedFindingInAScriptShownInPartNeedsTheWholeFileOnlyForACopy(
      String value, boolean earlierRound, boolean closes) {
    // Three lines of context after the change: the file may run on past them.
    var patch =
        "@@ -1,5 +1,5 @@\n"
            + " #!/bin/sh\n"
            + "-export API_TOKEN=\n"
            + "+export API_TOKEN="
            + value
            + "\n"
            + " ./build.sh\n"
            + " ./test.sh\n"
            + " ./deploy.sh\n";
    var finding = on(DEPLOY_SCRIPT, 2, "API_TOKEN secret is exposed in the deploy script");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched(DEPLOY_SCRIPT, patch).carried(finding, earlierRound);
      var replayed = pullRequest.next(model);
      if (closes) {
        assertClosed(pullRequest, replayed, finding, earlierRound);
      } else {
        assertOpen(replayed, finding);
      }
    }
  }

  /**
   * A Dockerfile keeps the reading down to the copy, since an {@code ARG} or {@code ENV} that
   * writes {@code API_TOKEN} out comes before the line that uses it: a patch that shows lines 1 to
   * 13 of ThrillhouseBot-test#301's file, with the head file unreadable, holds every such line, and
   * the carried finding is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnADockerfileIsJudgedOnTheLinesDownToTheCopy(boolean earlierRound) {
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
      var pullRequest =
          new PullRequest()
              .patched(ANGULAR, patch.toString())
              .carried(VET_BOARD_TOKEN, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, earlierRound);
    }
  }

  /**
   * A properties file, where a later definition wins, and a shell script whose copy sits in a
   * function, whose body runs after the lines below it: in either a value written out below the
   * copy, past the lines a patch shows, is the one used. With the file at the head commit
   * unreadable, the carried finding is held.
   */
  @ParameterizedTest
  @CsvSource({
    "config/application.properties, 3, true",
    "config/application.properties, 3, false",
    "scripts/deploy.sh, 4, true",
    "scripts/deploy.sh, 4, false"
  })
  void aCarriedFindingOutsideADockerfileIsHeldWhenTheFileIsNotReadWhole(
      String path, int copyLine, boolean earlierRound) {
    var finding = on(path, copyLine, EXPORTED_TITLE);
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(path, orderFreePatch(path, copyLine))
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The same patches, with the head file readable and writing no value out: the file is read whole,
   * {@code API_TOKEN} is declared above the copy, and the carried finding is closed.
   */
  @ParameterizedTest
  @CsvSource({
    "config/application.properties, 3, true",
    "config/application.properties, 3, false",
    "scripts/deploy.sh, 4, true",
    "scripts/deploy.sh, 4, false"
  })
  void aCarriedFindingOutsideADockerfileReadWholeAtTheHeadCommitIsClosed(
      String path, int copyLine, boolean earlierRound) {
    var finding = on(path, copyLine, EXPORTED_TITLE);
    var head = new ArrayList<>(orderFreeLines(path));
    head.add(path.endsWith(".sh") ? "deploy" : "deploy.owner=platform");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(path, orderFreePatch(path, copyLine))
              .carried(finding, earlierRound);
      pullRequest.headFiles = file -> Optional.of(head);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * A carried finding on a bare {@code ARG NPM_TOKEN} whose stage copies it into {@code NPM_TOKEN}
   * and builds a header on it ({@code ENV AUTH="Bearer $NPM_TOKEN"}) rather than copying it: the
   * key built on the argument keeps the finding, as it keeps a new one, so the carried finding is
   * held. Without the header line it is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingWhoseArgumentAKeyIsBuiltOnIsHeld(boolean earlierRound) {
    var finding = on(NPM_IMAGE, 2, "NPM token build argument is baked into the image");
    for (var model : MODELS) {
      var built =
          new PullRequest()
              .adds(
                  NPM_IMAGE,
                  "FROM node:22-alpine",
                  "ARG NPM_TOKEN",
                  "ENV NPM_TOKEN=${NPM_TOKEN}",
                  "ENV AUTH=\"Bearer $NPM_TOKEN\"")
              .carried(finding, earlierRound);
      assertOpen(built.next(model), finding);

      var copied =
          new PullRequest()
              .adds(NPM_IMAGE, "FROM node:22-alpine", "ARG NPM_TOKEN", "ENV NPM_TOKEN=${NPM_TOKEN}")
              .carried(finding, earlierRound);
      assertClosed(copied, copied.next(model), finding, earlierRound);
    }
  }

  /**
   * A key that copies a variable of its own name declares nothing for that copy: with no {@code ARG
   * RAIL_API_TOKEN} anywhere, the value comes from where the file does not show, and the carried
   * finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCopyOfAVariableOfItsOwnNameDeclaresNothing(boolean earlierRound) {
    var finding = on(DOCKERFILE_PATH, 2, "RAIL_API_TOKEN is baked into the image");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(DOCKERFILE_PATH, "FROM alpine:3.20", "ENV RAIL_API_TOKEN=${RAIL_API_TOKEN}")
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * One line copying two variables, of which an {@code ARG} declares only the first: every variable
   * a line copies must be declared, so the carried finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void everyVariableALineCopiesMustBeDeclared(boolean earlierRound) {
    var finding = on(DOCKERFILE_PATH, 3, "A_API_TOKEN is baked into the image");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  DOCKERFILE_PATH,
                  "FROM alpine:3.20",
                  "ARG API_TOKEN",
                  "ENV A_API_TOKEN=${API_TOKEN} B_API_TOKEN=${OTHER_TOKEN}")
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * A variable declared above the copy and again below it is declared: the first declaration is the
   * one above, and the carried finding is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aVariableDeclaredAboveAndAgainBelowIsDeclared(boolean earlierRound) {
    var finding = on(DOCKERFILE_PATH, 3, "API_TOKEN is baked into the image");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  DOCKERFILE_PATH,
                  "FROM alpine:3.20",
                  "ARG API_TOKEN",
                  "ENV APP_API_TOKEN=${API_TOKEN}",
                  "FROM alpine:3.20 AS second",
                  "ARG API_TOKEN")
              .carried(finding, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * A patch that shows lines 1 to 6 of a longer Dockerfile, the copy on line 6, the last line in
   * view, with the head file unreadable: every line down to the copy is read, so the carried
   * finding is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCopyOnTheLastLineInViewIsReadDownTo(boolean earlierRound) {
    var patch =
        """
        @@ -1,6 +1,6 @@
         FROM alpine:3.20
         ARG API_TOKEN
        -RUN echo one
        +RUN echo first
         RUN echo two
         RUN echo three
         ENV APP_API_TOKEN=${API_TOKEN}
        """;
    var finding = on(DOCKERFILE_PATH, 6, "API_TOKEN is baked into the image");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().patched(DOCKERFILE_PATH, patch).carried(finding, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), finding, earlierRound);
    }
  }

  /**
   * A carried finding is read on its own file only, as a new one is: one raised on {@code
   * svc/Dockerfile}, which the pull request now removes beside {@code x/svc/Dockerfile}, resolves
   * to that file, whose lines are not the finding's, so they do not close it.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingIsReadOnItsOwnFileOnly(boolean earlierRound) {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file("svc/Dockerfile")
            .line(2)
            .title("API token passed as build ARG is persisted in image metadata")
            .description("d")
            .build();
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched("svc/Dockerfile", "@@ -1,2 +0,0 @@\n-FROM alpine:3.20\n-ARG API_TOKEN\n")
              .adds(
                  "x/svc/Dockerfile",
                  "FROM alpine:3.20",
                  "ARG API_TOKEN",
                  "ENV API_TOKEN=${API_TOKEN}")
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * A script line copies a variable into a credential-named key in a quoted value with a blank in
   * it, {@code AUTH_TOKEN="${OTHER} x"}, beside a key the stand-in rule weighs. The variable is
   * written out only below the line: read whole, the file shows the copy undeclared above it, so
   * the carried finding is held, as it is for the same copy without the blank.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingWhoseLineCopiesAVariableInAQuotedValueWithABlankIsHeld(boolean earlierRound) {
    var finding = on(DEPLOY_SCRIPT, 3, "API_TOKEN secret is exposed in the deploy script");
    for (var quoted : new String[] {"\"${OTHER} x\"", "\"${OTHER}\""}) {
      for (var model : MODELS) {
        var pullRequest =
            new PullRequest()
                .adds(
                    DEPLOY_SCRIPT,
                    "#!/bin/sh",
                    "SOURCE=changeme",
                    "export API_TOKEN=${SOURCE} AUTH_TOKEN=" + quoted,
                    "OTHER=" + fake.genericSecret(32),
                    "./deploy.sh")
                .carried(finding, earlierRound);

        assertOpen(pullRequest.next(model), finding);
      }
    }
  }

  /**
   * The same line with the copied variable declared above it, in a patch that shows only the top of
   * the script: a definition below can still be the one used, so the file must be read whole, and
   * the carried finding is held. Read whole, it is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingWhoseQuotedCopyWithABlankIsReadOnlyWhole(boolean earlierRound) {
    var finding = on(DEPLOY_SCRIPT, 4, "API_TOKEN secret is exposed in the deploy script");
    var lines =
        new String[] {
          "#!/bin/sh",
          "set -eu",
          "OTHER=changeme",
          "export API_TOKEN=changeme AUTH_TOKEN=\"${OTHER} x\"",
          "./build.sh",
          "./test.sh",
          "./deploy.sh"
        };
    // Three lines of context after the change: the file may run on past them.
    var partial = new StringBuilder("@@ -1,7 +1,7 @@\n");
    for (int number = 1; number <= lines.length; number++) {
      partial.append(number == 4 ? "-export API_TOKEN=\n+" : " ").append(lines[number - 1]);
      partial.append('\n');
    }
    for (var model : MODELS) {
      var shown =
          new PullRequest()
              .patched(DEPLOY_SCRIPT, partial.toString())
              .carried(finding, earlierRound);
      assertOpen(shown.next(model), finding);

      var whole = new PullRequest().adds(DEPLOY_SCRIPT, lines).carried(finding, earlierRound);
      assertClosed(whole, whole.next(model), finding, earlierRound);
    }
  }

  /**
   * A value with a blank in it that copies nothing into a credential-named key, a copy under a key
   * naming no credential or a placeholder under one, leaves nothing below the line to follow: the
   * patch that shows only the top of the script is enough, and the carried finding is closed.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        "'MESSAGE=\"${GREETING} world\"'; true",
        "'MESSAGE=\"${GREETING} world\"'; false",
        "'AUTH_TOKEN=\"changeme please\"'; true",
        "'AUTH_TOKEN=\"changeme please\"'; false"
      })
  void aCarriedFindingWhoseSpacedValueCopiesNothingIntoACredentialIsClosedInPart(
      String spaced, boolean earlierRound) {
    var finding = on(DEPLOY_SCRIPT, 4, "API_TOKEN secret is exposed in the deploy script");
    var lines =
        new String[] {
          "#!/bin/sh",
          "set -eu",
          "OTHER=changeme",
          "export API_TOKEN=changeme " + spaced,
          "./build.sh",
          "./test.sh",
          "./deploy.sh"
        };
    // Three lines of context after the change: the file may run on past them.
    var partial = new StringBuilder("@@ -1,7 +1,7 @@\n");
    for (int number = 1; number <= lines.length; number++) {
      partial.append(number == 4 ? "-export API_TOKEN=\n+" : " ").append(lines[number - 1]);
      partial.append('\n');
    }
    for (var model : MODELS) {
      var shown =
          new PullRequest()
              .patched(DEPLOY_SCRIPT, partial.toString())
              .carried(finding, earlierRound);
      assertClosed(shown, shown.next(model), finding, earlierRound);
    }
  }
}
