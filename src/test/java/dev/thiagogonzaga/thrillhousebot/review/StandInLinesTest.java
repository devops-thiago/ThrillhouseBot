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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * #1631: which lines {@link StandInLines} reads for a finding, and how it judges them. A line the
 * reading takes in is shown by what it changes: a stand-in assignment makes the lines assign only
 * stand-ins, a written-out credential value makes them not.
 */
class StandInLinesTest {

  private static final double THRESHOLD = 3.5;

  private final FakeCredentials fake = new FakeCredentials(16310);

  /** The patch of a file the pull request adds, one line per argument. */
  private static String added(String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return sb.toString();
  }

  private static StandInLines read(String file, int line, String quote, String patch) {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .confidence("medium")
            .file(file)
            .line(line)
            .title("t")
            .description("d")
            .suggestionOld(quote)
            .build();
    return StandInLines.of(finding, new DiffLineResolver(Map.of(file, patch)));
  }

  private static boolean standsIn(String file, int line, String quote, String patch) {
    return read(file, line, quote, patch).assignOnlyStandIns(THRESHOLD);
  }

  // --- The finding's own line and the lines its quote holds ---

  @Test
  void aFindingWhoseLineIsNotInTheDiffReadsNothing() {
    var patch = added("API_TOKEN=${API_TOKEN}");

    assertTrue(standsIn("app.env", 1, null, patch));
    assertFalse(standsIn("app.env", 4, null, patch));
    assertFalse(read("app.env", 4, null, patch).namedBy("API_TOKEN is exposed"));
    assertFalse(
        StandInLines.of(
                ReviewResponse.Finding.builder()
                    .risk("high")
                    .confidence("medium")
                    .line(1)
                    .title("t")
                    .description("d")
                    .build(),
                new DiffLineResolver(Map.of("app.env", patch)))
            .assignOnlyStandIns(THRESHOLD));
  }

  @Test
  void aQuoteIsReadOnlyOnARunThatHoldsTheFindingsLine() {
    var patch =
        added(
            "FLEET_API_URL=https://fleet.example.com",
            "FLEET_API_TOKEN=changeme",
            "LOG_PATH=/var/log/fleet");
    var range = "FLEET_API_URL=https://fleet.example.com\nFLEET_API_TOKEN=changeme";

    assertTrue(standsIn("fleet.env", 1, range, patch));
    // The token line, quoted alone, is located below line 1 and above line 3: neither stands on it.
    assertFalse(standsIn("fleet.env", 1, "FLEET_API_TOKEN=changeme", patch));
    assertFalse(standsIn("fleet.env", 3, "FLEET_API_TOKEN=changeme", patch));
    assertFalse(standsIn("fleet.env", 1, "not in the file", patch));
  }

  // --- A Dockerfile build argument declared with no value ---

  @Test
  void aBareBuildArgumentReadsTheLinesOfItsStageThatNameIt() {
    var literal = fake.genericSecret(32);
    var patch =
        added(
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "# API_TOKEN DB_PASSWORD=" + literal,
            "ENV DB_PASSWORD=" + literal + " SOURCE=$api_token",
            "ENV DB_PASSWORD=" + literal + " SOURCE=$API_TOKEN_FILE",
            "ENV API_TOKEN=${API_TOKEN}");

    // Taken in, the comment, the name in another case or the longer name would keep the finding.
    assertTrue(standsIn("Dockerfile", 2, null, patch));
  }

  @Test
  void theStageWalkStopsAtTheNextFrom() {
    var patch =
        added(
            "FROM alpine:3.20 AS build",
            "ARG API_TOKEN",
            "FROM alpine:3.20",
            "ARG REGISTRY_TOKEN",
            "ENV REGISTRY_TOKEN=${REGISTRY_TOKEN}");

    assertFalse(standsIn("Dockerfile", 2, null, patch));
    assertTrue(standsIn("Dockerfile", 4, null, patch));
  }

