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
package dev.thiagogonzaga.thrillhousebot.restart;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.restart.FakeGitHub.Pull;
import dev.thiagogonzaga.thrillhousebot.review.CredentialFiles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.h2.tools.Server;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

/**
 * #1959: the requests the packaged application makes to its model for pull requests that add
 * credential files, read from the loopback model as it received them, system and user text alike.
 *
 * <p>Four pull requests add a {@code .env}, an {@code .npmrc}, a {@code .netrc} and a private key
 * with generated values, and GitHub would give the content of each to anyone who asked for it at
 * the head. With the default settings the first also changes a source file, so its review makes its
 * review call, its verification call and its summary call, and the second changes nothing else. The
 * third is reviewed twice with the secret scan on, whose findings on these files must name the rule
 * and no part of a value. The fourth is reviewed by a bot whose withheld list is set empty, which
 * is the behaviour before the list existed: its requests are what show that this test would see a
 * value if one were sent.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WithheldFilesEndToEndTest {

  private static final Duration LIMIT = Duration.ofSeconds(90);
  private static final String MIXED = "Adds the deploy settings";
  private static final String ALONE = "Adds the credentials alone";
  private static final String SENT = "Adds the settings to a bot with no list";
  private static final String SCANNED = "Adds the settings with the secret scan on";
  private static final String NOTE = "is not included in this review";

  /** The form a secret finding shows a value in on any other file: its start and its length. */
  private static final Pattern REDACTED_FORM = Pattern.compile("…, \\d+ chars");

  private final CredentialFiles credentials = new CredentialFiles(1959);

  private TestCertificate certificate;
  private FakeGitHub gitHub;
  private FakeModel model;
  private Server database;
  private Path jar;
  private Path log;

  private Pull mixed;
  private Pull alone;
  private Pull sent;
  private Pull scanned;

  @BeforeAll
  void reviewThePullRequests(@TempDir Path dir) throws Exception {
    certificate = TestCertificate.in(dir);
    gitHub = new FakeGitHub(certificate.serverContext());
    model = new FakeModel();
    database = Server.createTcpServer("-tcpPort", "0", "-ifNotExists").start();
    var target = Path.of("target", "withheld-bot").toAbsolutePath();
    jar = PackagedBot.build(target);
    log = target.resolve("bot.log");
    Files.writeString(log, "");
    try {
      try (var bot = start(Map.of())) {
        mixed = open(bot, 1, MIXED, withSource());
        alone = open(bot, 2, ALONE, credentials.contents());
        Eventually.within(LIMIT, "both reviews end", () -> ended(mixed) && ended(alone));
        bot.stop();
      }
      try (var bot = start(Map.of("REVIEW_SECRET_SCAN_ENABLED", "true"))) {
        scanned = open(bot, 4, SCANNED, withSource());
        Eventually.within(LIMIT, "the scanned review ends", () -> ended(scanned));
        scanned.head = "abcd".repeat(10);
        assertEquals(200, bot.deliver("pull_request", gitHub.event("synchronize", scanned)));
        Eventually.within(LIMIT, "its second round ends", () -> ended(scanned, 2));
        bot.stop();
      }
      try (var bot = start(Map.of("REVIEW_WITHHELD_FILES", ""))) {
        sent = open(bot, 3, SENT, withSource());
        Eventually.within(LIMIT, "the third review ends", () -> ended(sent));
        bot.stop();
      }
    } catch (AssertionError e) {
      throw new AssertionError(e.getMessage() + "\n" + Files.readString(log), e);
    }
  }

  @AfterAll
  void close() {
    gitHub.close();
    model.close();
    database.stop();
  }

  /** The credential files beside the source file every other pull request here changes. */
  private Map<String, String> withSource() {
    var files = new LinkedHashMap<String, String>();
    files.put(FakeGitHub.FILE, new Pull(0, "").contents.get(FakeGitHub.FILE));
    files.putAll(credentials.contents());
    return files;
  }

  private PackagedBot start(Map<String, String> more) throws Exception {
    var settings = new HashMap<String, String>();
    settings.put("GITHUB_API_URL", gitHub.url());
    settings.put("GITHUB_GRAPHQL_URL", gitHub.url() + "/graphql");
    settings.put("GITHUB_APP_ID", "12345");
    settings.put("GITHUB_PRIVATE_KEY", appKey());
    settings.put("GITHUB_WRITE_MIN_INTERVAL", "10ms");
    settings.put("AI_API_KEY", "withheld-test");
    settings.put("AI_BASE_URL", model.url());
    settings.put("DASHBOARD_URL", "https://bot.example");
    settings.put("OTEL_SDK_DISABLED", "true");
    settings.put("AUTO_REVIEW_MAX_CONCURRENT_PER_REPO", "10");
    // The second round of one pull request follows its first at once.
    settings.put("AUTO_REVIEW_MIN_INTERVAL", "1s");
    settings.put(
        "DATABASE_URL",
        "jdbc:h2:tcp://localhost:"
            + database.getPort()
            + "/mem:withheld;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
            + "DEFAULT_NULL_ORDERING=HIGH");
    settings.putAll(more);
    return PackagedBot.start(jar, log, certificate, settings);
  }

  /** The throwaway key the test configuration holds. */
  private static String appKey() throws Exception {
    var properties = new Properties();
    try (var in = WithheldFilesEndToEndTest.class.getResourceAsStream("/application.properties")) {
      properties.load(in);
    }
    return properties.getProperty("thrillhousebot.github.private-key");
  }

  private Pull open(PackagedBot bot, int number, String title, Map<String, String> files)
      throws Exception {
    var pull = gitHub.open(number, title);
    pull.adds(files);
    assertEquals(200, bot.deliver("pull_request", gitHub.event("opened", pull)));
    return pull;
  }

  private static boolean ended(Pull pull) {
    return ended(pull, 1);
  }

  private static boolean ended(Pull pull, int rounds) {
    return pull.checkRuns.size() == rounds && !pull.conclusions().contains("in_progress");
  }

  private List<String> requestsFor(String title) {
    return model.prompts().stream().filter(prompt -> prompt.contains(title)).toList();
  }

  /** Everything the bot posted on {@code pull}: comments, reviews, threads and check runs. */
  private static String posted(Pull pull) {
    return Stream.of(pull.comments, pull.reviews, pull.inline, pull.checkRuns)
        .flatMap(List::stream)
        .map(Object::toString)
        .reduce("", (all, entry) -> all + "\n" + entry);
  }

  @Test
  void noRequestOfAFullReviewHoldsAValueOfACredentialFile() {
    var requests = requestsFor(MIXED);

    // The review call, the verification of its findings and the summary call.
    assertTrue(requests.size() >= 3, "requests made: " + requests.size());
    for (var request : requests) {
      credentials.assertNoneIn("a model request", request);
    }
    assertTrue(
        requests.stream().anyMatch(request -> request.contains("### .env (added, +4 -0)")),
        "the review call names the file and how it changed");
    assertTrue(requests.stream().anyMatch(request -> request.contains(NOTE)));
    assertTrue(
        requests.stream().anyMatch(request -> request.contains("request.body().strip()")),
        "the source file is still sent whole");
  }

  @Test
  void nothingTheBotPostsHoldsAValueEither() {
    credentials.assertNoneIn("what was posted on the mixed pull request", posted(mixed));
    credentials.assertNoneIn("what was posted on the other", posted(alone));
  }

  @Test
  void theCredentialFilesGetAFindingEachWithTheSecretScanOff() {
    var threads = mixed.inline.stream().map(comment -> comment.get("path")).toList();

    assertTrue(threads.contains(".env"), threads.toString());
    assertTrue(threads.contains(".npmrc"), threads.toString());
    assertTrue(threads.contains(".netrc"), threads.toString());
    assertTrue(threads.contains("deploy/id_rsa"), threads.toString());
    assertTrue(mixed.summaries().getFirst().toString().contains("checked by fixed rules only"));
  }

  @Test
  void aPullRequestOfOnlyCredentialFilesIsReviewedWithoutAModelAndNotApproved() {
    assertEquals(List.of(), requestsFor(ALONE));
    assertEquals(List.of("CHANGES_REQUESTED"), alone.verdicts());
    var summary = alone.summaries().getFirst().toString();
    assertTrue(summary.contains("checked by fixed rules only"), summary);
    assertTrue(summary.contains("only files whose content is withheld"), summary);
  }

  @Test
  void withTheSecretScanOnNoRequestOfEitherRoundHoldsAnyPartOfAValue() {
    var requests = requestsFor(SCANNED);

    // Two rounds: the second is given what the first one found.
    assertTrue(requests.size() >= 5, "requests made: " + requests.size());
    for (var request : requests) {
      credentials.assertNoneIn("a model request", request);
      assertFalse(REDACTED_FORM.matcher(request).find(), "a request shows the start of a value");
    }
    assertTrue(
        requests.stream().anyMatch(request -> request.contains("Security scan: hardcoded ")),
        "the scan's findings on the files are named to the model by their rule");
    var posted = posted(scanned);
    credentials.assertNoneIn("what was posted", posted);
    assertFalse(REDACTED_FORM.matcher(posted).find(), "a comment shows the start of a value");
    assertTrue(
        scanned.inline.stream().anyMatch(comment -> ".env".equals(comment.get("path"))),
        "the scan still reports the file");
  }

  @Test
  void anEmptyListSendsTheFilesAsBefore() {
    var requests = String.join("\n", requestsFor(SENT));

    assertFalse(requests.isEmpty());
    for (var value : credentials.values()) {
      assertTrue(requests.contains(value), "a bot with no list sends every value");
    }
    assertFalse(requests.contains(NOTE));
  }
}
