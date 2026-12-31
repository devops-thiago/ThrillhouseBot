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

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.doThrow;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.review.CheckFailOn;
import io.quarkiverse.githubapp.GitHubClientProvider;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kohsuke.github.GHContent;
import org.kohsuke.github.GHFileNotFoundException;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GitHub;
import org.kohsuke.github.HttpException;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

/**
 * Unit tests for {@link RepoSettingsResolver} — the per-repo structured-settings source added for
 * issue #51. Mirrors {@link InstructionsResolverTest}: fallback chain, TTL cache, and the fail-soft
 * contract that a missing or malformed config can never break a review.
 */
class RepoSettingsResolverTest {

  @Mock private GitHubClientProvider clientProvider;
  @Mock private GitHub gitHub;
  @Mock private GHRepository repository;
  @Mock private ThrillhouseConfig config;
  @Mock private ThrillhouseConfig.ReviewConfig reviewConfig;

  private final AtomicLong currentTimeMs = new AtomicLong(1_000_000L);

  private static final String OWNER = "test-owner";
  private static final String REPO = "test-repo";
  private static final String DEFAULT_BRANCH = "main";
  private static final long INSTALLATION_ID = 42L;
  private static final String YML = ".github/thrillhousebot.yml";
  private static final String YAML = ".github/thrillhousebot.yaml";

  @BeforeEach
  void setUp() throws Exception {
    MockitoAnnotations.openMocks(this);
    when(config.review()).thenReturn(reviewConfig);
    when(reviewConfig.repoConfigEnabled()).thenReturn(true);
    lenient().when(clientProvider.getInstallationClient(INSTALLATION_ID)).thenReturn(gitHub);
    lenient().when(gitHub.getRepository(anyString())).thenReturn(repository);
  }

  /**
   * What a read that says nothing of the repository's withheld-files list gives when no list was
   * read before: the deployment's settings, marked so that the review can say so (#1959).
   */
  private static final RepoSettings LIST_UNREAD =
      RepoSettings.EMPTY.withWithheldFiles(List.of(), true);

  private RepoSettingsResolver resolver() {
    return new RepoSettingsResolver(config, clientProvider, currentTimeMs::get);
  }

  private static GHContent content(String text) throws Exception {
    var mock = mock(GHContent.class);
    doReturn(text).when(mock).getContent();
    return mock;
  }

  private void stubFile(String path, String text) throws Exception {
    doReturn(content(text)).when(repository).getFileContent(path, DEFAULT_BRANCH);
  }

  private void stubMissing(String path) throws Exception {
    doThrow(new GHFileNotFoundException("not found"))
        .when(repository)
        .getFileContent(path, DEFAULT_BRANCH);
  }

  private RepoSettings resolve() {
    return resolver().resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
  }

  @Nested
  class Parsing {

    @Test
    void readsIgnoredFilesFromTheYmlFile() throws Exception {
      stubFile(
          YML,
          """
          review:
            ignored-files:
              - "docs/generated/**"
              - "**/*.snap"
          """);

      var settings = resolve();

      assertEquals(List.of("docs/generated/**", "**/*.snap"), settings.ignoredFiles());
      assertEquals(YML, settings.source());
    }

    @Test
    void readsWithheldFilesBesideTheIgnoredOnes() throws Exception {
      stubFile(
          YML,
          """
          review:
            ignored-files:
              - "docs/generated/**"
            withheld-files:
              - "config/secrets.yml"
              - "*.tfvars"
          """);

      var settings = resolve();

      assertEquals(List.of("config/secrets.yml", "*.tfvars"), settings.withheldFiles());
      assertEquals(List.of("docs/generated/**"), settings.ignoredFiles());
    }

    @Test
    void withheldFilesAloneAreSettingsAndAcceptTheScalarForm() throws Exception {
      stubFile(YML, "review:\n  withheld-files: \"config/secrets.yml, *.tfvars\"\n");

      var settings = resolve();

      assertEquals(List.of("config/secrets.yml", "*.tfvars"), settings.withheldFiles());
      assertEquals(YML, settings.source());
    }

    @Test
    void aWithheldFilesValueThatIsNoListIsIgnored() throws Exception {
      stubFile(YML, "review:\n  withheld-files:\n    nested: true\n");

      assertEquals(LIST_UNREAD, resolve());
    }

    @Test
    void fallsBackToTheYamlExtension() throws Exception {
      stubMissing(YML);
      stubFile(
          YAML,
          """
          review:
            ignored-files:
              - "vendored/**"
          """);

      var settings = resolve();

      assertEquals(List.of("vendored/**"), settings.ignoredFiles());
      assertEquals(YAML, settings.source());
    }

    @Test
    void acceptsACommaSeparatedScalarLikeTheEnvVarForm() throws Exception {
      stubFile(YML, "review:\n  ignored-files: \"docs/generated/**, **/*.snap\"\n");

      var settings = resolve();

      assertEquals(List.of("docs/generated/**", "**/*.snap"), settings.ignoredFiles());
    }

    @Test
    void ignoresAConfigWithoutTheReviewKey() throws Exception {
      stubFile(YML, "something-else:\n  enabled: true\n");

      assertEquals(RepoSettings.EMPTY, resolve());
    }

    @Test
    void capsHowManyPatternsARepositoryMayContribute() throws Exception {
      var sb = new StringBuilder("review:\n  ignored-files:\n");
      for (var i = 0; i < RepoSettingsParser.MAX_PATTERNS + 25; i++) {
        sb.append("    - \"dir").append(i).append("/**\"\n");
      }
      stubFile(YML, sb.toString());

      var settings = resolve();

      assertEquals(RepoSettingsParser.MAX_PATTERNS, settings.ignoredFiles().size());
    }

    @Test
    void dropsBlankAndOverLongPatterns() throws Exception {
      var overLong = "x".repeat(RepoSettingsParser.MAX_PATTERN_LENGTH + 1);
      stubFile(
          YML,
          "review:\n  ignored-files:\n    - \"  \"\n    - \""
              + overLong
              + "\"\n    - \"kept/**\"\n");

      var settings = resolve();

      assertEquals(List.of("kept/**"), settings.ignoredFiles());
    }

    @Test
    void ignoresAnExplicitlyEmptyIgnoredFilesKey() throws Exception {
      // `ignored-files:` with no value parses to a NullNode, not a missing node.
      stubFile(YML, "review:\n  ignored-files:\n");
      stubMissing(YAML);

      assertEquals(RepoSettings.EMPTY, resolve());
    }

    @Test
    void skipsNonScalarEntriesInsideTheList() throws Exception {
      stubFile(
          YML,
          """
          review:
            ignored-files:
              - "kept/**"
              - nested: mapping
              - ["a", "b"]
          """);

      var settings = resolve();

      assertEquals(List.of("kept/**"), settings.ignoredFiles());
    }

    /**
     * #481 — the scalar form is comma-split to match the env-var spelling of the global key, and a
     * naive split cut {@code **}{@code /*.&#123;js,ts&#125;} in half. Both halves then failed to
     * compile and were dropped, so a brace glob excluded nothing at all.
     */
    @Test
    void keepsABraceGlobWholeWhenSplittingTheScalarForm() throws Exception {
      stubFile(YML, "review:\n  ignored-files: \"**/*.{js,ts}\"\n");

      var settings = resolve();

      assertEquals(List.of("**/*.{js,ts}"), settings.ignoredFiles());
    }

