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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** #1321: the head-commit reads behind presence, once per file and within their own cap. */
class HeadFileLinesTest {

  private final GitHubPullRequestClient prClient = mock(GitHubPullRequestClient.class);
  private final HeadFileLines headFiles =
      new HeadFileLines(prClient, "Bearer tok", "owner", "repo", "headsha");

  private static GitHubPullRequestClient.FileContent content(String text) {
    var encoded = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    return new GitHubPullRequestClient.FileContent("A.java", "A.java", encoded, "base64", 10);
  }

  @Test
  void aFileIsReadAtTheHeadOnceAndItsLinesKept() {
    when(prClient.getFileContent(any(), any(), eq("owner"), eq("repo"), eq("src/A.java"), any()))
        .thenReturn(content("a();\nb();\n"));

    assertEquals(Optional.of(List.of("a();", "b();")), headFiles.lines("src/A.java"));
    assertEquals(Optional.of(List.of("a();", "b();")), headFiles.lines("src/A.java"));
    verify(prClient, times(1))
        .getFileContent(any(), any(), eq("owner"), eq("repo"), eq("src/A.java"), eq("headsha"));
  }

  @Test
  void anUnreadableFileAnswersEmpty() {
    when(prClient.getFileContent(any(), any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("boom"));

    assertEquals(Optional.empty(), headFiles.lines("src/A.java"));
  }

  @Test
  void filesPastTheCapAreNotRead() {
    when(prClient.getFileContent(any(), any(), any(), any(), anyString(), any()))
        .thenReturn(content("x();"));
    for (int i = 0; i < HeadFileLines.MAX_FILES; i++) {
      assertEquals(Optional.of(List.of("x();")), headFiles.lines("src/F" + i + ".java"));
    }

    assertEquals(Optional.empty(), headFiles.lines("src/OneTooMany.java"));
    verify(prClient, times(HeadFileLines.MAX_FILES))
        .getFileContent(any(), any(), any(), any(), anyString(), any());
  }

  @Test
  void aViewWithItsOwnBudgetSharesTheFilesReadButNotTheCount() {
    when(prClient.getFileContent(any(), any(), any(), any(), anyString(), any()))
        .thenReturn(content("x();"));
    var screen = headFiles.withOwnBudget();
    for (int i = 0; i < HeadFileLines.MAX_FILES; i++) {
      assertEquals(Optional.of(List.of("x();")), screen.lines("src/F" + i + ".java"));
    }
    assertEquals(Optional.empty(), screen.lines("src/Refused.java"));

    // Presence keeps its whole budget: it reads the file the other view was refused, and a file
    // that view read already comes from the same read.
    assertEquals(Optional.of(List.of("x();")), headFiles.lines("src/Refused.java"));
    assertEquals(Optional.of(List.of("x();")), headFiles.lines("src/F0.java"));
    verify(prClient, times(1)).getFileContent(any(), any(), any(), any(), eq("src/F0.java"), any());
    verify(prClient, times(HeadFileLines.MAX_FILES + 1))
        .getFileContent(any(), any(), any(), any(), anyString(), any());
  }

  @Test
  void theStandInScreenReadingManyFilesLeavesPresenceItsBudget() {
    var head =
        "FROM alpine:3.20\nARG API_TOKEN\nENV API_TOKEN=${API_TOKEN}\nRUN a\nRUN b\nRUN c\nRUN d\n";
    when(prClient.getFileContent(any(), any(), any(), any(), anyString(), any()))
        .thenAnswer(
            call ->
                content("src/Late.java".equals(call.getArgument(4)) ? "late();\nx();\n" : head));
    var patches = new HashMap<String, String>();
    int dockerfiles = HeadFileLines.MAX_FILES + 2;
    for (int i = 0; i < dockerfiles; i++) {
      // The walk from ARG API_TOKEN runs past the hunk, so the screen reads each file at the head.
      patches.put(
          "svc" + i + "/Dockerfile",
          """
          @@ -1,4 +1,6 @@
           FROM alpine:3.20
          +ARG API_TOKEN
          +ENV API_TOKEN=${API_TOKEN}
           RUN a
           RUN b
           RUN c
          """);
    }
    patches.put("src/Late.java", "@@ -2,1 +2,1 @@\n-y();\n+x();\n");
    var resolver = new DiffLineResolver(patches, patches.keySet(), headFiles);
    var scan = SecurityScan.disabled();
    for (int i = 0; i < dockerfiles; i++) {
      scan.reportsStandInSecret(
          ReviewResponse.Finding.builder()
              .risk("high")
              .confidence("medium")
              .file("svc" + i + "/Dockerfile")
              .line(2)
              .title("API token passed as build ARG is persisted in image metadata")
              .description("d")
              .build(),
          resolver);
    }

    assertTrue(resolver.isFindingPresent("src/Late.java", "late();"));
    assertTrue(resolver.isFindingPresent("svc0/Dockerfile", "RUN d"));
    assertTrue(resolver.isFindingPresent("svc" + (dockerfiles - 1) + "/Dockerfile", "RUN d"));
    verify(prClient, times(1))
        .getFileContent(any(), any(), any(), any(), eq("svc0/Dockerfile"), any());
  }

  @Test
  void aWithheldFileIsAnsweredAsUnreadableWithoutARead() {
    // #1959: its content is never sent to a model, so it is not fetched, under either view.
    var guarded =
        new HeadFileLines(prClient, "Bearer tok", "owner", "repo", "headsha", ".env"::equals);
    when(prClient.getFileContent(any(), any(), eq("owner"), eq("repo"), eq("src/A.java"), any()))
        .thenReturn(content("a();\n"));

    assertEquals(Optional.empty(), guarded.lines(".env"));
    assertEquals(Optional.empty(), guarded.withOwnBudget().lines(".env"));
    assertEquals(Optional.of(List.of("a();")), guarded.lines("src/A.java"));
    verify(prClient, times(0)).getFileContent(any(), any(), any(), any(), eq(".env"), any());
  }
}
