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
package dev.thiagogonzaga.thrillhousebot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Runs {@code scripts/GenEnv.java} as the setup guide does, on a made-up manifest conversion
 * response, and reads the {@code .env} it writes.
 */
class GenEnvScriptTest {

  private static final String CONVERSION =
      """
      {"id": 4242, "slug": "my-bot", "client_id": "Iv1.abc", "client_secret": "shh",
       "webhook_secret": "hook", "pem": "-----BEGIN KEY-----\\nline\\n-----END KEY-----\\n"}
      """;

  private static final String HOST = "--host";
  private static final String BOT_HOST = "bot.example.com";
  private static final String GITHUB_URL = "--github-url";
  private static final String NO_ENV = "no .env is written";
  private static final String GITHUB_URL_LINE = "\nGITHUB_URL=https://github.example.com\n";
  private static final String DASHBOARD_URL_LINE = "\nDASHBOARD_URL=https://bot.example.com\n";

  private static final Pattern SESSION_KEY_LINE =
      Pattern.compile("\nDASHBOARD_SESSION_KEY=(\\S+)\n");

  @TempDir Path workDir;

  // #23: the bot refuses to start with dashboard OAuth on and no session key, and the .env this
  // script writes sets both OAuth values, so it has to write a key too.
  @Test
  void writesAFreshSessionKeyWithoutPrintingIt() throws Exception {
    var first = run(HOST, BOT_HOST);
    assertEquals(0, first.exitCode(), first.output());
    var firstKey = sessionKey(Files.readString(workDir.resolve(".env")));

    var second = run(HOST, BOT_HOST);
    assertEquals(0, second.exitCode(), second.output());
    var secondKey = sessionKey(Files.readString(workDir.resolve(".env")));

    assertTrue(
        firstKey.matches("[A-Za-z0-9+/]{43}="),
        "the session key is standard Base64 of 32 bytes, which Base64.getDecoder() accepts");
    assertEquals(32, Base64.getDecoder().decode(firstKey).length, "the first key is 32 bytes");
    assertEquals(32, Base64.getDecoder().decode(secondKey).length, "the second key is 32 bytes");
    assertNotEquals(firstKey, secondKey, "two runs write different keys");
    assertTrue(first.output().contains("Session key : ✅ generated"), first.output());
    assertFalse(first.output().contains(firstKey), "the first run does not print its key");
    assertFalse(second.output().contains(secondKey), "the second run does not print its key");
  }

  private static String sessionKey(String env) {
    var m = SESSION_KEY_LINE.matcher(env);
    assertTrue(m.find(), env);
    return m.group(1);
  }

  @Test
  void writesTheGitHubAddressTheAppWasRegisteredOn() throws Exception {
    var env = generate(HOST, BOT_HOST, GITHUB_URL, "https://github.example.com/");

    assertTrue(env.contains(GITHUB_URL_LINE), env);
    assertTrue(env.contains("\nGITHUB_APP_ID=4242\n"), env);
    assertTrue(env.contains(DASHBOARD_URL_LINE), env);
  }

  @Test
  void writesNoGitHubAddressForAnAppOnGitHubDotCom() throws Exception {
    var env = generate(HOST, BOT_HOST);

    assertFalse(env.contains("GITHUB_URL"), env);
    assertTrue(env.contains("\nGITHUB_APP_ID=4242\n"), env);
  }

  // The bot refuses to start on a GITHUB_URL that is not an https address, so the script does
  // not write one into the .env.
  @ParameterizedTest
  @CsvSource({
    "http://github.example.com, the scheme http",
    "github.example.com, no scheme",
    "ftp://github.example.com, a scheme other than https",
    "https:///organizations, no valid host name",
    "https://user:secret@github.example.com, a user name or password in the address",
    "https://github example.com, text that is not a URL",
    "///, no scheme"
  })
  void refusesAGitHubAddressTheBotWouldNotStartOn(String address, String found) throws Exception {
    var run = run(HOST, BOT_HOST, GITHUB_URL, address);

    assertEquals(1, run.exitCode(), run.output());
    assertTrue(run.output().contains("--github-url must be an https address"), run.output());
    assertTrue(run.output().contains("found " + found), run.output());
    assertFalse(run.output().contains("secret"), run.output());
    assertFalse(Files.exists(workDir.resolve(".env")), NO_ENV);
  }