    @Test
    void splitsAScalarListOnCommasThatAreNotInsideABraceGroup() throws Exception {
      stubFile(YML, "review:\n  ignored-files: \"docs/**, **/*.{snap,golden} , build/\"\n");

      var settings = resolve();

      assertEquals(List.of("docs/**", "**/*.{snap,golden}", "build/"), settings.ignoredFiles());
    }

    @Test
    void aStrayClosingBraceDoesNotSwallowTheRestOfTheScalarList() throws Exception {
      stubFile(YML, "review:\n  ignored-files: \"weird}name, kept/**\"\n");

      var settings = resolve();

      assertEquals(List.of("weird}name", "kept/**"), settings.ignoredFiles());
    }

    /**
     * #481 review. A brace that nothing closes opens no alternation, so the commas after it still
     * split: a truncated {@code *.{js,ts}} costs its own entry, not every entry after it.
     */
    @Test
    void anUnclosedOpeningBraceDoesNotSwallowTheRestOfTheScalarList() throws Exception {
      assertEquals(
          List.of("docs/**", " **/*.{js", " kept/**"),
          RepoSettingsParser.splitPatternList("docs/**, **/*.{js, kept/**"));
      assertEquals(List.of("a{b,c}", " d{e"), RepoSettingsParser.splitPatternList("a{b,c}, d{e"));
      stubFile(YML, "review:\n  ignored-files: \"docs/**, **/*.{js, kept/**\"\n");

      var settings = resolve();

      assertTrue(
          settings.ignoredFiles().containsAll(List.of("docs/**", "kept/**")),
          settings.ignoredFiles().toString());
    }
  }

  /**
   * #481 — a duplicate key used to throw out of the whole parse ({@code
   * setAllowDuplicateKeys(false)}), discarding every setting in the file over one repeated line.
   * That is a far wider blast radius than the parser's per-entry "one bad entry costs only itself"
   * design everywhere else.
   */
  @Nested
  class DuplicateKeys {

    @Test
    void aDuplicateKeyCostsOnlyItsOwnValueNotTheWholeFile() throws Exception {
      stubFile(
          YML,
          """
          review:
            ignored-files:
              - "kept/**"
            coverage-artifact: "first"
            coverage-artifact: "second"
          """);

      var settings = resolve();

      assertEquals(List.of("kept/**"), settings.ignoredFiles());
      assertEquals("second", settings.coverageArtifact(), "the last occurrence wins");
      assertEquals(YML, settings.source());
    }

    @Test
    void aDuplicateKeyElsewhereInTheFileLeavesTheReviewSettingsIntact() throws Exception {
      stubFile(
          YML,
          """
          version: 1
          version: 2
          review:
            ignored-files:
              - "kept/**"
          """);

      var settings = resolve();

      assertEquals(List.of("kept/**"), settings.ignoredFiles());
    }
  }

  /**
   * #481 — jackson-dataformat-yaml never runs snakeyaml's {@code Composer}, so an alias arrived as
   * the literal text of its name: {@code *common} became a glob matching a file called {@code
   * common}, and an aliased scope path became a short literal string that passed every check and
   * was rendered into the review prompt as the repository's rule for those files.
   */
  @Nested
  class AnchorsAndAliases {

    @Test
    void resolvesAnAliasedIgnoreList() throws Exception {
      stubFile(
          YML,
          """
          shared: &shared
            - "generated/**"
            - "**/*.snap"
          review:
            ignored-files: *shared
          """);

      var settings = resolve();

      assertEquals(List.of("generated/**", "**/*.snap"), settings.ignoredFiles());
    }

    @Test
    void resolvesAnAliasedScopePathRatherThanNamingTheAnchor() throws Exception {
      stubFile(
          YML,
          """
          money: &money "payments/**"
          review:
            path-instructions:
              - path: *money
                instructions: "Money is handled in integer cents."
          """);

      var settings = resolve();

      assertEquals(1, settings.pathInstructions().size());
      assertEquals("payments/**", settings.pathInstructions().get(0).path());
    }

    @Test
    void resolvesAMergeKeyInsteadOfDroppingTheEntry() throws Exception {
      stubFile(
          YML,
          """
          defaults: &defaults
            instructions: "Generated code: style findings do not apply."
          review:
            path-instructions:
              - <<: *defaults
                path: "**/generated/**"
          """);

      var settings = resolve();

      assertEquals(1, settings.pathInstructions().size());
      assertEquals("**/generated/**", settings.pathInstructions().get(0).path());
      assertEquals(
          "Generated code: style findings do not apply.",
          settings.pathInstructions().get(0).instructions());
    }

    /**
     * With aliases actually resolved, {@code setMaxAliasesForCollections} stops being decorative
     * and becomes the guard its javadoc always claimed: an expansion bomb has to be refused, not
     * expanded.
     */
    @Test
    void refusesAnAliasExpansionBombInsteadOfExpandingIt() throws Exception {
      stubFile(
          YML,
          """
          a: &a ["x","x","x","x","x","x","x","x","x"]
          b: &b [*a,*a,*a,*a,*a,*a,*a,*a,*a]
          c: &c [*b,*b,*b,*b,*b,*b,*b,*b,*b]
          review:
            ignored-files: *c
          """);
      stubMissing(YAML);

      assertEquals(RepoSettings.EMPTY, assertDoesNotThrow(RepoSettingsResolverTest.this::resolve));
    }

    @Test
    void refusesADocumentNestedDeeperThanTheLimit() throws Exception {
      var yaml = new StringBuilder("review:\n  ignored-files:\n    - \"kept/**\"\nnest:\n");
      var indent = new StringBuilder("  ");
      for (var i = 0; i < RepoSettingsParser.MAX_NESTING_DEPTH + 5; i++) {
        yaml.append(indent).append("k").append(i).append(":\n");
        indent.append("  ");
      }
      yaml.append(indent).append("leaf: 1\n");
      stubFile(YML, yaml.toString());
      stubMissing(YAML);

      assertEquals(LIST_UNREAD, assertDoesNotThrow(RepoSettingsResolverTest.this::resolve));
    }
  }

  /** Path-scoped review rules (#33): {@code review.path-instructions} under the same review map. */
  @Nested
  class PathInstructionsParsing {

    @Test
    void readsScopedRuleBlocksInDeclarationOrder() throws Exception {
      stubFile(
          YML,
          """
          review:
            path-instructions:
              - path: "payments/**"
                instructions: |
                  Money is in integer cents; flag floating-point arithmetic.
              - path: "**/generated/**"
                instructions: "Style nits do not apply to generated code."
          """);

      var settings = resolve();

      assertEquals(2, settings.pathInstructions().size());
      assertEquals("payments/**", settings.pathInstructions().get(0).path());
      assertEquals(
          "Money is in integer cents; flag floating-point arithmetic.",
          settings.pathInstructions().get(0).instructions());
      assertEquals("**/generated/**", settings.pathInstructions().get(1).path());
      assertEquals(YML, settings.source());
    }

    @Test
    void readsScopedRulesAlongsideIgnoreGlobsFromTheSameFile() throws Exception {
      stubFile(
          YML,
          """
          review:
            ignored-files:
              - "docs/generated/**"
            path-instructions:
              - path: "payments/**"
                instructions: "Be strict here."
          """);

      var settings = resolve();

      assertEquals(List.of("docs/generated/**"), settings.ignoredFiles());
      assertEquals(1, settings.pathInstructions().size());
    }