  @Test
  void theStageWalkFollowsTheArgumentIntoAStageThatDeclaresItAgain() {
    var patch =
        added(
            "FROM alpine:3.20 AS build",
            "ARG API_TOKEN",
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}");

    // The second stage receives the same build argument, and copies it.
    assertTrue(standsIn("Dockerfile", 2, null, patch));
    assertTrue(standsIn("Dockerfile", 4, null, patch));
  }

  @Test
  void aStageWalkReachingALineTheDiffDoesNotShowKeepsTheFindingWithoutTheHeadFile() {
    var patch =
        """
        @@ -1,2 +1,2 @@
         FROM alpine:3.20
        +ARG API_TOKEN
        @@ -20,1 +20,1 @@
        +ENV API_TOKEN=${API_TOKEN}
        """;

    assertFalse(standsIn("Dockerfile", 2, null, patch));
  }

  @Test
  void onlyABareBuildArgumentInADockerfileIsWalkedFrom() {
    var literal = fake.genericSecret(32);
    var withValue = added("FROM alpine:3.20", "ARG API_TOKEN=changeme", "ENV API_TOKEN=" + literal);
    var stage = added("ARG API_TOKEN", "ENV API_TOKEN=${API_TOKEN}");

    assertTrue(standsIn("Dockerfile", 2, null, withValue));
    assertFalse(standsIn("docs/build.md", 1, null, stage));
    assertTrue(standsIn("deploy/api.Dockerfile", 1, null, stage));
  }

  // --- A YAML env key with no value ---

  @Test
  void anEnvBlockReadsTheLinesIndentedBelowItUpToTheNextShallowerLine() {
    var literal = fake.genericSecret(32);
    var patch =
        added(
            "jobs:",
            "  test:",
            "    env:",
            "",
            "# DB_PASSWORD: " + literal,
            "      API_TOKEN: ${{ secrets.API_TOKEN }}",
            "      NODE_ENV: production",
            "    steps:",
            "      - run: ./test.sh",
            "        env:",
            "          DB_PASSWORD: " + literal);

    // The blank and the comment line neither end the block nor are read.
    assertTrue(standsIn(".github/workflows/ci.yml", 3, null, patch));
    assertFalse(standsIn(".github/workflows/ci.yml", 10, null, patch));
  }

  @Test
  void aListItemEnvBlockEndsAtTheItemsNextKey() {
    var literal = fake.genericSecret(32);
    var patch =
        added(
            "steps:",
            "  - env:",
            "      API_TOKEN: ${{ secrets.API_TOKEN }}",
            "    with:",
            "      DB_PASSWORD: " + literal);

    assertTrue(standsIn("deploy.yaml", 2, null, patch));
  }

  @Test
  void anEnvBlockReachingALineTheDiffDoesNotShowKeepsTheFindingWithoutTheHeadFile() {
    var patch =
        """
        @@ -1,2 +1,2 @@
         jobs:
        +    env:
        @@ -20,1 +20,1 @@
        +      API_TOKEN: ${{ secrets.API_TOKEN }}
        """;

    assertFalse(standsIn("ci.yml", 2, null, patch));
  }

  @Test
  void onlyAValuelessEnvKeyInYamlIsWalkedFrom() {
    var block = added("env:", "  API_TOKEN: ${API_TOKEN}");

    assertTrue(standsIn("compose.yaml", 1, null, block));
    assertFalse(standsIn("notes.txt", 1, null, block));
    assertFalse(standsIn("compose.yaml", 1, null, added("environment:", "  API_TOKEN: x")));
  }

  // --- Judging the lines read ---

  @Test
  void aLineReadThatCannotBeReadOrHoldsACredentialKeepsTheFinding() {
    var literal = fake.genericSecret(32);
    for (var entry :
        List.of(
            "      LONG_VALUE: " + "x".repeat(SecretScanner.MAX_GENERIC_LINE_LENGTH),
            "      DB_PASSWORD: " + literal,
            "      GH_HOOK: " + fake.githubToken())) {
      var patch = added("    env:", "      API_TOKEN: ${{ secrets.API_TOKEN }}", entry);

      assertFalse(standsIn("ci.yml", 1, null, patch), entry);
    }
  }

