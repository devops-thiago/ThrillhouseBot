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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver.ResolvedInstructions;
import io.quarkiverse.githubapp.GitHubClientProvider;
import java.io.IOException;
import java.util.List;
import java.util.logging.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kohsuke.github.GHContent;
import org.kohsuke.github.GHFileNotFoundException;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GitHub;

/**
 * GitHub answers for a file over 1 MB with {@code "encoding": "none"} and no content. The file is
 * there and the request succeeded, so the answer is remembered like any other: the next review does
 * not ask for every path again.
 */
class FileWithoutInlineContentTest {

  private static final String YML = ".github/thrillhousebot.yml";
  private static final String MD = ".github/thrillhousebot.md";

  private final GitHubClientProvider clients = mock(GitHubClientProvider.class);
  private final GitHub gitHub = mock(GitHub.class);
  private final GHRepository repository = mock(GHRepository.class);
  private final ThrillhouseConfig config = mock(ThrillhouseConfig.class);

  @BeforeEach
  void setUp() throws IOException {
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    when(config.review()).thenReturn(review);
    when(review.repoConfigEnabled()).thenReturn(true);
    when(clients.getInstallationClient(1L)).thenReturn(gitHub);
    when(gitHub.getRepository("o/r")).thenReturn(repository);
    when(repository.getFileContent(anyString(), anyString()))
        .thenThrow(new GHFileNotFoundException("not found"));
  }

  /** The repository holds {@code path}, and GitHub answers for it with {@code encoding}. */
  private void holds(String path, String encoding, String content) throws IOException {
    var json =
        """
        {"type": "file", "encoding": "%s", "content": "%s", "size": 2000000, "path": "%s"}
        """
            .formatted(encoding, content, path);
    GHContent file = GitHub.getMappingObjectReader().forType(GHContent.class).readValue(json);
    doReturn(file).when(repository).getFileContent(path, "main");
  }

  private void holdsTooLarge(String path) throws IOException {
    holds(path, "none", "");
  }

  @Test
  void aManifestWithoutInlineContentIsLeftOutAndTheStackIsRemembered() throws IOException {
    holdsTooLarge("package.json");
    var stack = new ProjectStackResolver(clients, TestMappers.strict());

    try (var log = CapturedLog.of(ProjectStackResolver.class)) {
      assertEquals("", stack.resolve("o", "r", "main", 1L));
      assertEquals("", stack.resolve("o", "r", "main", 1L));

      assertEquals(List.of(), log.at(Level.WARNING));
    }
    verify(gitHub, times(1)).getRepository("o/r");
    verify(repository, times(1)).getFileContent("package.json", "main");
  }

  @Test
  void settingsWithoutInlineContentAreIgnoredWithOneWarningAndRemembered() throws IOException {
    holdsTooLarge(YML);
    var settings = new RepoSettingsResolver(config, clients);

    try (var log = CapturedLog.of(RepoSettingsResolver.class)) {
      // #1959: a file GitHub gave none of says nothing of the repository's withheld-files list.
      var listNotKnown = RepoSettings.EMPTY.withWithheldFiles(List.of(), true);
      assertEquals(listNotKnown, settings.resolve("o", "r", "main", 1L));
      assertEquals(listNotKnown, settings.resolve("o", "r", "main", 1L));

      assertOneWarningThatTheFileIsTooLarge(log, YML);
    }
    verify(gitHub, times(1)).getRepository("o/r");
    verify(repository, times(1)).getFileContent(YML, "main");
  }

  @Test
  void theNextInstructionsFileIsUsedAndRemembered() throws IOException {
    holdsTooLarge(MD);
    holds("AGENTS.md", "base64", "aGk=");
    var instructions = new InstructionsResolver(config, clients);

    try (var log = CapturedLog.of(InstructionsResolver.class)) {
      var expected = new ResolvedInstructions("hi", "AGENTS.md");
      assertEquals(expected, instructions.resolve("o", "r", "main", 1L));
      assertEquals(expected, instructions.resolve("o", "r", "main", 1L));

      assertOneWarningThatTheFileIsTooLarge(log, MD);
    }
    verify(gitHub, times(1)).getRepository("o/r");
  }

  @Test
  void theOnlyInstructionsFileWithoutInlineContentIsRememberedAsNone() throws IOException {
    holdsTooLarge(MD);
    var instructions = new InstructionsResolver(config, clients);

    try (var log = CapturedLog.of(InstructionsResolver.class)) {
      assertEquals(ResolvedInstructions.EMPTY, instructions.resolve("o", "r", "main", 1L));
      assertEquals(ResolvedInstructions.EMPTY, instructions.resolve("o", "r", "main", 1L));

      assertOneWarningThatTheFileIsTooLarge(log, MD);
    }
    verify(gitHub, times(1)).getRepository("o/r");
  }

  private static void assertOneWarningThatTheFileIsTooLarge(CapturedLog log, String path) {
    var warnings = log.at(Level.WARNING);
    assertEquals(1, warnings.size(), warnings::toString);
    var warning = warnings.getFirst();
    assertTrue(warning.contains(path) && warning.contains("over 1 MB"), warning);
  }
}
