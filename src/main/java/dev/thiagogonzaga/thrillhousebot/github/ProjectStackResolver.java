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

import io.quarkiverse.githubapp.GitHubClientProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.kohsuke.github.GHFileNotFoundException;
import org.kohsuke.github.GHRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Builds a short "project stack" summary from the repository's dependency manifests so the reviewer
 * can ground framework- and library-behavior claims instead of guessing from memory.
 */
@ApplicationScoped
public class ProjectStackResolver {

  private static final Logger log = LoggerFactory.getLogger(ProjectStackResolver.class);

  /** Dependency manifests probed at the repository root. Package-private for tests. */
  static final List<String> MANIFEST_PATHS =
      List.of(
          "pom.xml",
          "build.gradle",
          "build.gradle.kts",
          "package.json",
          "go.mod",
          "Cargo.toml",
          "pyproject.toml",
          "requirements.txt",
          "Gemfile",
          "composer.json");

  /** The manifests the stack may be read from, for a caller that must not send one of them. */
  public static List<String> manifestPaths() {
    return MANIFEST_PATHS;
  }

  private static final String MAVEN_ARTIFACT_TAG = "<artifactId>";

  /** Gradle dependency configurations; a matching line starts with one followed by space or '('. */
  private static final List<String> GRADLE_CONFIGURATIONS =
      List.of(
          "implementation",
          "api",
          "compileOnly",
          "compileOnlyApi",
          "runtimeOnly",
          "testImplementation",
          "testRuntimeOnly",
          "annotationProcessor",
          "kapt",
          "classpath");

  static final int MAX_MANIFESTS = 3;
  static final int MAX_RAW_LINES = 80;
  static final int MAX_SECTION_CHARS = 2_500;
  static final long CACHE_TTL_MS = 30L * 60 * 1000;
  static final int CACHE_SWEEP_THRESHOLD = 1_000;

  private record CachedStack(String content, long expiresAt) {}

  // Package-private for tests.
  final ConcurrentHashMap<String, CachedStack> cache = new ConcurrentHashMap<>();

  private final GitHubClientProvider clientProvider;
  private final ObjectMapper mapper;
  private final LongSupplier clock;

  @Inject
  public ProjectStackResolver(GitHubClientProvider clientProvider, ObjectMapper mapper) {
    this(clientProvider, mapper, System::currentTimeMillis);
  }

  /** Visible for tests: allows controlling the cache clock. */
  ProjectStackResolver(
      GitHubClientProvider clientProvider, ObjectMapper mapper, LongSupplier clock) {
    this.clientProvider = clientProvider;
    this.mapper = mapper;
    this.clock = clock;
  }

  /**
   * Resolves the stack summary for a repository, empty string when no manifest is found. Results
   * are cached per repo, since manifests change far less often than PRs arrive, except when a
   * manifest could not be read: the stack built from the rest is returned uncached so the next
   * review asks GitHub for the missing one again.
   */
  public String resolve(String owner, String repo, String defaultBranch, long installationId) {
    // Keyed by installation too (#1220): a repository of the same name under another installation
    // has its own configuration.
    var cacheKey = installationId + ":" + owner + "/" + repo;
    var cached = cache.get(cacheKey);
    if (cached != null) {
      if (clock.getAsLong() < cached.expiresAt()) {
        return cached.content();
      }
      cache.remove(cacheKey, cached);
    }

    GHRepository repository;
    try {
      repository =
          clientProvider.getInstallationClient(installationId).getRepository(owner + "/" + repo);
    } catch (GHFileNotFoundException _) {
      log.debug("Repository {}/{} not found", owner, repo);
      return "";
    } catch (RuntimeException | IOException e) {
      log.warn("Could not resolve repository {}/{}: {}", owner, repo, e.toString());
      return "";
    }

    var sections = new ArrayList<String>();
    var readFailed = false;
    for (String path : MANIFEST_PATHS) {
      if (sections.size() >= MAX_MANIFESTS) {
        break;
      }
      var read = fetchManifestSection(repository, owner, repo, path, defaultBranch);
      readFailed |= read.readFailed();
      if (read.section() != null) {
        sections.add(read.section());
      }
    }

    String stack = String.join("\n\n", sections);
    if (!readFailed) {
      cache.put(cacheKey, new CachedStack(stack, clock.getAsLong() + CACHE_TTL_MS));
      sweepExpiredEntries();
    }
    if (!stack.isEmpty()) {
      log.info(
          "Project stack for {}/{}: {} manifest(s), {} chars",
          owner,
          repo,
          sections.size(),
          stack.length());
    }
    return stack;
  }

  /**
   * One manifest's outcome: a summarized {@code section} when the file was read, or {@code
   * readFailed} when the request itself failed. A failed read is not an answer, so resolve() must
   * not cache a stack that lacks that manifest.
   */
  private record ManifestRead(String section, boolean readFailed) {