  @Test
  void aCommentOrAnAssigningEntryIsNoUseOfTheKeyAndACommandIsOne() {
    var comment = "# API_TOKEN is read when the service starts";

    assertTrue(
        standsIn(
            "app.env",
            1,
            comment + "\nAPI_TOKEN=${API_TOKEN}",
            added(comment, "API_TOKEN=${API_TOKEN}")));
    assertTrue(
        standsIn(
            "ci.yml",
            1,
            null,
            added("env:", "  API_TOKEN: ${{ secrets.API_TOKEN }}", "  TOKEN_COPY: $API_TOKEN")));
    // A RUN instruction naming the key uses it, whatever it assigns, on the finding's own line too.
    assertFalse(
        standsIn(
            "Dockerfile",
            2,
            null,
            added("FROM alpine:3.20", "RUN API_TOKEN=$API_TOKEN ./publish.sh")));
  }

  @Test
  void aTitleNamesAKeyTheLinesAssignOrAVariableTheyCopy() {
    var lines = read("Dockerfile", 1, null, added("ENV VET_BOARD_API_TOKEN=${API_TOKEN}"));

    assertTrue(lines.namedBy("VET_BOARD_API_TOKEN is baked into the image"));
    assertTrue(lines.namedBy("api_token is baked into the image"));
    assertFalse(lines.namedBy("API_TOKEN_FILE is baked into the image"));
    assertFalse(lines.namedBy("The board token is baked into the image"));
    assertFalse(lines.namedBy(null));
    // Only a key the finding's own line assigns is named by the own-line arm.
    assertTrue(lines.namedByOwnLine("VET_BOARD_API_TOKEN is never read"));
    assertFalse(lines.namedByOwnLine("API_TOKEN is never read"));
    assertFalse(
        read("Dockerfile", 3, null, added("ENV A=1")).namedByOwnLine("VET_BOARD_API_TOKEN"));
  }

  // --- The seams the reading stands on ---

  @Test
  void aLineWritesOutAValueReadOutsideItsReferences() {
    var literal = fake.genericSecret(28);
    for (var line :
        List.of(
            "ENV DB_PASSWORD " + literal,
            "DATABASE_URL=postgres://app:" + literal + "@db.internal:5432/app",
            "API_TOKEN: ${{ secrets.API_TOKEN || '" + literal + "' }}",
            "password: {{ default \"" + literal + "\" .Values.dbPassword }}",
            "ENV API_TOKEN=${API_TOKEN:-" + literal + "}",
            "API_TOKEN=$(echo " + literal + ")")) {
      assertTrue(SecretScanner.holdsWrittenOutValue(line, THRESHOLD), line);
    }
    for (var line :
        List.of(
            "ENV API_TOKEN=${API_TOKEN}",
            "API_TOKEN: ${{ secrets.API_TOKEN }}",
            "token: {{ lookup('env', 'API_TOKEN') }}",
            "  password: \"{{ .Values.dbPassword }}\"",
            "API_TOKEN=$(cat /run/secrets/token)",
            "export API_TOKEN=$API_TOKEN DB_PASSWORD=%DB_PASSWORD%",
            "FLEET_API_URL=https://fleet.example.com",
            "      NODE_ENV: production",
            "      - uses: actions/checkout@v4",
            "RUN ./publish.sh --token \"$API_TOKEN\"",
            "")) {
      assertFalse(SecretScanner.holdsWrittenOutValue(line, THRESHOLD), line);
    }
    assertFalse(SecretScanner.holdsWrittenOutValue("ENV DB_PASSWORD " + literal, 99.0));
  }

