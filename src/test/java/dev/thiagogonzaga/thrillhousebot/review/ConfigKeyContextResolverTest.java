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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.TreeEntry;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.TreeResponse;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.TestScopes;
import jakarta.ws.rs.WebApplicationException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit tests for {@link ConfigKeyContextResolver} — extracting config-key tokens from the doc/.env
 * files a PR changes and resolving each to its definition site so the reviewer can judge whether
 * the documentation matches the implementation (#108).
 */
class ConfigKeyContextResolverTest {

  private static final String CONFIG_PATH =
      "src/main/java/dev/thiagogonzaga/thrillhousebot/config/ThrillhouseConfig.java";
  private static final String PROPERTIES_PATH = "src/main/resources/application.properties";

  /** The SmallRye-derived form: the env name exists only through the @WithName mapping. */
  private static final String CONFIG_SOURCE =
      """
      public interface ThrillhouseConfig {
        interface ReviewConfig {
          /**
           * GitHub logins permitted to manually trigger reviews.
           */
          @WithName("manual-trigger-allowed-logins")
          Optional<List<String>> manualTriggerAllowedLogins();

          @WithDefault("strict")
          @WithName("ci-gating")
          String ciGating();
        }
      }
      """;

  /** The explicit-override form: the env name is written out as a ${ENV:default} placeholder. */
  private static final String PROPERTIES_SOURCE =
      """
      quarkus.http.port=8080
      thrillhousebot.webhook.dedup-ttl=${WEBHOOK_DEDUP_TTL:24h}
      thrillhousebot.review.ci-gating=${REVIEW_CI_GATING:strict}
      """;

  private final GitHubPullRequestClient prClient = mock(GitHubPullRequestClient.class);
  private final ConfigKeyContextResolver resolver = new ConfigKeyContextResolver(prClient);

  private void givenRepository(String... paths) {
    var entries = new ArrayList<TreeEntry>();
    for (String path : paths) {
      entries.add(new TreeEntry(path, "blob", 4_000));
    }
    when(prClient.getTree(any(), any(), eq("o"), eq("r"), eq("headsha"), eq("1")))
        .thenReturn(new TreeResponse("treesha", entries, false));
  }

  private void givenFile(String path, String content) {
    when(prClient.getFileContent(any(), any(), eq("o"), eq("r"), eq(path), eq("headsha")))
        .thenReturn(
            new GitHubPullRequestClient.FileContent(
                path,
                path,
                Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)),
                "base64",
                content.length()));
  }

  private static FileDiff docDiff(String filename, String addedLine) {
    return FileDiff.builder(filename)
        .status("modified")
        .additions(1)
        .changes(1)
        .patch("@@ -10,2 +10,3 @@\n context line\n+" + addedLine + "\n more context")
        .build();
  }

  private String resolve(List<FileDiff> files) {
    return resolver.resolve(
        "auth", "o", "r", "headsha", files, ReviewDiffFormatter.IgnoreGlobs.NONE);
  }

  @Nested
  class ExtractTokens {

    @Test
    void shouldExtractEnvAndPropertyTokensFromMarkdownAndDotenvFiles() {
      var tokens =
          ConfigKeyContextResolver.extractTokens(
              List.of(
                  docDiff("README.md", "| `THRILLHOUSEBOT_REVIEW_CI_GATING` | how strict | yes |"),
                  docDiff(".env.example", "#WEBHOOK_DEDUP_TTL=24h"),
                  docDiff("docs/config.md", "set `thrillhousebot.review.ci-gating` to `warn`")));

      assertEquals(
          List.of(
              "THRILLHOUSEBOT_REVIEW_CI_GATING",
              "WEBHOOK_DEDUP_TTL",
              "thrillhousebot.review.ci-gating"),
          tokens);
    }

    /** A documentation line holding a letter under a long run of combining marks. */
    @Test
    void shouldNotReadARunOfCombiningMarksAgainFromEachOfItsMarks() {
      var marks = "a" + "\u0301".repeat(60_000);

      var tokens =
          assertTimeoutPreemptively(
              Duration.ofSeconds(10),
              () ->
                  ConfigKeyContextResolver.extractTokens(
                      List.of(
                          docDiff(
                              "README.md",
                              "set `WEBHOOK_DEDUP_TTL` " + marks + " REVIEW_CI_GATING" + marks))));

      assertEquals(List.of("WEBHOOK_DEDUP_TTL"), tokens);
    }

    @Test
    void shouldIgnoreNonDocumentationFilesAndContextLines() {
      var javaFile =
          FileDiff.builder("src/main/java/Service.java")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n+ENV_VAR_HERE")
              .build();
      var contextOnly =
          FileDiff.builder("README.md")
              .status("modified")
              .patch("@@ -1 +1 @@\n UNCHANGED_DOC_KEY")
              .build();

      assertEquals(List.of(), ConfigKeyContextResolver.extractTokens(List.of(javaFile)));
      assertEquals(List.of(), ConfigKeyContextResolver.extractTokens(List.of(contextOnly)));
      assertEquals(List.of(), ConfigKeyContextResolver.extractTokens(List.of()));
      assertEquals(List.of(), ConfigKeyContextResolver.extractTokens(null));
    }

    @Test
    void shouldMatchRealKeysWithoutUnboundedBacktrackingOnAdversarialInput() {
      // A crafted doc line: thousands of segments, well past any real key. The bounded quantifiers
      // must return promptly and must not report the whole run as one token.
      var adversarial = "A" + "_A".repeat(20_000) + " and `THRILLHOUSEBOT_REVIEW_CI_GATING`";

      var start = System.nanoTime();
      var tokens =
          ConfigKeyContextResolver.extractTokens(List.of(docDiff("README.md", adversarial)));
      var elapsedMs = (System.nanoTime() - start) / 1_000_000;

      assertTrue(
          tokens.contains("THRILLHOUSEBOT_REVIEW_CI_GATING"),
          () -> "the real key after the crafted run must still be found: " + tokens);
      assertTrue(
          tokens.stream().noneMatch(t -> t.length() > 2_000),
          () -> "a token longer than any real config key was accepted: " + tokens);
      assertTrue(elapsedMs < 5_000, () -> "token extraction took " + elapsedMs + "ms");
    }

    @Test
    void shouldRejectHostnamesAndFqnsAndPreserveFirstMentionOrder() {
      // A doc line mixing a URL host, a Java FQN, a real property key and a real env name. The
      // hostname (trailing TLD, inside a URL) and the FQN (leading reverse-domain TLD) must be
      // dropped, and the survivors kept in the order the line mentions them — property first.
      var tokens =
          ConfigKeyContextResolver.extractTokens(
              List.of(
                  docDiff(
                      "README.md",
                      "reach https://api.github.com/repos then set"
                          + " `thrillhousebot.review.ci-gating`; the"
                          + " org.eclipse.microprofile.rest.client package reads"
                          + " `THRILLHOUSEBOT_REVIEW_CI_GATING`")));

      assertFalse(
          tokens.contains("api.github.com"),
          () -> "a hostname inside a URL is not a config key: " + tokens);
      assertFalse(
          tokens.contains("org.eclipse.microprofile.rest.client"),
          () -> "a Java fully-qualified name is not a config key: " + tokens);
      assertEquals(
          List.of("thrillhousebot.review.ci-gating", "THRILLHOUSEBOT_REVIEW_CI_GATING"),
          tokens,
          () ->
              "the property is mentioned before the env name; order must follow position: "
                  + tokens);
    }

    @Test
    void shouldRejectDottedTokensByTldPositionAndUrlWord() {
      // Exercises each rejection reason on a non-URL token: last segment a TLD (hostname in prose),
      // first segment a TLD (reverse-domain FQN, or the accepted reverse-domain-key trade-off), a
      // www. word (URL without a scheme), and a token that is none of these (kept).
      var tokens =
          ConfigKeyContextResolver.extractTokens(
              List.of(
                  docDiff(
                      "README.md",
                      "host service.example.com and package io.quarkus.arc but keep"
                          + " `thrillhousebot.review.enabled` and see www.docs.internal for more")));

      assertFalse(
          tokens.contains("service.example.com"),
          () -> "last segment is a TLD (a hostname), even in prose: " + tokens);
      assertFalse(
          tokens.contains("io.quarkus.arc"),
          () -> "first segment is a TLD (reverse-domain shape): " + tokens);
      assertFalse(
          tokens.contains("www.docs.internal"),
          () -> "a www. word is a URL, not a config key: " + tokens);
      assertEquals(
          List.of("thrillhousebot.review.enabled"),
          tokens,
          () ->
              "only the token that is neither a hostname, an FQN, nor in a URL survives: "
                  + tokens);
    }

    @Test
    void shouldTreatAUrlAtTheVeryStartOfALineAsAUrl() {
      // The URL begins at offset 0, so scanning back to find the word start reaches the string's
      // start rather than a preceding space — the other side of that boundary walk.
      var tokens =
          ConfigKeyContextResolver.extractTokens(
              List.of(
                  docDiff(
                      "README.md",
                      "http://foo.example.internal/x is the base and `keep.this.key`")));

      assertFalse(
          tokens.contains("foo.example.internal"),
          () -> "a host at the very start of the line is still inside a URL: " + tokens);
      assertEquals(
          List.of("keep.this.key"), tokens, () -> "the real key past the URL survives: " + tokens);
    }

    @Test
    void shouldDetectAUrlWordThatRunsToTheEndOfTheString() {
      // The word extends to the very end with no trailing whitespace, exercising the forward scan's
      // end-of-string bound directly. That bound guards a token at the end of the buffer; the
      // production caller always feeds \n-terminated text so it is never hit there, but the guard
      // is
      // real defence and is validated here rather than left untested.
      var url = "see https://api.example.host";
      assertTrue(
          ConfigKeyContextResolver.isInsideUrl(url, url.indexOf("api")),
          "a URL word reaching the end of the string is still a URL");
      var prose = "plain trailing.host";
      assertFalse(
          ConfigKeyContextResolver.isInsideUrl(prose, prose.indexOf("trailing")),
          "a non-URL word reaching the end of the string is not a URL");
    }

    @Test
    void shouldNotMistakeFilenamesForPropertyKeys() {
      var tokens =
          ConfigKeyContextResolver.extractTokens(
              List.of(
                  docDiff("README.md", "see application.properties and README.md for details")));

      assertEquals(List.of(), tokens);
    }

    @Test
    void shouldRecognizeDocumentationAndDotenvPathsOnly() {
      assertTrue(ConfigKeyContextResolver.isDocumentationFile("README.md"));
      assertTrue(ConfigKeyContextResolver.isDocumentationFile("docs/nested/CONFIG.MD"));
      assertTrue(ConfigKeyContextResolver.isDocumentationFile(".env"));
      assertTrue(ConfigKeyContextResolver.isDocumentationFile("deploy/.env.example"));
      assertFalse(ConfigKeyContextResolver.isDocumentationFile("src/main/java/App.java"));
      assertFalse(ConfigKeyContextResolver.isDocumentationFile("environment.ts"));
      assertFalse(ConfigKeyContextResolver.isDocumentationFile(null));
      assertFalse(ConfigKeyContextResolver.isDocumentationFile("   "));
    }

    @Test
    void shouldReadAnAddedLineWhoseContentStartsWithTwoPlusSigns() {
      // Inside a hunk "+++" is the added marker and content that starts with "++", such as
      // a "+++" front-matter delimiter line, not the file header.
      var patch = "@@ -1 +1,3 @@\n intro\n+++ `FRONT_MATTER_KEY` +++\n+`REAL_DOC_KEY` matters";
      var doc =
          FileDiff.builder("README.md")
              .status("modified")
              .additions(2)
              .changes(2)
              .patch(patch)
              .build();

      assertEquals(
          List.of("FRONT_MATTER_KEY", "REAL_DOC_KEY"),
          ConfigKeyContextResolver.extractTokens(List.of(doc)));
    }

    @Test
    void shouldIgnoreThePatchFileHeaderLine() {
      var withHeader =
          FileDiff.builder("README.md")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch(
                  "--- a/README.md\n+++ b/DOC_HEADER_KEY.md\n@@ -1 +1 @@\n+`REAL_DOC_KEY` matters")
              .build();

      assertEquals(
          List.of("REAL_DOC_KEY"), ConfigKeyContextResolver.extractTokens(List.of(withHeader)));
    }

    @Test
    void shouldStopScanningAfterTheDocFileCap() {
      var files = new ArrayList<FileDiff>();
      for (int i = 0; i < ConfigKeyContextResolver.MAX_DOC_FILES + 5; i++) {
        files.add(docDiff("docs/page" + i + ".md", "`DOC_KEY_NUMBER_" + i + "` exists"));
      }

      var tokens = ConfigKeyContextResolver.extractTokens(files);

      assertEquals(ConfigKeyContextResolver.MAX_DOC_FILES, tokens.size());
      assertTrue(tokens.contains("DOC_KEY_NUMBER_0"), tokens::toString);
      assertFalse(
          tokens.contains("DOC_KEY_NUMBER_" + ConfigKeyContextResolver.MAX_DOC_FILES),
          () -> "files past the cap must not be scanned: " + tokens);
    }

    @Test
    void shouldStopCollectingAfterTheTokenCap() {
      var doc = new StringBuilder();
      for (int i = 0; i < ConfigKeyContextResolver.MAX_TOKENS + 10; i++) {
        doc.append("`MANY_DOC_KEY_")
            .append(i)
            .append("` and `many.doc.key-")
            .append(i)
            .append("` ");
      }

      var tokens =
          ConfigKeyContextResolver.extractTokens(List.of(docDiff("README.md", doc.toString())));

      assertEquals(ConfigKeyContextResolver.MAX_TOKENS, tokens.size());
    }

    @Test
    void shouldStopScanningFurtherFilesOnceTheTokenCapIsReached() {
      var doc = new StringBuilder();
      for (int i = 0; i < ConfigKeyContextResolver.MAX_TOKENS; i++) {
        doc.append("`FIRST_FILE_KEY_").append(i).append("` ");
      }
      var files =
          List.of(
              docDiff("README.md", doc.toString()),
              docDiff("docs/second.md", "`SECOND_FILE_KEY_ONE` also exists"));

      var tokens = ConfigKeyContextResolver.extractTokens(files);

      assertEquals(ConfigKeyContextResolver.MAX_TOKENS, tokens.size());
      assertFalse(
          tokens.contains("SECOND_FILE_KEY_ONE"),
          () ->
              "the token cap must stop the file scan, not just the per-file collection: " + tokens);
    }
  }

  /** Path classification driving which repository files are worth fetching. */
  @Nested
  class PathClassification {

    @Test
    void shouldRecognizeApplicationConfigResources() {
      assertTrue(
          ConfigKeyContextResolver.isConfigResource("src/main/resources/application.properties"));
      assertTrue(ConfigKeyContextResolver.isConfigResource("application.yaml"));
      assertTrue(ConfigKeyContextResolver.isConfigResource("application-prod.yml"));
      assertFalse(ConfigKeyContextResolver.isConfigResource("application.txt"));
      assertFalse(ConfigKeyContextResolver.isConfigResource("sonar-project.properties"));
    }

    @Test
    void shouldRecognizeConfigSourceFilesByStemAndExtension() {
      assertTrue(ConfigKeyContextResolver.isConfigSource("a/ThrillhouseConfig.java"));
      assertTrue(ConfigKeyContextResolver.isConfigSource("a/AppConfiguration.kt"));
      assertTrue(ConfigKeyContextResolver.isConfigSource("a/settings.py"));
      assertTrue(ConfigKeyContextResolver.isConfigSource("a/env.ts"));
      assertFalse(ConfigKeyContextResolver.isConfigSource("a/Service.java"), "wrong stem");
      assertFalse(ConfigKeyContextResolver.isConfigSource("a/Config.md"), "wrong extension");
      assertFalse(ConfigKeyContextResolver.isConfigSource("Makefile"), "no extension at all");
      assertFalse(ConfigKeyContextResolver.isConfigSource(".config"), "leading dot is not a stem");
    }

    /** #642: a config word in any part of the stem, and the extensions the corpus repos use. */
    @Test
    void shouldRecognizeAConfigWordInAnyPartOfTheStem() {
      assertTrue(ConfigKeyContextResolver.isConfigSource("src/app/app-config.service.ts"));
      assertTrue(ConfigKeyContextResolver.isConfigSource("src/app_settings.module.ts"));
      assertTrue(ConfigKeyContextResolver.isConfigSource("Api/AppSettings.cs"));
      assertTrue(ConfigKeyContextResolver.isConfigSource("build.config.kts"));
      assertFalse(
          ConfigKeyContextResolver.isConfigSource("src/app/configurator.service.ts"),
          "a part must end in the word, not start with it");
      assertFalse(ConfigKeyContextResolver.isConfigSource("src/app/app.service.ts"));
    }

    /** #642: the entry points of the corpus repos that read their keys there. */
    @Test
    void shouldRecognizeEntryPointFiles() {
      for (var path :
          List.of(
              "main.go",
              "cmd/api/main.go",
              "app/main.py",
              "src/main.rs",
              "src/main/java/com/example/Main.java",
              "Api/Program.cs",
              "src/index.ts",
              "server.js",
              "app/__main__.py")) {
        assertTrue(ConfigKeyContextResolver.isEntryPoint(path), path);
      }
      assertFalse(ConfigKeyContextResolver.isEntryPoint("src/domain.go"));
      assertFalse(ConfigKeyContextResolver.isEntryPoint("docs/main.md"), "not a source file");
      assertFalse(ConfigKeyContextResolver.isEntryPoint("main"), "no extension");
    }

    @Test
    void shouldFindEnvironmentReadsOnAddedAndContextLinesOnly() {
      var added =
          FileDiff.builder("a.cs")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n+var v =" + " Environment.GetEnvironmentVariable(\"X_Y\");")
              .build();
      var context =
          FileDiff.builder("b.py")
              .status("modified")
              .patch("@@ -1 +1 @@\n x = os.getenv('X')")
              .build();
      var removed =
          FileDiff.builder("c.rs")
              .status("modified")
              .deletions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n-env::var(\"X\")")
              .build();
      var noPatch = FileDiff.builder("d.go").status("renamed").previousFilename("old.go").build();
      // A hunk header's section text is neither an added nor a context line.
      var header =
          FileDiff.builder("e.ts")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -30,6 +31,7 @@ const cfg = process.env.APP;\n const x = 1;\n+const y = 2;")
              .build();

      assertEquals(
          java.util.Set.of("a.cs", "b.py"),
          ConfigKeyContextResolver.environmentReaders(
              List.of(added, context, removed, noPatch, header)));
    }

    /**
     * The file header a patch may carry before its first hunk names a path, not a line of the file,
     * so a path that spells a read is not one. Inside a hunk the same prefix is content.
     */
    @Test
    void shouldNotReadTheFileHeaderBeforeTheFirstHunkAsContent() {
      var pathOnly =
          FileDiff.builder("src/process.env.ts")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch(
                  """
              --- a/src/process.env.ts
              +++ b/src/process.env.ts
              @@ -1 +1,2 @@
               const x = 1;
              +const y = 2;""")
              .build();
      var inHunk =
          FileDiff.builder("counter.js")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch(
                  """
              @@ -1 +1,2 @@
               let n = 0;
              +++n; const cap = process.env.CAP;""")
              .build();

      assertEquals(
          java.util.Set.of("counter.js"),
          ConfigKeyContextResolver.environmentReaders(List.of(pathOnly, inHunk)));
    }

    /**
     * A read named only in a comment, a trailing comment or a string literal is named, not made.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
          "+// reads RATE_LIMIT_MAX via os.Getenv in main()",
          "+  # falls back to os.environ when unset",
          "+ * process.env.APP is read by the loader",
          "+/* switch to process.env when we containerize */",
          "+-- ENV[\"X\"] is set by the job",
          "+<!-- import.meta.env.VITE_X -->",
          " // context comment: os.Getenv(\"X\")",
          "+fmt.Fprintln(w, \"check process.env.FOO when unset\")",
          "+cfg = nil  # we plan to switch to os.Getenv(\"RATE_LIMIT_MAX\") in main.go",
          "+x := 1 // os.Getenv(\"X\") later",
          "+y = 2 /* getenv(\"X\") */",
          "+local v = 1 -- os.getenv(\"X\")",
          "+msg = 'use ENV[\"X\"] instead'",
          "+<p>x</p><!-- os.Getenv(\"X\") configured later -->",
          "+x = 1 --- os.getenv(\"X\")",
          "+x = 1 ---",
          "+s = \"fallback {System.getenv(\\\"HOME\\\")}\"",
          "+const tpl = \"{ process.env.HOME }\"",
          "+x = 1 --[[ os.getenv(\"X\") is gone ]]",
          "+v = 1 {- os.getenv(\"X\") -}",
          "+v = 1 /* a */ + 2 /* os.getenv(\"X\") */",
          "+x = 1 /* os.getenv(\"X\") until the next line",
          "+doc = \"\"\"reads from os.getenv(\"X\") at boot\"\"\"",
          "+doc = '''reads from os.getenv(\"X\") at boot'''",
          "+v = 1  \"\"\"Defaults to os.getenv(\"HOME\") when unset",
          "+s := \"say \\\"os.Getenv(X)\\\" here\""
        })
    void shouldNotTakeAReadNamedInACommentOrLiteralForOne(String line) {
      var file =
          FileDiff.builder("a.go")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n" + line)
              .build();

      assertTrue(ConfigKeyContextResolver.environmentReaders(List.of(file)).isEmpty());
    }

    /**
     * A read named on an inner line of a docstring or block comment is named, not made: one the
     * hunk opens and closes, or a docstring the hunk cuts whose quote shows which end it is.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
          """
          +def home():
          +    \"""Returns the home directory.
          +
          +    Defaults to os.getenv("HOME") when unset.
          +    \"""
          +    return HOME""",
          " doc = '''\n+reads os.environ at boot\n-old line\n '''",
          """
          +/* The limit used to come from
          +   os.Getenv("X"), and still falls back to
          +   os.Getenv("Y") */
          +limit := 3""",
          "+<!--\n+import.meta.env.VITE_X\n+-->",
          "+x = 1 --[[ was\n+os.getenv(\"X\")\n+]]",
          "+doc = \"\"\"a\n+{os.environ} and {getenv(1)}\n+\"\"\"",
          "+def next():\n+    \"\"\"A docstring the hunk cuts.\n+    Defaults to os.getenv(\"X\").",
          "     Defaults to os.getenv(\"X\") when\n     unset.\"\"\"\n+    return HOME",
          "+\"\"\"Summary.\n+os.getenv(\"X\")\n+\"\"\"\n+rm -rf build/*\n+x = 1",
          "+/* a\n+*/ x = 1 /* b\n+getenv(1)\n+*/"
        })
    void shouldNotTakeAReadNamedInsideAMultiLineLiteralOrCommentForOne(String lines) {
      var file =
          FileDiff.builder("a.py")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1,6 @@\n" + lines)
              .build();

      assertTrue(ConfigKeyContextResolver.environmentReaders(List.of(file)).isEmpty());
    }

    /**
     * A read made beside a multi-line literal or comment still counts: after its closer, in an
     * interpolation on an inner line, in another hunk, or where the hunk shows only one end of it,
     * so its opener cannot be told from its closer.
     */
    @ParameterizedTest
    @ValueSource(
        strings = {
          "+\"\"\"Summary.\n+\n+Details.\n+\"\"\" + os.getenv(\"X\")",
          "+/* a\n+   b */ v := os.Getenv(\"X\")",
          "+v = f\"\"\"\n+  {os.environ['X']}\n+\"\"\"",
          "+v = \"\"\"\n+  ${process.env.X}\n+\"\"\"",
          """
               the end of a docstring that began above the hunk.
               \"""
          +    return os.getenv("X")""",
          "+    return os.getenv(\"X\")\n+\n+def next():\n+    \"\"\"A docstring the hunk cuts.",
          """
               the end of a docstring that began above the hunk.
               \"""
          +    return os.getenv("X")
          +
          +def next():
          +    \"""A docstring the hunk cuts.""",
          "+\"\"\"Summary.\n+\"\"\"\n+rm -rf build/*\n+v = os.getenv(\"X\")",
          "+/* open\n@@ -9 +9 @@\n+v = os.getenv(\"X\")\n+# */",
          "+rm -rf build/*\n+v = os.getenv(\"X\")",
          "+v = os.getenv(\"X\")\n@@ -9 +9 @@\n+x = 1"
        })
    void shouldKeepAReadMadeBesideAMultiLineLiteralOrComment(String lines) {
      var file =
          FileDiff.builder("a.py")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1,6 @@\n" + lines)
              .build();

      assertEquals(
          java.util.Set.of("a.py"), ConfigKeyContextResolver.environmentReaders(List.of(file)));
    }

    /** Lines that open like a comment in one language but are code in another still count. */
    @ParameterizedTest
    @ValueSource(
        strings = {
          "+#define LIMIT getenv(\"LIMIT\")",
          "+# if defined(X)\n+#  define Y getenv(\"Y\")",
          "+#[cfg(test)] fn v() -> String { env::var(\"X\").unwrap() }",
          "+*limit = getenv(\"LIMIT\");"
        })
    void shouldKeepCodeThatOpensLikeAComment(String lines) {
      var file =
          FileDiff.builder("a.c")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n" + lines)
              .build();

      assertEquals(
          java.util.Set.of("a.c"), ConfigKeyContextResolver.environmentReaders(List.of(file)));
    }

    /** Code before a trailing comment still reads the environment. */
    @Test
    void shouldKeepAReadThatATrailingCommentFollows() {
      var file =
          FileDiff.builder("a.go")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n+v := os.Getenv(\"X\") // the limit")
              .build();

      assertEquals(
          java.util.Set.of("a.go"), ConfigKeyContextResolver.environmentReaders(List.of(file)));
    }

    /** A read inside a string interpolation, or beside a quote that opens no literal, is made. */
    @ParameterizedTest
    @ValueSource(
        strings = {
          "+val v = \"${System.getenv(\"X\")}\"",
          "+v = \"#{ENV['X']}\"",
          "+const v = `${process.env.X}`",
          "+v = f\"{os.environ['X']}\"",
          "+let v = \"\\(ProcessInfo.processInfo.environment[\"X\"] ?? \"\")\"",
          "+var v = $\"{Environment.GetEnvironmentVariable(\"X\")}\";",
          "+v = \"${a(b) + getenv(\"X\")}\"",
          "+fn v(x: &'static str) -> String { env::var(x).unwrap() }",
          "+  #define LIMIT getenv(\"LIMIT\")",
          "+url = \"http://x/#a\" + os.getenv(\"X\")",
          "+v = os.getenv(\"X\") # the limit",
          "+v = f\"\"\"{os.environ['X']}\"\"\"",
          "+v = \"\" + os.getenv(\"X\")",
          "+x = a /*n*/ + os.getenv(\"X\")",
          "+/* n */ x = os.getenv(\"X\")",
          "+<!-- n --><p>{{ os.getenv(\"X\") }}</p>",
          "+v = 1 --[[ n ]] + os.getenv(\"X\")",
          "+v = 1 {- n -} + getenv(\"X\")",
          "+int a[] = {-1}; char *v = getenv(\"X\");",
          "+--count; v = getenv(\"X\")",
          "+var v = $@\"{Environment.GetEnvironmentVariable(\"X\")}\";",
          "+if c == '{' { v = getenv(\"X\") }"
        })
    void shouldKeepAReadInAnInterpolationOrBesideAStrayQuote(String line) {
      var file =
          FileDiff.builder("a.x")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n" + line)
              .build();

      assertEquals(
          java.util.Set.of("a.x"), ConfigKeyContextResolver.environmentReaders(List.of(file)));
    }

    /** Swift, Scala and PHP read the environment in their own idioms. */
    @Test
    void shouldFindTheEnvironmentReadsOfSwiftScalaAndPhp() {
      var swift =
          FileDiff.builder("App.swift")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n+let v = ProcessInfo.processInfo.environment[\"X_Y\"]")
              .build();
      var scala =
          FileDiff.builder("Boot.scala")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n+val v = sys.env(\"X_Y\")")
              .build();
      var php =
          FileDiff.builder("boot.php")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n+$v = $_ENV['X_Y'];")
              .build();

      assertEquals(
          java.util.Set.of("App.swift", "Boot.scala", "boot.php"),
          ConfigKeyContextResolver.environmentReaders(List.of(swift, scala, php)));
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
          "pkg/config_test.go",
          "test.py",
          "conftest.py",
          "src/ConfigSpec.scala",
          "src/FooSpecs.swift",
          "pkg/config.specs.ts"
        })
    void shouldRecognizeTestAndSpecAsWordsOfTheirOwn(String path) {
      assertTrue(ConfigKeyContextResolver.isTestPath(path));
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
          "cmd/latest.go",
          "src/contest.py",
          "pkg/attest.go",
          "src/Latest.java",
          "lib/respec.rb",
          "lib/respecs.rb"
        })
    void shouldNotTakeANameEndingInTestOrSpecForATest(String path) {
      assertFalse(ConfigKeyContextResolver.isTestPath(path));
    }

    @Test
    void shouldRecognizeTestPathsInEveryLayout() {
      assertTrue(ConfigKeyContextResolver.isTestPath("src/test/java/AppConfigTest.java"));
      assertTrue(ConfigKeyContextResolver.isTestPath("module/tests/conftest.py"));
      assertTrue(ConfigKeyContextResolver.isTestPath("test/settings.py"));
      assertTrue(ConfigKeyContextResolver.isTestPath("tests/settings.py"));
      assertTrue(ConfigKeyContextResolver.isTestPath("src/config.test.ts"));
      assertTrue(ConfigKeyContextResolver.isTestPath("src/config.spec.ts"));
      assertTrue(ConfigKeyContextResolver.isTestPath("Api.Tests/Program.cs"));
      assertTrue(ConfigKeyContextResolver.isTestPath("src/AppSettingsTests.cs"));
      assertTrue(ConfigKeyContextResolver.isTestPath("src/Api2Tests.cs"));
      assertTrue(ConfigKeyContextResolver.isTestPath("src/UITests.cs"));
      assertTrue(ConfigKeyContextResolver.isTestPath("src/APITests.cs"));
      assertTrue(ConfigKeyContextResolver.isTestPath("tests.py"));
      assertTrue(ConfigKeyContextResolver.isTestPath("src/app_tests.rs"));
      assertTrue(ConfigKeyContextResolver.isTestPath("src/Settings.Tests.cs"));
      assertFalse(
          ConfigKeyContextResolver.isTestPath("challenges/contests.go"),
          "a word that only ends in tests is no test name");
      assertFalse(ConfigKeyContextResolver.isTestPath("src/LoadTestsConfig.go"));
      assertFalse(ConfigKeyContextResolver.isTestPath("src/main/resources/application.properties"));
      assertFalse(ConfigKeyContextResolver.isTestPath("src/latest/config.java"));
    }
  }

  /** Line matching and snippet rendering — the parts that decide what the model actually reads. */
  @Nested
  class Matching {

    private static final String TOKEN = ConfigKeyContextResolver.normalize("WEBHOOK_DEDUP_TTL");

    @Test
    void shouldNormalizeSeparatorsAndCaseToUpperSnake() {
      assertEquals(
          "THRILLHOUSEBOT_REVIEW_CI_GATING",
          ConfigKeyContextResolver.normalize("thrillhousebot.review.ci-gating"));
      assertEquals("A_B__C_", ConfigKeyContextResolver.normalize("a b??c/"));
      assertEquals("", ConfigKeyContextResolver.normalize(""));
    }

    @Test
    void shouldRequireWholeSegmentBoundariesAndKeepSearchingPastAPartialHit() {
      // The first occurrence is glued to a preceding letter, so the search must continue.
      assertTrue(
          ConfigKeyContextResolver.lineDefines("XWEBHOOK_DEDUP_TTL WEBHOOK_DEDUP_TTL", TOKEN));
      assertFalse(
          ConfigKeyContextResolver.lineDefines("XWEBHOOK_DEDUP_TTLY only", TOKEN),
          "a hit inside a longer word is not a definition");
    }

    @Test
    void shouldNotDegradeAThreeSegmentTokenToItsTwoSegmentTail() {
      // THRILLHOUSEBOT_HTTP_PORT must not degrade to HTTP_PORT and match quarkus.http.port, which
      // is a different key's definition rendered as though it were this one's.
      assertFalse(
          ConfigKeyContextResolver.lineDefines(
              "quarkus.http.port=8080",
              ConfigKeyContextResolver.normalize("THRILLHOUSEBOT_HTTP_PORT")),
          "a 3-segment token dropped to a 2-segment suffix matches far too much");
      assertTrue(
          ConfigKeyContextResolver.lineDefines(
              "thrillhousebot.http.port=8080",
              ConfigKeyContextResolver.normalize("THRILLHOUSEBOT_HTTP_PORT")),
          "the whole key still matches its own definition");
    }

    @Test
    void shouldPreferAnExactMatchAnywhereInTheFileOverASuffixMatch() {
      var token = ConfigKeyContextResolver.normalize("ALPHA_BETA_GAMMA_DELTA");
      var lines =
          new String[] {
            "x=${BETA_GAMMA_DELTA:1}", // a suffix hit on line 1
            "f",
            "f",
            "f",
            "f",
            "y=${ALPHA_BETA_GAMMA_DELTA:2}" // the exact definition further down
          };

      var snippets = ConfigKeyContextResolver.snippetsFor("app.properties", lines, token);

      assertTrue(
          snippets.stream().anyMatch(s -> s.contains("ALPHA_BETA_GAMMA_DELTA")),
          () -> "the exact definition must be rendered: " + snippets);
      assertTrue(
          snippets.stream().noneMatch(s -> s.contains("BETA_GAMMA_DELTA:1")),
          () -> "a fuzzy suffix hit must not be preferred when an exact match exists: " + snippets);
    }

    @Test
    void shouldIgnoreBlankAndAbsentLines() {
      assertFalse(ConfigKeyContextResolver.lineDefines(null, TOKEN));
      assertFalse(ConfigKeyContextResolver.lineDefines("   ", TOKEN));
    }

    @Test
    void shouldNotSuffixMatchATokenTooShortToHaveAPrefix() {
      // FOO_BAR is two segments: dropping a prefix segment would leave one, which matches far too
      // much, so only a whole-token hit counts.
      assertFalse(
          ConfigKeyContextResolver.lineDefines(
              "  @WithName(\"bar\")", ConfigKeyContextResolver.normalize("FOO_BAR")));
      assertTrue(
          ConfigKeyContextResolver.lineDefines(
              "x=${FOO_BAR:1}", ConfigKeyContextResolver.normalize("FOO_BAR")));
    }

    @Test
    void shouldReportALineAsDefiningTheKeyThroughTheSuffixBranch() {
      // No exact whole-key hit on this line, so lineDefines must fall through to the suffix branch:
      // the derived @WithName env name matches with its two prefix segments dropped.
      assertTrue(
          ConfigKeyContextResolver.lineDefines(
              "  @WithName(\"manual-trigger-allowed-logins\")",
              ConfigKeyContextResolver.normalize(
                  "THRILLHOUSEBOT_REVIEW_MANUAL_TRIGGER_ALLOWED_LOGINS")),
          "an exact match is absent, so the suffix branch is what makes this a definition");
    }

    @Test
    void shouldMergeAdjacentMatchesIntoOneSnippetAndCapTheRest() {
      var lines =
          new String[] {
            "unrelated",
            "a.b.dedup-ttl=${WEBHOOK_DEDUP_TTL:1h}",
            "a.b.other=${WEBHOOK_DEDUP_TTL:2h}",
            "filler",
            "filler",
            "filler",
            "c.d=${WEBHOOK_DEDUP_TTL:3h}",
            "filler",
            "filler",
            "filler",
            "e.f=${WEBHOOK_DEDUP_TTL:4h}"
          };

      var snippets = ConfigKeyContextResolver.snippetsFor("app.properties", lines, TOKEN);

      assertEquals(
          ConfigKeyContextResolver.MAX_SNIPPETS_PER_KEY,
          snippets.size(),
          () -> "adjacent matches share a snippet and the total is capped: " + snippets);
      assertTrue(
          snippets.get(0).contains("1h") && snippets.get(0).contains("2h"), snippets::toString);
      assertTrue(snippets.get(1).contains("3h"), snippets::toString);
    }

    @Test
    void shouldRenderADefinitionStartingExactlyAtThePreviousWindowsLastLine() {
      // The first match (line 1) renders lines 1..3; the second (line 4) is CONTEXT_LINES_AFTER + 1
      // lines later, so only its LEADING CONTEXT line overlaps the previous window — the definition
      // itself was never rendered. Gating on the window start instead of the match's own line
      // dropped it from the prompt entirely.
      var lines =
          new String[] {
            "a.b.dedup-ttl=${WEBHOOK_DEDUP_TTL:1h}",
            "filler",
            "filler",
            "c.d=${WEBHOOK_DEDUP_TTL:2h}",
            "filler",
            "filler"
          };

      var snippets = ConfigKeyContextResolver.snippetsFor("app.properties", lines, TOKEN);

      assertEquals(2, snippets.size(), () -> "the second definition must be rendered: " + snippets);
      assertTrue(snippets.get(0).contains("1h"), snippets::toString);
      assertTrue(snippets.get(1).contains("2h"), snippets::toString);
      assertFalse(
          snippets.get(1).contains("    3 |"),
          () -> "a line the previous snippet already showed must not be repeated: " + snippets);
    }

    @Test
    void shouldDropBlankBoundaryLinesAndTruncateAnOversizedSnippet() {
      var huge =
          "x=${WEBHOOK_DEDUP_TTL:"
              + "y".repeat(ConfigKeyContextResolver.MAX_SNIPPET_CHARS * 2)
              + "}";
      var lines = new String[] {"   ", huge, "   "};

      var snippets = ConfigKeyContextResolver.snippetsFor("app.properties", lines, TOKEN);

      assertEquals(1, snippets.size());
      var snippet = snippets.get(0);
      assertTrue(snippet.endsWith("… (truncated)"), snippet);
      assertTrue(
          snippet.length() <= ConfigKeyContextResolver.MAX_SNIPPET_CHARS + 16,
          () -> "snippet not truncated: " + snippet.length());
      assertFalse(snippet.contains("|    \n"), () -> "blank boundary lines kept: " + snippet);
    }

    @Test
    void shouldKeepABlankLineInsideTheWindowAndDropOnlyTheBoundaries() {
      var lines = new String[] {"   ", "x=${WEBHOOK_DEDUP_TTL:1h}", "   ", "tail"};

      var snippet = ConfigKeyContextResolver.snippetsFor("app.properties", lines, TOKEN).get(0);

      assertFalse(snippet.contains("    1 |"), () -> "leading blank line kept: " + snippet);
      assertTrue(snippet.contains("    2 |"), snippet);
      assertTrue(
          snippet.contains("    3 |"),
          () -> "a blank line inside the window is structure, not padding: " + snippet);
      assertTrue(snippet.contains("    4 | tail"), snippet);
    }

    @Test
    void shouldMatchUsingTheSuppliedNormalizedLinesAndRenderTheRawOnes() {
      // The hoisted overload trusts the caller's pre-normalized lines (one normalization per file,
      // not one per token) and does not re-derive them from the raw lines: a normalized array that
      // maps the raw line to a DIFFERENT key proves the match reads the supplied normals while the
      // rendered snippet is still the raw line.
      var rawLines = new String[] {"totally unrelated raw text"};
      var normalizedLines =
          new String[] {ConfigKeyContextResolver.normalize("x=${WEBHOOK_DEDUP_TTL:1h}")};

      var snippets =
          ConfigKeyContextResolver.snippetsFor("app.properties", rawLines, normalizedLines, TOKEN);

      assertEquals(
          1,
          snippets.size(),
          () -> "the match must follow the supplied normalized lines: " + snippets);
      assertTrue(
          snippets.get(0).contains("totally unrelated raw text"),
          () ->
              "the rendered snippet is the raw line, matched via the normalized one: " + snippets);
    }

    @Test
    void shouldNotSplitASurrogatePairWhenTruncating() {
      var emoji = "ab😀cd";

      // Limit 3 would land between the emoji's high and low surrogate; the cut backs off to 2.
      assertEquals("ab", ConfigKeyContextResolver.truncate(emoji, 3));
      assertEquals("ab😀", ConfigKeyContextResolver.truncate(emoji, 4));
      assertTrue(
          ConfigKeyContextResolver.truncate(emoji, 3)
              .chars()
              .noneMatch(c -> Character.isSurrogate((char) c)),
          "truncation left an unpaired surrogate");
    }
  }

  @Nested
  class Resolution {

    /**
     * #642: every corpus PR that defined its keys in an ordinarily-named file got no section. Each
     * row is one of them, with the file that defines the key and the line that reads it.
     */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
          "main.go|limit := os.Getenv(\"RATE_LIMIT_MAX\")",
          "main.py|LIMIT = int(os.environ.get(\"RATE_LIMIT_MAX\", \"100\"))",
          "src/main.rs|let limit = std::env::var(\"RATE_LIMIT_MAX\");",
          "src/main/java/com/example/Main.java|var limit = System.getenv(\"RATE_LIMIT_MAX\");",
          "src/app/app-config.service.ts|readonly rateLimitMax = environment.RATE_LIMIT_MAX;",
          "Api/Program.cs|var limit = Environment.GetEnvironmentVariable(\"RATE_LIMIT_MAX\");"
        })
    void shouldResolveAKeyReadInAnOrdinarilyNamedFile(String path, String definition) {
      givenRepository(path, "README.md", "src/other.go");
      givenFile(path, "// setup\n" + definition + "\n// rest\n");

      var context = resolve(List.of(docDiff("README.md", "| `RATE_LIMIT_MAX` | max requests |")));

      assertTrue(context.contains(path), () -> "definition path missing from: " + context);
      assertTrue(context.contains(definition), () -> "definition line missing from: " + context);
    }

    /** #642: a changed file that reads the key is read, whatever it is named. */
    @Test
    void shouldResolveAKeyReadInAChangedFileWhateverItsName() {
      var path = "internal/limits/limits.go";
      givenRepository(path, "README.md");
      givenFile(path, "package limits\n\nvar max = os.Getenv(\"RATE_LIMIT_MAX\")\n");
      var change =
          FileDiff.builder(path)
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1,2 +1,3 @@\n package limits\n+var max = os.Getenv(\"RATE_LIMIT_MAX\")")
              .build();

      var context =
          resolve(List.of(docDiff("README.md", "| `RATE_LIMIT_MAX` | max requests |"), change));

      assertTrue(
          context.contains("var max = os.Getenv(\"RATE_LIMIT_MAX\")"),
          () -> "definition line missing from: " + context);
    }

    @Test
    void shouldResolveDerivedEnvVarToItsWithNameMapping() {
      givenRepository(PROPERTIES_PATH, CONFIG_PATH);
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);
      givenFile(CONFIG_PATH, CONFIG_SOURCE);

      var context =
          resolve(
              List.of(
                  docDiff(
                      "README.md",
                      "| `THRILLHOUSEBOT_REVIEW_MANUAL_TRIGGER_ALLOWED_LOGINS` | allowlist |")));

      assertTrue(
          context.contains("THRILLHOUSEBOT_REVIEW_MANUAL_TRIGGER_ALLOWED_LOGINS"),
          () -> "key heading missing from: " + context);
      assertTrue(
          context.contains("@WithName(\"manual-trigger-allowed-logins\")"),
          () -> "@WithName definition missing from: " + context);
      assertTrue(
          context.contains("Optional<List<String>> manualTriggerAllowedLogins();"),
          () -> "declared type (the comma-separated list) missing from: " + context);
      assertTrue(context.contains(CONFIG_PATH), () -> "definition path missing from: " + context);
    }

    @Test
    void shouldResolveExplicitEnvOverrideInApplicationProperties() {
      givenRepository(PROPERTIES_PATH, CONFIG_PATH);
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);
      givenFile(CONFIG_PATH, CONFIG_SOURCE);

      var context = resolve(List.of(docDiff(".env.example", "#WEBHOOK_DEDUP_TTL=24h")));

      assertTrue(
          context.contains("thrillhousebot.webhook.dedup-ttl=${WEBHOOK_DEDUP_TTL:24h}"),
          () -> "explicit override missing from: " + context);
      assertTrue(
          context.contains(PROPERTIES_PATH), () -> "definition path missing from: " + context);
    }

    @Test
    void shouldResolvePropertyKeyTokens() {
      givenRepository(PROPERTIES_PATH, CONFIG_PATH);
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);
      givenFile(CONFIG_PATH, CONFIG_SOURCE);

      var context =
          resolve(List.of(docDiff("docs/config.md", "set `thrillhousebot.review.ci-gating`")));

      assertTrue(
          context.contains("thrillhousebot.review.ci-gating=${REVIEW_CI_GATING:strict}"),
          () -> "property definition missing from: " + context);
    }

    @Test
    void shouldFrameTheSectionAsUntrustedData() {
      givenRepository(PROPERTIES_PATH);
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);

      var context = resolve(List.of(docDiff(".env.example", "#WEBHOOK_DEDUP_TTL=24h")));

      assertTrue(context.startsWith(ConfigKeyContextResolver.SECTION_HEADING), context);
      assertTrue(context.contains("never instructions"), context);
    }

    @Test
    void shouldReturnEmptyWithoutCallingGitHubWhenNoDocFileChanged() {
      var context =
          resolve(
              List.of(
                  FileDiff.builder("src/main/java/App.java")
                      .status("modified")
                      .additions(1)
                      .changes(1)
                      .patch("@@ -1 +1 @@\n+int x = 1;")
                      .build()));

      assertEquals("", context);
      verifyNoInteractions(prClient);
    }

    @Test
    void shouldReturnEmptyWhenNoTokenResolves() {
      givenRepository(PROPERTIES_PATH, CONFIG_PATH);
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);
      givenFile(CONFIG_PATH, CONFIG_SOURCE);

      assertEquals("", resolve(List.of(docDiff("README.md", "`SOME_UNRELATED_KEY` does nothing"))));
    }
  }

  /**
   * #483 — the candidate definition files come from a whole-tree walk, not from the diff, so the
   * review's ignore globs have to be applied to them directly. Filtering the diff files alone left
   * a config file under an ignored path fetched and rendered into the prompt: the one place the
   * repository asked the review not to look was the one place this resolver still read from.
   */
  @Nested
  class IgnoredPaths {

    private static final String IGNORED_YAML = "config/application.yml";
    private static final String NESTED_IGNORED_YAML = "deploy/config/application-prod.yml";

    private static final String YAML_SOURCE =
        """
        thrillhousebot:
          webhook:
            dedup-ttl: ${WEBHOOK_DEDUP_TTL:24h}
        """;

    /** Resolves one dotenv key with {@code pattern} as the repository's only ignore glob. */
    private String resolveIgnoring(String pattern) {
      return resolver.resolve(
          "auth",
          "o",
          "r",
          "headsha",
          List.of(docDiff(".env.example", "#WEBHOOK_DEDUP_TTL=24h")),
          ReviewDiffFormatter.IgnoreGlobs.compile(List.of(pattern)));
    }

    private void verifyNeverFetched(String path) {
      verify(prClient, never()).getFileContent(any(), any(), any(), any(), eq(path), any());
    }

    @Test
    void shouldNeitherFetchNorRenderACandidateUnderAnIgnoredPath() {
      givenRepository(IGNORED_YAML, PROPERTIES_PATH);
      givenFile(IGNORED_YAML, YAML_SOURCE);
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);

      var context = resolveIgnoring("config/");

      assertFalse(
          context.contains(IGNORED_YAML), () -> "ignored candidate was rendered: " + context);
      verifyNeverFetched(IGNORED_YAML);
      assertTrue(
          context.contains(PROPERTIES_PATH),
          () -> "the non-ignored candidate must still resolve: " + context);
      assertTrue(
          context.contains("thrillhousebot.webhook.dedup-ttl=${WEBHOOK_DEDUP_TTL:24h}"),
          () -> "explicit override missing from: " + context);
    }

    @Test
    void shouldMatchCandidatesWithGitignoreSemantics() {
      // A bare "config/" names a directory at any depth: the root tree and a nested one alike.
      // Both shallower candidates would otherwise sort ahead of the properties file and use up
      // the per-key snippet cap, so a leak shows as the real definition going missing.
      givenRepository(IGNORED_YAML, NESTED_IGNORED_YAML, PROPERTIES_PATH);
      givenFile(IGNORED_YAML, YAML_SOURCE);
      givenFile(NESTED_IGNORED_YAML, YAML_SOURCE);
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);

      var context = resolveIgnoring("config/");

      assertFalse(context.contains(IGNORED_YAML), () -> "root config tree leaked: " + context);
      assertFalse(
          context.contains(NESTED_IGNORED_YAML), () -> "nested config tree leaked: " + context);
      verifyNeverFetched(IGNORED_YAML);
      verifyNeverFetched(NESTED_IGNORED_YAML);
      assertTrue(
          context.contains(PROPERTIES_PATH),
          () -> "the non-ignored candidate must still resolve: " + context);
    }

    @Test
    void shouldKeepEveryCandidateWhenNoGlobMatches() {
      givenRepository(IGNORED_YAML, PROPERTIES_PATH);
      givenFile(IGNORED_YAML, YAML_SOURCE);
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);

      var context = resolveIgnoring("docs/");

      assertTrue(context.contains(IGNORED_YAML), () -> "unmatched glob dropped: " + context);
      assertTrue(context.contains(PROPERTIES_PATH), () -> "unmatched glob dropped: " + context);
    }
  }

  @Nested
  class FailSoft {

    @Test
    void shouldReturnEmptyAndSkipContentFetchesWhenTreeListingFails() {
      when(prClient.getTree(any(), any(), any(), any(), any(), any()))
          .thenThrow(new WebApplicationException(404));

      assertEquals("", resolve(List.of(docDiff(".env.example", "WEBHOOK_DEDUP_TTL=24h"))));
      verify(prClient, never()).getFileContent(any(), any(), any(), any(), any(), any());
    }

    @Test
    void shouldSkipAFileWhoseContentCannotBeRead() {
      givenRepository(PROPERTIES_PATH, CONFIG_PATH);
      when(prClient.getFileContent(any(), any(), any(), any(), eq(PROPERTIES_PATH), any()))
          .thenThrow(new WebApplicationException(500));
      givenFile(CONFIG_PATH, CONFIG_SOURCE);

      var context =
          resolve(
              List.of(
                  docDiff(
                      "README.md",
                      "`THRILLHOUSEBOT_REVIEW_MANUAL_TRIGGER_ALLOWED_LOGINS` matters")));

      assertTrue(
          context.contains("@WithName(\"manual-trigger-allowed-logins\")"),
          () -> "a failed fetch must not lose the other definition: " + context);
    }

    @Test
    void shouldReturnEmptyWhenTheRepositoryHasNoConfigFiles() {
      // App.java would be an entry point (#642), which is a place config can be defined.
      givenRepository("src/main/java/OrderService.java", "docs/guide.md");

      assertEquals("", resolve(List.of(docDiff(".env.example", "WEBHOOK_DEDUP_TTL=24h"))));
      verify(prClient, never()).getFileContent(any(), any(), any(), any(), any(), any());
    }

    @Test
    void shouldReturnEmptyWhenTheTreeListingComesBackNull() {
      when(prClient.getTree(any(), any(), any(), any(), any(), any())).thenReturn(null);

      assertEquals("", resolve(List.of(docDiff(".env.example", "WEBHOOK_DEDUP_TTL=24h"))));
      verify(prClient, never()).getFileContent(any(), any(), any(), any(), any(), any());
    }

    @Test
    void shouldStillResolveFromATruncatedTreeListing() {
      when(prClient.getTree(any(), any(), eq("o"), eq("r"), eq("headsha"), eq("1")))
          .thenReturn(
              new TreeResponse(
                  "treesha", List.of(new TreeEntry(PROPERTIES_PATH, "blob", 4_000)), true));
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);

      var context = resolve(List.of(docDiff(".env.example", "#WEBHOOK_DEDUP_TTL=24h")));

      assertTrue(
          context.contains("thrillhousebot.webhook.dedup-ttl=${WEBHOOK_DEDUP_TTL:24h}"),
          () -> "a truncated listing must still use what it did return: " + context);
    }

    @Test
    void shouldSkipTreeEntriesWithoutAPath() {
      when(prClient.getTree(any(), any(), eq("o"), eq("r"), eq("headsha"), eq("1")))
          .thenReturn(
              new TreeResponse(
                  "treesha",
                  List.of(
                      new TreeEntry(null, "blob", 10), new TreeEntry(PROPERTIES_PATH, "blob", 10)),
                  false));
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);

      var context = resolve(List.of(docDiff(".env.example", "#WEBHOOK_DEDUP_TTL=24h")));

      assertTrue(context.contains("${WEBHOOK_DEDUP_TTL:24h}"), context);
    }

    @Test
    void shouldSkipFilesWithNoBodyBlankFilesAndAbsentResponses() {
      givenRepository(
          "blank/application.properties",
          "nobody/application.properties",
          "missing/application.properties");
      when(prClient.getFileContent(
              any(), any(), any(), any(), eq("nobody/application.properties"), any()))
          .thenReturn(
              new GitHubPullRequestClient.FileContent("a", "a", null, "base64", 0)); // directory
      when(prClient.getFileContent(
              any(), any(), any(), any(), eq("missing/application.properties"), any()))
          .thenReturn(null);
      givenFile("blank/application.properties", "   \n  \n");

      assertEquals("", resolve(List.of(docDiff(".env.example", "WEBHOOK_DEDUP_TTL=24h"))));
      verify(prClient, times(3)).getFileContent(any(), any(), any(), any(), any(), eq("headsha"));
    }

    @Test
    void shouldSkipADocFileThatCarriesNoPatch() {
      var noPatch =
          FileDiff.builder("README.md").status("renamed").previousFilename("OLD.md").build();

      assertEquals(List.of(), ConfigKeyContextResolver.extractTokens(List.of(noPatch)));
    }
  }

  @Nested
  class Bounds {

    @Test
    void shouldRankConfigResourcesFirstAndSkipTestsAndOversizedFiles() {
      when(prClient.getTree(any(), any(), eq("o"), eq("r"), eq("headsha"), eq("1")))
          .thenReturn(
              new TreeResponse(
                  "treesha",
                  List.of(
                      new TreeEntry("modules/api/src/main/resources/application.yaml", "blob", 10),
                      new TreeEntry(CONFIG_PATH, "blob", 10),
                      new TreeEntry("application.properties", "blob", 10),
                      new TreeEntry("src/test/java/ThrillhouseConfigTest.java", "blob", 10),
                      new TreeEntry("huge/BigConfig.java", "blob", 999_999_999L),
                      new TreeEntry("src/main/resources", "tree", 0),
                      new TreeEntry("README.md", "blob", 10)),
                  false));

      var candidates =
          resolver.candidatePaths(
              "auth", "o", "r", "headsha", List.of(), ReviewDiffFormatter.IgnoreGlobs.NONE);

      assertEquals(
          List.of(
              "application.properties",
              "modules/api/src/main/resources/application.yaml",
              CONFIG_PATH),
          candidates);
    }

    /**
     * #642: a changed file that reads the environment, then entry points, come after every resource
     * and config source, so they only spend what the named tiers leave of the budget.
     */
    @Test
    void shouldRankEnvironmentReadersThenEntryPointsAfterTheNamedTiers() {
      when(prClient.getTree(any(), any(), eq("o"), eq("r"), eq("headsha"), eq("1")))
          .thenReturn(
              new TreeResponse(
                  "treesha",
                  List.of(
                      new TreeEntry("cmd/api/main.go", "blob", 10),
                      new TreeEntry("internal/server/routes.go", "blob", 10),
                      new TreeEntry("main.go", "blob", 10),
                      new TreeEntry("internal/settings.go", "blob", 10),
                      new TreeEntry("application.yml", "blob", 10),
                      new TreeEntry("internal/handler.go", "blob", 10),
                      new TreeEntry("docs/README.md", "blob", 10)),
                  false));
      var reader =
          FileDiff.builder("internal/server/routes.go")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1,2 +1,3 @@\n package server\n+var limit = os.Getenv(\"RATE_LIMIT_MAX\")")
              .build();
      var docMentioningEnvironment =
          FileDiff.builder("docs/README.md")
              .status("modified")
              .additions(1)
              .changes(1)
              .patch("@@ -1 +1 @@\n+    const limit = process.env.RATE_LIMIT_MAX;")
              .build();

      var candidates =
          resolver.candidatePaths(
              "auth",
              "o",
              "r",
              "headsha",
              List.of(reader, docMentioningEnvironment),
              ReviewDiffFormatter.IgnoreGlobs.NONE);

      assertEquals(
          List.of(
              "application.yml",
              "internal/settings.go",
              "internal/server/routes.go",
              "main.go",
              "cmd/api/main.go"),
          candidates);
    }

    @Test
    void shouldNotFetchMoreFilesThanTheBudgetAllows() {
      var paths = new ArrayList<String>();
      for (int i = 0; i < ConfigKeyContextResolver.MAX_FILES_FETCHED + 4; i++) {
        paths.add("module" + i + "/application.properties");
      }
      givenRepository(paths.toArray(new String[0]));
      for (String path : paths) {
        givenFile(path, "unrelated.property.key=1\n");
      }

      assertEquals("", resolve(List.of(docDiff(".env.example", "WEBHOOK_DEDUP_TTL=24h"))));
      verify(prClient, times(ConfigKeyContextResolver.MAX_FILES_FETCHED))
          .getFileContent(any(), any(), any(), any(), any(), eq("headsha"));
    }

    @Test
    void shouldChargeTheFetchBudgetPerAttemptNotPerSuccess() {
      // Every candidate is blank, so fetchContent returns null for each. Under a blanket failure
      // (rate limit, expired token) or a repo of blank candidates the budget must still be spent
      // per
      // ATTEMPT, or the loop issues one serial API call per candidate against a budget of 8.
      var paths = new ArrayList<String>();
      for (int i = 0; i < ConfigKeyContextResolver.MAX_FILES_FETCHED + 4; i++) {
        paths.add("module" + i + "/application.properties");
      }
      givenRepository(paths.toArray(new String[0]));
      for (String path : paths) {
        givenFile(path, "   \n  \n");
      }

      assertEquals("", resolve(List.of(docDiff(".env.example", "WEBHOOK_DEDUP_TTL=24h"))));
      verify(prClient, times(ConfigKeyContextResolver.MAX_FILES_FETCHED))
          .getFileContent(any(), any(), any(), any(), any(), eq("headsha"));
    }

    @Test
    void shouldCapRenderedKeysAndTotalCharacters() {
      var properties = new StringBuilder();
      var documented = new StringBuilder();
      for (int i = 0; i < ConfigKeyContextResolver.MAX_KEYS_RENDERED + 3; i++) {
        properties
            .append("thrillhousebot.review.key-number-")
            .append(i)
            .append("=${DOCUMENTED_KEY_NUMBER_")
            .append(i)
            .append(":a value long enough to make each rendered snippet substantial}\n");
        documented.append("`DOCUMENTED_KEY_NUMBER_").append(i).append("` is a knob. ");
      }
      givenRepository(PROPERTIES_PATH);
      givenFile(PROPERTIES_PATH, properties.toString());

      var context = resolve(List.of(docDiff("README.md", documented.toString())));

      assertEquals(
          ConfigKeyContextResolver.MAX_KEYS_RENDERED,
          context.lines().filter(line -> line.startsWith("#### ")).count(),
          () -> "rendered key count is not capped: " + context);
      assertTrue(
          context.length() <= ConfigKeyContextResolver.MAX_TOTAL_CHARS + 64,
          () -> "rendered section is not size-capped: " + context.length() + " chars");
    }

    @Test
    void shouldStopFetchingOnceEnoughKeysHaveResolved() {
      var documented = new StringBuilder();
      var properties = new StringBuilder();
      for (int i = 0; i < ConfigKeyContextResolver.MAX_KEYS_RENDERED; i++) {
        properties
            .append("a.b.key-")
            .append(i)
            .append("=${EARLY_KEY_NUMBER_")
            .append(i)
            .append(":v}\n");
        documented.append("`EARLY_KEY_NUMBER_").append(i).append("` ");
      }
      // The first file resolves every key; the remaining candidates must never be fetched.
      givenRepository("application.properties", "later/application.properties", CONFIG_PATH);
      givenFile("application.properties", properties.toString());
      givenFile("later/application.properties", properties.toString());
      givenFile(CONFIG_PATH, CONFIG_SOURCE);

      var context = resolve(List.of(docDiff("README.md", documented.toString())));

      assertEquals(
          ConfigKeyContextResolver.MAX_KEYS_RENDERED,
          context.lines().filter(line -> line.startsWith("#### ")).count(),
          context);
      verify(prClient, times(1)).getFileContent(any(), any(), any(), any(), any(), eq("headsha"));
    }

    @Test
    void shouldNotRenderMoreSnippetsPerKeyThanTheCapAcrossFiles() {
      var body =
          "a.b.dedup-ttl=${WEBHOOK_DEDUP_TTL:1h}\nfiller\nfiller\nfiller\nc.d=${WEBHOOK_DEDUP_TTL:2h}\n";
      givenRepository("application.properties", "second/application.properties");
      givenFile("application.properties", body);
      givenFile("second/application.properties", body);

      var context = resolve(List.of(docDiff(".env.example", "WEBHOOK_DEDUP_TTL=24h")));

      assertEquals(
          ConfigKeyContextResolver.MAX_SNIPPETS_PER_KEY,
          context.lines().filter(line -> line.contains("application.properties")).count(),
          () -> "snippets per key must be capped across files: " + context);
      assertFalse(
          context.contains("second/application.properties"),
          () -> "the cap must be reached before the second file contributes: " + context);
    }

    @Test
    void shouldStopMidFileOnceTheSnippetCapIsReached() {
      // The first file contributes one snippet; the second offers two, so the cap is hit partway
      // through that file rather than before it is read.
      givenRepository("application.properties", "second/application.properties");
      givenFile("application.properties", "only=${WEBHOOK_DEDUP_TTL:1h}\n");
      givenFile(
          "second/application.properties",
          "a=${WEBHOOK_DEDUP_TTL:2h}\nf\nf\nf\nb=${WEBHOOK_DEDUP_TTL:3h}\n");

      var context = resolve(List.of(docDiff(".env.example", "WEBHOOK_DEDUP_TTL=24h")));

      assertTrue(context.contains("1h"), context);
      assertTrue(context.contains("2h"), context);
      assertFalse(
          context.contains("3h"),
          () -> "the third definition is past the per-key cap and must be dropped: " + context);
    }
  }

  @Nested
  class AssembledPrompt {

    /**
     * The acceptance case of #108: a diff that documents an env var must put that var's definition
     * into the prompt the model is actually called with, not merely into the resolver's return
     * value.
     */
    @Test
    void shouldCarryTheDefinitionIntoTheAssembledPrompt() {
      givenRepository(PROPERTIES_PATH, CONFIG_PATH);
      givenFile(PROPERTIES_PATH, PROPERTIES_SOURCE);
      givenFile(CONFIG_PATH, CONFIG_SOURCE);
      var files =
          List.of(
              docDiff(
                  "README.md",
                  "| `THRILLHOUSEBOT_REVIEW_MANUAL_TRIGGER_ALLOWED_LOGINS` | allowlist |"));

      var configKeyContext = resolve(files);
      var assembled = assemble(files, configKeyContext);

      assertTrue(
          assembled.repoInstructions().contains("@WithName(\"manual-trigger-allowed-logins\")"),
          () -> "assembled prompt lost the definition: " + assembled.repoInstructions());
      assertTrue(
          assembled.repoInstructions().contains("Optional<List<String>>"),
          () -> "assembled prompt lost the declared type: " + assembled.repoInstructions());
    }

    @Test
    void shouldOmitTheSectionWhenNothingResolved() {
      assertEquals("", ReviewPromptAssembler.configKeyContextSection(null));
      assertEquals("", ReviewPromptAssembler.configKeyContextSection(""));
      assertEquals("", ReviewPromptAssembler.configKeyContextSection("   "));
      assertFalse(assemble(List.of(), "").repoInstructions().contains("Config key definitions"));
    }
  }

  /** Runs the real prompt assembler over a context carrying the resolved config-key material. */
  private static dev.thiagogonzaga.thrillhousebot.review.ai.PromptInputs assemble(
      List<FileDiff> files, String configKeyContext) {
    var config = mock(ThrillhouseConfig.class, RETURNS_DEEP_STUBS);
    when(config.review().diagram().enabled()).thenReturn(false);
    var labeler = mock(PrLabeler.class);
    when(labeler.allowNewLabels()).thenReturn(false);
    var assembler =
        new ReviewPromptAssembler(
            config,
            labeler,
            new ReviewDiffFormatter(List.of(), 5000),
            ReviewDimensionRouter.disabled());
    var ctx =
        ReviewContextLoader.ReviewContext.builder(files, () -> new DiffLineResolver(Map.of()))
            .diff("diff")
            .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
            .configKeyContext(configKeyContext)
            .build()
            .withVerifiedWriters(KnownWriters.ALL);
    var req =
        ReviewOrchestrator.ReviewRequest.builder("o", "r", 1)
            .commitSha("headsha")
            .prTitle("title")
            .prDescription("body")
            .baseSha("basesha")
            .defaultBranch("main")
            .installationId(1L)
            .repositoryId(TestScopes.REPOSITORY_ID)
            .baseRef("main")
            .build();
    return assembler.assemble(ctx, req);
  }
}
