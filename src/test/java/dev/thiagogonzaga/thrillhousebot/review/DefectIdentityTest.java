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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** #961: a later finding replaces an earlier double-check item only when it is the same defect. */
class DefectIdentityTest {

  /** Replacement by a finding of the round being built that is set to post when rated for it. */
  private static boolean replacesWhenRatedForAThread(
      ReviewResponse.Finding finding, ReviewResponse.Finding prior) {
    return FollowUpAnalyzer.replaces(
        finding, prior, () -> Finding.fromAiResponse(finding).postsInline());
  }

  /** No thread is posted yet; a finding of the round being built gets one when rated for it. */
  private static final FollowUpAnalyzer.Threads RATED =
      new FollowUpAnalyzer.Threads(null, null, f -> Finding.fromAiResponse(f).postsInline());

  static final String DOC = "docs/CONFIG-SCALA.md";

  static final String MAIN = "scala/src/main/scala/port/Main.scala";

  /** ThrillhouseBot-test#176 round 1, a LOW double-check item on the doc table's row 9. */
  static final ReviewResponse.Finding POLL_INTERVAL =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("low")
          .file(DOC)
          .line(9)
          .title("POLL_INTERVAL documented without its unit (seconds)")
          .description(
              "The doc row reads \"POLL_INTERVAL | How often the carrier feed is polled | 30\" "
                  + "with no unit, while the definition in Config.scala is \"pollIntervalSeconds = "
                  + "env.get(\"POLL_INTERVAL\").map(_.toLong).getOrElse(30L)\" and its consumer is "
                  + "\"scheduleAtFixedRate(() => tracker.sync(), 0L, config.pollIntervalSeconds, "
                  + "TimeUnit.SECONDS)\" — the value is seconds. An operator who assumes "
                  + "milliseconds or another unit polls at the wrong rate; state the unit in the "
                  + "description.")
          .build();

  /** ThrillhouseBot-test#176 round 3, a MEDIUM double-check item about another key, row 8. */
  static final ReviewResponse.Finding TRACKED_PORTS =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("low")
          .file(DOC)
          .line(8)
          .title("TRACKED_PORTS doc example is space-separated but the code splits on commas")
          .description(
              "The configuration table documents the value with a space-separated example: "
                  + "\"| `TRACKED_PORTS` | UN/LOCODE port list to keep events for, e.g. `NLRTM "
                  + "SGSIN` | empty |\" (docs/CONFIG-SCALA.md line 8). The definition line that "
                  + "reads this key splits it on commas: \"trackedPorts = "
                  + "env.getOrElse(\"TRACKED_PORTS\", "
                  + "\"\").split(\",\").map(_.trim).filter(_.nonEmpty).toList\" "
                  + "(scala/src/main/scala/port/Config.scala, Config.fromEnv). An operator who "
                  + "copies the documented example verbatim sets a value containing no comma, so "
                  + "split(\",\") yields a single element \"NLRTM SGSIN\" and trackedPorts becomes "
                  + "List(\"NLRTM SGSIN\"). The consumer in Tracker.sync — "
                  + "\"ingest(page.items.filter(e => config.trackedPorts.contains(e.portCode)))\" — "
                  + "then never matches a real UN/LOCODE port code, and every carrier event is "
                  + "silently dropped with no error. The documentation states neither the "
                  + "separator nor that the example is wrong, and this plausible reading of the "
                  + "doc as written produces a configuration that keeps no events. The comma-split "
                  + "behavior is itself confirmed by the diff's own test \"config splits tracked "
                  + "ports on commas\" asserting Config.fromEnv(Map(\"TRACKED_PORTS\" -> \"NLRTM, "
                  + "SGSIN\")).trackedPorts == List(\"NLRTM\", \"SGSIN\"), while the doc's example uses "
                  + "a space.")
          .build();

  /** ThrillhouseBot-test#176 round 1, a LOW double-check item on Main.scala:46. */
  static final ReviewResponse.Finding SCHEMA =
      ReviewResponse.Finding.builder()
          .risk("low")
          .confidence("low")
          .file(MAIN)
          .line(46)
          .title("Verify the port_events schema is actually created")
          .description(
              "The handler at line 46 queries repo.findByContainer against a connection "
                  + "opened as \"DriverManager.getConnection(sys.env.getOrElse(\"DB_URL\", "
                  + "\"jdbc:h2:mem:port\"))\". Nothing in the shown diff creates the port_events "
                  + "table the query depends on, nor any rows, so the first GET "
                  + "/containers/{id}/events against the default in-memory database would fail "
                  + "with table-not-found unless a schema initializer exists elsewhere. The pom "
                  + "for this module was withheld from this review, so this may be settled there — "
                  + "please verify that a schema/seed initializer runs at startup (e.g. a "
                  + "Flyway/Liquibase step or a CREATE TABLE in the build's dependencies) before "
                  + "merging.")
          .build();

  /** ThrillhouseBot-test#176 round 3, the same defect posted inline as a MEDIUM, same line. */
  static final ReviewResponse.Finding EVENTS_TABLE =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("medium")
          .file(MAIN)
          .line(46)
          .title("GET /containers/{id}/events queries a table nothing in the service writes")
          .description(
              "Producer→consumer trace across the new files: the consumer gate is \"case "
                  + "(\"GET\", Some(\"events\")) => ... reply(ex, 200, repo.findByContainer(id, "
                  + "q).mkString(\"\\n\"))\" (Main.scala lines 44-46), which executes "
                  + "EventRepository.findByContainer's \"SELECT id, status FROM port_events WHERE "
                  + "container_id = '\" + containerId + \"' AND port_code = '\" + port + \"'\" "
                  + "(EventRepository.scala line 15). The only producer for port_events rows would "
                  + "have to be this same diff, and nothing in it writes any: the sole ingest "
                  + "paths — the POST /events handler \"reply(ex, 202, s\"accepted "
                  + "${tracker.ingest(lines.map(PortEvent.parse))}\")\" and Tracker.sync feeding "
                  + "Tracker.ingest — persist events only into the in-memory "
                  + "\"history(e.containerId) += e\" (Tracker.scala line 51), and the sole reference "
                  + "to the repository in the service is repo.findByContainer itself. Unless an "
                  + "out-of-repo system populates port_events, the endpoint deterministically "
                  + "returns an empty body for every container this service ingests, which "
                  + "contradicts the stated endpoint \"GET /containers/{id}/events\" in the PR "
                  + "description. Verify whether port_events is populated externally; otherwise "
                  + "persist on ingest or serve the events from the tracker's history.")
          .build();

  static final String STORE = "zig/src/store.zig";

  /** ThrillhouseBot-test#303, 2026-10-21: the missing-table defect as a double-check item. */
  static final ReviewResponse.Finding BUCKETS_ITEM =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("low")
          .file(STORE)
          .line(22)
          .title("saveBucket assumes a buckets table that nothing in this change creates")
          .description(
              "saveBucket executes `\"sqlite3 {s} \\\"INSERT INTO "
                  + "buckets(hive_id,start_ts,min_g,max_g,mean_g) VALUES "
                  + "('{s}',{d},{d:.1},{d:.1},{d:.1});\\\"\"` via `sh -c` (store.zig lines 25-31),"
                  + " but no added file initializes that schema: the Dockerfile only runs `apk "
                  + "add --no-cache sqlite`, no migration or CREATE TABLE step appears anywhere"
                  + " in the diff, and the configured default "
                  + "`BEEHIVE_DB_PATH=/data/beehive.db` points at a database path this PR also "
                  + "creates nothing at. On a fresh database the sqlite3 tool exits non-zero "
                  + "with \"no such table: buckets\", saveBucket returns error.SqliteFailed, and "
                  + "main.zig aborts on the first bucket. If the schema is provisioned outside "
                  + "this service, verify and document it; otherwise create the table (IF NOT "
                  + "EXISTS) before the inserts.")
          .build();

  /** ThrillhouseBot-test#303, 2026-11-12: the same defect posted as a thread (#1630). */
  static final ReviewResponse.Finding BUCKETS_THREAD =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("medium")
          .file(STORE)
          .line(27)
          .title("INSERT targets a buckets table nothing in this change creates")
          .description(
              "store.saveBucket runs the statement \"INSERT INTO "
                  + "buckets(hive_id,start_ts,min_g,max_g,mean_g) VALUES (...)\" through the "
                  + "sqlite3 CLI, but no file in this pull request creates that table. "
                  + "store.zig is the only code that touches the database, and main.zig goes "
                  + "straight from compact() to saveBucket (zig/src/main.zig lines 20-22) with "
                  + "no setup step. sqlite3 creates a missing database file but not a missing "
                  + "table, so even once the /data directory problem is addressed, the very "
                  + "first saveBucket call fails with \"no such table: buckets\" and main exits "
                  + "with an error before any bucket is stored. Verify whether a migration or "
                  + "external setup step creates the schema; if not, the INSERT needs a CREATE "
                  + "TABLE IF NOT EXISTS prefix.")
          .build();

  static final String BILLING = "src/billing/handlers.py";

  private static final String NO_OWNER_CHECK =
      " handler loads the invoice by id and goes on without checking that the caller owns the"
          + " account, so any signed-in user can act on another invoice.";

  /** Three handlers with one mistake: two items, and a thread that cites both to compare. */
  static final ReviewResponse.Finding CREDIT_NOTE =
      at(
          "medium",
          "low",
          BILLING,
          42,
          "Credit note never checks the caller owns the invoice",
          "The credit note" + NO_OWNER_CHECK);

  static final ReviewResponse.Finding LATE_FEE =
      at(
          "medium",
          "low",
          BILLING,
          64,
          "Late fee never checks the caller owns the invoice",
          "The late fee" + NO_OWNER_CHECK);

  static final ReviewResponse.Finding REFUND =
      at(
          "medium",
          "medium",
          BILLING,
          88,
          "Refund handler never checks the caller owns the invoice",
          "The refund"
              + NO_OWNER_CHECK
              + " The credit note handler has the same gap (handlers.py:40-46). So has the late fee"
              + " handler (handlers.py:62-68).");

  /** An item on one database, and a thread on another whose last sentence restates the item. */
  static final ReviewResponse.Finding PRIMARY =
      at(
          "medium",
          "low",
          "infra/rds.tf",
          33,
          "Database storage of the primary instance lacks encryption",
          "`storage_encrypted` is not set on the primary, so it defaults to false and "
              + "customer data is written to disk in clear text, and every replica inherits "
              + "that. Changing it later forces a new instance, so it is cheap now and "
              + "expensive after the first deploy.");

  static final ReviewResponse.Finding REPLICA =
      at(
          "medium",
          "medium",
          "infra/rds.tf",
          88,
          "Replica instance: database storage has encryption switched off",
          "`storage_encrypted` is not set on the replica, so it defaults to false and "
              + "the snapshots taken from it are readable by anyone with access to the backup "
              + "account. Changing it later forces a new instance. The primary (rds.tf:30-38) "
              + "does not set storage_encrypted either, so its disk and its snapshots are in "
              + "clear text too.");