  @Test
  void anAssignmentNamesTheVariableItsStandInCopies() {
    var rail = List.of("rail_token");
    for (var line :
        List.of(
            "ENV API_TOKEN=${RAIL_TOKEN}",
            "ENV API_TOKEN=${RAIL_TOKEN:-}",
            "export API_TOKEN=\"$RAIL_TOKEN\"",
            "set API_TOKEN=%RAIL_TOKEN%",
            "ENV API_TOKEN=${RAIL_TOKEN:?missing}",
            "ENV API_TOKEN=${RAIL_TOKEN?missing}")) {
      assertEquals(
          List.of(
              new SecretScanner.Assignment("api_token", "rail_token", false, null, rail, false)),
          SecretScanner.assignments(line),
          line);
    }
    // The fallback's variable is named too, though the value copies the one it opens with.
    assertEquals(
        List.of(
            new SecretScanner.Assignment(
                "api_token",
                "rail_token",
                false,
                null,
                List.of("rail_token", "fallback_token"),
                false)),
        SecretScanner.assignments("ENV API_TOKEN=${RAIL_TOKEN:-${FALLBACK_TOKEN}}"));
    for (var line :
        List.of(
            "      API_TOKEN: ${{ secrets.Rail_Token }}",
            "      API_TOKEN: ${{secrets.RAIL_TOKEN}}",
            "      API_TOKEN: ${{    secrets.RAIL_TOKEN    }}")) {
      assertEquals(
          List.of(
              new SecretScanner.Assignment(
                  "api_token", "rail_token", false, SecretScanner.Context.SECRETS, rail, false)),
          SecretScanner.assignments(line),
          line);
    }
    assertEquals(
        List.of(
            new SecretScanner.Assignment(
                "api_token", "rail_token", false, SecretScanner.Context.ENV, rail, false)),
        SecretScanner.assignments("      API_TOKEN: ${{ env.RAIL_TOKEN }}"));
    // A repository variable is read from the repository's settings: no copy the file holds.
    assertEquals(
        List.of(
            new SecretScanner.Assignment(
                "api_token", null, false, SecretScanner.Context.VARS, List.of(), false)),
        SecretScanner.assignments("      API_TOKEN: ${{ vars.RAIL_TOKEN }}"));
  }

  @Test
  void anAssignmentTellsAStandInFromASourceTheScreenDoesNotFollow() {
    for (var value :
        List.of(
            "${{ inputs.api_token }}",
            "${{ needs.build.outputs.token }}",
            "${{ github.token }}",
            "${{ secrets.API_TOKEN || 'fallback' }}",
            "{{ .Values.apiToken }}",
            "$(cat /run/secrets/token)",
            "`echo-changeme`",
            "token-{{ .Values.apiToken }}",
            "\"run `cat token` or changeme\"",
            "\"Bearer ${{ secrets.API_TOKEN }} ${{ inputs.suffix }}\"")) {
      var assigned = SecretScanner.assignments("      API_TOKEN: " + value);
      var spaced = SecretScanner.spacedAssignments("      API_TOKEN: " + value, false);
      var all = new ArrayList<>(assigned);
      all.addAll(spaced);
      assertTrue(all.stream().anyMatch(SecretScanner.Assignment::unfollowed), value);
    }
    for (var value :
        List.of(
            "${{ secrets.API_TOKEN }}",
            "${{ vars.API_TOKEN }}",
            "${{ env.API_TOKEN }}",
            "${API_TOKEN}",
            "changeme",
            "<GITHUB_TOKEN>")) {
      assertFalse(
          SecretScanner.assignments("      API_TOKEN: " + value).stream()
              .anyMatch(SecretScanner.Assignment::unfollowed),
          value);
    }
    // After =, an expression is read whole before a blank ends the value.
    for (var line :
        List.of(
            "      - API_TOKEN=${{ secrets.A }}$(curl x)",
            "API_TOKEN=${{ secrets.A }}-${{ inputs.b }}",
            "API_TOKEN=${{ secrets.A }}-${{ inputs.b }} OTHER=1")) {
      assertTrue(SecretScanner.assignments(line).get(0).unfollowed(), line);
    }
    // A comment after the value is no part of it.
    for (var line :
        List.of(
            "      API_TOKEN: ${{ secrets.A }} # ${{ inputs.b }}",
            "      API_TOKEN: \"${{ secrets.A }}\" # ${{ inputs.b }}",
            "API_TOKEN=${{ secrets.A }} # $(curl x)")) {
      assertFalse(
          SecretScanner.assignments(line).stream().anyMatch(SecretScanner.Assignment::unfollowed),
          line);
    }
    // A value written out is no stand-in, so it reads no source at all.
    assertFalse(
        SecretScanner.assignments("API_TOKEN=" + fake.genericSecret(24)).get(0).unfollowed());
  }

