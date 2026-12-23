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
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.DOCKERFILE_PATH;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.MODELS;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.VET_BOARD_TOKEN;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.added;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertClosed;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertHeld;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.assertOpen;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.on;
import static dev.thiagogonzaga.thrillhousebot.review.StandInThreads.withLine;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.StandInThreads.PullRequest;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1631, a finding carried open from an earlier round and the stand-in rule ({@link
 * StandInThreads}): a carried Dockerfile finding needs the copied variable's declaration, and every
 * line down to the copy, in view.
 */
class StandInThreadsDockerfileDeclarationTest {

  private final FakeCredentials fake = new FakeCredentials(1631);

  // --- R3: a carried Dockerfile finding needs the copied variable's declaration in view ---

  /**
   * ThrillhouseBot-test#301's file changed by a pull request whose patch shows lines 9 to 11: the
   * declaration is in view, the lines above it are not, and an {@code ARG API_TOKEN} with a
   * written-out value could stand there.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingIsHeldWhenTheLinesAboveTheDeclarationAreOutOfView(boolean earlierRound) {
    assertHeld(ANGULAR_GAP_PATCH, VET_BOARD_TOKEN, earlierRound);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingIsHeldWhenTheDeclarationIsOutOfView(boolean earlierRound) {
    var patch =
        """
        @@ -10,2 +10,2 @@
        -ENV VET_BOARD_TOKEN=${API_TOKEN}
        +ENV VET_BOARD_API_TOKEN=${API_TOKEN}
         COPY --from=nginx:1.27-alpine /etc/nginx/mime.types /etc/nginx/mime.types
        """;
    assertHeld(patch, VET_BOARD_TOKEN, earlierRound);
  }

  /**
   * The declaration and every line above it are in view, but lines 4 to 19, between it and the line
   * that copies it, are not: a second {@code ARG API_TOKEN} with a written-out value could stand
   * there, and the copy would read that one. Every line down to the copy must be in view.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingIsHeldWhenLinesBetweenTheDeclarationAndTheCopyAreOutOfView(
      boolean earlierRound) {
    var patch =
        """
        @@ -1,3 +1,3 @@
         FROM nginx:latest
        -ARG BASE_URL
        +ARG API_TOKEN
         WORKDIR /srv
        @@ -20,2 +20,2 @@
        -ENV VET_BOARD_TOKEN=${API_TOKEN}
        +ENV VET_BOARD_API_TOKEN=${API_TOKEN}
         EXPOSE 80
        """;
    var copied =
        ReviewResponse.Finding.builder()
            .risk(VET_BOARD_TOKEN.risk())
            .confidence(VET_BOARD_TOKEN.confidence())
            .file(ANGULAR)
            .line(20)
            .title(VET_BOARD_TOKEN.title())
            .description(VET_BOARD_TOKEN.description())
            .build();
    assertHeld(patch, copied, earlierRound);
  }

  /**
   * Line 9 declares another variable, and the declaration after the line that copies {@code
   * API_TOKEN} is no declaration of what that line copies: a carried finding is held. A new one is
   * screened as before (#926), as the released {@code ENV X_TOKEN=${X_TOKEN}} case with no
   * declaration in view is.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingIsHeldWhenTheFileDeclaresTheCopiedVariableNowhereAboveIt(
      boolean earlierRound) {
    var lines = withLine(ANGULAR_LINES, 9, "ARG CLINIC_ID");
    var declaredAfter = new String[lines.length + 1];
    System.arraycopy(lines, 0, declaredAfter, 0, lines.length);
    declaredAfter[lines.length] = "ARG API_TOKEN";
    var patch = added(declaredAfter);

    var asNew =
        SecurityScan.disabled()
            .withoutStandInSecrets(
                ReviewResponse.builder().findings(List.of(VET_BOARD_TOKEN)).build(),
                new DiffLineResolver(Map.of(ANGULAR, patch)));
    assertTrue(asNew.findings().isEmpty(), "a new finding is screened as before");
    assertHeld(patch, VET_BOARD_TOKEN, earlierRound);
  }

  /**
   * The same patch, lines 9 to 11 of ThrillhouseBot-test#301's file, with the file at the head
   * commit readable: the rail reads the file as the copy check reads it, the head file, where
   * {@code ARG API_TOKEN} stands above the copy and every line above it is read, so the carried
   * finding is closed. The head file is read once for the round, whichever writer asks. Unreadable,
   * the finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnAModifiedDockerfileIsJudgedOnTheHeadFileAtAGap(boolean earlierRound) {
    for (var model : MODELS) {
      var reads = new AtomicInteger();
      var readable =
          new PullRequest()
              .patched(ANGULAR, ANGULAR_GAP_PATCH)
              .carried(VET_BOARD_TOKEN, earlierRound);
      readable.headFiles =
          path -> {
            reads.incrementAndGet();
            return ANGULAR.equals(path) ? Optional.of(List.of(ANGULAR_LINES)) : Optional.empty();
          };

      assertClosed(readable, readable.next(model), VET_BOARD_TOKEN, earlierRound);
      assertEquals(1, reads.get(), "the head file is read once");

      var unreadable =
          new PullRequest()
              .patched(ANGULAR, ANGULAR_GAP_PATCH)
              .carried(VET_BOARD_TOKEN, earlierRound);
      assertOpen(unreadable.next(model), VET_BOARD_TOKEN);
    }
  }

  /**
   * The rail reads the head file on the stand-in screen's own count of head reads ({@link
   * DiffLineResolver.HeadFiles#withOwnBudget}), not on presence's: with presence's reads used up,
   * the carried finding of the test above is still judged on the head file and closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingReadsTheHeadFileOnTheScreensOwnCount(boolean earlierRound) {
    DiffLineResolver.HeadFiles screen =
        path -> ANGULAR.equals(path) ? Optional.of(List.of(ANGULAR_LINES)) : Optional.empty();
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .patched(ANGULAR, ANGULAR_GAP_PATCH)
              .carried(VET_BOARD_TOKEN, earlierRound);
      pullRequest.headFiles =
          new DiffLineResolver.HeadFiles() {
            @Override
            public Optional<List<String>> lines(String path) {
              return Optional.empty();
            }

            @Override
            public DiffLineResolver.HeadFiles withOwnBudget() {
              return screen;
            }
          };

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, earlierRound);
    }
  }

  /**
   * The rail takes for a declaration what the copy check reads: here an {@code ENV} that assigns
   * {@code API_TOKEN} second, after another key. The copy check follows it to a stand-in, and the
   * carried finding is closed.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aLineTheCopyCheckReadsForTheVariableDeclaresIt(boolean earlierRound) {
    var lines = withLine(ANGULAR_LINES, 9, "ENV NGINX_PORT=80 API_TOKEN=${VAULT_API_TOKEN}");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, lines).carried(VET_BOARD_TOKEN, earlierRound);

      assertClosed(pullRequest, pullRequest.next(model), VET_BOARD_TOKEN, earlierRound);
    }
  }

  /**
   * And nothing else: {@code ARG API_TOKEN=} gives the argument an empty default, a line the copy
   * check reads no assignment on, so the rail does not take it for a declaration and the carried
   * finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aLineTheCopyCheckReadsNothingOnDeclaresNothing(boolean earlierRound) {
    var lines = withLine(ANGULAR_LINES, 9, "ARG API_TOKEN=");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest().adds(ANGULAR, lines).carried(VET_BOARD_TOKEN, earlierRound);

      assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
    }
  }

  /**
   * An {@code ARG} that declares several names, {@code API_TOKEN} among them, starts the stage walk
   * from each of them, but the rail counts only an {@code ARG} that declares one name alone: the
   * carried finding is held whatever place the name takes, where its twin with {@code ARG
   * API_TOKEN} alone closes.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingBelowAnArgumentDeclaringSeveralNamesIsHeld(boolean earlierRound) {
    for (var model : MODELS) {
      var twin =
          new PullRequest().adds(ANGULAR, ANGULAR_LINES).carried(VET_BOARD_TOKEN, earlierRound);
      assertClosed(twin, twin.next(model), VET_BOARD_TOKEN, earlierRound);
      for (var declaration : List.of("ARG API_TOKEN BUILD_ID", "ARG BUILD_ID API_TOKEN")) {
        var pullRequest =
            new PullRequest()
                .adds(ANGULAR, withLine(ANGULAR_LINES, 9, declaration))
                .carried(VET_BOARD_TOKEN, earlierRound);

        assertOpen(pullRequest.next(model), VET_BOARD_TOKEN);
      }
    }
  }

  /**
   * A line that reads {@code ARG API_TOKEN} inside another instruction, here a heredoc body, is no
   * build argument: only an instruction that is a bare {@code ARG} declares one, so the carried
   * finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aBareArgumentInsideAnotherInstructionDeclaresNothing(boolean earlierRound) {
    var copy =
        ReviewResponse.Finding.builder()
            .risk(VET_BOARD_TOKEN.risk())
            .confidence(VET_BOARD_TOKEN.confidence())
            .file(ANGULAR)
            .line(5)
            .title(VET_BOARD_TOKEN.title())
            .description(VET_BOARD_TOKEN.description())
            .build();
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  ANGULAR,
                  "FROM nginx:latest",
                  "RUN <<EOF",
                  "ARG API_TOKEN",
                  "EOF",
                  "ENV VET_BOARD_API_TOKEN=${API_TOKEN}")
              .carried(copy, earlierRound);

      assertOpen(pullRequest.next(model), copy);
    }
  }

  /**
   * The legacy {@code ENV API_TOKEN value} form writing a value out above the copy keeps the
   * finding, new or carried: the copy check reads the space form.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aValueTheLegacyEnvFormWritesOutKeepsTheFindingNewOrCarried(boolean earlierRound) {
    String[] lines = {
      "FROM nginx:latest",
      "ENV API_TOKEN " + fake.genericSecret(32),
      "ENV VET_BOARD_API_TOKEN=${API_TOKEN}",
      "EXPOSE 80"
    };
    var copy =
        ReviewResponse.Finding.builder()
            .risk(VET_BOARD_TOKEN.risk())
            .confidence(VET_BOARD_TOKEN.confidence())
            .file(ANGULAR)
            .line(3)
            .title(VET_BOARD_TOKEN.title())
            .description(VET_BOARD_TOKEN.description())
            .build();
    var asNew =
        SecurityScan.disabled()
            .withoutStandInSecrets(
                ReviewResponse.builder().findings(List.of(copy)).build(),
                new DiffLineResolver(Map.of(ANGULAR, added(lines))));
    assertEquals(List.of(copy), asNew.findings(), "a new finding is kept");

    for (var model : MODELS) {
      var pullRequest = new PullRequest().adds(ANGULAR, lines).carried(copy, earlierRound);

      assertOpen(pullRequest.next(model), copy);
    }
  }

  /**
   * The legacy {@code ENV} form parts the key from its value with a blank: {@code ENV
   * VET_BOARD_TOKEN ${API_TOKEN}} copies {@code API_TOKEN}, declared nowhere. The screen reads such
   * an assignment only to keep a finding, never as a key a stand-in finding names, so the lines
   * read assign no credential-named key, the finding reports no secret on stand-ins, and the
   * carried finding is held.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnALegacyEnvCopyIsHeld(boolean earlierRound) {
    var finding = on(DOCKERFILE_PATH, 2, "VET_BOARD_TOKEN secret is baked into the image");
    for (var model : MODELS) {
      var pullRequest =
          new PullRequest()
              .adds(
                  DOCKERFILE_PATH,
                  "FROM alpine:3.20",
                  "ENV VET_BOARD_TOKEN ${API_TOKEN}",
                  "EXPOSE 80")
              .carried(finding, earlierRound);

      assertOpen(pullRequest.next(model), finding);
    }
  }

  /**
   * The same legacy copy with {@code ARG API_TOKEN} above it is held as well, for the same reason:
   * it assigns no key the stand-in rule weighs. Its twin with {@code =} assigns one, and closes.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCarriedFindingOnALegacyEnvCopyOfADeclaredArgumentIsHeldWhereItsTwinCloses(
      boolean earlierRound) {
    var finding = on(DOCKERFILE_PATH, 3, "VET_BOARD_TOKEN secret is baked into the image");
    for (var model : MODELS) {
      var legacy =
          new PullRequest()
              .adds(
                  DOCKERFILE_PATH,
                  "FROM alpine:3.20",
                  "ARG API_TOKEN",
                  "ENV VET_BOARD_TOKEN ${API_TOKEN}")
              .carried(finding, earlierRound);
      assertOpen(legacy.next(model), finding);

      var twin =
          new PullRequest()
              .adds(
                  DOCKERFILE_PATH,
                  "FROM alpine:3.20",
                  "ARG API_TOKEN",
                  "ENV VET_BOARD_TOKEN=${API_TOKEN}")
              .carried(finding, earlierRound);
      assertClosed(twin, twin.next(model), finding, earlierRound);
    }
  }
}
