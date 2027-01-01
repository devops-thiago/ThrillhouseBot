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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.RepoSettings;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #1959: the fixed rules on files whose content is withheld from the model. They report a key file
 * a pull request adds and an added line that writes out a credential, with the secret scan on or
 * off, never beside the scan's own finding on the file, and never with a value.
 */
class WithheldFileRulesTest {

  private static final List<String> SKIPPED = List.of("**/fixtures/**");

  private final CredentialFiles credentials = new CredentialFiles(1959);
  private final FakeCredentials fake = new FakeCredentials(59);

  private static SecurityScan scan(boolean secrets) {
    return new SecurityScan(secrets, false, 3.5, SKIPPED, "key material");
  }

  /** What the scan is handed: the reviewable files with the withheld ones as GitHub gave them. */
  private static List<FileDiff> scanFiles(FileDiff... files) {
    var screened =
        new WithheldFiles(CredentialFiles.defaultPatterns())
            .forRepository(RepoSettings.EMPTY)
            .screen(List.of(files));
    return screened.scanning(screened.files()).scanFiles();
  }

  private static List<ReviewResponse.Finding> raised(boolean secrets, FileDiff... files) {
    return scan(secrets).scan(scanFiles(files)).detections().stream()
        .map(SecurityScan.Detection::finding)
        .toList();
  }