  @Test
  void anAssignmentNamesEveryVariableItsValueReferencesWhateverElseItHolds() {
    assertEquals(
        List.of(new SecretScanner.Assignment("hdr", null, true, null, List.of("api_token"), false)),
        SecretScanner.assignments("ENV HDR=$API_TOKEN<x>"));
    assertEquals(
        List.of(
            new SecretScanner.Assignment("auth", null, true, null, List.of("npm_token"), false)),
        SecretScanner.assignments("ENV AUTH=Bearer:$NPM_TOKEN"));
    // Each variable once, in the order it first appears, whatever form names it.
    assertEquals(
        List.of(
            new SecretScanner.Assignment(
                "auth", null, false, null, List.of("npm_token", "registry_host"), false)),
        SecretScanner.spacedAssignments(
            "ENV AUTH=\"Bearer $NPM_TOKEN %REGISTRY_HOST% ${NPM_TOKEN}\"", true));
    // An env expression names a variable; a vars expression names none the file holds.
    assertEquals(
        List.of(
            new SecretScanner.Assignment("auth", null, false, null, List.of("api_token"), false)),
        SecretScanner.spacedAssignments(
            "      AUTH: \"Bearer ${{ vars.HOST }} ${{ env.API_TOKEN }}\"", false));
  }

  @Test
  void anAssignmentCopiesNothingFromAPlaceholderACommandOrAWrittenOutValue() {
    var literal = fake.genericSecret(32);

    assertEquals(
        List.of(
            new SecretScanner.Assignment("port", null, true, null, List.of(), false),
            new SecretScanner.Assignment("api_token", null, false, null, List.of(), false)),
        SecretScanner.assignments("ENV PORT=8080 API_TOKEN=changeme"));
    // A command copies nothing the file holds, and reads a source the screen does not follow.
    assertEquals(
        List.of(new SecretScanner.Assignment("api_token", null, false, null, List.of(), true)),
        SecretScanner.assignments("API_TOKEN=$(cat /run/secrets/token)"));
    assertEquals(
        List.of(new SecretScanner.Assignment("api_token", null, true, null, List.of(), false)),
        SecretScanner.assignments("ARG API_TOKEN=" + literal));
    assertEquals(List.of(), SecretScanner.assignments("ARG API_TOKEN=" + "x".repeat(1000)));
    assertTrue(
        new SecretScanner.Assignment("api_token", null, false, null, List.of(), false)
            .credential());
    assertFalse(
        new SecretScanner.Assignment("port", null, true, null, List.of(), false).credential());
  }

  @Test
  void aValueWithABlankIsReadOnlyForWhatItWritesOut() {
    var literal = fake.genericSecret(28);

    var words = fake.random("abcdef", 6) + " " + fake.random("abcdef", 6);
    assertEquals(
        List.of(new SecretScanner.Assignment("db_password", null, true, null, List.of(), false)),
        SecretScanner.spacedAssignments("ENV DB_PASSWORD=\"" + words + "\"", true));
    assertEquals(
        List.of(new SecretScanner.Assignment("api_token", null, true, null, List.of(), false)),
        SecretScanner.spacedAssignments("ENV API_TOKEN " + literal, true));
    assertEquals(
        List.of(
            new SecretScanner.Assignment(
                "app_token", "api_token", false, null, List.of("api_token"), false)),
        SecretScanner.spacedAssignments("ENV APP_TOKEN ${API_TOKEN}", true));
    // The value names the variable it does not open with: no copy, but a reference.
    assertEquals(
        List.of(
            new SecretScanner.Assignment("auth", null, false, null, List.of("api_token"), false)),
        SecretScanner.spacedAssignments("auth: 'Bearer ${API_TOKEN}'", false));
    assertEquals(List.of(), SecretScanner.spacedAssignments("ENV API_TOKEN " + literal, false));
    assertEquals(List.of(), SecretScanner.spacedAssignments("ENV API_TOKEN=${API_TOKEN}", true));
    assertEquals(
        List.of(),
        SecretScanner.spacedAssignments(
            "ENV A \"" + "x ".repeat(SecretScanner.MAX_GENERIC_LINE_LENGTH) + "\"", true));
  }