  private static ReviewResponse.Finding at(
      String risk, String confidence, String file, int line, String title, String description) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file(file)
        .line(line)
        .title(title)
        .description(description)
        .build();
  }

  @Test
  void aFindingAboutAnotherKeyOnTheNextRowIsADifferentDefect() {
    // #955 replaced it because the descriptions share config-table vocabulary; the identifier
    // veto now keeps the tolerant predicate from pairing them too (#1319).
    assertFalse(FollowUpAnalyzer.isSameFinding(TRACKED_PORTS, POLL_INTERVAL));
    assertFalse(DefectIdentity.sameDefect(TRACKED_PORTS, POLL_INTERVAL));
    assertFalse(replacesWhenRatedForAThread(TRACKED_PORTS, POLL_INTERVAL));
  }

  @Test
  void theEventsTableFindingIsTheSchemaItemOnTheSameLine() {
    // What #955 missed it by: worded differently, the two overlap too little.
    assertFalse(FollowUpAnalyzer.isSameFinding(EVENTS_TABLE, SCHEMA), "precondition");
    assertTrue(DefectIdentity.sameDefect(EVENTS_TABLE, SCHEMA));
    assertTrue(replacesWhenRatedForAThread(EVENTS_TABLE, SCHEMA));
    assertFalse(
        replacesWhenRatedForAThread(SCHEMA, EVENTS_TABLE),
        "the LOW item says less than the MEDIUM finding and replaces nothing");
  }

  @Test
  void differentKeysWithAlikeTitlesOnAdjacentRowsAreNeverOneDefect() {
    var pollUnit =
        at(
            "low",
            "low",
            DOC,
            9,
            "`POLL_INTERVAL` doc row lacks its unit of measure",
            "The row omits it.");
    var freeDaysUnit =
        at(
            "medium",
            "low",
            DOC,
            10,
            "`FREE_DAYS` doc row lacks its unit of measure",
            "The row omits it.");
    assertTrue(
        FindingDeduplicator.titleSimilarity(pollUnit.title(), freeDaysUnit.title())
            >= FindingDeduplicator.TITLE_SIMILARITY_THRESHOLD,
        "precondition: the titles read alike");
    assertFalse(DefectIdentity.sameDefect(freeDaysUnit, pollUnit));

    var sameKey =
        at(
            "medium",
            "low",
            DOC,
            9,
            "POLL_INTERVAL doc row lacks its unit of measure",
            "The row omits it.");
    assertTrue(DefectIdentity.sameDefect(sameKey, pollUnit), "the same key, backticked or not");
  }

  @Test
  void contentOverlapAwayFromTheLineIsNotIdentity() {
    var reworded =
        at(
            "medium",
            "low",
            DOC,
            30,
            "Seconds unit undocumented for the polling interval",
            POLL_INTERVAL.description());
    assertTrue(FollowUpAnalyzer.isSameFinding(reworded, POLL_INTERVAL), "precondition");
    assertFalse(DefectIdentity.sameDefect(reworded, POLL_INTERVAL));
  }

  @Test
  void aSameLineFindingNeedsTwoSharedTitleWordsOrACommonIdentifier() {
    var prior = at("low", "low", MAIN, 46, "Possible null user before logging", "d");
    assertTrue(
        DefectIdentity.sameDefect(
            at("high", "high", MAIN, 46, "Null user dereferenced in the request logger", "x"),
            prior),
        "two shared title words on the same line, though the titles read apart");
    assertFalse(
        DefectIdentity.sameDefect(
            at("high", "high", MAIN, 46, "Unbounded retry loop around logging", "x"), prior),
        "one shared word is not the same defect");
    assertFalse(
        DefectIdentity.sameDefect(
            at("high", "high", MAIN, 47, "Null user dereferenced before logging", "x"),
            at("low", "low", MAIN, 46, "Possible user crash", "d")),
        "the shared-words arm needs the same line");
    assertFalse(
        DefectIdentity.sameDefect(
            at("high", "high", "other/Main.scala", 46, prior.title(), prior.description()), prior),
        "another file");
    assertFalse(
        DefectIdentity.sameDefect(
            at("high", "high", null, 46, prior.title(), prior.description()), prior),
        "no file");
    assertTrue(
        DefectIdentity.sameDefect(
            at("high", "high", MAIN, 46, "Rows never reach the table", "nothing writes events"),
            at("low", "low", MAIN, 46, "Is the `events` table created?", "d")),
        "the prior's identifier named by the later finding");
    assertTrue(
        DefectIdentity.sameDefect(
            at("high", "high", MAIN, 46, "Nothing writes `port_events`", "x"),
            at("low", "low", MAIN, 46, "Is the schema created?", "the port_events table")),
        "the later finding's identifier named by the prior");
  }

  @Test
  void anIdentifierInsideALongerWordIsNotNamed() {
    assertFalse(
        DefectIdentity.sameDefect(
            at("high", "high", MAIN, 46, "New retry loop added", "It prevents a crash."),
            at("low", "low", MAIN, 46, "Is the `events` table created?", "d")),
        "\"prevents\" does not name `events`");
    assertTrue(DefectIdentity.namesWhole("the events table", "events"));
    assertTrue(DefectIdentity.namesWhole("events", "events"));
    assertTrue(DefectIdentity.namesWhole("prevents (events)", "events"), "a later whole match");
    assertFalse(DefectIdentity.namesWhole("eventsource", "events"));
    assertFalse(DefectIdentity.namesWhole("port_events", "events"), "underscore continues a word");
    assertTrue(DefectIdentity.namesWhole("call x.user.name()s", "user.name()"));
    assertTrue(DefectIdentity.namesWhole("(a)", "(a)"));
    assertFalse(DefectIdentity.namesWhole("no match", "events"));
  }

  @Test
  void identifiersAreBacktickedSnakeOrCamelNames() {
    assertEquals(
        Set.of("tracked_ports", "port_events", "findbycontainer", "x y"),
        DefectIdentity.identifiers(
            "TRACKED_PORTS and port_events read by findByContainer with `x y`"));
    assertTrue(DefectIdentity.identifiers(null).isEmpty());
    assertTrue(DefectIdentity.identifiers("GET /containers/{id}/events queries a table").isEmpty());
    assertTrue(DefectIdentity.identifiers("an empty `` span").isEmpty());
    assertTrue(DefectIdentity.identifiers("a blank `   ` span").isEmpty());
  }

  /**
   * The single alternation {@link DefectIdentity#identifiers} read titles with before it was split
   * into one pattern per shape: the reference the split scan must agree with.
   */
  private static final Pattern ORIGINAL_IDENTIFIER =
      Pattern.compile(
          "`([^`\\n]{1,120})`"
              + "|\\b([A-Za-z][A-Za-z0-9]{0,63}(?:_[A-Za-z0-9]{1,64}){1,16})\\b"
              + "|\\b([a-z][a-z0-9]{0,63}(?:[A-Z][a-z0-9]{0,63}){1,16})\\b");

  private static Set<String> originalIdentifiers(String title) {
    var names = new HashSet<String>();
    var matcher = ORIGINAL_IDENTIFIER.matcher(title);
    while (matcher.find()) {
      for (var group = 1; group <= matcher.groupCount(); group++) {
        var name = matcher.group(group);
        if (name != null && !name.isBlank()) {
          names.add(name.strip().toLowerCase(Locale.ROOT));
        }
      }
    }
    return names;
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "TRACKED_PORTS and port_events read by findByContainer with `x y`",
        "`foo_bar` then fooBar",
        "foo_bar`baz`qux",
        "fooBar_baz is one name",
        "a`b_c`d and x_y`z` and aB`c`",
        "`fooBar` `` `a` `unclosed fooBar",
        "snake_x_y_z_1_2 and camelCaseNameHere",
        "aBcDeFgHiJkLmNoPqRsTuVwXyZaBcDeFgHiJ is past the hump bound",
        "a_b_c_d_e_f_g_h_i_j_k_l_m_n_o_p_q_r is past the segment bound",
        "x1_ _y 1_a a_ _ __ a__b",
        "`multi\nline` is not a span",
      })
  void identifiersMatchTheSingleAlternation(String title) {
    assertEquals(originalIdentifiers(title), DefectIdentity.identifiers(title), title);
  }

  @Test
  void identifiersMatchTheSingleAlternationOnGeneratedTitles() {
    String[] parts = {
      "a", "b", "Ab", "fooBar", "x_y", "X_Y", "_", "`", "``", "1", " ", "\n", "-", ".", "aB", "zz_",
      "Q", "qQ", "(", "é"
    };
    var random = new Random(42);
    for (var n = 0; n < 20_000; n++) {
      var title = new StringBuilder();
      for (var k = random.nextInt(14); k > 0; k--) {
        title.append(parts[random.nextInt(parts.length)]);
      }
      var text = title.toString();
      assertEquals(originalIdentifiers(text), DefectIdentity.identifiers(text), text);
    }
  }

  @Test
  void identifiersOfALongTitleAreFoundInOnePass() {
    var title = "aB_c `x` dE ".repeat(20_000);
    var names =
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> DefectIdentity.identifiers(title));
    assertEquals(originalIdentifiers(title), names);
  }

  @Test
  void namesDifferentIdentifiersOnlyWhenBothNameSomeAndNoneMatch() {
    assertTrue(DefectIdentity.namesDifferentIdentifiers("POLL_INTERVAL unit", "TRACKED_PORTS sep"));
    assertFalse(DefectIdentity.namesDifferentIdentifiers("POLL_INTERVAL unit", "No unit given"));
    assertFalse(DefectIdentity.namesDifferentIdentifiers("Missing unit", "POLL_INTERVAL unit"));
    assertFalse(
        DefectIdentity.namesDifferentIdentifiers(
            "POLL_INTERVAL unit", "`poll_interval_seconds` is seconds"),
        "one name containing the other is the same name");
    assertFalse(
        DefectIdentity.namesDifferentIdentifiers(
            "`poll_interval_seconds` is seconds", "POLL_INTERVAL unit"));
  }

  @Test
  void theOpenThreadGuardKeepsARestatementAboutAnotherKey() {
    var pollThread = at("low", "high", DOC, 9, POLL_INTERVAL.title(), POLL_INTERVAL.description());
    var freeDays =
        at(
            "low",
            "high",
            DOC,
            9,
            "FREE_DAYS documented without its unit (days)",
            POLL_INTERVAL.description());
    assertFalse(FollowUpAnalyzer.isSameFinding(freeDays, pollThread), "another key (#1319)");
    assertFalse(FollowUpAnalyzer.duplicatesOpenThread(freeDays, pollThread));
  }

  @Test
  void aDoubleCheckBulletAboutAnotherKeyIsNotTheSameIssueAsAnInlineFinding() {
    var bullet = Finding.fromAiResponse(POLL_INTERVAL);
    var inline =
        Finding.fromAiResponse(
            at(
                "medium",
                "high",
                DOC,
                8,
                "TRACKED_PORTS documented without its unit (seconds)",
                POLL_INTERVAL.description()));
    assertEquals(Optional.empty(), SummarySurfaceDeduplicator.restatedBy(bullet, List.of(inline)));
  }

  // #956, #972, #964: ThrillhouseBot-test's titles, verbatim. Each pair is asked of sameDefect and
  // of the summary's "Same issue as" pairing, which must agree.

  private static void assertPaired(ReviewResponse.Finding later, ReviewResponse.Finding item) {
    assertTrue(DefectIdentity.sameDefect(later, item), later.title());
    assertTrue(DefectIdentity.sameDefect(item, later), "symmetric: " + later.title());
    assertEquals(
        Optional.of(Finding.fromAiResponse(later)),
        SummarySurfaceDeduplicator.restatedBy(
            Finding.fromAiResponse(item), List.of(Finding.fromAiResponse(later))));
  }

  private static void assertApart(ReviewResponse.Finding later, ReviewResponse.Finding item) {
    assertFalse(DefectIdentity.sameDefect(later, item), later.title());
    assertFalse(DefectIdentity.sameDefect(item, later), "symmetric: " + later.title());
    assertEquals(
        Optional.empty(),
        SummarySurfaceDeduplicator.restatedBy(
            Finding.fromAiResponse(item), List.of(Finding.fromAiResponse(later))));
    assertFalse(replacesWhenRatedForAThread(later, item));
  }

  /**
   * {@code thread} takes {@code item}'s place, because one cites the lines of the other (#1630),
   * and that is all: they are no {@link DefectIdentity#sameDefect}, on which the other callers drop
   * a finding, and a copy that is only listed replaces nothing.
   */
  private static void assertOnlyAThreadReplaces(
      ReviewResponse.Finding thread, ReviewResponse.Finding item) {
    assertTrue(FollowUpAnalyzer.replaces(thread, item, () -> true), thread.title());
    assertTrue(FollowUpAnalyzer.replaces(item, thread, () -> true), "symmetric: " + thread.title());
    assertFalse(FollowUpAnalyzer.replaces(thread, item, () -> false));
    assertFalse(DefectIdentity.sameDefect(thread, item));
    assertFalse(DefectIdentity.sameDefect(item, thread));
  }

  /** Two findings to every caller: neither replaces the other, nor is dropped as its repeat. */
  private static void assertTwoFindings(ReviewResponse.Finding a, ReviewResponse.Finding b) {
    assertApart(a, b);
    assertFalse(FollowUpAnalyzer.replaces(a, b, () -> true), a.title());
    assertFalse(FollowUpAnalyzer.replaces(b, a, () -> true), b.title());
    assertFalse(FollowUpAnalyzer.duplicatesOpenThread(a, b));
    assertFalse(FollowUpAnalyzer.duplicatesOpenThread(b, a));
  }

  /** ThrillhouseBot-test#151: the same missing key restated on its paired code file (#956). */
  @Test
  void aKeyRestatedOnItsPairedCodeFileIsTheSameDefect() {
    var docItem =
        at(
            "low",
            "low",
            "docs/CONFIG-GO.md",
            7,
            "FUELRECON_DATABASE_URL is read by the service but absent from the config table",
            "d");
    var codeItem =
        at(
            "medium",
            "low",
            "go/config.go",
            40,
            "FUELRECON_DATABASE_URL is read by the code but absent from the configuration"
                + " documentation",
            "d");

    assertPaired(codeItem, docItem);
    assertTrue(replacesWhenRatedForAThread(codeItem, docItem));
  }

  /**
   * ThrillhouseBot-test#219: one key, two defects (a blank documented default, a parsed value
   * nothing enforces). The key alone does not pair them, nor does a key the other finding names
   * only in its description.
   */
  @Test
  void aSharedKeyAloneIsNotTheSameDefect() {
    var docItem =
        at(
            "low",
            "low",
            "docs/CONFIG-RUST.md",
            10,
            "COLDCHAIN_MAX_BATCH documentation leaves the default blank and the type unstated",
            "d");
    var enforced =
        at(
            "medium",
            "high",
            "rust/src/config.rs",
            24,
            "COLDCHAIN_MAX_BATCH is parsed into Config but never enforced anywhere",
            "d");
    assertApart(enforced, docItem);

    var mentionsTheKey =
        at(
            "medium",
            "high",
            "rust/src/batch.rs",
            7,
            "Batch writer ignores the configured limit and the documented default",
            "The writer never reads COLDCHAIN_MAX_BATCH, so the documented default is not applied.");
    assertApart(mentionsTheKey, docItem);
  }

  /**
   * #1634, ThrillhouseBot-test#306: one key, a wrong default in the docs and a value nothing
   * applies. Beside the key both titles only say "documented", which says where the key appears and
   * not what is wrong with it. The new finding's own description was never logged: the one here is
   * the issue's account of it.
   */
  @Test
  void aWrongDocumentedDefaultIsNotTheSameKeyNeverApplied() {
    var neverApplied =
        at(
            "medium",
            "high",
            "rust/src/main.rs",
            29,
            "RAIL_ZONES and RAIL_API_TOKEN are parsed and documented but never applied",
            "docs/CONFIG-RUST.md line 7 says RAIL_ZONES lists 'Track zones the ingester"
                + " accepts readings for', and config.rs lines 17-19 parse it into cfg.zones."
                + " But main.rs line 29 constructs the ingester with 'Ingester::new(sink, "
                + "history, cfg.threshold_c, 300)' — zones is dropped; ingest_batch calls "
                + "history_for with the reading's own zone (rust/src/ingester.rs line 58) and"
                + " filters by nothing, so readings from any zone produce alerts exactly as "
                + "before the key existed. Likewise cfg.api_token (config.rs line 22) is "
                + "never read by any consumer in the PR — the registry polling in main.rs "
                + "uses InMemoryApi with no token, and the webhook takes no token. An "
                + "operator who sets either key sees no behavior change.");
    var wrongDefault =
        at(
            "low",
            "low",
            "docs/CONFIG-RUST.md",
            10,
            "RAIL_API_TOKEN documented default is 'none' but the code falls back to a "
                + "built-in token",
            "The doc row says the default is `none`, while rust/src/config.rs reads "
                + "get(\"RAIL_API_TOKEN\").unwrap_or_else(|| API_TOKEN.to_string()), so the "
                + "code falls back to a built-in constant.");

    assertApart(wrongDefault, neverApplied);
    assertApart(neverApplied, wrongDefault);
    // The titles decide it, whatever the descriptions say.
    assertApart(
        at("low", "low", wrongDefault.file(), 10, wrongDefault.title(), "d"),
        at("medium", "high", neverApplied.file(), 29, neverApplied.title(), "d"));
  }

  /** ThrillhouseBot-test#159, posted titles: the same two defects of another key (#1634). */
  @Test
  void aBlankDocumentedDefaultIsNotTheSameKeyNeverEnforced() {
    assertApart(
        at(
            "medium",
            "high",
            "rust/src/config.rs",
            27,
            "COLDCHAIN_MAX_BATCH is parsed and documented but never enforced, contradicting the"
                + " acceptance criterion",
            "d"),
        at(
            "low",
            "low",
            "docs/CONFIG-RUST.md",
            10,
            "COLDCHAIN_MAX_BATCH documented with an empty Default column while the code defaults to"
                + " 1000",
            "d"));
  }

  /** A description that names nothing, in the two findings of a pair whose titles are compared. */
  private static final String ENGLISH_TEXT =
      "This is new in the change, and an operator has to look at the code to find it.";

  /** A word that says where a key appears is no shared claim, in any of the forms it is written. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "HOLD_TTL is parsed but never applied|HOLD_TTL parsed as an int crashes on '30s'",
        "HOLD_TTL docs omit the unit|HOLD_TTL docs list a retired option",
        "HOLD_TTL documentation omits the unit|HOLD_TTL is absent from the documentation index",
        "HOLD_TTL is defined twice|HOLD_TTL defines a limit nothing enforces",
        "HOLD_TTL is documented in hours|HOLD_TTL is not documented for operators",
        "HOLD_TTL README row has the wrong default|HOLD_TTL is in the README but never applied",
        "HOLD_TTL is read as seconds, the table says minutes|HOLD_TTL is read but never applied",
        "HOLD_TTL has no upper bound and is documented as seconds|HOLD_TTL is not documented",
        "HOLD_TTL is never applied as documented|HOLD_TTL is not documented",
        "HOLD_TTL has no upper bound, documented as seconds|HOLD_TTL is not documented",
        "HOLD_TTL has no upper bound but is documented|HOLD_TTL is not documented",
        "HOLD_TTL has no upper bound while the docs name one|HOLD_TTL is not documented",
        "HOLD_TTL is not enforced. The docs promise it|HOLD_TTL is not documented",
        "HOLD_TTL is not enforced: the docs promise it|HOLD_TTL is not documented",
        "HOLD_TTL is not enforced; the docs promise it|HOLD_TTL is not documented",
        "HOLD_TTL (no upper bound) is documented as seconds|HOLD_TTL is not documented",
        "HOLD_TTL is never enforced although it is documented|HOLD_TTL is not documented",
        "HOLD_TTL is never enforced even though it is documented|HOLD_TTL is not documented",
        "HOLD_TTL is never enforced - documented in README|HOLD_TTL is not documented",
        "HOLD_TTL is never enforced – documented in README|HOLD_TTL is not documented",
        "LOGD_MAX_FILE_SIZE never enforced; no rotation despite docs"
            + "|LOGD_MAX_FILE_SIZE unit is not documented",
        "METER_ALLOWED_ZONES is never applied despite being documented"
            + "|METER_ALLOWED_ZONES list separator not documented",
        "METER_ALLOWED_ZONES is never applied (documented in README)"
            + "|METER_ALLOWED_ZONES list separator not documented",
        "METER_ALLOWED_ZONES is never applied — documented in README"
            + "|METER_ALLOWED_ZONES list separator not documented",
        "RAIL_API_TOKEN is never applied despite being documented"
            + "|RAIL_API_TOKEN does not use the documented default 'none'",
        "README does not mention HOLD_TTL|HOLD_TTL is not documented",
        "HOLD_TTL Is Never Applied But Documented|HOLD_TTL Is Not Documented",
      })
  void aWordSayingWhereAKeyAppearsIsNoSharedClaim(String title, String other) {
    assertApart(
        at("medium", "low", "docs/CONFIG.md", 8, title, ENGLISH_TEXT),
        at("low", "low", "src/config.rs", 24, other, ENGLISH_TEXT));
  }

  /**
   * The same words are the claim where both titles deny them, anywhere after a negator in one
   * clause, and every word for the docs is one word there. The first pair is
   * ThrillhouseBot-test#69's, posted on the image and on the code: "read" is all its two titles
   * share beside the key.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "ROTATION_TRUST_STORE is set and documented but no code ever reads it"
            + "|ROTATION_TRUST_STORE is never read; mounted internal CA trust store is not"
            + " configured",
        "HOLD_TTL is not documented|HOLD_TTL was never documented for operators",
        "HOLD_TTL is undocumented|Operators cannot find HOLD_TTL, an undocumented limit",
        "HOLD_TTL is undocumented|HOLD_TTL is not documented",
        "HOLD_TTL is not documented|New setting HOLD_TTL has no documentation",
        "HOLD_TTL is not documented|HOLD_TTL has no docs",
        "HOLD_TTL is not documented|HOLD_TTL is not in the README",
        "HOLD_TTL is not in the docs|HOLD_TTL is not mentioned in the docs",
        "HOLD_TTL is not yet documented|HOLD_TTL is not documented",
        "HOLD_TTL is documented but never parsed|No code parses HOLD_TTL",
        "HOLD_TTL is documented but no code ever parses it|HOLD_TTL is never parsed",
        "HOLD_TTL is used but never defined|No file defines HOLD_TTL",
      })
  void aWordBothTitlesDenyOfAKeyIsAClaim(String title, String other) {
    assertPaired(
        at("medium", "low", "Dockerfile", 15, title, ENGLISH_TEXT),
        at("medium", "low", "src/config.rs", 24, other, ENGLISH_TEXT));
  }

  /**
   * ThrillhouseBot-test#304, posted titles: two defects of one key that still pair, as before
   * #1634. This is a known limit and not the answer wanted: "applied" is denied by one title and
   * said by the other, and a rule against that also parted "Missing timeout on `fetchUser`" from
   * "`fetchUser` has no timeout".
   */
  @Test
  void theDefaultTheCodeAppliesAndTheKeyNeverApplied() {
    assertPaired(
        at(
            "low",
            "high",
            "docs/CONFIG-GO.md",
            10,
            "FERRY_MAX_QUEUE documentation omits the value type and default the code applies",
            "d"),
        at(
            "medium",
            "high",
            "go/config.go",
            42,
            "FERRY_MAX_QUEUE is parsed into MaxQueue but never applied anywhere",
            "d"));
  }

  /** What one title calls missing and the other denies is one claim, whichever way it is put. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "Missing timeout on `fetchUser`|`fetchUser` has no timeout",
        "HOLD_TTL is missing validation|HOLD_TTL has no validation",
        "HOLD_TTL lacks a default|HOLD_TTL has no default",
        "Missing index on `orders_by_day`|No index for `orders_by_day`",
      })
  void aMissingThingAndNoSuchThingAreOneDefect(String title, String other) {
    assertPaired(
        at("medium", "low", "src/client.js", 30, title, "d"),
        at("medium", "low", "src/client.js", 52, other, "d"));

    var description =
        "The review of this change found that nothing guards the call, so a stalled upstream"
            + " server blocks the request thread until the whole pool is exhausted.";
    var prior = at("medium", "high", "src/client.js", 30, title, description);
    var later = at("medium", "high", "src/client.js", 52, other, description);
    assertTrue(FollowUpAnalyzer.isRepeat(later, prior));
    assertTrue(FollowUpAnalyzer.isRepeat(prior, later));
  }

  private static final String README_GAP =
      "A tabela de configuração do README lista as outras chaves, mas esta não está lá, e quem"
          + " opera o serviço não descobre que ela existe.";

  private static final String PLAIN_TEXT =
      "O valor é gravado em texto puro quando a aplicação sobe, e pode ser lido por qualquer"
          + " pessoa que tenha acesso ao agregador, pois não há filtro.";

  /**
   * Portuguese findings are compared as before #1634: "não" is no negator here and "no" ("in the")
   * reads as one, so the location words would tell nothing.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "HOLD_TTL não está no README|HOLD_TTL ausente do README",
        "HOLD_TTL não aparece no README|README não menciona HOLD_TTL",
        "HOLD_TTL não é mencionado no README|HOLD_TTL falta na tabela do README",
        "HOLD_TTL falta nos docs|README não cita HOLD_TTL",
        "HOLD_TTL sem limite no read|Read de HOLD_TTL trava para sempre",
        "HOLD_TTL falta no deploy|Deploy sem HOLD_TTL",
      })
  void aPortuguesePairSharesItsWordsAsWritten(String title, String other) {
    assertPaired(
        at("medium", "low", "docs/CONFIG.md", 9, title, README_GAP),
        at("medium", "low", "src/config.rs", 24, other, README_GAP));
    // The two are read together: one description is enough, whichever finding it belongs to.
    assertPaired(
        at("medium", "low", "docs/CONFIG.md", 9, title, README_GAP),
        at("medium", "low", "src/config.rs", 24, other, null));
    assertPaired(
        at("medium", "low", "docs/CONFIG.md", 9, title, null),
        at("medium", "low", "src/config.rs", 24, other, README_GAP));
  }

  /** Portuguese too short to be told is not English either, and is compared as before #1634. */
  @Test
  void aShortPortuguesePairIsNotReadAsEnglish() {
    var item =
        at(
            "medium",
            "low",
            "docs/CONFIG.md",
            9,
            "HOLD_TTL falta no README",
            "A tabela de configuração do README omite HOLD_TTL, lida em config.rs. Operadores ficam"
                + " sem saber da opção.");
    var thread =
        at(
            "medium",
            "high",
            "docs/CONFIG.md",
            24,
            "HOLD_TTL ausente da tabela do README",
            "O README omite HOLD_TTL na tabela de configuração. Inclua uma linha com o nome, o"
                + " valor padrão e a unidade.");

    assertPaired(thread, item);
    assertTrue(replacesWhenRatedForAThread(thread, item));
  }

  /** The note the bot adds to an unscreened finding is English whatever the finding is in. */
  @Test
  void theUnverifiedNoteDoesNotMakeAPortuguesePairEnglish() {
    assertPaired(
        at(
            "medium",
            "low",
            "docs/CONFIG.md",
            9,
            "HOLD_TTL não está no README",
            README_GAP + FindingVerificationService.UNVERIFIED_NOTE),
        at(
            "medium",
            "low",
            "src/config.rs",
            24,
            "HOLD_TTL ausente do README",
            README_GAP + FindingVerificationService.UNVERIFIED_NOTE));
  }

  /** Beside a citation a key's own words count too, as before #1634. */
  @Test
  void aPortugueseCitationPairsOnTheWordsOfTheKey() {
    assertPaired(
        at(
            "medium",
            "low",
            "docs/CONFIG.md",
            9,
            "HIVE_IDS nunca é usado",
            "O valor lido em config.rs:24 não chega a HIVE_IDS quando a coleta começa."),
        at("medium", "low", "src/config.rs", 24, "Valor de HIVE_IDS é ignorado", PLAIN_TEXT));
  }

  /** "No log" and "no Dockerfile" say where a token is, and deny nothing. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "Log de inicialização inclui API_TOKEN|API_TOKEN exposto no log",
        "API_TOKEN fixo no Dockerfile|Dockerfile grava API_TOKEN na imagem",
      })
  void aPortugueseNoBeforeASharedWordDeniesNothing(String title, String other) {
    var item = at("medium", "low", "src/config.py", 20, title, PLAIN_TEXT);
    var thread = at("medium", "high", "src/app.py", 60, other, PLAIN_TEXT);

    assertPaired(thread, item);
    assertTrue(replacesWhenRatedForAThread(thread, item));
    assertPaired(
        at("medium", "high", "src/app.py", 60, other, null),
        at("medium", "low", "src/config.py", 20, title, null));
  }

  /**
   * A gap reworded further down one file under the same description is still its repeat (#1634).
   */
  @Test
  void anUndocumentedKeyRaisedAgainFurtherDownIsARepeat() {
    var description =
        "The new HOLD_TTL setting controls how many seconds a hold lives before the sweeper"
            + " releases it, and the configuration table lists every other key except this one, so"
            + " operators cannot find it.";
    assertTrue(
        FollowUpAnalyzer.isRepeat(
            at("medium", "high", "docs/CONFIG.md", 30, "HOLD_TTL is not documented", description),
            at("medium", "high", "docs/CONFIG.md", 9, "HOLD_TTL is undocumented", description)));
  }

  /** A location word that is part of the name both titles give is the name, denied or not. */
  @Test
  void aLocationWordInsideTheSharedNameIsNoClaim() {
    assertApart(
        at("medium", "low", "docs/API.md", 9, "Nothing retries `read` on a timeout", "d"),
        at("medium", "low", "src/client.rs", 24, "No caller closes the stream `read` opens", "d"));
  }

  /**
   * ThrillhouseBot-test#303's missing-table thread and the double-check item five lines above it,
   * with the texts the bot posted. The item cites "store.zig lines 25-31" in a sentence about
   * saveBucket, and each description names what only the other title says (#1630).
   */
  @Test
  void theBucketsTableItemAndTheThreadFiveLinesBelowIt() {
    assertOnlyAThreadReplaces(BUCKETS_THREAD, BUCKETS_ITEM);
  }

  /** The thread takes the item out, in the round that raises it and in every one after (#1630). */
  @Test
  void theBucketsTableThreadReplacesTheItem() {
    var itemRound = ReviewResponse.builder().findings(List.of(BUCKETS_ITEM)).build();
    var threadRound = ReviewResponse.builder().findings(List.of(BUCKETS_THREAD)).build();
    var rounds = List.of(threadRound, itemRound);
    var bot = BotIdentity.from(List.of("thrillhousebot[bot]"));
    var comment =
        GitHubReviewClient.PullRequestComment.builder(4_556_536_694L)
            .path(STORE)
            .body(
                "**🟡 MEDIUM — "
                    + BUCKETS_THREAD.title()
                    + "**\n\n"
                    + BUCKETS_THREAD.description()
                    + "\n\n"
                    + SuggestionFormatter.findingMarker(1))
            .user(new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]"))
            .build();

    assertEquals(
        Set.of(BUCKETS_ITEM),
        FollowUpAnalyzer.replacedPriors(List.of(itemRound), List.of(BUCKETS_THREAD), RATED));
    assertEquals(
        Set.of(BUCKETS_ITEM),
        FollowUpAnalyzer.replacedPriors(
            rounds, List.of(), new FollowUpAnalyzer.Threads(List.of(comment), bot, f -> false)));
    assertEquals(
        Set.of(),
        FollowUpAnalyzer.replacedPriors(rounds, List.of(), RATED),
        "GitHub refused the thread, so the item is listed again");
    assertEquals(
        Set.of(),
        FollowUpAnalyzer.replacedPriors(
            List.of(
                ReviewResponse.builder().findings(List.of(BUCKETS_THREAD, BUCKETS_ITEM)).build()),
            List.of(),
            new FollowUpAnalyzer.Threads(List.of(comment), bot, f -> false)),
        "raised in one round, both stay listed");
  }

  private static final String HANDLER = "go/handler.go";

  /** ThrillhouseBot-test#292: the lane filter's item, first listed on 2026-11-12. */
  private static final ReviewResponse.Finding LANE_ITEM =
      at(
          "low",
          "low",
          HANDLER,
          16,
          "Lane filter that fails sanitization silently widens to all lanes",
          "sanitizeLane rejects a value by returning \"\" — `if "
              + "!laneIDPattern.MatchString(id) { return \"\" }` — and handleBookings treats "
              + "\"\" as no filter: `if lane == \"\" || l == lane`. A query param that is "
              + "present but the wrong shape therefore returns every lane's bookings, "
              + "indistinguishable from an unfiltered lookup. Inputs not in the diff that reach "
              + "this: `lane=a1` (lowercase — the pattern `^[A-Z][0-9]{1,2}$` is "
              + "case-sensitive, so \"a1\" fails and the wildcard branch runs), `lane=A1 ` "
              + "(trailing space, fails and widens), while `lane=A1'` is silently accepted "
              + "after the strip at `id = strings.NewReplacer(\"'\", \"\", \"\\\"\", \"\", "
              + "\";\", \"\").Replace(id)`. Whether a lane value can legitimately reach this "
              + "handler in a non-uppercase form depends on the gateway, which is not visible "
              + "here — verify what the gateway passes through (and whether a rejected filter "
              + "should 400 rather than widen) before treating wildcard-on-reject as intended.");

  /** ThrillhouseBot-test#292's thread on the same defect, 41 lines down where it is called. */
  private static final ReviewResponse.Finding LANE_THREAD =
      at(
          "medium",
          "medium",
          HANDLER,
          57,
          "Malformed lane query value silently widens the bookings filter to all lanes",
          "sanitizeLane turns any value that fails the lane pattern into an empty string, "
              + "and the consumer then treats empty as 'no filter': go/handler.go:57 reads "
              + "`lane := sanitizeLane(r.URL.Query().Get(\"lane\"))` and sanitizeLane "
              + "(go/handler.go:14-20) returns \"\" whenever `!laneIDPattern.MatchString(id)`; "
              + "the scan loop in go/handler.go:57 then branches on <code>if lane &#61;&#61; "
              + "&#34;&#34; &#124;&#124; l &#61;&#61; lane &#123;</code>. Inputs not in the "
              + "diff that belong to this rule's domain, since lane is a client-authored query "
              + "parameter: `?lane=a1` (lowercase fails ^[A-Z][0-9]{1,2}$), `?lane=A111` (too "
              + "many digits), and `?lane=%3Bdelete` (all characters stripped, then fails the "
              + "regex). In every one of these cases the caller asked to filter to a specific "
              + "lane and instead receives the plate's bookings across EVERY lane and sailing, "
              + "with no error and no indication the filter was dropped — the filter silently "
              + "broadens to the inverse of what was requested. Suggest rejecting a "
              + "present-but-invalid lane with 400 so a bad value cannot silently widen the "
              + "result set.");

  /** #1630's second pair: the thread cites the function the item is in, 41 lines up. */
  @Test
  void theLaneFilterItemAndTheThreadOnItsCaller() {
    assertOnlyAThreadReplaces(LANE_THREAD, LANE_ITEM);
  }

  /**
   * ThrillhouseBot-test#292's third item names another cause, a pattern that is too narrow, and
   * quotes the same line of code as the other two. So a line both descriptions quote is no rule
   * here (#1630). This copy cites the lines of the item on 16 as well: the titles still share too
   * little.
   */
  @Test
  void aThirdItemQuotingTheSameLineWithAnotherCauseStaysApart() {
    var pattern =
        at(
            "low",
            "low",
            HANDLER,
            12,
            "Lane-filter regex only admits uppercase letter-digit IDs; any other lane silently"
                + " disables the filter",
            "The new decision rule makes sanitizeLane (go/handler.go:14-20) return \"\" for any "
                + "lane value that is not exactly one uppercase letter followed by one or two "
                + "digits, and the handler then treats that empty value as \"no filter\": `if lane "
                + "== \"\" || l == lane` (go/handler.go:71) returns every booking. Lane IDs are set "
                + "by operators through FERRY_LANE_IDS, which accepts arbitrary comma-separated "
                + "values. A query for such a lane comes back unfiltered instead of returning a 400 "
                + "or an empty result.");
    assertTwoFindings(LANE_THREAD, pattern);
    assertTwoFindings(LANE_ITEM, pattern);
  }

  /**
   * ThrillhouseBot-test#304: one description cites the lines the other finding is on and the titles
   * share a run of three words, all of them the key's own. Two defects of one setting.
   */
  @Test
  void aCitedRangeUnderTitlesThatShareOnlyAKeysWordsPairsNothing() {
    var neverApplied =
        at(
            "medium",
            "high",
            "go/config.go",
            42,
            "FERRY_MAX_QUEUE is parsed into MaxQueue but never applied anywhere",
            "LoadConfig reads the key at lines 40-42, but MaxQueue is never referenced again: the"
                + " allocation path accepts any request body with no per-sailing queue limit check,"
                + " and no handler returns 413.");
    var ignored =
        at(
            "medium",
            "high",
            "go/config.go",
            33,
            "Invalid FERRY_HOLD_TTL and FERRY_MAX_QUEUE values are silently ignored",
            "LoadConfig swallows parse failures for both numeric variables: the conversion error of"
                + " FERRY_HOLD_TTL (go/config.go:33-34) leaves the default, and the same shape"
                + " appears for FERRY_MAX_QUEUE (go/config.go:41-42). An invalid value produces no"
                + " error and no log line.");
    assertTwoFindings(neverApplied, ignored);
  }

  /**
   * The same mistake in two places, or two mistakes in one, where the later finding cites the other
   * place to compare it. The titles share most of their words and the descriptions agree, so only
   * whether the citing sentence states the defect of its own subject tells them apart.
   */
  static Stream<Arguments> findingsThatCiteAnotherPlaceToCompareIt() {
    return Stream.of(
        // The sentence that compares says what is wrong at the other place and nothing of its own.
        Arguments.of(REPLICA, PRIMARY),
        Arguments.of(
            at(
                "medium",
                "medium",
                "app/exports.py",
                140,
                "Formula characters in customer names reach the invoice export",
                "The invoice writer passes `customer.name` to the cell as it is, so a "
                    + "customer who calls himself `=HYPERLINK(...)` runs a formula on the "
                    + "accountant's machine when the file is opened. The ticket export in "
                    + "app/exports.py:80-88 writes the customer name to the cell without escaping "
                    + "it either, so a name that is a formula runs there too. Prefix such values "
                    + "with an apostrophe in one shared helper."),
            at(
                "medium",
                "low",
                "app/exports.py",
                84,
                "Ticket export passes customer names with formula characters",
                "The ticket writer passes `customer.name` to the cell as it is, so a customer "
                    + "who calls himself `=HYPERLINK(...)` runs a formula on the support agent's "
                    + "machine when the file is opened. Support agents open these files daily. "
                    + "Prefix such values with an apostrophe before they reach the writer, as an "
                    + "invoice would need as well.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "src/api/users.kt",
                128,
                "Client page size reaches the search query with no bound",
                "`size` goes from the query string to `LIMIT` with no upper bound, so "
                    + "`?size=1000000` loads a million users with their roles into memory and takes "
                    + "the pod down; an export of that size does the same. Clamp it to 100, and "
                    + "return 400 for zero and negative values."),
            at(
                "medium",
                "low",
                "src/api/users.kt",
                88,
                "Export query takes client page size without a bound",
                "`size` goes from the query string to `LIMIT` with no upper bound, so one "
                    + "request streams the whole users table and the read transaction stays open "
                    + "for minutes. The search endpoint (users.kt:120-128) puts the size from the "
                    + "query string into `LIMIT` with no upper bound as well, and loads the users "
                    + "into memory. Clamp both.")),
        // The sentence that compares names a noun of the finding's own title: "handler", "route",
        // "section", "row", "stage" and "endpoint".
        Arguments.of(REFUND, CREDIT_NOTE),
        Arguments.of(REFUND, LATE_FEE),
        Arguments.of(
            at(
                "medium",
                "medium",
                "src/routes.ts",
                140,
                "DELETE route on projects skips the membership check",
                "The handler looks up the project and goes on without asking whether the "
                    + "session user is a member, so a guest can remove a project. The PATCH route "
                    + "in routes.ts:80-88 does the same."),
            at(
                "medium",
                "low",
                "src/routes.ts",
                84,
                "PATCH handler on projects skips membership check",
                "The route looks up the project and goes on without asking whether the "
                    + "session user is a member, so a viewer can rename a project.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "docs/ops.md",
                40,
                "Backup section names no user to run the script",
                "The backup section names the script but no user, so an operator runs it as "
                    + "root. The restore section (ops.md:20-26) has the same omission."),
            at(
                "medium",
                "low",
                "docs/ops.md",
                23,
                "Restore chapter names no user to run the script",
                "The restore section names the script but no user, so an operator runs it as "
                    + "root and the restored files end up unreadable.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "docs/CONFIG.md",
                24,
                "Poll interval row gives no unit or allowed range",
                "The row gives the default without saying whether it is seconds or minutes, "
                    + "so an operator guesses and the scheduler polls far too often. The cache "
                    + "lifetime row has the same gap (CONFIG.md:8-12)."),
            at(
                "medium",
                "low",
                "docs/CONFIG.md",
                9,
                "Cache lifetime gives no unit or allowed range",
                "The row gives the default without saying whether it is seconds or minutes, "
                    + "so an operator guesses and the cache keeps entries for far too long.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "Dockerfile",
                30,
                "Runtime stage installs packages with unpinned versions",
                "The runtime stage runs apk add with no versions, so two builds of one commit "
                    + "can differ. The build stage repeats this (Dockerfile:8-14)."),
            at(
                "medium",
                "low",
                "Dockerfile",
                10,
                "Build image installs packages with unpinned versions",
                "The build stage runs apk add with no versions, so two builds of one commit "
                    + "can differ.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "src/users.py",
                125,
                "Update endpoint leaves duplicate email error unhandled",
                "The update endpoint writes the email without catching IntegrityError, so a "
                    + "duplicate returns a 500 instead of a 409. The create endpoint has the same "
                    + "gap in users.py:66-74."),
            at(
                "medium",
                "low",
                "src/users.py",
                70,
                "Create user leaves duplicate email error unhandled",
                "The create endpoint writes the email without catching IntegrityError, so a "
                    + "duplicate returns a 500 instead of a 409.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "src/billing/handlers.py",
                88,
                "Missing authorization check before issuing the refund to customer",
                "The refund handler loads the invoice by id and issues the refund without "
                    + "checking that the caller owns the account, so any signed-in user can refund "
                    + "another customer's invoice. The credit note handler has the same gap "
                    + "(handlers.py:40-46)."),
            at(
                "medium",
                "low",
                "src/billing/handlers.py",
                42,
                "Missing authorization check before issuing a credit note",
                "The credit note handler loads the invoice by id and issues the note without "
                    + "checking that the caller owns the account, so any signed-in user can credit "
                    + "another customer's invoice.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "src/config.go",
                70,
                "`MAX_RETRIES` accepts zero and negative values without any error",
                "LoadConfig parses the number and stores it as is, so a zero or negative "
                    + "value reaches the worker loop and it never runs. The poll interval has the "
                    + "same gap (config.go:30-35)."),
            at(
                "medium",
                "low",
                "src/config.go",
                31,
                "Poll interval accepts zero and negative values without any error",
                "LoadConfig parses the number and stores it as is, so a zero or negative "
                    + "value reaches the ticker and it panics at startup.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "docs/CONFIG-SCALA.md",
                24,
                "Poll interval row does not give its unit or allowed range",
                "The row gives the default without saying whether it is seconds or minutes, "
                    + "so an operator guesses and the scheduler polls far too often. The cache "
                    + "lifetime row has the same gap (CONFIG-SCALA.md:8-12)."),
            at(
                "medium",
                "low",
                "docs/CONFIG-SCALA.md",
                9,
                "Cache lifetime row does not give its unit or allowed range",
                "The row gives the default without saying whether it is seconds or minutes, "
                    + "so an operator guesses and the cache keeps entries for far too long.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "src/routes.ts",
                140,
                "DELETE route on projects skips the membership check for guests",
                "The handler looks up the project and goes on without asking whether the "
                    + "session user is a member, so a guest can remove a project. Same as the PATCH "
                    + "route in routes.ts:80-88."),
            at(
                "medium",
                "low",
                "src/routes.ts",
                84,
                "PATCH route on projects skips membership check for viewers",
                "The handler looks up the project and goes on without asking whether the "
                    + "session user is a member, so a viewer can rename a project.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "src/pdf.py",
                90,
                "Invoice footer prints tenant address from wrong locale",
                "`render_invoice` reads `settings.locale` once at import, so a German tenant "
                    + "gets a US address. The statement header (pdf.py:30-38) reads it at import as "
                    + "well."),
            at(
                "medium",
                "low",
                "src/pdf.py",
                34,
                "Statement header prints tenant address from wrong locale",
                "`render_statement` reads `settings.locale` once at import, so a German "
                    + "tenant gets a US address on every statement.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "src/queue.go",
                101,
                "Consumer retry loop spins without any delay on failure",
                "`Consume` calls `ch.Get()` again at once after an error, so a broker outage "
                    + "burns a core. The producer loop (queue.go:44-52) spins the same way on "
                    + "failure."),
            at(
                "medium",
                "low",
                "src/queue.go",
                47,
                "Producer publish loop spins without any delay on failure",
                "`Publish` calls `ch.Publish()` again at once after an error, so a broker "
                    + "outage burns a core. The consumer has the same loop.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "src/quota.ts",
                88,
                "Team quota check ignores pending uploads entirely",
                "`checkTeamQuota()` sums finished uploads, so like `checkUserQuota()` "
                    + "(quota.ts:30-36) the team quota ignores the pending ones and two parallel "
                    + "uploads pass."),
            at(
                "medium",
                "low",
                "src/quota.ts",
                33,
                "User limit check ignores pending uploads entirely",
                "`checkUserQuota()` sums finished uploads, so two parallel uploads pass the "
                    + "limit of the user.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "src/routes.ts",
                140,
                "DELETE handler for notes skips tenant check completely",
                "The delete handler loads the note by id and never compares `tenantId`, so "
                    + "one tenant removes the notes of another. PATCH (routes.ts:80-88) skips it "
                    + "too."),
            at(
                "medium",
                "low",
                "src/routes.ts",
                84,
                "PATCH handler for notes skips tenant check silently",
                "The patch handler loads the note by id and never compares `tenantId`, so one "
                    + "tenant edits the notes of another.")),
        Arguments.of(
            at(
                "medium",
                "medium",
                "ci/build.yml",
                66,
                "Release workflow uploads artifact without any checksum file",
                "The release job uploads the jar alone, so nobody can verify it. The nightly "
                    + "job (build.yml:20-28) uploads its artifact the same way."),
            at(
                "medium",
                "low",
                "ci/build.yml",
                24,
                "Nightly workflow uploads image without any checksum file",
                "The nightly job uploads the image alone, so nobody can verify it before a "
                    + "deploy.")));
  }

  @ParameterizedTest
  @MethodSource("findingsThatCiteAnotherPlaceToCompareIt")
  void aFindingThatCitesAnotherPlaceToCompareItIsNotTheFindingThere(
      ReviewResponse.Finding later, ReviewResponse.Finding item) {
    assertTwoFindings(later, item);
    var round = ReviewResponse.builder().findings(List.of(item)).build();
    assertEquals(Set.of(), FollowUpAnalyzer.replacedPriors(List.of(round), List.of(later), RATED));
  }

  /** One thread that cites two other places takes neither item off the list: three defects. */
  @Test
  void aThreadThatCitesTwoOtherPlacesReplacesNeitherItem() {
    var round = ReviewResponse.builder().findings(List.of(CREDIT_NOTE, LATE_FEE)).build();

    assertEquals(Set.of(), FollowUpAnalyzer.replacedPriors(List.of(round), List.of(REFUND), RATED));
  }

  /**
   * The known limit: the thread compares the other place in the sentence about its own, and the
   * item names the thread's subject too. No measure of the text tells this from one defect, so the
   * item is replaced and no longer counted: once the thread closes, the review can approve with the
   * item's defect still there. No other caller drops a finding for it.
   */
  @Test
  void aThreadThatSpeaksOfBothPlacesInOneSentenceReplacesTheItemAndDropsNothing() {
    var thread =
        at(
            "medium",
            "medium",
            "src/quota.ts",
            88,
            "Team quota check ignores pending uploads entirely",
            "`checkTeamQuota()` sums finished uploads, so like `checkUserQuota()`, the "
                + "limit of a user (quota.ts:30-36), the team quota ignores the pending ones "
                + "and two parallel uploads pass.");
    var item =
        at(
            "medium",
            "low",
            "src/quota.ts",
            33,
            "User limit check ignores pending uploads entirely",
            "`checkUserQuota()` sums finished uploads, so two parallel uploads pass the "
                + "limit of the user; the team quota has the same hole.");
    assertOnlyAThreadReplaces(thread, item);
    assertFalse(FollowUpAnalyzer.duplicatesOpenThread(thread, item));
    assertFalse(FollowUpAnalyzer.duplicatesOpenThread(item, thread));
  }

  private static final String JOBS = "src/mail/jobs.py";

  private static final String SENT_AGAIN = "Digest mail is sent again when the worker restarts";

  private static final String LEFT_UNMARKED = "Worker restart leaves the digest mail unmarked";

  private static final String ITEM_CAUSE =
      "send_digest() sends the mail and marks the row in the next commit, so a restart between the"
          + " two leaves the row unmarked and the mail goes out again.";

  /** The thread's description, with the lines it cites in the sentence about its own subject. */
  private static String threadCause(String cites) {
    return "In "
        + cites
        + " the mail is sent before the row is marked, so a restart leaves the row unmarked and the"
        + " mail goes out again.";
  }

  private static ReviewResponse.Finding digestThread(String title, String description) {
    return at("medium", "medium", JOBS, 60, title, description);
  }

  private static ReviewResponse.Finding digestItem(String title, String description) {
    return at("medium", "low", JOBS, 30, title, description);
  }

  private static void assertReplacedByThread(
      boolean replaced, ReviewResponse.Finding thread, ReviewResponse.Finding item) {
    if (replaced) {
      assertOnlyAThreadReplaces(thread, item);
    } else {
      assertTwoFindings(thread, item);
    }
  }

  /** What counts as citing the item's lines: a range of two to nine lines that holds its line. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "jobs.py:28-34 | true",
        "src/mail/jobs.py:30-36 | true",
        "jobs.py, lines 26 to 30, | true",
        "lines 28-34 of jobs.py | true",
        "jobs.py:34-28 | true",
        "jobs.py:26-34 | true",
        "jobs.py:25-34 | false",
        "jobs.py:1-200 | false",
        "jobs.py:31-36 | false",
        "jobs.py:24-29 | false",
        "jobs.py:30 | false",
        "jobs.py:30-30 | false",
        "lines 28-34 | false",
        "admin/jobs.py:28-34 | false",
        "token.py:28-34 | false",
        "the job | false"
      })
  void onlyAShortRangeOverTheItemsLineLinksAThreadToIt(String cites, boolean replaced) {
    assertReplacedByThread(
        replaced,
        digestThread(SENT_AGAIN, threadCause(cites)),
        digestItem(LEFT_UNMARKED, ITEM_CAUSE));
  }

  /** How much of the titles has to agree, with the citation and the descriptions the same. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        // Four of six words, then the same words under the two vetoes: other names, other classes.
        SENT_AGAIN + " | " + LEFT_UNMARKED + " | true",
        "Digest mail is sent again when the `mail_worker` restarts"
            + " | Worker restart leaves the `digest_mail` unmarked | false",
        "Digest mail races again when the worker restarts"
            + " | Worker restart leaks the digest mail unmarked | false",
        // Three of four, three of six, and four of seven.
        "Worker mails digest again | Unmarked digest mail worker | false",
        SENT_AGAIN + " | Worker restart leaves the weekly mail unmarked | false",
        "Digest mail is sent again when the old worker restarts"
            + " | Worker restart leaves the weekly digest mail unmarked | false",
        // Four of six, all of them the words of the key both name.
        "DIGEST_MAIL_WORKER_RESTART is not sent again"
            + " | DIGEST_MAIL_WORKER_RESTART leaves rows unmarked | false",
        // Four of five, one of them "documented", which says where and not what (#1634).
        "Digest mail is documented again for the worker"
            + " | Worker leaves the documented digest mail unmarked | false"
      })
  void aCitedRangeNeedsTwoThirdsOfTheTitle(String title, String itemTitle, boolean replaced) {
    assertReplacedByThread(
        replaced,
        digestThread(title, threadCause("jobs.py:28-34")),
        digestItem(itemTitle, ITEM_CAUSE));
  }

  /**
   * The sentence that cites the lines has to state the defect of its own subject, and each
   * description has to name what only the other title says: "sent" or "again", "leaves" or
   * "unmarked".
   */
  @Test
  void aCitedRangeNeedsBothDescriptionsToNameTheOthersSubject() {
    var item = digestItem(LEFT_UNMARKED, ITEM_CAUSE);
    var thread = digestThread(SENT_AGAIN, threadCause("jobs.py:28-34"));
    assertOnlyAThreadReplaces(thread, item);

    assertTwoFindings(
        digestThread(SENT_AGAIN, threadCause("the job") + " The row is at jobs.py:28-34."), item);
    for (var end : List.of("; the", "? The", "! The")) {
      assertTwoFindings(
          digestThread(
              SENT_AGAIN, threadCause("the job").replace(".", end + " row is at jobs.py:28-34.")),
          item);
    }
    assertTwoFindings(
        digestThread(
            SENT_AGAIN,
            """
            The row stays unmarked after a restart in
            - the job, which has sent the mail
            - the row of jobs.py:28-34
            - the mail that goes out again"""),
        item);
    assertTwoFindings(
        digestThread(
            SENT_AGAIN,
            "In jobs.py:28-34 the mail is sent before the row is marked, so a restart between the"
                + " two repeats it and the mail goes out again."),
        item);
    assertTwoFindings(
        thread,
        digestItem(
            LEFT_UNMARKED,
            "send_digest() marks the row in the next commit, so a restart between the two leaves"
                + " the row unmarked and the mail goes out twice."));
    assertTwoFindings(thread, item.toBuilder().file("src/sms/jobs.py").build());
    assertTwoFindings(digestThread(SENT_AGAIN, null), item);
    assertTwoFindings(thread, digestItem(LEFT_UNMARKED, null));
  }

  /**
   * The descriptions have to share 0.41 of the shorter one's content words, as a reworded repeat
   * does. The second item gives another cause and shares four words of ten, just under it.
   */
  @Test
  void aCitedRangeUnderAlikeTitlesWithAnotherCauseReplacesNothing() {
    var thread = digestThread(SENT_AGAIN, threadCause("jobs.py:28-34"));
    assertOnlyAThreadReplaces(thread, digestItem(LEFT_UNMARKED, ITEM_CAUSE));
    assertTwoFindings(
        thread,
        digestItem(
            LEFT_UNMARKED,
            "A signal handler exits early, leaves the row alone and mail fails again."));
  }

  /** The note a fail-open round appends is the same on every finding and says nothing of it. */
  @Test
  void theUnverifiedNoteIsNoAgreementOfTwoDescriptions() {
    var thread = "At jobs.py:28-34 it leaves again.";
    var item = "Leaves it, goes again.";
    var note = "\n\n" + FindingVerificationService.UNVERIFIED_NOTE;
    assertTwoFindings(digestThread(SENT_AGAIN, thread), digestItem(LEFT_UNMARKED, item));
    assertTwoFindings(
        digestThread(SENT_AGAIN, thread + note), digestItem(LEFT_UNMARKED, item + note));
    // Seven words, one short of enough to compare; the note on the item alone does not add any.
    assertTwoFindings(
        digestThread(SENT_AGAIN, threadCause("jobs.py:28-34")),
        digestItem(LEFT_UNMARKED, "A restart leaves the row unmarked, so mail goes again." + note));
    assertOnlyAThreadReplaces(
        digestThread(SENT_AGAIN, threadCause("jobs.py:28-34")),
        digestItem(LEFT_UNMARKED, "A restart leaves the row unmarked, so old mail goes again."));
    // The citing sentence shares four of its eight words; the whole descriptions, only the note.
    var longThread =
        "In jobs.py:28-34 the mail leaves again before its row is marked. The scheduler polls a"
            + " queue every minute, takes a batch, opens an SMTP connection and writes a log entry.";
    var longItem =
        "Again and again a signal handler exits early, leaves some row alone, and support has to"
            + " explain double mail to angry customers.";
    assertTwoFindings(digestThread(SENT_AGAIN, longThread), digestItem(LEFT_UNMARKED, longItem));
    assertTwoFindings(
        digestThread(SENT_AGAIN, longThread + note), digestItem(LEFT_UNMARKED, longItem + note));
    assertOnlyAThreadReplaces(
        digestThread(SENT_AGAIN, threadCause("jobs.py:28-34") + note),
        digestItem(LEFT_UNMARKED, ITEM_CAUSE + note));
  }

  /** The words of the cited description are read once, not again for every sentence citing it. */
  @Test
  void manySentencesThatCiteTheItemAreReadInTime() {
    var thread =
        digestThread(SENT_AGAIN, "The row is unmarked. " + "See jobs.py:28-34 now. ".repeat(4000));
    var words =
        IntStream.range(0, 12_000)
            .mapToObj(n -> Integer.toString(n, 26).replaceAll("\\d", "q") + "word")
            .collect(Collectors.joining(" "));
    var item = digestItem(LEFT_UNMARKED, "send_digest() sends the mail again. " + words);

    assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () -> assertFalse(FollowUpAnalyzer.replaces(thread, item, () -> true)));
  }

  /** The rule reads English only: in any other language function words count as content. */
  @Test
  void aCitedRangeReplacesNothingOutsideEnglish() {
    assertTwoFindings(
        digestThread(
            "Sessão expirada é aceita na rota de renovação",
            "Na rota (jobs.py:28-34) o código compara a validade com o horário em que o processo"
                + " iniciou, então uma sessão expirada é aceita, como na entrada."),
        digestItem(
            "Sessão expirada é aceita na página de entrada",
            "O código compara a validade com o horário em que o processo iniciou, então uma sessão"
                + " expirada é aceita, como na rota de renovação."));
  }

  /** ThrillhouseBot-test#186: a reworded concurrency re-raise two lines away (#972). */
  @Test
  void aReworderedRaceTwoLinesAwayNamingTheSameTypeIsTheSameDefect() {
    var item =
        at(
            "medium",
            "low",
            "csharp/src/ParkingPermits/ZoneQuota.cs",
            13,
            "ZoneQuota mutates an unsynchronized Dictionary from concurrent request handlers and the"
                + " expiry worker",
            "d");
    var inline =
        at(
            "high",
            "high",
            "csharp/src/ParkingPermits/ZoneQuota.cs",
            15,
            "ZoneQuota dictionary is read and written from concurrent HTTP requests with no"
                + " synchronization",
            "d");

    assertPaired(inline, item);
    assertTrue(replacesWhenRatedForAThread(inline, item));
  }

  /** ThrillhouseBot-test#209: the waitlist nothing serves, raised on its caller's file (#972). */
  @Test
  void aDefectRaisedOnTheFileThatCallsTheClassIsTheSameDefect() {
    var item =
        at(
            "medium",
            "low",
            "java/src/main/java/com/acme/beds/Waitlist.java",
            24,
            "Waitlist is never served: ordered() and topN() have no production caller",
            "d");
    var inline =
        at(
            "high",
            "high",
            "java/src/main/java/com/acme/beds/BedAllocator.java",
            47,
            "Nothing ever serves the waitlist; freed beds go to whoever asks next, not highest"
                + " acuity",
            "The waitlist in this diff is write-only: no production code ever calls"
                + " Waitlist.ordered() or Waitlist.topN().");

    assertPaired(inline, item);
    // The file's class name alone is common prose; without the symbol it stays apart.
    assertApart(
        at("high", "high", inline.file(), inline.line(), inline.title(), "Beds are freed early."),
        item);
  }

  /**
   * #1198, ThrillhouseBot-test#296: both titles name {@code WebhookSink} and share "alerts", but
   * the item is about the test's fake accepting what the real sink rejects, and the thread about
   * the real sink never delivering. A finding on a test file and one on the code it tests are two
   * defects.
   */
  @Test
  void aTestDoubleFindingIsNotTheDefectOfTheTypeItStandsIn() {
    var item =
        at(
            "medium",
            "low",
            "rust/tests/ingester_tests.rs",
            34,
            "FakeSink accepts empty-zone alerts the real WebhookSink rejects",
            "The fake's send (tests lines 32-34) returns Ok(Receipt { payload: String::new() })"
                + " for any alert, including empty zones — the test"
                + " alert_with_empty_zone_is_delivered then asserts one delivery. The real"
                + " collaborator contradicts this: rust/src/sink.rs lines 28-30 return"
                + " Err(SinkError::EmptyZone) when alert.zone.trim().is_empty(), per the trait"
                + " contract on lines 17-18 ('an alert with an empty zone is rejected with"
                + " `SinkError::EmptyZone`'). In production the empty-zone reading counts into"
                + " report.failed and the alert is dropped, the opposite of what the test asserts"
                + " and what its name claims; the suite is green while the delivery path for this"
                + " case is untested. Make the fake mirror the rejection and assert suppression, or"
                + " change the sink's contract.");
    var inline =
        at(
            "high",
            "high",
            "rust/src/sink.rs",
            27,
            "WebhookSink never delivers alerts; sent counter counts undelivered alerts",
            "The module doc on sink.rs line 1 says 'Delivery of alerts to the on-call webhook.'"
                + " and the trait doc on line 17 says 'Delivers one alert.', but WebhookSink::send"
                + " (lines 27-36) only builds a payload string and returns it as a Receipt:"
                + " Ok(Receipt { payload }) on line 35. No network call exists anywhere in the PR,"
                + " and rust/Cargo.toml declares zero dependencies, so no HTTP client is even"
                + " available. The Receipt return value is discarded by the caller —"
                + " rust/src/ingester.rs lines 77-80 count Ok(_) into report.sent — so"
                + " ingested hot readings are counted as sent alerts that reach no one.");

    assertApart(inline, item);
    // A crate at the repository root keeps its tests in a top-level tests directory.
    assertApart(
        at("high", "high", "src/sink.rs", 27, inline.title(), inline.description()),
        at("medium", "low", "tests/ingester_tests.rs", 34, item.title(), item.description()));
    // Two findings on test files that name one subject still pair as before.
    assertPaired(
        at("high", "high", "rust/tests/sink_tests.rs", 12, inline.title(), inline.description()),
        item);
  }

  /** Two titles in one file that open alike but name different places, far apart, stay apart. */
  @Test
  void titlesThatOpenAlikeInOneFileAreNotOneDefectAtAnyDistance() {
    assertApart(
        at(
            "high",
            "high",
            "src/Auth.java",
            120,
            "Auth rejects valid tokens on the token refresh endpoint",
            "d"),
        at(
            "medium",
            "low",
            "src/Auth.java",
            32,
            "Auth rejects valid tokens on the login page",
            "d"));
  }

  /** A class name shared by two titles, with a generic verb, is not one defect. */
  @Test
  void aFileClassNameWithGenericWordsIsNotTheSameDefect() {
    assertApart(
        at(
            "high",
            "high",
            "src/Dashboard.java",
            88,
            "Auth always rejects the first valid token after startup",
            "d"),
        at(
            "medium",
            "low",
            "src/Auth.java",
            32,
            "Auth rejects valid tokens when the cache is cold",
            "d"));
  }

  /** ThrillhouseBot-test#212: the crash raised where the parse is called, citing it (#972). */
  @Test
  void aFindingCitingTheOtherFindingsCodeAndLocationIsTheSameDefect() {
    var item =
        at(
            "medium",
            "low",
            "scala/src/main/scala/port/Main.scala",
            32,
            "PortEvent.parse indexes f(4) without checking the field count, crashing on malformed"
                + " lines",
            "d");
    var citing =
        "The /events handler feeds the untrusted request body straight into it: `reply(ex, 202,"
            + " s\"accepted ${tracker.ingest(lines.map(PortEvent.parse))}\")`"
            + " (scala/src/main/scala/port/Main.scala:31-32).";
    var inline =
        at(
            "medium",
            "high",
            "scala/src/main/scala/port/Models.scala",
            11,
            "Malformed event line crashes POST /events with no HTTP response",
            citing);
    assertPaired(inline, item);

    var elsewhere = citing.replace("Main.scala:31-32", "Main.scala:80");
    assertApart(
        at("medium", "high", inline.file(), inline.line(), inline.title(), elsewhere), item);
    assertApart(
        at(
            "medium",
            "high",
            inline.file(),
            inline.line(),
            inline.title(),
            citing.replace("PortEvent.parse", "decode")),
        item);
    assertApart(
        at("medium", "high", inline.file(), inline.line(), "Event handler logs too much", citing),
        item);
    assertApart(
        at("medium", "high", inline.file(), inline.line(), "Malformed date in the footer", citing),
        item);
  }

  /** ThrillhouseBot-test#186 (round 14): a race and an off-by-one on one limit check (#964). */
  @Test
  void twoDefectClassesOnOneLineAreTwoDefects() {
    var race =
        at(
            "medium",
            "low",
            "csharp/src/ParkingPermits/IssuanceService.cs",
            34,
            "Per-address limit is a check-then-act race: concurrent applications both pass the"
                + " count guard",
            "d");
    var offByOne =
        at(
            "high",
            "high",
            "csharp/src/ParkingPermits/IssuanceService.cs",
            34,
            "Per-address limit check is off by one: an address at the maximum still gets another"
                + " permit",
            "d");

    assertTrue(DefectIdentity.classesConflict(race.title(), offByOne.title()));
    // A race worded without "race" still names its class.
    assertApart(
        offByOne,
        at(
            "medium",
            "low",
            race.file(),
            34,
            "Per-address limit guard can be passed by two requests at once",
            "d"));
    assertApart(offByOne, race);
  }

  /** ThrillhouseBot-test#196 (round 15): one key, a docs gap and a hardcoded credential. */
  @Test
  void aDocumentationGapIsNotTheCredentialFindingOnTheSameKey() {
    assertApart(
        at(
            "high",
            "high",
            "python/marketplace/config.py",
            5,
            "Security scan: hardcoded credential in PAYMENT_API_KEY (aWpm…, 40 chars)",
            "d"),
        at(
            "medium",
            "low",
            "python/marketplace/config.py",
            13,
            "docs recommend setting PAYMENT_API_KEY via env, but the code never reads it",
            "d"));
  }

  /** ThrillhouseBot-test#214 and #175 (rounds 16 and 13): common words, or another key. */
  @Test
  void commonTitleWordsOrAnotherKeyNeverPair() {
    assertApart(
        at(
            "medium",
            "high",
            "zig/src/queue.zig",
            58,
            "Approval list records every submission and held jobs can never print",
            "d"),
        at(
            "medium",
            "low",
            "zig/src/queue.zig",
            70,
            "dequeue scans the whole job list on every job",
            "d"));
    var databaseUrl =
        at(
            "low",
            "high",
            "docs/CONFIG-GO.md",
            10,
            "FUELRECON_DATABASE_URL is read by the service but absent from the configuration table",
            "d");
    assertApart(
        databaseUrl,
        at(
            "low",
            "low",
            "docs/CONFIG-GO.md",
            10,
            "Configuration table documents no units or default for FUELRECON_PAGE_TIMEOUT",
            "d"));
    assertApart(
        databaseUrl,
        at(
            "low",
            "low",
            "docs/CONFIG-GO.md",
            9,
            "FUELRECON_PROVIDER_HOSTS is comma-separated but never documented as a list",
            "d"));
  }

  @Test
  void subjectsAndDefectClassesAreReadFromTheTitle() {
    assertEquals(
        Set.of("portevent.parse", "portevent"),
        DefectIdentity.subjects(
            Finding.fromAiResponse(
                at("low", "low", "src/Main.scala", 1, "PortEvent.parse indexes f(4)", "d"))));
    assertEquals(
        Set.of("topn", "ordered", "waitlist"),
        DefectIdentity.subjects(
            Finding.fromAiResponse(
                at(
                    "low",
                    "low",
                    "src/Waitlist.java",
                    1,
                    "Waitlist is never served: ordered() and topN() have no caller",
                    "d"))));
    assertTrue(
        DefectIdentity.subjects(Finding.fromAiResponse(at("low", "low", "Makefile", 1, null, "d")))
            .isEmpty());
    assertEquals(Set.of(), DefectIdentity.defectClasses(null));
    assertEquals(
        Set.of("complexity"), DefectIdentity.defectClasses("dedupe is O(n^2) over 2M samples"));
    assertFalse(DefectIdentity.classesConflict("Possible null user", "Unrelated wording"));
    assertEquals(
        Set.of("nullness"),
        DefectIdentity.defectClasses("Logger throws NullPointerException on anonymous requests"));
    assertEquals(
        Set.of("nullness"), DefectIdentity.defectClasses("Nullable user reaches the logger"));
    assertEquals(Set.of(), DefectIdentity.symbols(null));
    assertEquals(Set.of(), DefectIdentity.symbols("go() fails"), "two-character names say nothing");
  }

  /**
   * The unverified note a fail-open round appends to every finding it kept says nothing about
   * either defect: an identifier it happens to contain ("audit") does not pair two findings.
   */
  @Test
  void theUnverifiedNoteNeverPairsTwoFindings() {
    var description =
        "The handler rejects the request.\n\n" + FindingVerificationService.UNVERIFIED_NOTE;
    var later = at("high", "medium", MAIN, 46, "Request rejected on retry", description);
    var prior = at("low", "low", MAIN, 46, "Is the `audit` table created?", "d");

    assertFalse(DefectIdentity.sameDefect(later, prior));
    assertTrue(
        DefectIdentity.sameDefect(
            at("high", "medium", MAIN, 46, "Request rejected on retry", "writes the audit row"),
            prior),
        "the same identifier in the finding's own words still pairs");
  }

  @Test
  void theEdgesOfEachArmStayApart() {
    var withFile = at("high", "high", "src/A.java", 1, "Race on the counter", "d");
    assertFalse(
        DefectIdentity.sameDefect(
            at("high", "high", null, 1, "Race on the counter", "d"), withFile));
    assertFalse(
        DefectIdentity.sameDefect(
            withFile, at("high", "high", null, 1, "Race on the counter", "d")));

    // Titles that restate each other word for word but with opposite polarity are no pair.
    assertFalse(
        SummarySurfaceDeduplicator.titlesRestate(
            "Request input is sanitized before the query runs",
            "Request input is not sanitized before the query runs"));
    assertFalse(
        SummarySurfaceDeduplicator.titlesRestate(
            "Cache entry expires after one hour in staging only",
            "Cache entry expires immediately, so every request misses and recomputes the report"));

    // A shared subject and a shared defect class, with no other shared word, pair.
    assertTrue(
        DefectIdentity.sameDefect(
            at("high", "high", "src/Ledger.java", 5, "LedgerCache race", "d"),
            at("medium", "low", "src/Api.java", 9, "LedgerCache unsynchronized", "d")));
    // A file class name is prose ("main", "config"): a shared word or defect class beside it is not
    // enough; only a description naming a symbol of the other's title corroborates it.
    assertFalse(
        DefectIdentity.sameDefect(
            at("high", "high", "src/Ledger.java", 5, "Ledger race", "d"),
            at("medium", "low", "src/Api.java", 9, "Concurrent Ledger writes", "d")));
    assertFalse(
        DefectIdentity.sameDefect(
            at("medium", "low", "api/Main.java", 5, "Main thread races the expiry worker", "d"),
            at(
                "high",
                "high",
                "worker/ThreadWorker.java",
                9,
                "Main thread races the shutdown hook",
                "d")));
  }

  @Test
  void aCitationNeedsADescriptionATitleAFileNameAndALineInRange() {
    var cited = at("medium", "low", "src/port/Main.scala", 32, "PortEvent.parse crashes", "d");
    var citing = "Calls PortEvent.parse (src/port/Main.scala:%s).";

    assertFalse(
        DefectIdentity.sameDefect(
            at("medium", "high", "src/port/Models.scala", 11, "Malformed line crashes", null),
            cited));
    assertFalse(
        DefectIdentity.sameDefect(
            at("medium", "high", "src/port/Models.scala", 11, "Malformed line crashes", "x"),
            at("medium", "low", "src/port/Main.scala", 32, null, "d")));
    assertFalse(
        DefectIdentity.sameDefect(
            at("medium", "high", "src/port/Models.scala", 11, "Malformed line crashes", "x"),
            at("medium", "low", "src/port/", 32, "PortEvent.parse crashes", "d")));
    for (var outOfRange : List.of("10", "40-50")) {
      assertFalse(
          DefectIdentity.sameDefect(
              at(
                  "medium",
                  "high",
                  "src/port/Models.scala",
                  11,
                  "Malformed line crashes",
                  citing.formatted(outOfRange)),
              cited),
          outOfRange);
    }
    assertTrue(
        DefectIdentity.sameDefect(
            at(
                "medium",
                "high",
                "src/port/Models.scala",
                11,
                "Handler panics on bad input",
                citing.formatted("30")),
            cited),
        "one shared defect class (crash) is enough beside the citation");
  }

  /**
   * ThrillhouseBot-test#304, posted titles: a citation is no evidence for two findings whose titles
   * share only the key's own words (#1634). {@code FERRY_MAX_QUEUE} alone brings three of them.
   */
  @Test
  void aCitationDoesNotPairTwoDefectsOfTheKeyBothTitlesName() {
    var neverApplied =
        at(
            "medium",
            "high",
            "go/config.go",
            42,
            "FERRY_MAX_QUEUE is parsed into MaxQueue but never applied anywhere",
            "d");
    var citing =
        "The definition, go/config.go lines 40-42, establishes an integer type for FERRY_MAX_QUEUE.";

    assertApart(
        at(
            "low",
            "low",
            "docs/CONFIG-GO.md",
            10,
            "FERRY_MAX_QUEUE docs omit type and default",
            citing),
        neverApplied);
    // Nor does a word that says where the key appears.
    assertApart(
        at(
            "low",
            "low",
            "docs/CONFIG-GO.md",
            10,
            "FERRY_MAX_QUEUE is parsed as an integer, which the docs leave out",
            citing),
        neverApplied);
  }

  /**
   * ThrillhouseBot-test#292, posted titles: beside a citation, both titles being about the docs is
   * no evidence either (#1634).
   */
  @Test
  void aCitationDoesNotPairTwoFindingsThatOnlyBothNameTheDocs() {
    var neverApplied =
        at(
            "medium",
            "high",
            "go/config.go",
            18,
            "FERRY_MAX_QUEUE is parsed and documented but never applied",
            "d");
    var omittedDefault =
        at(
            "low",
            "low",
            "docs/CONFIG-GO.md",
            10,
            "FERRY_MAX_QUEUE documentation omits the default value",
            "The default of FERRY_MAX_QUEUE is set in go/config.go:18.");

    assertEquals(
        Set.of("documentation"),
        DefectIdentity.defectClasses(neverApplied.title()),
        "precondition: both titles name the class");
    assertEquals(Set.of("documentation"), DefectIdentity.defectClasses(omittedDefault.title()));
    assertApart(omittedDefault, neverApplied);
  }

  /** A citation worded in prose counts as one in the file:line form does. */
  @Test
  void aCitationMayBeWorded() {
    var cited = at("medium", "low", "src/port/Main.scala", 32, "PortEvent.parse crashes", "d");
    for (var citation :
        List.of(
            "Calls PortEvent.parse (src/port/Main.scala, lines 31-32).",
            "Calls PortEvent.parse at line 32 of src/port/Main.scala.",
            "Calls PortEvent.parse in lines 30 to 31 in Main.scala.",
            "Calls PortEvent.parse (Main.scala:31..32).")) {
      assertTrue(
          DefectIdentity.sameDefect(
              at("medium", "high", "src/port/Models.scala", 11, "Handler panics", citation), cited),
          citation);
    }
    assertFalse(
        DefectIdentity.sameDefect(
            at(
                "medium",
                "high",
                "src/port/Models.scala",
                11,
                "Handler panics",
                "Calls PortEvent.parse at line 90 of src/port/Main.scala."),
            cited));
    // "malformed" names an input format as often as a crash; it is not the crash class.
    assertEquals(Set.of(), DefectIdentity.defectClasses("Malformed date format in the config"));
  }

  /** The description arm reads only a shared run of words, never the loose overlap. */
  @Test
  void aTitleMatchesADescriptionOnlyByAPhrase() {
    assertFalse(
        SummarySurfaceDeduplicator.titleSharesPhraseWith(
            "Cache entry expires after one hour",
            "The hour cache entry is set; it expires once per deploy after restart."));
    assertTrue(
        SummarySurfaceDeduplicator.titleSharesPhraseWith(
            "Only the first page of usage records reaches the aggregator",
            "only the first page of usage records is returned"));
  }

  @Test
  void aQualifiedCitationCannotBindAnotherDirectorysSameNamedFile() {
    var cited =
        at(
            "medium",
            "low",
            "src/port/Main.scala",
            32,
            "PortEvent.parse crashes on missing columns",
            "d");
    for (var citation :
        List.of(
            "src/registry/Main.scala:32", "src/registry/Main.scala, lines 31-32",
            "line 32 of src/registry/Main.scala", "lines 31 to 32 in src/registry/Main.scala",
            "line 32 of `src/registry/Main.scala`", "line 32 of 'src/registry/Main.scala'")) {
      var other =
          at(
              "medium",
              "high",
              "src/registry/Reader.scala",
              10,
              "Registry request crashes on invalid input",
              "Calls PortEvent.parse in " + citation + ".");
      assertFalse(DefectIdentity.sameDefect(cited, other), citation);
      assertFalse(DefectIdentity.sameDefect(other, cited), citation);
    }
    for (var citation :
        List.of(
            "src/port/Main.scala:32",
            "port/Main.scala:32",
            "line 32 of src/port/Main.scala",
            "line 32 of `src/port/Main.scala`",
            "line 32 of 'src/port/Main.scala'",
            "line 32 of \"src/port/Main.scala\"",
            "lines 31 to 32 in port/Main.scala",
            "Main.scala:32")) {
      var same =
          at(
              "medium",
              "high",
              "src/registry/Reader.scala",
              10,
              "Registry request crashes on invalid input",
              "Calls PortEvent.parse in " + citation + ".");
      assertTrue(DefectIdentity.sameDefect(cited, same), citation);
      assertTrue(DefectIdentity.sameDefect(same, cited), citation);
    }
  }
}
