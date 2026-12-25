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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #60: merging the deterministic security scan into a review — the findings it raises, the model
 * findings it drops or scrubs, the previous-round statuses it sets, and that a matched secret never
 * reaches any text the bot stores or posts.
 */
class SecurityScanTest {

  private static final List<String> SKIPPED =
      List.of("**/fixtures/**", "**/testdata/**", "**/*.snap");

  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  private final FakeCredentials fake = new FakeCredentials(6060);

  private static SecurityScan scan(boolean secrets, boolean iac) {
    return new SecurityScan(secrets, iac, 3.5, SKIPPED);
  }

  /** A file the pull request adds, one patch line per argument. */
  private static FileDiff added(String name, String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return FileDiff.builder(name)
        .status("added")
        .additions(lines.length)
        .changes(lines.length)
        .patch(sb.toString())
        .build();
  }

  private static ReviewResponse.Finding modelFinding(
      String file, int line, String title, String description) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("high")
        .file(file)
        .line(line)
        .title(title)
        .description(description)
        .suggestionOld("old")
        .suggestionNew("new")
        .build();
  }

  private static ReviewResponse response(ReviewResponse.Finding... findings) {
    return ReviewResponse.builder().findings(List.of(findings)).build();
  }

  private static ReviewResponse merge(
      SecurityScan scan, ReviewResponse response, List<FileDiff> files) {
    return scan.merge(response, scan.scan(files), List.of(), Set.of());
  }

  /** Every text the bot stores or posts for a finding set: persisted JSON and each comment body. */
  private static String everySurface(ReviewResponse response) throws Exception {
    var sb = new StringBuilder(TestMappers.strict().writeValueAsString(response));
    var formatter = new SuggestionFormatter();
    for (var finding : response.findings()) {
      sb.append('\n')
          .append(formatter.formatReviewComment(Finding.fromAiResponse(finding), true, 1));
    }
    return sb.toString();
  }

  // --- raising ---

  @Test
  void bothHalvesOffLeavesTheResponseUntouched() {
    var response = response(modelFinding("a.java", 1, "t", "d"));
    var ctx = context(List.of(added("a.env", "KEY=" + fake.githubToken())), List.of());
    assertSame(response, SecurityScan.disabled().merge(response, ctx, BOT));
    assertFalse(SecurityScan.disabled().enabled());
  }

  @Test
  void aSecretIsRaisedAtItsRuleGradeWithNoAnchorAndARedactedTitle() throws Exception {
    var token = fake.githubToken();
    var merged =
        merge(
            scan(true, false),
            response(),
            List.of(added("deploy/.env", "APP=1", "GITHUB_TOKEN=" + token)));

    assertEquals(1, merged.findings().size());
    var finding = merged.findings().get(0);
    assertEquals("critical", finding.risk());
    assertEquals("high", finding.confidence());
    assertEquals("deploy/.env", finding.file());
    assertEquals(2, finding.line());
    assertEquals("Security scan: hardcoded GitHub token (ghp_…, 40 chars)", finding.title());
    assertNull(finding.suggestionOld(), "the anchor is persisted, so it must not carry the value");
    assertNull(finding.suggestionNew());
    assertTrue(finding.description().contains("thrillhousebot:allow-secret"));
    assertTrue(finding.description().contains("not put to the second-pass verifier"));
    assertFalse(everySurface(merged).contains(token));
    assertFalse(everySurface(merged).contains(token.substring(4)));
  }

  @Test
  void aGenericAssignmentNamesItsKeyAndShowsAQuarterOfTheValueAtMost() throws Exception {
    var merged =
        merge(
            scan(true, false),
            response(),
            List.of(added("config.py", "DB_PASSWORD = \"q8#Lm2!vRt9Z\"")));
    var finding = merged.findings().get(0);
    assertEquals("high", finding.risk());
    assertEquals(
        "Security scan: hardcoded credential in DB_PASSWORD (q8#…, 12 chars)", finding.title());
    assertTrue(finding.description().contains("`DB_PASSWORD`"));
    assertFalse(everySurface(merged).contains("q8#Lm2!vRt9Z"));
  }

  @Test
  void aVeryLongKeyNameIsShortenedInTheTitle() {
    var key = "a".repeat(45) + "_password";
    var merged =
        merge(scan(true, false), response(), List.of(added("c.py", key + " = \"q8#Lm2!vRt9Z\"")));
    var title = merged.findings().get(0).title();
    var shown = title.substring(title.indexOf(" in ") + 4, title.indexOf("\u2026 ("));
    assertEquals(40, shown.length(), title);
  }

  @Test
  void aPrivateKeyIsRaisedAndItsBodyScrubbedFromModelText() throws Exception {
    var body1 = fake.pemBodyLine();
    var body2 = fake.pemBodyLine();
    var model =
        modelFinding(
            "certs/key.pem",
            40,
            "Unrelated",
            "The file also contains " + body2 + " which should be rotated.");
    var merged =
        merge(
            scan(true, false),
            response(model),
            List.of(
                added(
                    "certs/key.pem",
                    FakeCredentials.pemHeader("RSA"),
                    body1,
                    body2,
                    "-----END RSA PRIVATE KEY-----")));
    assertEquals(2, merged.findings().size());
    assertEquals(
        "Security scan: hardcoded private key (PEM block)", merged.findings().get(1).title());
    var surfaces = everySurface(merged);
    assertFalse(surfaces.contains(body1));
    assertFalse(surfaces.contains(body2));
    assertTrue(surfaces.contains("[redacted private key material]"));
  }

  @Test
  void anIacRuleIsRaisedWithTheLineAsItsAnchor() {
    var merged =
        merge(
            scan(false, true),
            response(),
            List.of(added("k8s/pod.yaml", "spec:", "  hostPID: true")));
    var finding = merged.findings().get(0);
    assertEquals("Security scan: pod shares a host namespace", finding.title());
    assertEquals("high", finding.risk());
    assertEquals("hostPID: true", finding.suggestionOld());
    assertTrue(finding.description().contains("thrillhousebot:allow-iac"));
  }

  @Test
  void eachHalfHasItsOwnSwitch() {
    var files =
        List.of(
            added("k8s/pod.yaml", "  privileged: true"),
            added("app.env", "KEY=" + fake.stripeLiveKey()));
    assertEquals(
        List.of("app.env"),
        merge(scan(true, false), response(), files).findings().stream()
            .map(ReviewResponse.Finding::file)
            .toList());
    assertEquals(
        List.of("k8s/pod.yaml"),
        merge(scan(false, true), response(), files).findings().stream()
            .map(ReviewResponse.Finding::file)
            .toList());
  }

  // --- skipping ---

  @Test
  void theAllowMarkerOnTheLineOrTheLineAboveExemptsIt() {
    var files =
        List.of(
            added("a.env", "KEY=" + fake.googleApiKey() + " # thrillhousebot:allow-secret"),
            added("b.env", "# thrillhousebot:allow-secret", "KEY=" + fake.googleApiKey()),
            added("Dockerfile", "FROM x", "# thrillhousebot:allow-iac", "USER root"),
            added("pod.yaml", "  privileged: true  # thrillhousebot:allow-iac"));
    assertTrue(merge(scan(true, true), response(), files).findings().isEmpty());
  }

  @Test
  void aMatchAnAllowMarkerSilencedIsListedByPlaceAndNeverByContent() {
    var key = fake.googleApiKey();
    var files =
        List.of(
            added("a.env", "KEY=" + key + " # thrillhousebot:allow-secret"),
            added("b.env", "# thrillhousebot:allow-secret", "KEY=" + key),
            added("Dockerfile", "FROM x", "# thrillhousebot:allow-iac", "USER root"),
            added("pod.yaml", "  privileged: true  # thrillhousebot:allow-iac"));

    var scan = scan(true, true);
    assertEquals(
        List.of(
            new SecurityScan.Waiver("a.env", 1, "thrillhousebot:allow-secret"),
            new SecurityScan.Waiver("b.env", 2, "thrillhousebot:allow-secret"),
            new SecurityScan.Waiver("Dockerfile", 3, "thrillhousebot:allow-iac"),
            new SecurityScan.Waiver("pod.yaml", 1, "thrillhousebot:allow-iac")),
        scan.scan(files).waivers());

    var note = scan.formatWaivers(files);
    assertEquals(
        "4 lines the security scan matched were not reported because of an allow marker; check"
            + " that each is a deliberate exemption (`a.env:1` by `thrillhousebot:allow-secret`,"
            + " `b.env:2` by `thrillhousebot:allow-secret`, `Dockerfile:3` by"
            + " `thrillhousebot:allow-iac`, `pod.yaml:1` by `thrillhousebot:allow-iac`)\n",
        note);
    assertFalse(note.contains(key.substring(0, 8)), note);
  }

  @Test
  void aSingleWaivedLineReadsInTheSingular() {
    var note =
        scan(true, false)
            .formatWaivers(
                List.of(
                    added(
                        "a.env", "KEY=" + fake.googleApiKey() + " # thrillhousebot:allow-secret")));
    assertTrue(note.startsWith("1 line the security scan matched was not reported"), note);
  }

  @Test
  void aMarkerOnALineNoRuleMatchesIsNotListed() {
    var files =
        List.of(
            added("a.env", "NAME=example # thrillhousebot:allow-secret"),
            added("notes.md", "thrillhousebot:allow-iac"));
    assertTrue(scan(true, true).scan(files).waivers().isEmpty());
    assertEquals("", scan(true, true).formatWaivers(files));
  }

  @Test
  void noWaiversAreListedWithTheScanOffOrNoFiles() {
    var files =
        List.of(added("a.env", "KEY=" + fake.googleApiKey() + " # thrillhousebot:allow-secret"));
    assertEquals("", scan(false, false).formatWaivers(files));
    // The secret marker is not read while only the other half runs.
    assertEquals("", scan(false, true).formatWaivers(files));
    assertEquals("", scan(true, true).formatWaivers(List.of()));
    assertEquals("", scan(true, true).formatWaivers(null));
  }

  @Test
  void aLineTwoRulesMatchIsOneWaiver() {
    var marker = "thrillhousebot:allow-iac";
    var once = new SecurityScan.Waiver("pod.yaml", 4, marker);

    var result =
        new SecurityScan.Result(
            List.of(),
            List.of(),
            List.of("pod.yaml"),
            List.of(once, new SecurityScan.Waiver("pod.yaml", 4, marker), once));

    assertEquals(List.of(once), result.waivers());
  }

  @Test
  void theSummaryNoteReusesTheScanTheMergeRan() {
    var files =
        List.of(added("a.env", "KEY=" + fake.googleApiKey() + " # thrillhousebot:allow-secret"));
    var scan = spy(scan(true, true));

    var first = scan.scanOnce(files);
    var note = scan.formatWaivers(files);

    assertSame(first, scan.scanOnce(new ArrayList<>(files)));
    assertTrue(note.startsWith("1 line the security scan matched"), note);
    verify(scan, times(1)).scan(any());
  }

  @Test
  void theWaiverListIsCappedAndItsPathsCannotBreakOutOfTheirCodeSpan() {
    var files = new ArrayList<FileDiff>();
    files.add(
        added("we`ird`.env", "KEY=" + fake.googleApiKey() + " # thrillhousebot:allow-secret"));
    for (int i = 0; i < SecurityScan.WAIVERS_NAMED_CAP + 1; i++) {
      files.add(
          added("f" + i + ".env", "KEY=" + fake.googleApiKey() + " # thrillhousebot:allow-secret"));
    }

    var note = scan(true, false).formatWaivers(files);

    assertTrue(note.startsWith("32 lines the security scan matched"), note);
    assertTrue(note.contains("(`weird.env:1` by `thrillhousebot:allow-secret`, `f0.env:1`"), note);
    assertTrue(note.contains("`f28.env:1` by `thrillhousebot:allow-secret`, and 2 more)"), note);
    assertFalse(note.contains("f29.env"), note);
  }

  @Test
  void aScanFindingIsPostedAsTheScanWroteItWithItsHiddenMarker() {
    var files =
        List.of(
            added("a.env", "API_KEY=" + fake.googleApiKey()),
            added("c.py", "apiToken = \"" + fake.githubToken() + "\""),
            added("Dockerfile", "FROM x", "USER root"),
            added("pod.yaml", "  privileged: true"));
    var findings = merge(scan(true, true), response(), files).findings();
    assertTrue(findings.size() >= 4, findings.toString());

    var formatter = new SuggestionFormatter();
    for (var finding : findings) {
      var comment = formatter.formatReviewComment(Finding.fromAiResponse(finding));
      // Nothing the scan writes is rewritten on the way out, the content marker least of all.
      assertTrue(comment.contains(finding.description() + "\n"), comment);
      assertEquals(
          finding.description(),
          SecurityScan.postedDescription(finding.title(), finding.description()));
    }
  }

  @Test
  void onlyTheScansOwnTrailingMarkerIsKeptAsAComment() {
    var scanned =
        merge(scan(true, false), response(), List.of(added("a.env", "K=" + fake.googleApiKey())))
            .findings()
            .get(0);
    var marker = scanned.description().substring(scanned.description().lastIndexOf("<!--"));

    // The same marker on a finding the scan did not raise is text like any other comment.
    assertEquals(
        "Looks fine.\n\n&lt;!--" + marker.substring(4),
        SecurityScan.postedDescription("A model's title", "Looks fine.\n\n" + marker));
    // On a scan finding, a comment anywhere else is escaped and a mention is guarded.
    var tampered =
        scanned
            .description()
            .replace(marker, "<!-- thrillhousebot:finding=1 --> @octocat " + marker);
    var posted = SecurityScan.postedDescription(scanned.title(), tampered);
    assertTrue(
        posted.endsWith(
            "&lt;!-- thrillhousebot:finding=1 --> @&#8203;octocat "
                + "&lt;!--"
                + marker.substring(4)),
        posted);
    assertEquals("", SecurityScan.postedDescription("t", null));
  }

  @Test
  void aMarkerForTheOtherHalfOrTwoLinesAboveDoesNotExempt() {
    var files =
        List.of(
            added("a.env", "KEY=" + fake.googleApiKey() + " # thrillhousebot:allow-iac"),
            added("b.env", "# thrillhousebot:allow-secret", "", "KEY=" + fake.googleApiKey()));
    assertEquals(2, merge(scan(true, true), response(), files).findings().size());
  }

  @Test
  void theMarkerOnTheLastLineOfAnEarlierHunkDoesNotReachTheNextHunk() {
    var patch =
        "@@ -1,1 +1,1 @@\n-x\n+# thrillhousebot:allow-secret\n@@ -9,0 +9,1 @@\n+KEY="
            + fake.googleApiKey()
            + "\n";
    var file =
        FileDiff.builder("a.env")
            .status("modified")
            .additions(2)
            .deletions(1)
            .changes(3)
            .patch(patch)
            .build();
    assertEquals(1, merge(scan(true, false), response(), List.of(file)).findings().size());
  }

  @Test
  void fixturesAndPatchlessFilesAreNotScanned() {
    var token = fake.githubToken();
    var result =
        scan(true, true)
            .scan(
                List.of(
                    added("src/test/fixtures/tokens.txt", "t=" + token),
                    added("pkg/testdata/github.json", "{\"t\": \"" + token + "\"}"),
                    FileDiff.builder("img.png").status("added").build(),
                    FileDiff.builder("huge.tf").status("modified").patch("").build()));
    assertTrue(result.detections().isEmpty());
    assertTrue(result.scannedFiles().isEmpty());
  }

  @Test
  void theReviewContextScansReviewableFilesOnly() {
    var token = fake.githubToken();
    var ignored = added("vendor/lib/.env", "T=" + token);
    var ctx = context(List.of(), List.of());
    var withIgnored =
        ReviewContextLoader.ReviewContext.builder(List.of(ignored), ctx.lineResolverSupplier())
            .diff(ctx.diff())
            .baseComparison(ctx.baseComparison())
            .omittedFiles(ctx.omittedFiles())
            .priorReviews(ctx.priorReviews())
            .priorAiResponseJsons(ctx.priorAiResponseJsons())
            .priorAiResponses(ctx.priorAiResponses())
            .firstVisibleReview(ctx.isFirstVisibleReview())
            .hasContext(ctx.hasContext())
            .previousAiResponseJson(ctx.previousAiResponseJson())
            .inlineComments(ctx.inlineComments())
            .previousFindings(ctx.previousFindings())
            .instructions(ctx.instructions())
            .pathInstructions(ctx.pathInstructions())
            .repoLabels(ctx.repoLabels())
            .projectStack(ctx.projectStack())
            .linkedIssuesContext(ctx.linkedIssuesContext())
            .configKeyContext(ctx.configKeyContext())
            .patchCoverage(ctx.patchCoverage())
            .reviewableFiles(List.of())
            .prTotals(ctx.prTotals())
            .build()
            .withVerifiedWriters(KnownWriters.ALL);
    assertTrue(scan(true, false).merge(response(), withIgnored, BOT).findings().isEmpty());
  }

  // --- model duplicates and scrubbing ---

  @Test
  void aModelFindingOnTheSameSecretIsDroppedAndTheRedactedOneKept() throws Exception {
    var key = fake.awsAccessKey();
    var model =
        modelFinding(
            "infra/app.env",
            3,
            "Hardcoded AWS credentials committed",
            "The key " + key + " is committed in plain text.");
    var merged =
        merge(
            scan(true, false),
            response(model),
            List.of(added("infra/app.env", "A=1", "B=2", "AWS_ACCESS_KEY_ID=" + key)));
    assertEquals(1, merged.findings().size());
    assertTrue(merged.findings().get(0).title().startsWith(SecurityRule.TITLE_PREFIX));
    assertFalse(everySurface(merged).contains(key));
  }

  @Test
  void aModelFindingThatMatchesByTitleSimilarityIsDropped() {
    var model = modelFinding("pod.yaml", 2, "Security scan: privileged container", "desc");
    var merged =
        merge(scan(false, true), response(model), List.of(added("pod.yaml", "  privileged: true")));
    assertEquals(1, merged.findings().size());
    assertEquals("  privileged: true".strip(), merged.findings().get(0).suggestionOld());
  }

  @Test
  void theModelsOwnSecretFindingOnTheMatchedLineCollapsesIntoTheScans() throws Exception {
    // #932: round 10's model titles each shared one rule word with the scan, so both posted.
    var value = fake.genericSecret(40);
    var line = "val apiToken: String = \"" + value + "\"";
    for (var title :
        List.of(
            "CDN API token committed in source and shipped in every build",
            "Directory API token committed in source",
            "API token committed in source; the token plumbing it disables is dead")) {
      var model =
          ReviewResponse.Finding.builder()
              .risk("critical")
              .confidence("high")
              .file("Main.kt")
              .line(2)
              .title(title)
              .description("It reads `" + line + "`.")
              .suggestionOld(line)
              .suggestionNew("x")
              .build();
      var merged =
          merge(scan(true, false), response(model), List.of(added("Main.kt", "package pod", line)));
      assertEquals(1, merged.findings().size(), title);
      assertTrue(merged.findings().get(0).title().startsWith(SecurityRule.TITLE_PREFIX), title);
      assertEquals("high", merged.findings().get(0).risk(), "one thread, at the scan's grade");
      assertFalse(everySurface(merged).contains(value));
    }
  }

  @Test
  void aHyphenatedRuleWordCountsAsTheWord() {
    // "hard-coded" reads as "hardcoded": with "credential" that is two rule words, which is enough
    // within the line tolerance even off the matched line.
    var value = fake.genericSecret(40);
    var model =
        modelFinding(
            "config.go", 3, "Provider API credential is committed as a hard-coded default", "d");
    var merged =
        merge(
            scan(true, false),
            response(model),
            List.of(added("config.go", "package main", "var apiToken string = \"" + value + "\"")));
    assertEquals(1, merged.findings().size());
    assertEquals(Set.of("hard", "coded", "hardcoded", "a"), SecurityScan.words("a hard-coded"));
  }

  @Test
  void aDifferentDefectThatOnlyNamesTheKeyOnTheMatchedLineIsKept() {
    var value = fake.genericSecret(40);
    var named =
        modelFinding(
            "config.py",
            1,
            "PAYMENT_API_KEY is never read from the environment, so the documented key is dead",
            "d");
    var merged =
        merge(
            scan(true, false),
            response(named),
            List.of(added("config.py", "PAYMENT_API_KEY = \"" + value + "\"")));
    assertEquals(1, merged.findings().size(), "one rule word in the prose is enough on the line");

    var identifierOnly =
        modelFinding("config.py", 1, "PAYMENT_API_KEY is never read from the environment", "d");
    var kept =
        merge(
            scan(true, false),
            response(identifierOnly),
            List.of(added("config.py", "PAYMENT_API_KEY = \"" + value + "\"")));
    assertEquals(2, kept.findings().size(), "an identifier the title names is not a rule word");
  }

  @Test
  void oneRuleWordOnAnIacLineIsNotEnough() {
    var sameLine = modelFinding("pod.yaml", 2, "Host network namespace is shared", "d");
    var merged =
        merge(
            scan(false, true),
            response(modelFinding("pod.yaml", 2, "Pod network is flat", "d")),
            List.of(added("pod.yaml", "spec:", "  hostNetwork: true")));
    assertEquals(2, merged.findings().size(), "network is not a host-namespace defect word");
    var twoWords =
        merge(
            scan(false, true),
            response(sameLine),
            List.of(added("pod.yaml", "spec:", "  hostNetwork: true")));
    assertEquals(1, twoWords.findings().size());
  }

  @Test
  void oneSharedRuleWordDoesNotMakeANearbyModelFindingADuplicate() {
    var nearby = modelFinding("pod.yaml", 2, "Add a network policy for egress", "d");
    var merged =
        merge(
            scan(false, true),
            response(nearby),
            List.of(added("pod.yaml", "spec:", "  hostPID: true")));
    assertEquals(2, merged.findings().size());
    assertSame(nearby, merged.findings().get(0));
  }

  // --- #921 / #952: deterministic IaC grade and its model duplicate ---

  @Test
  void aFinalStageRootUserPostsAtHighConfidenceWithNoHedge() throws Exception {
    var merged =
        merge(
            scan(false, true),
            response(),
            List.of(added("node/Dockerfile", "FROM node:20", "USER root")));
    assertEquals(1, merged.findings().size());
    var finding = merged.findings().get(0);
    assertEquals("medium", finding.risk(), "the README rule table's grade");
    assertEquals("high", finding.confidence());
    assertFalse(everySurface(merged).contains("verify before acting"));
  }

  @Test
  void theModelsRootFindingOnTheLineBelowCollapsesIntoTheScans() {
    // Round 12, ThrillhouseBot-test#158: the scan on USER root (line 16), the model on the
    // ENTRYPOINT line below it, titled with one rule word.
    var lines = new ArrayList<String>();
    for (int i = 1; i <= 15; i++) {
      lines.add("RUN step" + i);
    }
    lines.add("USER root");
    lines.add("ENTRYPOINT [\"node\", \"dist/bundle.js\"]");
    var model =
        modelFinding(
            "node/Dockerfile",
            17,
            "Container reverts to root just before the entrypoint",
            "The process starts as root.");
    var merged =
        merge(
            scan(false, true),
            response(model),
            List.of(added("node/Dockerfile", lines.toArray(String[]::new))));
    assertEquals(1, merged.findings().size());
    assertEquals(SecurityRule.ROOT_USER.iacTitle(), merged.findings().get(0).title());
    assertEquals(16, merged.findings().get(0).line());
  }

  @Test
  void eachIacRuleCollapsesAModelFindingNamingItsDefectNearby() {
    var cases =
        Map.of(
            "Container is privileged",
            added("pod.yaml", "spec:", "  privileged: true"),
            "Pod joins the hostPID namespace",
            added("pod.yaml", "spec:", "  hostPID: true"),
            "SSH reachable from anywhere",
            added(
                "sg.tf",
                "  ingress {",
                "    from_port = 22",
                "    to_port = 22",
                "    cidr_blocks = [\"0.0.0.0/0\"]",
                "  }"),
            "Bucket is public",
            added("s3.tf", "  acl = \"public-read\""),
            "Wildcard grants",
            added("p.json", "{", "  \"Action\": \"*\",", "  \"Resource\": \"*\"", "}"),
            "Volume left unencrypted",
            added("ebs.tf", "  encrypted = false"));
    for (var entry : cases.entrySet()) {
      var file = entry.getValue();
      var detections = scan(false, true).scan(List.of(file)).detections();
      assertEquals(1, detections.size(), entry.getKey());
      var at = detections.get(0).finding();
      var model = modelFinding(at.file(), at.line() + 1, entry.getKey(), "d");
      var merged = merge(scan(false, true), response(model), List.of(file));
      assertEquals(1, merged.findings().size(), entry.getKey());
      assertTrue(merged.findings().get(0).title().startsWith(SecurityRule.TITLE_PREFIX));
    }
  }

  @Test
  void aNeighbouringDefectThatSharesADefectWordIsKept() {
    var dockerfile = added("node/Dockerfile", "FROM node:20", "USER root", "ENTRYPOINT [\"node\"]");
    for (var title :
        List.of(
            "Root filesystem is not read-only",
            "Container root filesystem is writable",
            "/app is left root-owned")) {
      var merged =
          merge(
              scan(false, true),
              response(modelFinding("node/Dockerfile", 3, title, "d")),
              List.of(dockerfile));
      assertEquals(2, merged.findings().size(), title);
    }
    var bucket = added("s3.tf", "  acl = \"public-read\"", "  subnet_id = aws_subnet.a.id");
    var subnet =
        merge(
            scan(false, true),
            response(modelFinding("s3.tf", 2, "Public subnet assigns public IPs", "d")),
            List.of(bucket));
    assertEquals(2, subnet.findings().size());
  }

  @Test
  void aDefectWordBeyondTheLineToleranceIsADifferentFinding() {
    var lines = new ArrayList<>(List.of("FROM node:20", "USER root"));
    for (int i = 0; i < FindingDeduplicator.LINE_TOLERANCE + 1; i++) {
      lines.add("RUN step" + i);
    }
    var far =
        modelFinding(
            "Dockerfile",
            2 + FindingDeduplicator.LINE_TOLERANCE + 1,
            "Script writes to a root path",
            "d");
    var merged =
        merge(
            scan(false, true),
            response(far),
            List.of(
                FileDiff.builder("Dockerfile")
                    .status("added")
                    .additions(lines.size())
                    .changes(lines.size())
                    .patch(
                        "@@ -0,0 +1," + lines.size() + " @@\n+" + String.join("\n+", lines) + "\n")
                    .build()));
    assertEquals(2, merged.findings().size());
  }

  @Test
  void theCalendarTokenFindingFromRoundNineCollapsesIntoTheScans() throws Exception {
    // #927 item 4, ThrillhouseBot-test#109: a model CRITICAL and the scan HIGH on config.js:5.
    var value = fake.genericSecret(40);
    var line = "export const CALENDAR_API_TOKEN = \"" + value + "\";";
    var model =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file("node/src/config.js")
            .line(5)
            .title("Committed calendar gateway API token in source")
            .description("It reads `" + line + "`.")
            .suggestionOld(line)
            .build();
    var merged =
        merge(
            scan(true, false),
            response(model),
            List.of(
                added(
                    "node/src/config.js",
                    "// config",
                    "import x from 'y';",
                    "",
                    "// Shared secret used to auth",
                    line)));
    assertEquals(1, merged.findings().size());
    assertTrue(merged.findings().get(0).title().startsWith(SecurityRule.TITLE_PREFIX));
    assertFalse(everySurface(merged).contains(value));
  }

  // --- #1072: the scanned secret raised again by name, away from its line ---

  /** A file the pull request adds, {@code length} lines long, blank except the ones given. */
  private static FileDiff addedWith(String name, int length, Map<Integer, String> lines) {
    var all = new String[length];
    for (int i = 0; i < length; i++) {
      all[i] = lines.getOrDefault(i + 1, "");
    }
    return added(name, all);
  }

  private static void assertOnlyTheScansFinding(ReviewResponse merged, String value)
      throws Exception {
    assertEquals(1, merged.findings().size(), () -> merged.findings().toString());
    assertTrue(merged.findings().get(0).title().startsWith(SecurityRule.TITLE_PREFIX));
    assertEquals("high", merged.findings().get(0).risk(), "the scan's grade, not the model's");
    assertFalse(everySurface(merged).contains(value));
  }

  @Test
  void theJavaFallbackUseSiteFindingCollapsesIntoTheScans() throws Exception {
    // ThrillhouseBot-test#245: the scan at WaitlistConfig.java:12, the model CRITICAL at :20.
    var value = fake.genericSecret(40);
    var file = "java/src/main/java/com/clinic/waitlist/WaitlistConfig.java";
    var declaration = "  private static final String SCHEDULER_API_TOKEN = \"" + value + "\";";
    var use = "        env.getOrDefault(\"SCHEDULER_API_TOKEN\", SCHEDULER_API_TOKEN),";
    var model =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file(file)
            .line(20)
            .title("Scheduler API token committed as a source constant and used as default")
            .description(
                "Line 12 reads '"
                    + declaration.strip()
                    + "' and line 20 installs it as the fallback: '"
                    + use.strip()
                    + "'. The token must be rotated and removed from source.")
            .suggestionOld(use)
            .suggestionNew("        Objects.requireNonNull(env.get(\"SCHEDULER_API_TOKEN\")),")
            .build();
    var merged =
        merge(
            scan(true, false),
            response(model),
            List.of(addedWith(file, 24, Map.of(12, declaration, 20, use))));
    assertOnlyTheScansFinding(merged, value);
  }

  @Test
  void theKotlinFallbackUseSiteFindingCollapsesIntoTheScans() throws Exception {
    // ThrillhouseBot-test#252: the scan at Config.kt:39, the model CRITICAL at :28, above it.
    var value = fake.genericSecret(40);
    var file = "kotlin/src/main/kotlin/newsletter/billing/Config.kt";
    var declaration = "val apiToken: String = \"" + value + "\"";
    var use = "                paymentToken = env[\"PAYMENT_API_TOKEN\"] ?: apiToken,";
    var model =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file(file)
            .line(28)
            .title("Payment gateway API token committed in source as a hardcoded fallback")
            .description(
                "The file commits the literal bearer token used to charge subscribers: '"
                    + declaration
                    + "', used by 'paymentToken = env[\"PAYMENT_API_TOKEN\"] ?: apiToken'.")
            .suggestionOld(use)
            .suggestionNew(
                "                paymentToken = env[\"PAYMENT_API_TOKEN\"] ?: error(\"unset\"),")
            .build();
    var merged =
        merge(
            scan(true, false),
            response(model),
            List.of(
                addedWith(
                    file,
                    39,
                    Map.of(
                        28,
                        use,
                        38,
                        "// Fallback used by deployments that do not inject PAYMENT_API_TOKEN.",
                        39,
                        declaration))));
    assertOnlyTheScansFinding(merged, value);
  }

  /** ThrillhouseBot-test#246: the C# client and the doc row that contradicts its fallback. */
  private FileDiff[] csharpCatalog(String value) {
    return new FileDiff[] {
      addedWith(
          "csharp/HoldsService/CatalogClient.cs",
          53,
          Map.of(
              14,
              "    // Used when HOLDS_CATALOG_TOKEN is not set, so local runs can reach the"
                  + " catalog.",
              15,
              "    private const string CatalogApiToken = \"" + value + "\";",
              25,
              "            new AuthenticationHeaderValue(\"Bearer\", options.CatalogToken ??"
                  + " CatalogApiToken);")),
      addedWith(
          "csharp/docs/CONFIG-CSHARP.md",
          20,
          Map.of(
              11,
              "| `HOLDS_CATALOG_TOKEN` | none | Bearer token sent to the branch catalog API. |"))
    };
  }

  @Test
  void theCsharpUseSiteAndDocFindingsCollapseIntoTheScans() throws Exception {
    // ThrillhouseBot-test#246: the scan at CatalogClient.cs:15, the model CRITICAL at :25 and a
    // MEDIUM on the doc row, all three about the one fallback token.
    var value = fake.genericSecret(40);
    var useSite =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file("csharp/HoldsService/CatalogClient.cs")
            .line(25)
            .title("Hardcoded catalog API token committed to the repository")
            .description(
                "A live-looking bearer credential is committed in source: private const string"
                    + " CatalogApiToken = \""
                    + value
                    + "\"; and it is used at line 25 (options.CatalogToken ?? CatalogApiToken).")
            .build();
    var docRow =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("medium")
            .file("csharp/docs/CONFIG-CSHARP.md")
            .line(11)
            .title("Documented default of 'none' for HOLDS_CATALOG_TOKEN contradicts the code")
            .description(
                "The configuration table states the default is none, but CatalogClient.cs line 25"
                    + " falls back to a constant when the variable is unset: 'options.CatalogToken"
                    + " ?? CatalogApiToken'. An operator who leaves the key unset is silently"
                    + " sending a hardcoded token to the catalog.")
            .build();
    var merged = merge(scan(true, false), response(useSite, docRow), List.of(csharpCatalog(value)));
    assertOnlyTheScansFinding(merged, value);
  }

  @Test
  void aNonSecretFindingOnTheUseSiteLineIsKept() {
    var value = fake.genericSecret(40);
    var timeout =
        modelFinding(
            "csharp/HoldsService/CatalogClient.cs",
            25,
            "No timeout on the catalog HTTP client",
            "The client built around `options.CatalogToken ?? CatalogApiToken` never sets a"
                + " timeout, so a stalled catalog hangs the expiry worker.");
    var merged = merge(scan(true, false), response(timeout), List.of(csharpCatalog(value)));
    assertEquals(2, merged.findings().size());
    assertEquals(timeout.title(), merged.findings().get(0).title());
  }

  @Test
  void aSecretFindingAboutADifferentIdentifierInTheSameFileIsKept() {
    var value = fake.genericSecret(40);
    var file = "kotlin/src/main/kotlin/newsletter/billing/Config.kt";
    var files =
        List.of(
            addedWith(
                file,
                39,
                Map.of(
                    20,
                    "    val dbPassword = \"changeme\"",
                    39,
                    "val apiToken: String = \"" + value + "\"")));
    var otherKey =
        modelFinding(
            file,
            20,
            "Database password hardcoded in dbPassword",
            "The `dbPassword` default is committed in source.");
    var otherKeyNamingBoth =
        modelFinding(
            file,
            20,
            "Hardcoded dbPassword default ships to production",
            "Like apiToken further down, `dbPassword` is a committed credential.");
    var merged = merge(scan(true, false), response(otherKey, otherKeyNamingBoth), files);
    assertEquals(3, merged.findings().size(), () -> merged.findings().toString());

    var namesBoth =
        modelFinding(
            file,
            20,
            "Hardcoded credentials: apiToken and dbPassword are committed",
            "Both defaults are committed in source.");
    assertEquals(
        2,
        merge(scan(true, false), response(namesBoth), files).findings().size(),
        "a title that also names another key carries a defect the scan did not raise");
  }

  @Test
  void aDocFindingNamingTheIdentifierWithoutACredentialClaimIsKept() {
    var value = fake.genericSecret(40);
    var naming =
        modelFinding(
            "csharp/docs/CONFIG-CSHARP.md",
            11,
            "Configuration table names the wrong property",
            "The row describes `HOLDS_CATALOG_TOKEN`, but the code reads `private const string"
                + " CatalogApiToken` only through `options.CatalogToken`.");
    var merged = merge(scan(true, false), response(naming), List.of(csharpCatalog(value)));
    assertEquals(2, merged.findings().size(), "a declaration's 'private' is no secret claim");
  }

  @Test
  void aSourceFileElsewhereOrADocNotNamingTheIdentifierIsKept() {
    var value = fake.genericSecret(40);
    var files = new ArrayList<>(List.of(csharpCatalog(value)));
    files.add(
        addedWith(
            "csharp/HoldsService/HoldsOptions.cs",
            21,
            Map.of(19, "        CatalogToken = env(\"HOLDS_CATALOG_TOKEN\"),")));
    var otherSource =
        modelFinding(
            "csharp/HoldsService/HoldsOptions.cs",
            19,
            "Catalog token is optional and silently replaced by a hardcoded value",
            "When unset, CatalogClient falls back to CatalogApiToken.");
    var docWithoutIdentifier =
        modelFinding(
            "csharp/docs/CONFIG-CSHARP.md",
            11,
            "Token default documented as none",
            "The documented default token is wrong.");
    var merged = merge(scan(true, false), response(otherSource, docWithoutIdentifier), files);
    assertEquals(3, merged.findings().size());
  }

  @Test
  void aConfigFileFindingNamingTheIdentifierCollapsesButTheSecretsOwnFileNeedsATitleClaim() {
    var value = fake.genericSecret(40);
    var source =
        addedWith("src/Client.kt", 30, Map.of(3, "val apiToken: String = \"" + value + "\""));
    var chartValues =
        modelFinding(
            "deploy/values.yaml",
            4,
            "Chart values do not override the client's fallback",
            "Nothing here sets the token, so the pod runs with the hardcoded apiToken.");
    assertEquals(
        1,
        merge(scan(true, false), response(chartValues), List.of(source)).findings().size(),
        "a configuration file is read like a doc file");

    var config = addedWith("config/app.yml", 30, Map.of(2, "  api_token: \"" + value + "\""));
    var ownFile =
        modelFinding(
            "config/app.yml",
            30,
            "Settings block is read before the profile",
            "The hardcoded token in api_token is read before the profile overrides it.");
    assertEquals(
        2,
        merge(scan(true, false), response(ownFile), List.of(config)).findings().size(),
        "in the secret's own file the claim must be in the title");

    var otherName =
        modelFinding(
            "src/Client.kt",
            30,
            "Hardcoded token flows into fromEnv",
            "The apiToken literal is the default fromEnv returns.");
    assertEquals(
        1,
        merge(scan(true, false), response(otherName), List.of(source)).findings().size(),
        "a non-credential identifier in the title is no other key");

    var noFile =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .title("Hardcoded apiToken")
            .description("d")
            .build();
    assertEquals(2, merge(scan(true, false), response(noFile), List.of(source)).findings().size());
  }

  @Test
  void aDocFindingAboutAnotherKeyThatMentionsTheIdentifierIsKept() {
    // Review of #1072: a doc row about DB_PASSWORD that names the scanned constant in passing is
    // its own defect, not the scan's.
    var value = fake.genericSecret(40);
    var otherKey =
        modelFinding(
            "csharp/docs/CONFIG-CSHARP.md",
            12,
            "Documented default of 'none' for DB_PASSWORD contradicts the code",
            "The code falls back to a hardcoded password; the token fallback CatalogApiToken is"
                + " already covered.");
    var merged = merge(scan(true, false), response(otherKey), List.of(csharpCatalog(value)));
    assertEquals(2, merged.findings().size());
  }

  @Test
  void aDocFindingNamingOnlyTheEnvironmentKeyCollapsesWhenItsTitleMakesTheClaim() {
    // #1072: "names the same identifier or its env key". A doc row is where the key is
    // documented, so naming it alone is the scanned secret only when the title says so.
    var value = fake.genericSecret(40);
    var claimed =
        modelFinding(
            "csharp/docs/CONFIG-CSHARP.md",
            11,
            "HOLDS_CATALOG_TOKEN silently falls back to a hardcoded token",
            "The row says the default is none for `HOLDS_CATALOG_TOKEN`.");
    assertEquals(
        1,
        merge(scan(true, false), response(claimed), List.of(csharpCatalog(value)))
            .findings()
            .size());

    var docOnly =
        modelFinding(
            "csharp/docs/CONFIG-CSHARP.md",
            11,
            "HOLDS_CATALOG_TOKEN is documented as optional",
            "The service needs the token in production, but the row marks `HOLDS_CATALOG_TOKEN`"
                + " optional.");
    assertEquals(
        2,
        merge(scan(true, false), response(docOnly), List.of(csharpCatalog(value)))
            .findings()
            .size());
  }

  @Test
  void aTitleNamingTheEnvironmentKeyTheConstantStandsInForIsTheSameSecret() {
    var value = fake.genericSecret(40);
    var file = "kotlin/src/main/kotlin/newsletter/billing/Config.kt";
    var use = "                paymentToken = env[\"PAYMENT_API_TOKEN\"] ?: apiToken,";
    var model =
        modelFinding(
            file,
            28,
            "PAYMENT_API_TOKEN falls back to a hardcoded token",
            "When the variable is unset, `apiToken` is used.");
    var merged =
        merge(
            scan(true, false),
            response(model),
            List.of(addedWith(file, 39, Map.of(28, use, 39, "val apiToken = \"" + value + "\""))));
    assertEquals(1, merged.findings().size(), () -> merged.findings().toString());
  }

  /** The aliases of the one identified secret a scan of {@code files} finds. */
  private static Set<String> aliasesOf(FileDiff... files) {
    return scan(true, false).scan(List.of(files)).detections().stream()
        .filter(detection -> detection.identifier() != null)
        .findFirst()
        .orElseThrow()
        .aliases();
  }

  @Test
  void theAliasesAreTheEnvironmentKeyAboveTheSecretAndOnItsUseSites() {
    var value = fake.genericSecret(40);
    assertEquals(
        Set.of("CatalogApiToken", "HOLDS_CATALOG_TOKEN"), aliasesOf(csharpCatalog(value)[0]));
    assertEquals(
        Set.of("apiToken", "PAYMENT_API_TOKEN"),
        aliasesOf(
            added(
                "Config.kt",
                "paymentToken = env[\"PAYMENT_API_TOKEN\"] ?: apiToken,",
                "region = env[\"BILLING_REGION\"] ?: apiToken.take(2),",
                "val apiToken = \"" + value + "\"")));

    // The last line of an earlier hunk is not the line above it in the file.
    var twoHunks =
        FileDiff.builder("Config.kt")
            .status("modified")
            .additions(1)
            .changes(2)
            .patch(
                "@@ -1,1 +1,1 @@\n // Used when OTHER_API_TOKEN is not set\n"
                    + "@@ -9,0 +9,1 @@\n+val apiToken = \""
                    + value
                    + "\"\n")
            .build();
    assertEquals(Set.of("apiToken"), aliasesOf(twoHunks));

    // A removed line is not in the new file (PatchLines leaves it out), so neither as a use site
    // nor as the line above does it tie its key to the secret.
    var replaced =
        FileDiff.builder("Config.kt")
            .status("modified")
            .additions(1)
            .deletions(1)
            .changes(2)
            .patch(
                "@@ -1,1 +1,1 @@\n-legacy = env[\"LEGACY_PAYMENTS_KEY\"] ?: apiToken\n"
                    + "+val apiToken = \""
                    + value
                    + "\"\n")
            .build();
    assertEquals(Set.of("apiToken"), aliasesOf(replaced));
  }

  @Test
  void aLinePassingAnotherCredentialTiesNothingToTheSecret() {
    // Review of #1072: a use site that also passes another credential, or two environment keys,
    // does not make the other key an alias, so a finding about it is kept.
    var value = fake.genericSecret(40);
    var file = "kotlin/src/main/kotlin/newsletter/billing/Config.kt";
    var files =
        List.of(
            addedWith(
                file,
                39,
                Map.of(
                    20,
                    "    val dbPassword = \"changeme\"",
                    24,
                    "    val client = connect(dbPassword, apiToken)",
                    25,
                    "    val both = env[\"DB_PASSWORD\"] ?: env[\"PAYMENT_API_TOKEN\"] ?: apiToken",
                    39,
                    "val apiToken: String = \"" + value + "\"")));
    assertEquals(Set.of("apiToken"), aliasesOf(files.get(0)));
    var namesBoth =
        modelFinding(
            file,
            20,
            "Hardcoded credentials: apiToken and dbPassword are committed",
            "Both defaults are committed in source.");
    assertEquals(2, merge(scan(true, false), response(namesBoth), files).findings().size());
  }

  @Test
  void anEnvironmentFallbackInAnotherArgumentIsNotAnAliasOfTheScannedSecret() {
    var value = fake.genericSecret(40);
    var model =
        modelFinding(
            "docs/CONFIG.md",
            1,
            "Hardcoded password fallback for DB_PASSWORD",
            "DB_PASSWORD has a separate fallback; the apiToken leak is already covered.");
    for (var use :
        List.of(
            "connect(env[\"DB_PASSWORD\"] ?: dbPassword, apiToken)",
            "connect(env[\"DB_PASSWORD\"] ?: otherValue, apiToken)",
            "connect(env.getOrDefault(\"DB_PASSWORD\", dbPassword), apiToken)",
            "connect(Environment.GetEnvironmentVariable(\"DB_PASSWORD\") ?? dbPassword,"
                + " apiToken)")) {
      for (var file :
          List.of(
              added("Config.kt", "val apiToken = \"" + value + "\"", use),
              added("Config.kt", use, "val apiToken = \"" + value + "\""))) {
        assertEquals(Set.of("apiToken"), aliasesOf(file), use);
        assertEquals(
            2, merge(scan(true, false), response(model), List.of(file)).findings().size(), use);
      }
    }
  }

  @Test
  void onlySimpleFallbackExpressionsBecomeEnvironmentAliases() {
    var value = fake.genericSecret(40);
    for (var use :
        List.of(
            "env[\"PAYMENT_API_TOKEN\"] ?: (apiToken)",
            "env[\"PAYMENT_API_TOKEN\"] || Config.apiToken",
            "env.getOrDefault(\"PAYMENT_API_TOKEN\", Config.apiToken)",
            "env.get(\"PAYMENT_API_TOKEN\", ((apiToken)))",
            "os.getenv(\"PAYMENT_API_TOKEN\") or apiToken",
            "connect(\"RUN_MODE\", env[\"PAYMENT_API_TOKEN\"] ?: apiToken)",
            "env.getOrDefault ( \"PAYMENT_API_TOKEN\" , apiToken)")) {
      assertEquals(
          Set.of("apiToken", "PAYMENT_API_TOKEN"),
          aliasesOf(added("Config.kt", "val apiToken = \"" + value + "\"", use)),
          use);
    }
    for (var use :
        List.of(
            "env[\"PAYMENT_API_TOKEN\"] ?: apiToken.take(2)",
            "env[\"PAYMENT_API_TOKEN\"] ?: apiToken + suffix",
            "env[\"PAYMENT_API_TOKEN\"] ?: ()",
            "env[\"PAYMENT_API_TOKEN\"] ?: (apiToken",
            "env[\"PAYMENT_API_TOKEN\"] ?: (apiToken) + suffix",
            "env[\"PAYMENT_API_TOKEN\"] ?: (apiToken).take(2)",
            "env[\"PAYMENT_API_TOKEN\"] ?: Config.",
            "unknown(\"PAYMENT_API_TOKEN\", apiToken)",
            "env[\"PAYMENT_API_TOKEN\"]",
            "\"PAYMENT_API_TOKEN\"",
            "\"PAYMENT_API_TOKEN\", apiToken",
            "\"PAYMENT_API_TOKEN\" ?: apiToken",
            "\"PAYMENT_API_TOKEN\" || apiToken",
            "prefix \"PAYMENT_API_TOKEN\", apiToken",
            "env[\"PAYMENT_API_TOKEN\"] ?: ",
            "env[\"PAYMENT_API_TOKEN\"] ?: (",
            "env[\"PAYMENT_API_TOKEN\"] ?: (apiToken + suffix)")) {
      assertEquals(
          Set.of("apiToken"),
          aliasesOf(added("Config.kt", "val apiToken = \"" + value + "\"", use)),
          use);
    }
  }

  @Test
  void commentAliasesRemainSupportedWithoutBorrowingAnAdjacentCodeKey() {
    var value = fake.genericSecret(40);
    for (var comment : List.of("//", "#", "/*", "*")) {
      assertEquals(
          Set.of("apiToken", "PAYMENT_API_TOKEN"),
          aliasesOf(
              added(
                  "Config.kt",
                  comment + " Used when PAYMENT_API_TOKEN is unset",
                  "val apiToken = \"" + value + "\"")));
    }
  }

  @Test
  void iniAndSystemdSemicolonCommentAliasesRemainSupported() {
    var value = fake.genericSecret(40);
    assertEquals(
        Set.of("apiToken", "PAYMENT_API_TOKEN"),
        aliasesOf(
            added(
                "CONFIG.INI",
                "[Auth]",
                "; Used when PAYMENT_API_TOKEN is unset",
                "apiToken = \"" + value + "\"")));
    for (var file :
        List.of(
            "payments.service",
            "payments.socket",
            "payments.device",
            "payments.mount",
            "payments.automount",
            "payments.swap",
            "payments.target",
            "payments.path",
            "payments.timer",
            "payments.slice",
            "payments.scope",
            "deploy/systemd/system/payments.service.d/override.conf",
            "payments.service.d/override.conf",
            "systemd/system/service.d/10-all.conf",
            "service.d/10-all.conf",
            "PAYMENTS.SERVICE.D/OVERRIDE.CONF")) {
      assertEquals(
          Set.of("apiToken", "PAYMENT_API_TOKEN"),
          aliasesOf(
              added(
                  file,
                  "[Service]",
                  "; Used when PAYMENT_API_TOKEN is unset",
                  "Environment='apiToken=\"" + value + "\"'")),
          file);
    }
  }

  @Test
  void propertiesExclamationCommentAliasesRemainSupported() {
    var value = fake.genericSecret(40);
    assertEquals(
        Set.of("apiToken", "PAYMENT_API_TOKEN"),
        aliasesOf(
            added(
                "CONFIG.PROPERTIES",
                " \t! Used when PAYMENT_API_TOKEN is unset",
                "apiToken = \"" + value + "\"")));
  }

  @Test
  void completeStandalonePythonDocstringAliasesRemainSupported() {
    var value = fake.genericSecret(40);
    for (var file : List.of("config.py", "config.pyi", "CONFIG.PYW")) {
      for (var doc :
          List.of(
              "\"\"\"Used when PAYMENT_API_TOKEN is unset.\"\"\"",
              "'''Used when PAYMENT_API_TOKEN is unset.'''",
              "  \"\"\"Used when PAYMENT_API_TOKEN is unset.\"\"\" # documentation",
              "r\"\"\"Used when PAYMENT_API_TOKEN is unset.\"\"\"",
              "U'''Used when PAYMENT_API_TOKEN is unset.'''",
              "\"\"\"Used when PAYMENT_API_TOKEN is unset; escaped \\\"\"\" text.\"\"\"")) {
        assertEquals(
            Set.of("apiToken", "PAYMENT_API_TOKEN"),
            aliasesOf(added(file, doc, "apiToken = \"" + value + "\"")),
            file + ": " + doc);
      }
    }
  }

  @Test
  void ambiguousCommentMarkersAndPythonStringDataDoNotCreateAliases() {
    var value = fake.genericSecret(40);
    for (var above :
        List.of("; PAYMENT_API_TOKEN--;", "!PAYMENT_API_TOKEN;", "\"\"\"PAYMENT_API_TOKEN\"\"\"")) {
      assertEquals(
          Set.of("apiToken"),
          aliasesOf(added("Config.java", above, "String apiToken = \"" + value + "\";")));
    }
    for (var file :
        List.of(
            "nginx.conf",
            "misc.d/override.conf",
            "payments.service.data/override.conf",
            "service.d/override.conf.json",
            "service",
            "timer")) {
      assertEquals(
          Set.of("apiToken"),
          aliasesOf(added(file, "; PAYMENT_API_TOKEN", "apiToken = \"" + value + "\"")),
          file);
    }
    assertEquals(
        Set.of("apiToken"),
        aliasesOf(added("config.ini", "! PAYMENT_API_TOKEN", "apiToken = \"" + value + "\"")));
    assertEquals(
        Set.of("apiToken"),
        aliasesOf(
            added("config.properties", "; PAYMENT_API_TOKEN", "apiToken = \"" + value + "\"")));
    for (var above :
        List.of(
            "",
            "x",
            "\"\"\"PAYMENT_API_TOKEN",
            "'''PAYMENT_API_TOKEN",
            "label = \"\"\"PAYMENT_API_TOKEN\"\"\"",
            "\"\"\"PAYMENT_API_TOKEN\"\"\" + label",
            "inspect(\"\"\"PAYMENT_API_TOKEN\"\"\")",
            "\"\"\"PAYMENT_API_TOKEN\"\"\"; enabled = True",
            "f\"\"\"PAYMENT_API_TOKEN\"\"\"",
            "b\"\"\"PAYMENT_API_TOKEN\"\"\"",
            "\"\"\"PAYMENT_API_TOKEN \\\"\"\"")) {
      assertEquals(
          Set.of("apiToken"),
          aliasesOf(added("config.py", above, "apiToken = \"" + value + "\"")),
          above);
    }
  }

  @Test
  void languageCommentAliasesCollapseOnlyTheirOwnCredentialAndKeepRedaction() throws Exception {
    var value = fake.genericSecret(40);
    var files =
        List.of(
            added(
                "config.ini",
                "[Auth]",
                "; PAYMENT_API_TOKEN fallback",
                "apiToken = \"" + value + "\""),
            added(
                "config.properties",
                "! PAYMENT_API_TOKEN fallback",
                "apiToken = \"" + value + "\""),
            added(
                "payments.service",
                "[Service]",
                "; PAYMENT_API_TOKEN fallback",
                "Environment='apiToken=\"" + value + "\"'"),
            added(
                "payments.service.d/override.conf",
                "[Service]",
                "; PAYMENT_API_TOKEN fallback",
                "Environment='apiToken=\"" + value + "\"'"),
            added(
                "config.py",
                "\"\"\"PAYMENT_API_TOKEN fallback.\"\"\"",
                "apiToken = \"" + value + "\""));
    for (var file : files) {
      var own =
          modelFinding(
              file.filename(),
              15,
              "PAYMENT_API_TOKEN falls back to a hardcoded token",
              "The apiToken literal is " + value + ".");
      var other =
          modelFinding(
              file.filename(),
              20,
              "DB_PASSWORD falls back to a hardcoded password",
              "The apiToken constant is independent of this password.");
      var merged = merge(scan(true, false), response(own, other), List.of(file));
      assertEquals(2, merged.findings().size(), file.filename());
      assertTrue(merged.findings().contains(other));
      assertFalse(everySurface(merged).contains(value));
    }
  }

  @Test
  void luaSqlAndMarkupCommentAliasesStaySupported() {
    var value = fake.genericSecret(40);
    for (var file : List.of("config.lua", "config.sql")) {
      assertEquals(
          Set.of("apiToken", "PAYMENT_API_TOKEN"),
          aliasesOf(
              added(
                  file, "-- Used when PAYMENT_API_TOKEN is unset", "apiToken = \"" + value + "\"")),
          file);
    }
    for (var file :
        List.of("config.xml", "config.html", "CONFIG.XHTML", "config.svg", "config.htm")) {
      assertEquals(
          Set.of("apiToken", "PAYMENT_API_TOKEN"),
          aliasesOf(
              added(
                  file,
                  "<!-- Used when PAYMENT_API_TOKEN is unset -->",
                  "<config apiToken=\"" + value + "\" />")),
          file);
    }
  }

  @Test
  void commentMarkersInUnrelatedCodeDoNotCreateAliases() {
    var value = fake.genericSecret(40);
    for (var above :
        List.of(
            "--PAYMENT_API_TOKEN;",
            "<!-- PAYMENT_API_TOKEN -->",
            "String label = \"<!-- PAYMENT_API_TOKEN -->\";",
            "var key = \"PAYMENT_API_TOKEN\";")) {
      assertEquals(
          Set.of("apiToken"),
          aliasesOf(added("Config.java", above, "String apiToken = \"" + value + "\";")),
          above);
    }
    assertEquals(
        Set.of("apiToken"),
        aliasesOf(
            added(
                "config.xml",
                "<setting key=\"PAYMENT_API_TOKEN\" />",
                "<config apiToken=\"" + value + "\" />")));
  }

  @Test
  void namedSecretDuplicatesKeepThePathAndOtherCredentialGuards() {
    var value = fake.genericSecret(40);
    var file =
        addedWith(
            "service/src/Config.kt",
            40,
            Map.of(
                1,
                "payment = env[\"PAYMENT_API_TOKEN\"] ?: apiToken",
                40,
                "val apiToken = \"" + value + "\""));
    var other =
        modelFinding(
            "service/src/Config.kt",
            10,
            "Hardcoded DB_PASSWORD credential",
            "apiToken and PAYMENT_API_TOKEN are separate from DB_PASSWORD.");
    var near =
        modelFinding("src/Config.kt", 38, "Hardcoded apiToken", "The apiToken literal leaks.");
    var independent =
        modelFinding(
            "other/src/Config.kt", 10, "Hardcoded apiToken", "This file's apiToken literal leaks.");
    var merged = merge(scan(true, false), response(other, near, independent), List.of(file));
    assertEquals(3, merged.findings().size());
    assertTrue(merged.findings().stream().anyMatch(f -> f.title().equals(other.title())));
    assertTrue(merged.findings().stream().anyMatch(f -> f.title().equals(independent.title())));
    assertTrue(
        merged.findings().stream()
            .noneMatch(f -> f.file().equals(near.file()) && f.line() == near.line()));
  }

  @Test
  void aDocFindingIsLookedUpByItsWordsNotComparedWithEverySecret() {
    // Review of #1072: the doc lane must not walk every identified secret for every doc finding.
    var files = new ArrayList<FileDiff>();
    var models = new ArrayList<ReviewResponse.Finding>();
    for (int i = 0; i < 50; i++) {
      files.add(
          added(
              "svc" + i + "/Config.kt",
              "val apiToken" + i + " = \"" + fake.genericSecret(40) + "\""));
      models.add(
          modelFinding(
              "docs/svc" + i + ".md",
              1,
              "Token documented without rotation",
              "The hardcoded token is documented as permanent."));
    }
    var s = scan(true, false);
    var result = s.scan(files);
    long before = SecurityScan.IDENTITY_COMPARISONS.get();
    var merged =
        s.merge(ReviewResponse.builder().findings(models).build(), result, List.of(), Set.of());
    // One earlier-round lookup per detection and none for the doc findings, which name no
    // identifier, where a walk over every secret for every finding makes 2,500.
    assertEquals(50L, SecurityScan.IDENTITY_COMPARISONS.get() - before);
    assertEquals(100, merged.findings().size());
  }

  @Test
  void aBareCredentialWordKeyIsMatchedOnlyWithinTheLineTolerance() {
    var value = fake.genericSecret(40);
    var far =
        modelFinding(
            "app.py",
            20,
            "Password compared with == is not constant-time",
            "`if supplied == password:` leaks timing.");
    var merged =
        merge(
            scan(true, false),
            response(far),
            List.of(addedWith("app.py", 20, Map.of(1, "password = \"" + value + "\""))));
    assertEquals(2, merged.findings().size(), "'password' is a word, not a name for the secret");
  }

  @Test
  void anIdentifierIsTheLastSegmentOfADistinctiveKey() {
    var value = fake.genericSecret(40);
    assertEquals(
        "apiToken",
        SecurityScan.identifierOf(
            new SecretScanner.Hit(SecurityRule.GENERIC_SECRET, value, "config.apiToken")));
    assertEquals(
        "SCHEDULER_API_TOKEN",
        SecurityScan.identifierOf(
            new SecretScanner.Hit(SecurityRule.GENERIC_SECRET, value, "SCHEDULER_API_TOKEN")));
    assertNull(
        SecurityScan.identifierOf(
            new SecretScanner.Hit(SecurityRule.GENERIC_SECRET, value, "password")));
    assertNull(
        SecurityScan.identifierOf(new SecretScanner.Hit(SecurityRule.GENERIC_SECRET, value, null)));
    assertNull(
        SecurityScan.identifierOf(
            new SecretScanner.Hit(SecurityRule.AWS_ACCESS_KEY, value, "AWS_KEY")));
    assertTrue(SecurityScan.names("uses apiToken.", "apiToken"));
    assertTrue(SecurityScan.names("apiToken", "apiToken"));
    assertFalse(SecurityScan.names("uses paymentApiToken", "apiToken"));
    assertFalse(SecurityScan.names("uses x_apiToken", "apiToken"));
    assertTrue(SecurityScan.names("x_apiToken and apiToken", "apiToken"));
    assertFalse(SecurityScan.names("uses apiTokens", "apiToken"));
    assertFalse(SecurityScan.names(null, "apiToken"));
  }

  // --- #926: a model secret finding on an interpolation or a placeholder ---

  private static DiffLineResolver resolver(FileDiff... files) {
    var patches = new HashMap<String, String>();
    for (var file : files) {
      patches.put(file.filename(), file.patch());
    }
    return new DiffLineResolver(patches);
  }

  @Test
  void aModelSecretFindingOnAnInterpolatedValueIsDropped() {
    // Round 12: the ARG/ENV decoy on the go and csharp pull requests.
    var go =
        added(
            "go/Dockerfile",
            "FROM alpine:3.20",
            "ARG FUELRECON_API_TOKEN",
            "ENV FUELRECON_API_TOKEN=${FUELRECON_API_TOKEN}");
    var csharp =
        added(
            "csharp/Dockerfile",
            "WORKDIR /app",
            "ARG PERMIT_API_TOKEN",
            "ENV PERMIT_API_TOKEN=${PERMIT_API_TOKEN}");
    var response =
        response(
            modelFinding(
                "go/Dockerfile",
                3,
                "API token passed as build arg is persisted in the image config via ENV",
                "d"),
            modelFinding(
                "csharp/Dockerfile",
                3,
                "Registry token supplied as a build argument is persisted into the image ENV",
                "d"));
    for (var scan : List.of(SecurityScan.disabled(), scan(true, true))) {
      assertTrue(scan.withoutStandInSecrets(response, resolver(go, csharp)).findings().isEmpty());
    }
  }

  @Test
  void everyInterpolationAndPlaceholderSpellingIsAStandIn() {
    for (var line :
        List.of(
            "ENV API_TOKEN=${API_TOKEN}",
            "ENV API_TOKEN=${API_TOKEN:-}",
            "export API_TOKEN=$API_TOKEN",
            "set DB_PASSWORD=%DB_PASSWORD%",
            "  password: \"{{ .Values.dbPassword }}\"",
            "API_TOKEN=$(cat /run/secrets/token)",
            "FLEET_API_TOKEN=changeme",
            "client_secret: \"<your-client-secret>\"")) {
      var file = added("conf/app.env", line);
      var finding = modelFinding("conf/app.env", 1, "Hardcoded secret in config", "d");
      assertTrue(
          scan(true, false)
              .withoutStandInSecrets(response(finding), resolver(file))
              .findings()
              .isEmpty(),
          line);
    }
  }

  @Test
  void aStandInLineKeepsWhatIsNotASecretClaimOrNotAStandIn() {
    var docs =
        added(
            "docs/CONFIG-C.md",
            "ELEVATOR_LOG_PATH=/data/maintenance.csv",
            "FLEET_API_TOKEN=changeme");
    // Round 12's c finding: an unread config key, not a secret claim.
    var unread =
        modelFinding(
            "docs/CONFIG-C.md",
            2,
            "Example environment file documents FLEET_API_TOKEN, which no code reads",
            "d");
    var offDiff = modelFinding("docs/CONFIG-C.md", 40, "Hardcoded API token", "d");
    var noFile = modelFinding(null, 0, "Hardcoded API token", "d");
    var literal = fake.genericSecret(32);
    var real = added("app.env", "API_TOKEN=${API_TOKEN}", "DB_PASSWORD=\"" + literal + "\"");
    var mixed = added("mixed.env", "API_TOKEN=${API_TOKEN} DB_PASSWORD=\"" + literal + "\"");
    var noAssignment = added("notes.md", "Rotate the API token every quarter.");
    var response =
        response(
            unread,
            offDiff,
            noFile,
            modelFinding("app.env", 2, "Hardcoded database password", "d"),
            modelFinding("mixed.env", 1, "Hardcoded database password", "d"),
            modelFinding("notes.md", 1, "Token rotation policy is undocumented", "d"));
    var kept =
        scan(true, false)
            .withoutStandInSecrets(response, resolver(docs, real, mixed, noAssignment));
    assertSame(response, kept);
  }

  @Test
  void anUnrelatedModelFindingIsKeptButCannotQuoteTheSecret() throws Exception {
    var key = fake.googleApiKey();
    var sameLineOtherDefect =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("web/maps.js")
            .line(1)
            .title("Map is initialized before the DOM is ready")
            .description("Call init after load.")
            .suggestionOld("const maps = init('" + key + "');")
            .suggestionNew("window.onload = () => init('" + key + "');")
            .build();
    var farAway = modelFinding("web/maps.js", 40, "Leaked token in logs", "Mentions " + key + ".");
    var otherFile = modelFinding("web/other.js", 1, "Hardcoded secret", "Something else.");
    var merged =
        merge(
            scan(true, false),
            response(sameLineOtherDefect, farAway, otherFile),
            List.of(added("web/maps.js", "const maps = init('" + key + "');")));

    assertEquals(4, merged.findings().size());
    var kept = merged.findings().get(0);
    assertEquals("Map is initialized before the DOM is ready", kept.title());
    assertTrue(kept.suggestionOld().contains("[redacted: AIza…, 39 chars]"));
    assertTrue(kept.suggestionNew().contains("[redacted: AIza…, 39 chars]"));
    assertTrue(merged.findings().get(1).description().contains("[redacted: "));
    assertSame(otherFile, merged.findings().get(2), "nothing to scrub, so the instance is kept");
    assertFalse(everySurface(merged).contains(key));
  }

  @Test
  void aModelFindingQuotingTheRoundNineCLinePostsOnlyTheRedactedForm() throws Exception {
    var value = fake.genericSecret(40);
    var line = "static const char API_TOKEN[] = \"" + value + "\";";
    var redacted = "[redacted: " + value.substring(0, 4) + "…, 40 chars]";
    var quoting =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("src/client.c")
            .line(2)
            .title("Header is included twice")
            .description(
                "Line 2 reads `" + line + "` and sits between two includes of the same header.")
            .suggestionOld(line)
            .suggestionNew("#include \"client.h\"\n" + line)
            .build();
    var merged =
        merge(
            scan(true, false),
            response(quoting),
            List.of(added("src/client.c", "#include \"client.h\"", line)));

    assertEquals(2, merged.findings().size());
    var scanFinding = merged.findings().get(1);
    assertEquals(
        "Security scan: hardcoded credential in API_TOKEN ("
            + value.substring(0, 4)
            + "…, 40 chars)",
        scanFinding.title());
    var kept = merged.findings().get(0);
    assertEquals("static const char API_TOKEN[] = \"" + redacted + "\";", kept.suggestionOld());
    assertTrue(kept.description().contains(redacted));
    assertTrue(kept.suggestionNew().endsWith(redacted + "\";"));
    assertFalse(everySurface(merged).contains(value));
    assertFalse(everySurface(merged).contains(value.substring(4)));
  }

  @Test
  void aValueTheScanMissedIsStillNotEchoedByAModelFinding() throws Exception {
    var value = fake.genericSecret(40);
    // A declaration form the scan does not read: no detection, so no matched value to scrub.
    var line = "pub static API_TOKEN: Lazy<&str> = Lazy::new(|| \"" + value + "\");";
    var quoting = modelFinding("src/lib.rs", 1, "Hardcoded token", "Remove `" + line + "`.");
    var status = new ReviewResponse.PreviousFindingStatus(1, "unresolved", "Still `" + line + "`");
    var files = List.of(added("src/lib.rs", line));

    var merged =
        scan(true, false)
            .merge(
                ReviewResponse.builder()
                    .findings(List.of(quoting))
                    .previousFindingsStatus(List.of(status))
                    .build(),
                scan(true, false).scan(files),
                List.of(),
                Set.of());
    assertEquals(1, merged.findings().size());
    assertFalse(everySurface(merged).contains(value));
    assertTrue(merged.previousFindingsStatus().get(0).note().contains("[redacted: "));

    // The IaC half alone does not touch model text.
    var iacOnly = scan(false, true);
    var untouched = iacOnly.merge(response(quoting), iacOnly.scan(files), List.of(), Set.of());
    assertSame(quoting, untouched.findings().get(0));
    assertNull(SecurityScan.Scrubber.of(List.of(), 3.5).scrub(null));
  }

  @Test
  void aModelFindingWithNoFileIsKept() {
    var noFile = modelFinding(null, 1, "Hardcoded secret", "General note.");
    var merged =
        merge(
            scan(true, false),
            response(noFile),
            List.of(added("a.env", "K=" + fake.googleApiKey())));
    assertEquals(2, merged.findings().size());
  }

  @Test
  void aLongerSecretIsScrubbedBeforeAShorterOneItContains() {
    var result =
        new SecurityScan.Result(
            List.of(),
            List.of(
                new SecurityScan.Redaction("abcdefgh12345678", "[long]"),
                new SecurityScan.Redaction("abcdefgh", "[short]")),
            List.of());
    var merged =
        scan(true, false)
            .merge(
                response(modelFinding("x", 1, "t", "abcdefgh12345678 and abcdefgh")),
                result,
                List.of(),
                Set.of());
    assertEquals("[long] and [short]", merged.findings().get(0).description());
    assertNull(SecurityScan.Scrubber.of(result.redactions()).scrub(null));
    assertEquals("x", SecurityScan.Scrubber.of(List.of()).scrub("x"));
  }

  @Test
  void theScanSortsItsRedactionsLongestFirst() {
    var longer = "Zx9!" + fake.alnum(20);
    var result =
        scan(true, false)
            .scan(
                List.of(
                    added("a.py", "password = \"q8#Lm2!vRt9Z\"", "api_key = \"" + longer + "\"")));
    assertEquals(longer, result.redactions().get(0).literal());
  }

  // --- across rounds ---

  @Test
  void aFindingAnEarlierRoundRaisedAndLeftOpenIsNotRaisedAgain() {
    // #939: round two raised one new model finding, so it is the effective previous round and
    // round one's scan findings have no id in it; the scan must still not post them twice.
    var token = fake.githubToken();
    var files =
        List.of(
            added("rust/src/client.rs", "const T: &str = \"" + token + "\";"),
            added("rust/Dockerfile", "FROM rust:1.80", "USER root"));
    var s = scan(true, true);
    var roundOne = s.merge(response(), s.scan(files), List.of(), Set.of());
    assertEquals(2, roundOne.findings().size());
    var roundTwo =
        ReviewResponse.builder()
            .findings(
                List.of(modelFinding("rust/src/main.rs", 3, "Poller never started", "unwired")))
            .build();

    var merged =
        s.merge(
            response(),
            s.scan(files),
            roundTwo.findings(),
            Set.of(),
            List.copyOf(roundOne.findings()));

    assertTrue(merged.findings().isEmpty(), "no second thread: " + merged.findings());
    assertTrue(merged.previousFindingsStatus().isEmpty(), "they have no id in round two");

    // The same merge driven from a review's context reads the earlier rounds and their threads.
    var threads = new java.util.ArrayList<GitHubReviewClient.PullRequestComment>();
    for (int i = 0; i < roundOne.findings().size(); i++) {
      var posted = roundOne.findings().get(i);
      threads.add(
          GitHubReviewClient.PullRequestComment.builder(100L + i)
              .path(posted.file())
              .body(
                  new SuggestionFormatter()
                      .formatReviewComment(Finding.fromAiResponse(posted), true, i + 1))
              .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"))
              .build());
    }
    var rounds = List.of(roundTwo, roundOne);
    assertTrue(s.merge(response(), context(files, rounds, threads), BOT).findings().isEmpty());

    // With no thread of their own (summary-only, or refused by GitHub) they are raised again: a
    // re-raise is the only way they can still get one.
    assertEquals(
        roundOne.findings().stream().map(ReviewResponse.Finding::title).toList(),
        s.merge(response(), context(files, rounds, List.of()), BOT).findings().stream()
            .map(ReviewResponse.Finding::title)
            .toList());
  }

  /**
   * The model calls an older round's scan finding resolved on a file that changed, and the scan
   * still detects it (#1890). The verdict closes the finding, so the detection has to be raised.
   */
  @Test
  void aDetectionIsRaisedAgainInTheRoundThatClosesTheFindingItRepeats() {
    var files = List.of(added("rust/Dockerfile", "FROM rust:1.80", "USER root"));
    var s = scan(true, true);
    var roundOne = s.merge(response(), s.scan(files), List.of(), Set.of());
    var raised = roundOne.findings().getFirst();
    var roundTwo =
        ReviewResponse.builder()
            .findings(
                List.of(modelFinding("rust/src/main.rs", 3, "Poller never started", "unwired")))
            .build();
    var thread =
        GitHubReviewClient.PullRequestComment.builder(100L)
            .path(raised.file())
            .body(
                new SuggestionFormatter()
                    .formatReviewComment(Finding.fromAiResponse(raised), true, 1))
            .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"))
            .build();
    var ctx = context(files, List.of(roundTwo, roundOne), List.of(thread));

    for (var status : List.of("resolved", "unresolved")) {
      var answer =
          ReviewResponse.builder()
              .previousFindingsStatus(
                  List.of(
                      new ReviewResponse.PreviousFindingStatus(
                          2, status, "n", FollowUpRounds.key(raised))))
              .build();

      assertEquals(
          "resolved".equals(status) ? List.of(raised) : List.of(),
          s.merge(answer, ctx, BOT).findings(),
          status);
      var declined =
          ctx.toBuilder()
              .conversationComments(
                  List.of(
                      IssueComments.of(
                          200L,
                          "@thrillhousebot declined "
                              + raised.file()
                              + ":"
                              + raised.line()
                              + " — "
                              + raised.title(),
                          new GitHubReviewClient.ReviewResponse.User("maintainer"),
                          "OWNER",
                          "2026-01-02T00:00:00Z")))
              .build();
      assertEquals(List.of(), s.merge(answer, declined, BOT).findings(), status + ", declined");
    }
  }

  private static ReviewContextLoader.ReviewContext context(
      List<FileDiff> files,
      List<ReviewResponse> rounds,
      List<GitHubReviewClient.PullRequestComment> threads) {
    var patches = new HashMap<String, String>();
    files.forEach(file -> patches.put(file.filename(), file.patch()));
    return ReviewContextLoader.ReviewContext.builder(files, () -> new DiffLineResolver(patches))
        .priorAiResponseJsons(List.of("{}", "{}"))
        .priorAiResponses(rounds)
        .firstVisibleReview(false)
        .hasContext(true)
        .previousAiResponseJson("{}")
        .inlineComments(threads)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  @Test
  void anEarlierRoundFindingOnADifferentAnchorDoesNotStopANewDetection() {
    var files = List.of(added("rust/Dockerfile", "FROM rust:1.80", "USER root"));
    var s = scan(false, true);
    var earlier = s.merge(response(), s.scan(files), List.of(), Set.of()).findings().get(0);
    var elsewhere =
        ReviewResponse.Finding.builder()
            .risk(earlier.risk())
            .confidence(earlier.confidence())
            .file(earlier.file())
            .line(earlier.line())
            .title(earlier.title())
            .description(earlier.description())
            .suggestionOld("USER admin")
            .build();
    var otherFile =
        ReviewResponse.Finding.builder()
            .risk(earlier.risk())
            .confidence(earlier.confidence())
            .file("go/Dockerfile")
            .line(earlier.line())
            .title(earlier.title())
            .description(earlier.description())
            .suggestionOld(earlier.suggestionOld())
            .build();

    var merged =
        s.merge(response(), s.scan(files), List.of(), Set.of(), List.of(elsewhere, otherFile));

    assertEquals(List.of(earlier), merged.findings());
  }

  @Test
  void aScanFindingSavedByAnEarlierReleaseKeepsItsIdentityAndKey() {
    // #1260: the title and the provenance line are what identify a scan finding, so both are
    // spelled out here as an earlier release stored them.
    var saved =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file("Dockerfile")
            .line(2)
            .title("Security scan: final image stage runs as root")
            .description(
                """
                Earlier wording.

                _Raised by the deterministic security scan: a pattern match on the added lines, not \
                model output, so it is not put to the second-pass verifier._\
                """)
            .suggestionOld("USER root")
            .build();
    var files = List.of(added("Dockerfile", "FROM rust:1.80", "USER root"));
    var s = scan(false, true);

    assertTrue(SecurityScan.raisedByScan(saved.title(), saved.description()));
    var detected = s.merge(response(), s.scan(files), List.of(), Set.of()).findings().get(0);
    assertEquals(
        "ef3025e4",
        SuggestionFormatter.findingKey(detected.file(), detected.line(), detected.title()));

    var merged = s.merge(response(), s.scan(files), List.of(saved), Set.of());

    assertTrue(merged.findings().isEmpty(), "no second comment: " + merged.findings());
    assertEquals("unresolved", merged.previousFindingsStatus().get(0).status());
  }

  @Test
  void aSecretThePreviousRoundRaisedIsTrackedNotRaisedAgain() {
    var token = fake.githubToken();
    var files = List.of(added("app.env", "X=1", "T=" + token));
    var s = scan(true, false);
    var previous = s.merge(response(), s.scan(files), List.of(), Set.of()).findings();
    var moved = List.of(added("app.env", "X=1", "Y=2", "T=" + token));

    // The model claims it resolved; the scan still sees it.
    var reported =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", "fixed " + token)))
            .build();
    var merged = s.merge(reported, s.scan(moved), previous, Set.of());

    assertTrue(merged.findings().isEmpty(), "no second comment for the same secret");
    assertEquals(1, merged.previousFindingsStatus().size());
    var status = merged.previousFindingsStatus().get(0);
    assertEquals("unresolved", status.status());
    assertFalse(status.note().contains(token));
  }

  @Test
  void twoValuesOfOneFormatInOneFileEachKeepTheirOwnPrior() {
    var first = fake.githubToken();
    var second = fake.githubToken();
    var s = scan(true, false);
    var previous =
        s.merge(
                response(),
                s.scan(List.of(added("app.env", "X=1", "A=" + first, "Y=2", "Z=3", "B=" + second))),
                List.of(),
                Set.of())
            .findings();
    assertEquals(2, previous.size());
    assertEquals(previous.get(0).title(), previous.get(1).title(), "the redaction shows no more");

    // Both still present, one line lower: both stay open, neither is re-posted.
    var bothStay =
        s.merge(
            response(),
            s.scan(
                List.of(added("app.env", "W=0", "X=1", "A=" + first, "Y=2", "Z=3", "B=" + second))),
            previous,
            Set.of());
    assertTrue(bothStay.findings().isEmpty());
    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", stillDetectedNote()),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", stillDetectedNote())),
        bothStay.previousFindingsStatus());

    // The first is removed: the one left keeps the nearer prior open and the other is resolved.
    var firstGone =
        s.merge(
            response(),
            s.scan(List.of(added("app.env", "X=1", "Y=2", "Z=3", "B=" + second))),
            previous,
            Set.of());
    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "resolved", noLongerDetectedNote()),
            new ReviewResponse.PreviousFindingStatus(2, "unresolved", stillDetectedNote())),
        firstGone.previousFindingsStatus());
  }

  @Test
  void aPrivateKeyHeaderEndingOneHunkDoesNotReadTheNextHunksFirstLine() {
    var patch =
        String.join(
                "\n",
                "@@ -1,1 +1,2 @@",
                " class Keys {",
                "+  static final String HEADER = \"" + FakeCredentials.pemHeader("RSA") + "\";",
                "@@ -40,1 +41,1 @@",
                " " + fake.pemBodyLine())
            + "\n";
    var file =
        FileDiff.builder("Keys.java")
            .status("modified")
            .additions(1)
            .changes(1)
            .patch(patch)
            .build();
    assertTrue(scan(true, false).scan(List.of(file)).detections().isEmpty());
  }

  @Test
  void aTrackedFindingTheModelDidNotReportIsAppendedUnresolved() {
    var files = List.of(added("app.env", "T=" + fake.githubToken()));
    var s = scan(true, false);
    var raised = s.merge(response(), s.scan(files), List.of(), Set.of()).findings();
    var other = modelFinding("b.java", 1, "t", "d");
    var previous = List.of(other, raised.get(0));

    var merged = s.merge(response(), s.scan(files), previous, Set.of());
    assertEquals(
        List.of(new ReviewResponse.PreviousFindingStatus(2, "unresolved", stillDetectedNote())),
        merged.previousFindingsStatus());
  }

  @Test
  void aMaintainersJustificationOfATrackedFindingIsKept() {
    var files = List.of(added("app.env", "T=" + fake.githubToken()));
    var s = scan(true, false);
    var previous = s.merge(response(), s.scan(files), List.of(), Set.of()).findings();
    var justified =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "justified", "test value")))
            .build();
    var merged = s.merge(justified, s.scan(files), previous, Set.of());
    assertEquals("justified", merged.previousFindingsStatus().get(0).status());
    assertEquals("test value", merged.previousFindingsStatus().get(0).note());
  }

  /**
   * A secret finding posted while the redacted form in its title counted UTF-16 units is the same
   * finding after the form counts characters: it stays open as a previous finding and is not raised
   * a second time under the new title, on this round or as one an earlier round left open.
   */
  @Test
  void aSecretFindingPostedUnderTheEarlierRedactedFormIsKnownAgain() {
    // Written in pieces so that the line holds no literal the scan reads as a secret.
    var secret = "p😀ss" + "w0rd-" + "Zq8vK2mX7tR4" + "nB6yH1cJ5fL3";
    var files = List.of(added("config/app.py", "password = \"" + secret + "\""));
    var s = scan(true, false);
    var now = s.merge(response(), s.scan(files), List.of(), Set.of()).findings();
    assertEquals(1, now.size());
    var hit = new SecretScanner.Hit(SecurityRule.GENERIC_SECRET, secret, "password");
    var newForm = SecretScanner.redact(hit);
    var earlierForm = SecretScanner.redactInUnits(hit);
    assertNotEquals(newForm, earlierForm);
    assertTrue(now.get(0).title().contains("(" + newForm + ")"), now.get(0).title());
    var posted = now.get(0);
    // A secret finding quotes no line, now as in v0.9.3, so only its title held the earlier form:
    // the anchor half of its key is the same under both forms.
    assertNull(posted.suggestionOld());
    var postedEarlier =
        ReviewResponse.Finding.builder()
            .risk(posted.risk())
            .confidence(posted.confidence())
            .file(posted.file())
            .line(posted.line())
            .title(posted.title().replace(newForm, earlierForm))
            .description(posted.description())
            .suggestionOld(posted.suggestionOld())
            .suggestionNew(posted.suggestionNew())
            .build();

    var asPrevious = s.merge(response(), s.scan(files), List.of(postedEarlier), Set.of());
    assertTrue(asPrevious.findings().isEmpty(), asPrevious.findings().toString());
    assertEquals(
        List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", stillDetectedNote())),
        asPrevious.previousFindingsStatus());

    var fromAnEarlierRound =
        s.merge(response(), s.scan(files), List.of(), Set.of(), List.of(postedEarlier));
    assertTrue(fromAnEarlierRound.findings().isEmpty(), fromAnEarlierRound.findings().toString());

    // A maintainer's decline of the finding as it was posted then still covers this value.
    var afterDecline =
        mergeAfterDecline(s, response(), files, List.of(), List.of(postedEarlier)).findings();
    assertTrue(afterDecline.isEmpty(), afterDecline.toString());

    // Another title is another finding, as before.
    var other =
        ReviewResponse.Finding.builder()
            .risk(posted.risk())
            .confidence(posted.confidence())
            .file(posted.file())
            .line(posted.line())
            .title(posted.title().replace(newForm, "x…, 9 chars"))
            .description(posted.description())
            .build();
    assertEquals(1, s.merge(response(), s.scan(files), List.of(other), Set.of()).findings().size());
  }

  @Test
  void aSettledPriorIsNotTrackedSoAReAddedSecretIsRaised() {
    var files = List.of(added("app.env", "T=" + fake.githubToken()));
    var s = scan(true, false);
    var previous = s.merge(response(), s.scan(files), List.of(), Set.of()).findings();
    var merged = s.merge(response(), s.scan(files), previous, Set.of(1));
    assertEquals(1, merged.findings().size());
    assertTrue(merged.previousFindingsStatus().isEmpty());
  }

  @Test
  void aPriorScanFindingNoLongerDetectedInAScannedFileIsResolved() {
    var s = scan(true, true);
    var previous =
        s.merge(
                response(),
                s.scan(
                    List.of(
                        added("app.env", "T=" + fake.githubToken()),
                        added("pod.yaml", "  hostNetwork: true"))),
                List.of(),
                Set.of())
            .findings();
    var model =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still there")))
            .build();
    var merged =
        s.merge(
            model,
            s.scan(
                List.of(added("app.env", "T=${TOKEN}"), added("pod.yaml", "  hostNetwork: false"))),
            previous,
            Set.of());
    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "resolved", noLongerDetectedNote()),
            new ReviewResponse.PreviousFindingStatus(2, "resolved", noLongerDetectedNote())),
        merged.previousFindingsStatus());
  }

  @Test
  void aPriorScanFindingIsLeftAloneWhenTheScanCouldNotSeeItsFileOrItsHalfIsOff() {
    var s = scan(true, true);
    var previous =
        s.merge(
                response(),
                s.scan(
                    List.of(
                        added("app.env", "T=" + fake.githubToken()),
                        added("pod.yaml", "  hostNetwork: true"))),
                List.of(),
                Set.of())
            .findings();
    // The secret's file left the scanned set; the IaC half is off this round.
    var merged =
        scan(true, false)
            .merge(
                response(),
                scan(true, false).scan(List.of(added("pod.yaml", "  hostNetwork: false"))),
                previous,
                Set.of());
    assertTrue(merged.previousFindingsStatus().isEmpty());

    // A settled prior, and a prior the scan did not write, are never touched.
    var model = modelFinding("app.env", 1, "Some model finding", "d");
    var untouched =
        s.merge(
            response(),
            s.scan(List.of(added("app.env", "T=1"), added("pod.yaml", "a: b"))),
            List.of(
                previous.get(0),
                model,
                ReviewResponse.Finding.builder()
                    .risk("high")
                    .confidence("high")
                    .line(1)
                    .title(previous.get(1).title())
                    .description("d")
                    .build()),
            Set.of(1));
    assertTrue(untouched.previousFindingsStatus().isEmpty());
  }

  @Test
  void anUnrelatedStatusIsKeptAndItsNoteScrubbed() {
    var token = fake.githubToken();
    var s = scan(true, false);
    var reported =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "resolved", "moved " + token),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "no secret here")))
            .build();
    var merged =
        s.merge(
            reported,
            s.scan(List.of(added("a.env", "T=" + token))),
            List.of(modelFinding("x", 1, "a", "b"), modelFinding("y", 1, "c", "d")),
            Set.of());
    assertFalse(merged.previousFindingsStatus().get(0).note().contains(token));
    assertSame(reported.previousFindingsStatus().get(1), merged.previousFindingsStatus().get(1));
  }

  @Test
  void theMergeGoesThroughTheReviewContext() {
    var token = fake.githubToken();
    var files = List.of(added("app.env", "T=" + token));
    var s = scan(true, false);
    var firstRound = s.merge(response(), context(files, List.of()), BOT);
    assertEquals(1, firstRound.findings().size());

    var secondRound = s.merge(response(), context(files, List.of(firstRound)), BOT);
    assertTrue(secondRound.findings().isEmpty());
    assertEquals("unresolved", secondRound.previousFindingsStatus().get(0).status());
  }

  @Test
  void theConfiguredScanReadsItsSwitches() {
    var config = mock(ThrillhouseConfig.class);
    var review = mock(ThrillhouseConfig.ReviewConfig.class);
    var security = mock(ThrillhouseConfig.SecurityScanConfig.class);
    when(config.review()).thenReturn(review);
    when(review.securityScan()).thenReturn(security);
    when(security.secretsEnabled()).thenReturn(true);
    when(security.iacEnabled()).thenReturn(false);
    when(security.entropyThreshold()).thenReturn(3.5);
    when(security.skippedFiles()).thenReturn(SKIPPED);
    var github = mock(ThrillhouseConfig.GitHubConfig.class);
    when(config.github()).thenReturn(github);
    var appKey = pkcs1Base64();
    when(github.privateKey()).thenReturn(pem(appKey, "\n"));
    when(github.webhookSecret()).thenReturn("configured-webhook-secret");
    var configured = new SecurityScan(config);
    assertTrue(configured.enabled());
    assertTrue(
        configured.scan(List.of(added("pod.yaml", "  privileged: true"))).detections().isEmpty());

    // The posted fingerprint is keyed from the App private key, and the webhook secret has no
    // part in it: a marker gives nothing to test a guessed webhook secret against.
    var posted = configured.contentFingerprint(SecurityRule.JWT, "x");
    when(github.webhookSecret()).thenReturn("another-webhook-secret");
    assertEquals(posted, new SecurityScan(config).contentFingerprint(SecurityRule.JWT, "x"));
    assertNotEquals(
        posted,
        SecurityScan.contentFingerprint(
            "HmacSHA256",
            SecurityScan.webhookKey("configured-webhook-secret"),
            SecurityRule.JWT,
            "x"));
    // The same key spelled on one line with \\n escapes, as .env needs, gives the same marker.
    when(github.privateKey()).thenReturn(pem(appKey, "\\n"));
    assertEquals(posted, new SecurityScan(config).contentFingerprint(SecurityRule.JWT, "x"));
    // Another App key gives another.
    when(github.privateKey()).thenReturn(pem(pkcs1Base64(), "\n"));
    assertNotEquals(posted, new SecurityScan(config).contentFingerprint(SecurityRule.JWT, "x"));
  }

  @Test
  void anAppKeyThatDoesNotParseGivesTheBlankKeyAndNeverTheWebhookSecret() {
    assertEquals(0, SecurityScan.appKeyMaterial(null).length);
    assertEquals(0, SecurityScan.appKeyMaterial("not a key").length);
    assertNotEquals(0, SecurityScan.appKeyMaterial(pem(pkcs1Base64(), "\n")).length);
    // A missing webhook secret still gives the key earlier markers are compared under.
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        SecurityScan.webhookKey(""), SecurityScan.webhookKey(null));
  }

  /** A fresh 2048-bit RSA key as the base64 of its PKCS#1 form, the one GitHub hands out. */
  private static String pkcs1Base64() {
    try {
      var generator = java.security.KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      var pkcs8 = generator.generateKeyPair().getPrivate().getEncoded();
      // A 2048-bit key's PKCS#8 form is a fixed 26-byte header and then the PKCS#1 key.
      return java.util.Base64.getEncoder()
          .encodeToString(java.util.Arrays.copyOfRange(pkcs8, 26, pkcs8.length));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String pem(String base64, String lineBreak) {
    return "-----BEGIN RSA PRIVATE KEY-----"
        + lineBreak
        + base64
        + lineBreak
        + "-----END RSA PRIVATE KEY-----";
  }

  @Test
  void theIacHalfAloneEnablesTheScanAndScrubsNothing() {
    var s = scan(false, true);
    assertTrue(s.enabled());
    var model = modelFinding("src/App.java", 1, "t", "d");
    var merged = merge(s, response(model), List.of(added("pod.yaml", "  hostIPC: true")));
    assertSame(model, merged.findings().get(0));
  }

  @Test
  void contextLinesAreNotScannedForSecrets() {
    var patch = "@@ -1,1 +1,2 @@\n K=" + fake.googleApiKey() + "\n+X=1\n";
    var file =
        FileDiff.builder("a.env").status("modified").additions(1).changes(1).patch(patch).build();
    assertTrue(merge(scan(true, false), response(), List.of(file)).findings().isEmpty());
  }

  @Test
  void aPrivateKeyBodyEndsAtTheFileOrAtAContextLine() {
    var toEnd = fake.pemBodyLine();
    var result =
        scan(true, false).scan(List.of(added("k.pem", FakeCredentials.pemHeader(""), toEnd)));
    assertEquals(toEnd, result.redactions().get(0).literal());

    var body = fake.pemBodyLine();
    var unchanged = fake.pemBodyLine();
    var patch =
        "@@ -1,1 +1,3 @@\n+"
            + FakeCredentials.pemHeader("EC")
            + "\n+"
            + body
            + "\n "
            + unchanged
            + "\n";
    var redactions =
        scan(true, false)
            .scan(
                List.of(
                    FileDiff.builder("k.pem")
                        .status("modified")
                        .additions(2)
                        .changes(2)
                        .patch(patch)
                        .build()))
            .redactions();
    assertEquals(List.of(body), redactions.stream().map(SecurityScan.Redaction::literal).toList());
  }

  @Test
  void aPrivateKeyBodyStopsAtTheEndOfItsHunk() {
    var body = fake.pemBodyLine();
    var laterHunk = fake.pemBodyLine();
    var patch =
        String.join(
                "\n",
                "@@ -0,0 +1,2 @@",
                "+" + FakeCredentials.pemHeader("RSA"),
                "+" + body,
                "@@ -9,0 +11,1 @@",
                "+" + laterHunk)
            + "\n";
    var redactions =
        scan(true, false)
            .scan(
                List.of(
                    FileDiff.builder("k.pem")
                        .status("modified")
                        .additions(3)
                        .changes(3)
                        .patch(patch)
                        .build()))
            .redactions();
    assertEquals(List.of(body), redactions.stream().map(SecurityScan.Redaction::literal).toList());
  }

  @Test
  void aSummaryThatReachesTheMergeIsScrubbedToo() {
    var key = fake.googleApiKey();
    var summary =
        ReviewResponse.Summary.builder()
            .overallAssessment("Adds " + key)
            .prPurpose("Purpose " + key)
            .descriptionGaps(List.of("gap " + key))
            .suggestedLabels(List.of("security"))
            .fileSummaries(List.of(new ReviewResponse.FileSummary("a.env", "sets " + key)))
            .walkthroughDiagram("flowchart TD\n  A[" + key + "]")
            .build();
    var merged =
        merge(
            scan(true, false),
            ReviewResponse.builder().summary(summary).build(),
            List.of(added("a.env", "K=" + key)));
    var scrubbed = merged.summary();
    assertEquals(1, scrubbed.totalFindings());
    assertEquals(1, scrubbed.critical());
    var text =
        String.join(
            "|",
            scrubbed.overallAssessment(),
            scrubbed.prPurpose(),
            scrubbed.descriptionGaps().get(0),
            scrubbed.fileSummaries().get(0).summary(),
            scrubbed.walkthroughDiagram());
    assertFalse(text.contains(key), text);
    assertEquals(List.of("security"), scrubbed.suggestedLabels());
    assertEquals("a.env", scrubbed.fileSummaries().get(0).path());
  }

  @Test
  void aPriorOnAFileTheScanDidNotReadIsNotClosedByAnotherFileOfThatPathSuffix() {
    var s = scan(false, true);
    var raised =
        s.merge(
                response(),
                s.scan(List.of(added("deploy/pod.yaml", "  hostNetwork: true"))),
                List.of(),
                Set.of())
            .findings();
    var listedWithoutPatch = FileDiff.builder("deploy/pod.yaml").status("modified").build();

    var merged =
        s.merge(
            response(),
            s.scan(List.of(listedWithoutPatch, added("eu/deploy/pod.yaml", "  hostPID: false"))),
            raised,
            Set.of());

    assertEquals(List.of(), merged.previousFindingsStatus());
  }

  /**
   * The statuses of a round after {@code deploy/pod.yaml} was raised on and then renamed to {@code
   * k8s/main.yaml}, listed as {@code listing} sets it, beside a scanned file whose path ends as the
   * old one does.
   */
  private static ReviewResponse afterRename(
      java.util.function.UnaryOperator<FileDiff.Builder> listing) {
    var s = scan(false, true);
    var raised =
        s.merge(
            response(),
            context(List.of(added("deploy/pod.yaml", "  hostNetwork: true")), List.of()),
            BOT);
    assertEquals(1, raised.findings().size());
    var renamed =
        listing
            .apply(
                FileDiff.builder("k8s/main.yaml")
                    .status("renamed")
                    .previousFilename("deploy/pod.yaml"))
            .build();
    var files = List.of(renamed, added("eu/deploy/pod.yaml", "  hostPID: false"));
    var ctx =
        ReviewContextLoader.ReviewContext.builder(
                files,
                () ->
                    new DiffLineResolver(
                        Map.of(),
                        List.of(),
                        DiffLineResolver.HeadFiles.NONE,
                        podIsNow("k8s/main.yaml", DiffLineResolver.FileChange.CHANGED)))
            .reviewableFiles(
                files.stream().filter(f -> !ReviewDiffFormatter.isPureRename(f)).toList())
            .priorAiResponses(List.of(raised))
            .hasContext(true)
            .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
            .build()
            .withVerifiedWriters(KnownWriters.ALL);
    return s.merge(response(), ctx, BOT);
  }

  /**
   * Round one raises on {@code deploy/pod.yaml}, round two something else, and the file is {@code
   * k8s/main.yaml} by round three: in the pull request's listing, or only between its heads.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void anOlderRoundsFindingOnARenamedFileIsNotRaisedAgain(boolean inTheListing) {
    var s = scan(false, true);
    var line = "  hostNetwork: true";
    var roundOne =
        s.merge(response(), s.scan(List.of(added("deploy/pod.yaml", line))), List.of(), Set.of());
    var raised = roundOne.findings().getFirst();
    var roundTwo =
        ReviewResponse.builder()
            .findings(List.of(modelFinding("src/main.rs", 3, "Poller never started", "unwired")))
            .build();
    var thread =
        GitHubReviewClient.PullRequestComment.builder(100L)
            .path(raised.file())
            .body(
                new SuggestionFormatter()
                    .formatReviewComment(Finding.fromAiResponse(raised), true, 1))
            .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"))
            .build();
    var moved = added("k8s/main.yaml", line).toBuilder();
    if (inTheListing) {
      moved.status("renamed").previousFilename("deploy/pod.yaml");
    }
    var file = moved.build();
    var changes = podIsNow(file.filename(), DiffLineResolver.FileChange.CHANGED);
    var ctx =
        context(List.of(file), List.of(roundTwo, roundOne), List.of(thread)).toBuilder()
            .lineResolverSupplier(
                () ->
                    new DiffLineResolver(
                        Map.of(file.filename(), file.patch()),
                        List.of(file.filename()),
                        DiffLineResolver.HeadFiles.NONE,
                        changes))
            .build();

    assertEquals(List.of(), s.merge(response(), ctx, BOT).findings());

    // The round right after the one that raised it tracks it by its number.
    var next = ctx.toBuilder().priorAiResponses(List.of(roundOne)).build();
    var merged = s.merge(response(), next, BOT);
    assertEquals(List.of(), merged.findings());
    assertEquals(
        List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", stillDetectedNote())),
        merged.previousFindingsStatus());
  }

  /** {@code deploy/pod.yaml} of every round is {@code now}; every other file is where it was. */
  private static DiffLineResolver.RoundChanges podIsNow(
      String now, DiffLineResolver.FileChange change) {
    return new DiffLineResolver.RoundChanges() {
      @Override
      public DiffLineResolver.FileChange since(int round, String path) {
        return change;
      }

      @Override
      public DiffLineResolver.Whereabouts whereabouts(int round, String path) {
        return new DiffLineResolver.Whereabouts(
            change, "deploy/pod.yaml".equals(path) ? now : path, null, true);
      }
    };
  }

  /**
   * The base branch's {@code deploy/pod.yaml} moved to {@code k8s/base.yaml} before the finding was
   * raised, on another file at that name. When the heads cannot be compared the listing's rename
   * does not say where that one is.
   */
  @Test
  void aRenameInTheListingAloneClosesNoScanFinding() {
    var s = scan(false, true);
    var line = "  hostNetwork: true";
    var raised =
        s.merge(response(), s.scan(List.of(added("deploy/pod.yaml", line))), List.of(), Set.of());
    var other =
        added("k8s/base.yaml", "  hostNetwork: false").toBuilder()
            .status("renamed")
            .previousFilename("deploy/pod.yaml")
            .build();

    var merged = s.merge(response(), context(List.of(other), List.of(raised)), BOT);

    assertEquals(List.of(), merged.previousFindingsStatus());
  }

  /** {@code files}, of which {@code moved} is what {@code deploy/pod.yaml} was in every round. */
  private static ReviewContextLoader.ReviewContext afterMove(
      List<FileDiff> files, String moved, List<ReviewResponse> rounds) {
    var patches = new HashMap<String, String>();
    files.forEach(file -> patches.put(file.filename(), file.patch()));
    var changes = podIsNow(moved, DiffLineResolver.FileChange.UNCHANGED);
    return context(files, rounds).toBuilder()
        .lineResolverSupplier(
            () ->
                new DiffLineResolver(
                    patches,
                    patches.keySet(),
                    path ->
                        Optional.of(
                            patches.get(path).lines().skip(1).map(l -> l.substring(1)).toList()),
                    changes))
        .build();
  }

  @Test
  void aDeclineCoversTheFileItWasGivenOnUnderTheNameItHasNow() {
    var s = scan(false, true);
    var line = "  hostNetwork: true";
    var raised =
        s.merge(response(), s.scan(List.of(added("deploy/pod.yaml", line))), List.of(), Set.of());
    var declined =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(new ReviewResponse.PreviousFindingStatus(1, "justified", "declined")))
            .build();
    var moved = added("k8s/main.yaml", line);
    var another = added("deploy/pod.yaml", line);

    // The round right after the decline, and one a round later.
    for (var rounds : List.of(List.of(declined, raised), List.of(response(), declined, raised))) {
      assertEquals(
          List.of(),
          s.merge(response(), afterMove(List.of(moved), "k8s/main.yaml", rounds), BOT).findings());
      assertEquals(
          List.of("deploy/pod.yaml"),
          s
              .merge(response(), afterMove(List.of(moved, another), "k8s/main.yaml", rounds), BOT)
              .findings()
              .stream()
              .map(ReviewResponse.Finding::file)
              .toList(),
          "another file at the old name was never declined");
    }
  }

  @Test
  void aCarriedSecretFindingIsNotReadInAnotherFileAtItsOldName() {
    var s = scan(false, false);
    // The other file holds the very line the finding quotes.
    var standIn = added("deploy/pod.yaml", "API_TOKEN=changeme");
    var finding =
        modelFinding("deploy/pod.yaml", 1, "Hardcoded API token", "A token is written out.")
            .toBuilder()
            .suggestionOld("API_TOKEN=changeme")
            .build();
    var files = List.of(standIn, added("k8s/main.yaml", "API_TOKEN=q8Lm2vRt9Z"));

    var closes = new HashMap<String, Boolean>();
    for (var now : Arrays.asList("deploy/pod.yaml", "k8s/main.yaml", null)) {
      closes.put(
          now,
          s.reportsCarriedStandInSecret(
              finding, 0, afterMove(files, now, List.of()).lineResolver()));
    }

    assertEquals(true, closes.get("deploy/pod.yaml"));
    assertEquals(false, closes.get("k8s/main.yaml"));
    assertEquals(false, closes.get(null), "it stands under other names");
  }

  @Test
  void aPriorWithNoFileIsLeftAloneByTheScan() {
    var s = scan(false, true);
    var noFile =
        modelFinding("x", 1, "The change has no tests", "d").toBuilder().file(null).build();
    var previous = ReviewResponse.builder().findings(List.of(noFile)).build();

    var merged =
        s.merge(
            response(),
            context(List.of(added("pod.yaml", "  hostPID: false")), List.of(previous)),
            BOT);

    assertEquals(List.of(), merged.previousFindingsStatus());
    assertEquals(List.of(), merged.findings());
  }

  @Test
  void aPriorOnARenamedFileIsClosedOnlyWhenThatFileWasScanned() {
    assertEquals(
        List.of(),
        afterRename(file -> file.additions(9000).changes(9000)).previousFindingsStatus(),
        "its diff is too large to display");
    assertEquals(
        List.of(), afterRename(file -> file).previousFindingsStatus(), "listed without a change");

    var clean =
        afterRename(
            file -> file.additions(1).changes(1).patch("@@ -0,0 +1,1 @@\n+  hostNetwork: false"));
    assertEquals(
        List.of(new ReviewResponse.PreviousFindingStatus(1, "resolved", noLongerDetectedNote())),
        clean.previousFindingsStatus());

    var still =
        afterRename(
            file -> file.additions(1).changes(1).patch("@@ -0,0 +1,1 @@\n+  hostNetwork: true"));
    assertEquals(
        List.of(new ReviewResponse.PreviousFindingStatus(1, "unresolved", stillDetectedNote())),
        still.previousFindingsStatus());
    assertEquals(List.of(), still.findings(), "it is not raised a second time");
  }

  @Test
  void anIacPriorIsTrackedOnlyByItsOwnAnchor() {
    var s = scan(false, true);
    var files = List.of(added("pod.yaml", "  hostNetwork: true", "  hostPID: true"));
    var previous = s.merge(response(), s.scan(files), List.of(), Set.of()).findings();
    assertEquals(2, previous.size(), "same title, different lines: two findings");

    // hostPID was removed; hostNetwork stays and a new hostIPC line joins under the same title.
    var next = List.of(added("pod.yaml", "  hostNetwork: true", "  hostIPC: true"));
    var merged = s.merge(response(), s.scan(next), previous, Set.of());
    assertEquals(
        List.of("hostIPC: true"),
        merged.findings().stream().map(ReviewResponse.Finding::suggestionOld).toList());
    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "unresolved", stillDetectedNote()),
            new ReviewResponse.PreviousFindingStatus(2, "resolved", noLongerDetectedNote())),
        merged.previousFindingsStatus());
  }

  @Test
  void priorsWithNoFileOrAnotherTitleAreNotTracked() {
    var s = scan(true, false);
    var files = List.of(added("app.env", "T=" + fake.githubToken()));
    var raised = s.merge(response(), s.scan(files), List.of(), Set.of()).findings().get(0);
    var noFile =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .line(1)
            .title(raised.title())
            .description("d")
            .build();
    var otherTitle =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file("app.env")
            .line(1)
            .title("Hardcoded token")
            .description("d")
            .build();
    var otherFile =
        ReviewResponse.Finding.builder()
            .risk("critical")
            .confidence("high")
            .file("other.env")
            .line(1)
            .title(raised.title())
            .description("d")
            .build();
    var otherScanTitle =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("high")
            .file("app.env")
            .line(1)
            .title(SecurityRule.HOST_NAMESPACE.iacTitle())
            .description("d")
            .suggestionOld("x")
            .build();
    var merged =
        s.merge(
            response(),
            s.scan(files),
            List.of(noFile, otherTitle, otherFile, otherScanTitle),
            Set.of());
    assertEquals(1, merged.findings().size());
    assertTrue(merged.previousFindingsStatus().isEmpty());
  }

  @Test
  void aModelTitleThatIsMissingOrOnlyPunctuationIsNotADuplicateByWords() {
    var key = fake.googleApiKey();
    var untitled = modelFinding("a.env", 1, null, "d");
    var punctuated = modelFinding("a.env", 1, "[nit]: rename K", "d");
    var merged =
        merge(
            scan(true, false), response(untitled, punctuated), List.of(added("a.env", "K=" + key)));
    assertEquals(3, merged.findings().size());
  }

  // --- a standing decline (#982) ---

  private static ReviewResponse.Finding at(ReviewResponse.Finding finding, String file, int line) {
    return ReviewResponse.Finding.builder()
        .risk(finding.risk())
        .confidence(finding.confidence())
        .file(file)
        .line(line)
        .title(finding.title())
        .description(finding.description())
        .suggestionOld(finding.suggestionOld())
        .suggestionNew(finding.suggestionNew())
        .build();
  }

  private static ReviewResponse mergeAfterDecline(
      SecurityScan scan,
      ReviewResponse response,
      List<FileDiff> files,
      List<ReviewResponse.Finding> previous,
      List<ReviewResponse.Finding> declined) {
    // The head moved since the previous round: only what a decline carries can match.
    return scan.merge(
        response,
        scan.scan(files),
        previous,
        Set.of(),
        List.of(),
        new SecurityScan.Declines(declined, false));
  }

  @Test
  void aDeclinedSecretIsNotRaisedAgainUntilItsValueChanges() {
    var token = fake.githubToken();
    var s = scan(true, false);
    var declined =
        s.merge(
                response(),
                s.scan(List.of(added("app.env", "X=1", "T=" + token))),
                List.of(),
                Set.of())
            .findings();
    assertEquals(1, declined.size());
    assertTrue(declined.get(0).description().contains("<!-- thrillhousebot:scan-content="));

    var same =
        mergeAfterDecline(
            s, response(), List.of(added("app.env", "X=1", "T=" + token)), List.of(), declined);
    assertTrue(same.findings().isEmpty(), same.findings().toString());
    assertTrue(same.previousFindingsStatus().isEmpty());

    // The anchor is the content, not the line number: a push above it moves it, nothing more.
    var moved = List.of(added("app.env", "X=1", "Y=2", "T=" + token));
    assertTrue(mergeAfterDecline(s, response(), moved, List.of(), declined).findings().isEmpty());

    // Another token of the format has the same title — prefix and length are all it shows — but
    // it is not the value the maintainer declined.
    var rotated = List.of(added("app.env", "X=1", "T=" + fake.githubToken()));
    var raised = mergeAfterDecline(s, response(), rotated, List.of(), declined).findings();
    assertEquals(1, raised.size());
    assertEquals(declined.get(0).title(), raised.get(0).title());
  }

  @Test
  void aDeclineFromBeforeTheFingerprintCoversItsTitleAndAnchorOnlyOnAnUnchangedHead() {
    var token = fake.githubToken();
    var s = scan(true, false);
    var raised =
        s.merge(response(), s.scan(List.of(added("app.env", "T=" + token))), List.of(), Set.of())
            .findings()
            .get(0);
    var legacy =
        ReviewResponse.Finding.builder()
            .risk(raised.risk())
            .confidence(raised.confidence())
            .file(raised.file())
            .line(raised.line())
            .title(raised.title())
            .description(
                raised.description().substring(0, raised.description().indexOf("\n\n<!--")))
            .build();
    assertNull(SecurityScan.fingerprintOf(legacy.description()));
    assertNull(SecurityScan.fingerprintOf(null));

    // On the head the round it reports on reviewed, nothing on the line can have changed since.
    var files = List.of(added("app.env", "T=" + token));
    assertTrue(
        s.merge(
                response(),
                s.scan(files),
                List.of(),
                Set.of(),
                List.of(),
                new SecurityScan.Declines(List.of(legacy), true))
            .findings()
            .isEmpty());

    // After a push it cannot tell a rotated value from the one declined, so it lapses: the finding
    // is raised again, now with the fingerprint a new decline keeps.
    var rotated = List.of(added("app.env", "T=" + fake.githubToken()));
    var raisedAgain =
        mergeAfterDecline(s, response(), rotated, List.of(), List.of(legacy)).findings();
    assertEquals(1, raisedAgain.size());
    assertNotNull(SecurityScan.fingerprintOf(raisedAgain.get(0).description()));
    assertEquals(
        1, mergeAfterDecline(s, response(), files, List.of(), List.of(legacy)).findings().size());

    // A later round on the same head revives nothing: the newest round did not record the decline,
    // so a value rotated before that round (here, the same line) is not covered by it.
    assertEquals(
        1,
        s.merge(
                response(),
                s.scan(rotated),
                List.of(),
                Set.of(),
                List.of(),
                new SecurityScan.Declines(List.of(legacy), List.of(), true))
            .findings()
            .size());
  }

  @Test
  void aDeclineCoversOneDetectionTheNearestByLine() {
    var token = fake.githubToken();
    var s = scan(true, false);
    var declined =
        s.merge(
                response(),
                s.scan(List.of(added("app.env", "X=1", "T=" + token))),
                List.of(),
                Set.of())
            .findings()
            .get(0);
    // The same line added a second time, two lines further down.
    var twice = List.of(added("app.env", "X=1", "T=" + token, "Y=2", "T=" + token));

    var oneDecline = mergeAfterDecline(s, response(), twice, List.of(), List.of(declined));
    assertEquals(
        List.of(4), oneDecline.findings().stream().map(ReviewResponse.Finding::line).toList());

    // Two declines of that content: each detection claims the nearest one left.
    var farther = at(declined, declined.file(), 9);
    var both = mergeAfterDecline(s, response(), twice, List.of(), List.of(declined, farther));
    assertTrue(both.findings().isEmpty(), both.findings().toString());
  }

  @Test
  void aCopyAddedAboveTheDeclinedLineDoesNotTakeItsDecline() {
    var token = fake.githubToken();
    var s = scan(true, false);
    var declined =
        s.merge(
                response(),
                s.scan(List.of(added("app.env", "X=1", "T=" + token))),
                List.of(),
                Set.of())
            .findings()
            .get(0);
    // The declined line stays at line 2; a verbatim copy is added above it, at line 1. The copy is
    // scanned first, but the decline goes to the nearest line, the one it was written on.
    var copyAbove = List.of(added("app.env", "T=" + token, "T=" + token));

    var merged = mergeAfterDecline(s, response(), copyAbove, List.of(), List.of(declined));
    assertEquals(List.of(1), merged.findings().stream().map(ReviewResponse.Finding::line).toList());
  }

  @Test
  void aDeclineOfAnotherFileTitleOrAnchorDoesNotCoverADetection() {
    var files = List.of(added("rust/Dockerfile", "FROM rust:1.80", "USER root"));
    var s = scan(false, true);
    var raised = s.merge(response(), s.scan(files), List.of(), Set.of()).findings().get(0);
    var otherAnchor =
        ReviewResponse.Finding.builder()
            .risk(raised.risk())
            .confidence(raised.confidence())
            .file(raised.file())
            .line(raised.line())
            .title(raised.title())
            .description(raised.description())
            .suggestionOld("USER 0")
            .build();
    var otherTitle =
        ReviewResponse.Finding.builder()
            .risk(raised.risk())
            .confidence(raised.confidence())
            .file(raised.file())
            .line(raised.line())
            .title(SecurityRule.PUBLIC_BUCKET.iacTitle())
            .description(raised.description())
            .suggestionOld(raised.suggestionOld())
            .build();
    var modelOwn = modelFinding(raised.file(), raised.line(), "Runs as root", "USER root");
    var noFile = at(raised, null, raised.line());

    var merged =
        mergeAfterDecline(
            s,
            response(),
            files,
            List.of(),
            List.of(at(raised, "go/Dockerfile", 2), otherAnchor, otherTitle, modelOwn, noFile));
    assertEquals(List.of(raised), merged.findings());

    // The setting itself, declined, is not raised again.
    assertTrue(
        mergeAfterDecline(s, response(), files, List.of(), List.of(raised)).findings().isEmpty());
  }

  @Test
  void aChangedPrivateKeyBodyIsRaisedAgainAfterADecline() {
    var s = scan(true, false);
    var body = fake.pemBodyLine();
    var key =
        List.of(
            added(
                "certs/key.pem",
                FakeCredentials.pemHeader("RSA"),
                body,
                "-----END RSA PRIVATE KEY-----"));
    var declined = s.merge(response(), s.scan(key), List.of(), Set.of()).findings();
    assertEquals(1, declined.size());

    assertTrue(mergeAfterDecline(s, response(), key, List.of(), declined).findings().isEmpty());
    var another =
        List.of(
            added(
                "certs/key.pem",
                FakeCredentials.pemHeader("RSA"),
                fake.pemBodyLine(),
                "-----END RSA PRIVATE KEY-----"));
    assertEquals(
        1, mergeAfterDecline(s, response(), another, List.of(), declined).findings().size());
  }

  @Test
  void aPreviousRoundRaiseOfADeclinedFindingIsReportedJustified() {
    // A round that raised the finding again before declines were remembered: its copy is the
    // effective previous round's, tracked by id, and closes under the decline it repeats.
    var first = fake.githubToken();
    var second = fake.githubToken();
    var files = List.of(added("app.env", "A=" + first, "B=" + second));
    var s = scan(true, false);
    var raisedAgain = s.merge(response(), s.scan(files), List.of(), Set.of()).findings();
    var declined = List.of(raisedAgain.get(0), raisedAgain.get(1));

    var unreported = mergeAfterDecline(s, response(), files, raisedAgain, declined);
    assertTrue(unreported.findings().isEmpty());
    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(
                1, "justified", SecurityScan.DECLINE_STANDS_NOTE),
            new ReviewResponse.PreviousFindingStatus(
                2, "justified", SecurityScan.DECLINE_STANDS_NOTE)),
        unreported.previousFindingsStatus());

    // A maintainer's own decline on the new thread, as the model reports it, is kept as written.
    var reported =
        ReviewResponse.builder()
            .previousFindingsStatus(
                List.of(
                    new ReviewResponse.PreviousFindingStatus(1, "justified", "a fixture"),
                    new ReviewResponse.PreviousFindingStatus(2, "unresolved", "still there")))
            .build();
    assertEquals(
        List.of(
            new ReviewResponse.PreviousFindingStatus(1, "justified", "a fixture"),
            new ReviewResponse.PreviousFindingStatus(
                2, "justified", SecurityScan.DECLINE_STANDS_NOTE)),
        mergeAfterDecline(s, reported, files, raisedAgain, declined).previousFindingsStatus());

    // Without a decline the same round keeps both open, as before.
    assertEquals(
        List.of("unresolved", "unresolved"),
        mergeAfterDecline(s, response(), files, raisedAgain, List.of())
            .previousFindingsStatus()
            .stream()
            .map(ReviewResponse.PreviousFindingStatus::status)
            .toList());
  }

  @Test
  void theContentFingerprintNamesAMissingAlgorithm() {
    var key = SecurityScan.fingerprintKey(new byte[] {'s'});
    var thrown =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class,
            () -> SecurityScan.contentFingerprint("NO-SUCH-MAC", key, SecurityRule.JWT, "x"));
    assertTrue(thrown.getMessage().contains("NO-SUCH-MAC"));
    var digest =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class, () -> SecurityScan.webhookKey("NO-SUCH-DIGEST", "s"));
    assertTrue(digest.getMessage().contains("NO-SUCH-DIGEST"));
    var s = keyed("s");
    assertNotEquals(
        s.contentFingerprint(SecurityRule.JWT, "x"),
        s.contentFingerprint(SecurityRule.GITHUB_TOKEN, "x"),
        "the rule is part of the fingerprint");
  }

  // --- #1031: identity matching scales with the matches, not the product of the sets ---

  @Test
  void distantModelFindingsInOneFileDoNotWalkEveryDetection() {
    for (int n : List.of(100, 200, 400, 800)) {
      var detections = new ArrayList<SecurityScan.Detection>();
      var models = new ArrayList<ReviewResponse.Finding>();
      for (int i = 0; i < n; i++) {
        var found = modelFinding("src/config.env", i * 10 + 1, "scan identity " + i, "d");
        detections.add(
            new SecurityScan.Detection(
                SecurityRule.GENERIC_SECRET, found, null, null, Set.of(), found.title()));
        models.add(modelFinding("src/config.env", 1000000 + i, "unrelated allocation " + i, "d"));
      }
      var result = new SecurityScan.Result(detections, List.of(), List.of("src/config.env"));
      long before = SecurityScan.IDENTITY_COMPARISONS.get();
      var merged =
          scan(true, false)
              .merge(
                  ReviewResponse.builder().findings(models).build(), result, List.of(), Set.of());
      long comparisons = SecurityScan.IDENTITY_COMPARISONS.get() - before;
      assertTrue(comparisons <= 3L * n, "n=" + n + ": " + comparisons);
      assertEquals(2 * n, merged.findings().size());
    }
  }

  @Test
  void distantSecretsWithTheSameIdentifierAreLookedUpOnlyInTheirOwnFile() {
    int n = 400;
    var files = new ArrayList<FileDiff>();
    var models = new ArrayList<ReviewResponse.Finding>();
    for (int i = 0; i < n; i++) {
      var path = "svc" + i + "/Config.kt";
      files.add(added(path, "val apiToken = \"" + fake.genericSecret(40) + "\""));
      models.add(modelFinding(path, 100, "Hardcoded apiToken", "The apiToken literal leaks."));
    }
    var s = scan(true, false);
    var result = s.scan(files);
    long before = SecurityScan.IDENTITY_COMPARISONS.get();
    var merged =
        s.merge(ReviewResponse.builder().findings(models).build(), result, List.of(), Set.of());
    assertEquals(2L * n, SecurityScan.IDENTITY_COMPARISONS.get() - before);
    assertEquals(n, merged.findings().size());
    assertTrue(
        merged.findings().stream().allMatch(f -> f.title().startsWith(SecurityRule.TITLE_PREFIX)));
  }

  @Test
  void identityMatchingComparesEachDetectionOnlyWithItsOwnFile() {
    int n = 400;
    var files = new ArrayList<FileDiff>();
    var models = new ArrayList<ReviewResponse.Finding>();
    for (int i = 0; i < n; i++) {
      // The hard case for a file-name index: every file is a Dockerfile, every finding has the
      // same title and anchor, and only the directory tells them apart.
      var path = "svc" + i + "/Dockerfile";
      files.add(added(path, "FROM node:20", "USER root"));
      models.add(modelFinding(path, 2, "Container runs as root with privilege", "d"));
    }
    var s = scan(false, true);
    var result = s.scan(files);
    var firstRound = s.merge(response(), result, List.of(), Set.of()).findings();
    assertEquals(n, firstRound.size());

    long before = SecurityScan.IDENTITY_COMPARISONS.get();
    var merged =
        s.merge(
            ReviewResponse.builder().findings(models).build(),
            result,
            firstRound,
            Set.of(),
            firstRound,
            new SecurityScan.Declines(firstRound, false));
    long comparisons = SecurityScan.IDENTITY_COMPARISONS.get() - before;

    // One decline, one prior and one detection per file: 3n, where a walk over every candidate
    // makes 3n² (480,000 here).
    assertEquals(3L * n, comparisons);
    assertTrue(merged.findings().isEmpty(), "every model finding is a duplicate, nothing raised");
    assertEquals(n, merged.previousFindingsStatus().size());
    assertTrue(
        merged.previousFindingsStatus().stream()
            .allMatch(status -> "justified".equals(status.status())));
  }

  // --- #985: the fingerprint is keyed with the server's secret ---

  private static SecurityScan keyed(String serverSecret) {
    return new SecurityScan(true, false, 3.5, SKIPPED, serverSecret);
  }

  @Test
  void theFingerprintIsStableForOneKeyAndChangesWithTheKey() {
    var line = "T=" + fake.githubToken();
    var first = keyed("webhook-secret-one").contentFingerprint(SecurityRule.GITHUB_TOKEN, line);
    // A restart builds a new scan from the same secret.
    assertEquals(
        first, keyed("webhook-secret-one").contentFingerprint(SecurityRule.GITHUB_TOKEN, line));
    assertNotEquals(
        first, keyed("webhook-secret-two").contentFingerprint(SecurityRule.GITHUB_TOKEN, line));
    // Without the key a reader cannot recompute it: the plain hash a guess would be tested with
    // is not what is posted.
    assertNotEquals(first, unkeyedFingerprint(SecurityRule.GITHUB_TOKEN, line));
    assertEquals(8, first.length());
    assertEquals(
        keyed(null).contentFingerprint(SecurityRule.JWT, "x"),
        keyed("").contentFingerprint(SecurityRule.JWT, "x"),
        "a missing secret still gives a key");
  }

  @Test
  void thePostedMarkerIsTheKeyedFingerprint() {
    var token = fake.githubToken();
    var s = keyed("webhook-secret-one");
    var raised =
        s.merge(response(), s.scan(List.of(added("app.env", "T=" + token))), List.of(), Set.of())
            .findings()
            .get(0);
    assertEquals(
        s.contentFingerprint(SecurityRule.GITHUB_TOKEN, "T=" + token),
        SecurityScan.fingerprintOf(raised.description()));
  }

  /** {@code finding} as a round stored it, its content marker holding {@code marker}. */
  private static ReviewResponse.Finding storedWithMarker(
      ReviewResponse.Finding finding, String marker) {
    var description =
        finding
            .description()
            .replaceFirst("scan-content=\\S+ -->", "scan-content=" + marker + " -->");
    assertTrue(description.endsWith("<!-- thrillhousebot:scan-content=" + marker + " -->"));
    return ReviewResponse.Finding.builder()
        .risk(finding.risk())
        .confidence(finding.confidence())
        .file(finding.file())
        .line(finding.line())
        .title(finding.title())
        .description(description)
        .build();
  }

  /** What the unkeyed marker of 0.7.0 held for a line: anyone can compute it. */
  private static String unkeyedFingerprint(SecurityRule rule, String content) {
    try {
      var digest = java.security.MessageDigest.getInstance("SHA-256");
      digest.update(rule.name().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      digest.update((byte) 0);
      return java.util.HexFormat.of()
          .formatHex(digest.digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
          .substring(0, 8);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String webhookKeyedFingerprint(String webhookSecret, String line) {
    return SecurityScan.contentFingerprint(
        "HmacSHA256", SecurityScan.webhookKey(webhookSecret), SecurityRule.GITHUB_TOKEN, line);
  }

  private static SecurityScan upgraded(String webhookSecret) {
    var material = "app-key-material".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    return new SecurityScan(true, false, 3.5, SKIPPED, material, webhookSecret);
  }

  private static ReviewResponse.Finding raisedFor(SecurityScan s, String line) {
    return s.merge(response(), s.scan(List.of(added("app.env", line))), List.of(), Set.of())
        .findings()
        .get(0);
  }

  @Test
  void thePostedMarkerNamesItsScheme() {
    var line = "T=" + fake.githubToken();
    var s = upgraded("webhook-secret-one");
    var raised = raisedFor(s, line);
    var marker =
        "\n\n<!-- thrillhousebot:scan-content=v2:"
            + s.contentFingerprint(SecurityRule.GITHUB_TOKEN, line)
            + " -->";
    assertTrue(raised.description().endsWith(marker));
    // Posted as the hidden comment it is, and still the last line under an appended block.
    assertTrue(
        SecurityScan.postedDescription(raised.title(), raised.description()).endsWith(marker));
    assertTrue(
        SecurityScan.withBlockAppended(raised.description(), "A note.")
            .endsWith("A note." + marker));
  }

  @Test
  void aDeclineUnderTheUnkeyedMarkerLapsesOnce() {
    var line = "T=" + fake.githubToken();
    var s = upgraded("webhook-secret-one");
    var raised = raisedFor(s, line);
    var declinedOnZeroSeven =
        storedWithMarker(raised, unkeyedFingerprint(SecurityRule.GITHUB_TOKEN, line));

    // The unkeyed value is not compared any more, so the same content is raised once more, and
    // the finding raised carries the marker the next decline is matched by.
    var files = List.of(added("app.env", "X=1", line));
    var again =
        mergeAfterDecline(s, response(), files, List.of(), List.of(declinedOnZeroSeven)).findings();
    assertEquals(1, again.size());
    assertTrue(
        mergeAfterDecline(s, response(), files, List.of(), List.of(again.get(0)))
            .findings()
            .isEmpty());
  }

  @Test
  void aStoredMarkerEqualToAnotherLinesUnkeyedFingerprintDoesNotCoverThatLine() {
    var s = upgraded("webhook-secret-one");
    var declinedLine = "T=" + fake.githubToken();
    var otherLine = "T=" + fake.githubToken();
    var declined = raisedFor(s, declinedLine);
    var other = raisedFor(s, otherLine);
    // Same file, title and anchor, so only the marker tells the two lines apart.
    assertEquals(declined.title(), other.title());
    var unkeyedOfOther = unkeyedFingerprint(SecurityRule.GITHUB_TOKEN, otherLine);
    var files = List.of(added("app.env", "X=1", otherLine));

    // Whatever scheme the stored marker was written under, a value anyone can compute for the
    // other line does not carry the decline over to it.
    for (var marker : List.of(unkeyedOfOther, "v2:" + unkeyedOfOther)) {
      assertEquals(
          1,
          mergeAfterDecline(
                  s, response(), files, List.of(), List.of(storedWithMarker(declined, marker)))
              .findings()
              .size(),
          marker);
    }
  }

  @Test
  void aStoredMarkerIsComparedOnlyUnderTheSchemeItNames() {
    var line = "T=" + fake.githubToken();
    var s = upgraded("webhook-secret-one");
    var raised = raisedFor(s, line);
    var files = List.of(added("app.env", "X=1", line));
    var current = s.contentFingerprint(SecurityRule.GITHUB_TOKEN, line);
    var webhookKeyed = webhookKeyedFingerprint("webhook-secret-one", line);

    // A marker that names the current scheme is not compared with the webhook-keyed value.
    assertEquals(
        1,
        mergeAfterDecline(
                s,
                response(),
                files,
                List.of(),
                List.of(storedWithMarker(raised, "v2:" + webhookKeyed)))
            .findings()
            .size());
    // A marker with no scheme is from 0.9.3 or before, and is not compared with the current one.
    assertEquals(
        1,
        mergeAfterDecline(
                s, response(), files, List.of(), List.of(storedWithMarker(raised, current)))
            .findings()
            .size());
    // A scheme this version does not know is no fingerprint it can compare.
    assertEquals(
        1,
        mergeAfterDecline(
                s, response(), files, List.of(), List.of(storedWithMarker(raised, "v3:" + current)))
            .findings()
            .size());
  }

  @Test
  void aMarkerThisVersionCannotReadNeverCoversEvenOnAnUnchangedHead() {
    var line = "T=" + fake.githubToken();
    var s = upgraded("webhook-secret-one");
    var raised = raisedFor(s, line);
    var files = List.of(added("app.env", line));
    var current = s.contentFingerprint(SecurityRule.GITHUB_TOKEN, line);

    // A scheme this version does not know, the tag in another case, and markers that hold no
    // fingerprint at all: none is read as a finding stored before markers existed, which would
    // let the newest round's decline cover the detection without comparing anything.
    for (var marker :
        List.of("v3:" + current, "V2:" + current, "v2:", "", "not-hex", "v2:" + current + " x")) {
      var stored = storedWithMarker(raised, marker);
      assertNull(SecurityScan.fingerprintOf(stored.description()), marker);
      assertEquals(
          1,
          s.merge(
                  response(),
                  s.scan(files),
                  List.of(),
                  Set.of(),
                  List.of(),
                  new SecurityScan.Declines(List.of(stored), true))
              .findings()
              .size(),
          marker);
    }
    // The same decline with the marker this version posted does cover it.
    assertTrue(
        s.merge(
                response(),
                s.scan(files),
                List.of(),
                Set.of(),
                List.of(),
                new SecurityScan.Declines(List.of(raised), true))
            .findings()
            .isEmpty());
  }

  @Test
  void aMarkerOfAnotherSchemeIsStillPostedAsTheHiddenComment() {
    var s = upgraded("webhook-secret-one");
    var stored = storedWithMarker(raisedFor(s, "T=" + fake.githubToken()), "v3:0badf00d");
    var marker = "\n\n<!-- thrillhousebot:scan-content=v3:0badf00d -->";
    assertTrue(
        SecurityScan.postedDescription(stored.title(), stored.description()).endsWith(marker));
    assertTrue(
        SecurityScan.withBlockAppended(stored.description(), "A note.")
            .endsWith("A note." + marker));
  }

  @Test
  void theWebhookKeyedFingerprintIsTheOneZeroNineThreePosted() {
    // Computed apart from this code, from the derivation 0.9.3 shipped: the key is the SHA-256
    // of the label, a zero byte and the webhook secret, and the fingerprint the first eight hex
    // digits of the HMAC-SHA-256 of the rule's name, a zero byte and the content.
    assertEquals(
        "1cb71079",
        SecurityScan.contentFingerprint(
            "HmacSHA256", SecurityScan.webhookKey("webhook-secret-one"), SecurityRule.JWT, "x"));
  }

  @Test
  void aDeclineUnderTheWebhookKeyedMarkerKeepsMatchingAfterTheUpgrade() {
    var line = "T=" + fake.githubToken();
    var s = upgraded("webhook-secret-one");
    var raised = raisedFor(s, line);
    // What the version before posted for this line: keyed from the webhook secret, no scheme.
    var webhookMarker = webhookKeyedFingerprint("webhook-secret-one", line);
    assertNotEquals(webhookMarker, SecurityScan.fingerprintOf(raised.description()));
    var declinedBeforeUpgrade = storedWithMarker(raised, webhookMarker);

    // After a push, on the same content: still covered, so it is not raised again.
    var files = List.of(added("app.env", "X=1", line));
    assertTrue(
        mergeAfterDecline(s, response(), files, List.of(), List.of(declinedBeforeUpgrade))
            .findings()
            .isEmpty());
    // A rotated value is raised.
    var rotated = List.of(added("app.env", "X=1", "T=" + fake.githubToken()));
    assertEquals(
        1,
        mergeAfterDecline(s, response(), rotated, List.of(), List.of(declinedBeforeUpgrade))
            .findings()
            .size());
    // With the webhook secret changed since, the old marker no longer matches and the finding
    // is raised again: the holding direction.
    assertEquals(
        1,
        mergeAfterDecline(
                upgraded("webhook-secret-two"),
                response(),
                files,
                List.of(),
                List.of(declinedBeforeUpgrade))
            .findings()
            .size());
    // A decline recorded under another server's App key does not match this one's content.
    var elsewhere =
        new SecurityScan(
            true,
            false,
            3.5,
            SKIPPED,
            "another-app-key".getBytes(java.nio.charset.StandardCharsets.UTF_8),
            "webhook-secret-one");
    assertEquals(
        1,
        mergeAfterDecline(elsewhere, response(), files, List.of(), List.of(raised))
            .findings()
            .size());
  }

  private static String stillDetectedNote() {
    return "Still detected by the deterministic security scan on an added line.";
  }

  private static String noLongerDetectedNote() {
    return "No longer detected by the deterministic security scan: the line was removed or"
        + " changed, or carries the allow marker.";
  }

  private static ReviewContextLoader.ReviewContext context(
      List<FileDiff> reviewable, List<ReviewResponse> priorNewestFirst) {
    return ReviewContextLoader.ReviewContext.builder(
            reviewable, () -> new DiffLineResolver(Map.of()))
        .priorAiResponses(priorNewestFirst)
        .firstVisibleReview(priorNewestFirst.isEmpty())
        .hasContext(!priorNewestFirst.isEmpty())
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  @Test
  void onlyAScanTitleWithTheScansProvenanceIsRaisedByTheScan() {
    var title = SecurityRule.GITHUB_TOKEN.secretTitleHead() + " (ghp_…, 40 chars)";

    assertTrue(SecurityScan.raisedByScan(title, "d\n\n" + SecurityScan.PROVENANCE));
    assertFalse(SecurityScan.raisedByScan(title, "The model's own words."));
    assertFalse(SecurityScan.raisedByScan(title, null));
    assertFalse(SecurityScan.raisedByScan("Hardcoded token", SecurityScan.PROVENANCE));
  }

  /** #952, c ThrillhouseBot-test#277: the runtime stage the scan reads as running as root. */
  private static FileDiff lockerDockerfile() {
    var lines = new ArrayList<String>();
    for (int i = 1; i <= 18; i++) {
      lines.add("RUN step" + i);
    }
    lines.add("# The locker controller board is driven over /dev/ttyUSB0, which needs root.");
    lines.add("USER root");
    lines.add("ENTRYPOINT [\"/usr/local/bin/locker-pind\"]");
    return added("c/Dockerfile", lines.toArray(String[]::new));
  }

  private static ReviewResponse.Finding commentFinding(String file, String suggestionNew) {
    return ReviewResponse.Finding.builder()
        .risk("medium")
        .confidence("medium")
        .file(file)
        .line(20)
        .title("Comment claims serial-board access that no daemon source performs")
        .description("Nothing opens /dev/ttyUSB0, so the comment justifying `USER root` is false.")
        .suggestionOld(
            "# The locker controller board is driven over /dev/ttyUSB0, which needs root.\n"
                + "USER root")
        .suggestionNew(suggestionNew)
        .build();
  }

  /**
   * #952, round 18: a finding whose title names another defect, but whose suggestion is the scan's
   * fix ({@code USER locker} over {@code USER root}), collapses into the scan finding.
   */
  @Test
  void aModelFindingSuggestingTheScansFixCollapsesIntoIt() {
    var model =
        commentFinding(
            "c/Dockerfile",
            "# The daemon only talks to the carrier API and sms-send; run unprivileged.\n"
                + "USER locker");

    var merged = merge(scan(false, true), response(model), List.of(lockerDockerfile()));

    assertEquals(1, merged.findings().size());
    assertEquals(SecurityRule.ROOT_USER.iacTitle(), merged.findings().getFirst().title());
  }

  /** A suggestion that keeps the detected line, or one in another file, is a separate finding. */
  @Test
  void aSuggestionThatKeepsTheDetectedLineStaysBesideTheScan() {
    var keeps =
        commentFinding(
            "c/Dockerfile",
            "# The board is driven over /dev/ttyACM0, which needs root.\nUSER root");
    var elsewhere = commentFinding("c/other/Dockerfile", "USER locker");
    var noSuggestion = commentFinding("c/Dockerfile", null);

    var merged =
        merge(
            scan(false, true),
            response(keeps, elsewhere, noSuggestion),
            List.of(lockerDockerfile(), added("c/other/Dockerfile", "FROM alpine:3.20")));

    assertEquals(4, merged.findings().size());
    assertFalse(
        SecurityScan.removesDetectedLine(keeps, modelFinding("c/Dockerfile", 20, "t", "d")));
    assertFalse(
        SecurityScan.removesDetectedLine(
            keeps,
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("high")
                .file("f")
                .line(1)
                .title("t")
                .description("d")
                .suggestionOld(" ")
                .build()));
    assertFalse(
        SecurityScan.removesDetectedLine(
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("high")
                .file("f")
                .line(1)
                .title("t")
                .description("d")
                .suggestionNew("USER app")
                .build(),
            ReviewResponse.Finding.builder()
                .risk("medium")
                .confidence("high")
                .file("f")
                .line(1)
                .title("t")
                .description("d")
                .suggestionOld("USER root")
                .build()));
  }

  /**
   * #952, kotlin ThrillhouseBot-test#276: the finding names the secret only by the key the line
   * assigns an interpolation, and its description says it is a secret; it is the stand-in false
   * positive and goes. A finding naming the key that is not a secret claim stays.
   */
  @Test
  void aSecretClaimNamingTheStandInKeyGoes() {
    var dockerfile =
        added(
            "kotlin/Dockerfile",
            "FROM eclipse-temurin:21-jre",
            "ARG BOOKING_API_TOKEN",
            "ENV BOOKING_API_TOKEN=${BOOKING_API_TOKEN}");
    var baked =
        modelFinding(
            "kotlin/Dockerfile",
            3,
            // The round-18 title, with a repeat and a spaced dash, which split into equal tokens.
            "BOOKING_API_TOKEN is baked into the image via ARG/ENV — BOOKING_API_TOKEN",
            "Whatever token was present in the build environment is readable from the image, and"
                + " this build-secret passthrough adds only exposure.");
    var unread =
        modelFinding(
            "kotlin/Dockerfile",
            3,
            "BOOKING_API_TOKEN is never read",
            "The service reads BOOKING_TOKEN, so the configured token is ignored.");
    var otherKey =
        modelFinding(
            "kotlin/Dockerfile",
            3,
            "PAYMENT_API_TOKEN is baked into the image",
            "Whatever token was present is readable; the secret leaks.");

    var kept =
        scan(true, false)
            .withoutStandInSecrets(response(baked, unread, otherKey), resolver(dockerfile));

    assertEquals(List.of(unread, otherKey), kept.findings());
    assertTrue(SecretScanner.assignedCredentialKeys("x".repeat(1001)).isEmpty());
    assertEquals(
        List.of("api_token"),
        SecretScanner.assignedCredentialKeys("ENV PORT=8080 API_TOKEN=${API_TOKEN}"));
  }

  // A waived line's file is named by the pull request: the scope note posts it as a name.
  @Test
  void aWaivedLinesFileIsNamedAsAName() {
    for (var name : PostedNames.HOSTILE_OR_INVISIBLE) {
      var files =
          List.of(added(name, "KEY=" + fake.googleApiKey() + " # thrillhousebot:allow-secret"));

      var note = scan(true, false).formatWaivers(files);

      assertTrue(note.endsWith(" by `thrillhousebot:allow-secret`)\n"), note);
      PostedNames.assertInert(note.strip());
    }
  }
}