  @Test
  void theRightSideTextIsEveryLineTheDiffShowsInOrder() {
    var resolver =
        new DiffLineResolver(
            Map.of(
                "x/svc/Dockerfile",
                "@@ -1,2 +1,3 @@\n FROM alpine:3.20\n-ARG OLD\n+ARG API_TOKEN\n+ENV A=1\n",
                "y/svc/Dockerfile",
                added("FROM alpine:3.20"),
                "z/app/Dockerfile",
                added("FROM alpine:3.20")));

    var text = resolver.rightSideText("x/svc/Dockerfile");

    assertEquals(Map.of(1, "FROM alpine:3.20", 2, "ARG API_TOKEN", 3, "ENV A=1"), text);
    assertEquals(List.of(1, 2, 3), List.copyOf(text.keySet()));
    assertThrows(UnsupportedOperationException.class, () -> text.put(4, "x"));
    assertEquals(Map.of(1, "FROM alpine:3.20"), resolver.rightSideText("app/Dockerfile"));
    assertTrue(resolver.rightSideText("svc/Dockerfile").isEmpty());
    assertTrue(resolver.rightSideText("other/Dockerfile").isEmpty());
    assertTrue(resolver.rightSideText(null).isEmpty());
  }

  @Test
  void theFileKindsAreTheIacScannersOwn() {
    assertTrue(IacScanner.isDockerfile("rust/Dockerfile"));
    assertTrue(IacScanner.isDockerfile("deploy/prod.Containerfile"));
    assertFalse(IacScanner.isDockerfile("docs/Dockerfile.md"));
    assertTrue(IacScanner.isYaml(".github/workflows/ci.yml"));
    assertTrue(IacScanner.isYaml("k8s/Deploy.YAML"));
    assertFalse(IacScanner.isYaml("Dockerfile"));
  }

  // --- Reading a file once per review, and its head commit only when needed ---

  /** A resolver over one file's patch whose head file is {@code head}, counting reads. */
  private static DiffLineResolver withHead(
      String file, String patch, List<String> head, AtomicInteger reads) {
    return new DiffLineResolver(
        Map.of(file, patch),
        List.of(file),
        path -> {
          reads.incrementAndGet();
          return Optional.ofNullable(head);
        });
  }

  private static ReviewResponse.Finding finding(String file, int line, String quote) {
    return ReviewResponse.Finding.builder()
        .risk("high")
        .confidence("medium")
        .file(file)
        .line(line)
        .title("t")
        .description("d")
        .suggestionOld(quote)
        .build();
  }

  @Test
  void aFileIsBuiltOnceAndItsHeadReadOnlyWhenADiffLineIsMissing() {
    var whole = added("FROM alpine:3.20", "ARG API_TOKEN", "ENV API_TOKEN=${API_TOKEN}");
    var reads = new AtomicInteger();
    var resolver = withHead("Dockerfile", whole, List.of(), reads);
    int builds = StandInFile.BUILDS.get();

    for (int i = 0; i < 20; i++) {
      assertTrue(StandInLines.of(finding("Dockerfile", 2, null), resolver).assignOnlyStandIns(3.5));
    }

    assertEquals(1, StandInFile.BUILDS.get() - builds);
    assertEquals(0, reads.get());

    var gap =
        """
        @@ -1,2 +1,2 @@
         FROM alpine:3.20
        +ARG API_TOKEN
        @@ -20,1 +20,1 @@
        +ENV API_TOKEN=${API_TOKEN}
        """;
    var head = new java.util.ArrayList<>(List.of("FROM alpine:3.20", "ARG API_TOKEN"));
    head.addAll(Collections.nCopies(17, "RUN echo step"));
    head.add("ENV API_TOKEN=${API_TOKEN}");
    var gapped = withHead("Dockerfile", gap, head, reads);
    for (int i = 0; i < 20; i++) {
      assertTrue(StandInLines.of(finding("Dockerfile", 2, null), gapped).assignOnlyStandIns(3.5));
    }
    assertEquals(1, reads.get());
  }

