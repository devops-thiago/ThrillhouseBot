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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * #1631: the stand-in screen ({@link SecurityScan#withoutStandInSecrets}) on triggers: every
 * finding on a workflow that can run untrusted code with its secrets is kept.
 */
class StandInScreenTriggerTest {

  // --- L1-V9-06: a workflow that can run untrusted code with secrets keeps every finding ---

  /**
   * A workflow whose triggers are {@code on}, whose job's {@code env:} gives NPM_TOKEN a secret.
   */
  private static String[] testWorkflow(List<String> on) {
    var lines = new ArrayList<>(List.of("name: ci"));
    lines.addAll(on);
    lines.addAll(
        List.of(
            "jobs:",
            "  test:",
            "    runs-on: ubuntu-latest",
            "    env:",
            "      NPM_TOKEN: ${{ secrets.NPM_TOKEN }}",
            "    steps:",
            "      - uses: actions/checkout@v4",
            "      - run: npm ci && npm test"));
    return lines.toArray(String[]::new);
  }

  @Test
  void everyFindingOnAWorkflowThatCanRunUntrustedCodeWithSecretsIsKept() {
    var workflow = ".github/workflows/ci.yml";
    var title =
        "NPM_TOKEN secret is exposed to untrusted pull request code under pull_request_target";
    for (var on :
        List.of(
            List.of("on:", "  pull_request_target:"),
            List.of("on: [push, pull_request_target]"),
            List.of("on: workflow_run"),
            List.of("on:", "  workflow_run:", "    workflows: [build]", "    types: [completed]"),
            List.of("on:", "  - push", "  - pull_request_target"),
            List.of(
                "on: push",
                "# a note",
                "env:",
                "  EVENT: \"${{ github.event_name == 'pull_request_target' }}\""))) {
      var lines = testWorkflow(on);
      int env = on.size() + 5;
      // The env: line, and its entry, which the screen read on its own before.
      assertKept(finding(workflow, env, title, "d", null), added(workflow, lines));
      assertKept(finding(workflow, env + 1, title, "d", null), added(workflow, lines));
    }
    // Named in a comment only, or by no trigger, it is judged as any other workflow.
    for (var on :
        List.of(
            List.of("on: push", "# pull_request_target is not used here"),
            List.of("on: [push]", "  # workflow_run would expose the token"),
            List.of("on:", "  pull_request:"))) {
      var lines = testWorkflow(on);
      int env = on.size() + 5;
      assertDropped(finding(workflow, env, title, "d", null), added(workflow, lines));
    }
    // Two findings on the workflow read its events once.
    var untrusted = testWorkflow(List.of("on: pull_request_target"));
    var both =
        List.of(finding(workflow, 6, title, "d", null), finding(workflow, 7, title, "d", null));
    for (var scan : SCANS) {
      assertEquals(
          both,
          scan.withoutStandInSecrets(
                  ReviewResponse.builder().findings(both).build(),
                  resolver(added(workflow, untrusted)))
              .findings());
    }
    // A script's text counts, a comment in it too: it is no comment of the workflow's.
    var inScript = new ArrayList<>(List.of(testWorkflow(List.of("on: push"))));
    inScript.add("      - run: |");
    inScript.add("          echo \"rerun as # pull_request_target\"");
    assertKept(
        finding(workflow, 6, title, "d", null), added(workflow, inScript.toArray(String[]::new)));
  }

  @Test
  void aWorkflowTheDiffDoesNotShowWholeIsReadAtTheHeadForItsTriggers() {
    var workflow = ".github/workflows/ci.yml";
    var title =
        "NPM_TOKEN secret is exposed to untrusted pull request code under pull_request_target";
    var head = testWorkflow(List.of("on:", "  pull_request_target:"));
    var trusted = testWorkflow(List.of("on:", "  pull_request:"));
    // The diff shows the job alone, from its env: key down.
    var patch = new StringBuilder("@@ -5,6 +5,7 @@\n");
    for (int line = 5; line <= head.length; line++) {
      patch.append(line == 7 ? '+' : ' ').append(head[line - 1]).append('\n');
    }
    var finding = finding(workflow, 7, title, "d", null);
    var reads = new AtomicInteger();

    assertFalse(dropped(finding, () -> withHead(workflow, patch.toString(), List.of(head), reads)));
    assertTrue(
        dropped(finding, () -> withHead(workflow, patch.toString(), List.of(trusted), reads)));
    // The head cannot be read: whether the workflow runs on untrusted code is not known, even
    // when the diff shows every line the finding stands on, a step's own env: here.
    assertFalse(dropped(finding, () -> withHead(workflow, patch.toString(), null, reads)));
    var step =
        """
        @@ -9,2 +9,5 @@
               - uses: actions/checkout@v4
        +      - run: npm ci
        +        env:
        +          NPM_TOKEN: ${{ secrets.NPM_TOKEN }}
               - run: npm test
        """;
    var onTheStep = finding(workflow, 11, title, "d", null);
    assertFalse(dropped(onTheStep, () -> withHead(workflow, step, null, reads)));
    var trustedStep = new ArrayList<>(List.of(trusted));
    trustedStep.remove(trustedStep.size() - 1);
    trustedStep.addAll(
        List.of(
            "      - run: npm ci",
            "        env:",
            "          NPM_TOKEN: ${{ secrets.NPM_TOKEN }}",
            "      - run: npm test"));
    assertTrue(dropped(onTheStep, () -> withHead(workflow, step, trustedStep, reads)));
  }
}