  private static ReviewResponse merged(
      SecurityScan scan, List<FileDiff> files, List<ReviewResponse.Finding> previous) {
    return scan.merge(
        ReviewResponse.builder().build(), scan.scan(files), previous, Set.of(), List.of());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aPrivateKeyFileThePullRequestAddsIsReported(boolean secretScan) {
    // GitHub gives no patch for a binary key store: the name and the status are enough.
    var key = FileDiff.builder("certs/release.p12").status("added").sha("aaa").build();

    var findings = raised(secretScan, key);

    assertEquals(1, findings.size());
    var finding = findings.getFirst();
    assertEquals("Security scan: key file added", finding.title());
    assertEquals("high", finding.risk());
    assertEquals("certs/release.p12", finding.file());
    assertEquals(1, finding.line());
    assertNull(finding.suggestionOld());
    assertTrue(SecurityScan.raisedByScan(finding.title(), finding.description()));
  }

  @Test
  void aTextKeyFileIsReportedOnceWhicheverRuleReadsIt() {
    var key = credentials.added(CredentialFiles.KEY);

    var off = raised(false, key);
    var on = raised(true, key);

    assertEquals(
        List.of("Security scan: key file added"), off.stream().map(f -> f.title()).toList());
    // With the scan on its private key rule reports the file, and the fixed rule adds nothing.
    assertEquals(1, on.size());
    assertEquals(SecurityRule.PRIVATE_KEY, SecurityRule.fromTitle(on.getFirst().title()));
  }

  @Test
  void aSettingsFileWithACredentialIsReportedWithTheScanOff() throws Exception {
    var findings = raised(false, credentials.added(CredentialFiles.ENV));

    assertEquals(1, findings.size());
    var finding = findings.getFirst();
    assertEquals("Security scan: credential written out in a settings file", finding.title());
    assertEquals("high", finding.risk());
    // The first line read as writing out a credential: the password in the database URL.
    assertEquals(2, finding.line());
    credentials.assertNoneIn("the finding", TestMappers.strict().writeValueAsString(finding));
    assertFalse(finding.description().contains("…"), "no redacted form of a value either");
  }

  @Test
  void aSettingsFileIsNotReportedTwiceWithTheScanOn() {
    var env =
        CredentialFiles.added(
            ".env", "API_TOKEN=" + fake.githubToken() + "\nPAYMENTS_KEY=" + fake.stripeLiveKey());

    var findings = raised(true, env);

    assertEquals(2, findings.size());
    assertTrue(
        findings.stream()
            .allMatch(
                f -> SecurityRule.fromTitle(f.title()).category() == SecurityRule.Category.SECRET),
        "only the scan's own findings");
  }

  @Test
  void aCredentialTheScanDoesNotMatchIsStillReportedWithTheScanOn() {
    // No quotes and no known format: the scrub reads it, the scan's rules do not.
    var env = CredentialFiles.added(".env", "DB_PASSWORD=" + fake.genericSecret(14));

    var findings = raised(true, env);

    assertEquals(
        List.of("Security scan: credential written out in a settings file"),
        findings.stream().map(f -> f.title()).toList());
  }

  @Test
  void aRegistryAddressOrAnInterpolationIsNoCredential() {
    var npmrc =
        CredentialFiles.added(
            ".npmrc",
            "registry=https://registry.npmjs.org/\n//registry.npmjs.org/:_authToken=${NPM_TOKEN}");
    var env = CredentialFiles.added(".env", "API_TOKEN=${API_TOKEN}\nLOG_LEVEL=debug");

    assertTrue(raised(false, npmrc, env).isEmpty());
    assertTrue(raised(true, npmrc, env).isEmpty());
  }

  @Test
  void aRemovedFileRaisesNothing() {
    var text = credentials.content(CredentialFiles.ENV);
    var removed =
        FileDiff.builder(".env")
            .status("removed")
            .deletions(4)
            .patch("@@ -1,4 +0,0 @@\n-" + text.replace("\n", "\n-"))
            .build();
    var removedKey = FileDiff.builder("id_rsa").status("removed").build();

    assertTrue(raised(false, removed, removedKey).isEmpty());
  }

  @Test
  void onlyAnAddedLineCountsInAFileThatIsChanged() {
    var kept = "DB_PASSWORD=" + fake.genericSecret(14);
    var gone = "OLD_PASSWORD=" + fake.genericSecret(14);
    var unchanged =
        FileDiff.builder(".env")
            .status("modified")
            .additions(1)
            .deletions(1)
            .patch("@@ -1,2 +1,2 @@\n " + kept + "\n-" + gone + "\n+LOG_LEVEL=debug")
            .build();
    var changed =
        unchanged.toBuilder()
            .patch("@@ -1,2 +1,3 @@\n " + kept + "\n-" + gone + "\n+LOG_LEVEL=debug\n+" + gone)
            .build();

    assertTrue(raised(false, unchanged).isEmpty());
    assertEquals(3, raised(false, changed).getFirst().line());
  }

  @Test
  void aFindingOfAnotherKindOnTheFileDoesNotStandInForTheRule() {
    // The infrastructure rules read a withheld file too, and say nothing about its credentials.
    var manifest =
        CredentialFiles.added(
            "deploy/pod.key", "securityContext:\n  privileged: true\npassword: unused");
    var yaml =
        FileDiff.builder("deploy/secrets.yaml")
            .status("added")
            .additions(2)
            .patch("@@ -0,0 +1,2 @@\n+  privileged: true\n+password: " + fake.genericSecret(14))
            .build();
    var scan = new SecurityScan(false, true, 3.5, SKIPPED, "key material");
    var withheld =
        new WithheldFiles(List.of("*.key", "deploy/secrets.yaml"))
            .forRepository(RepoSettings.EMPTY)
            .screen(List.of(manifest, yaml));

    var rules =
        scan.scan(withheld.scanning(withheld.files()).scanFiles()).detections().stream()
            .map(SecurityScan.Detection::rule)
            .toList();

    assertEquals(
        List.of(
            SecurityRule.KEY_FILE_ADDED,
            SecurityRule.PRIVILEGED_CONTAINER,
            SecurityRule.CREDENTIAL_FILE),
        rules);
  }

  @Test
  void aKeyFileThatIsOnlyChangedIsNotReportedAsAdded() {
    var modified = FileDiff.builder("tls/server.key").status("modified").build();

    assertTrue(raised(false, modified).isEmpty());
  }

  @Test
  void theAllowMarkerWaivesALineAndTheScopeNoteListsIt() {
    var env =
        CredentialFiles.added(
            ".env",
            "DB_PASSWORD=" + fake.genericSecret(14) + " # " + SecurityScan.ALLOW_SECRET_MARKER);
    var scan = scan(false);
    var files = scanFiles(env);

    assertTrue(scan.scan(files).detections().isEmpty());
    assertEquals(
        "1 line the security scan matched was not reported because of an allow marker; check that"
            + " each is a deliberate exemption (`.env:1` by `thrillhousebot:allow-secret`)\n",
        scan.formatWaivers(files));
  }

  @Test
  void theScansSkippedFilesAreNotReported() {
    var fixture =
        CredentialFiles.added("test/fixtures/.env", "DB_PASSWORD=" + fake.genericSecret(14));
    var fixtureKey = FileDiff.builder("test/fixtures/id_rsa").status("added").build();

    assertTrue(raised(false, fixture, fixtureKey).isEmpty());
  }

  @Test
  void aFileThatIsNotWithheldIsLeftToTheScan() {
    // The same line in a file off the list raises nothing with the scan off, as before.
    var other = CredentialFiles.added("config/app.conf", "DB_PASSWORD=" + fake.genericSecret(14));
    var scan = scan(false);

    assertTrue(scan.scan(List.of(other)).detections().isEmpty());
    assertTrue(scan.scan(List.of(other)).scannedFiles().isEmpty());
    assertEquals("", scan.formatWaivers(List.of()));
    assertEquals("", scan.formatWaivers(null));
  }

  @Test
  void aSecondRoundDoesNotRaiseTheFindingAgainWhileItIsOpen() {
    var scan = scan(false);
    var files = scanFiles(credentials.added(CredentialFiles.ENV));
    var first = merged(scan, files, List.of());

    var second = merged(scan, files, first.findings());

    assertEquals(1, first.findings().size());
    assertTrue(second.findings().isEmpty());
    assertEquals(1, second.previousFindingsStatus().size());
    assertEquals("unresolved", second.previousFindingsStatus().getFirst().status());
  }

  @Test
  void theFindingIsClosedOnceTheCredentialIsGone() {
    var scan = scan(false);
    var first = merged(scan, scanFiles(credentials.added(CredentialFiles.ENV)), List.of());
    var cleaned = scanFiles(CredentialFiles.added(".env", "API_TOKEN=${API_TOKEN}"));

    var second = merged(scan, cleaned, first.findings());

    assertTrue(second.findings().isEmpty());
    assertEquals("resolved", second.previousFindingsStatus().getFirst().status());
  }

  @Test
  void anOpenFindingOfAnEarlierRoundIsNotRaisedAgain() {
    var scan = scan(false);
    var files = scanFiles(credentials.added(CredentialFiles.ENV));
    var earlier = merged(scan, files, List.of()).findings();

    var later =
        scan.merge(
            ReviewResponse.builder().build(), scan.scan(files), List.of(), Set.of(), earlier);

    assertTrue(later.findings().isEmpty());
  }

  @Test
  void aDeclineStandsForTheSameContentAndLapsesForAnotherValue() {
    var scan = scan(false);
    var files = scanFiles(credentials.added(CredentialFiles.ENV));
    var declined = merged(scan, files, List.of()).findings();
    var declines = new SecurityScan.Declines(declined, false);

    var same =
        scan.merge(
            ReviewResponse.builder().build(),
            scan.scan(files),
            List.of(),
            Set.of(),
            List.of(),
            declines);
    var other =
        scan.merge(
            ReviewResponse.builder().build(),
            scan.scan(
                scanFiles(CredentialFiles.added(".env", "DB_PASSWORD=" + fake.alnum(16) + "1"))),
            List.of(),
            Set.of(),
            List.of(),
            declines);

    assertTrue(same.findings().isEmpty());
    assertEquals(1, other.findings().size());
  }

  @Test
  void anotherKeyUnderTheSameNameIsAnotherFinding() {
    var first = raised(false, FileDiff.builder("id_rsa").status("added").sha("aaa").build());
    var second = raised(false, FileDiff.builder("id_rsa").status("added").sha("bbb").build());
    var unnamed = raised(false, FileDiff.builder("id_rsa").status("added").build());

    assertNotEquals(
        SecurityScan.fingerprintOf(first.getFirst().description()),
        SecurityScan.fingerprintOf(second.getFirst().description()));
    assertEquals(8, SecurityScan.fingerprintOf(unnamed.getFirst().description()).length());
  }

  @Test
  void aModelFindingAboutTheSameFileCollapsesIntoTheRules() {
    var scan = scan(false);
    var files = scanFiles(credentials.added(CredentialFiles.ENV));
    var guess =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(".env")
            .line(1)
            .title("Committed .env file may hold secrets")
            .description("An environment file is committed.")
            .build();
    var unrelated =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("medium")
            .file(".env")
            .line(1)
            .title("File has no trailing newline")
            .description("Add one.")
            .build();
    var elsewhere =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("medium")
            .title("The description names no secrets policy")
            .description("It should.")
            .build();
    var response = ReviewResponse.builder().findings(List.of(guess, unrelated, elsewhere)).build();

    var merged = scan.merge(response, scan.scan(files), List.of(), Set.of(), List.of());

    assertEquals(
        List.of(
            "File has no trailing newline",
            "The description names no secrets policy",
            "Security scan: credential written out in a settings file"),
        merged.findings().stream().map(ReviewResponse.Finding::title).toList());
  }

  @Test
  void theScrubKnowsTheValuesOfAWithheldFile() {
    // The pull request's text can repeat a value: what the bot writes must not.
    var scan = scan(false);
    var files = scanFiles(credentials.added(CredentialFiles.NPMRC));
    var token = credentials.values().get(4);
    var response =
        ReviewResponse.builder()
            .findings(
                List.of(
                    ReviewResponse.Finding.builder()
                        .risk("low")
                        .confidence("high")
                        .file("README.md")
                        .line(1)
                        .title("README shows a token")
                        .description("The README repeats " + token + " as an example.")
                        .build()))
            .build();

    var merged = scan.merge(response, scan.scan(files), List.of(), Set.of(), List.of());

    assertFalse(merged.findings().getFirst().description().contains(token));
  }

  // ---- Rework round 1 ----

  @ParameterizedTest
  @ValueSource(strings = {"renamed", "copied"})
  void aFileRenamedOrCopiedOntoAKeyFileNameCountsAsAdded(String status) {
    var key = FileDiff.builder("deploy/id_rsa").status(status).previousFilename("old.txt").build();
    var moved = FileDiff.builder("keys/id_rsa").status(status).previousFilename("id_rsa").build();

    assertEquals(
        List.of("Security scan: key file added"),
        raised(false, key).stream().map(f -> f.title()).toList());
    assertTrue(raised(false, moved).isEmpty(), "a key file that only moved was there before");
  }

  @Test
  void aCredentialNoSecretRuleReportsIsStillReportedBesideOneThatIs() {
    var env =
        CredentialFiles.added(
            ".env", "API_TOKEN=" + fake.githubToken() + "\nDB_PASSWORD=" + fake.genericSecret(14));

    var findings = raised(true, env);

    assertEquals(2, findings.size());
    assertEquals(SecurityRule.GITHUB_TOKEN, SecurityRule.fromTitle(findings.get(0).title()));
    assertEquals(1, findings.get(0).line());
    assertEquals(
        "Security scan: credential written out in a settings file", findings.get(1).title());
    assertEquals(2, findings.get(1).line());
  }

  @Test
  void aPasswordInAUrlIsACredentialAndAUrlWithoutOneIsNot() {
    var env =
        CredentialFiles.added(
            ".env",
            "API_URL=https://api.internal:8443/v1\nCACHE_URL=redis://app:${CACHE_PASSWORD}@cache/0\n"
                + "DATABASE_URL=postgres://app:sunshine@db/orders");

    var findings = raised(false, env);

    assertEquals(1, findings.size());
    assertEquals(3, findings.getFirst().line());
    assertFalse(findings.toString().contains("sunshine"));
  }

  @Test
  void theRulesFindingStaysOpenWhenALineASecretRuleReportsIsAdded() {
    var scan = scan(true);
    var password = "DB_PASSWORD=" + fake.genericSecret(14);
    var first = merged(scan, scanFiles(CredentialFiles.added(".env", password)), List.of());
    var withToken =
        scanFiles(CredentialFiles.added(".env", password + "\nAPI_TOKEN=" + fake.githubToken()));

    var second = merged(scan, withToken, first.findings());

    assertEquals(1, first.findings().size());
    assertEquals("unresolved", second.previousFindingsStatus().getFirst().status());
    assertEquals(1, second.findings().size(), "only the token is new");
    assertEquals(
        SecurityRule.GITHUB_TOKEN, SecurityRule.fromTitle(second.findings().getFirst().title()));
  }

  @Test
  void aKeyFileTheSecretRuleReportsGetsNoSecondFindingForTheSameKey() {
    var findings = raised(true, credentials.added(CredentialFiles.KEY));

    assertEquals(1, findings.size());
    assertEquals(SecurityRule.PRIVATE_KEY, SecurityRule.fromTitle(findings.getFirst().title()));
  }

  @Test
  void aSecretRulesFindingOnAWithheldFileNamesTheRuleAndNothingOfTheValue() throws Exception {
    var env =
        CredentialFiles.added(
            ".env",
            "API_TOKEN=" + fake.githubToken() + "\nDB_PASSWORD=\"" + fake.genericSecret(20) + "\"");

    var findings = raised(true, env);

    assertEquals(
        List.of("Security scan: hardcoded GitHub token", "Security scan: hardcoded credential"),
        findings.stream().map(f -> f.title()).toList());
    for (var finding : findings) {
      var stored = TestMappers.strict().writeValueAsString(finding);
      assertFalse(stored.contains("…"), "no first characters: " + finding.title());
      assertFalse(stored.contains(" chars"), "no length: " + finding.title());
      assertFalse(stored.contains("DB_PASSWORD"), "no key name: " + finding.title());
      assertNull(finding.suggestionOld());
      assertNull(finding.suggestionNew());
      assertTrue(SecurityScan.raisedByScan(finding.title(), finding.description()));
      assertEquals(
          SecurityRule.Category.SECRET, SecurityRule.fromTitle(finding.title()).category());
    }
  }

  @Test
  void theSameRuleOnAFileThatIsNotWithheldStillShowsItsRedactedForm() {
    var scan = scan(true);
    var other = CredentialFiles.added("config/app.conf", "API_TOKEN=" + fake.githubToken());

    var title = scan.scan(List.of(other)).detections().getFirst().finding().title();

    assertTrue(title.startsWith("Security scan: hardcoded GitHub token (ghp_…, "), title);
  }

  @Test
  void twoTokensOnOneWithheldFileAreFollowedApartAcrossRounds() {
    var scan = scan(true);
    var first = "API_TOKEN=" + fake.githubToken();
    var second = "DEPLOY_TOKEN=" + fake.githubToken();
    var both = scanFiles(CredentialFiles.added(".env", first + "\nLOG_LEVEL=debug\n" + second));
    var raisedFirst = merged(scan, both, List.of());

    var unchanged = merged(scan, both, raisedFirst.findings());
    var oneLeft =
        merged(
            scan,
            scanFiles(CredentialFiles.added(".env", "LOG_LEVEL=debug\n" + second)),
            raisedFirst.findings());

    assertEquals(2, raisedFirst.findings().size());
    assertTrue(unchanged.findings().isEmpty());
    assertEquals(
        List.of("unresolved", "unresolved"),
        unchanged.previousFindingsStatus().stream().map(status -> status.status()).toList());
    assertTrue(oneLeft.findings().isEmpty());
    assertEquals(
        List.of("unresolved", "resolved"),
        oneLeft.previousFindingsStatus().stream()
            .sorted(
                java.util.Comparator.comparing(
                    status -> status.status(), java.util.Comparator.reverseOrder()))
            .map(status -> status.status())
            .toList());
  }

  @Test
  void aDeclineOfOneTokenCoversThatTokenAndNotAnotherOnTheFile() {
    var scan = scan(true);
    var first = "API_TOKEN=" + fake.githubToken();
    var files = scanFiles(CredentialFiles.added(".env", first));
    var declined = merged(scan, files, List.of()).findings();
    var declines = new SecurityScan.Declines(declined, false);
    var withAnother =
        scanFiles(CredentialFiles.added(".env", first + "\nDEPLOY_TOKEN=" + fake.githubToken()));

    var later =
        scan.merge(
            ReviewResponse.builder().build(),
            scan.scan(withAnother),
            List.of(),
            Set.of(),
            List.of(),
            declines);

    assertEquals(1, later.findings().size());
    assertEquals(2, later.findings().getFirst().line());
  }

  @Test
  void aPrivateKeyInsideASettingsFileIsReportedOnceByWhicheverRuleReadsIt() {
    var env =
        CredentialFiles.added(
            ".env", "LOG_LEVEL=debug\n" + credentials.content(CredentialFiles.KEY));

    var off = raised(false, env);
    var on = raised(true, env);

    assertEquals(
        List.of("Security scan: credential written out in a settings file"),
        off.stream().map(f -> f.title()).toList());
    assertEquals(2, off.getFirst().line());
    // The private key rule reports the header's line, and with it the lines of the key's body.
    assertEquals(
        List.of("Security scan: hardcoded private key"), on.stream().map(f -> f.title()).toList());
  }

  @Test
  void aFindingStoredUnderTheEarlierTitleIsKnownAgainAfterTheUpgrade() {
    // A round stored before this file's findings lost their redacted form holds the longer title.
    var scan = scan(true);
    var token = fake.githubToken();
    var files = scanFiles(CredentialFiles.added(".env", "API_TOKEN=" + token));
    var now = scan.scan(files).detections().getFirst().finding();
    var stored =
        now.toBuilder()
            .title(now.title() + " (" + token.substring(0, 4) + "…, " + token.length() + " chars)")
            .build();

    var next = merged(scan, files, List.of(stored));

    assertTrue(next.findings().isEmpty(), "not raised a second time under the new title");
    assertEquals("unresolved", next.previousFindingsStatus().getFirst().status());
  }
}
