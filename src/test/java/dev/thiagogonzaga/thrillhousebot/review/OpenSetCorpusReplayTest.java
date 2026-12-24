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

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.github.IssueComments;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Replays the newest review round of four ThrillhouseBot-test pull requests (#292, #298, #303,
 * #306) over every round before it and checks the open set each surface states against the pull
 * request itself: every review thread the bot opened is listed exactly once, no entry is listed
 * twice, and every count equals the list it describes.
 *
 * <p>The data, in {@code src/test/resources/followup/corpus}, is <em>reconstructed</em> from what
 * the bot posted on each pull request up to 2026-11-29, since the stored sessions are not
 * available:
 *
 * <ul>
 *   <li>a round is the inline comments posted up to one review that carries a body. Each inline
 *       comment is one finding: its severity, confidence and title from the comment's header, its
 *       description the comment's text, its line the one whose key the comment's marker carries
 *       (checked here for every thread), and its position in the round the one the marker carries;
 *   <li>the round's lower-confidence items come from its review body's list, at the positions no
 *       marker holds, in the order listed, at low confidence;
 *   <li>{@code suggestion_old} is unknown and left empty; {@code suggestion_new} is the comment's
 *       suggestion block.
 * </ul>
 *
 * <p>Every round of these pull requests reviewed one head, so every file reads as unchanged since
 * the round that raised its findings and no patch is needed. No thread was resolved, outdated or
 * answered, and no review reported a finding resolved, so the stored rounds carry no statuses. The
 * replayed round's statuses are <em>synthetic</em>: {@code unresolved} for every finding the prompt
 * lists, as each review's own count says.
 *
 * <p>What must be listed is taken from the pull request, not from the code under test: one entry
 * per thread ({@code threads}, by the key its marker carries), and the thread-less rows named per
 * test, each from the bot's last review body.
 */
class OpenSetCorpusReplayTest {

  private static final Path CORPUS = Path.of("src/test/resources/followup/corpus");
  private static final ObjectMapper MAPPER = TestMappers.strict();
  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));
  private static final GitHubReviewClient.ReviewResponse.User BOT_USER =
      new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");

  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);

  private static final DiffBudgetPlanner.BudgetPlan PLAN =
      DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

  /** One thread the bot opened: its root comment's id, file and marker, and the round it is of. */
  private record PostedThread(long id, String path, String title, String marker, int round) {

    String key() {
      return SuggestionFormatter.parseFindingKey(marker).orElseThrow();
    }
  }

  /** A pull request's rounds, oldest first, and every thread the bot opened on it. */
  private record PullRequest(List<ReviewResponse> rounds, List<PostedThread> threads) {}

  /** One manifest entry: what a reader of the summary's hidden line sees of an open finding. */
  private record Entry(String key, String file, int line, boolean thread, boolean carried) {

    String location() {
      return file + ":" + line;
    }
  }

  /** The replayed round as each surface states it. */
  private record Replayed(
      ReviewResult result,
      List<ReviewResponse.Finding> previous,
      List<Entry> manifest,
      String summary,
      String delta,
      String checkRun) {}

  private static PullRequest load(int number) throws IOException {
    var root = MAPPER.readTree(Files.readString(CORPUS.resolve("pr" + number + ".json")));
    var rounds = new ArrayList<ReviewResponse>();
    var heads = new TreeSet<String>();
    for (var round : root.get("rounds")) {
      heads.add(round.get("head").asString());
      var findings = new ArrayList<ReviewResponse.Finding>();
      for (var finding : round.get("findings")) {
        findings.add(MAPPER.treeToValue(finding, ReviewResponse.Finding.class));
      }
      rounds.add(ReviewResponse.builder().findings(findings).build());
    }
    assertEquals(1, heads.size(), "every round reviewed one head");
    var threads = new ArrayList<PostedThread>();
    for (var thread : root.get("threads")) {
      threads.add(thread(thread, rounds));
    }
    return new PullRequest(rounds, threads);
  }

  /** A thread of the fixture, checked against the finding its marker names. */
  private static PostedThread thread(JsonNode node, List<ReviewResponse> rounds) {
    var thread =
        new PostedThread(
            node.get("id").asLong(),
            node.get("path").asString(),
            node.get("title").asString(),
            node.get("marker").asString(),
            node.get("round").asInt());
    var position = SuggestionFormatter.parseFindingMarker(thread.marker()).orElseThrow();
    var finding = rounds.get(thread.round()).findings().get(position - 1);
    assertEquals(
        thread.key(),
        SuggestionFormatter.findingKey(finding.file(), finding.line(), finding.title()),
        "the rebuilt finding is the one thread " + thread.id() + " was posted for");
    return thread;
  }

  /** The rebuilt finding at {@code file:line} whose title starts with {@code title}. */
  private static ReviewResponse.Finding finding(
      PullRequest pullRequest, String file, int line, String title) {
    return pullRequest.rounds().stream()
        .flatMap(round -> round.findings().stream())
        .filter(f -> f.file().equals(file) && f.line() == line && f.title().startsWith(title))
        .findFirst()
        .orElseThrow();
  }

  /** The bot's root comments for the threads of the rounds before {@code round}. */
  private static List<GitHubReviewClient.PullRequestComment> threadsBefore(
      PullRequest pullRequest, int round) {
    return pullRequest.threads().stream()
        .filter(thread -> thread.round() < round)
        .map(
            thread ->
                GitHubReviewClient.PullRequestComment.builder(thread.id())
                    .path(thread.path())
                    .body("**" + thread.title() + "**\n\n" + thread.marker())
                    .user(BOT_USER)
                    .build())
        .toList();
  }

  private static ReviewContextLoader.ReviewContext context(
      List<ReviewResponse> priorRounds,
      List<ReviewResponse.Finding> raised,
      List<GitHubReviewClient.PullRequestComment> threads) {
    var jsons = priorRounds.stream().map(round -> MAPPER.valueToTree(round).toString()).toList();
    var paths = new TreeSet<String>();
    priorRounds.forEach(round -> round.findings().forEach(f -> paths.add(f.file())));
    raised.forEach(f -> paths.add(f.file()));
    var files = new ArrayList<FileDiff>();
    paths.forEach(
        path -> files.add(FileDiff.builder(path).status("added").additions(1).changes(1).build()));
    DiffLineResolver.RoundChanges unchanged = (round, path) -> FileChange.UNCHANGED;
    return ReviewContextLoader.ReviewContext.builder(
            files,
            () -> new DiffLineResolver(Map.of(), paths, DiffLineResolver.HeadFiles.NONE, unchanged))
        .priorAiResponseJsons(jsons)
        .priorAiResponses(priorRounds)
        .firstVisibleReview(false)
        .hasContext(true)
        .previousAiResponseJson(jsons.get(0))
        .inlineComments(threads)
        .instructions(new InstructionsResolver.ResolvedInstructions("", ""))
        .build()
        .withVerifiedWriters(KnownWriters.ALL);
  }

  /**
   * Runs the newest round of {@code pullRequest} over the rounds before it: the status screen, the
   * open-thread guard and the verdict, as the pipeline runs them, then each surface's text.
   */
  private Replayed replayNewestRound(PullRequest pullRequest) {
    return replayRound(pullRequest, pullRequest.rounds().size() - 1);
  }

  /** As {@link #replayNewestRound}, for the round at {@code newest} over the rounds before it. */
  private Replayed replayRound(PullRequest pullRequest, int newest) {
    return replayRound(pullRequest, newest, BlockingStrictness.BALANCED, true);
  }

  /**
   * {@link #replayRound(PullRequest, int)} under {@code mode}, the model reporting every finding
   * the prompt lists as unresolved ({@code reports}) or saying nothing about any of them.
   */
  private Replayed replayRound(
      PullRequest pullRequest, int newest, BlockingStrictness mode, boolean reports) {
    var verdict = verdict(pullRequest, keptRounds(pullRequest, newest), mode, reports);
    var result = verdict.result();
    return new Replayed(
        result,
        verdict.previous(),
        manifest(result, mode),
        new PrSummaryGenerator(false).generate(1, 1, 0, List.of(), null, result),
        FollowUpDeltaSummary.render(result, verdict.previous(), Finding::postsInline).orElse(""),
        CheckSummaries.of(result));
  }

  /** A round's verdict and the findings its status ids are positions in. */
  private record Verdict(ReviewResult result, List<ReviewResponse.Finding> previous) {}

  /** The verdict of the round after the rounds in {@code kept}. */
  private static Verdict verdict(
      PullRequest pullRequest,
      List<ReviewResponse> kept,
      BlockingStrictness mode,
      boolean reports) {
    var newest = kept.size();
    var priorRounds = new ArrayList<>(kept).reversed();
    var raised = pullRequest.rounds().get(newest).findings();
    var ctx = context(priorRounds, raised, threadsOf(pullRequest, kept));
    var lineResolver = ctx.lineResolver();
    var listing = FollowUpAnalyzer.priorListing(ctx, () -> lineResolver, BOT);
    var statuses = new ArrayList<ReviewResponse.PreviousFindingStatus>();
    for (var i = 0; reports && i < listing.findings().size(); i++) {
      var listed = listing.findings().get(i);
      statuses.add(
          new ReviewResponse.PreviousFindingStatus(
              i + 1,
              "unresolved",
              "still there",
              SuggestionFormatter.findingKey(listed.file(), listed.line(), listed.title())));
    }
    var raw = ReviewResponse.builder().findings(raised).previousFindingsStatus(statuses).build();
    var screened = FollowUpAnalyzer.screenModelStatuses(raw, ctx, lineResolver, BOT);
    var guarded =
        OpenThreadGuard.withoutOpenThreadDuplicates(
            screened,
            priorRounds,
            ctx.inlineComments(),
            lineResolver,
            VerdictBuilder.renameTargets(ctx.files()),
            BOT);
    var result =
        new VerdictBuilder(new PrSummaryGenerator(false), new FollowUpAnalyzer(MAPPER), BOT, mode)
            .build(ctx, guarded, CI_CLEAR, PLAN);
    return new Verdict(result, ctx.previousFindingsList());
  }

  /** The entries of the summary's manifest line for {@code result}, as the publisher writes it. */
  private static List<Entry> manifest(ReviewResult result, BlockingStrictness mode) {
    var line =
        FindingsManifest.render(
            PrSummaryGenerator.currentState(PromptLabelScrubber.scrub(result), mode));
    var array = line.substring(line.indexOf('['), line.lastIndexOf(']') + 1);
    var entries = new ArrayList<Entry>();
    for (var node : MAPPER.readTree(array)) {
      entries.add(
          new Entry(
              node.get("key").asString(),
              node.get("file").asString(),
              node.get("line").asInt(),
              node.get("thread").asBoolean(),
              node.get("carried").asBoolean()));
    }
    return entries;
  }

  private static int count(String text, String label) {
    var at = text.indexOf(label);
    assertTrue(at >= 0, "no '" + label + "' in:\n" + text);
    var from = at + label.length();
    var end = from;
    while (end < text.length() && Character.isDigit(text.charAt(end))) {
      end++;
    }
    return Integer.parseInt(text.substring(from, end));
  }

  private static List<String> locations(List<Entry> entries) {
    return entries.stream().map(Entry::location).sorted().toList();
  }

  /**
   * The invariant: every thread on the pull request is in the manifest exactly once, the entries
   * with no thread are exactly {@code threadless}, nothing is listed twice, and the summary, the
   * status table, the review-body list, the delta section and the check run all count that list.
   *
   * @param threadless the {@code file:line} of each open finding with no thread
   * @param newFindings how many entries are new this round, by the pull request's own record
   */
  private static void assertOpenSetIsThePullRequests(
      PullRequest pullRequest, Replayed replayed, Set<String> threadless, int newFindings) {
    var manifest = replayed.manifest();
    var keys = new HashMap<String, Integer>();
    manifest.forEach(entry -> keys.merge(entry.key(), 1, Integer::sum));
    for (var thread : pullRequest.threads()) {
      assertEquals(
          1,
          keys.getOrDefault(thread.key(), 0),
          "thread "
              + thread.id()
              + " ("
              + thread.path()
              + ", key "
              + thread.key()
              + ", '"
              + thread.title()
              + "') is listed once; the manifest lists "
              + locations(manifest));
    }
    assertEquals(Set.copyOf(keys.keySet()).size(), manifest.size(), "no key is listed twice");
    var threadKeys = new TreeSet<String>();
    pullRequest.threads().forEach(thread -> threadKeys.add(thread.key()));
    var withoutThread =
        manifest.stream().filter(entry -> !threadKeys.contains(entry.key())).toList();
    assertEquals(
        new TreeSet<>(threadless).stream().toList(),
        locations(withoutThread),
        "the entries with no thread are the pull request's open double-check items");
    var total = pullRequest.threads().size() + threadless.size();
    assertEquals(total, manifest.size(), "one entry per open finding");
    assertEquals(newFindings, manifest.stream().filter(entry -> !entry.carried()).count());

    var result = replayed.result();
    var stillOpen = total - newFindings;
    assertEquals(stillOpen, result.openPreviousFindings().size());
    assertEquals(stillOpen, result.unresolvedPreviousCount());
    var summary = replayed.summary();
    assertEquals(
        total,
        count(summary, "| 🔴 Critical | ")
            + count(summary, "| 🟠 High | ")
            + count(summary, "| 🟡 Medium | ")
            + count(summary, "| 🔵 Low | "),
        summary);
    assertEquals(stillOpen, count(summary, "| ⚠️ Still present | "), summary);
    assertTrue(summary.contains(PrSummaryGenerator.carriedCountNote(stillOpen)), summary);
    var listed =
        OpenFindingNames.section(
            result.openPreviousFindings(),
            new OpenFindingNames.Threads(
                InlineComments.NONE, List.of(), List.of(), BOT, "https://github.test/o/r/pull/1"),
            Integer.MAX_VALUE);
    assertEquals(stillOpen, count(listed, "ThrillhouseBot still lists "), listed);
    assertEquals(stillOpen, listed.split("\n- `", -1).length - 1, listed);
    assertSurfaceCounts(replayed, newFindings, stillOpen);
  }

  /** The delta section, when the round has one, and the check run state the same two counts. */
  private static void assertSurfaceCounts(Replayed replayed, int newFindings, int stillOpen) {
    var checkRun = replayed.checkRun();
    if (newFindings == 0 && replayed.result().findings().isEmpty()) {
      assertTrue(checkRun.contains(stillOpen + " previous finding(s) remain unresolved"), checkRun);
      return;
    }
    var delta = replayed.delta();
    assertEquals(newFindings, count(delta, "- **New findings this round:** "), delta);
    assertEquals(stillOpen, count(delta, "- **Previous findings still open:** "), delta);
    assertTrue(
        checkRun.startsWith((newFindings + stillOpen) + " open findings: " + newFindings + " new"),
        checkRun);
  }

  /**
   * ThrillhouseBot-test#292: 20 threads and 6 double-check items are open: the five the bot listed
   * and the one on {@code go/handler.go:57}, which reads like the item on line 16 without being the
   * same defect by the test that decides it, so it is its own entry in every round. The thread on
   * {@code go/manifest.go:49} ("maxManifestRecords size limit is commented and declared but never
   * enforced", key {@code 9d3adb89}) and the later thread on line 26 ("Manifest fetch reads only
   * page 1…") are two defects whose descriptions share the manifest's vocabulary. Read as one, the
   * more severe was held and the other left the list, the manifest and the counts: the bot said 24.
   */
  @Test
  void pr292ListsBothManifestThreadsAlthoughTheirTextOverlaps() throws IOException {
    var pullRequest = load(292);
    assertEquals(20, pullRequest.threads().size());

    var replayed = replayNewestRound(pullRequest);

    assertOpenSetIsThePullRequests(
        pullRequest,
        replayed,
        Set.of(
            "docs/CONFIG-GO.md:7",
            "docs/CONFIG-GO.md:8",
            "go/handler.go:12",
            "go/handler.go:16",
            "go/handler.go:57",
            "go/Dockerfile:6"),
        0);
    var manifestGo =
        replayed.manifest().stream().filter(e -> e.file().equals("go/manifest.go")).toList();
    assertEquals(
        List.of("go/manifest.go:25", "go/manifest.go:26", "go/manifest.go:49", "go/manifest.go:56"),
        locations(manifestGo));
  }

  /**
   * ThrillhouseBot-test#303: the thread on {@code zig/src/store.zig:27} ("INSERT targets a buckets
   * table nothing in this change creates", key {@code 4b055bd8}) reads like the double-check item
   * on line 22 ("saveBucket assumes a buckets table that nothing in this change creates"), five
   * lines away under another title. The bot listed the item and dropped the thread. The thread is
   * listed; the item, which the one test for "same defect" does not pair with it, stays listed
   * beside it.
   */
  @Test
  void pr303ListsTheStoreThreadBesideTheItemThatReadsLikeIt() throws IOException {
    var pullRequest = load(303);
    var thread = finding(pullRequest, "zig/src/store.zig", 27, "INSERT targets a buckets table");
    var item = finding(pullRequest, "zig/src/store.zig", 22, "saveBucket assumes a buckets table");
    assertTrue(FollowUpAnalyzer.isSameFinding(thread, item));
    assertFalse(DefectIdentity.sameDefect(thread, item));

    var locations = locations(replayNewestRound(pullRequest).manifest());

    assertTrue(locations.contains("zig/src/store.zig:27"), locations.toString());
    assertTrue(locations.contains("zig/src/store.zig:22"), locations.toString());
  }

  /**
   * ThrillhouseBot-test#303, the other direction: the round's new thread on {@code
   * zig/Dockerfile:2} ("Docker build and CI use different Zig compiler versions", LOW) is the open
   * double-check item on that line ("Build stage installs zig from the alpine:3.20 package
   * repository…", MEDIUM) raised again. One defect, listed once, as the thread, and not new, where
   * the bot listed both, wrote "Same issue as" on the item and counted one new finding.
   */
  @Test
  void pr303CountsTheDockerfileThreadOnceAsTheDoubleCheckItemItRaisesAgain() throws IOException {
    var replayed = replayNewestRound(load(303));

    var dockerfile =
        replayed.manifest().stream().filter(e -> e.location().equals("zig/Dockerfile:2")).toList();
    assertEquals(1, dockerfile.size(), locations(replayed.manifest()).toString());
    assertEquals("d1096785", dockerfile.get(0).key(), "the entry is the thread");
    assertTrue(dockerfile.get(0).carried(), "open since an earlier review, not new");
    assertFalse(replayed.summary().contains(PrSummaryGenerator.SAME_ISSUE_PREFIX));
    assertEquals(0, count(replayed.delta(), "- **New findings this round:** "), replayed.delta());
    // The new thread carries the item it replaced, so the delta names it as a promotion.
    assertTrue(
        replayed.delta().contains("- **Earlier double-check items now posted as threads:** 1"),
        replayed.delta());
  }

  /** ThrillhouseBot-test#303 as a whole: 22 threads and two double-check items, 24 entries. */
  @Test
  void pr303ListsEveryThreadOnceAndCountsWhatItLists() throws IOException {
    var pullRequest = load(303);
    assertEquals(22, pullRequest.threads().size());

    assertOpenSetIsThePullRequests(
        pullRequest,
        replayNewestRound(pullRequest),
        Set.of("docs/CONFIG-ZIG.md:9", "zig/src/store.zig:22"),
        0);
  }

  /**
   * ThrillhouseBot-test#298: 14 threads and 3 double-check items. Three of the round's four new
   * threads carry a double-check item each; the fourth, on the test's {@code FakeMailer}, is new
   * beside the open item on {@code promote_next}. The corpus grader reads the two as one root cause
   * counted twice. They are two entries by design: a finding on a test double is not the defect of
   * the code it stands in for (#1198), and no rule here pairs them.
   */
  @Test
  void pr298ListsTheTestDoubleFindingAndTheItemOnTheCodeItStandsInForByDesign() throws IOException {
    var pullRequest = load(298);
    assertEquals(14, pullRequest.threads().size());

    var replayed = replayNewestRound(pullRequest);

    assertOpenSetIsThePullRequests(
        pullRequest,
        replayed,
        Set.of("python/toollib/waitlist.py:47", "python/Dockerfile:6", "docs/CONFIG-PYTHON.md:7"),
        1);
    assertTrue(locations(replayed.manifest()).contains("python/tests/test_waitlist.py:13"));
    var fake = finding(pullRequest, "python/tests/test_waitlist.py", 13, "FakeMailer accepts");
    var item = finding(pullRequest, "python/toollib/waitlist.py", 47, "promote_next sends");
    assertFalse(DefectIdentity.sameDefect(fake, item));
    // The one finding counted as new is named under its count.
    assertTrue(
        replayed
            .delta()
            .contains(
                """
                - **New findings this round:** 1
                  - `python/tests/test_waitlist.py:13` — FakeMailer accepts recipients the real \
                Mailer.send rejects
                """),
        replayed.delta());
  }

  /**
   * ThrillhouseBot-test#306, the other direction: nothing may be merged that the pull request shows
   * apart. Two threads sit on {@code rust/src/ingester.rs:58} (one query per reading; history never
   * recorded) and one more beside the double-check item on {@code rust/src/main.rs:28}, which names
   * the same missing call from another file: 27 threads and that item, 28 entries. The corpus
   * grader reads the history thread and the item as one defect counted twice. They are two entries
   * by design: findings on two files are paired only when one cites the other's line and names a
   * symbol of its title (#1044), and the thread's title names none.
   */
  @Test
  void pr306ListsTwoThreadsOnOneLineAndTheItemOnAnotherFileByDesign() throws IOException {
    var pullRequest = load(306);
    assertEquals(27, pullRequest.threads().size());

    var replayed = replayNewestRound(pullRequest);

    assertOpenSetIsThePullRequests(pullRequest, replayed, Set.of("rust/src/main.rs:28"), 0);
    // Why the item is not the thread beside it: it cites the thread's line, but the thread's title
    // names no symbol the item's text could be held to, which the pairing across files requires.
    var history = finding(pullRequest, "rust/src/ingester.rs", 58, "History is queried");
    var item = finding(pullRequest, "rust/src/main.rs", 28, "Reading history is never written");
    assertFalse(DefectIdentity.sameDefect(history, item));
    assertEquals(
        2,
        locations(replayed.manifest()).stream().filter("rust/src/ingester.rs:58"::equals).count());
  }

  /**
   * Every round of the 16 pull requests, each replayed over the rounds before it, under every
   * blocking mode. No thread was ever resolved, answered or outdated on them, so:
   *
   * <ul>
   *   <li>every thread an earlier round posted is listed exactly once, by the key its marker
   *       carries;
   *   <li>every entry the round before listed has exactly one status, the open total does not drop
   *       and the verdict does not fall ({@link OpenSetInvariants});
   *   <li>the open set is the same whether the model reports the listed findings as unresolved or
   *       says nothing about them.
   * </ul>
   */
  @Test
  void everyRoundKeepsEveryThreadAndNeverDropsAnEntry() throws IOException {
    for (var number : CORPUS_PULL_REQUESTS) {
      var pullRequest = load(number);
      var rounds = keptRounds(pullRequest, pullRequest.rounds().size());
      var before = new EnumMap<BlockingStrictness, ReviewResult>(BlockingStrictness.class);
      for (var round = 1; round < rounds.size(); round++) {
        var kept = rounds.subList(0, round);
        for (var mode : BlockingStrictness.values()) {
          var at = "#" + number + " round " + round + " " + mode;
          var verdict = verdict(pullRequest, kept, mode, true);
          var open = OpenSetInvariants.openSet(verdict.result(), mode);
          for (var thread : pullRequest.threads()) {
            if (thread.round() < round) {
              assertTrue(open.containsKey(thread.key()), thread.path() + " " + thread.title() + at);
            }
          }
          assertEquals(
              open,
              OpenSetInvariants.openSet(verdict(pullRequest, kept, mode, false).result(), mode),
              at + ": the open set does not depend on what the model reported");
          if (before.containsKey(mode)) {
            assertEquals(
                0,
                OpenSetInvariants.assertRoundFollows(
                    before.get(mode), verdict.result(), verdict.previous(), mode, at),
                at);
          }
          before.put(mode, verdict.result());
        }
      }
    }
  }

  /**
   * The guard, on ThrillhouseBot-test#292's own texts: "Manifest fetch reads only page 1…" is
   * another defect than the open thread on the size limit never enforced, 23 lines away, though the
   * two descriptions share the manifest's vocabulary. Rated no higher than that thread it was
   * dropped as its repeat and posted nowhere; it was posted on the pull request only because it was
   * rated higher.
   */
  @Test
  void pr292sPaginationFindingIsNotDroppedAsARepeatOfTheSizeLimitThread() throws IOException {
    var pullRequest = load(292);
    var limit = finding(pullRequest, "go/manifest.go", 49, "maxManifestRecords size limit");
    var pagination = finding(pullRequest, "go/manifest.go", 26, "Manifest fetch reads only page 1");
    var raised =
        ReviewResponse.Finding.builder()
            .risk(limit.risk())
            .confidence(pagination.confidence())
            .file(pagination.file())
            .line(pagination.line())
            .title(pagination.title())
            .description(pagination.description())
            .build();
    // The round that raised it is the third; the size-limit thread is the second round's.
    var round = 3;
    assertTrue(pullRequest.rounds().get(round).findings().contains(pagination));
    var priorRounds = new ArrayList<>(pullRequest.rounds().subList(0, round)).reversed();
    var ctx = context(priorRounds, List.of(raised), threadsBefore(pullRequest, round));

    var guarded =
        OpenThreadGuard.withoutOpenThreadDuplicates(
            ReviewResponse.builder().findings(List.of(raised)).build(),
            priorRounds,
            ctx.inlineComments(),
            ctx.lineResolver(),
            Map.of(),
            BOT);

    assertEquals(List.of(raised), guarded.findings());
  }

  /** The literal call two of ThrillhouseBot-test#296's findings flag, the cooldown one at :29. */
  private static final String INGESTER_LINE =
      "    let ingester = Arc::new(Ingester::new(sink, history, cfg.threshold_c, 300));";

  /** The literal sink {@code rust/src/main.rs:27}'s webhook finding flags. */
  private static final String SINK_LINE =
      "    let sink = Arc::new(WebhookSink { url: \"https://oncall.example.net/hook\".to_string() });";

  /** The title ThrillhouseBot-test#296's dropped cooldown finding was logged under (#1771). */
  private static final String COOLDOWN_TITLE =
      "Cooldown window is hardcoded to 300 seconds instead of being configurable";

  /** The same title without the value: the description's content words alone tell the two apart. */
  private static final String COOLDOWN_TITLE_WITHOUT_VALUE =
      "Cooldown window is hardcoded instead of being configurable";

  /**
   * ThrillhouseBot-test#296's dropped finding (#1771): its title as the drop logged it and, as its
   * description, the verifier's note on it. The finding's own description was never logged.
   */
  private static ReviewResponse.Finding cooldown(String risk, String suggestionOld) {
    return cooldown(risk, suggestionOld, COOLDOWN_TITLE);
  }

  private static ReviewResponse.Finding cooldown(String risk, String suggestionOld, String title) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence("high")
        .file("rust/src/main.rs")
        .line(29)
        .title(title)
        .description(
            "The diff shows the cooldown literal 300 passed to Ingester::new while threshold and poll"
                + " interval come from Config, so it is not tunable as the PR's other settings are.")
        .suggestionOld(suggestionOld)
        .build();
  }

  /**
   * ThrillhouseBot-test#296 (#1771): "Cooldown window is hardcoded…" on {@code rust/src/main.rs:29}
   * is another defect than the open thread two lines up, "Alerts are hardwired to a placeholder
   * webhook domain…": two literals in one constructor block. Counted over every token, the short
   * cooldown description shares 17 of its 36 with the long webhook one, nearly all of them function
   * words ("the", "is", "so", "as"), so the tolerant test still pairs them. Counted over content
   * words they share 6 of 21, 0.29, under {@link
   * FindingDeduplicator#CONTENT_WORD_OVERLAP_THRESHOLD} (6 of 20 with the value taken out of the
   * title). Rated MEDIUM or LOW it was dropped as the thread's repeat, and no other finding on the
   * pull request reports it.
   */
  @ParameterizedTest
  @CsvSource({
    "medium, false, true",
    "low, false, true",
    "medium, true, true",
    "low, true, true",
    "medium, false, false",
    "low, false, false",
    "medium, true, false",
    "low, true, false"
  })
  void pr296sCooldownFindingIsKeptBesideTheWebhookThreadTwoLinesUp(
      String risk, boolean quoted, boolean valueInTitle) throws IOException {
    var pullRequest = load(296);
    var webhook = finding(pullRequest, "rust/src/main.rs", 27, "Alerts are hardwired");
    var prior = quoted ? quoting(webhook, SINK_LINE) : webhook;
    var raised =
        cooldown(
            risk,
            quoted ? INGESTER_LINE : null,
            valueInTitle ? COOLDOWN_TITLE : COOLDOWN_TITLE_WITHOUT_VALUE);
    assertTrue(FollowUpAnalyzer.isSameFinding(raised, prior), "the overlap arm reads one claim");
    assertFalse(DefectIdentity.sameDefect(raised, prior));
    assertTrue(
        FindingDeduplicator.contentWordOverlap(raised, prior)
            < FindingDeduplicator.CONTENT_WORD_OVERLAP_THRESHOLD);
    assertFalse(FollowUpAnalyzer.isRepeat(raised, prior));

    var guarded = guardedBesideThread(pullRequest, prior, raised);

    assertEquals(List.of(raised), guarded.findings());
  }

  /**
   * The whole round on ThrillhouseBot-test#296 (#1771): the cooldown finding raised after its
   * newest round is listed as new at {@code rust/src/main.rs:29}, and the webhook thread at {@code
   * :27} stays listed, open since an earlier review.
   */
  @Test
  void pr296sReplayListsTheCooldownFindingAsNewBesideTheOpenWebhookThread() throws IOException {
    var pullRequest = load(296);
    var rounds = new ArrayList<>(pullRequest.rounds());
    rounds.add(ReviewResponse.builder().findings(List.of(cooldown("medium", null))).build());

    var replayed = replayRound(new PullRequest(rounds, pullRequest.threads()), rounds.size() - 1);

    var mainRs =
        replayed.manifest().stream().filter(e -> e.file().equals("rust/src/main.rs")).toList();
    var webhook = mainRs.stream().filter(e -> e.line() == 27).toList();
    var cooldown = mainRs.stream().filter(e -> e.line() == 29).toList();
    assertEquals(1, webhook.size(), locations(mainRs).toString());
    assertTrue(webhook.get(0).carried(), "the webhook thread is open since an earlier review");
    assertEquals(1, cooldown.size(), locations(mainRs).toString());
    assertFalse(cooldown.get(0).carried(), "the cooldown finding is new");
    assertEquals(1, count(replayed.delta(), "- **New findings this round:** "), replayed.delta());
  }

  /**
   * The other direction, on the same thread: a MEDIUM or LOW copy of the webhook finding two lines
   * down, reworded, is still its repeat and is dropped, whether the two quote their own lines or
   * nothing. So is a reworded copy of the cooldown finding two lines below it.
   */
  @ParameterizedTest
  @CsvSource({"medium, false", "low, false", "medium, true", "low, true"})
  void aRewordedCopyTwoLinesAwayIsStillDroppedAsARepeat(String risk, boolean quoted)
      throws IOException {
    var pullRequest = load(296);
    var webhook = finding(pullRequest, "rust/src/main.rs", 27, "Alerts are hardwired");
    var prior = quoted ? quoting(webhook, SINK_LINE) : webhook;
    var reworded =
        ReviewResponse.Finding.builder()
            .risk(risk)
            .confidence("high")
            .file("rust/src/main.rs")
            .line(29)
            .title("On-call webhook URL is a placeholder literal with no setting to configure it")
            .description(
                "main.rs builds the on-call WebhookSink with the literal URL"
                    + " \"https://oncall.example.net/hook\", a reserved example domain no real on-call"
                    + " service answers. Config::from_env() offers no webhook setting and"
                    + " docs/CONFIG-RUST.md documents none, so an operator has no way to point alerts"
                    + " at the real endpoint. Add a RAIL_WEBHOOK_URL variable in rust/src/config.rs,"
                    + " use it here, and document it.")
            .suggestionOld(quoted ? INGESTER_LINE : null)
            .build();
    assertTrue(FollowUpAnalyzer.isRepeat(reworded, prior));
    assertEquals(List.of(), guardedBesideThread(pullRequest, prior, reworded).findings());

    var cooldown = cooldown("medium", quoted ? INGESTER_LINE : null);
    var cooldownAgain =
        ReviewResponse.Finding.builder()
            .risk(risk)
            .confidence("high")
            .file("rust/src/main.rs")
            .line(31)
            .title("Alert cooldown is a fixed 300-second literal the operator cannot tune")
            .description(
                "The cooldown literal 300 is passed to Ingester::new while threshold and poll interval"
                    + " come from Config, so it is not tunable as the other settings are.")
            .suggestionOld(quoted ? "        cfg.poll_interval," : null)
            .build();
    assertTrue(FollowUpAnalyzer.isRepeat(cooldownAgain, cooldown));
    assertTrue(FollowUpAnalyzer.duplicatesOpenThread(cooldownAgain, cooldown));
  }

  /**
   * A re-raise whose title adds a value to the open finding's, or drops one, over the same
   * description, is the same finding: similar titles two lines apart and every content word in
   * common. A value in one title alone is no second defect.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "HTTP client timeout is hardcoded to 30 seconds and cannot be configured"
            + " | HTTP client timeout is hardcoded and cannot be configured",
        "Error returned by the registry call is ignored at line 43"
            + " | Error returned by the registry call is ignored",
        "Server binds the hardcoded port 8080 instead of the configured one"
            + " | Server binds a hardcoded port instead of the configured one",
        "Expired session returns 500 instead of 401"
            + " | Expired session returns the wrong status code"
      })
  void aReRaiseThatAddsOrDropsAValueInItsTitleIsStillARepeat(String withValue, String without) {
    var description =
        "The handler builds the registry client with a literal setting instead of reading it from"
            + " Config, so an operator cannot change it per deployment, and the documented"
            + " environment variable is never consulted by the service at startup.";
    for (var risk : List.of("medium", "low")) {
      var open =
          ReviewResponse.Finding.builder()
              .risk(risk)
              .confidence("high")
              .file("src/app.rs")
              .line(40)
              .title(without)
              .description(description)
              .build();
      var again =
          ReviewResponse.Finding.builder()
              .risk(risk)
              .confidence("high")
              .file("src/app.rs")
              .line(42)
              .title(withValue)
              .description(description)
              .build();
      assertTrue(FollowUpAnalyzer.isRepeat(again, open), risk + " " + withValue);
      assertTrue(FollowUpAnalyzer.isRepeat(open, again), risk + " " + without);
      assertTrue(FollowUpAnalyzer.duplicatesOpenThread(again, open), risk + " " + withValue);
    }
  }

  /**
   * The webhook finding on ThrillhouseBot-test#296 raised again two lines down with a value added
   * to its title and its description unchanged is still dropped once a maintainer answered its
   * thread, and once it was cleared from the conversation with its file unchanged.
   */
  @ParameterizedTest
  @CsvSource({"medium", "low"})
  void aReRaiseThatAddsAValueIsStillDroppedAfterAReplyAndAfterAClear(String risk)
      throws IOException {
    var pullRequest = load(296);
    var webhook = finding(pullRequest, "rust/src/main.rs", 27, "Alerts are hardwired");
    var thread =
        pullRequest.threads().stream()
            .filter(t -> t.title().equals(webhook.title()))
            .findFirst()
            .orElseThrow();
    var raised =
        ReviewResponse.Finding.builder()
            .risk(risk)
            .confidence("high")
            .file(webhook.file())
            .line(29)
            .title(
                "Alerts are hardwired to a placeholder webhook domain on port 443 and cannot be"
                    + " configured")
            .description(webhook.description())
            .build();

    var kept = keptAfterAReplyAndAfterAClear(webhook, thread.id(), thread.marker(), raised);

    assertEquals(List.of(List.of(), List.of()), kept, risk);
  }

  /**
   * A short reworded copy of a short open finding, five lines down (#1771). Neither has the {@value
   * FindingDeduplicator#MIN_CONTENT_TOKENS} content words a content-word share needs, so the share
   * of every token decides, as it did before: 8 of 11, and the copy is the open finding's repeat on
   * its thread, after a maintainer's reply and after a clear.
   */
  @ParameterizedTest
  @CsvSource({"medium", "low"})
  void aShortRewordedCopyIsStillARepeatByItsTokens(String risk) {
    var file = "src/stats.py";
    var open =
        ReviewResponse.Finding.builder()
            .risk(risk)
            .confidence("high")
            .file(file)
            .line(10)
            .title("Unused variable count")
            .description(
                "The variable count is assigned but it is never read anywhere in this function.")
            .build();
    var again =
        ReviewResponse.Finding.builder()
            .risk(risk)
            .confidence("high")
            .file(file)
            .line(15)
            .title("Variable count is never read")
            .description("count is assigned here but it is never used afterwards.")
            .build();
    assertEquals(0.0, FindingDeduplicator.contentWordOverlap(again, open), "too few to measure");
    assertTrue(FollowUpAnalyzer.isRepeat(again, open));
    assertTrue(FollowUpAnalyzer.duplicatesOpenThread(again, open));
    var marker =
        "<!-- thrillhousebot:finding=1 key="
            + SuggestionFormatter.findingKey(file, open.line(), open.title())
            + " -->";

    var kept = keptAfterAReplyAndAfterAClear(open, 4242L, marker, again);

    assertEquals(List.of(List.of(), List.of()), kept, risk);
  }

  /**
   * A short cooldown finding beside ThrillhouseBot-test#296's long webhook finding two lines up
   * (#1771). The short one has fewer than {@value FindingDeduplicator#MIN_CONTENT_TOKENS} content
   * words and the long one 71, so their content words cannot be compared and their tokens, half of
   * the short side's mostly function words, say nothing. It is kept: on the open-thread guard,
   * after a maintainer's reply, and after a clear.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "medium | Cooldown is hardcoded"
            + " | It is passed as 300 so it cannot be set like the other ones are.",
        "low | Cooldown is hardcoded"
            + " | It is passed as 300 so it cannot be set like the other ones are.",
        "medium | Cooldown hardcoded"
            + " | The cooldown is a literal 300 and it is not read from the config as the others"
            + " are.",
        "medium | Cooldown is fixed at 300"
            + " | This is a literal in the call, so it is not configurable and should be."
      })
  void aShortFindingBesideALongOneIsKept(String risk, String title, String description)
      throws IOException {
    var pullRequest = load(296);
    var webhook = finding(pullRequest, "rust/src/main.rs", 27, "Alerts are hardwired");
    var thread =
        pullRequest.threads().stream()
            .filter(t -> t.title().equals(webhook.title()))
            .findFirst()
            .orElseThrow();
    var raised =
        ReviewResponse.Finding.builder()
            .risk(risk)
            .confidence("high")
            .file(webhook.file())
            .line(29)
            .title(title)
            .description(description)
            .build();
    assertFalse(FollowUpAnalyzer.isRepeat(raised, webhook));
    assertEquals(List.of(raised), guardedBesideThread(pullRequest, webhook, raised).findings());

    var kept = keptAfterAReplyAndAfterAClear(webhook, thread.id(), thread.marker(), raised);

    assertEquals(List.of(List.of(raised), List.of(raised)), kept, risk);
  }

  /**
   * Known and left (#1771): a different finding with just enough content words, eight or nine,
   * beside a long one can still share 0.41 of them on generic stems ("cooldown", "literal", "read",
   * "config") and be taken for its repeat. Pinned so a change to it is a decision.
   */
  @Test
  void aShortFindingWithJustEnoughContentWordsCanStillReadAsTheLongOne() throws IOException {
    var webhook = finding(load(296), "rust/src/main.rs", 27, "Alerts are hardwired");
    var raised =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("high")
            .file(webhook.file())
            .line(29)
            .title("Cooldown hardcoded")
            .description(
                "The cooldown is a literal 300 and it is not read from the config as the others are,"
                    + " so operators lose it.")
            .build();

    assertTrue(
        FindingDeduplicator.contentWordOverlap(raised, webhook)
            >= FindingDeduplicator.CONTENT_WORD_OVERLAP_THRESHOLD);
    assertTrue(FollowUpAnalyzer.isRepeat(raised, webhook));
  }

  /**
   * What is kept of {@code raised} with {@code prior} open on the thread {@code threadId}: once a
   * maintainer answered the thread, and once {@code prior} was cleared from the conversation with
   * its file unchanged.
   */
  private static List<List<ReviewResponse.Finding>> keptAfterAReplyAndAfterAClear(
      ReviewResponse.Finding prior, long threadId, String marker, ReviewResponse.Finding raised) {
    var file = prior.file();
    var root =
        GitHubReviewClient.PullRequestComment.builder(threadId)
            .path(file)
            .body("**" + prior.title() + "**\n\n" + marker)
            .user(BOT_USER)
            .build();
    var maintainer = new GitHubReviewClient.ReviewResponse.User("maintainer");
    var reply =
        GitHubReviewClient.PullRequestComment.builder(9001L)
            .inReplyToId(threadId)
            .path(file)
            .body("This is intended.")
            .user(maintainer)
            .authorAssociation("OWNER")
            .build();
    var clear =
        IssueComments.of(
            9002L,
            "@thrillhousebot resolved `" + file + ":" + prior.line() + "` — " + prior.title(),
            maintainer,
            "OWNER",
            "2026-11-20T00:00:00Z");
    var priorRounds = List.of(ReviewResponse.builder().findings(List.of(prior)).build());
    var response = ReviewResponse.builder().findings(List.of(raised)).build();
    var ctx = context(priorRounds, List.of(raised), List.of(root, reply));
    var afterReply =
        new FollowUpAnalyzer(MAPPER)
            .dropRepliedDuplicates(
                response,
                ctx.priorAiResponseJsons(),
                ctx.inlineComments(),
                BOT,
                KnownWriters.ALL,
                ctx.lineResolver());
    var afterClear =
        FollowUpAnalyzer.withoutConversationCleared(
            response,
            priorRounds,
            new ConversationComments(
                List.of(clear), List.of(Instant.parse("2026-11-01T00:00:00Z")), Map.of()),
            ctx.lineResolver(),
            BOT,
            KnownWriters.ALL);
    return List.of(afterReply.findings(), afterClear.findings());
  }

  private static ReviewResponse.Finding quoting(ReviewResponse.Finding finding, String line) {
    return ReviewResponse.Finding.builder()
        .risk(finding.risk())
        .confidence(finding.confidence())
        .file(finding.file())
        .line(finding.line())
        .title(finding.title())
        .description(finding.description())
        .suggestionOld(line)
        .suggestionNew(finding.suggestionNew())
        .build();
  }

  /** What the open-thread guard keeps of {@code raised} with {@code prior} open on its thread. */
  private static ReviewResponse guardedBesideThread(
      PullRequest pullRequest, ReviewResponse.Finding prior, ReviewResponse.Finding raised) {
    var thread =
        pullRequest.threads().stream()
            .filter(t -> t.title().equals(prior.title()))
            .findFirst()
            .orElseThrow();
    var root =
        GitHubReviewClient.PullRequestComment.builder(thread.id())
            .path(prior.file())
            .body("**" + thread.title() + "**\n\n" + thread.marker())
            .user(BOT_USER)
            .build();
    var priorRounds = List.of(ReviewResponse.builder().findings(List.of(prior)).build());
    var ctx = context(priorRounds, List.of(raised), List.of(root));
    return OpenThreadGuard.withoutOpenThreadDuplicates(
        ReviewResponse.builder().findings(List.of(raised)).build(),
        priorRounds,
        List.of(root),
        ctx.lineResolver(),
        Map.of(),
        BOT);
  }

  /**
   * ThrillhouseBot-test#306's dropped finding (#1634): the documented default of a key whose value
   * the open thread says nothing applies. It is another defect of the key and is kept. The title is
   * the one the drop logged; the description is the issue's account of it.
   */
  @Test
  void pr306sDocumentedDefaultIsKeptBesideTheThreadOnTheKeyNeverApplied() throws IOException {
    var pullRequest = load(306);
    var neverApplied = finding(pullRequest, "rust/src/main.rs", 29, "RAIL_ZONES");
    var wrongDefault =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("low")
            .file("docs/CONFIG-RUST.md")
            .line(10)
            .title(
                "RAIL_API_TOKEN documented default is 'none' but the code falls back to a built-in"
                    + " token")
            .description(
                "The doc row says the default is `none`, while rust/src/config.rs reads"
                    + " get(\"RAIL_API_TOKEN\").unwrap_or_else(|| API_TOKEN.to_string()), so the"
                    + " code falls back to a built-in constant.")
            .build();

    assertEquals(
        List.of(wrongDefault),
        guardedBesideThread(pullRequest, neverApplied, wrongDefault).findings());
  }

  /**
   * ThrillhouseBot-test#303's two findings on {@code hive_ids} (#1634): the docs leave out its
   * separator, and nothing uses the loaded value. The docs finding cites the config line the other
   * one is on, and the words their titles share are only the key's own, "hive" and "ids". Both are
   * listed items of one round; the docs one is kept when it is raised after the other.
   */
  @Test
  void pr303sListSeparatorIsKeptBesideTheItemOnTheKeyNeverUsed() throws IOException {
    var pullRequest = load(303);
    var neverUsed = finding(pullRequest, "zig/src/config.zig", 23, "hive_ids, flush_interval");
    var separator = finding(pullRequest, "docs/CONFIG-ZIG.md", 9, "Config table omits DB_PATH");
    var priorRounds = List.of(ReviewResponse.builder().findings(List.of(neverUsed)).build());
    var ctx = context(priorRounds, List.of(separator), List.of());

    var guarded =
        OpenThreadGuard.withoutOpenThreadDuplicates(
            ReviewResponse.builder().findings(List.of(separator)).build(),
            priorRounds,
            List.of(),
            ctx.lineResolver(),
            Map.of(),
            BOT);

    assertEquals(List.of(separator), guarded.findings());
    assertFalse(DefectIdentity.sameDefect(neverUsed, separator));
    assertFalse(DefectIdentity.sameDefect(separator, neverUsed));
  }

  /**
   * The thread ThrillhouseBot-test#303 later got for the same item still replaces it: the two name
   * two settings in common, {@code hive_ids} and {@code flush_interval}, and say nothing uses them.
   */
  @Test
  void pr303sThreadOnTheSameTwoKeysIsTheSameDefectAsTheItem() throws IOException {
    var pullRequest = load(303);
    var item = finding(pullRequest, "zig/src/config.zig", 23, "hive_ids, flush_interval");
    var thread = finding(pullRequest, "zig/src/config.zig", 29, "hive_ids and flush_interval");

    assertTrue(DefectIdentity.sameDefect(thread, item));
    assertTrue(DefectIdentity.sameDefect(item, thread));
  }

  /** Every pull request of the corpus run: ThrillhouseBot-test#292 to #307. */
  private static final List<Integer> CORPUS_PULL_REQUESTS =
      IntStream.rangeClosed(292, 307).boxed().toList();

  /**
   * The guard keeps every finding that is posted on the 16 pull requests, except the one true
   * repeat. The posted findings are what the bot raised and a reader graded, so they are an oracle
   * the code under test had no part in: 167 follow-up findings, each a thread or a double-check
   * item. Each round's kept findings are what the next round's guard is run over, as a live pull
   * request feeds them forward.
   *
   * <p>The one repeat is ThrillhouseBot-test#293's "Offline-sensor stub returns a sentinel that the
   * sensor contract forbids" ({@code ExpiryTrackerTest.java:74}), a double-check item restating the
   * open item two lines above it. Judged by {@link DefectIdentity#sameDefect} alone the guard
   * dropped 16 of the 167, 15 of them other defects.
   */
  @Test
  void theGuardKeepsEveryFindingPostedOnThePullRequestsExceptTheOneRepeat() throws IOException {
    var raisedInFollowUps = 0;
    var dropped = new ArrayList<String>();
    for (var number : CORPUS_PULL_REQUESTS) {
      var pullRequest = load(number);
      var kept = keptRounds(pullRequest, pullRequest.rounds().size());
      for (var round = 1; round < kept.size(); round++) {
        var raised = pullRequest.rounds().get(round).findings();
        raisedInFollowUps += raised.size();
        for (var finding : raised) {
          if (!kept.get(round).findings().contains(finding)) {
            dropped.add(
                "#" + number + " round " + round + " " + finding.file() + ":" + finding.line());
          }
        }
      }
    }

    assertEquals(167, raisedInFollowUps);
    assertEquals(
        List.of("#293 round 2 java/src/test/java/bloodbank/ExpiryTrackerTest.java:74"), dropped);
  }

  /**
   * The first {@code rounds} rounds of {@code pullRequest} as a live pull request stores them: each
   * round holds what the guard keeps of the findings posted in it, judged over the rounds kept
   * before it and their threads.
   */
  private static List<ReviewResponse> keptRounds(PullRequest pullRequest, int rounds) {
    var kept = new ArrayList<ReviewResponse>();
    kept.add(pullRequest.rounds().get(0));
    for (var round = 1; round < rounds; round++) {
      var raised = pullRequest.rounds().get(round).findings();
      var priorRounds = new ArrayList<>(kept).reversed();
      var ctx = context(priorRounds, raised, threadsOf(pullRequest, kept));
      var guarded =
          OpenThreadGuard.withoutOpenThreadDuplicates(
              ReviewResponse.builder().findings(raised).build(),
              priorRounds,
              ctx.inlineComments(),
              ctx.lineResolver(),
              Map.of(),
              BOT);
      kept.add(ReviewResponse.builder().findings(guarded.findings()).build());
    }
    return kept;
  }

  /** The bot's root comments for the threads of the findings the rounds in {@code kept} hold. */
  private static List<GitHubReviewClient.PullRequestComment> threadsOf(
      PullRequest pullRequest, List<ReviewResponse> kept) {
    var comments = new ArrayList<GitHubReviewClient.PullRequestComment>();
    for (var thread : pullRequest.threads()) {
      if (thread.round() < kept.size()
          && kept.get(thread.round()).findings().stream()
              .anyMatch(
                  f -> OpenSetInvariants.key(f.file(), f.line(), f.title()).equals(thread.key()))) {
        comments.add(
            GitHubReviewClient.PullRequestComment.builder(thread.id())
                .path(thread.path())
                .body("**" + thread.title() + "**\n\n" + thread.marker())
                .user(BOT_USER)
                .build());
      }
    }
    return comments;
  }

  /**
   * The maintainer answers once, and only for the defect answered. After a reply on
   * ThrillhouseBot-test#292's size-limit thread, the pagination finding 23 lines away is still
   * posted: it shares the manifest's vocabulary with the answered thread and is another defect. It
   * used to be dropped as that thread's repeat, at any severity.
   */
  @Test
  void pr292sPaginationFindingIsPostedAfterAReplyOnTheSizeLimitThread() throws IOException {
    var pullRequest = load(292);
    var pagination = finding(pullRequest, "go/manifest.go", 26, "Manifest fetch reads only page 1");
    var round = 3;
    var priorRounds = new ArrayList<>(pullRequest.rounds().subList(0, round)).reversed();
    var limitThread =
        pullRequest.threads().stream().filter(t -> t.key().equals("9d3adb89")).findFirst();
    var comments = new ArrayList<>(threadsBefore(pullRequest, round));
    comments.add(
        GitHubReviewClient.PullRequestComment.builder(9001L)
            .inReplyToId(limitThread.orElseThrow().id())
            .path("go/manifest.go")
            .body("The limit is enforced upstream by the booking service.")
            .user(new GitHubReviewClient.ReviewResponse.User("maintainer"))
            .authorAssociation("OWNER")
            .build());
    var ctx = context(priorRounds, List.of(pagination), comments);

    var kept =
        new FollowUpAnalyzer(MAPPER)
            .dropRepliedDuplicates(
                ReviewResponse.builder().findings(List.of(pagination)).build(),
                ctx.priorAiResponseJsons(),
                ctx.inlineComments(),
                BOT,
                KnownWriters.ALL,
                ctx.lineResolver());

    assertEquals(List.of(pagination), kept.findings());
  }

  private static ReviewResponse.Finding regraded(
      ReviewResponse.Finding finding, String risk, String confidence) {
    return ReviewResponse.Finding.builder()
        .risk(risk)
        .confidence(confidence)
        .file(finding.file())
        .line(finding.line())
        .title(finding.title())
        .description(finding.description())
        .suggestionOld(finding.suggestionOld())
        .suggestionNew(finding.suggestionNew())
        .build();
  }

  /**
   * Shared content alone never drops a finding that can block. Three pairs of different defects in
   * one file, as the bot posted them, whose descriptions overlap as much as two wordings of one
   * defect do: {@code promote_next} ignoring overdue loans and {@code position()} returning a
   * 0-based index (#298, eight lines apart), {@code parseLine} accepting extra fields and a CRLF
   * line counted as skipped (#303, two lines apart), the size limit never enforced and the fetch
   * that reads one page (#292). With the first open on its thread and the second raised at a
   * blocking grade, the second is posted: by the open-thread guard, after a maintainer's reply on
   * the first thread, and after the first was cleared from the conversation with its file
   * unchanged. Each of the three paths used to drop it, and the verdict could be an approval.
   */
  @ParameterizedTest
  @CsvSource({
    "298, python/toollib/waitlist.py, 42, promote_next ignores, 34, position returns, true",
    "303, zig/src/reading.zig, 17, parseLine silently accepts, 19, CRLF-terminated lines, false",
    "292, go/manifest.go, 49, maxManifestRecords size limit, 26, Manifest fetch reads only, false"
  })
  void aBlockingFindingIsPostedBesideADifferentDefectThatSharesItsWording(
      int number,
      String file,
      int line,
      String title,
      int laterLine,
      String laterTitle,
      boolean repeatAtMedium)
      throws IOException {
    var pullRequest = load(number);
    var earlier = finding(pullRequest, file, line, title);
    var later = finding(pullRequest, file, laterLine, laterTitle);
    assertTrue(FollowUpAnalyzer.isSameFinding(later, earlier));
    assertFalse(DefectIdentity.sameDefect(later, earlier));
    // Rated MEDIUM or LOW, only #298's pair is still taken for one (0.50 of its content words).
    // #303's shares 0.400, under the threshold (#1771); #292's is beyond the window.
    for (var risk : List.of("medium", "low")) {
      assertEquals(
          repeatAtMedium,
          FollowUpAnalyzer.isRepeat(regraded(later, risk, "high"), earlier),
          number + " " + risk);
    }
    var thread =
        pullRequest.threads().stream()
            .filter(t -> t.key().equals(OpenSetInvariants.key(file, line, earlier.title())))
            .findFirst()
            .orElseThrow();
    var root =
        GitHubReviewClient.PullRequestComment.builder(thread.id())
            .path(file)
            .body("**" + thread.title() + "**\n\n" + thread.marker())
            .user(BOT_USER)
            .build();
    var maintainer = new GitHubReviewClient.ReviewResponse.User("maintainer");
    var reply =
        GitHubReviewClient.PullRequestComment.builder(9001L)
            .inReplyToId(thread.id())
            .path(file)
            .body("This is intended.")
            .user(maintainer)
            .authorAssociation("OWNER")
            .build();
    var clear =
        IssueComments.of(
            9002L,
            "@thrillhousebot resolved `" + file + ":" + line + "` — " + earlier.title(),
            maintainer,
            "OWNER",
            "2026-11-20T00:00:00Z");
    for (var risk : List.of("high", "critical")) {
      // Both at the same blocking grade: a copy rated above the open thread is posted anyway.
      var priorRounds =
          List.of(
              ReviewResponse.builder().findings(List.of(regraded(earlier, risk, "high"))).build());
      var raised = regraded(later, risk, "high");
      var response = ReviewResponse.builder().findings(List.of(raised)).build();
      var ctx = context(priorRounds, List.of(raised), List.of(root, reply));

      var guarded =
          OpenThreadGuard.withoutOpenThreadDuplicates(
              response, priorRounds, List.of(root), ctx.lineResolver(), Map.of(), BOT);
      var afterReply =
          new FollowUpAnalyzer(MAPPER)
              .dropRepliedDuplicates(
                  response,
                  ctx.priorAiResponseJsons(),
                  ctx.inlineComments(),
                  BOT,
                  KnownWriters.ALL,
                  ctx.lineResolver());
      var afterClear =
          FollowUpAnalyzer.withoutConversationCleared(
              response,
              priorRounds,
              new ConversationComments(
                  List.of(clear), List.of(Instant.parse("2026-11-01T00:00:00Z")), Map.of()),
              ctx.lineResolver(),
              BOT,
              KnownWriters.ALL);

      assertEquals(List.of(raised), guarded.findings(), risk + " beside the open thread");
      assertEquals(List.of(raised), afterReply.findings(), risk + " after a reply");
      assertEquals(List.of(raised), afterClear.findings(), risk + " after a clear");
    }
  }

  /**
   * The same rule over the whole corpus. Two findings one round raised on one file are different
   * defects by construction: the round posted each. None of those pairs, in either order, makes the
   * one a repeat of the other when it is raised at a blocking grade.
   */
  @Test
  void noBlockingFindingIsARepeatOfAnotherFindingItsRoundRaisedOnTheSameFile() throws IOException {
    var pairs = 0;
    for (var number : CORPUS_PULL_REQUESTS) {
      for (var round : load(number).rounds()) {
        var findings = round.findings();
        for (var a = 0; a < findings.size(); a++) {
          for (var b = a + 1; b < findings.size(); b++) {
            var first = findings.get(a);
            var second = findings.get(b);
            if (!first.file().equals(second.file())) {
              continue;
            }
            pairs++;
            for (var risk : List.of("high", "critical")) {
              var at = "#" + number + " " + first.file() + ":" + first.line() + "/" + second.line();
              assertFalse(FollowUpAnalyzer.isRepeat(regraded(second, risk, "high"), first), at);
              assertFalse(FollowUpAnalyzer.isRepeat(regraded(first, risk, "high"), second), at);
            }
          }
        }
      }
    }
    assertEquals(170, pairs);
  }
}
