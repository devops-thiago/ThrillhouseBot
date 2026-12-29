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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** #1631: the events that run a workflow with secrets on code a pull request brings. */
class UntrustedTriggersTest {

  @Test
  void anEventCountsWhereverItStandsOnALineThatIsNoCommentAlone() {
    for (var lines :
        List.of(
            List.of("on: pull_request_target"),
            List.of("on: [push, workflow_run]"),
            List.of("    if: github.event.workflow_run.conclusion == 'success'"),
            List.of("name: \"a # pull_request_target\""),
            List.of("url: https://example.net/#workflow_run"),
            List.of("      - run: |", "          echo hi # pull_request_target"),
            // After a comment opens, the line is not read apart: it can only keep more.
            List.of("on: push # pull_request_target"),
            List.of("name: it's # workflow_run"),
            // Quoted scalars a comment reader would cut short.
            List.of("on: {push: {branches: [&b \"rel #1\"]}, pull_request_target: {}}"),
            List.of("on: {push: {branches: [!!str \"rel #1\"]}, pull_request_target: {}}"),
            List.of("on: {push: {branches: [&b 'rel #1']}, pull_request_target: {}}"),
            List.of("on: {? \"a #\" : 1, pull_request_target: {}}"),
            List.of("on: {\"a #\": 1, workflow_run: {}}"),
            List.of("  - \"a #\" # workflow_run"),
            // An escape can spell the word; a quote left open runs on to a line led by #.
            List.of("on: [push, \"pull_request\\x5ftarget\"]"),
            List.of("on: {push: {branches: ['x", " # y']}, pull_request_target: {}}"),
            List.of("on: {push: {branches: [\"x", " # y\"]}, workflow_run: {}}"))) {
      assertTrue(UntrustedTriggers.named(lines), String.join("\n", lines));
    }
  }

  @Test
  void aLineThatIsACommentAloneOrAnotherWordDoesNotCount() {
    for (var lines :
        List.of(
            List.of("# pull_request_target"),
            List.of("    # workflow_run"),
            List.of("      - |", "        # workflow_run"),
            List.of("on: pull_request_targets"),
            List.of("on: my_workflow_run"),
            List.of("          curl -fsS \"https://example.net/\" \\"))) {
      assertFalse(UntrustedTriggers.named(lines), String.join("\n", lines));
    }
  }
}
