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

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1631: a container build file named with a qualifier joined by a hyphen or an underscore, such as
 * {@code Dockerfile-prod} or {@code prod_Dockerfile}, is read as a Dockerfile ({@link
 * IacScanner#isDockerfile}), by the stand-in screen and by the opt-in IaC scan alike, as {@code
 * prod.Dockerfile} already was.
 */
class DockerfileNamesTest {

  /** ThrillhouseBot-test#301's Dockerfile, whose final stage runs as root. */
  private static final String[] LINES = {
    "FROM node:22-alpine AS build",
    "WORKDIR /app",
    "COPY package.json ./",
    "RUN npm install",
    "COPY . .",
    "RUN npm run build",
    "",
    "FROM nginx:latest",
    "ARG API_TOKEN",
    "ENV VET_BOARD_API_TOKEN=${API_TOKEN}",
    "COPY --from=nginx:1.27-alpine /etc/nginx/mime.types /etc/nginx/mime.types",
    "USER root",
    "EXPOSE 80"
  };

  private static String added(String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return sb.toString();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "angular/Dockerfile-prod",
        "Dockerfile_prod",
        "deploy/prod_Dockerfile",
        "deploy/api-Dockerfile",
        "Containerfile-dev",
        "build/prod_Containerfile"
      })
  void aContainerFileNamedWithAQualifierIsADockerfile(String path) {
    assertTrue(IacScanner.isDockerfile(path));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "docs/Dockerfile-guide.md",
        "src/dockerfile_test.go",
        "src/DockerfileSupport.java",
        "tools/dockerfiles",
        "docs/Dockerfile.md"
      })
  void aFileOnlyNamedAfterADockerfileIsNotOne(String path) {
    assertFalse(IacScanner.isDockerfile(path));
  }

  /**
   * The stand-in screen reads it as a Dockerfile: a new finding on its bare {@code ARG API_TOKEN}
   * is read with the {@code ENV} line of its stage that copies the argument, and dropped, as on a
   * file named {@code Dockerfile}.
   */
  @Test
  void aNewFindingOnTheBareBuildArgumentOfADockerfileProdIsDropped() {
    var path = "angular/Dockerfile-prod";
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(path)
            .line(9)
            .title("API token passed as a build arg is persisted in the image")
            .description("d")
            .build();
    var resolver = new DiffLineResolver(Map.of(path, added(LINES)));
    for (var scan :
        List.of(SecurityScan.disabled(), new SecurityScan(true, true, 3.5, List.of()))) {
      var screened =
          scan.withoutStandInSecrets(
              ReviewResponse.builder().findings(List.of(finding)).build(), resolver);

      assertTrue(screened.findings().isEmpty(), screened.findings().toString());
    }
  }

  /**
   * The opt-in IaC scan reads it as a Dockerfile too: its final stage running as root is reported.
   */
  @Test
  void theIacScanReportsTheRootFinalStageOfADockerfileProd() {
    var file =
        FileDiff.builder("angular/Dockerfile-prod")
            .status("added")
            .additions(LINES.length)
            .changes(LINES.length)
            .patch(added(LINES))
            .build();

    var result = new SecurityScan(false, true, 3.5, List.of()).scan(List.of(file));

    assertTrue(
        result.detections().stream()
            .anyMatch(detection -> detection.finding().title().contains("runs as root")),
        result.detections().toString());
  }
}
