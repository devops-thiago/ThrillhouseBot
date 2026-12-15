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

import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.added;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.assertDropped;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.assertKept;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.finding;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1806: the stand-in screen ({@link SecurityScan#withoutStandInSecrets}) reads the adjective and
 * noun forms of an exposure word ("persistent", "exposure", "leakage") as saying a value is
 * exposed, as it reads the verb forms, and still keeps a finding whose lines write out a value, use
 * the key in a command or copy it from a source the screen does not read.
 */
class StandInScreenExposureFormTest {

  private final FakeCredentials fake = new FakeCredentials(1806);

  /** ThrillhouseBot-test#306's {@code rust/Dockerfile}, lines 7 to 9. */
  private static final FileDiff RUST =
      added(
          "rust/Dockerfile",
          "FROM debian:bookworm-slim",
          "ARG RAIL_API_TOKEN",
          "ENV RAIL_API_TOKEN=${RAIL_API_TOKEN}");

  @Test
  void aFindingOnABareBuildArgumentSayingTheValueIsPersistentIsDropped() {
    // ThrillhouseBot-test#306, rust/Dockerfile:8, posted as a MEDIUM thread.
    assertDropped(
        finding(
            "rust/Dockerfile",
            2,
            "Build-arg token is promoted to a persistent ENV in the runtime image",
            "d",
            null),
        RUST);
    // The verb form was dropped before: the word is the only difference.
    assertDropped(
        finding(
            "rust/Dockerfile",
            2,
            "Build-arg token is promoted to a persisted ENV in the runtime image",
            "d",
            null),
        RUST);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Build-arg token is promoted to a persistent ENV in the runtime image",
        "Build-arg token is stored persistently in the runtime image",
        "Build-arg token persistence in the runtime image",
        "Build-arg token exposure through the runtime image ENV",
        "Build-arg token exposures through the runtime image ENV",
        "Build-arg token leakage into the runtime image"
      })
  void anAdjectiveOrNounFormOfAnExposureWordSaysTheValueIsExposed(String title) {
    assertTrue(SecurityScan.saysExposed(title), title);
    assertDropped(finding("rust/Dockerfile", 2, title, "d", null), RUST);
  }

  @Test
  void aTitleAboutInjectionStillReportsNoSecretOnABareBuildArgument() {
    var title = "Build-arg token allows command injection into the runtime image";

    assertFalse(SecurityScan.saysExposed(title));
    assertKept(finding("rust/Dockerfile", 2, title, "d", null), RUST);
  }

  @Test
  void aPersistentConnectionPoolOnALineWritingOutAValueKeepsTheFinding() {
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ENV DB_PASSWORD=" + fake.genericSecret(28),
            "CMD [\"./server\"]");

    assertKept(
        finding(
            "Dockerfile",
            2,
            "Database password is shared by a persistent connection pool",
            "d",
            null),
        dockerfile);
  }

  // --- A new form does not drop a finding the screen keeps on what its lines hold ---

  @Test
  void aFindingOnLinesWritingOutAValueStaysWithANewForm() {
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN=" + fake.genericSecret(32),
            "ENV API_TOKEN=${API_TOKEN}");

    assertKept(
        finding("Dockerfile", 2, "API token is persistent in the image", "d", null), dockerfile);
    assertKept(finding("Dockerfile", 3, "API token exposure in the image", "d", null), dockerfile);
  }

  @Test
  void aFindingOnABareBuildArgumentWhoseStageWritesOutTheValueStaysWithANewForm() {
    // The finding's own line assigns nothing, so only the new word makes the title a claim, and
    // the value the next line writes out keeps it.
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=" + fake.genericSecret(32));

    for (var title :
        List.of(
            "API token is persistent in the image",
            "API token exposure in the image",
            "API token leakage into the image")) {
      assertKept(finding("Dockerfile", 2, title, "d", null), dockerfile);
    }
  }

  @Test
  void aFindingOnLinesWhoseCommandUsesTheKeyStaysWithANewForm() {
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "RUN ./publish.sh --token \"$API_TOKEN\"");

    assertKept(
        finding("Dockerfile", 2, "API token leakage through the publish step", "d", null),
        dockerfile);
  }

  @Test
  void aFindingOnLinesCopyingFromAnUnreadSourceStaysWithANewForm() {
    var workflow = ".github/workflows/deploy.yml";
    var title = "API token exposure in the deploy job";

    assertKept(
        finding(workflow, 3, title, "d", null),
        added(
            workflow,
            "jobs:",
            "  deploy:",
            "    env:",
            "      API_TOKEN: ${{ inputs.api_token }}",
            "    steps:",
            "      - run: ./deploy.sh"));
    // A secret's reference, which the screen follows, still stands in.
    assertDropped(
        finding(workflow, 3, title, "d", null),
        added(
            workflow,
            "jobs:",
            "  deploy:",
            "    env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN }}",
            "    steps:",
            "      - run: ./deploy.sh"));
  }
}
