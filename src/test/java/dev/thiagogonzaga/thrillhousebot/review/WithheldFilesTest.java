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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CapturedLog;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver.ResolvedInstructions;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import java.util.List;
import java.util.logging.Level;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** #1959: which files have their content withheld from the model, and what is left of them. */
class WithheldFilesTest {

  private final CredentialFiles credentials = new CredentialFiles(1959);

  private static WithheldFiles.Globs defaults() {
    return new WithheldFiles(CredentialFiles.defaultPatterns()).forRepository(RepoSettings.EMPTY);
  }

  private static RepoSettings adding(String... patterns) {
    return new RepoSettings(
        List.of(), List.of(), "", null, ".github/thrillhousebot.yml", "", List.of(patterns));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        ".env",
        "services/api/.env",
        ".env.production",
        ".env.local",
        ".npmrc",
        "web/.npmrc",
        ".netrc",
        ".pypirc",
        "deploy/id_rsa",
        "id_dsa",
        "keys/id_ecdsa",
        "id_ed25519",
        "tls/server.key",
        "certs/client.p12",
        "certs/client.pfx",
        "android/release.jks"
      })
  void theDefaultListWithholdsCredentialFilesAtAnyDepth(String path) {
    assertTrue(defaults().withholds(path), path);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        ".env.example",
        ".env.sample",
        ".env.template",
        "services/api/.env.example",
        "src/App.java",
        "certs/server.pem",
        "id_rsa.pub",
        "docs/env.md",
        "README.md"
      })
  void theExampleFilesAndEveryOtherFileAreReviewedAsBefore(String path) {
    assertFalse(defaults().withholds(path), path);
  }

  @Test
  void aNullPathIsNotWithheld() {
    assertFalse(defaults().withholds((String) null));
    assertFalse(defaults().withholds((FileDiff) null));
  }

  @Test
  void aScreenedFileKeepsItsLinesAndNoneOfItsText() {
    var env = credentials.added(CredentialFiles.ENV);

    var screened = defaults().screen(List.of(env));

    var copy = screened.files().getFirst();
    assertTrue(copy.withheld());
    assertEquals("@@ -0,0 +1,4 @@\n+\n+\n+\n+", copy.patch());
    assertEquals(env.additions(), copy.additions());
    assertEquals(env.status(), copy.status());
    credentials.assertNoneIn("the screened file", copy.toString());
    // The file as GitHub gave it stays apart, marked so that no formatter renders it either.
    var original = screened.originals().getFirst();
    assertEquals(env.patch(), original.patch());
    assertTrue(original.withheld());
  }

  @Test
  void aListWithNoWithheldFileIsReturnedAsItIs() {
    var files = List.of(CredentialFiles.added("src/App.java", "class App {}"));

    var screened = defaults().screen(files);

    assertSame(files.getFirst(), screened.files().getFirst());
    assertTrue(screened.originals().isEmpty());
    assertTrue(defaults().screen(null).files().isEmpty());
  }

  @Test
  void aHunkHeaderLosesTheLineGitWritesAfterIt() {
    var patch =
        "@@ -3,2 +3,3 @@ API_TOKEN=first\n context\n-removed\n+added\n\\ No newline at end of file";

    assertEquals(
        "@@ -3,2 +3,3 @@\n \n-\n+\n\\ No newline at end of file", WithheldFiles.skeleton(patch));
    assertEquals("@@", WithheldFiles.skeleton("@@ broken"));
    assertEquals("\n", WithheldFiles.skeleton("stray text\n"));
    assertNull(WithheldFiles.skeleton(null));
    assertEquals("", WithheldFiles.skeleton(""));
  }

  @Test
  void aFileRenamedIntoTheListIsWithheld() {
    var renamed =
        FileDiff.builder(".env")
            .status("renamed")
            .previousFilename("settings.txt")
            .additions(1)
            .changes(1)
            .patch("@@ -1 +1,2 @@\n KEEP=1\n+API_TOKEN=x")
            .build();

    assertTrue(defaults().screen(List.of(renamed)).files().getFirst().withheld());
  }

  @Test
  void aFileRenamedOutOfTheListIsWithheld() {
    var renamed =
        FileDiff.builder("settings.txt")
            .status("renamed")
            .previousFilename(".env")
            .additions(1)
            .changes(1)
            .patch("@@ -1 +1,2 @@\n KEEP=1\n+API_TOKEN=x")
            .build();

    var copy = defaults().screen(List.of(renamed)).files().getFirst();

    assertTrue(copy.withheld());
    assertFalse(copy.patch().contains("API_TOKEN"));
  }

  @Test
  void aRepositoryAddsPatternsAndCannotTakeOneAway() {
    var globs =
        new WithheldFiles(CredentialFiles.defaultPatterns())
            .forRepository(adding("config/secrets.yml", "!.env"));

    assertTrue(globs.withholds("config/secrets.yml"));
    assertTrue(globs.withholds(".env"));
    assertFalse(globs.withholds("config/app.yml"));
    assertFalse(defaults().withholds("config/secrets.yml"));
  }

  @Test
  void anEmptyListWithholdsNothing() {
    var none = new WithheldFiles(List.of()).forRepository(RepoSettings.EMPTY);
    var files = credentials.added();

    assertFalse(none.withholds(".env"));
    assertSame(files.getFirst(), none.screen(files).files().getFirst());
    assertTrue(
        new WithheldFiles(List.of()).forRepository(null).screen(files).originals().isEmpty());
    assertTrue(WithheldFiles.Globs.NONE.screen(files).originals().isEmpty());
  }

  @Test
  void aListThatIsNotThereWithholdsNothing() {
    assertFalse(new WithheldFiles(null).forRepository(RepoSettings.EMPTY).withholds(".env"));
    assertTrue(new WithheldFiles(null).forRepository(RepoSettings.EMPTY).isEmpty());
    assertFalse(defaults().isEmpty());
  }

  @Test
  void anOperatorCanReplaceTheList() {
    var replaced = new WithheldFiles(List.of("*.tfvars")).forRepository(RepoSettings.EMPTY);

    assertTrue(replaced.withholds("prod.tfvars"));
    assertFalse(replaced.withholds(".env"));
  }

  @Test
  void theScanReadsTheReviewableFilesWithTheirContentPutBack() {
    var app = CredentialFiles.added("src/App.java", "class App {}");
    var screened = defaults().screen(List.of(app, credentials.added(CredentialFiles.ENV)));

    // An ignored file is not reviewable, so it stays out even when it is withheld too.
    assertEquals(List.of(app), screened.scanning(List.of(app)).scanFiles());
    var scanned = screened.scanning(screened.files()).scanFiles();
    assertEquals(credentials.added(CredentialFiles.ENV).patch(), scanned.get(1).patch());
    assertSame(app, scanned.getFirst());
    assertEquals(List.of(".env"), screened.namesAmong(screened.files()));
    assertSame(screened.files(), WithheldFiles.Screened.NONE.withKeyNames(screened.files()));
  }

  @Test
  void theKeysOfASettingsFileAreKeptByNameOnly() {
    var env =
        CredentialFiles.added(
            ".env",
            "# comment\nexport THRILLHOUSEBOT_API_TOKEN=first\nWEBHOOK_DEDUP_TTL: second\nplain");
    var screened = defaults().screen(List.of(env));

    var names = screened.withKeyNames(screened.files()).getFirst();

    assertEquals(
        "@@ -0,0 +1,4 @@\n+\n+THRILLHOUSEBOT_API_TOKEN\n+WEBHOOK_DEDUP_TTL\n+", names.patch());
    assertTrue(names.withheld());
  }

  @Test
  void aKeyFileWithNoPatchKeepsNone() {
    var key = FileDiff.builder("release.jks").status("added").build();
    var screened = defaults().screen(List.of(key));

    assertNull(screened.files().getFirst().patch());
    assertNull(screened.withKeyNames(screened.files()).getFirst().patch());
  }

  @Test
  void aKeyFileIsKnownByItsName() {
    assertTrue(WithheldFiles.isKeyFile("deploy/id_rsa"));
    assertTrue(WithheldFiles.isKeyFile("id_ed25519"));
    assertTrue(WithheldFiles.isKeyFile("tls/server.key"));
    assertTrue(WithheldFiles.isKeyFile("a.p12"));
    assertTrue(WithheldFiles.isKeyFile("a.pfx"));
    assertTrue(WithheldFiles.isKeyFile("a.jks"));
    assertFalse(WithheldFiles.isKeyFile(".env"));
    assertFalse(WithheldFiles.isKeyFile("id_rsa.pub"));
    assertFalse(WithheldFiles.isKeyFile(null));
  }

  @Test
  void anInstructionsFileOnTheListIsNotUsed() {
    var globs = new WithheldFiles(List.of("AGENTS.md")).forRepository(RepoSettings.EMPTY);
    var resolved = new ResolvedInstructions("Follow the style guide.", "AGENTS.md");
    var other = new ResolvedInstructions("Follow the style guide.", ".github/thrillhousebot.md");

    assertSame(ResolvedInstructions.EMPTY, globs.instructions(resolved));
    assertSame(other, globs.instructions(other));
    assertSame(ResolvedInstructions.EMPTY, globs.instructions(ResolvedInstructions.EMPTY));
    assertNull(globs.instructions(null));
  }

  @Test
  void theProjectStackIsLeftOutWhenAManifestIsOnTheList() {
    var globs = new WithheldFiles(List.of("pom.xml")).forRepository(RepoSettings.EMPTY);

    assertEquals("", globs.projectStack("Maven: quarkus"));
    assertEquals("Maven: quarkus", defaults().projectStack("Maven: quarkus"));
    assertEquals("", globs.projectStack(""));
    assertNull(globs.projectStack(null));
  }

  private static SecurityScan.WithheldCoverage checked(List<String> names) {
    return new SecurityScan.WithheldCoverage(names, List.of(), List.of());
  }

  @Test
  void theScopeNoteNamesTheFilesAndCountsTheRestPastItsCap() {
    assertEquals("", WithheldFiles.formatScopeNote(checked(List.of())));
    assertEquals(
        "1 file checked by fixed rules only: the content is withheld from AI review by"
            + " configuration (.env)\n",
        WithheldFiles.formatScopeNote(checked(List.of(".env"))));
    var many =
        IntStream.range(0, WithheldFiles.NAMES_CAP + 2).mapToObj(i -> "k" + i + ".key").toList();

    var note = WithheldFiles.formatScopeNote(checked(many));

    assertTrue(note.startsWith("32 files checked by fixed rules only"), note);
    assertTrue(note.endsWith("k29.key, and 2 more)\n"), note);
  }

  @Test
  void theScopeNoteSaysWhichFilesWereNotChecked() {
    var note =
        WithheldFiles.formatScopeNote(
            new SecurityScan.WithheldCoverage(
                List.of(), List.of("a.jks", "b.jks"), List.of("test/fixtures/.env")));

    assertEquals(
        "2 files withheld from AI review by configuration and not checked: GitHub provided no"
            + " diff content for them (a.jks, b.jks)\n"
            + "1 file withheld from AI review by configuration and not checked:"
            + " `REVIEW_SECURITY_SCAN_SKIPPED_FILES` lists it (test/fixtures/.env)\n",
        note);
  }

  @ParameterizedTest
  @ValueSource(strings = {".ENV", "deploy/ID_RSA", "tls/server.KEY", "android/Store.JKS", ".Npmrc"})
  void theListMatchesWithoutRegardToCase(String path) {
    assertTrue(defaults().withholds(path), path);
  }

  @Test
  void aRepositorysPatternMatchesWithoutRegardToCaseToo() {
    var globs =
        new WithheldFiles(CredentialFiles.defaultPatterns())
            .forRepository(adding("Config/Secrets.YML"));

    assertTrue(globs.withholds("config/secrets.yml"));
    assertTrue(globs.withholds("CONFIG/SECRETS.YML"));
  }

  @Test
  void aKeyFileIsKnownByItsNameInAnyCase() {
    assertTrue(WithheldFiles.isKeyFile("deploy/ID_RSA"));
    assertTrue(WithheldFiles.isKeyFile("tls/server.KEY"));
    assertTrue(WithheldFiles.isKeyFile("store.Jks"));
  }

  @Test
  void aBadPatternIsReportedUnderItsOwnKey() {
    try (var log = CapturedLog.of(ReviewDiffFormatter.class)) {
      new WithheldFiles(List.of("!.env", "/", "[unclosed", "x".repeat(501)));

      var warnings = String.join("\n", log.at(Level.WARNING));
      assertEquals(4, log.at(Level.WARNING).size(), warnings);
      assertFalse(warnings.contains("ignore glob"), warnings);
      assertFalse(warnings.contains("ignored-files"), warnings);
      assertTrue(warnings.contains("withheld-files"), warnings);
    }
  }
}
