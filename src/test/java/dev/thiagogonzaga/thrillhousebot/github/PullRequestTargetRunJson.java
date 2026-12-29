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
package dev.thiagogonzaga.thrillhousebot.github;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A workflow run as GitHub lists one that {@code pull_request_target} started: every field of a run
 * of this repository's {@code released-history.yml}, with the names and ids changed. It is run 42
 * of workflow 7 for branch {@code feat/x} of {@code o/r}, in check suite 10.
 */
public final class PullRequestTargetRunJson {

  private static final Path FIXTURE =
      Path.of("src/test/resources/github/pull-request-target-run.json");

  private PullRequestTargetRunJson() {}

  /** The run as GitHub gave it. */
  public static String asListed() {
    try {
      return Files.readString(FIXTURE);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The run with the line of its own field {@code name} saying {@code value}, given as JSON. */
  public static String with(String run, String name, String value) {
    var field = Pattern.compile("(?m)^  \"" + name + "\": .*?(,?)$").matcher(run);
    if (!field.find()) {
      throw new IllegalArgumentException("no field " + name);
    }
    return field.replaceFirst("  \"" + name + "\": " + value + "$1");
  }

  /** The run for the same branch name of the repository {@code fullName}, as a fork's is listed. */
  public static String fromFork(String run, String fullName) {
    var head = run.indexOf("\"head_repository\"");
    return run.substring(0, head) + run.substring(head).replace("\"o/r\"", "\"" + fullName + "\"");
  }

  /** The listing GitHub answers with, holding {@code runs}. */
  public static String listing(List<String> runs) {
    return "{\"total_count\":"
        + runs.size()
        + ",\"workflow_runs\":["
        + String.join(",", runs)
        + "]}";
  }
}