    @Test
    void skipsEntriesMissingAPathOrInstructions() throws Exception {
      stubFile(
          YML,
          """
          review:
            path-instructions:
              - path: "payments/**"
              - instructions: "orphaned rules"
              - path: "  "
                instructions: "blank glob"
              # A key written with no value at all is an empty string, not a YAML null.
              - path:
                instructions: "valueless glob"
              - path: "api/**"
                instructions: "  "
              - path: "kept/**"
                instructions: "Kept."
          """);

      var settings = resolve();

      assertEquals(1, settings.pathInstructions().size());
      assertEquals("kept/**", settings.pathInstructions().get(0).path());
    }

    @Test
    void skipsEntriesWhoseFieldsAreNotScalars() throws Exception {
      stubFile(
          YML,
          """
          review:
            path-instructions:
              - "just a string"
              - path: ["a", "b"]
                instructions: "list glob"
              - path: "api/**"
                instructions:
                  nested: mapping
              # An explicit null reads back as the literal string "null" — a glob nobody wrote.
              - path: null
                instructions: "explicit null glob"
              - path: "kept/**"
                instructions: "Kept."
          """);

      var settings = resolve();

      assertEquals(List.of("kept/**"), scopedPaths(settings));
    }

    @Test
    void capsHowManyScopesARepositoryMayDeclare() throws Exception {
      var sb = new StringBuilder("review:\n  path-instructions:\n");
      for (var i = 0; i < RepoSettingsParser.MAX_PATH_SCOPES + 10; i++) {
        sb.append("    - path: \"dir").append(i).append("/**\"\n");
        sb.append("      instructions: \"rule ").append(i).append("\"\n");
      }
      stubFile(YML, sb.toString());

      var settings = resolve();

      assertEquals(RepoSettingsParser.MAX_PATH_SCOPES, settings.pathInstructions().size());
    }

    @Test
    void dropsAnOverLongGlobOrRuleBlock() throws Exception {
      var overLongGlob = "x".repeat(RepoSettingsParser.MAX_PATTERN_LENGTH + 1);
      var overLongRules = "y".repeat(RepoSettingsParser.MAX_SCOPE_INSTRUCTIONS_LENGTH + 1);
      stubFile(
          YML,
          "review:\n"
              + "  path-instructions:\n"
              + "    - path: \""
              + overLongGlob
              + "\"\n      instructions: \"short\"\n"
              + "    - path: \"verbose/**\"\n      instructions: \""
              + overLongRules
              + "\"\n"
              + "    - path: \"kept/**\"\n      instructions: \"Kept.\"\n");

      var settings = resolve();

      assertEquals(List.of("kept/**"), scopedPaths(settings));
    }

    @Test
    void aWrongShapedPathInstructionsKeyLeavesTheRestOfTheConfigIntact() throws Exception {
      stubFile(
          YML,
          """
          review:
            ignored-files:
              - "docs/generated/**"
            path-instructions: "not a list"
          """);

      var settings = assertDoesNotThrow(RepoSettingsResolverTest.this::resolve);

      assertEquals(List.of("docs/generated/**"), settings.ignoredFiles());
      assertTrue(settings.pathInstructions().isEmpty());
    }

    @Test
    void anExplicitlyEmptyPathInstructionsKeyIsNotAMalformedConfig() throws Exception {
      stubFile(YML, "review:\n  path-instructions:\n");
      stubMissing(YAML);

      assertEquals(RepoSettings.EMPTY, resolve());
    }

    private List<String> scopedPaths(RepoSettings settings) {
      return settings.pathInstructions().stream().map(RepoSettings.PathInstructions::path).toList();
    }
  }

  /**
   * The coverage-report artifact name (#115): the single opt-in that turns patch-coverage context
   * on for a repository. Anything unusable must leave it off rather than send the bot hunting for
   * an artifact nobody uploaded.
   */
  @Nested
  class CoverageArtifactParsing {

    @Test
    void readsTheArtifactNameAndTrimsIt() throws Exception {
      stubFile(YML, "review:\n  coverage-artifact: \"  coverage-report  \"\n");

      var settings = resolve();

      assertEquals("coverage-report", settings.coverageArtifact());
      assertEquals(YML, settings.source(), "the name alone is enough to make the file count");
    }

    @Test
    void readsTheArtifactNameAlongsideTheOtherSettings() throws Exception {
      stubFile(
          YML,
          """
          review:
            ignored-files:
              - "docs/generated/**"
            coverage-artifact: jacoco-xml
          """);

      var settings = resolve();

      assertEquals(List.of("docs/generated/**"), settings.ignoredFiles());
      assertEquals("jacoco-xml", settings.coverageArtifact());
    }

    @Test
    void aNullArtifactNameNormalizesToNoArtifact() {
      var settings = new RepoSettings(List.of(), List.of(), null, YML);

      assertEquals(
          "",
          settings.coverageArtifact(),
          "the record normalizes null so no caller has to null-check the opt-in");
    }

    @Test
    void leavesCoverageOffForEveryUnusableShape() {
      assertEquals("", RepoSettings.EMPTY.coverageArtifact(), "no config file at all");
      assertEquals(
          "",
          RepoSettingsParser.parse("review:\n  ignored-files:\n    - \"a/**\"\n", YML)
              .coverageArtifact(),
          "a config file that declares no artifact");
      assertEquals(
          "",
          RepoSettingsParser.parse("review:\n  coverage-artifact:\n", YML).coverageArtifact(),
          "a key written with no value");
      assertEquals(
          "",
          RepoSettingsParser.parse("review:\n  coverage-artifact: ~\n", YML).coverageArtifact(),
          "an explicit YAML null, whose asText() is the literal \"null\"");
      assertEquals(
          "",
          RepoSettingsParser.parse("review:\n  coverage-artifact:\n    - a\n", YML)
              .coverageArtifact(),
          "a list is not an artifact name");
      assertEquals(
          "",
          RepoSettingsParser.parse(
                  "review:\n  coverage-artifact: \""
                      + "x".repeat(RepoSettingsParser.MAX_ARTIFACT_NAME_LENGTH + 1)
                      + "\"\n",
                  YML)
              .coverageArtifact(),
          "an over-long name is dropped");
    }
  }

  /**
   * The review prose language (#1255): normalized with {@code Locale.forLanguageTag}, accepting
   * English (collapsed to {@code ""}) and the supported tags ({@code pt} / {@code pt-BR} -> {@code
   * "pt-BR"}). Anything unknown or malformed falls back to English with a single warning.
   */
  @Nested
  class LanguageParsing {

    @Test
    void readsSupportedPortugueseTagAndNormalizesCase() {
      assertEquals(
          "pt-BR",
          RepoSettingsParser.parse("review:\n  language: pt-BR\n", YML).language(),
          "canonical tag");
      assertEquals(
          "pt-BR",
          RepoSettingsParser.parse("review:\n  language: \"  pt-br  \"\n", YML).language(),
          "lowercase with surrounding whitespace");
      assertEquals(
          "pt-BR",
          RepoSettingsParser.parse("review:\n  language: PT-BR\n", YML).language(),
          "uppercase");
      assertEquals(
          "pt-BR",
          RepoSettingsParser.parse("review:\n  language: pt\n", YML).language(),
          "bare pt maps to pt-BR");
      assertEquals(
          "pt-BR",
          RepoSettingsParser.parse("review:\n  language: PT\n", YML).language(),
          "uppercase bare pt maps to pt-BR");
    }

