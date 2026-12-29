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

import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.SCANS;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.added;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.assertDropped;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.assertKept;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.dropped;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.finding;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.resolver;
import static dev.thiagogonzaga.thrillhousebot.review.StandInScreenFixtures.workflowCopying;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #1631: the stand-in screen ({@link SecurityScan#withoutStandInSecrets}) on written-out values:
 * which values on the lines read keep a finding, and which names between angle brackets stand in.
 */
class StandInScreenValueTest {

  private final FakeCredentials fake = new FakeCredentials(1631);

  /** Too few letters for a value made of them to read as a credential. */
  private static final String FEW_LETTERS = "abcdef";

  private static final String WORKFLOW = ".github/workflows/deploy.yml";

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
    // Bracketed placeholders whose words fall outside a name's shape stand in as before.
    for (var placeholder : List.of("<X_TOKEN>", "<API_KEY_1>", "<Tr0ub4dor>")) {
      assertEquals(List.of(true, true, true), droppedOnEveryAnchor(placeholder), placeholder);
    }
  }

  @Test
  void aFindingOnAFoldedHeaderStaysWhateverTheBlockHolds() {
    var title = "Hardcoded API token in workflow env";
    var literal = fake.genericSecret(28);
    for (var header : List.of(">", ">-", ">+", ">2-", ">-2", ">2+")) {
      for (var block : List.of(literal, "${{ secrets.API_TOKEN }}", "<GITHUB_TOKEN>")) {
        assertKept(
            finding(WORKFLOW, 4, title, "d", null),
            workflowEnv("      API_TOKEN: " + header, "        " + block));
      }
    }
  }

  @Test
  void aFindingOnALiteralHeaderStaysAsItAlwaysDid() {
    var title = "Hardcoded API token in workflow env";
    var literal = fake.genericSecret(28);
    for (var header : List.of("|", "|-", "|+")) {
      assertKept(
          finding(WORKFLOW, 4, title, "d", null),
          workflowEnv("      API_TOKEN: " + header, "        " + literal));
    }
  }

  @Test
  void aFindingOnAOneLineValueOfTheSameShapeIsStillDropped() {
    var title = "Hardcoded API token in workflow env";
    assertDropped(
        finding(WORKFLOW, 4, title, "d", null),
        workflowEnv("      API_TOKEN: ${{ secrets.API_TOKEN }}"));
    assertDropped(
        finding(WORKFLOW, 4, title, "d", null), workflowEnv("      API_TOKEN: <GITHUB_TOKEN>"));
  }

  @Test
  void aCarriedFindingOnAFoldedHeaderIsNotClosed() {
    var title = "Hardcoded API token in workflow env";
    var literal = fake.genericSecret(28);
    var folded = workflowEnv("      API_TOKEN: >-", "        " + literal);
    var oneLine = workflowEnv("      API_TOKEN: ${{ secrets.API_TOKEN }}");
    var carried = finding(WORKFLOW, 4, title, "d", null);
    for (var scan : SCANS) {
      assertTrue(
          scan.reportsCarriedStandInSecret(carried, 0, unchangedSince(oneLine)),
          "the one-line value is closed");
      assertFalse(
          scan.reportsCarriedStandInSecret(carried, 0, unchangedSince(folded)),
          "the folded header is closed");
    }
  }

  /** A workflow whose job's {@code env:} holds {@code entries}, the first on line 4. */
  private static FileDiff workflowEnv(String... entries) {
    var lines = new ArrayList<String>(List.of("jobs:", "  deploy:", "    env:"));
    lines.addAll(List.of(entries));
    lines.addAll(List.of("    steps:", "      - run: make"));
    return added(WORKFLOW, lines.toArray(String[]::new));
  }

  /** A resolver for {@code file} added whole, unchanged since the round that raised it. */
  private static DiffLineResolver unchangedSince(FileDiff file) {
    return new DiffLineResolver(
        Map.of(file.filename(), file.patch()),
        List.of(file.filename()),
        DiffLineResolver.HeadFiles.NONE,
        (round, path) -> DiffLineResolver.FileChange.UNCHANGED);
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
}
