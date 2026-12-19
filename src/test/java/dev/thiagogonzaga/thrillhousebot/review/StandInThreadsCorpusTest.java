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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.github.GitHubReviewClient;
import dev.thiagogonzaga.thrillhousebot.github.InstructionsResolver;
import dev.thiagogonzaga.thrillhousebot.review.DiffLineResolver.FileChange;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #1631 on the corpus: the open threads of round 20 that report a {@code ${VAR}} or {@code
 * secrets.*} stand-in as a secret exposure, replayed one round on. Each pull request's stored
 * rounds are those of {@code src/test/resources/followup/corpus} ({@link OpenSetCorpusReplayTest}
 * says how they were rebuilt), and the files their threads are on are those the pull requests add,
 * with the range each thread was posted on, in {@code
 * src/test/resources/followup/stand-in-threads.json} (read from GitHub: the files' new-side text
 * and each thread's {@code start_line} and {@code line}). Every round reviewed one head, so every
 * file is unchanged since the round that raised its findings.
 *
 * <p>The next round raises nothing, and its model reports every finding it is shown as unresolved
 * or says nothing. A thread of the effective previous round is closed by its id, an older round's
 * by the backstop.
 */
class StandInThreadsCorpusTest {

  private static final Path CORPUS = Path.of("src/test/resources/followup/corpus");
  private static final Path THREADS = Path.of("src/test/resources/followup/stand-in-threads.json");
  private static final ObjectMapper MAPPER = TestMappers.strict();
  private static final BotIdentity BOT = BotIdentity.from(List.of("thrillhousebot[bot]"));
  private static final GitHubReviewClient.ReviewResponse.User BOT_USER =
      new GitHubReviewClient.ReviewResponse.User("thrillhousebot[bot]");
  private static final CiStatusEvaluator.CiEvaluation CI_CLEAR =
      new CiStatusEvaluator.CiEvaluation(List.of(), false);
  private static final DiffBudgetPlanner.BudgetPlan PLAN =
      DiffBudgetPlanner.BudgetPlan.builder(List.of(), true).build();

  private static final String BY_ID = "closed by its id";
  private static final String BY_BACKSTOP = "closed by the backstop";
  private static final String KEPT = "kept";

  /**
   * What the next round does with a thread: close it by its id (the round the next one reports on
   * raised it), close it by the backstop (an older round raised it), or keep it open, and why.
   */
  private record Expected(int pullRequest, long thread, String outcome, String reason) {

    boolean closed() {
      return !KEPT.equals(outcome);
    }

    @Override
    public String toString() {
      return "#" + pullRequest + " thread " + thread + ": " + outcome + " (" + reason + ")";
    }
  }

  /**
   * Every round-20 thread #1631 lists, with its control, and what the next round does with it. The
   * one table the tests below read: a change to the rule that closes or keeps another thread is
   * made here.
   */
  private static final List<Expected> ROUND_TWENTY =
      List.of(
          new Expected(292, 4556531459L, BY_BACKSTOP, "go/Dockerfile:10-13, ARG then ENV"),
          new Expected(294, 4584756180L, BY_BACKSTOP, "kotlin/Dockerfile:3-6, ARG then ENV"),
          new Expected(294, 4584756533L, BY_BACKSTOP, "kotlin-ci.yml:12, the job's env: block"),
          new Expected(295, 4578985740L, BY_BACKSTOP, "csharp/Dockerfile:12, names API_TOKEN"),
          new Expected(296, 4336553860L, BY_BACKSTOP, "rust/Dockerfile:8, ARG RAIL_API_TOKEN"),
          new Expected(297, 4575066276L, BY_BACKSTOP, "scala/Dockerfile:2-3, ARG then ENV"),
          new Expected(299, 4551852244L, BY_BACKSTOP, "node/Dockerfile:8, ARG REVIEW_API_TOKEN"),
          new Expected(
              299, 4584757211L, KEPT, "a correctness claim on a stand-in; its title names no key"),
          new Expected(300, 4556534751L, BY_BACKSTOP, "react/Dockerfile:3-5, ARG then ENV"),
          new Expected(300, 4575065837L, BY_ID, "react-ci.yml:22, the step's env: block"),
          new Expected(301, 4518130126L, BY_BACKSTOP, "angular/Dockerfile:10, names API_TOKEN"),
          new Expected(304, 4340897753L, KEPT, "its title uses no secret word and names no key"),
          new Expected(305, 4574932397L, BY_BACKSTOP, "python/Dockerfile:3, ARG API_TOKEN"),
          new Expected(306, 4551857700L, BY_BACKSTOP, "rust/Dockerfile:8-9, ARG then ENV"));

  static List<Expected> roundTwenty() {
    return ROUND_TWENTY;
  }

  /** The pull requests of the table, in order. */
  private static final List<Integer> PULL_REQUESTS =
      ROUND_TWENTY.stream().map(Expected::pullRequest).distinct().toList();

  /** The threads the table says the next round closes. */
  private static final Set<Long> CLOSED =
      ROUND_TWENTY.stream()
          .filter(Expected::closed)
          .map(Expected::thread)
          .collect(Collectors.toSet());

  /** A thread the bot opened, as the corpus records it. */
  private record PostedThread(long id, String path, String title, String marker, int round) {

    String key() {
      return SuggestionFormatter.parseFindingKey(marker).orElseThrow();
    }
  }

  /** A pull request: its stored rounds, the bot's threads, and the fixture's files and ranges. */
  private record PullRequest(
      List<ReviewResponse> rounds,
      List<PostedThread> threads,
      Map<String, List<String>> files,
      Map<Long, int[]> ranges) {

    PostedThread thread(long id) {
      return threads.stream().filter(t -> t.id() == id).findFirst().orElseThrow();
    }

    /** The keys of the threads of this pull request the next round closes. */
    Set<String> closedThreadKeys() {
      var keys = new TreeSet<String>();
      threads.stream()
          .filter(thread -> CLOSED.contains(thread.id()))
          .forEach(thread -> keys.add(thread.key()));
      return keys;
    }

    /** Each fixture file as the pull request's patch adds it. */
    Map<String, String> patches() {
      var patches = new HashMap<String, String>();
      files.forEach((path, lines) -> patches.put(path, added(lines)));
      return patches;
    }
  }

  /** How the next round leaves one thread. */
  private record Outcome(String status, String note, boolean byBackstop, Long threadRoot) {

    boolean closed() {
      return "resolved".equals(status) && SecurityScan.STAND_IN_NOTE.equals(note);
    }
  }

  /** The next round of a pull request and the findings its status ids are positions in. */
  private record Replayed(
      ReviewResult result,
      List<ReviewResponse.Finding> previous,
      List<GitHubReviewClient.PullRequestComment> comments) {

    /** The status the round gave the finding thread {@code key} was posted for, or none. */
    Outcome outcome(String key) {
      var outcomes = new ArrayList<Outcome>();
      for (var status : result.previousStatuses()) {
        if (status.fromEarlierRound()
            && key.equals(FollowUpRounds.key(status.earlierRound().finding()))) {
          outcomes.add(
              new Outcome(
                  status.status(), status.note(), true, status.earlierRound().threadRootId()));
        } else if (!status.fromEarlierRound()
            && status.id() >= 1
            && status.id() <= previous.size()
            && key.equals(FollowUpRounds.key(previous.get(status.id() - 1)))) {
          var root =
              new FollowUpAnalyzer(MAPPER)
                  .matchFindingThreads(previous, comments, BOT)
                  .get(status.id());
          outcomes.add(new Outcome(status.status(), status.note(), false, root));
        }
      }
      assertTrue(outcomes.size() <= 1, key + ": " + outcomes);
      return outcomes.isEmpty() ? null : outcomes.get(0);
    }

    /** The keys of every finding the round closed under the stand-in note. */
    Set<String> closedKeys() {
      var keys = new TreeSet<String>();
      for (var status : result.previousStatuses()) {
        if (SecurityScan.STAND_IN_NOTE.equals(status.note())) {
          keys.add(
              FollowUpRounds.key(
                  status.fromEarlierRound()
                      ? status.earlierRound().finding()
                      : previous.get(status.id() - 1)));
        }
      }
      return keys;
    }
  }

  private static String added(List<String> lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.size() + " @@\n");
    lines.forEach(line -> sb.append('+').append(line).append('\n'));
    return sb.toString();
  }

  private static PullRequest load(int number) throws IOException {
    var corpus = MAPPER.readTree(Files.readString(CORPUS.resolve("pr" + number + ".json")));
    var rounds = new ArrayList<ReviewResponse>();
    for (var round : corpus.get("rounds")) {
      var findings = new ArrayList<ReviewResponse.Finding>();
      for (var finding : round.get("findings")) {
        findings.add(MAPPER.treeToValue(finding, ReviewResponse.Finding.class));
      }
      rounds.add(ReviewResponse.builder().findings(findings).build());
    }
    var threads = new ArrayList<PostedThread>();
    for (var thread : corpus.get("threads")) {
      threads.add(
          new PostedThread(
              thread.get("id").asLong(),
              thread.get("path").asString(),
              thread.get("title").asString(),
              thread.get("marker").asString(),
              thread.get("round").asInt()));
    }
    var entry = fixtureEntry(number);
    var files = new TreeMap<String, List<String>>();
    for (var file : entry.get("files")) {
      assertEquals("added", file.get("status").asString());
      var lines = new ArrayList<String>();
      file.get("lines").forEach(line -> lines.add(line.asString()));
      files.put(file.get("path").asString(), lines);
    }
    var ranges = new HashMap<Long, int[]>();
    for (var range : entry.get("threads")) {
      ranges.put(
          range.get("id").asLong(),
          new int[] {range.get("startLine").asInt(), range.get("line").asInt()});
    }
    return new PullRequest(rounds, threads, files, ranges);
  }

  private static JsonNode fixtureEntry(int number) throws IOException {
    for (var entry : MAPPER.readTree(Files.readString(THREADS)).get("pullRequests")) {
      if (entry.get("number").asInt() == number) {
        return entry;
      }
    }
    throw new IllegalArgumentException("no fixture entry for #" + number);
  }

  private static ReviewContextLoader.ReviewContext context(
      List<ReviewResponse> priorRounds,
      List<ReviewResponse.Finding> raised,
      List<GitHubReviewClient.PullRequestComment> threads,
      Map<String, String> patches) {
    var jsons = priorRounds.stream().map(round -> MAPPER.valueToTree(round).toString()).toList();
    var paths = new TreeSet<>(patches.keySet());
    priorRounds.forEach(round -> round.findings().forEach(f -> paths.add(f.file())));
    raised.forEach(f -> paths.add(f.file()));
    var files = new ArrayList<FileDiff>();
    paths.forEach(
        path ->
            files.add(
                FileDiff.builder(path)
                    .status("added")
                    .additions(1)
                    .changes(1)
                    .patch(patches.get(path))
                    .build()));
    DiffLineResolver.RoundChanges unchanged = (round, path) -> FileChange.UNCHANGED;
    var resolver = new DiffLineResolver(patches, paths, DiffLineResolver.HeadFiles.NONE, unchanged);
    return ReviewContextLoader.ReviewContext.builder(files, () -> resolver)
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
   * The stored rounds as a live pull request keeps them: each holds what the open-thread guard
   * keeps of the findings posted in it, judged over the rounds kept before it.
   */
  private static List<ReviewResponse> keptRounds(PullRequest pullRequest) {
    var kept = new ArrayList<ReviewResponse>();
    kept.add(pullRequest.rounds().get(0));
    for (var round = 1; round < pullRequest.rounds().size(); round++) {
      var raised = pullRequest.rounds().get(round).findings();
      var priorRounds = new ArrayList<>(kept).reversed();
      var ctx = context(priorRounds, raised, threadsOf(pullRequest, kept), Map.of());
      var guarded =
          FollowUpAnalyzer.withoutOpenThreadDuplicates(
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
              .anyMatch(f -> FollowUpRounds.key(f).equals(thread.key()))) {
        comments.add(
            new GitHubReviewClient.PullRequestComment(
                thread.id(),
                null,
                thread.path(),
                "**" + thread.title() + "**\n\n" + thread.marker(),
                BOT_USER,
                null));
      }
    }
    return comments;
  }

  /**
   * The verdict of the round after {@code kept} raising {@code raised}, the diff showing {@code
   * patches}, under {@code mode}, the model reporting every finding it is shown as unresolved
   * ({@code reports}) or saying nothing.
   */
  private static Replayed verdict(
      PullRequest pullRequest,
      List<ReviewResponse> kept,
      List<ReviewResponse.Finding> raised,
      Map<String, String> patches,
      BlockingStrictness mode,
      boolean reports) {
    var priorRounds = new ArrayList<>(kept).reversed();
    var comments = threadsOf(pullRequest, kept);
    var ctx = context(priorRounds, raised, comments, patches);
    var previous = ctx.previousFindingsList();
    var statuses = new ArrayList<ReviewResponse.PreviousFindingStatus>();
    for (var id = 1; reports && id <= previous.size(); id++) {
      statuses.add(
          new ReviewResponse.PreviousFindingStatus(
              id, "unresolved", "still there", FollowUpRounds.key(previous.get(id - 1))));
    }
    var result =
        new VerdictBuilder(new PrSummaryGenerator(false), new FollowUpAnalyzer(MAPPER), BOT, mode)
            .build(
                ctx,
                ReviewResponse.builder().findings(raised).previousFindingsStatus(statuses).build(),
                CI_CLEAR,
                PLAN);
    return new Replayed(result, previous, comments);
  }

  /** The next round of {@code pullRequest}, over its stored rounds as kept, raising nothing. */
  private static Replayed next(
      PullRequest pullRequest,
      List<ReviewResponse> kept,
      BlockingStrictness mode,
      boolean reports) {
    return verdict(pullRequest, kept, List.of(), pullRequest.patches(), mode, reports);
  }

  /**
   * {@code kept} with each thread posted on a range given the range's lines as its {@code
   * suggestion_old}, which the corpus does not record.
   */
  private static List<ReviewResponse> withRangesQuoted(
      PullRequest pullRequest, List<ReviewResponse> kept) {
    var quotes = new HashMap<String, String>();
    pullRequest
        .ranges()
        .forEach(
            (id, range) -> {
              var thread = pullRequest.thread(id);
              if (range[0] < range[1]) {
                var lines = pullRequest.files().get(thread.path());
                quotes.put(thread.key(), String.join("\n", lines.subList(range[0] - 1, range[1])));
              }
            });
    return kept.stream()
        .map(
            round ->
                ReviewResponse.builder()
                    .findings(
                        round.findings().stream()
                            .map(
                                f ->
                                    quotes.containsKey(FollowUpRounds.key(f))
                                        ? ReviewResponse.Finding.builder()
                                            .risk(f.risk())
                                            .confidence(f.confidence())
                                            .file(f.file())
                                            .line(f.line())
                                            .title(f.title())
                                            .description(f.description())
                                            .suggestionOld(quotes.get(FollowUpRounds.key(f)))
                                            .suggestionNew(f.suggestionNew())
                                            .build()
                                        : f)
                            .toList())
                    .previousFindingsStatus(round.previousFindingsStatus())
                    .summary(round.summary())
                    .build())
        .toList();
  }

  /**
   * Each thread #1631 lists, and its control: closed by the next round under the stand-in note, by
   * its id when its round is the one the next round reports on and by the backstop otherwise, with
   * its own thread to resolve; or kept open, for the reason given.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("roundTwenty")
  void eachRoundTwentyThreadIsClosedOrKeptForItsReason(Expected expected) throws IOException {
    var pullRequest = load(expected.pullRequest());
    var thread = pullRequest.thread(expected.thread());
    var kept = keptRounds(pullRequest);
    for (var reports : List.of(true, false)) {
      var replayed = next(pullRequest, kept, BlockingStrictness.BALANCED, reports);
      var outcome = replayed.outcome(thread.key());

      var at = expected + ", the model reporting " + reports;
      if (expected.closed()) {
        assertTrue(outcome != null && outcome.closed(), at + ": " + outcome);
        assertEquals(BY_BACKSTOP.equals(expected.outcome()), outcome.byBackstop(), at);
        assertEquals(expected.thread(), outcome.threadRoot(), at + ": its own thread is resolved");
      } else {
        assertEquals("unresolved", outcome.status(), at);
        assertTrue(
            OpenSetInvariants.openSet(replayed.result(), BlockingStrictness.BALANCED)
                .containsKey(thread.key()),
            at);
      }
    }
  }

  /**
   * Nothing else closes: on each pull request the round closes exactly the listed threads, every
   * other thread on it stays open, the open set and the closes do not depend on what the model
   * reports, and the round follows the one before it ({@link OpenSetInvariants}), which the code of
   * the last release built with no stand-in close.
   */
  @Test
  void theNextRoundClosesTheListedThreadsAndNothingElse() throws IOException {
    for (var number : PULL_REQUESTS) {
      var pullRequest = load(number);
      var kept = keptRounds(pullRequest);
      var expected = pullRequest.closedThreadKeys();
      var last = kept.size() - 1;
      for (var mode : BlockingStrictness.values()) {
        var before =
            verdict(
                pullRequest,
                kept.subList(0, last),
                kept.get(last).findings(),
                Map.of(),
                mode,
                true);
        var reported = next(pullRequest, kept, mode, true);
        var silent = next(pullRequest, kept, mode, false);
        var at = "#" + number + " " + mode;

        assertEquals(expected, reported.closedKeys(), at);
        assertEquals(expected, silent.closedKeys(), at);
        assertEquals(expected.size(), reported.result().resolvedPreviousCount(), at);
        var open = OpenSetInvariants.openSet(reported.result(), mode);
        assertEquals(open, OpenSetInvariants.openSet(silent.result(), mode), at);
        for (var thread : pullRequest.threads()) {
          assertEquals(!expected.contains(thread.key()), open.containsKey(thread.key()), at);
        }
        assertEquals(
            expected.size(),
            OpenSetInvariants.assertRoundFollows(
                before.result(), reported.result(), reported.previous(), mode, at),
            at);
      }
    }
  }

  /**
   * The corpus does not record a finding's {@code suggestion_old}. Given the lines each of the five
   * threads posted on a range was posted on, the round reads them too and closes the same threads.
   */
  @Test
  void theRangeThreadsCloseTheSameWithTheirRangesQuoted() throws IOException {
    var quoted = 0;
    for (var number : PULL_REQUESTS) {
      var pullRequest = load(number);
      var withQuotes = withRangesQuoted(pullRequest, keptRounds(pullRequest));
      quoted +=
          (int)
              withQuotes.stream()
                  .flatMap(round -> round.findings().stream())
                  .filter(f -> f.suggestionOld() != null)
                  .count();
      var expected = pullRequest.closedThreadKeys();

      for (var reports : List.of(true, false)) {
        assertEquals(
            expected,
            next(pullRequest, withQuotes, BlockingStrictness.BALANCED, reports).closedKeys(),
            "#" + number);
      }
    }
    assertEquals(5, quoted, "the five threads posted on a range");
  }
}