    @Test
    void mapsEnglishAndBlankOrMissingValuesToEmptyWithoutWarning() {
      try (var log = CapturedLog.of(RepoSettingsParser.class)) {
        assertEquals("", RepoSettings.EMPTY.language());
        assertEquals(
            RepoSettings.EMPTY,
            RepoSettingsParser.parse("review:\n  language: en\n", YML),
            "en alone collapses to EMPTY");
        assertEquals(
            "",
            RepoSettingsParser.parse("review:\n  language: en-US\n", YML).language(),
            "en-US collapses to empty");
        assertEquals(
            "",
            RepoSettingsParser.parse("review:\n  language: EN-gb\n", YML).language(),
            "EN-gb collapses to empty");
        assertEquals(
            "", RepoSettingsParser.parse("review:\n  language: \"   \"\n", YML).language());
        assertEquals("", RepoSettingsParser.parse("review:\n  language:\n", YML).language());
        assertEquals("", RepoSettingsParser.parse("review:\n  language: ~\n", YML).language());
        assertTrue(log.at(Level.WARNING).isEmpty(), "no warning for English or blank");
      }
    }

    @Test
    void fallsBackToEnglishAndLogsOnceForUnsupportedOrMalformedValues() {
      for (var yaml :
          List.of(
              "review:\n  language: es\n",
              "review:\n  language: pt-PT\n",
              "review:\n  language: \"not a tag\"\n",
              "review:\n  language: \"pt_BR\"\n",
              "review:\n  language: \"pt-BR extra\"\n",
              "review:\n  language:\n    - pt-BR\n")) {
        try (var log = CapturedLog.of(RepoSettingsParser.class)) {
          var settings = RepoSettingsParser.parse(yaml, YML);
          assertEquals("", settings.language(), yaml);
          assertEquals(1, log.at(Level.WARNING).size(), yaml);
        }
      }
    }

    @Test
    void logsOneLineSafeRawValueForUnsupportedLanguage() {
      try (var log = CapturedLog.of(RepoSettingsParser.class)) {
        var settings = RepoSettingsParser.parse("review:\n  language: \"fr\\nforged\"\n", YML);
        assertEquals("", settings.language());
        var warnings = log.at(Level.WARNING);
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("fr forged"), warnings.getFirst());
      }
    }

