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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.github.GitHubCheckRunClient.CheckRunsResponse.CheckRun;
import org.junit.jupiter.api.Test;

/** The builder of GitHub's check run, not of the webhook's ({@code WebhookPayload.CheckRun}). */
class CheckRunBuilderTest {

  private static final String GITHUB_ANSWER =
      """
      {"id":12,"name":"build","status":"completed","conclusion":"failure",\
      "app":{"id":15368,"slug":"github-actions","name":"GitHub Actions"},\
      "output":{"title":"1 error","summary":"Compilation failed","annotations_count":1},\
      "check_suite":{"id":7},"started_at":"2026-11-28T20:08:12Z",\
      "details_url":"https://github.com/o/r/actions/runs/9/job/12"}""";

  /** A check run with every component away from the value the builder starts it at. */
  private static CheckRun full() {
    return new CheckRun(
        12L,
        "build",
        "completed",
        "failure",
        new CheckRun.App(15368L, "github-actions", "GitHub Actions"),
        new CheckRun.CheckRunOutput("1 error", "Compilation failed", 1),
        new CheckRun.CheckSuite(7L),
        "2026-11-28T20:08:12Z",
        "https://github.com/o/r/actions/runs/9/job/12");
  }

  @Test
  void aBuiltCheckRunStartsWithNothingKnownButItsId() {
    var built = CheckRun.builder(12L).build();

    assertEquals(new CheckRun(12L, null, null, null, null, null, null, null, null), built);
  }

  @Test
  void eachComponentIsSetByItsOwnName() {
    var built =
        CheckRun.builder(12L)
            .name("build")
            .status("completed")
            .conclusion("failure")
            .app(new CheckRun.App(15368L, "github-actions", "GitHub Actions"))
            .output(new CheckRun.CheckRunOutput("1 error", "Compilation failed", 1))
            .checkSuite(new CheckRun.CheckSuite(7L))
            .startedAt("2026-11-28T20:08:12Z")
            .detailsUrl("https://github.com/o/r/actions/runs/9/job/12")
            .build();

    assertEquals(full(), built);
  }

  @Test
  void aCopyThroughTheBuilderKeepsEveryComponent() throws ReflectiveOperationException {
    var original = full();

    assertEquals(original, original.toBuilder().build());
    // The equality above proves a component is copied only when it differs from the builder's
    // default here. A component added to the record must be given such a value in full().
    var defaults = CheckRun.builder(1L).build();
    for (var component : CheckRun.class.getRecordComponents()) {
      assertNotEquals(
          component.getAccessor().invoke(defaults),
          component.getAccessor().invoke(original),
          component.getName() + " is at its default, so the copy is not checked for it");
    }
  }

  @Test
  void aCopyChangesOnlyTheComponentItSets() {
    var original = full();

    var copy = original.toBuilder().conclusion(null).build();

    assertNull(copy.conclusion());
    assertEquals(original, copy.toBuilder().conclusion("failure").build());
  }

  @Test
  void gitHubsAnswerIsReadAndWrittenBackUnchanged() throws Exception {
    var mapper = TestMappers.strict();

    var read = mapper.readValue(GITHUB_ANSWER, CheckRun.class);
    var written = mapper.writeValueAsString(full());

    assertEquals(full(), read);
    assertEquals(mapper.readTree(GITHUB_ANSWER), mapper.readTree(written));
  }
}
