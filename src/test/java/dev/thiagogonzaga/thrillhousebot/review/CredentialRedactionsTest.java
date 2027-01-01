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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** #1958: what the bot writes never repeats a credential of the diff, whatever the scan setting. */
class CredentialRedactionsTest {

  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));

  /** Every printable ASCII character but the blank, as a password generator draws from. */
  private static final String PRINTABLE = printable();

  private final FakeCredentials fake = new FakeCredentials(1958);

  private static String printable() {
    var all = new StringBuilder();
    for (char c = '!'; c <= '~'; c++) {
      all.append(c);
    }
    return all.toString();
  }

  private static FileDiff file(String name, char marker, String... lines) {
    var patch =
        new StringBuilder(
            marker == '-'
                ? "@@ -1," + lines.length + " +0,0 @@\n"
                : "@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      patch.append(marker).append(line).append('\n');
    }
    return FileDiff.builder(name)
        .status("modified")
        .additions(lines.length)
        .changes(lines.length)
        .patch(patch.toString())
        .build();
  }

  private static ReviewContextLoader.ReviewContext context(FileDiff... files) {
    return ReviewContextLoader.ReviewContext.builder(
            List.of(files), () -> new DiffLineResolver(Map.of()))
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .build();
  }

  private static ReviewResponse.Finding quoting(String file, String line) {
    return ReviewResponse.Finding.builder()
        .risk("critical")
        .confidence("high")
        .file(file)
        .line(1)
        .title("Committed: " + line)
        .description("The line `" + line + "` is public now.")
        .suggestionOld(line)
        .suggestionNew("# rotate\n" + line)
        .build();
  }

  private static SecurityScan scan(boolean secrets) {
    return new SecurityScan(secrets, false, 3.5, List.of());
  }

  /** The line as a finding shows it once its file was read, in a review with both halves off. */
  private static String shown(String name, String line) {
    return SecurityScan.disabled()
        .merge(
            ReviewResponse.builder().findings(List.of(quoting(name, line))).build(),
            context(file(name, '+', line)),
            BOT)
        .findings()
        .getFirst()
        .suggestionOld();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void noSurfaceRepeatsACredentialOfTheDiff(boolean secretScan) throws Exception {
    var token = fake.githubToken();
    var password = fake.genericSecret(20);
    var npm = fake.npmToken();
    var netrc = fake.genericSecret(20);
    var body = fake.pemBodyLine();
    var lines =
        Map.of(
            ".env", "GITHUB_TOKEN=" + token,
            "app/.env", "DB_PASSWORD=" + password,
            ".npmrc", "//registry.npmjs.org/:_authToken=" + npm,
            ".netrc", "machine example.org login ci password " + netrc);
    var files = new ArrayList<FileDiff>();
    var findings = new ArrayList<ReviewResponse.Finding>();
    lines.forEach(
        (name, line) -> {
          files.add(file(name, '+', line));
          findings.add(quoting(name, line));
        });
    files.add(file("deploy/id_rsa", '+', FakeCredentials.pemHeader("RSA"), body));
    findings.add(quoting("deploy/id_rsa", body));
    var status =
        new ReviewResponse.PreviousFindingStatus(1, "unresolved", "still " + lines.get(".netrc"));
    var context = context(files.toArray(FileDiff[]::new));
    var scan = scan(secretScan);

    var merged =
        scan.merge(
            ReviewResponse.builder()
                .findings(findings)
                .previousFindingsStatus(List.of(status))
                .build(),
            context,
            BOT);
    var summarized =
        scan.withScrubbedSummary(
            merged.withSummary(
                ReviewResponse.Summary.builder()
                    .overallAssessment("Commits " + npm)
                    .prPurpose("Adds " + password)
                    .build()),
            context.reviewableFiles());

    var surfaces = new StringBuilder(TestMappers.strict().writeValueAsString(summarized));
    for (var finding : summarized.findings()) {
      var posted = Finding.fromAiResponse(finding);
      surfaces
          .append(new SuggestionFormatter().formatReviewComment(posted, true, 1))
          .append(AgentPromptBlock.withAgentPrompt("", posted, true));
    }
    for (var value : List.of(token, password, npm, netrc, body)) {
      assertFalse(surfaces.toString().contains(value), "repeated in " + surfaces);
      assertFalse(surfaces.toString().contains(value.substring(4)), "all but its start");
    }
    if (!secretScan) {
      assertEquals(
          0,
          summarized.findings().stream()
              .filter(f -> SecurityScan.raisedByScan(f.title(), f.description()))
              .count(),
          "the setting still decides whether the scan reports anything");
      assertEquals(findings.size(), summarized.findings().size());
    }
  }

  @Test
  void aRedactedLineIsStillLocatedWhateverCharactersItsPasswordHolds() {
    for (int i = 0; i < 2000; i++) {
      var line = "DB_PASSWORD=" + fake.random(PRINTABLE, 20);
      var anchor = shown(".env", line);
      if (anchor.equals(line)) {
        continue;
      }
      assertTrue(RedactedAnchor.lineMatcher(anchor).test(line), anchor);
    }
  }

  /** A generated password can read as a stand-in ({@code $NAME}); nearly none does. */
  @Test
  void nearlyEveryGeneratedPasswordIsHidden() {
    int hidden = 0;
    for (int i = 0; i < 2000; i++) {
      var line = "DB_PASSWORD=" + fake.random(PRINTABLE, 20);
      hidden += shown(".env", line).equals(line) ? 0 : 1;
    }
    assertTrue(hidden >= 1980, "hidden: " + hidden);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "abcdefghijklmnopqrstuvwxyz!#$%^&*+",
        "abcdefghijklmnopqrstuvwxyz0123456789!#$%^&*+",
        "abcdefghijklmnopqrstuvwxyz0123456789",
        "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ",
        "0123456789#$%^&*!",
        "абвгдежзиклмнопрстуф0123456789",
        "東京都大阪府北海道福岡県"
      })
  void aPasswordOfAnyAlphabetIsHidden(String alphabet) {
    int hidden = 0;
    for (int i = 0; i < 1000; i++) {
      var line = "DB_PASSWORD=" + fake.random(alphabet, 16);
      hidden += shown(".env", line).equals(line) ? 0 : 1;
    }
    assertTrue(hidden >= 970, "hidden: " + hidden);
  }

  @ParameterizedTest
  @ValueSource(strings = {"summer2024", "qwertyuiop12", "slScLU/eDEu.Zq"})
  void aPasswordThatIsNearlyANameIsHidden(String password) {
    assertFalse(shown(".env", "DB_PASSWORD=" + password).contains(password));
  }

  @ParameterizedTest
  @CsvSource({
    ".env, DB_PASSWORD=, ''",
    ".env.production, 'export DB_PASSWORD=\"', '\"'",
    ".env, '#DB_PASSWORD=', ''",
    ".env, DB_PASSWORD=, ' # for staging'",
    "app.properties, spring.datasource.password=, ''",
    ".npmrc, //npm.example.org/:_authToken=, ''",
    ".netrc, machine example.org login ci password , ''",
  })
  void aSettingsFileHidesAPasswordThatIsAWord(String name, String start, String end) {
    for (var word :
        List.of("production", "Welcome!", "Sunshine!", "MySecretPassword", "a-b-c-d-e")) {
      var line = start + (start.endsWith("password") ? " " : "") + word + end;
      assertFalse(shown(name, line).contains(word), word);
    }
  }

  @ParameterizedTest
  @CsvSource({
    ".env, 'DB_PASSWORD=\"', '\"'",
    ".env, 'DB_PASSWORD=''', '''; # staging'",
    ".env, DB_PASSWORD=, ''",
    "app.properties, spring.datasource.password=, ''",
  })
  void aPassphraseInASettingsFileIsHiddenAndItsLineIsStillFound(
      String name, String start, String end) {
    for (var phrase : List.of("correct horse battery staple", "my dog has fleas")) {
      var line = start + phrase + end;
      var anchor = shown(name, line);
      for (var word : phrase.split(" ")) {
        assertFalse(anchor.contains(word), anchor);
      }
      assertTrue(RedactedAnchor.lineMatcher(anchor).test(line), anchor);
    }
  }

  @ParameterizedTest
  @CsvSource({
    ".env, DB_PASSWORD=Welcome! # staging",
    "app.yml, 'password: Welcome! # default'",
    "app.properties, db.password=Welcome!",
    "application_qa.properties, db.password=Welcome!",
    ".env, 'SECRETKEY=\"Welcome!\";'",
  })
  void aWindowsLineEndingChangesNothing(String name, String line) {
    assertFalse(shown(name, line + "\r").contains("Welcome!"));
    assertFalse(shown(name, line).contains("Welcome!"));
  }

  @ParameterizedTest
  @CsvSource({
    "app.yml, 'password: ', ''",
    "app.yml, 'password: \"', '\"'",
    "app.json, '{\"password\": \"', '\"},'",
  })
  void aWordWithAMarkIsAPasswordInData(String name, String start, String end) {
    assertFalse(shown(name, start + "Welcome!" + end).contains("Welcome!"));
    assertTrue(shown(name, start + "production" + end).contains("production"));
  }

  @Test
  void aMarkThatEndsAPasswordIsHiddenWithIt() {
    var password = "k7" + fake.genericSecret(6) + "})";
    assertFalse(shown(".env", "DB_PASSWORD=" + password).contains("}"));
    var shorter = "k7" + fake.genericSecret(5) + "!)";
    assertFalse(shown(".env", "DB_PASSWORD=" + shorter).contains(shorter));
  }

  @Test
  void aSettingThatIsMostlyClosingMarksIsHiddenWhole() {
    assertFalse(shown(".env", "DB_PASSWORD=)]})]})]").contains(")]}"));
    assertFalse(shown(".env", "DB_PASSWORD=k7Q)]})]").contains("k7Q"));
  }

  @Test
  void aCredentialOfAFileTheScanSkipsIsHiddenWithoutAFinding() {
    var name = "src/fixtures/.env";
    var line = "GITHUB_TOKEN=" + fake.githubToken();
    var response = ReviewResponse.builder().findings(List.of(quoting(name, line))).build();
    var merged =
        new SecurityScan(true, false, 3.5, List.of("**/fixtures/**"))
            .merge(response, context(file(name, '+', line)), BOT);
    assertEquals(1, merged.findings().size());
    assertFalse(merged.toString().contains(line));
  }

  @Test
  void aFileNamedLikeAnExtensionIsNoProgram() {
    var value = fake.genericSecret(12);
    assertFalse(shown("java", "password=" + value).contains(value));
    assertFalse(shown(".env.js", "DB_PASSWORD=" + value).contains(value));
  }

  @Test
  void aShortPasswordIsHiddenOnlyWhereItStandsAlone() {
    var value = "k7Qz4p";
    var entry = file(".netrc", '+', "machine example.org login ci password " + value);
    var text = "Rotate " + value + ", not " + value + "x or x" + value + ": " + value;
    var response =
        ReviewResponse.builder()
            .summary(ReviewResponse.Summary.builder().overallAssessment(text).build())
            .build();
    var marker = "[redacted: k…, 6 chars]";
    assertEquals(
        "Rotate " + marker + ", not " + value + "x or x" + value + ": " + marker,
        SecurityScan.disabled()
            .withScrubbedSummary(response, List.of(entry))
            .summary()
            .overallAssessment());
  }

  /** Prose that reads like a .netrc line is none, and a short password hides no part of a word. */
  @Test
  void aWordOfTheDiffIsNotHiddenInTheRestOfTheReview() {
    var text = "The migration must run before `mustache`; add a test for the latest contest.";
    var response =
        ReviewResponse.builder().findings(List.of(quoting("src/FooTest.java", text))).build();
    var context =
        context(
            file("README.md", '+', "default password must be changed before first login"),
            file("docs/setup.md", '+', "login with your password before running the migration"),
            file(".netrc", '+', "machine example.org login ci password test"));
    assertEquals(response, SecurityScan.disabled().merge(response, context, BOT));

    var shortOne = "k7#q" + fake.random("abcdef", 2);
    var netrc = context(file(".netrc", '+', "machine example.org login ci password " + shortOne));
    var merged =
        SecurityScan.disabled()
            .merge(
                ReviewResponse.builder()
                    .findings(List.of(quoting(".netrc", shortOne + " and x" + shortOne + "y")))
                    .build(),
                netrc,
                BOT);
    var shown = merged.findings().getFirst().suggestionOld();
    assertFalse(shown.startsWith(shortOne));
    assertTrue(shown.endsWith("x" + shortOne + "y"));
  }

  @Test
  void theEvidenceForACriterionIsScrubbed() {
    var value = fake.genericSecret(20);
    var files = List.of(file(".env", '+', "DB_PASSWORD=" + value));
    var verdict =
        new ReviewResponse.CriterionVerdict("No secrets", "unmet", "sets " + value, "#1", "abc");
    var scrubbed = SecurityScan.disabled().scrubbed(List.of(verdict), files).getFirst();
    assertFalse(scrubbed.note().contains(value));
    assertEquals(
        "No secrets unmet #1 abc",
        String.join(
            " ",
            scrubbed.criterion(),
            scrubbed.status(),
            scrubbed.issueKey(),
            scrubbed.verdictHead()));
    assertEquals(List.of(), SecurityScan.disabled().scrubbed(List.of(), files));
  }

  /** The pass that reads code of the model's own belongs to the scan setting. */
  @Test
  void aSuggestionOnCodeKeepsItsCommitButtonWithTheScanOff() {
    var code = "private static final String TOKEN_HEADER = \"X-Auth-Token-V2\";";
    var merged =
        SecurityScan.disabled()
            .merge(
                ReviewResponse.builder().findings(List.of(quoting("src/A.java", code))).build(),
                context(file("src/A.java", '+', code)),
                BOT);
    assertTrue(Finding.fromAiResponse(merged.findings().getFirst()).hasSuggestion());
  }

  @ParameterizedTest
  @CsvSource({
    ".env, export API_KEY=",
    "config/app.yml, '  password: '",
    "app.properties, spring.datasource.password=",
    "setup.cfg, client_secret = ",
    "Dockerfile, ENV DB_PASS=",
    "deploy.sh, export SSH_PASSPHRASE=",
    "credentials, aws_secret_access_key = ",
    "main.tf, '  admin_password = '",
    ".npmrc, //npm.example.org/:_auth=",
    ".env, 'DB_PWD='''",
    ".env, API_TOKEN_PROFILE=",
    ".env, TOKEN_PREF=",
    ".env, SECRET_HREF=",
    "netrc.txt, '  login ci password '",
    "notes.txt, '  login ci password '",
    "Dockerfile, 'RUN echo \"machine example.org login ci password '",
  })
  void anAssignedValueIsHidden(String name, String start) {
    var value = fake.genericSecret(12);
    var close = start.endsWith("'") ? "'" : "";
    assertEquals(
        start + "[redacted: " + value.substring(0, 3) + "…, 12 chars]" + close,
        shown(name, start + value + close));
  }

  @ParameterizedTest
  @CsvSource({
    ".env, API_TOKEN=${API_TOKEN}",
    ".env, API_TOKEN=$API_TOKEN",
    ".env, API_TOKEN=changeme",
    ".env, API_TOKEN=<your-token>",
    ".env, TOKEN_URL=https://auth.example.org/v2/Token1",
    ".env, TOKEN_FILE=/run/secrets/Token1",
    ".env, MAX_TOKENS=1000000",
    "values.yaml, secretName: my-app-credentials-v2",
    "values.yaml, 'token: ${{ secrets.NPM_TOKEN }}'",
    "values.yaml, 'password: {{ .Values.db.password }}'",
    "config.yml, tokenizer: cl100k_base",
    "config.yml, max_tokens: Sixteen16K",
    "deploy.sh, TOKEN=$(cat /run/Token1)",
    "main.tf, password = random_password.db1.result",
    "main.tf, 'password = lookup(var.Secrets1, db)'",
    "build.gradle, password = project.findProperty(Token1Name)",
    "main.tf, master_password = var.MasterPassword",
    "main.tf, password = aws_ssm_parameter.DbPass.value",
    "build.gradle, password = nexusPassword1",
    "gateway.yaml, api_key_header: X-API-Key",
    "gateway.yaml, api_key: X-API-Key",
    "app.properties, auth.token.header=X-Auth-Token",
    "app.properties, token.expiry=3600seconds",
    "config.json, '\"token_expiry\": \"2026-12-31T00:00:00Z\"'",
    "values.yaml, passwordSecretRef: MyApp-Db-Credentials",
    "values.yaml, private_key: config/keys/Jwt_RS256.pem",
    "values.yaml, password: production",
    "values.yaml, private_key: Config/Keys/jwt.private.pem",
    "values.yaml, token_expires_at: 2026-12-31T10:00:00Z",
    "values.yaml, token: 2026-12-31T10:00:00+02:00",
    "app.yaml, oauth_token_expires_in: 3600seconds",
    "app.yaml, tokenLifetime: 3600seconds",
    "app.yaml, token: 3600seconds",
    "app.yaml, 'token_scopes: read:user,repo'",
    "values.yaml, existingSecret: grafanaAdminCreds",
    "values.yaml, secret: MyBackendService",
    "README.md, '# password: optional.'",
    "README.md, 'password: Welcome!'",
    ".env, '# password: optional.'",
    ".env, DB_PASSWORD=password",
    ".env, PASSENGER_APP_ENV=production",
    ".env, TOKENIZER=sentencepiece",
    ".env, SECRETARY=jonathan",
    ".env, API_TOKEN=REPLACE_ME",
    ".env, KEYSTORE_PASSWORD=changeit",
    ".env, API_KEY=API_KEY_HERE",
    ".env, API_KEY=my_api_key",
    ".env, PASSWORD_AUTH=disabled",
    ".env, TOKEN_STORE=database",
    ".env, TOKEN_TTL_SECONDS=31536000",
    ".env, '# token: a sentence about the token'",
    "app.properties, jwt.token.validity=86400000",
    "Bundle.properties, error.password=Fehlerhaft",
    "setup-netrc.sh, 'echo \"Enter the password followed by Enter\"'",
    "messages.properties, label.password=Password:",
    "login_de.properties, error.password=Fehlerhaft!",
    "app.yml, 'password: *dbPassword'",
    "app.yml, 'password: https://vault.corp.internal/v1/Db1'",
    "app.yml, 'password: /run/secrets/Db1'",
    "app.yml, 'secret: arn:aws:secretsmanager:eu-west-1:123456789012:secret:Db1-a1B2c3'",
    "app.yml, 'password: ((((]]]]'",
    "values.yaml, token: PRODUCTION",
    ".env, '# password=the value from the vault'",
    "app.yml, '# secret: disabled.'",
    "app.yml, 'token_handler: src/handlers/tokenHandler.js'",
    "app.yml, 'password_template: emails/PasswordReset.html'",
    "src/NetrcParser.java, String password = credentials.getPassword1();",
    "README.md, - token: (optional) the API token",
    "README.md, - token: `string`",
    "README.md, 'password: **required**'",
    "README.md, The api_key: mandatory!",
    "deploy.sh, TOKEN=`kubectl get secret x`",
    "locales/en.yml, 'password: \"Password2 must be at least 8 characters\"'",
    "netrc.md, machine learning login flows password strength",
    "src/App.java, String token = Tokens.next(req1);",
    "src/app.ts, const password = form!.Password1;",
  })
  void aStandInAReferenceOrCodeIsLeftAsItIs(String name, String line) {
    assertEquals(line, shown(name, line));
  }

  @ParameterizedTest
  @CsvSource({
    ".env, DATABASE_URL=postgres://app:, @db.internal:5432/orders",
    ".env, 'CACHE_URL=\"redis://:', '@cache:6379/0\"'",
    "src/Db.java, 'String url = \"mongodb://app:', '@a.internal,b.internal/orders\";'",
    "README.md, 'Run `psql postgres://app:', '@db/orders` first.'",
    "deploy.sh, git clone https://ci:, @git.example.org/app.git",
    "app.yml, 'urls: amqp://one:changeme@a,amqp://two:', '@b/jobs'",
  })
  void aPasswordInAUrlIsHiddenAndItsLineIsStillFound(String name, String start, String end) {
    for (var password :
        List.of(fake.genericSecret(12), "sunshine", "k7Q", "p@ss:w0rd", "k7/Qz#4p?x", "20261231")) {
      var line = start + password + end;
      var anchor = shown(name, line);
      assertTrue(anchor.startsWith(start + "[redacted: "), anchor);
      assertTrue(anchor.endsWith(" chars]" + end), anchor);
      assertFalse(anchor.contains(password), anchor);
      assertTrue(RedactedAnchor.lineMatcher(anchor).test(line), anchor);
    }
  }

  @Test
  void aPasswordOfAUrlIsHiddenInTheRestOfTheReviewUnlessItIsAWord() {
    var password = fake.genericSecret(12);
    var text = "Rotate " + password + ": the postgres server accepts it.";
    var response =
        ReviewResponse.builder()
            .summary(ReviewResponse.Summary.builder().overallAssessment(text).build())
            .build();
    var diff =
        file(
            ".env",
            '-',
            "DATABASE_URL=postgres://app:" + password + "@db/orders",
            "TEST_URL=postgres://app:postgres@db/orders");
    assertEquals(
        "Rotate [redacted: "
            + password.substring(0, 3)
            + "…, 12 chars]: the postgres server accepts it.",
        SecurityScan.disabled()
            .withScrubbedSummary(response, List.of(diff))
            .summary()
            .overallAssessment());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "postgres://app:${DB_PASSWORD}@db/orders",
        "postgres://$DB_USER:$DB_PASSWORD@db/orders",
        "postgres://app:<password>@db/orders",
        "postgres://user:password@db/orders",
        "postgres://user:pass@db/orders",
        "postgres://app:changeme@db/orders",
        "postgres://app:changeit@db/orders",
        "oci://registry:main/app,https://example.org/x@y",
        "postgres://{user}:{password}@{host}/orders",
        "postgres://%s:%s@%s/orders",
        "postgres://%(user)s:%(password)s@db/orders",
        "postgres://app:***@db/orders",
        "postgres://app:...@db/orders",
        "postgres://app:{{ .Values.password }}@db/orders",
        "postgres://app@db/orders",
        "http://localhost:8080/users/me@example.org",
        "http://localhost:8080?next=http://a/b@c",
        "http://localhost:$PORT/users/me@example.org",
        "http://[::1]:8080/@scope/package",
        "docker://alpine:3.20@sha256:0a4eaa0eecf5f8c050e5bba433f58c052be7587ee8af3e8b3910ef9ab5fbe9f5",
        "https://example.org/a:b@c",
      })
  void aUrlWithoutAPasswordOfItsOwnIsLeftAsItIs(String url) {
    for (var name : List.of(".env", "README.md", "src/App.java")) {
      assertEquals("see " + url, shown(name, "see " + url));
    }
  }

  @Test
  void aRemovedLineIsHiddenTooAndAWaivedOneIsNot() {
    var value = fake.genericSecret(20);
    var line = "DB_PASSWORD=" + value;
    var response = ReviewResponse.builder().findings(List.of(quoting(".env", line))).build();
    var removed = SecurityScan.disabled().merge(response, context(file(".env", '-', line)), BOT);
    assertFalse(removed.toString().contains(value));

    var waived = file(".env", '+', "# " + SecurityScan.ALLOW_SECRET_MARKER, line);
    assertEquals(response, SecurityScan.disabled().merge(response, context(waived), BOT));
  }

  @Test
  void aTokenTheDiffDoesNotHoldIsHiddenByItsFormat() {
    var npm = fake.npmToken();
    var merged =
        SecurityScan.disabled()
            .merge(
                ReviewResponse.builder().findings(List.of(quoting("a.md", "see " + npm))).build(),
                context(),
                BOT);
    assertEquals("see [redacted: npm_…, 40 chars]", merged.findings().getFirst().suggestionOld());
    assertEquals("npm_" + "x".repeat(36), SecretScanner.redactTokens("npm_" + "x".repeat(36)));
  }

  @Test
  void aReplacementThatRepeatsACredentialIsNotOfferedAsASuggestion() {
    var line = "DB_PASSWORD=" + fake.genericSecret(20);
    var merged =
        SecurityScan.disabled()
            .merge(
                ReviewResponse.builder()
                    .findings(
                        List.of(
                            quoting(".env", line),
                            quoting(".env", line).toBuilder()
                                .suggestionNew("DB_PASSWORD=")
                                .build()))
                    .build(),
                context(file(".env", '+', line)),
                BOT);
    assertFalse(Finding.fromAiResponse(merged.findings().get(0)).hasSuggestion());
    assertTrue(Finding.fromAiResponse(merged.findings().get(1)).hasSuggestion());
  }

  @Test
  void aFileWithNoPatchAndASummaryThatIsNotThereAreLeftAlone() {
    var noPatch = FileDiff.builder(".env").status("added").build();
    var response = ReviewResponse.builder().build();
    assertEquals(response, SecurityScan.disabled().merge(response, context(noPatch), BOT));
    assertNull(SecurityScan.disabled().withScrubbedSummary(response, List.of(noPatch)).summary());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "password",
        "password=",
        "password ",
        "token:",
        "pass.",
        "a=password-",
        "\"'",
        "/a",
        "_auth=",
        "://",
        "://a:",
        "://a:b@",
        "://a:b/"
      })
  void aHostileLineIsReadInLinearTime(String unit) {
    var line = unit.repeat(200_000 / unit.length());
    var files = new ArrayList<FileDiff>();
    files.add(file(".env", '+', line));
    files.add(file(".netrc", '+', line));
    files.add(file(".env", '+', line.substring(0, 9_999)));
    var values = new String[5_000];
    for (int i = 0; i < values.length; i++) {
      values[i] = "PASSWORD=" + fake.genericSecret(20);
    }
    files.add(file("many.env", '+', values));
    var response = ReviewResponse.builder().findings(List.of(quoting(".env", line))).build();
    assertTimeoutPreemptively(
        Duration.ofSeconds(10),
        () ->
            SecurityScan.disabled().merge(response, context(files.toArray(FileDiff[]::new)), BOT));
  }
}