  @Test
  void aHeadFileWithoutTheFindingsLineReadsNothing() {
    var gap =
        """
        @@ -1,2 +1,2 @@
         FROM alpine:3.20
        +ARG API_TOKEN
        @@ -20,1 +20,1 @@
        +ENV API_TOKEN=${API_TOKEN}
        """;

    var lines =
        StandInLines.of(
            finding("Dockerfile", 2, null),
            withHead("Dockerfile", gap, List.of("FROM alpine:3.20"), new AtomicInteger()));

    assertFalse(lines.assignOnlyStandIns(3.5));
  }

  @Test
  void aHunkOpeningInsideAnInstructionIsReadAsStartingOne() {
    // The command's first line is not shown: its continuation reads as an instruction, which is
    // neither ARG nor ENV, so it uses the key it names.
    var patch =
        "@@ -20,3 +20,4 @@\n     --token \"$API_TOKEN\"\n \n+ENV API_TOKEN=${API_TOKEN}\n COPY . .\n";

    assertFalse(
        standsIn("Dockerfile", 22, "--token \"$API_TOKEN\"\nENV API_TOKEN=${API_TOKEN}", patch));
  }

  @Test
  void aCarriageReturnEndsNoInstructionLate() {
    var patch =
        """
        @@ -0,0 +1,3 @@
        +FROM alpine:3.20\r
        +ARG RAIL_API_TOKEN\r
        +ENV RAIL_API_TOKEN=${RAIL_API_TOKEN}\r
        """;

    assertTrue(standsIn("Dockerfile", 2, null, patch));
  }

  @Test
  void aRunValueIsReadWithTheLinesBelowItsKey() {
    for (var value : List.of("run:", "run: |", "run: >-")) {
      var patch =
          added(
              "steps:",
              "  - env:",
              "      API_TOKEN: ${{ secrets.API_TOKEN }}",
              "    " + value,
              "      ./publish.sh --token \"$API_TOKEN\"");

      assertFalse(
          standsIn(
              "publish.yml", 2, "- env:\nAPI_TOKEN: ${{ secrets.API_TOKEN }}\n" + value, patch),
          value);
    }
  }

  // --- Dockerfile instructions ---

  private static DockerInstructions instructions(boolean reachesEnd, String... lines) {
    var numbered = new TreeMap<Integer, String>();
    for (int i = 0; i < lines.length; i++) {
      numbered.put(i + 1, lines[i]);
    }
    return DockerInstructions.of(numbered, reachesEnd);
  }

  @Test
  void aContinuationKeepsItsCommentsAndBlankLinesAndAHeredocItsBody() {
    var parsed =
        instructions(
            true,
            "# syntax=docker/dockerfile:1",
            "RUN set -e && \\",
            "    # a comment inside",
            "",
            "    ./build.sh",
            "COPY <<-ONE <<'TWO' /app/",
            "from the first body",
            "\tONE",
            "FROM the second",
            "TWO",
            "LABEL note=\"<<EOF\"",
            "from python");

    assertEquals(DockerInstructions.NONE, parsed.startOf(1));
    assertEquals(2, parsed.startOf(5));
    assertEquals(5, parsed.end(2));
    assertEquals("RUN", parsed.keyword(2));
    assertEquals(6, parsed.startOf(9));
    assertEquals(10, parsed.end(6));
    assertEquals(11, parsed.end(11));
    assertEquals("FROM", parsed.keyword(12));
    assertFalse(parsed.open(2));
  }

  @Test
  void aMissingLineOrTheEndOfAPartialViewCutsAnInstructionOff() {
    var gapped = new TreeMap<Integer, String>(Map.of(1, "RUN set -e && \\", 3, "    ./build.sh"));
    var cut = DockerInstructions.of(gapped, true);
    assertTrue(cut.open(1));
    assertEquals(3, cut.startOf(3));

    assertTrue(instructions(false, "RUN <<EOF", "echo body").open(1));
    assertFalse(instructions(true, "RUN <<EOF", "echo body").open(1));
    assertFalse(instructions(false, "ENV A=1").open(1));
  }