    @Test
    void convenienceConstructorsAndNullLanguageDefaultToEmpty() {
      var threeArg = new RepoSettings(List.of("a/**"), List.of(), YML);
      var fourArg = new RepoSettings(List.of("a/**"), List.of(), "cov", YML);
      var nullLang = new RepoSettings(List.of("a/**"), List.of(), "cov", null, YML, null);
      assertEquals("", threeArg.language());
      assertEquals("", fourArg.language());
      assertEquals("", nullLang.language());
      assertEquals(Optional.of(""), ReviewLanguage.normalize(null));
      assertEquals(Optional.of(""), ReviewLanguage.normalize("  "));
      var supportedTags = ReviewLanguage.SUPPORTED_TAGS;
      assertEquals(Set.of("pt-BR"), supportedTags);
    }
  }

  /** Per-repo {@code review.check-fail-on} override (#1540). */
  @Nested
  class CheckFailOnParsing {

    @ParameterizedTest
    @ValueSource(strings = {"blocking", "MEDIUM", "  any  "})
    void readsAllowedCheckFailOnModes(String raw) throws Exception {
      stubFile(YML, "review:\n  check-fail-on: \"" + raw + "\"\n");

      var settings = resolve();

      assertEquals(CheckFailOn.normalize(raw), settings.checkFailOn());
      assertEquals(YML, settings.source());
    }

    @Test
    void leavesCheckFailOnUnsetWhenAbsentOrNullWithoutWarning() {
      try (var log = CapturedLog.of(RepoSettingsParser.class)) {
        assertNull(RepoSettings.EMPTY.checkFailOn());
        assertNull(RepoSettingsParser.parse("review:\n  check-fail-on:\n", YML).checkFailOn());
        assertNull(RepoSettingsParser.parse("review:\n  check-fail-on: ~\n", YML).checkFailOn());
        assertEquals(List.of(), log.at(Level.WARNING));
      }
    }

    @Test
    void unknownScalarIsKeptForReviewLayerWhileNonScalarIsIgnored() throws Exception {
      try (var log = CapturedLog.of(RepoSettingsParser.class)) {
        stubFile(
            YML,
            """
            review:
              ignored-files:
                - "docs/generated/**"
              check-fail-on: "strict"
            """);

        var invalid = resolve();
        assertEquals(List.of("docs/generated/**"), invalid.ignoredFiles());
        assertEquals("strict", invalid.checkFailOn());
        assertTrue(log.at(Level.WARNING).isEmpty());
      }

      try (var log = CapturedLog.of(RepoSettingsParser.class)) {
        var nonScalar =
            RepoSettingsParser.parse(
                "review:\n  coverage-artifact: jacoco\n  check-fail-on:\n    - medium\n", YML);
        assertEquals("jacoco", nonScalar.coverageArtifact());
        assertNull(nonScalar.checkFailOn());
        assertFalse(log.at(Level.WARNING).isEmpty());
      }
    }

    @Test
    void legacyConstructorsDefaultCheckFailOnToNull() {
      var threeArg = new RepoSettings(List.of(), List.of(), YML);
      var fourArg = new RepoSettings(List.of(), List.of(), "cov", YML);
      assertNull(threeArg.checkFailOn());
      assertNull(fourArg.checkFailOn());
    }
  }

  @Nested
  class FailSoft {

    @Test
    void returnsEmptyWhenNoConfigFileExists() throws Exception {
      stubMissing(YML);
      stubMissing(YAML);

      assertEquals(RepoSettings.EMPTY, resolve());
    }

    @Test
    void malformedYamlDegradesToEmptyWithoutThrowing() throws Exception {
      stubFile(YML, "review:\n  ignored-files: [unterminated\n   : : :\n");

      var settings = assertDoesNotThrow(RepoSettingsResolverTest.this::resolve);

      assertEquals(LIST_UNREAD, settings);
    }

    @Test
    void nonMappingYamlDegradesToEmpty() throws Exception {
      stubFile(YML, "- just\n- a\n- list\n");

      assertEquals(LIST_UNREAD, resolve());
    }

    @Test
    void blankConfigFileDegradesToEmpty() throws Exception {
      stubFile(YML, "   \n\n");
      stubMissing(YAML);

      assertEquals(RepoSettings.EMPTY, resolve());
    }

    @Test
    void commentOnlyConfigFileDegradesToEmpty() throws Exception {
      // Parses to a missing root — no mapping, so nothing to read.
      stubFile(YML, "# nothing configured yet\n");
      stubMissing(YAML);

      assertEquals(RepoSettings.EMPTY, resolve());
    }

    @Test
    void aFailedRepositoryLookupIsLoggedAtWarnWithItsError() throws Exception {
      // #1355: a 5xx or rate limit on the lookup drops this context from the review, so it must
      // show.
      doThrow(
              new HttpException(
                  "unavailable", 503, "Service Unavailable", "https://api.github.com"))
          .when(gitHub)
          .getRepository(anyString());

      try (var log = CapturedLog.of(RepoSettingsResolver.class)) {
        assertEquals(LIST_UNREAD, resolve());

        var warnings = log.at(Level.WARNING);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(
            warnings.getFirst().contains(OWNER)
                && warnings.getFirst().contains(REPO)
                && warnings.getFirst().contains("unavailable"),
            warnings.getFirst());
      }
    }

    @Test
    void aRepositoryThatIsNotFoundIsLoggedAtDebugOnly() throws Exception {
      doThrow(new GHFileNotFoundException("Not Found")).when(gitHub).getRepository(anyString());

      try (var log = CapturedLog.of(RepoSettingsResolver.class)) {
        assertEquals(RepoSettings.EMPTY, resolve());

        assertEquals(List.of(), log.at(Level.WARNING));
      }
    }

    @Test
    void repositoryResolutionFailureReturnsEmpty() throws Exception {
      doThrow(new IOException("boom")).when(gitHub).getRepository(anyString());

      assertEquals(LIST_UNREAD, resolve());
    }

    @Test
    void installationClientFailureReturnsEmptyWithoutThrowing() {
      doThrow(new IllegalStateException("installation client unavailable"))
          .when(clientProvider)
          .getInstallationClient(INSTALLATION_ID);

      assertEquals(LIST_UNREAD, assertDoesNotThrow(RepoSettingsResolverTest.this::resolve));
      verifyNoInteractions(repository);
    }

    @Test
    void ioExceptionOnReadIsTreatedAsReadFailed() throws Exception {
      var bad = mock(GHContent.class);
      doThrow(new IOException("io")).when(bad).getContent();
      doReturn(bad).when(repository).getFileContent(YML, DEFAULT_BRANCH);
      stubMissing(YAML);

      assertEquals(LIST_UNREAD, resolve());
    }

    @Test
    void nullFileIsTreatedAsAbsentAndFallsThroughTheChain() throws Exception {
      doReturn(null).when(repository).getFileContent(YML, DEFAULT_BRANCH);
      stubFile(YAML, "review:\n  ignored-files:\n    - \"from-yaml/**\"\n");

      var settings = assertDoesNotThrow(RepoSettingsResolverTest.this::resolve);

      assertEquals(List.of("from-yaml/**"), settings.ignoredFiles());
      assertEquals(YAML, settings.source());
    }

    @Test
    void aNameWithNoContentIsPassedOverAndSaysNothingOfTheWithheldList() throws Exception {
      var nullContent = mock(GHContent.class);
      doReturn(null).when(nullContent).getContent();
      doReturn(nullContent).when(repository).getFileContent(YML, DEFAULT_BRANCH);
      stubFile(YAML, "review:\n  ignored-files:\n    - \"from-yaml/**\"\n");

      var settings = resolve();

      assertEquals(List.of("from-yaml/**"), settings.ignoredFiles());
      // #1959: what the first name lists is not known, so the later name does not stand for it.
      assertTrue(settings.withheldFilesUnread());
    }

    @Test
    void runtimeExceptionOnReadIsTreatedAsReadFailed() throws Exception {
      doThrow(new RuntimeException("boom")).when(repository).getFileContent(YML, DEFAULT_BRANCH);
      stubMissing(YAML);

      assertEquals(LIST_UNREAD, resolve());
    }

    @Test
    void wrongShapeForIgnoredFilesDegradesToEmpty() throws Exception {
      stubFile(YML, "review:\n  ignored-files:\n    nested: mapping\n");

      assertEquals(RepoSettings.EMPTY, resolve());
    }

    @Test
    void transportFailureDegradesToEmpty() throws Exception {
      doThrow(new RuntimeException("connection reset"))
          .when(repository)
          .getFileContent(anyString(), anyString());

      assertEquals(LIST_UNREAD, resolve());
    }

    /**
     * The document-size ceiling is the one loader guard that was always real; #481 moved the read
     * off jackson-dataformat-yaml, so pin that it still refuses an oversized file.
     */
    @Test
    void anOverSizedConfigFileIsRefusedRatherThanRead() throws Exception {
      stubFile(YML, "review:\n  coverage-artifact: \"" + "x".repeat(300_000) + "\"\n");
      stubMissing(YAML);

      assertEquals(LIST_UNREAD, assertDoesNotThrow(RepoSettingsResolverTest.this::resolve));
    }

    @Test
    void doesNotFetchAnythingWhenTheFeatureIsDisabled() {
      when(reviewConfig.repoConfigEnabled()).thenReturn(false);

      assertEquals(RepoSettings.EMPTY, resolve());
      // #1959: the repository's withheld-file patterns are off with the rest.
      assertTrue(resolve().withheldFiles().isEmpty());
      verifyNoInteractions(clientProvider, repository);
    }
  }

  /**
   * Direct contract tests for the parsing seam {@link RepoSettingsParser}, which #33 will reuse for
   * its own settings: it must answer {@link RepoSettings#EMPTY} for any input rather than throw.
   */
  @Nested
  class ParserContract {

    @Test
    void nullInputYieldsEmptyRatherThanThrowing() {
      assertEquals(
          RepoSettings.EMPTY, assertDoesNotThrow(() -> RepoSettingsParser.parse(null, YML)));
    }

    @Test
    void aReadableFileWithNoUsableSettingsIsAttributedToNoSource() {
      // EMPTY carries source "none": only a config that actually yielded settings names its file.
      assertEquals("none", RepoSettingsParser.parse("review: {}\n", YML).source());
    }
  }

  /** The {@code @Inject} constructor CDI actually uses, which the other tests bypass. */
  @Nested
  class InjectionConstructor {

    @Test
    void wiresConfigAndClientsAndResolvesWithTheSystemClock() throws Exception {
      stubFile(YML, "review:\n  ignored-files:\n    - \"gen/**\"\n");

      var settings =
          new RepoSettingsResolver(config, clientProvider)
              .resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(List.of("gen/**"), settings.ignoredFiles());
      assertEquals(YML, settings.source());
    }

    @Test
    void readsTheEnabledFlagFromConfig() {
      when(reviewConfig.repoConfigEnabled()).thenReturn(false);

      var settings =
          new RepoSettingsResolver(config, clientProvider)
              .resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(RepoSettings.EMPTY, settings);
      verifyNoInteractions(repository);
    }
  }

  @Nested
  class Caching {

    @Test
    void cachesPerRepositoryAndRefetchesAfterTheTtl() throws Exception {
      stubFile(YML, "review:\n  ignored-files:\n    - \"gen/**\"\n");
      var resolver = resolver();

      assertEquals(
          List.of("gen/**"),
          resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID).ignoredFiles());
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);

      assertEquals(
          List.of("gen/**"),
          resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID).ignoredFiles());
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);

      currentTimeMs.addAndGet(RepoSettingsResolver.CACHE_TTL_MS + 1);
      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(2)).getFileContent(YML, DEFAULT_BRANCH);
    }

    @Test
    void cachesAreKeyedPerRepository() throws Exception {
      var otherRepository = mock(GHRepository.class);
      doReturn(repository).when(gitHub).getRepository(OWNER + "/" + REPO);
      doReturn(otherRepository).when(gitHub).getRepository(OWNER + "/other");
      stubFile(YML, "review:\n  ignored-files:\n    - \"gen/**\"\n");
      doReturn(content("review:\n  ignored-files:\n    - \"other/**\"\n"))
          .when(otherRepository)
          .getFileContent(YML, DEFAULT_BRANCH);
      var resolver = resolver();

      assertEquals(
          List.of("gen/**"),
          resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID).ignoredFiles());
      assertEquals(
          List.of("other/**"),
          resolver.resolve(OWNER, "other", DEFAULT_BRANCH, INSTALLATION_ID).ignoredFiles());
    }

    @Test
    void negativeResultIsCachedBrieflyThenRetried() throws Exception {
      stubMissing(YML);
      stubMissing(YAML);
      var resolver = resolver();

      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);
      verify(repository, times(1)).getFileContent(YAML, DEFAULT_BRANCH);

      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);
      verify(repository, times(1)).getFileContent(YAML, DEFAULT_BRANCH);

      currentTimeMs.addAndGet(RepoSettingsResolver.NEGATIVE_CACHE_TTL_MS + 1);
      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(2)).getFileContent(YML, DEFAULT_BRANCH);
      verify(repository, times(2)).getFileContent(YAML, DEFAULT_BRANCH);
    }

    /**
     * #481: a transient failure (5xx, the 403 secondary rate limit) was indistinguishable from a
     * real 404 and got "this repo has no config" cached for a minute. Every review in that window
     * ran on the deployment ignore list alone.
     */
    @Test
    void aTransientFailureIsNotCachedAsNoConfig() throws Exception {
      doThrow(new RuntimeException("server error"))
          .when(repository)
          .getFileContent(anyString(), anyString());
      stubMissing(YAML);
      var resolver = resolver();

      assertEquals(LIST_UNREAD, resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID));
      assertTrue(resolver.cache.isEmpty(), "a failure we cannot read is not an answer to cache");
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);

      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(2)).getFileContent(YML, DEFAULT_BRANCH);
    }

    @Test
    void aFailureOnOneCandidateStillLetsTheNextOneInTheChainWin() throws Exception {
      doThrow(new RuntimeException("server error"))
          .when(repository)
          .getFileContent(anyString(), anyString());
      stubFile(YAML, "review:\n  ignored-files:\n    - \"from-yaml/**\"\n");

      var settings = resolve();

      assertEquals(List.of("from-yaml/**"), settings.ignoredFiles());
    }

    /**
     * A file that was read but parsed to nothing is an answer, not a miss, and is cached on the
     * ordinary TTL — the chain stops at the first candidate and GitHub is not re-asked on the next
     * review. Reviewed as a doc/code contradiction on #790 on the reading that the found branch
     * returns before any cache write; it does not, the write is inside the loop. Pinned here so the
     * {@code Fetched} javadoc's "cacheable" is a tested property rather than a claim.
     */
    @Test
    void aReadableButUnusableConfigIsCachedLikeAnyOtherAnswer() throws Exception {
      stubFile(YML, "review:\n  ignored-files: 17\n");
      var resolver = resolver();

      assertEquals(
          RepoSettings.EMPTY, resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID));
      assertEquals(1, resolver.cache.size(), "a parsed-but-empty config is a real answer");
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);

      assertEquals(
          RepoSettings.EMPTY, resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID));
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);
      verify(repository, never()).getFileContent(YAML, DEFAULT_BRANCH);
    }

    /**
     * And it is held for the full {@link RepoSettingsResolver#CACHE_TTL_MS}, not the shorter
     * negative TTL: the repository answered, so fixing broken YAML takes effect on exactly the same
     * schedule as fixing YAML that already parsed.
     */
    @Test
    void aReadableButUnusableConfigIsHeldForTheFullTtlNotTheNegativeOne() throws Exception {
      stubFile(YML, "review:\n  ignored-files: 17\n");
      var resolver = resolver();

      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);

      currentTimeMs.addAndGet(RepoSettingsResolver.NEGATIVE_CACHE_TTL_MS + 1);
      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);

      currentTimeMs.addAndGet(RepoSettingsResolver.CACHE_TTL_MS + 1);
      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(2)).getFileContent(YML, DEFAULT_BRANCH);
    }

    @Test
    void aRealNotFoundIsStillCachedAsNoConfig() throws Exception {
      stubMissing(YML);
      stubMissing(YAML);
      var resolver = resolver();

      assertEquals(
          RepoSettings.EMPTY, resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID));

      assertEquals(1, resolver.cache.size(), "a 404 is a real answer and stays cacheable");
    }

    /**
     * #836. hub4j reports a 404 on the contents endpoint as {@link GHFileNotFoundException}. Read
     * as a transient failure, a repository with no config was fetched on every review and warned
     * about three times, and the negative cache was never written.
     */
    @Test
    void aMissingFileIsNoConfigAndIsCachedLikeOne() throws Exception {
      doThrow(new GHFileNotFoundException("not found"))
          .when(repository)
          .getFileContent(anyString(), anyString());
      var resolver = resolver();

      assertEquals(
          RepoSettings.EMPTY, resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID));
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);
      verify(repository, times(1)).getFileContent(YAML, DEFAULT_BRANCH);

      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(1)).getFileContent(YML, DEFAULT_BRANCH);
      verify(repository, times(1)).getFileContent(YAML, DEFAULT_BRANCH);

      assertEquals(1, resolver.cache.size(), "the 404 is a real answer and is cached");
    }

    /** The status decides: a 503 is a failed read whatever exception type carries it. */
    @Test
    void aServerErrorIsAFailedReadAndIsNotCached() throws Exception {
      doThrow(
              new HttpException(
                  "server error", 503, "Service Unavailable", "https://api.github.com"))
          .when(repository)
          .getFileContent(YML, DEFAULT_BRANCH);
      stubMissing(YAML);
      var resolver = resolver();

      assertEquals(LIST_UNREAD, resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID));

      assertEquals(0, resolver.cache.size(), "a 503 said nothing about the repository");
    }

    @Test
    void sweepDropsExpiredEntriesOnceTheCacheIsLarge() throws Exception {
      stubMissing(YML);
      stubMissing(YAML);
      var resolver = resolver();
      for (var i = 0; i < RepoSettingsResolver.CACHE_SWEEP_THRESHOLD; i++) {
        resolver.resolve(OWNER, "repo-" + i, DEFAULT_BRANCH, INSTALLATION_ID);
      }
      assertEquals(RepoSettingsResolver.CACHE_SWEEP_THRESHOLD, resolver.cache.size());

      currentTimeMs.addAndGet(RepoSettingsResolver.CACHE_TTL_MS + 1);
      resolver.sweepExpiredEntries();

      assertEquals(0, resolver.cache.size());
    }
  }

  /**
   * #481 review. A self-referential alias is a legal document, one alias use, far under the alias
   * ceiling, and SafeConstructor builds the cycle it describes. Converting that graph walked the
   * cycle until the stack was gone, which is an Error and not something the webhook path catches.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "a: &a {self: *a}\nreview:\n  ignored-files: [x]",
        "review: &r\n  ignored-files: [*r]"
      })
  void refusesAnAliasThatNamesItsOwnContainer(String yaml) {
    assertEquals(RepoSettings.EMPTY, RepoSettingsParser.parse(yaml, "cycle.yml"));
  }

  /**
   * A key that is a collection is hashed while the document loads. One that holds an alias to its
   * own container hashes without end, a StackOverflowError before the cycle check runs, so a
   * document with a key that is not a scalar is refused: in a mapping, in a set, in an ordered map
   * or a list of pairs, and when a merge key brings it in.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "? {k: &a {self: *a}}\n: v\nreview:\n  ignored-files: [x]",
        "? [&a [*a]]\n: v\nreview:\n  ignored-files: [x]",
        "s: !!set\n  ? {k: &a {self: *a}}\nreview:\n  ignored-files: [x]",
        "base: &b\n  ? {k: &a {self: *a}}\n  : v\nreview:\n  <<: *b\n  ignored-files: [x]",
        "? [a, b]\n: v\nreview:\n  ignored-files: [x]",
        "x: !!omap\n- ? [&a [*a]]\n  : v\nreview:\n  ignored-files: [x]",
        "review:\n  <<:\n    ? [&a [*a]]\n    : v\n  ignored-files: [x]",
        "x: !!pairs\n- ? [&a [*a]]\n  : v\nreview:\n  ignored-files: [x]"
      })
  void refusesAKeyThatIsNotAScalar(String yaml) {
    assertEquals(RepoSettings.EMPTY, RepoSettingsParser.parse(yaml, "key.yml"));
  }

  /** Collections keyed by plain values, and one named twice, leave the rest of the file read. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "s: !!set {a, b}\nreview:\n  ignored-files: [x]",
        "o: !!omap [a: 1, b: 2]\nreview:\n  ignored-files: [x]",
        "base: &b {a: [1, 2]}\nagain: *b\nreview:\n  ignored-files: [x]"
      })
  void readsAFileWhoseCollectionsHaveScalarKeys(String yaml) {
    assertEquals(List.of("x"), RepoSettingsParser.parse(yaml, "scalar.yml").ignoredFiles());
  }

  /**
   * #481 review. The alias ceiling counts uses, and a ladder of lists that each name the rung below
   * twice stays under it while expanding to millions of nodes. The cycle walk that only tracked the
   * current path re-walked every shared rung from each parent and took as long as the expansion
   * itself, and convertValue then built it for real; the document has to be refused, and quickly.
   */
  @Test
  void refusesADiamondAliasLadderThatStaysUnderTheAliasCeiling() {
    var yaml = new StringBuilder("l0: &l0 [x, x]\n");
    for (var i = 1; i <= 24; i++) {
      yaml.append("l" + i + ": &l" + i + " [*l" + (i - 1) + ", *l" + (i - 1) + "]\n");
    }
    yaml.append("review:\n  ignored-files: [kept/**]\n");

    assertTimeoutPreemptively(
        Duration.ofSeconds(10),
        () -> assertEquals(RepoSettings.EMPTY, RepoSettingsParser.parse(yaml.toString(), "l.yml")));
  }

  /** A node shared by several parents is sized once; a small document with shared rungs is kept. */
  @Test
  void keepsADocumentWhoseSharedAliasesStaySmall() {
    var yaml = "review: &r\n  ignored-files: [kept/**]\nagain: [*r, *r, [*r, *r]]\n";

    assertEquals(List.of("kept/**"), RepoSettingsParser.parse(yaml, "d.yml").ignoredFiles());
  }

  /**
   * #1959: a repository's withheld-files list is what keeps a file's content from the model, so a
   * failed read of its config must not drop the list the way it drops the other settings.
   */
  @Nested
  class WithheldListWhenTheConfigCannotBeRead {

    private static final String LISTING =
        "review:\n  withheld-files:\n    - \"config/secrets.yml\"\n";

    private void serverError(String path) throws Exception {
      doThrow(
              new HttpException(
                  "server error", 503, "Service Unavailable", "https://api.github.com"))
          .when(repository)
          .getFileContent(path, DEFAULT_BRANCH);
    }

    /** A resolver that read {@link #LISTING} once, with its cache run out. */
    private RepoSettingsResolver afterReadingTheList() throws Exception {
      stubFile(YML, LISTING);
      var resolver = resolver();
      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      currentTimeMs.addAndGet(RepoSettingsResolver.CACHE_TTL_MS + 1);
      return resolver;
    }

    @Test
    void theListReadLastIsUsedWhenTheReadFails() throws Exception {
      var resolver = afterReadingTheList();
      serverError(YML);
      stubMissing(YAML);

      var settings = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(List.of("config/secrets.yml"), settings.withheldFiles());
      assertFalse(settings.withheldFilesUnread());
      assertTrue(settings.ignoredFiles().isEmpty(), "everything else still fails soft");
    }

    @Test
    void theListReadLastIsUsedWhenTheYamlDoesNotParse() throws Exception {
      var resolver = afterReadingTheList();
      stubFile(YML, "review: [unclosed\n  withheld-files: {");

      var settings = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(List.of("config/secrets.yml"), settings.withheldFiles());
      assertFalse(settings.withheldFilesUnread());
    }

    @Test
    void theListReadLastIsUsedWhenItsOwnValueIsNoList() throws Exception {
      var resolver = afterReadingTheList();
      stubFile(YML, "review:\n  withheld-files:\n    nested: true\n");

      var settings = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(List.of("config/secrets.yml"), settings.withheldFiles());
    }

    @Test
    void theListReadLastIsUsedWhenTheRepositoryCannotBeLookedUp() throws Exception {
      var resolver = afterReadingTheList();
      doThrow(new IOException("boom")).when(gitHub).getRepository(anyString());

      var settings = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(List.of("config/secrets.yml"), settings.withheldFiles());
    }

    @Test
    void aConfigThatIsReallyAbsentMeansNoListAndClearsTheOneKept() throws Exception {
      var resolver = afterReadingTheList();
      stubMissing(YML);
      stubMissing(YAML);

      var absent = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      currentTimeMs.addAndGet(RepoSettingsResolver.CACHE_TTL_MS + 1);
      serverError(YML);
      var afterwards = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(RepoSettings.EMPTY, absent);
      assertTrue(afterwards.withheldFiles().isEmpty());
      assertTrue(afterwards.withheldFilesUnread(), "nothing is known of the list any more");
    }

    @Test
    void aConfigThatDropsTheListReplacesTheOneKept() throws Exception {
      var resolver = afterReadingTheList();
      stubFile(YML, "review:\n  ignored-files:\n    - \"docs/**\"\n");
      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      currentTimeMs.addAndGet(RepoSettingsResolver.CACHE_TTL_MS + 1);
      serverError(YML);
      stubMissing(YAML);

      var settings = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertTrue(settings.withheldFiles().isEmpty());
      assertFalse(settings.withheldFilesUnread(), "the repository said it lists none");
    }

    @Test
    void withNoEarlierListAFailedReadSaysTheListIsNotKnown() throws Exception {
      serverError(YML);
      stubMissing(YAML);

      var settings = resolve();

      assertTrue(settings.withheldFiles().isEmpty());
      assertTrue(settings.withheldFilesUnread());
    }

    @Test
    void withNoEarlierListAConfigThatDoesNotParseSaysTheListIsNotKnown() throws Exception {
      stubFile(YML, "review: [unclosed");

      assertTrue(resolve().withheldFilesUnread());
    }

    @Test
    void theListKeptIsOneRepositorysOwn() throws Exception {
      var resolver = afterReadingTheList();
      serverError(YML);
      stubMissing(YAML);

      var other = resolver.resolve(OWNER, "other", DEFAULT_BRANCH, INSTALLATION_ID);

      assertTrue(other.withheldFiles().isEmpty());
      assertTrue(other.withheldFilesUnread());
    }

    @Test
    void onlySoManyListsAreKept() throws Exception {
      stubFile(YML, LISTING);
      var resolver = resolver();
      for (var i = 0; i <= RepoSettingsResolver.MAX_KEPT_WITHHELD_LISTS; i++) {
        resolver.resolve(OWNER, "repo-" + i, DEFAULT_BRANCH, INSTALLATION_ID);
      }
      currentTimeMs.addAndGet(RepoSettingsResolver.CACHE_TTL_MS + 1);
      serverError(YML);
      stubMissing(YAML);

      var oldest = resolver.resolve(OWNER, "repo-0", DEFAULT_BRANCH, INSTALLATION_ID);
      var newest =
          resolver.resolve(
              OWNER,
              "repo-" + RepoSettingsResolver.MAX_KEPT_WITHHELD_LISTS,
              DEFAULT_BRANCH,
              INSTALLATION_ID);

      assertTrue(oldest.withheldFilesUnread(), "the list read longest ago was let go");
      assertEquals(List.of("config/secrets.yml"), newest.withheldFiles());
    }

    @Test
    void aCallerWhoseReadFailedOutrightGetsTheListKeptToo() throws Exception {
      var resolver = afterReadingTheList();

      var kept = resolver.afterFailedRead(OWNER, REPO, INSTALLATION_ID);
      var unknown = resolver.afterFailedRead(OWNER, "other", INSTALLATION_ID);

      assertEquals(List.of("config/secrets.yml"), kept.withheldFiles());
      assertTrue(unknown.withheldFilesUnread());
    }

    @Test
    void withTheFeatureOffNoListIsMissed() {
      when(reviewConfig.repoConfigEnabled()).thenReturn(false);

      assertFalse(resolver().afterFailedRead(OWNER, REPO, INSTALLATION_ID).withheldFilesUnread());
    }
  }

  /** #1959, second round: what else says nothing of a repository's withheld-files list. */
  @Nested
  class WithheldListWhenAConfigIsThereButNotRead {

    private static final String LISTING =
        "review:\n  withheld-files:\n    - \"config/secrets.yml\"\n";
    private static final String OTHER = "review:\n  withheld-files:\n    - \"other/**\"\n";

    private void serverError(String path) throws Exception {
      doThrow(
              new HttpException(
                  "server error", 503, "Service Unavailable", "https://api.github.com"))
          .when(repository)
          .getFileContent(path, DEFAULT_BRANCH);
    }

    private void tooLarge(String path) throws Exception {
      var large = mock(GHContent.class);
      doReturn("none").when(large).getEncoding();
      doReturn(large).when(repository).getFileContent(path, DEFAULT_BRANCH);
    }

    private RepoSettingsResolver afterReadingTheList() throws Exception {
      stubFile(YML, LISTING);
      var resolver = resolver();
      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      currentTimeMs.addAndGet(RepoSettingsResolver.CACHE_TTL_MS + 1);
      return resolver;
    }

    @Test
    void aConfigTooLargeToReadKeepsTheListAndIsRememberedWithIt() throws Exception {
      var resolver = afterReadingTheList();
      tooLarge(YML);
      stubMissing(YAML);

      var settings = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      var again = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(List.of("config/secrets.yml"), settings.withheldFiles());
      assertEquals(settings, again);
      verify(repository, times(2)).getFileContent(YML, DEFAULT_BRANCH);
      currentTimeMs.addAndGet(RepoSettingsResolver.NEGATIVE_CACHE_TTL_MS + 1);
      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(3)).getFileContent(YML, DEFAULT_BRANCH);
    }

    @Test
    void aConfigTooLargeToReadWithNoListKeptSaysTheListIsNotKnown() throws Exception {
      tooLarge(YML);
      stubMissing(YAML);

      assertTrue(resolve().withheldFilesUnread());
    }

    @Test
    void aLaterNameAfterOneTooLargeToReadAddsToTheListKeptAndIsRememberedBriefly()
        throws Exception {
      var resolver = afterReadingTheList();
      tooLarge(YML);
      stubFile(YAML, OTHER);

      var settings = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      var again = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(List.of("config/secrets.yml", "other/**"), settings.withheldFiles());
      assertEquals(settings, again);
      // A file that stays too large is a lasting state: it is not asked for on every review.
      verify(repository, times(1)).getFileContent(YAML, DEFAULT_BRANCH);
      currentTimeMs.addAndGet(RepoSettingsResolver.NEGATIVE_CACHE_TTL_MS + 1);
      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      verify(repository, times(2)).getFileContent(YAML, DEFAULT_BRANCH);
      // The list kept is still the one the first name gave.
      stubMissing(YAML);
      currentTimeMs.addAndGet(RepoSettingsResolver.NEGATIVE_CACHE_TTL_MS + 1);
      assertEquals(
          List.of("config/secrets.yml"),
          resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID).withheldFiles());
    }

    @Test
    void aLaterNameAfterOneThatFailedIsStillNotRemembered() throws Exception {
      serverError(YML);
      stubFile(YAML, OTHER);
      var resolver = resolver();

      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);
      resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      verify(repository, times(2)).getFileContent(YML, DEFAULT_BRANCH);
      assertEquals(0, resolver.cache.size());
    }

    @Test
    void aConfigWithNoContentIsNotReadEither() throws Exception {
      var resolver = afterReadingTheList();
      stubFile(YML, null);
      stubMissing(YAML);

      var settings = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(List.of("config/secrets.yml"), settings.withheldFiles());
    }

    @Test
    void aLaterNameReadAfterOneThatFailedAddsToTheListKeptAndReplacesNothing() throws Exception {
      var resolver = afterReadingTheList();
      serverError(YML);
      stubFile(YAML, OTHER);

      var settings = resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID);

      assertEquals(List.of("config/secrets.yml", "other/**"), settings.withheldFiles());
      assertFalse(settings.withheldFilesUnread());
      assertEquals(0, resolver.cache.size(), "not the repository's answer, so not remembered");
      // The list kept is still the one the first name gave.
      stubMissing(YAML);
      assertEquals(
          List.of("config/secrets.yml"),
          resolver.resolve(OWNER, REPO, DEFAULT_BRANCH, INSTALLATION_ID).withheldFiles());
    }

    @Test
    void aLaterNameReadAfterOneThatFailedWithNoListKeptIsMarkedToo() throws Exception {
      serverError(YML);
      stubFile(YAML, OTHER);

      var settings = resolve();

      assertEquals(List.of("other/**"), settings.withheldFiles());
      assertTrue(settings.withheldFilesUnread(), "what the first name lists is not known");
    }

    @ParameterizedTest
    @ValueSource(strings = {"review:\n  - withheld-files\n", "review: text\n", "review: 3\n"})
    void aReviewKeyThatIsNoMappingSaysNothingOfTheList(String yaml) throws Exception {
      stubFile(YML, yaml);

      assertTrue(resolve().withheldFilesUnread(), yaml);
    }

    @Test
    void aReviewKeyWithNoValueListsNothing() throws Exception {
      stubFile(YML, "review:\nother: 1\n");

      assertFalse(resolve().withheldFilesUnread());
    }
  }
}