    static final ManifestRead ABSENT = new ManifestRead(null, false);
    static final ManifestRead READ_FAILED = new ManifestRead(null, true);

    static ManifestRead found(String section) {
      return new ManifestRead(section, false);
    }
  }

  /**
   * Fetches and summarizes one manifest. A missing file (404), a null file, a blank payload or a
   * file over 1 MB is {@link ManifestRead#ABSENT}, which is a fact worth caching. Any other
   * failure, such as a 5xx or the 403 secondary rate limit, is {@link ManifestRead#READ_FAILED}:
   * nothing was learned about the repository, so the caller must not cache a stack that lacks this
   * manifest.
   */
  private ManifestRead fetchManifestSection(
      GHRepository repository, String owner, String repo, String path, String defaultBranch) {
    try {
      var file = repository.getFileContent(path, defaultBranch);
      if (file == null || InstructionsResolver.hasNoInlineContent(file)) {
        log.debug("No content for manifest at {} in {}/{}", path, owner, repo);
        return ManifestRead.ABSENT;
      }
      var content = file.getContent();
      if (content == null || content.isBlank()) {
        log.debug("No content for manifest at {} in {}/{}", path, owner, repo);
        return ManifestRead.ABSENT;
      }
      return ManifestRead.found(summarize(path, content));
    } catch (GHFileNotFoundException _) {
      log.debug("No manifest at {} for {}/{}", path, owner, repo);
      return ManifestRead.ABSENT;
    } catch (RuntimeException | IOException e) {
      log.warn("Could not read manifest {} for {}/{}: {}", path, owner, repo, e.toString());
      return ManifestRead.READ_FAILED;
    }
  }

  /** See {@link InstructionsResolver#sweepExpiredEntries()} — same eviction rationale. */
  void sweepExpiredEntries() {
    if (cache.size() < CACHE_SWEEP_THRESHOLD) {
      return;
    }
    var now = clock.getAsLong();
    cache.entrySet().removeIf(entry -> now >= entry.getValue().expiresAt());
  }

  String summarize(String path, String content) {
    var summary =
        switch (path) {
          case "pom.xml" -> mavenArtifacts(content);
          case "build.gradle", "build.gradle.kts" -> gradleDependencies(content);
          case "package.json" -> npmDependencies(content);
          default -> "";
        };
    if (summary.isEmpty()) {
      summary = rawHead(content);
    }
    if (summary.length() > MAX_SECTION_CHARS) {
      summary = summary.substring(0, MAX_SECTION_CHARS) + "\n… (truncated)";
    }
    return "### " + path + "\n" + summary;
  }

  private static String mavenArtifacts(String content) {
    var artifacts = new LinkedHashSet<String>();
    var index = 0;
    while ((index = content.indexOf(MAVEN_ARTIFACT_TAG, index)) >= 0) {
      index += MAVEN_ARTIFACT_TAG.length();
      var end = content.indexOf('<', index);
      if (end < 0) {
        break;
      }
      var artifact = content.substring(index, end).strip();
      if (!artifact.isEmpty()) {
        artifacts.add(artifact);
      }
      index = end;
    }
    return artifacts.isEmpty() ? "" : "Maven artifacts: " + String.join(", ", artifacts);
  }

  private static String gradleDependencies(String content) {
    List<String> lines =
        content
            .lines()
            .map(String::strip)
            .filter(ProjectStackResolver::isGradleDependencyLine)
            .limit(MAX_RAW_LINES)
            .toList();
    return String.join("\n", lines);
  }

  private static boolean isGradleDependencyLine(String strippedLine) {
    for (String configuration : GRADLE_CONFIGURATIONS) {
      if (strippedLine.length() > configuration.length()
          && strippedLine.startsWith(configuration)) {
        var next = strippedLine.charAt(configuration.length());
        if (next == ' ' || next == '\t' || next == '(') {
          return true;
        }
      }
    }
    return false;
  }

  private String npmDependencies(String content) {
    try {
      var root = mapper.readTree(content);
      var dependencies = new ArrayList<String>();
      for (String section : List.of("dependencies", "devDependencies")) {
        var node = root.path(section);
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
          dependencies.add(entry.getKey() + " " + entry.getValue().asString(""));
        }
      }
      return dependencies.isEmpty() ? "" : "npm packages: " + String.join(", ", dependencies);
    } catch (JacksonException e) {
      log.debug("Unparseable package.json, falling back to raw excerpt", e);
      return "";
    }
  }

  private static String rawHead(String content) {
    return content.lines().limit(MAX_RAW_LINES).reduce((a, b) -> a + "\n" + b).orElse("");
  }
}
