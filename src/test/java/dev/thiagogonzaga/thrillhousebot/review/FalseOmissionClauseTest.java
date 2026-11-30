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
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A bullet whose omission stands in a clause of its own, after the one naming the description, is
 * kept: "it" there is as often the change as the description, and {@link
 * DescriptionGapScreen#falseOmission} cannot tell which. The false bullet of ThrillhouseBot-test
 * #303 has that shape and stays listed for that reason; the three after it are real gaps.
 */
class FalseOmissionClauseTest {

  /** ThrillhouseBot-test#303's PR text (zig), with the files the bullets name. */
  private static final String PR_TEXT =
      """
      Title: feat(zig): add beehive weight reading compactor
      Description:
      Adds a small Zig service that reads beehive scale samples from stdin. Configuration comes \
      from environment variables documented in docs/CONFIG-ZIG.md and the README, and a Dockerfile \
      and CI workflow are included.

      Closes #286
      """;

  @ParameterizedTest
  @ValueSource(
      strings = {
        "The description's scope covers the compactor pipeline; it does not mention the CI"
            + " workflow, build script, Dockerfile or configuration files that the change also"
            + " includes",
        "The description lists the CI workflow as building the image; it does not name the"
            + " Dockerfile in its build step.",
        "The description covers the CI workflow; it does not reference the Dockerfile, so the"
            + " image is never built in CI.",
        "Per the description the README documents setup; it does not mention the Dockerfile"
            + " build arguments.",
        "The description covers the build; it does not note-worthy Dockerfile changes."
      })
  void anOmissionInASecondClauseIsNotJudged(String gap) {
    assertFalse(DescriptionGapScreen.falseOmission(gap, PR_TEXT), gap);
    assertEquals(List.of(gap), DescriptionGapScreen.screen(List.of(gap), PR_TEXT, ""));
  }
}
