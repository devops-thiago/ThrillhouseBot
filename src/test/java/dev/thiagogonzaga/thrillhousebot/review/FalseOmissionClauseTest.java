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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * An omission bullet whose omission stands in a clause of its own, after the one naming the
 * description: "The description's scope covers X; it does not mention Y". On ThrillhouseBot-test
 * #303 such a bullet listed the Dockerfile as missing from a description that names it, and {@link
 * DescriptionGapScreen#falseOmission} read only the clause holding "description".
 */
class FalseOmissionClauseTest {

  /** ThrillhouseBot-test#303's PR text (zig), as the summary call reads it. */
  private static final String ZIG_303 =
      """
      Title: feat(zig): add beehive weight reading compactor
      Description:
      Adds a small Zig service that reads beehive scale samples ("hive_id,unix_ts,grams") from \
      stdin, folds them into hourly per-hive buckets (min, max, mean, count), archives each bucket \
      once, and stores them in SQLite. Malformed lines are skipped and counted. Readings that fail \
      validation are logged and excluded from the buckets. Configuration comes from environment \
      variables documented in docs/CONFIG-ZIG.md, and a Dockerfile and CI workflow are included.

      Closes #286
      """;

  /** The bullet of summary 6315210318. */
  private static final String BULLET_303 =
      "The description's scope covers the compactor pipeline; it does not mention the CI"
          + " workflow, build script, Dockerfile or configuration files that the change also"
          + " includes";

  @Test
  void theBulletOf303IsAFalseOmissionAndLeavesTheSection() {
    assertTrue(DescriptionGapScreen.falseOmission(BULLET_303, ZIG_303));
    assertEquals(List.of(), DescriptionGapScreen.screen(List.of(BULLET_303), ZIG_303, ""));
  }

  @Test
  void everyWayOfSayingTheDescriptionLeavesAFileOutIsRead() {
    for (var clause :
        List.of(
            "it does not mention the Dockerfile",
            "it doesn't name the Dockerfile",
            "it never lists the Dockerfile",
            "it fails to describe the Dockerfile",
            "it does not reference the Dockerfile",
            "it does not note the Dockerfile")) {
      var gap = "The PR body covers the compactor pipeline; " + clause + ".";
      assertTrue(DescriptionGapScreen.falseOmission(gap, ZIG_303), gap);
    }
  }

  @Test
  void theSameBulletStaysWhenTheDescriptionDoesLeaveTheFileOut() {
    var silent = ZIG_303.replace(", and a Dockerfile and CI workflow are included", "");

    assertFalse(DescriptionGapScreen.falseOmission(BULLET_303, silent));
    assertEquals(List.of(BULLET_303), DescriptionGapScreen.screen(List.of(BULLET_303), silent, ""));
  }

  @Test
  void aSecondClauseAboutWhatTheChangeDoesIsNotAnOmission() {
    // "it" is the change here, and the verb is not one that says what a text holds.
    for (var gap :
        List.of(
            "The description covers the compactor pipeline; it does not build the Dockerfile.",
            "The description covers the Dockerfile build; it does not pin the Dockerfile's base"
                + " image.",
            "The description covers the compactor pipeline; the Dockerfile does not mention a"
                + " base image.",
            "The description covers the compactor pipeline, and it does not mention the"
                + " Dockerfile's missing base image elsewhere.")) {
      assertFalse(DescriptionGapScreen.falseOmission(gap, ZIG_303), gap);
    }
  }

  @Test
  void aBulletReportingWhatTheDescriptionSaysIsStillAMisclaim() {
    var misclaim =
        "The description says the Dockerfile is included; it does not mention that the Dockerfile"
            + " copies a file the build never makes.";

    assertFalse(DescriptionGapScreen.falseOmission(misclaim, ZIG_303));
  }
}