  // --- Readings that run to the last line a diff shows ---

  /** A Dockerfile patch whose last hunk ends in three lines of context: the file goes on. */
  private static final String STOPS_BEFORE_THE_END =
      """
      @@ -1,4 +1,6 @@
       FROM alpine:3.20
      +ARG API_TOKEN
      +ENV API_TOKEN=${API_TOKEN}
       RUN a
       RUN b
       RUN c
      """;

  @Test
  void aWalkRunningToTheLastLineOfADiffThatStopsBeforeTheEndIsIncomplete() {
    var head =
        List.of(
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "RUN a",
            "RUN b",
            "RUN c",
            "RUN ./publish.sh --token \"$API_TOKEN\"");

    assertFalse(standsIn("Dockerfile", 2, null, STOPS_BEFORE_THE_END));
    assertFalse(
        StandInLines.of(
                finding("Dockerfile", 2, null),
                withHead("Dockerfile", STOPS_BEFORE_THE_END, head, new AtomicInteger()))
            .assignOnlyStandIns(3.5));
    var yaml =
        """
        @@ -1,4 +1,6 @@
         jobs:
        +    env:
        +      API_TOKEN: ${{ secrets.API_TOKEN }}
               A: 1
               B: 2
               C: 3
        """;
    assertFalse(standsIn("ci.yml", 2, null, yaml));
  }

  @Test
  void theFileIsReadWholeForACopyWhenTheDiffStopsBeforeItsEnd() {
    var literal = fake.genericSecret(28);
    var head =
        List.of(
            "FROM alpine:3.20",
            "ARG API_TOKEN",
            "ENV API_TOKEN=${API_TOKEN}",
            "RUN a",
            "RUN b",
            "RUN c",
            "ARG API_TOKEN=" + literal);
    var reads = new AtomicInteger();

    assertTrue(standsIn("Dockerfile", 3, null, STOPS_BEFORE_THE_END));
    assertFalse(
        StandInLines.of(
                finding("Dockerfile", 3, null),
                withHead("Dockerfile", STOPS_BEFORE_THE_END, head, reads))
            .assignOnlyStandIns(3.5));
    assertEquals(1, reads.get());
  }

  @Test
  void aMissingLineAfterAStageWithNoNameEndsLeavesTheWalkOpenToo() {
    // A later stage the diff does not show may declare the argument again, receiving it.
    var patch =
        """
        @@ -1,3 +1,4 @@
         FROM alpine:3.20
        +ARG API_TOKEN
        +ENV API_TOKEN=${API_TOKEN}
         FROM alpine:3.20
        @@ -30,1 +31,1 @@
         RUN ./start.sh
        """;

    assertFalse(standsIn("Dockerfile", 2, null, patch));
  }

  @Test
  void aMissingLineAfterANamedStageEndsLeavesTheWalkOpen() {
    // A later stage the diff does not show may build on the stage, inheriting its ENV.
    var patch =
        """
        @@ -1,3 +1,4 @@
         FROM alpine:3.20 AS build
        +ARG API_TOKEN
        +ENV API_TOKEN=${API_TOKEN}
         FROM alpine:3.20
        @@ -30,1 +31,1 @@
         RUN ./start.sh
        """;

    assertFalse(standsIn("Dockerfile", 2, null, patch));
  }

  @Test
  void outsideADockerfileOrWorkflowALineThatAssignsNoCredentialUsesWhatItNames() {
    var header = "AUTH_HEADER=\"Authorization: Bearer $API_TOKEN\"";

    assertFalse(
        standsIn(
            "deploy/app.env",
            1,
            "API_TOKEN=${API_TOKEN}\n" + header,
            added("API_TOKEN=${API_TOKEN}", header)));
    assertTrue(
        standsIn(
            "docs/build.md",
            1,
            "ARG API_TOKEN\nENV API_TOKEN=${API_TOKEN}",
            added("ARG API_TOKEN", "ENV API_TOKEN=${API_TOKEN}")));
  }
}