  @Test
  void readsAnOptionGivenLastOrWithAnEqualsSign() throws Exception {
    var env = generate("--github-url=https://github.example.com/", HOST, BOT_HOST);

    assertTrue(env.contains(GITHUB_URL_LINE), env);
    assertTrue(env.contains(DASHBOARD_URL_LINE), env);

    env = generate("--host=bot.example.com", GITHUB_URL, " https://github.example.com ");

    assertTrue(env.contains(GITHUB_URL_LINE), env);
    assertTrue(env.contains(DASHBOARD_URL_LINE), env);
  }

  // #1526 review: an option the loop did not bind was dropped without a word, so a forgotten or
  // mistyped --github-url wrote a .env that has the bot call github.com and reported success.
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "--host bot.example.com --github-url | --github-url needs a value, like --github-url https://github.example.com",
        "--github-url --host bot.example.com | --github-url needs a value, like --github-url https://github.example.com",
        "--host bot.example.com --github-url= | --github-url needs a value, like --github-url https://github.example.com",
        "--github-url https://github.example.com --host | --host needs a value, like --host thrillhousebot.example.com",
        "--host bot.example.com --github-ulr https://user:secret@github.example.com | Unknown option --github-ulr: the options are --host and --github-url",
        "--host bot.example.com --githuburl=https://user:secret@github.example.com | Unknown option --githuburl: the options are --host and --github-url",
        "--host bot.example.com https://user:secret@github.example.com | Unexpected argument: the options are --host and --github-url",
        "--host bot.example.com --https://user:secret@github.example.com | Unexpected argument: the options are --host and --github-url"
      })
  void refusesArgumentsItCannotRead(String arguments, String message) throws Exception {
    var run = run(arguments.split(" "));

    assertEquals(1, run.exitCode(), run.output());
    assertTrue(run.output().contains(message + ". No .env was written."), run.output());
    assertFalse(run.output().contains("secret"), run.output());
    assertFalse(Files.exists(workDir.resolve(".env")), NO_ENV);
  }

  @Test
  void refusesABlankGitHubAddress() throws Exception {
    var run = run(HOST, BOT_HOST, GITHUB_URL, " ");

    assertEquals(1, run.exitCode(), run.output());
    assertTrue(run.output().contains("--github-url needs a value"), run.output());
    assertFalse(Files.exists(workDir.resolve(".env")), NO_ENV);
  }

  @ParameterizedTest
  @ValueSource(strings = {"my-bot", "acme-reviewer", "acme_bot_2", "MyCustomBot"})
  void writesBotLoginsWhenSlugDiffersFromDefault(String slug) throws Exception {
    var run = runWithInput(conversionWithSlug(slug), HOST, BOT_HOST);

    assertEquals(0, run.exitCode(), run.output());
    var env = Files.readString(workDir.resolve(".env"));
    assertTrue(env.contains("\nGITHUB_BOT_LOGINS=" + slug + "[bot]\n"), env);
    assertTrue(run.output().contains("Bot logins  : " + slug + "[bot]"), run.output());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "thrillhousebot",
        "ThrillhouseBot",
        "thrillhouse-bot",
        "Thrillhouse-Bot",
        "",
        "   "
      })
  void omitsBotLoginsWhenSlugIsDefaultOrBlank(String slug) throws Exception {
    var env = generateWithInput(conversionWithSlug(slug), HOST, BOT_HOST);

    assertFalse(env.contains("GITHUB_BOT_LOGINS"), env);
    assertTrue(env.contains("\nGITHUB_APP_ID=4242\n"), env);
  }

  @Test
  void omitsBotLoginsWhenSlugIsAbsentOrNull() throws Exception {
    var withoutSlug =
        """
        {"id": 4242, "client_id": "Iv1.abc", "client_secret": "shh",
         "webhook_secret": "hook", "pem": "-----BEGIN KEY-----\\nline\\n-----END KEY-----\\n"}
        """;
    var nullSlug =
        """
        {"id": 4242, "slug": null, "client_id": "Iv1.abc", "client_secret": "shh",
         "webhook_secret": "hook", "pem": "-----BEGIN KEY-----\\nline\\n-----END KEY-----\\n"}
        """;

    assertFalse(generateWithInput(withoutSlug, HOST, BOT_HOST).contains("GITHUB_BOT_LOGINS"));
    assertFalse(generateWithInput(nullSlug, HOST, BOT_HOST).contains("GITHUB_BOT_LOGINS"));
  }

  @Test
  void writesBothGitHubUrlAndBotLoginsForCustomSlugOnAnotherGitHub() throws Exception {
    var env =
        generateWithInput(
            conversionWithSlug("acme-bot"),
            HOST,
            BOT_HOST,
            GITHUB_URL,
            "https://github.example.com");

    assertTrue(env.contains(GITHUB_URL_LINE), env);
    assertTrue(env.contains("\nGITHUB_BOT_LOGINS=acme-bot[bot]\n"), env);
  }

  @ParameterizedTest
  @CsvSource({
    "localhost:8080, http://localhost:8080",
    "localhost, http://localhost",
    "127.0.0.1:8080/, http://127.0.0.1:8080",
    "[::1]:8080, http://[::1]:8080",
    "http://localhost:8080/, http://localhost:8080",
    "http://localhost:80/, http://localhost",
    "https://localhost:8443/, https://localhost:8443",
    "https://dash.internal.example.com:443/, https://dash.internal.example.com",
    "https://dash.internal.example.com:8443/, https://dash.internal.example.com:8443",
    "https://dash.internal.example.com/, https://dash.internal.example.com",
    "dash.internal.example.com/, https://dash.internal.example.com"
  })
  void resolvesDashboardUrlSchemeForLoopbackAndExplicitSchemes(String host, String expected)
      throws Exception {
    var env = generate(HOST, host);

    assertTrue(env.contains("\nDASHBOARD_URL=" + expected + "\n"), env);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://bot.example.com",
        "http://dash.internal.example.com:8080",
        "ftp://bot.example.com",
        "https://user:secret@bot.example.com",
        "bot example.com",
        "https://bot.example.com/sub",
        "https://bot.example.com/api/auth/callback",
        "https://bot.example.com//",
        "https://dash.example.com:0",
        "https://dash.example.com:65536",
        "https://dash.example.com:99999",
        "dash.example.com:99999",
        "dash.example.com:",
        "https://dash.example.com:",
        "https://dash.example.com:/",
        "[::1]:",
        "https://localhost.",
        "https://smee.io",
        "smee.io",
        "nonsense",
        "bot.example.com?a=1",
        "bot.example.com#frag",
        "https:///onlypath"
      })
  void refusesInvalidDashboardHost(String host) throws Exception {
    var run = run(HOST, host);

    assertEquals(1, run.exitCode(), run.output());
    assertTrue(run.output().contains("--host"), run.output());
    assertTrue(run.output().contains("No .env was written."), run.output());
    assertFalse(run.output().contains("secret"), run.output());
    assertFalse(Files.exists(workDir.resolve(".env")), NO_ENV);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "my-bot\\nEVIL=1",
        "my-bot\\rEVIL=1",
        "my bot",
        "my`bot",
        "my-bot[bot]",
        "my/bot",
        "my=bot"
      })
  void refusesInvalidSlugInManifestConversionJson(String rawJsonSlug) throws Exception {
    var run = runWithInput(conversionWithSlug(rawJsonSlug), HOST, BOT_HOST);

    assertEquals(1, run.exitCode(), run.output());
    assertTrue(run.output().contains("Invalid \"slug\""), run.output());
    assertTrue(run.output().contains("No .env was written."), run.output());
    assertFalse(Files.exists(workDir.resolve(".env")), NO_ENV);
  }

  private static String conversionWithSlug(String rawJsonSlug) {
    return """
        {"id": 4242, "slug": "%s", "client_id": "Iv1.abc", "client_secret": "shh",
         "webhook_secret": "hook", "pem": "-----BEGIN KEY-----\\nline\\n-----END KEY-----\\n"}
        """
        .formatted(rawJsonSlug);
  }

  private String generate(String... args) throws IOException, InterruptedException {
    return generateWithInput(CONVERSION, args);
  }

  private String generateWithInput(String input, String... args)
      throws IOException, InterruptedException {
    var run = runWithInput(input, args);
    assertEquals(0, run.exitCode(), run.output());
    return Files.readString(workDir.resolve(".env"));
  }

  private record Run(int exitCode, String output) {}

  private Run run(String... args) throws IOException, InterruptedException {
    return runWithInput(CONVERSION, args);
  }

  private Run runWithInput(String input, String... args) throws IOException, InterruptedException {
    var command = new ArrayList<String>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add(Path.of("scripts", "GenEnv.java").toAbsolutePath().toString());
    command.addAll(List.of(args));
    var process =
        new ProcessBuilder(command).directory(workDir.toFile()).redirectErrorStream(true).start();
    try (var stdin = process.getOutputStream()) {
      stdin.write(input.getBytes(StandardCharsets.UTF_8));
    }
    var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(60, TimeUnit.SECONDS), output);
    return new Run(process.exitValue(), output);
  }
}
